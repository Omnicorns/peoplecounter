/* =========================================================================
   Logout otomatis dashboard sales.

   Setelah window.SALES_DIAM_MENIT menit tanpa gerakan mouse, ketikan, gulir,
   atau sentuhan, halaman pindah ke /sales/login?habis -- server ikut
   mengakhiri session-nya di sana. Tanpa ini, dashboard yang ditinggal
   terbuka di meja tetap memperlihatkan datanya sampai ada yang menyentuh.

   Aktivitas dicatat di localStorage, jadi berlaku lintas tab: tab yang
   dibiarkan tidak mengeluarkan tab lain yang sedang dipakai, karena keduanya
   memakai session yang sama.

   Saat pengguna aktif tapi tidak memicu permintaan data (hanya membaca atau
   menggulir), server diberi tahu lewat /sales/aktif paling sering lima menit
   sekali, supaya server tidak menganggapnya diam.
   ========================================================================= */
(function () {
    var MENIT = Number(window.SALES_DIAM_MENIT) > 0 ? Number(window.SALES_DIAM_MENIT) : 30;
    var BATAS = MENIT * 60 * 1000;
    var JEDA_PING = 5 * 60 * 1000;
    var KUNCI = 'sarinah.sales.aktifTerakhir';

    var terakhir = Date.now();
    var pingTerakhir = Date.now();
    var keluar = false;

    function tulis(t) { try { localStorage.setItem(KUNCI, String(t)); } catch (e) { /* mode privat */ } }
    function baca()   { try { return parseInt(localStorage.getItem(KUNCI), 10) || 0; } catch (e) { return 0; } }

    function akhiri() {
        if (keluar) return;
        keluar = true;
        window.location.href = '/sales/login?habis';
    }

    function aktif() {
        var kini = Date.now();
        if (kini - terakhir < 5000) return;        // mousemove terlalu sering untuk ditulis tiap kali
        terakhir = kini;
        tulis(kini);
        if (kini - pingTerakhir >= JEDA_PING) {
            pingTerakhir = kini;
            fetch('/sales/aktif', { method: 'POST' })
                .then(function (r) { if (r.status === 401) akhiri(); })
                .catch(function () { /* jaringan putus -- coba lagi pada aktivitas berikutnya */ });
        }
    }

    tulis(terakhir);
    ['mousemove', 'mousedown', 'keydown', 'wheel', 'scroll', 'touchstart'].forEach(function (n) {
        window.addEventListener(n, aktif, { passive: true, capture: true });
    });

    /* Diperiksa tiap 15 detik, juga saat tab kembali terlihat atau laptop
       bangun dari tidur -- interval yang tertunda langsung jalan lagi. */
    function periksa() {
        var akhir = Math.max(terakhir, baca());
        if (Date.now() - akhir >= BATAS) akhiri();
    }
    setInterval(periksa, 15 * 1000);
    document.addEventListener('visibilitychange', function () {
        if (document.visibilityState === 'visible') periksa();
    });
})();
