package com.sarinah.peoplecounter.controller;

import com.sarinah.peoplecounter.service.ScanTimeService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tab Lama Pelayanan.
 *
 *   GET /api/scantime         angka untuk dashboard, dari memori
 *   GET /api/scantime/export  daftar struk dalam Excel, langsung dari Odoo
 *
 * Filter keduanya sama: tahun, bulan, lokasi, lantai, pos, kasir.
 */
@RestController
public class ScanTimeController {

    private static final Logger log = LoggerFactory.getLogger(ScanTimeController.class);
    private static final DateTimeFormatter JAM = DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm");

    private final ScanTimeService scan;

    public ScanTimeController(ScanTimeService scan) {
        this.scan = scan;
    }

    @GetMapping("/api/scantime")
    public ResponseEntity<Map<String, Object>> scantime(
            @RequestParam(required = false) Integer tahun,
            @RequestParam(required = false) Integer bulan,
            @RequestParam(required = false) String  lokasi,
            @RequestParam(required = false) String  lantai,
            @RequestParam(required = false) String  pos,
            @RequestParam(required = false) String  kasir,
            @RequestParam(defaultValue = "false") boolean muatUlang) {

        int th = tahun != null ? tahun : LocalDate.now().getYear();

        ScanTimeService.Snapshot s;
        try {
            s = scan.snapshot(th, muatUlang);
        } catch (ScanTimeService.BelumDiatur e) {
            return ResponseEntity.ok(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.error("Gagal mengambil lama pelayanan dari Odoo", e);
            return ResponseEntity.ok(Map.of("error", "Gagal membaca Odoo.",
                                            "rinci", String.valueOf(e.getMessage())));
        }

        ScanTimeService.Filter f = new ScanTimeService.Filter(bulan, lokasi, lantai, pos, kasir);
        Map<String, Object> r = scan.ringkasan(s, f);

        Map<String, Object> hasil = new LinkedHashMap<>();

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("tahun",      th);
        meta.put("batas",      scan.batas());
        meta.put("waktuAmbil", s.diambil().format(JAM));
        hasil.put("meta", meta);

        Map<String, Object> pilihan = new LinkedHashMap<>();
        pilihan.put("tahun", daftarTahun(th));
        pilihan.put("lokasi", scan.daftarLokasi(s, f));
        pilihan.put("lantai", scan.daftarLantai(s, f));
        pilihan.put("pos",    scan.daftarPos(s, f));
        pilihan.put("kasir", scan.daftarKasir(s, f));
        hasil.put("pilihan", pilihan);

        List<Map<String, Object>> kpi = new ArrayList<>();
        kpi.add(kartu("Rata-rata",                                r.get("rata"),      "durasi", true));
        kpi.add(kartu("≤ " + bulat(scan.cepat()) + " menit",      r.get("cepat"),     "persen", false));
        kpi.add(kartu("Transaksi",                                r.get("struk"),     "angka",  false));
        kpi.add(kartu("> " + bulat(scan.batas()) + " menit",      r.get("janggal"),   "angka",  false));
        kpi.add(kartu("Kasir",                                    r.get("jml_kasir"), "angka",  false));
        hasil.put("kpi", kpi);

        hasil.put("sebaran", scan.sebaran(s, f));
        hasil.put("bulan",   scan.perBulan(s, f));
        hasil.put("jam",     scan.perJam(s, f));
        hasil.put("hari",    scan.perHari(s, f));
        hasil.put("pos",     scan.perPos(s, f));
        return ResponseEntity.ok(hasil);
    }

    @GetMapping("/api/scantime/export")
    public void export(
            @RequestParam(required = false) Integer tahun,
            @RequestParam(required = false) Integer bulan,
            @RequestParam(required = false) String  lokasi,
            @RequestParam(required = false) String  lantai,
            @RequestParam(required = false) String  pos,
            @RequestParam(required = false) String  kasir,
            HttpServletResponse resp) throws IOException {

        int th = tahun != null ? tahun : LocalDate.now().getYear();
        String nama = "lama-pelayanan-" + th
                + (bulan != null ? "-" + String.format("%02d", bulan) : "") + ".xlsx";

        try {
            /* Header baru dipasang di dalam buka(), yang dipanggil servis
               setelah query Odoo berhasil. Kalau gagal sebelum itu, respons
               masih kosong dan bisa diisi pesan galat biasa. */
            scan.export(th, new ScanTimeService.Filter(bulan, lokasi, lantai, pos, kasir), () -> {
                resp.setContentType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
                resp.setHeader("Content-Disposition", "attachment; filename=\"" + nama + "\"");
                resp.setHeader("Cache-Control", "no-store");
                return resp.getOutputStream();
            });
        } catch (ScanTimeService.SedangSibuk e) {
            teks(resp, 429, e.getMessage());
        } catch (ScanTimeService.BelumDiatur e) {
            teks(resp, 503, e.getMessage());
        } catch (ScanTimeService.GagalBaca e) {
            log.error("Export lama pelayanan gagal", e);
            teks(resp, 502, e.getMessage());
        }
    }

    /* ===================================================================== */

    private static void teks(HttpServletResponse resp, int status, String pesan) throws IOException {
        if (resp.isCommitted()) return;     // berkas sudah separuh terkirim -- tidak bisa diganti
        resp.reset();
        resp.setStatus(status);
        resp.setContentType("text/plain; charset=UTF-8");
        resp.getOutputStream().write(pesan.getBytes(StandardCharsets.UTF_8));
    }

    /** Tahun berjalan dan dua tahun sebelumnya. */
    private List<Integer> daftarTahun(int th) {
        int sekarang = LocalDate.now().getYear();
        List<Integer> hasil = new ArrayList<>();
        for (int t = Math.max(sekarang, th); t >= Math.min(th, sekarang) - 2; t--) hasil.add(t);
        return hasil;
    }

    private static String bulat(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    private static Map<String, Object> kartu(String judul, Object nilai, String format, boolean utama) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("judul",  judul);
        t.put("nilai",  nilai instanceof Number n ? n.doubleValue() : 0d);
        t.put("format", format);
        t.put("utama",  utama);
        return t;
    }
}
