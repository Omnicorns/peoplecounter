package com.sarinah.peoplecounter.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Durasi pelayanan kasir, dari kolom scan_time_min_timee_order di pos_order.
 *
 * POLANYA SAMA DENGAN DataService: sekali ambil, simpan di memori, semua panel
 * dihitung dari situ, dan permintaan dari browser tidak pernah menunggu
 * database. Yang disimpan BUKAN baris mentah -- jutaan transaksi tidak muat di
 * memori dan tidak perlu -- melainkan hasil agregat. Untuk setahun penuh
 * totalnya belasan ribu baris.
 *
 * KENAPA RATA-RATA BERBATAS, BUKAN MEDIAN
 * Median memang lebih tahan pencilan, tapi tidak bisa dijumlahkan. Median
 * Januari dan median Februari tidak bisa digabung menjadi median dua bulan,
 * jadi filter "semua bulan" akan memaksa query ulang ke database untuk tiap
 * kombinasi filter -- persis yang membuat dashboard ini dulu kena 504.
 *
 * Yang dipakai: jumlah dan total durasi, keduanya menjumlah dengan benar di
 * rollup mana pun, sehingga rata-ratanya tetap tepat. Pencilan ditangani
 * dengan BATAS ATAS: transaksi yang durasinya melewati batas tidak ikut
 * dihitung rata-ratanya, tapi tetap dicacah terpisah supaya kelihatan berapa
 * banyak yang dibuang dan kenapa.
 *
 * NAMA KASIR TIDAK PERNAH KELUAR DARI KELAS INI. Grain per kasir dipakai hanya
 * untuk menghitung ada berapa kasir; peringkat siapa paling lambat sengaja
 * tidak disediakan. Dashboard ini terbuka tanpa login, dan kecepatan kerja
 * orang bukan hal yang pantas dipajang di sana.
 *
 * LIMA QUERY, SATU KALI PER TAHUN
 * Tiap query memindai pos_order sekali. Tanpa indeks pada date_order, kelimanya
 * memindai seluruh tabel -- jadi pemuatan pertama bisa lama. Satu indeks
 * membereskannya:
 *
 *   CREATE NONCLUSTERED INDEX IX_pos_order_date ON pos_order(date_order);
 *
 * Indeks itu bertahan antar putaran sp_SyncOdoo, karena prosedur tersebut
 * memakai DELETE + INSERT, bukan DROP TABLE.
 */
@Service
public class ScanTimeService {

    private static final Logger log = LoggerFactory.getLogger(ScanTimeService.class);

    /** Angka ini jarang berubah dalam sehari, jadi tidak perlu sesering payment. */
    private static final Duration UMUR = Duration.ofHours(3);

    /* ==========================================================
       potongan SQL yang dipakai berulang
       ==========================================================
       date_order di SARINAH_ODOO tersimpan dalam UTC -- terbukti dari
       sp_SyncOdoo yang menulis dateadd(HH,7,date_order) saat mencatat data
       terakhir. Karena itu batas tanggalnya digeser -7 jam dan waktu
       tampilannya digeser +7. Tanpa itu, transaksi jam 7 pagi WIB terhitung di
       tanggal sebelumnya dan sebaran per jam meleset tujuh jam. */

    private static final String WIB    = "DATEADD(HOUR, 7, o.date_order)";
    private static final String BULAN  = "DATEPART(MONTH, " + WIB + ")";
    private static final String LOKASI =
            "ISNULL(NULLIF(LTRIM(RTRIM(o.loc_name)), ''), 'Tidak tercatat')";

    /* 1 Januari 1900 jatuh pada hari Senin, jadi sisa bagi tujuh memberi
       0 = Senin sampai 6 = Minggu. Sengaja tidak memakai DATEPART(WEEKDAY),
       yang hasilnya berubah mengikuti setelan DATEFIRST tiap koneksi. */
    private static final String HARI =
            "((DATEDIFF(DAY, '19000101', " + WIB + ")) % 7)";

