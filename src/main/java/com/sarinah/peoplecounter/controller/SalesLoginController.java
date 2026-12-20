package com.sarinah.peoplecounter.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Login dashboard sales (/sales).
 *
 * AKUNNYA DITENTUKAN DI KONFIGURASI, tidak dibaca dari tabel user mana pun:
 *
 *   sales.akun.username=direksi.user
 *   sales.akun.nama=Direksi
 *   sales.akun.password=${SALES_PASSWORD:}
 *
 * Password-nya sengaja diambil dari variabel lingkungan SALES_PASSWORD, bukan
 * ditulis di application.properties: repo ini bisa dibaca publik, dan
 * password yang tertulis di sana sama saja dengan dashboard tanpa login.
 * Selama SALES_PASSWORD kosong, tidak ada yang bisa masuk.
 *
 * LOGOUT OTOMATIS. Session sales berakhir sendiri setelah tidak ada aktivitas
 * selama sales.batas-diam-menit (bawaan 30). Dijaga di dua tempat: halaman
 * (sesi.js) kembali ke login saat waktunya habis meski tidak ada yang
 * menyentuh apa pun, dan server (PenjagaSales) menolak permintaan dari
 * session yang sudah diam terlalu lama.
 *
 * Pengamanan lain: lima kali gagal dari satu perangkat mengunci perangkat itu
 * 15 menit, ID session diganti saat
 * login, perbandingan password dibuat waktu-tetap, dan alamat tujuan setelah
 * login hanya boleh halaman /sales.
 */
@Controller
public class SalesLoginController {

    private static final Logger log = LoggerFactory.getLogger(SalesLoginController.class);

    public static final String SESI_PENGGUNA = "SALES_USER";
    public static final String SESI_NAMA     = "SALES_NAMA";
    public static final String SESI_TERAKHIR = "SALES_TERAKHIR";   // epoch ms aktivitas terakhir
    /** Daftar tab yang boleh dibuka akun ini (List<String>); null = semua tab yang aktif. */
    public static final String SESI_FITUR    = "SALES_FITUR";

    private static final String PESAN_GAGAL = "Username atau password salah.";
    private static final int      BATAS_GAGAL = 5;
    private static final Duration LAMA_KUNCI  = Duration.ofMinutes(15);

    /** fitur kosong = semua tab yang aktif di sales.fitur-aktif. */
    private record Akun(String username, String nama, byte[] password, List<String> fitur) { }

    private final List<Akun> akun = new ArrayList<>();
    private final long batasDiamMenit;

    private record Gagal(int kali, Instant sejak) { }
    private final Map<String, Gagal> gagal = new ConcurrentHashMap<>();

    public SalesLoginController(@Value("${sales.akun.username:direksi.user}") String username,
                                @Value("${sales.akun.nama:Direksi}") String nama,
                                @Value("${sales.akun.password:}") String password,
                                @Value("${sales.akun.fitur:}") String fitur,
                                @Value("${sales.akun2.username:}") String username2,
                                @Value("${sales.akun2.nama:}") String nama2,
                                @Value("${sales.akun2.password:}") String password2,
                                @Value("${sales.akun2.fitur:}") String fitur2,
                                @Value("${sales.batas-diam-menit:30}") long batasDiamMenit) {
        tambah(username, nama, password, fitur);
        tambah(username2, nama2, password2, fitur2);
        this.batasDiamMenit = Math.max(1, batasDiamMenit);
    }

    private void tambah(String username, String nama, String password, String fitur) {
        if (username == null || username.isBlank()) return;
        String u = username.trim().toLowerCase(Locale.ROOT);
        byte[] pw = password == null ? new byte[0] : password.getBytes(StandardCharsets.UTF_8);
        if (pw.length == 0) {
            log.warn("Password akun dashboard sales '{}' belum diisi: akun ini tidak bisa login.", u);
            return;
        }
        List<String> f = fitur == null || fitur.isBlank() ? List.of()
                : Arrays.stream(fitur.split(",")).map(x -> x.trim().toLowerCase(Locale.ROOT))
                        .filter(x -> !x.isEmpty()).toList();
        akun.add(new Akun(u, nama == null || nama.isBlank() ? u : nama.trim(), pw, f));
    }

