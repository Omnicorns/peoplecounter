package com.sarinah.peoplecounter.configuration;

import com.sarinah.peoplecounter.controller.SalesLoginController;
import com.sarinah.peoplecounter.service.FiturSales;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Penjaga dashboard sales: halaman /sales dan semua data di belakangnya.
 *
 * Endpoint-endpoint ini tetap terdaftar sebagai publik di SecurityConfig --
 * artinya tidak diminta API key -- dan PENJAGAAN LOGIN-NYA DI SINI. Tanpa
 * penjaga ini, siapa pun yang tahu alamat /api/scantime bisa mengambil data
 * kasir tanpa login, meskipun halamannya sendiri sudah minta login.
 *
 *   belum login, minta halaman  -> diarahkan ke /sales/login
 *   belum login, minta data     -> 401 (scantime.js lalu mengarahkan ke login)
 *   diam lebih dari batas       -> dianggap belum login (logout otomatis)
 *   fiturnya dimatikan          -> 404, lihat sales.fitur-aktif
 *
 * Setiap permintaan yang lolos memperbarui waktu aktivitas terakhir, kecuali
 * penyegaran otomatis halaman (header X-Otomatis). Saat
 * pengguna hanya membaca atau menggulir -- tanpa memicu permintaan -- sesi.js
 * mengirim tanda aktif ke /sales/aktif paling sering lima menit sekali.
 */
@Component
public class PenjagaSales implements HandlerInterceptor {

    /** Didaftarkan di WebConfig. Login dan logout sengaja tidak termasuk. */
    public static final List<String> JALUR = List.of(
            "/sales", "/sales/aktif",
            "/api/dashboard",
            "/api/scantime", "/api/scantime/export",
            "/api/vendordo", "/api/vendordo/export",
            "/pivot.csv", "/data.csv", "/brand.csv");

    private final FiturSales fitur;
    private final long batasDiamMs;

    public PenjagaSales(FiturSales fitur,
                        @org.springframework.beans.factory.annotation.Value("${sales.batas-diam-menit:30}")
                        long batasDiamMenit) {
        this.fitur = fitur;
        this.batasDiamMs = Math.max(1, batasDiamMenit) * 60_000L;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler)
            throws IOException {
        String jalur = req.getRequestURI().substring(req.getContextPath().length());

        HttpSession s = req.getSession(false);
        boolean masuk = s != null && s.getAttribute(SalesLoginController.SESI_PENGGUNA) != null;
        boolean habis = false;
        if (masuk) {
            long kini = System.currentTimeMillis();
            Object t = s.getAttribute(SalesLoginController.SESI_TERAKHIR);
            if (t instanceof Long terakhir && kini - terakhir > batasDiamMs) {
                SalesLoginController.hapusSesi(s);           // logout otomatis
                masuk = false;
                habis = true;
            } else if (req.getHeader("X-Otomatis") == null) {
                /* Penyegaran otomatis halaman (X-Otomatis) bukan aktivitas
                   pengguna: tidak memperpanjang session. */
                s.setAttribute(SalesLoginController.SESI_TERAKHIR, kini);
            }
        }
        if (!masuk) {
            if (jalur.equals("/sales")) {
                res.sendRedirect(req.getContextPath() + (habis ? "/sales/login?habis" : "/sales/login"));
            } else {
                kirim(res, HttpServletResponse.SC_UNAUTHORIZED,
                        "{\"error\":\"Sesi habis atau belum login.\",\"login\":\"/sales/login\"}");
            }
            return false;
        }

        if (!fiturBoleh(jalur, fitur.untuk(s))) {
            kirim(res, HttpServletResponse.SC_NOT_FOUND, "{\"error\":\"Fitur ini sedang dinonaktifkan.\"}");
            return false;
        }

        /* Data sales tidak boleh tersimpan di cache peramban atau proxy. */
        res.setHeader("Cache-Control", "no-store");
        return true;
    }

    /** boleh = tab yang aktif DAN diizinkan untuk akun yang sedang login. */
    private static boolean fiturBoleh(String jalur, java.util.List<String> boleh) {
        if (jalur.startsWith("/api/scantime")) return boleh.contains(FiturSales.PELAYANAN);
        if (jalur.startsWith("/api/vendordo")) return boleh.contains(FiturSales.VENDOR_DO);
        if (jalur.equals("/api/dashboard") || jalur.endsWith(".csv"))
            return FiturSales.POS.stream().anyMatch(boleh::contains);
        return true;    // halaman /sales sendiri
    }

    private static void kirim(HttpServletResponse res, int status, String json) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.getWriter().write(json);
    }
}