    private static final String SARING = """
            WHERE o.state IN ('done', 'paid', 'invoiced')
              AND o.date_order >= :awal
              AND o.date_order <  :akhir
              AND o.scan_time_min_timee_order IS NOT NULL
              AND o.scan_time_min_timee_order > 0""";

    /** struk dan total hanya menghitung yang di bawah batas; pencilan dicacah terpisah. */
    private static final String UKURAN = """
                   SUM(CASE WHEN o.scan_time_min_timee_order <= :batas THEN 1 ELSE 0 END) AS struk,
                   SUM(CASE WHEN o.scan_time_min_timee_order <= :batas
                            THEN CAST(o.scan_time_min_timee_order AS float) ELSE 0 END)   AS total,
                   MAX(CAST(o.scan_time_min_timee_order AS float))                        AS maks,
                   SUM(CASE WHEN o.scan_time_min_timee_order >  :batas THEN 1 ELSE 0 END) AS pencilan""";

    /* ==========================================================
       lima query
       ========================================================== */

    /** Grain terhalus. Dipakai untuk KPI, tren bulanan, dan ringkas per lokasi. */
    private static final String Q_KASIR = """
            SELECT %s AS bulan, %s AS lokasi,
                   ISNULL(NULLIF(LTRIM(RTRIM(o.cashier)), ''), 'Tidak tercatat') AS kasir,
            %s
            FROM %%s o
            %s
            GROUP BY %s, %s, ISNULL(NULLIF(LTRIM(RTRIM(o.cashier)), ''), 'Tidak tercatat')"""
            .formatted(BULAN, LOKASI, UKURAN, SARING, BULAN, LOKASI);

    private static final String Q_JAM = """
            SELECT %s AS bulan, %s AS lokasi,
                   DATEPART(HOUR, %s) AS satuan,
            %s
            FROM %%s o
            %s
            GROUP BY %s, %s, DATEPART(HOUR, %s)"""
            .formatted(BULAN, LOKASI, WIB, UKURAN, SARING, BULAN, LOKASI, WIB);

    private static final String Q_HARI = """
            SELECT %s AS bulan, %s AS lokasi,
                   %s AS satuan,
            %s
            FROM %%s o
            %s
            GROUP BY %s, %s, %s"""
            .formatted(BULAN, LOKASI, HARI, UKURAN, SARING, BULAN, LOKASI, HARI);

    /** Nama terminal diambil dari POS_Config, yang juga disalin sp_SyncOdoo. */
    private static final String Q_TERMINAL = """
            SELECT %s AS bulan, %s AS lokasi,
                   ISNULL(NULLIF(LTRIM(RTRIM(c.name)), ''), 'Tidak tercatat') AS nama,
            %s
            FROM %%s o
            LEFT JOIN %%s c ON c.id = o.config_id
            %s
            GROUP BY %s, %s, ISNULL(NULLIF(LTRIM(RTRIM(c.name)), ''), 'Tidak tercatat')"""
            .formatted(BULAN, LOKASI, UKURAN, SARING, BULAN, LOKASI);

    /** Sebaran: lima ember, termasuk satu ember untuk pencilan. */
    private static final String Q_SEBARAN = """
            SELECT %s AS bulan, %s AS lokasi,
                   CASE WHEN o.scan_time_min_timee_order <= :e1 THEN 1
                        WHEN o.scan_time_min_timee_order <= :e2 THEN 2
                        WHEN o.scan_time_min_timee_order <= :e3 THEN 3
                        WHEN o.scan_time_min_timee_order <= :batas THEN 4
                        ELSE 5 END AS ember,
                   COUNT(*) AS struk
            FROM %%s o
            %s
            GROUP BY %s, %s,
                   CASE WHEN o.scan_time_min_timee_order <= :e1 THEN 1
                        WHEN o.scan_time_min_timee_order <= :e2 THEN 2
                        WHEN o.scan_time_min_timee_order <= :e3 THEN 3
                        WHEN o.scan_time_min_timee_order <= :batas THEN 4
                        ELSE 5 END"""
            .formatted(BULAN, LOKASI, SARING, BULAN, LOKASI);