    @GetMapping("/sales/login")
    public String halamanLogin(@RequestParam(required = false) String next,
                               @RequestParam(required = false) String keluar,
                               @RequestParam(required = false) String habis,
                               HttpSession session, Model model) {
        if (habis != null) {
            /* Dipanggil sesi.js saat waktu diam habis: akhiri di server juga. */
            hapusSesi(session);
            model.addAttribute("info", "Anda keluar otomatis karena tidak ada aktivitas selama "
                    + batasDiamMenit + " menit.");
        } else if (session.getAttribute(SESI_PENGGUNA) != null) {
            return "redirect:" + tujuan(next);
        } else {
            model.addAttribute("info", keluar != null ? "Anda sudah keluar." : null);
        }
        model.addAttribute("next", tujuan(next));
        model.addAttribute("error", null);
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
        if (akun.isEmpty()) {
            model.addAttribute("error", "Login dashboard belum diatur. Hubungi tim IT.");
            return "sales-login";
        }
        /* Dikunci per perangkat (IP) + username, bukan per username saja:
           akunnya cuma satu, jadi kunci per username berarti siapa pun bisa
           sengaja salah lima kali dan mengunci Direksi keluar. */
        String kunciGagal = request.getRemoteAddr() + "|" + kunci;
        if (terkunci(kunciGagal)) {
            model.addAttribute("error", "Terlalu banyak percobaan gagal. Coba lagi dalam "
                    + LAMA_KUNCI.toMinutes() + " menit.");
            return "sales-login";
        }

        /* Keduanya selalu dibandingkan, dan dengan waktu tetap: lama proses
           tidak membocorkan mana yang salah. */
        Akun cocok = null;
        for (Akun a : akun) {
            boolean userCocok = MessageDigest.isEqual(kunci.getBytes(StandardCharsets.UTF_8),
                                                      a.username().getBytes(StandardCharsets.UTF_8));
            boolean passCocok = MessageDigest.isEqual(password.getBytes(StandardCharsets.UTF_8), a.password());
            if (userCocok & passCocok) cocok = a;
        }
        if (cocok == null) {
            catatGagal(kunciGagal);
            log.warn("Login dashboard sales gagal untuk '{}' dari {}", kunci, request.getRemoteAddr());
            model.addAttribute("error", PESAN_GAGAL);
            return "sales-login";
        }

        gagal.remove(kunciGagal);
        request.getSession(true);
        request.changeSessionId();
        HttpSession session = request.getSession();
        session.setAttribute(SESI_PENGGUNA, cocok.username());
        session.setAttribute(SESI_NAMA,     cocok.nama());
        if (cocok.fitur().isEmpty()) session.removeAttribute(SESI_FITUR);
        else session.setAttribute(SESI_FITUR, new ArrayList<>(cocok.fitur()));
        session.setAttribute(SESI_TERAKHIR, System.currentTimeMillis());
        log.info("Login dashboard sales: '{}' dari {}", cocok.username(), request.getRemoteAddr());
        return "redirect:" + tujuan(next);
    }

    /** Hanya keluar dari dashboard sales; login aplikasi lain di session yang sama tidak ikut terhapus. */
    @PostMapping("/sales/logout")
    public String logout(HttpSession session) {
        hapusSesi(session);
        return "redirect:/sales/login?keluar";
    }

    /**
     * Tanda masih aktif dari sesi.js -- pengguna sedang menggulir atau membaca
     * tanpa memicu permintaan data. Waktu aktivitasnya sudah diperbarui
     * PenjagaSales sebelum sampai di sini.
     */
    @PostMapping("/sales/aktif")
    @ResponseBody
    public ResponseEntity<Void> aktif() {
        return ResponseEntity.noContent().build();
    }

    public long batasDiamMenit() { return batasDiamMenit; }

    /* ===================================================================== */

    public static void hapusSesi(HttpSession session) {
        if (session == null) return;
        session.removeAttribute(SESI_PENGGUNA);
        session.removeAttribute(SESI_NAMA);
        session.removeAttribute(SESI_TERAKHIR);
        session.removeAttribute(SESI_FITUR);
    }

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
