package com.sarinah.peoplecounter.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Tab mana saja yang aktif di dashboard sales (/sales).
 *
 *   sales.fitur-aktif=scantime                     hanya Pelayanan Kasir (bawaan)
 *   sales.fitur-aktif=ringkasan,scantime           ditambah Ringkasan
 *   sales.fitur-aktif=ringkasan,scantime,bank,lokasi,brand,tabel,vendordo   semuanya
 *
 * Tab yang tidak aktif tetap tampil di menu tapi abu-abu dan tidak bisa
 * diklik, endpoint datanya menolak permintaan, dan -- yang paling penting --
 * pemanasan cache payment dan brand berhenti. Query itulah yang paling berat
 * di SQL Server; menjalankannya tiap 30 menit untuk tab yang tidak bisa dibuka
 * hanya membebani database tanpa ada yang melihat hasilnya.
 */
@Component
public class FiturSales {

    /** Tab yang datanya dari /api/dashboard (payment POS). */
    public static final List<String> POS = List.of("ringkasan", "bank", "lokasi", "brand", "tabel");
    public static final String PELAYANAN = "scantime";
    public static final String VENDOR_DO = "vendordo";

    private final Set<String> aktif;

    public FiturSales(@Value("${sales.fitur-aktif:scantime}") String daftar) {
        Set<String> s = new LinkedHashSet<>();
        Arrays.stream(daftar.split(","))
              .map(x -> x.trim().toLowerCase(Locale.ROOT))
              .filter(x -> !x.isEmpty())
              .forEach(s::add);
        this.aktif = Set.copyOf(s);
    }

    public boolean aktif(String fitur) { return aktif.contains(fitur); }

    /** Ada setidaknya satu tab POS yang aktif -- /api/dashboard dan pemanasannya diperlukan. */
    public boolean adaPos() { return POS.stream().anyMatch(aktif::contains); }

    public List<String> daftar() { return List.copyOf(aktif); }

    /** Tab untuk satu akun: yang aktif dan diizinkan. izin null/kosong = semua yang aktif. */
    public List<String> untuk(java.util.Collection<?> izin) {
        if (izin == null || izin.isEmpty()) return daftar();
        return aktif.stream().filter(f -> izin.contains(f)).toList();
    }

    /** Daftar izin dari session (SalesLoginController.SESI_FITUR). */
    public List<String> untuk(jakarta.servlet.http.HttpSession s) {
        Object v = s == null ? null : s.getAttribute("SALES_FITUR");
        return untuk(v instanceof java.util.Collection<?> c ? c : null);
    }
}