    /* ==========================================================
       bean
       ========================================================== */

    private final NamedParameterJdbcTemplate jdbc;
    private final String tabel;
    private final String tabelConfig;
    private final double batas;
    private final String satuan;
    private final double e1, e2, e3;

    private final Map<Integer, Snapshot>     isi    = new ConcurrentHashMap<>();
    private final Map<Integer, AtomicBoolean> sedang = new ConcurrentHashMap<>();

    /**
     * @param tabel       sumber utama. Nilai konfigurasi, bukan masukan pengguna.
     *                    Bawaannya nama tiga bagian karena jdbcSqlServer
     *                    tersambung ke SARINAHDB sementara pos_order ada di
     *                    SARINAH_ODOO.
     * @param tabelConfig POS_Config, untuk nama terminal kasir.
     * @param batas       durasi yang dianggap pencilan, dalam satuan kolomnya.
     * @param ember       tiga ambang sebaran, dipisah koma.
     * @param satuan      hanya label di layar -- "detik" atau "menit".
     */
    public ScanTimeService(
            @Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc,
            @Value("${scantime.tabel:SARINAH_ODOO.dbo.pos_order}")  String tabel,
            @Value("${scantime.tabel-config:SARINAH_ODOO.dbo.POS_Config}") String tabelConfig,
            @Value("${scantime.batas:1800}")   double batas,
            @Value("${scantime.ember:60,180,300}") String ember,
            @Value("${scantime.satuan:detik}") String satuan) {
        this.jdbc        = jdbc;
        this.tabel       = tabel;
        this.tabelConfig = tabelConfig;
        this.batas       = batas;
        this.satuan      = satuan;

        double[] a = urai(ember, batas);
        this.e1 = a[0];
        this.e2 = a[1];
        this.e3 = a[2];
    }

    private static double[] urai(String ember, double batas) {
        try {
            String[] p = ember.split(",");
            double a = Double.parseDouble(p[0].trim());
            double b = Double.parseDouble(p[1].trim());
            double c = Double.parseDouble(p[2].trim());
            if (a > 0 && a < b && b < c && c < batas) return new double[] { a, b, c };
        } catch (Exception ignored) {
            /* jatuh ke bawaan */
        }
        log.warn("scantime.ember tidak terbaca atau tidak menaik di bawah batas ({}), "
                + "dipakai 60/180/300.", ember);
        return new double[] { 60, 180, 300 };
    }

    public String satuan() { return satuan; }
    public double batas()  { return batas;  }
    public double[] ember() { return new double[] { e1, e2, e3 }; }

    /* ==========================================================
       baris agregat
       ========================================================== */

    /** Satu baris agregat. "kunci" isinya kasir, jam, hari, atau nama terminal. */
    public record Baris(int bulan, String lokasi, String kunci,
                        long struk, double total, double maks, long pencilan) {
    }

    public record Ember(int bulan, String lokasi, int ember, long struk) {
    }

    public record Snapshot(int tahun,
                           List<Baris> kasir, List<Baris> jam, List<Baris> hari,
                           List<Baris> terminal, List<Ember> sebaran,
                           LocalDateTime diambil, long detik) {
        boolean basi() {
            return Duration.between(diambil, LocalDateTime.now()).compareTo(UMUR) > 0;
        }
    }

    /* ==========================================================
       pengambilan
       ========================================================== */

    /**
     * @param paksa tombol "Ambil ulang" -- memicu penyegaran di latar belakang,
     *              bukan menahan pengguna sampai database menjawab.
     */
    public Snapshot snapshot(int tahun, boolean paksa) {
        Snapshot ada = isi.get(tahun);
        if (ada == null) return muat(tahun);          // memori kosong -- terpaksa menunggu
        if (paksa || ada.basi()) segarkanDiLatar(tahun);
        return ada;
    }

