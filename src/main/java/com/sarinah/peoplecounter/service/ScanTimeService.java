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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Durasi pelayanan kasir, dari kolom scan_time_min_timee_order di pos_order.
 *
 * SATUAN KOLOMNYA MENIT, bukan detik. Terbukti dari tarikan Odoo yang dipakai
 * finance (Average_Lama_Transaksi_Store_Thamrin_per_Floor.xlsx): kolom "Scan
 * Time - Time Order" di sana berisi angka seperti 2,0166667 dan 25,6166667,
 * dan rata-rata seluruh 84.156 barisnya 2,2536567010472615 -- sama sampai
 * belasan angka di belakang koma dengan Grand Total pivot finance. Nilai
 * sebesar itu mustahil detik untuk satu transaksi ritel.
 *
 * POLANYA SAMA DENGAN DataService: sekali ambil, simpan di memori, semua panel
 * dihitung dari situ, dan permintaan dari browser tidak pernah menunggu
 * database. Yang disimpan BUKAN baris mentah -- jutaan transaksi tidak muat di
 * memori dan tidak perlu -- melainkan hasil agregat. Untuk setahun penuh
 * totalnya belasan ribu baris.
 *
 * DUA RATA-RATA, SENGAJA
 * Finance memakai rata-rata lugas tanpa membuang apa pun, jadi angkanya ikut
 * terbawa transaksi yang lupa ditutup -- di berkas itu ada satu struk 1.080
 * menit, delapan belas jam. Rata-rata seperti itu benar sebagai angka, tapi
 * tidak menggambarkan lama pelayanan. Karena itu keduanya dihitung:
 *
 *   rata_semua  -- semua transaksi, angka yang harus sama dengan finance
 *   rata        -- membuang yang di atas batas, angka yang menggambarkan lapangan
 *
 * Keduanya dari jumlah dan total, yang menjumlah dengan benar di rollup mana
 * pun, jadi filter apa pun tidak memaksa query ulang.
 *
 * KENAPA BUKAN MEDIAN
 * Median lebih tahan pencilan, tapi tidak bisa dijumlahkan: median Januari dan
 * median Februari tidak bisa digabung jadi median dua bulan. Filter "semua
 * bulan" akan memaksa query ulang untuk tiap kombinasi -- persis yang dulu
 * membuat dashboard ini kena 504.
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

    private static final String TAK_TERCATAT  = "Tidak tercatat";
    private static final String TAK_TERPETAKAN = "Tidak terpetakan";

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
            "ISNULL(NULLIF(LTRIM(RTRIM(o.loc_name)), ''), '" + TAK_TERCATAT + "')";
    private static final String KASIR =
            "ISNULL(NULLIF(LTRIM(RTRIM(o.cashier)), ''), '" + TAK_TERCATAT + "')";
    private static final String TERMINAL =
            "ISNULL(NULLIF(LTRIM(RTRIM(c.name)), ''), '" + TAK_TERCATAT + "')";

    /* 1 Januari 1900 jatuh pada hari Senin, jadi sisa bagi tujuh memberi
       0 = Senin sampai 6 = Minggu. Sengaja tidak memakai DATEPART(WEEKDAY),
       yang hasilnya berubah mengikuti setelan DATEFIRST tiap koneksi.

       PERSEN DI SINI PERNAH MELEDAK. Potongan ini mengandung "% 7", dan dulu
       nama tabel ditempelkan dengan String.formatted() saat permintaan masuk
       -- printf membaca "% " itu sebagai penanda format dan melempar
       UnknownFormatConversionException. Karena itu seluruh perakitan SQL di
       kelas ini memakai penanda #...# dan String.replace, bukan sekali pun
       formatted(). SQL dan printf tidak boleh bertemu. */
    private static final String HARI =
            "((DATEDIFF(DAY, '19000101', " + WIB + ")) % 7)";

    private static final String SARING = """
            WHERE o.state IN ('done', 'paid', 'invoiced')
              AND o.date_order >= :awal
              AND o.date_order <  :akhir
              AND o.scan_time_min_timee_order IS NOT NULL
              AND o.scan_time_min_timee_order > 0""";

    /**
     * Dua pasang cacah-dan-total: satu apa adanya seperti finance, satu lagi
     * hanya yang di bawah batas. Pencilan tidak dicacah terpisah karena sudah
     * bisa dihitung: struk_semua dikurangi struk.
     */
    private static final String UKURAN = """
                   COUNT(*)                                        AS struk_semua,
                   SUM(CAST(o.scan_time_min_timee_order AS float))  AS total_semua,
                   SUM(CASE WHEN o.scan_time_min_timee_order <= :batas THEN 1 ELSE 0 END) AS struk,
                   SUM(CASE WHEN o.scan_time_min_timee_order <= :batas
                            THEN CAST(o.scan_time_min_timee_order AS float) ELSE 0 END)   AS total,
                   MAX(CAST(o.scan_time_min_timee_order AS float))  AS maks,
                   MIN(CAST(o.scan_time_min_timee_order AS float))  AS mins""";

    private static final String EMBER_CASE = """
            CASE WHEN o.scan_time_min_timee_order <= :e1 THEN 1
                 WHEN o.scan_time_min_timee_order <= :e2 THEN 2
                 WHEN o.scan_time_min_timee_order <= :e3 THEN 3
                 WHEN o.scan_time_min_timee_order <= :batas THEN 4
                 ELSE 5 END""";

    /* ==========================================================
       lima query
       ==========================================================
       #TABEL# dan #CONFIG# diisi saat pemuatan, dengan replace -- lihat
       catatan pada HARI di atas soal kenapa bukan formatted(). */

    /** Grain terhalus. Dipakai untuk KPI, tren bulanan, dan ringkas per lokasi. */
    private static final String Q_KASIR = rakit("""
            SELECT #BULAN# AS bulan, #LOKASI# AS lokasi, #KASIR# AS kunci,
            #UKURAN#
            FROM #TABEL# o
            #SARING#
            GROUP BY #BULAN#, #LOKASI#, #KASIR#""");

    private static final String Q_JAM = rakit("""
            SELECT #BULAN# AS bulan, #LOKASI# AS lokasi,
                   DATEPART(HOUR, #WIB#) AS kunci,
            #UKURAN#
            FROM #TABEL# o
            #SARING#
            GROUP BY #BULAN#, #LOKASI#, DATEPART(HOUR, #WIB#)""");

    private static final String Q_HARI = rakit("""
            SELECT #BULAN# AS bulan, #LOKASI# AS lokasi, #HARI# AS kunci,
            #UKURAN#
            FROM #TABEL# o
            #SARING#
            GROUP BY #BULAN#, #LOKASI#, #HARI#""");

    /** Nama terminal diambil dari POS_Config, yang juga disalin sp_SyncOdoo. */
    private static final String Q_TERMINAL = rakit("""
            SELECT #BULAN# AS bulan, #LOKASI# AS lokasi, #TERMINAL# AS kunci,
            #UKURAN#
            FROM #TABEL# o
            LEFT JOIN #CONFIG# c ON c.id = o.config_id
            #SARING#
            GROUP BY #BULAN#, #LOKASI#, #TERMINAL#""");

    /**
     * Sebaran: lima ember, termasuk satu ember untuk pencilan.
     *
     * EMBERNYA DIHITUNG DI SUBQUERY, bukan diulang di SELECT dan GROUP BY.
     * NamedParameterJdbcTemplate mengganti tiap kemunculan :e1 dengan tanda
     * tanya tersendiri, jadi kalau CASE yang sama ditulis dua kali, yang di
     * SELECT memakai parameter ke-1 sampai ke-4 sementara yang di GROUP BY
     * memakai ke-7 sampai ke-10. Bagi SQL Server itu dua ekspresi berlainan,
     * dan hasilnya galat 8120 -- kolomnya dianggap tidak ada di GROUP BY.
     * Ditulis sekali di dalam, dikelompokkan lewat aliasnya di luar.
     */
    private static final String Q_SEBARAN = rakit("""
            SELECT bulan, lokasi, ember, COUNT(*) AS struk
            FROM (SELECT #BULAN# AS bulan, #LOKASI# AS lokasi, #EMBER# AS ember
                  FROM #TABEL# o
                  #SARING#) t
            GROUP BY bulan, lokasi, ember""");

    /** Menempelkan potongan SQL. Bukan format printf -- SQL di sini ada yang berisi '%'. */
    private static String rakit(String pola) {
        return pola.replace("#UKURAN#",   UKURAN)
                   .replace("#SARING#",   SARING)
                   .replace("#EMBER#",    EMBER_CASE)
                   .replace("#BULAN#",    BULAN)
                   .replace("#LOKASI#",   LOKASI)
                   .replace("#KASIR#",    KASIR)
                   .replace("#TERMINAL#", TERMINAL)
                   .replace("#HARI#",     HARI)
                   .replace("#WIB#",      WIB);
    }

    private String pakai(String sql) {
        return sql.replace("#TABEL#", tabel).replace("#CONFIG#", tabelConfig);
    }

    /* ==========================================================
       lantai
       ==========================================================
       Finance memakai Floor sebagai sumbu utamanya, sementara pos_order hanya
       punya loc_name -- yang isinya satu nilai untuk seluruh gedung. Lantainya
       ada di nama terminal: JKTTHM-DL101 dan JKTTHM-ML102 keduanya Lantai 1,
       JKTTHM-DGF02 Lantai GF. Huruf pertama setelah tanda hubung menandai jenis
       terminal, bukan lantai, jadi yang dicari token GF atau L+angka.

       Diturunkan di Java, bukan SQL, supaya tidak perlu query keenam dan supaya
       terminal yang namanya tidak mengikuti pola langsung kelihatan sebagai
       "Tidak terpetakan" alih-alih diam-diam masuk lantai yang salah. */

    private static final Pattern POLA_LANTAI = Pattern.compile("L\\s*([1-9])");

    static String lantai(String terminal) {
        if (terminal == null || terminal.isBlank()) return TAK_TERPETAKAN;
        String t = terminal.trim().toUpperCase(Locale.ROOT);
        int garis = t.lastIndexOf('-');
        String kode = (garis >= 0 && garis + 1 < t.length()) ? t.substring(garis + 1) : t;
        if (kode.contains("GF")) return "Lantai GF";
        if (kode.contains("LG")) return "Lantai LG";
        if (kode.contains("UG")) return "Lantai UG";
        Matcher m = POLA_LANTAI.matcher(kode);
        if (m.find()) return "Lantai " + m.group(1);
        return TAK_TERPETAKAN;
    }

    /* ==========================================================
       bean
       ========================================================== */

    private final NamedParameterJdbcTemplate jdbc;
    private final String tabel;
    private final String tabelConfig;
    private final double batas;
    private final String satuan;
    private final double e1, e2, e3;

    private final Map<Integer, Snapshot>      isi    = new ConcurrentHashMap<>();
    private final Map<Integer, AtomicBoolean> sedang = new ConcurrentHashMap<>();

    /**
     * @param tabel       sumber utama. Nilai konfigurasi, bukan masukan pengguna.
     *                    Bawaannya nama tiga bagian karena jdbcSqlServer
     *                    tersambung ke SARINAHDB sementara pos_order ada di
     *                    SARINAH_ODOO.
     * @param tabelConfig POS_Config, untuk nama terminal kasir dan lantainya.
     * @param batas       durasi yang dianggap pencilan, dalam satuan kolomnya.
     *                    Bawaannya 30 menit: di berkas finance hanya 53 dari
     *                    84.156 struk (0,06%) yang melewatinya, dan yang
     *                    terlama 1.080 menit -- jelas struk yang lupa ditutup,
     *                    bukan pelanggan yang dilayani delapan belas jam.
     * @param ember       tiga ambang sebaran, dipisah koma.
     * @param satuan      label di layar: "menit" atau "detik".
     */
    public ScanTimeService(
            @Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc,
            @Value("${scantime.tabel:SARINAH_ODOO.dbo.pos_order}")  String tabel,
            @Value("${scantime.tabel-config:SARINAH_ODOO.dbo.POS_Config}") String tabelConfig,
            @Value("${scantime.batas:30}")       double batas,
            @Value("${scantime.ember:1,3,5}")    String ember,
            @Value("${scantime.satuan:menit}")   String satuan) {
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
        double[] bawaan = { batas / 30, batas / 10, batas / 6 };
        log.warn("scantime.ember tidak terbaca atau tidak menaik di bawah batas ({}), "
                + "dipakai {}/{}/{}.", ember, bawaan[0], bawaan[1], bawaan[2]);
        return bawaan;
    }

    public String satuan() { return satuan; }
    public double batas()  { return batas;  }
    public double[] ember() { return new double[] { e1, e2, e3 }; }

    /* ==========================================================
       baris agregat
       ========================================================== */

    /** Satu baris agregat. "kunci" isinya kasir, jam, hari, atau nama terminal. */
    public record Baris(int bulan, String lokasi, String kunci,
                        long strukSemua, double totalSemua,
                        long struk, double total,
                        double maks, double mins) {

        /** Yang melewati batas. Tidak ikut rata-rata, tapi tetap dicatat. */
        public long pencilan() { return strukSemua - struk; }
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

        List<Baris> kasir    = baris(Q_KASIR,    p);
        List<Baris> jam      = baris(Q_JAM,      p);
        List<Baris> hari     = baris(Q_HARI,     p);
        List<Baris> terminal = baris(Q_TERMINAL, p);

        List<Ember> sebaran = jdbc.query(pakai(Q_SEBARAN), p, (rs, n) -> new Ember(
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

    private List<Baris> baris(String sql, MapSqlParameterSource p) {
        return jdbc.query(pakai(sql), p, (rs, n) -> new Baris(
                rs.getInt("bulan"),
                rs.getString("lokasi"),
                rs.getString("kunci"),
                rs.getLong("struk_semua"),
                rs.getDouble("total_semua"),
                rs.getLong("struk"),
                rs.getDouble("total"),
                rs.getDouble("maks"),
                rs.getDouble("mins")));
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
        long struk = 0, strukSemua = 0;
        double total = 0, totalSemua = 0, maks = 0, mins = Double.MAX_VALUE;
        Set<String> kasir  = new HashSet<>();
        Set<String> lokasi = new HashSet<>();

        for (Baris b : s.kasir()) {
            if (!f.cocok(b)) continue;
            struk      += b.struk();
            total      += b.total();
            strukSemua += b.strukSemua();
            totalSemua += b.totalSemua();
            maks        = Math.max(maks, b.maks());
            if (b.strukSemua() > 0) {
                mins = Math.min(mins, b.mins());
                kasir.add(b.kunci());
            }
            lokasi.add(b.lokasi());
        }

        Set<String> lantai = new HashSet<>();
        for (Baris b : s.terminal()) {
            if (f.cocok(b) && b.strukSemua() > 0) lantai.add(lantai(b.kunci()));
        }

        /* Berapa persen struk yang selesai dalam e2 -- ambang "cepat". Diambil
           dari ember, satu-satunya tempat cacah per rentang tersedia. */
        long cepat = 0, semuaEmber = 0;
        for (Ember e : s.sebaran()) {
            if (!f.cocok(e)) continue;
            if (e.ember() <= 2) cepat += e.struk();
            semuaEmber += e.struk();
        }

        Map<String, Object> h = new LinkedHashMap<>();
        h.put("struk",       struk);
        h.put("struk_semua", strukSemua);
        h.put("rata",        struk == 0 ? 0d : total / struk);
        h.put("rata_semua",  strukSemua == 0 ? 0d : totalSemua / strukSemua);
        h.put("terlama",     maks);
        h.put("tercepat",    mins == Double.MAX_VALUE ? 0d : mins);
        h.put("jml_kasir",   kasir.size());
        h.put("jml_lokasi",  lokasi.size());
        h.put("jml_lantai",  lantai.size());
        h.put("pencilan",    strukSemua - struk);
        h.put("persen_cepat", semuaEmber == 0 ? 0d : cepat * 100.0 / semuaEmber);
        h.put("ambang_cepat", e2);
        return h;
    }

    /**
     * Tren per bulan, dua garis: tanpa pencilan dan apa adanya. Filter bulan
     * diabaikan -- bulan jadi sumbu.
     */
    public Map<String, Object> perBulan(Snapshot s, Filter f) {
        long[]   struk = new long[13],   strukSemua = new long[13];
        double[] total = new double[13], totalSemua = new double[13];

        for (Baris b : s.kasir()) {
            if (!f.cocokTanpaBulan(b)) continue;
            int m = b.bulan();
            if (m < 1 || m > 12) continue;
            struk[m]      += b.struk();
            total[m]      += b.total();
            strukSemua[m] += b.strukSemua();
            totalSemua[m] += b.totalSemua();
        }

        List<String> label  = new ArrayList<>();
        List<Double> nilai  = new ArrayList<>();
        List<Double> semua  = new ArrayList<>();
        List<Long>   cacah  = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            if (strukSemua[m] == 0) continue;
            label.add(NAMA_BULAN_PENDEK.get(m - 1));
            nilai.add(struk[m] == 0 ? 0d : total[m] / struk[m]);
            semua.add(totalSemua[m] / strukSemua[m]);
            cacah.add(strukSemua[m]);
        }

        /* Satu angka saja di grafik ini: rata-rata yang sudah bersih dari struk
           janggal. Dulu garisnya memakai angka cara finance dan batangnya angka
           bersih, dan dua garis yang bedanya 0,04 menit hanya membingungkan
           tanpa memberi tahu apa pun. Perbandingan dengan finance punya
           panelnya sendiri. */
        Map<String, Object> seri = new LinkedHashMap<>();
        seri.put("nama",  "Rata-rata lama pelayanan");
        seri.put("warna", "#2563EB");
        seri.put("nilai", nilai);

        Map<String, Object> h = new LinkedHashMap<>();
        h.put("label",      label);
        h.put("total",      nilai);
        h.put("seri",       List.of(seri));
        h.put("struk",      cacah);
        h.put("cara_finance", semua);
        return h;
    }

    /** Rata-rata durasi per jam buka, 00..23. Jam tanpa transaksi dilewati. */
    public List<Map<String, Object>> perJam(Snapshot s, Filter f) {
        return deret(s.jam(), f, 24, 0, i -> String.format("%02d:00", i));
    }

    /** Senin sampai Minggu, urut, bukan urut besar-kecil. */
    public List<Map<String, Object>> perHari(Snapshot s, Filter f) {
        return deret(s.hari(), f, 7, 0, NAMA_HARI::get);
    }

    /** Terminal kasir, diurutkan dari yang paling lambat. */
    public List<Map<String, Object>> perTerminal(Snapshot s, Filter f, int minStruk, int batasBaris) {
        return kumpulkan(s.terminal(), f, Baris::kunci, minStruk, batasBaris, true);
    }

    /** Per lantai, sumbu yang dipakai finance. Diturunkan dari nama terminal. */
    public List<Map<String, Object>> perLantai(Snapshot s, Filter f) {
        List<Map<String, Object>> hasil =
                kumpulkan(s.terminal(), f, b -> lantai(b.kunci()), 0, 99, false);
        hasil.sort(Comparator.comparing(x -> String.valueOf(x.get("label"))));
        return hasil;
    }

    /** Ringkas per lokasi. Semua lokasi tampil, tanpa ambang minimal. */
    public List<Map<String, Object>> perLokasi(Snapshot s, Filter f) {
        return kumpulkan(s.kasir(), f, Baris::lokasi, 0, 99, true);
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
                "Di bawah " + bulat(e1) + " menit",
                bulat(e1) + " sampai " + bulat(e2) + " menit",
                bulat(e2) + " sampai " + bulat(e3) + " menit",
                bulat(e3) + " sampai " + bulat(batas) + " menit",
                "Lebih dari " + bulat(batas) + " menit"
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

    /** Deret berindeks tetap: jam 0..23, hari 0..6. Kuncinya angka dalam teks. */
    private List<Map<String, Object>> deret(List<Baris> sumber, Filter f, int n, int minStruk,
                                            java.util.function.IntFunction<String> nama) {
        long[]   struk = new long[n],   strukSemua = new long[n];
        double[] total = new double[n], totalSemua = new double[n];
        double[] maks  = new double[n], mins       = new double[n];
        java.util.Arrays.fill(mins, Double.MAX_VALUE);

        for (Baris b : sumber) {
            if (!f.cocok(b)) continue;
            int i = angka(b.kunci(), -1);
            if (i < 0 || i >= n) continue;
            struk[i]      += b.struk();
            total[i]      += b.total();
            strukSemua[i] += b.strukSemua();
            totalSemua[i] += b.totalSemua();
            maks[i]        = Math.max(maks[i], b.maks());
            if (b.strukSemua() > 0) mins[i] = Math.min(mins[i], b.mins());
        }

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (strukSemua[i] <= minStruk) continue;
            hasil.add(sel(nama.apply(i), struk[i], strukSemua[i],
                    struk[i] == 0 ? 0d : total[i] / struk[i],
                    totalSemua[i] / strukSemua[i],
                    maks[i], mins[i] == Double.MAX_VALUE ? 0d : mins[i]));
        }
        return hasil;
    }

    private List<Map<String, Object>> kumpulkan(List<Baris> sumber, Filter f,
                                                java.util.function.Function<Baris, String> kunci,
                                                int minStruk, int batasBaris, boolean urutLambat) {
        Map<String, long[]>   cacah = new LinkedHashMap<>();
        Map<String, double[]> nilai = new LinkedHashMap<>();

        for (Baris b : sumber) {
            if (!f.cocok(b) || b.strukSemua() == 0) continue;
            String k = kunci.apply(b);
            long[] c = cacah.computeIfAbsent(k, x -> new long[2]);
            c[0] += b.struk();
            c[1] += b.strukSemua();
            double[] v = nilai.computeIfAbsent(k, x -> new double[] { 0, 0, 0, Double.MAX_VALUE });
            v[0] += b.total();
            v[1] += b.totalSemua();
            v[2]  = Math.max(v[2], b.maks());
            v[3]  = Math.min(v[3], b.mins());
        }

        List<Map<String, Object>> hasil = new ArrayList<>();
        for (var e : cacah.entrySet()) {
            long n = e.getValue()[0], semua = e.getValue()[1];
            if (semua < minStruk) continue;
            double[] v = nilai.get(e.getKey());
            hasil.add(sel(e.getKey(), n, semua,
                    n == 0 ? 0d : v[0] / n, v[1] / semua,
                    v[2], v[3] == Double.MAX_VALUE ? 0d : v[3]));
        }
        if (urutLambat) {
            hasil.sort(Comparator.comparingDouble(x -> -((Number) x.get("nilai")).doubleValue()));
        }
        return hasil.size() > batasBaris ? new ArrayList<>(hasil.subList(0, batasBaris)) : hasil;
    }

    private static Map<String, Object> sel(String label, long struk, long strukSemua,
                                           double rata, double rataSemua,
                                           double terlama, double tercepat) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label",       label);
        m.put("struk",       struk);
        m.put("struk_semua", strukSemua);
        m.put("nilai",       rata);
        m.put("rata_semua",  rataSemua);
        m.put("terlama",     terlama);
        m.put("tercepat",    tercepat);
        m.put("pencilan",    strukSemua - struk);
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
