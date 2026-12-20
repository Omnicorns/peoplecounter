package com.sarinah.peoplecounter.controller;

import com.sarinah.peoplecounter.service.VendorDoService;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tab "Vendor DO & Return" di dashboard sales. Dijaga PenjagaSales (login + fitur vendordo).
 *
 *   GET /api/vendordo?dari=yyyy-MM-dd&sampai=yyyy-MM-dd[&muatUlang=true]
 *   GET /api/vendordo/export?dari=..&sampai=..[&brand=&vendor=&lokasi=]   Excel
 */
@RestController
public class VendorDoController {

    private static final Logger log = LoggerFactory.getLogger(VendorDoController.class);
    private final VendorDoService svc;

    public VendorDoController(VendorDoService svc) { this.svc = svc; }

    @GetMapping("/api/vendordo")
    public ResponseEntity<Map<String, Object>> data(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dari,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate sampai,
            @RequestParam(defaultValue = "false") boolean muatUlang) {
        LocalDate[] r = rentang(dari, sampai);
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null) {
            m.put("error", "Periode maksimal " + VendorDoService.MAKS_HARI + " hari, dan sampai >= dari.");
            return ResponseEntity.badRequest().body(m);
        }
        try {
            VendorDoService.Hasil h = svc.ambil(r[0], r[1], muatUlang);
            m.put("meta", Map.of("dari", h.dari(), "sampai", h.sampai(),
                                 "waktuAmbil", h.waktuAmbil().toString(), "baris", h.data().size()));
            m.put("data", h.data());
            return ResponseEntity.ok(m);
        } catch (DataAccessException e) {
            log.error("Vendor DO gagal dibaca: {}", e.getMostSpecificCause().getMessage());
            m.put("error", "Gagal membaca data Vendor DO dari database.");
            m.put("rinci", e.getMostSpecificCause().getMessage());
            return ResponseEntity.status(502).body(m);
        }
    }

    @GetMapping("/api/vendordo/export")
    public void export(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dari,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate sampai,
            @RequestParam(required = false) String brand,
            @RequestParam(required = false) String vendor,
            @RequestParam(required = false) String lokasi,
            HttpServletResponse resp) throws IOException {
        LocalDate[] r = rentang(dari, sampai);
        if (r == null) { resp.sendError(400, "Periode tidak valid"); return; }
        VendorDoService.Hasil h;
        try {
            h = svc.ambil(r[0], r[1], false);
        } catch (DataAccessException e) {
            resp.sendError(502, "Gagal membaca data Vendor DO");
            return;
        }
        resp.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        resp.setHeader("Content-Disposition", "attachment; filename=\"vendor-do-" + r[0] + "_" + r[1] + ".xlsx\"");
        resp.setHeader("Cache-Control", "no-store");
        svc.export(h, VendorDoService.saring(h.data(), brand, vendor, lokasi), resp.getOutputStream());
    }

    /** Bawaan: awal bulan ini s.d. hari ini. */
    private static LocalDate[] rentang(LocalDate dari, LocalDate sampai) {
        LocalDate s = sampai != null ? sampai : LocalDate.now();
        LocalDate d = dari != null ? dari : s.withDayOfMonth(1);
        if (s.isBefore(d) || ChronoUnit.DAYS.between(d, s) >= VendorDoService.MAKS_HARI) return null;
        return new LocalDate[] { d, s };
    }
}