    /** Mengambil dan menunggu selesai. Dipakai pemanasan saat aplikasi start. */
    public Snapshot muatSekarang(int tahun) {
        return muat(tahun);
    }

    private synchronized Snapshot muat(int tahun) {
        Snapshot lagi = isi.get(tahun);
        if (lagi != null && !lagi.basi()) return lagi;

        long t0 = System.currentTimeMillis();
        MapSqlParameterSource p = param(tahun);

        List<Baris> kasir    = baris(Q_KASIR.formatted(tabel),    p, "kasir");
        List<Baris> jam      = baris(Q_JAM.formatted(tabel),      p, "satuan");
        List<Baris> hari     = baris(Q_HARI.formatted(tabel),     p, "satuan");
        List<Baris> terminal = baris(Q_TERMINAL.formatted(tabel, tabelConfig), p, "nama");

        List<Ember> sebaran = jdbc.query(Q_SEBARAN.formatted(tabel), p, (rs, n) -> new Ember(
                rs.getInt("bulan"), rs.getString("lokasi"),
                rs.getInt("ember"), rs.getLong("struk")));

        long detik = (System.currentTimeMillis() - t0) / 1000;
        Snapshot baru = new Snapshot(tahun, kasir, jam, hari, terminal, sebaran,
                LocalDateTime.now(), detik);
        isi.put(tahun, baru);
        log.info("Scan time {} dimuat dalam {} detik: kasir {}, jam {}, hari {}, terminal {}, "
                + "sebaran {} baris", tahun, detik, kasir.size(), jam.size(), hari.size(),
                terminal.size(), sebaran.size());
        return baru;
    }

    private List<Baris> baris(String sql, MapSqlParameterSource p, String kolomKunci) {
        return jdbc.query(sql, p, (rs, n) -> new Baris(
                rs.getInt("bulan"),
                rs.getString("lokasi"),
                rs.getString(kolomKunci),
                rs.getLong("struk"),
                rs.getDouble("total"),
                rs.getDouble("maks"),
                rs.getLong("pencilan")));
    }

    private void segarkanDiLatar(int tahun) {
        AtomicBoolean kunci = sedang.computeIfAbsent(tahun, t -> new AtomicBoolean(false));
        if (!kunci.compareAndSet(false, true)) return;
        CompletableFuture.runAsync(() -> {
            try {
                isi.remove(tahun);
                muat(tahun);
            } catch (Exception e) {
                log.warn("Penyegaran scan time {} gagal: {}", tahun, e.getMessage());
            } finally {
                kunci.set(false);
            }
        });
    }

    private MapSqlParameterSource param(int tahun) {
        /* Batas tanggal digeser -7 jam karena date_order tersimpan dalam UTC. */
        return new MapSqlParameterSource()
                .addValue("awal",  LocalDateTime.of(tahun,     1, 1, 0, 0).minusHours(7))
                .addValue("akhir", LocalDateTime.of(tahun + 1, 1, 1, 0, 0).minusHours(7))
                .addValue("batas", batas)
                .addValue("e1", e1)
                .addValue("e2", e2)
                .addValue("e3", e3);
    }

    /* ==========================================================
       filter
       ========================================================== */

    public record Filter(Integer bulan, String lokasi) {

        boolean cocok(int bulanBaris, String lokasiBaris) {
            if (bulan != null && bulanBaris != bulan) return false;
            return lokasi == null || lokasi.isBlank() || lokasi.equals(lokasiBaris);
        }

        boolean cocok(Baris b) { return cocok(b.bulan(), b.lokasi()); }
        boolean cocok(Ember e) { return cocok(e.bulan(), e.lokasi()); }

        /** Mengabaikan filter bulan -- dipakai panel yang bulannya jadi sumbu. */
        boolean cocokTanpaBulan(Baris b) {
            return lokasi == null || lokasi.isBlank() || lokasi.equals(b.lokasi());
        }
    }

    /* ==========================================================
       panel
       ========================================================== */

