package com.sarinah.peoplecounter.controller;

import com.sarinah.peoplecounter.entity.User;
import com.sarinah.peoplecounter.entity.UserStatus;
import com.sarinah.peoplecounter.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Login dashboard sales (/sales).
 *
 * USER-NYA USER /web, BUKAN /middleware. Tabel user /web menyimpan password
 * sebagai hash BCrypt dan punya status ACTIVE/INACTIVE. Login /middleware
 * membandingkan password apa adanya (teks polos) dan membuat admin bawaan
 * dengan password tertulis di kode -- tidak layak untuk halaman yang memuat
 * data penjualan dan nama kasir.
 *
 * PENANDA SESSION SENDIRI (SALES_USER). /web dan /middleware sama-sama
 * memakai AUTH_USER_ID; kalau penjaga dashboard ikut membaca itu, login di
 * /middleware -- dengan password teks polosnya -- otomatis membuka dashboard.
 *
 * Yang boleh masuk: semua user /web yang ACTIVE, atau hanya yang tercantum di
 * sales.pengguna (username, dipisah koma) kalau properti itu diisi.
 *
 * Pengamanan tambahan, yang belum ada di login lain di aplikasi ini:
 *   - pesan gagal selalu sama, dan user yang tidak ada tetap melewati satu
 *     pemeriksaan BCrypt, jadi tidak bisa ditebak username mana yang ada;
 *   - lima kali gagal untuk satu username mengunci username itu 15 menit;
 *   - ID session diganti saat login berhasil (session fixation).
 */
@Controller
public class SalesLoginController {

    private static final Logger log = LoggerFactory.getLogger(SalesLoginController.class);

    public static final String SESI_PENGGUNA = "SALES_USER";
    public static final String SESI_NAMA     = "SALES_NAMA";

    private static final String PESAN_GAGAL = "Username atau password salah.";
    private static final int      BATAS_GAGAL = 5;
    private static final Duration LAMA_KUNCI  = Duration.ofMinutes(15);

    private final UserRepository users;
    private final Set<String> diizinkan;

    /** Hash tiruan: user yang tidak ada tetap "dicek", supaya lamanya sama. */
    private final String hashTiruan = BCrypt.hashpw("tidak-dipakai", BCrypt.gensalt());

    private record Gagal(int kali, Instant sejak) { }
    private final Map<String, Gagal> gagal = new ConcurrentHashMap<>();

    public SalesLoginController(UserRepository users,
                                @Value("${sales.pengguna:}") String daftarPengguna) {
        this.users = users;
        this.diizinkan = Arrays.stream(daftarPengguna.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @GetMapping("/sales/login")
    public String halamanLogin(@RequestParam(required = false) String next,
                               @RequestParam(required = false) String keluar,
                               HttpSession session, Model model) {
        if (session.getAttribute(SESI_PENGGUNA) != null) return "redirect:" + tujuan(next);
        model.addAttribute("next", tujuan(next));
        model.addAttribute("error", null);
        model.addAttribute("info", keluar != null ? "Anda sudah keluar." : null);
        return "sales-login";
    }

    @PostMapping("/sales/login")
    public String login(@RequestParam String usernameOrEmail,
                        @RequestParam String password,
                        @RequestParam(required = false) String next,
                        HttpServletRequest request, Model model) {

        String kunci = usernameOrEmail == null ? "" : usernameOrEmail.trim().toLowerCase(Locale.ROOT);
        model.addAttribute("next", tujuan(next));
        model.addAttribute("info", null);
        model.addAttribute("isian", usernameOrEmail);

        if (kunci.isEmpty() || password == null || password.isEmpty()) {
            model.addAttribute("error", "Username dan password wajib diisi.");
            return "sales-login";
        }
        if (terkunci(kunci)) {
            model.addAttribute("error", "Terlalu banyak percobaan gagal. Coba lagi dalam "
                    + LAMA_KUNCI.toMinutes() + " menit.");
            return "sales-login";
        }

        Optional<User> u = users.findByUsername(kunci);
        if (u.isEmpty()) u = users.findByEmail(kunci);

        boolean cocok;
        if (u.isPresent() && u.get().getPasswordHash() != null) {
            cocok = BCrypt.checkpw(password, u.get().getPasswordHash());
        } else {
            BCrypt.checkpw(password, hashTiruan);    // lamanya disamakan
            cocok = false;
        }
        if (!cocok) {
            catatGagal(kunci);
            log.warn("Login dashboard sales gagal untuk '{}' dari {}", kunci, request.getRemoteAddr());
            model.addAttribute("error", PESAN_GAGAL);
            return "sales-login";
        }

        /* Password benar -- baru di sini boleh disebut alasan lain menolak,
           karena orang ini sudah membuktikan dirinya pemilik akun. */
        User user = u.get();
        gagal.remove(kunci);
        if (user.getStatus() != UserStatus.ACTIVE) {
            model.addAttribute("error", "Akun ini tidak aktif.");
            return "sales-login";
        }
        String username = user.getUsername().toLowerCase(Locale.ROOT);
        if (!diizinkan.isEmpty() && !diizinkan.contains(username)) {
            log.warn("Login dashboard sales ditolak: '{}' tidak ada di sales.pengguna", username);
            model.addAttribute("error", "Akun ini tidak punya akses ke dashboard sales.");
            return "sales-login";
        }

        request.getSession(true);
        request.changeSessionId();
        HttpSession session = request.getSession();
        session.setAttribute(SESI_PENGGUNA, username);
        session.setAttribute(SESI_NAMA,
                user.getFullName() == null || user.getFullName().isBlank() ? username : user.getFullName());
        log.info("Login dashboard sales: '{}' dari {}", username, request.getRemoteAddr());
        return "redirect:" + tujuan(next);
    }

    /** Hanya keluar dari dashboard sales; login aplikasi lain di session yang sama tidak ikut terhapus. */
    @PostMapping("/sales/logout")
    public String logout(HttpSession session) {
        session.removeAttribute(SESI_PENGGUNA);
        session.removeAttribute(SESI_NAMA);
        return "redirect:/sales/login?keluar";
    }

    /* ===================================================================== */

    /** Hanya ke halaman dashboard sales sendiri -- bukan alamat apa pun yang dikirim lewat parameter. */
    static String tujuan(String next) {
        if (next != null && (next.equals("/sales") || next.startsWith("/sales?") || next.startsWith("/sales#"))
                && !next.contains("\\") && !next.contains("\r") && !next.contains("\n")) {
            return next;
        }
        return "/sales";
    }

    private boolean terkunci(String kunci) {
        Gagal g = gagal.get(kunci);
        if (g == null) return false;
        if (Instant.now().isAfter(g.sejak().plus(LAMA_KUNCI))) {
            gagal.remove(kunci);
            return false;
        }
        return g.kali() >= BATAS_GAGAL;
    }

    private void catatGagal(String kunci) {
        gagal.compute(kunci, (k, g) -> {
            Instant kini = Instant.now();
            if (g == null || kini.isAfter(g.sejak().plus(LAMA_KUNCI))) return new Gagal(1, kini);
            return new Gagal(g.kali() + 1, g.sejak());
        });
        if (gagal.size() > 10_000) gagal.clear();    // jangan sampai jadi kebocoran memori
    }
}
