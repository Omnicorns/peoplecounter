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
 *   fiturnya dimatikan          -> 404, lihat sales.fitur-aktif
 */
@Component
public class PenjagaSales implements HandlerInterceptor {

    /** Didaftarkan di WebConfig. Login dan logout sengaja tidak termasuk. */
    public static final List<String> JALUR = List.of(
            "/sales",
            "/api/dashboard",
            "/api/scantime", "/api/scantime/export",
            "/pivot.csv", "/data.csv", "/brand.csv");

    private final FiturSales fitur;

    public PenjagaSales(FiturSales fitur) {
        this.fitur = fitur;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler)
            throws IOException {
        String jalur = req.getRequestURI().substring(req.getContextPath().length());

        HttpSession s = req.getSession(false);
        boolean masuk = s != null && s.getAttribute(SalesLoginController.SESI_PENGGUNA) != null;
        if (!masuk) {
            if (jalur.equals("/sales")) {
                res.sendRedirect(req.getContextPath() + "/sales/login");
            } else {
                kirim(res, HttpServletResponse.SC_UNAUTHORIZED,
                        "{\"error\":\"Sesi habis atau belum login.\",\"login\":\"/sales/login\"}");
            }
            return false;
        }

        if (!fiturBoleh(jalur)) {
            kirim(res, HttpServletResponse.SC_NOT_FOUND, "{\"error\":\"Fitur ini sedang dinonaktifkan.\"}");
            return false;
        }

        /* Data sales tidak boleh tersimpan di cache peramban atau proxy. */
        res.setHeader("Cache-Control", "no-store");
        return true;
    }

    private boolean fiturBoleh(String jalur) {
        if (jalur.startsWith("/api/scantime")) return fitur.aktif(FiturSales.PELAYANAN);
        if (jalur.equals("/api/dashboard") || jalur.endsWith(".csv")) return fitur.adaPos();
        return true;    // halaman /sales sendiri
    }

    private static void kirim(HttpServletResponse res, int status, String json) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.setCharacterEncoding(StandardCharsets.UTF_8.name());
        res.getWriter().write(json);
    }
}