    public Map<String, Object> ringkasan(Snapshot s, Filter f) {
        long struk = 0, pencilan = 0;
        double total = 0, maks = 0;
        Set<String> kasir  = new HashSet<>();
        Set<String> lokasi = new HashSet<>();

        for (Baris b : s.kasir()) {
            if (!f.cocok(b)) continue;
            struk    += b.struk();
            total    += b.total();
            pencilan += b.pencilan();
            maks      = Math.max(maks, b.maks());
            if (b.struk() > 0) kasir.add(b.kunci());
            lokasi.add(b.lokasi());
        }

        Map<String, Object> h = new LinkedHashMap<>();
        h.put("struk",      struk);
        h.put("rata",       struk == 0 ? 0d : total / struk);
        h.put("terlama",    maks);
        h.put("jml_kasir",  kasir.size());
        h.put("jml_lokasi", lokasi.size());
        h.put("pencilan",   pencilan);
        return h;
    }

    /** Tren rata-rata durasi per bulan. Filter bulan diabaikan -- bulan jadi sumbu. */
    public Map<String, Object> perBulan(Snapshot s, Filter f) {
        long[]   struk = new long[13];
        double[] total = new double[13];

        for (Baris b : s.kasir()) {
            if (!f.cocokTanpaBulan(b)) continue;
            int m = b.bulan();
            if (m < 1 || m > 12) continue;
            struk[m] += b.struk();
            total[m] += b.total();
        }

        List<String> label = new ArrayList<>();
        List<Double> nilai = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            if (struk[m] == 0) continue;
            label.add(NAMA_BULAN_PENDEK.get(m - 1));
            nilai.add(total[m] / struk[m]);
        }

        Map<String, Object> seri = new LinkedHashMap<>();
        seri.put("nama",  "Rata-rata durasi");
        seri.put("warna", "#2563EB");
        seri.put("nilai", nilai);

