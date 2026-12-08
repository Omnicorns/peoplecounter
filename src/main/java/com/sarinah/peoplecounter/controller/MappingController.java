package com.sarinah.peoplecounter.controller;

import com.sarinah.peoplecounter.service.MappingKatalog;
import com.sarinah.peoplecounter.service.MappingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * API data mapping aplikasi (ERP Odoo, POS Web, Tenant Sales). Wajib header X-API-KEY.
 *
 *   GET /api/mapping                    daftar data + endpoint
 *   GET /api/mapping/{kode}?dari=2026-11-01&sampai=2026-11-30&page=0&size=1000
 */
@RestController
@RequestMapping("/api/mapping")
public class MappingController {

    private static final Logger log = LoggerFactory.getLogger(MappingController.class);
    private static final int MAKS_HARI = 92, MAKS_SIZE = 5000;

    private final MappingService service;

    public MappingController(MappingService service) {
        this.service = service;
    }

    @GetMapping
    public List<Map<String, Object>> katalog(@RequestParam(required = false) String aplikasi) {
        return MappingKatalog.SEMUA.values().stream()
                .filter(d -> aplikasi == null || d.aplikasi().stream().anyMatch(a -> a.toLowerCase().contains(aplikasi.toLowerCase())))
                .map(d -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("kode", d.kode());
                    m.put("judul", d.judul());
                    m.put("aplikasi", d.aplikasi());
                    m.put("idData", d.idData());
                    m.put("sumber", d.sumber());
                    m.put("butuhPeriode", d.periode());
                    m.put("endpoint", "/api/mapping/" + d.kode() + (d.periode() ? "?dari=yyyy-MM-dd&sampai=yyyy-MM-dd" : ""));
                    return m;
                }).toList();
    }

    @GetMapping("/{kode}")
    public ResponseEntity<Map<String, Object>> data(
            @PathVariable String kode,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dari,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate sampai,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "1000") int size) {

        MappingKatalog.Data d = MappingKatalog.SEMUA.get(kode);
        if (d == null) return salah(404, "Kode tidak dikenal: " + kode + ". Lihat GET /api/mapping");
        if (page < 0 || size < 1 || size > MAKS_SIZE) return salah(400, "page >= 0, size 1-" + MAKS_SIZE);
        if (d.periode()) {
            if (dari == null || sampai == null) return salah(400, "Parameter dari dan sampai wajib (yyyy-MM-dd)");
            if (sampai.isBefore(dari)) return salah(400, "sampai harus >= dari");
            if (ChronoUnit.DAYS.between(dari, sampai) >= MAKS_HARI) return salah(400, "Periode maksimal " + MAKS_HARI + " hari");
        } else {
            dari = null;
            sampai = null;
        }

        long mulai = System.currentTimeMillis();
        try {
            List<Map<String, Object>> rows = service.ambil(d, dari, sampai, page, size);
            log.info("api-mapping kode={} dari={} sampai={} page={} size={} baris={} {}ms",
                    kode, dari, sampai, page, size, rows.size(), System.currentTimeMillis() - mulai);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("kode", d.kode());
            body.put("judul", d.judul());
            body.put("idData", d.idData());
            body.put("sumber", d.sumber());
            body.put("dari", dari);
            body.put("sampai", sampai);
            body.put("page", page);
            body.put("size", size);
            body.put("jumlahBaris", rows.size());
            body.put("adaBerikutnya", rows.size() == size);
            body.put("data", rows);
            return ResponseEntity.ok(body);
        } catch (IllegalStateException e) {
            return salah(503, e.getMessage());
        } catch (DataAccessException e) {
            log.error("api-mapping kode={} gagal: {}", kode, e.getMostSpecificCause().getMessage());
            return salah(502, "Gagal membaca data sumber: " + e.getMostSpecificCause().getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> salah(int status, String pesan) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("pesan", pesan);
        return ResponseEntity.status(status).body(m);
    }
}
