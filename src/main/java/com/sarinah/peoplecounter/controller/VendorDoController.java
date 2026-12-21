package com.sarinah.peoplecounter.controller;

import com.sarinah.peoplecounter.service.VendorDoService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Tab "Vendor DO & Retur" di dashboard sales. Dijaga PenjagaSales (login + fitur vendordo).
 *
 *   GET /api/vendordo/overview[?muatUlang=true]          per tahun/bulan/lokasi, semua tahun
 *   GET /api/vendordo/brand?tahun=2026[&muatUlang=true]  per brand untuk satu tahun
 *   GET /api/vendordo/export?tahun=2026[&lokasi=&kategori=&bulan=]   Excel peringkat brand
 */
@RestController
public class VendorDoController {

    private static final Logger log = LoggerFactory.getLogger(VendorDoController.class);
    private final VendorDoService svc;

    public VendorDoController(VendorDoService svc) { this.svc = svc; }

    @GetMapping("/api/vendordo/overview")
    public ResponseEntity<Map<String, Object>> overview(@RequestParam(defaultValue = "false") boolean muatUlang) {
        return jalankan(() -> svc.overview(muatUlang));
    }

    @GetMapping("/api/vendordo/brand")
    public ResponseEntity<Map<String, Object>> brand(@RequestParam(required = false) Integer tahun,
                                                     @RequestParam(defaultValue = "false") boolean muatUlang) {
        int t = tahunSah(tahun);
        if (t < 0) return salah(400, "Tahun harus antara " + svc.tahunAwal() + " dan tahun ini.");
        return jalankan(() -> svc.brand(t, muatUlang));
    }

    @GetMapping("/api/vendordo/export")
    public void export(@RequestParam(required = false) Integer tahun,
                       @RequestParam(required = false) String lokasi,
                       @RequestParam(required = false) String kategori,
                       @RequestParam(defaultValue = "0") int bulan,
                       HttpServletResponse resp) throws IOException {
        int t = tahunSah(tahun);
        if (t < 0 || bulan < 0 || bulan > 12) { resp.sendError(400, "Parameter tidak valid"); return; }
        resp.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        resp.setHeader("Content-Disposition", "attachment; filename=\"vendor-do-brand-" + t
                + (bulan > 0 ? "-" + bulan : "") + ".xlsx\"");
        resp.setHeader("Cache-Control", "no-store");
        try {
            svc.export(t, lokasi, kategori, bulan, resp.getOutputStream());
        } catch (DataAccessException e) {
            log.error("Export Vendor DO gagal: {}", e.getMostSpecificCause().getMessage());
            if (!resp.isCommitted()) { resp.reset(); resp.sendError(502, "Gagal membaca data Vendor DO"); }
        }
    }

    private int tahunSah(Integer tahun) {
        int kini = LocalDate.now().getYear();
        int t = tahun == null ? kini : tahun;
        return t < svc.tahunAwal() || t > kini ? -1 : t;
    }

    private ResponseEntity<Map<String, Object>> jalankan(Supplier<Map<String, Object>> kerja) {
        try {
            return ResponseEntity.ok(kerja.get());
        } catch (DataAccessException e) {
            log.error("Vendor DO gagal dibaca: {}", e.getMostSpecificCause().getMessage());
            Map<String, Object> m = salahIsi("Gagal membaca data Vendor DO dari database.");
            m.put("rinci", e.getMostSpecificCause().getMessage());
            return ResponseEntity.status(502).body(m);
        }
    }

    private static Map<String, Object> salahIsi(String pesan) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", pesan);
        return m;
    }

    private static ResponseEntity<Map<String, Object>> salah(int status, String pesan) {
        return ResponseEntity.status(status).body(salahIsi(pesan));
    }
}