        Map<String, Object> h = new LinkedHashMap<>();
        h.put("label", label);
        h.put("total", nilai);
        h.put("seri",  List.of(seri));
        return h;
    }

    /** Rata-rata durasi per jam buka, 00..23. Jam tanpa transaksi dilewati. */
    public List<Map<String, Object>> perJam(Snapshot s, Filter f) {
        long[]   struk = new long[24];
        double[] total = new double[24];

        for (Baris b : s.jam()) {
            if (!f.cocok(b)) continue;
            int i = angka(b.kunci(), -1);
            if (i < 0 || i > 23) continue;
            struk[i] += b.struk();
            total[i] += b.total();
        }

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            if (struk[i] == 0) continue;
            hasil.add(sel(String.format("%02d:00", i), struk[i], total[i] / struk[i], 0, 0));
        }
        return hasil;
    }

    /** Senin sampai Minggu, urut, bukan urut besar-kecil. */
    public List<Map<String, Object>> perHari(Snapshot s, Filter f) {
        long[]   struk = new long[7];
        double[] total = new double[7];

        for (Baris b : s.hari()) {
            if (!f.cocok(b)) continue;
            int i = angka(b.kunci(), -1);
            if (i < 0 || i > 6) continue;
            struk[i] += b.struk();
            total[i] += b.total();
        }

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            if (struk[i] == 0) continue;
            hasil.add(sel(NAMA_HARI.get(i), struk[i], total[i] / struk[i], 0, 0));
        }
        return hasil;
    }

    /** Terminal kasir, diurutkan dari yang paling lambat. */
    public List<Map<String, Object>> perTerminal(Snapshot s, Filter f, int minStruk, int batasBaris) {
        return kumpulkan(s.terminal(), f, minStruk, batasBaris);
    }

    /** Ringkas per lokasi. Semua lokasi tampil, tanpa ambang minimal. */
    public List<Map<String, Object>> perLokasi(Snapshot s, Filter f) {
        Map<String, long[]>   cacah = new LinkedHashMap<>();
        Map<String, double[]> nilai = new LinkedHashMap<>();

        for (Baris b : s.kasir()) {
            if (!f.cocok(b)) continue;
            long[] c = cacah.computeIfAbsent(b.lokasi(), x -> new long[2]);
            c[0] += b.struk();
            c[1] += b.pencilan();
            double[] v = nilai.computeIfAbsent(b.lokasi(), x -> new double[2]);
            v[0] += b.total();
            v[1]  = Math.max(v[1], b.maks());
        }

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (var e : cacah.entrySet()) {
            long n = e.getValue()[0];
            double[] v = nilai.get(e.getKey());
            hasil.add(sel(e.getKey(), n, n == 0 ? 0d : v[0] / n, v[1], e.getValue()[1]));
        }
        hasil.sort(Comparator.comparingDouble(x -> -((Number) x.get("nilai")).doubleValue()));
        return hasil;
    }

    /** Sebaran durasi dalam lima ember. Ember kosong tetap tampil. */
    public List<Map<String, Object>> sebaran(Snapshot s, Filter f) {
        long[] cacah = new long[6];
        long total = 0;

        for (Ember e : s.sebaran()) {
            if (!f.cocok(e)) continue;
            int i = e.ember();
            if (i < 1 || i > 5) continue;
            cacah[i] += e.struk();
            total    += e.struk();
        }

        String[] label = {
                null,
                "s/d " + bulat(e1),
                bulat(e1) + " - " + bulat(e2),
                bulat(e2) + " - " + bulat(e3),
                bulat(e3) + " - " + bulat(batas),
                "di atas " + bulat(batas) + " (pencilan)"
        };

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label",  label[i]);
            m.put("struk",  cacah[i]);
            m.put("nilai",  cacah[i]);                 // panjang batang = jumlah struk
            m.put("persen", total == 0 ? 0d : cacah[i] * 100.0 / total);
            hasil.add(m);
        }
        return hasil;
    }

    public List<String> daftarLokasi(Snapshot s) {
        return s.kasir().stream().map(Baris::lokasi).distinct().sorted().toList();
    }

    /* ==========================================================
       helper
       ========================================================== */

    private List<Map<String, Object>> kumpulkan(List<Baris> sumber, Filter f,
                                                int minStruk, int batasBaris) {
        Map<String, long[]>   cacah = new LinkedHashMap<>();
        Map<String, double[]> nilai = new LinkedHashMap<>();

        for (Baris b : sumber) {
            if (!f.cocok(b) || b.struk() == 0) continue;
            long[] c = cacah.computeIfAbsent(b.kunci(), x -> new long[2]);
            c[0] += b.struk();
            c[1] += b.pencilan();
            double[] v = nilai.computeIfAbsent(b.kunci(), x -> new double[2]);
            v[0] += b.total();
            v[1]  = Math.max(v[1], b.maks());
        }

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (var e : cacah.entrySet()) {
            long n = e.getValue()[0];
            if (n < minStruk) continue;
            double[] v = nilai.get(e.getKey());
            hasil.add(sel(e.getKey(), n, v[0] / n, v[1], e.getValue()[1]));
        }
        hasil.sort(Comparator.comparingDouble(x -> -((Number) x.get("nilai")).doubleValue()));
        return hasil.size() > batasBaris ? new ArrayList<>(hasil.subList(0, batasBaris)) : hasil;
    }

    private static Map<String, Object> sel(String label, long struk, double rata,
                                           double terlama, long pencilan) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label",    label);
        m.put("struk",    struk);
        m.put("nilai",    rata);
        m.put("terlama",  terlama);
        m.put("pencilan", pencilan);
        return m;
    }

    private static int angka(String s, int bawaan) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return bawaan;
        }
    }

    private static String bulat(double v) {
        return String.valueOf(Math.round(v));
    }

    private static final List<String> NAMA_BULAN_PENDEK = List.of(
            "Jan", "Feb", "Mar", "Apr", "Mei", "Jun",
            "Jul", "Agu", "Sep", "Okt", "Nov", "Des");

    private static final List<String> NAMA_HARI = List.of(
            "Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu", "Minggu");
}
