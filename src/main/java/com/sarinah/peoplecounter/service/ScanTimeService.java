package com.sarinah.peoplecounter.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Lama pelayanan kasir, dari SARINAH_ODOO.dbo.pos_order di SQL Server.
 *
 * Tabel itu salinan view vw_POS_Order milik Odoo, diisi sp_SyncOdoo. Jadi
 * data di sini SEBARU SINKRONISASI TERAKHIR prosedur itu -- tidak lebih baru.
 * Supaya keterlambatan sync kelihatan, setiap pemuatan juga mencatat jam
 * transaksi paling akhir yang ada, dan itu ditampilkan di layar.
 *
 * Kolom scan_time_min_timee_order berisi MENIT, dari scan barang pertama
 * sampai transaksi dibayar. Struk yang melewati batas (bawaannya 30 menit)
 * adalah struk yang dibuka lalu ditinggalkan; tidak dihitung dalam rata-rata,
 * tapi jumlahnya tetap dicatat.
 *
 * SATU QUERY PER TAHUN, DISEGARKAN TIAP 15 MENIT
 * Diambil pada grain bulan x lokasi x POS x kasir x hari x jam, dan semua
 * panel serta semua kombinasi filter dihitung di memori dari situ. Tahun
 * berjalan disegarkan di latar belakang setiap 15 menit (scantime.segar-menit)
 * selama tab ini pernah dibuka sejak aplikasi start; tahun yang sudah lewat
 * cukup enam jam sekali karena datanya tidak berubah lagi. Selama penyegaran
 * berjalan, pengguna tetap mendapat data sebelumnya -- tidak ada yang menunggu.
 *
 * Export Excel membaca per struk langsung dari tabel, jadi selalu ikut sync
 * terakhir. Hanya satu export yang boleh jalan sekaligus.
 */
@Service
public class ScanTimeService {

    private static final Logger log = LoggerFactory.getLogger(ScanTimeService.class);

    private static final Duration UMUR_TAHUN_LALU = Duration.ofHours(6);
    private static final String KOSONG = "-";

    /* ==========================================================
       SQL -- dialek T-SQL (SQL Server)
       ==========================================================
       date_order di SARINAH_ODOO tersimpan dalam UTC -- sp_SyncOdoo sendiri
       menulis dateadd(HH,7,date_order) saat mencatat jam sync. Jadi digeser
       +7 jam untuk WIB, dan batas tanggal di WHERE digeser -7 jam supaya
       indeks date_order (kalau ada) tetap terpakai.

       Hari: 1 Januari 1900 jatuh pada Senin, jadi sisa bagi tujuh memberi
       0 = Senin .. 6 = Minggu. Sengaja tidak memakai DATEPART(WEEKDAY), yang
       hasilnya ikut setelan DATEFIRST tiap koneksi.

       Semua kolom turunan dihitung di subquery, dan GROUP BY di luar hanya
       menyebut nama kolomnya. Jangan pernah menaruh parameter (:e1 dan
       kawan-kawan) di dalam GROUP BY: NamedParameterJdbcTemplate memberi tiap
       kemunculan tanda tanya sendiri, dan SQL Server lalu menganggap ekspresi
       di SELECT dan di GROUP BY berbeda -- galat 8120. */

    private static final String KOLOM_DASAR = """
            DATEADD(HOUR, 7, o.date_order)                                AS waktu,
            ISNULL(NULLIF(LTRIM(RTRIM(o.loc_name)), ''), '-')            AS lokasi,
            ISNULL(NULLIF(LTRIM(RTRIM(c.name)), ''), '-')                AS pos,
            ISNULL(NULLIF(LTRIM(RTRIM(o.cashier)), ''), '-')             AS kasir,
            CAST(o.scan_time_min_timee_order AS float)                   AS v""";

    private static final String SARING = """
            WHERE o.state IN ('done', 'paid', 'invoiced')
              AND o.date_order >= :awal
              AND o.date_order <  :akhir
              AND o.scan_time_min_timee_order > 0""";

    /** Grain untuk dashboard. Ember sebaran ikut dihitung di sini sebagai agregat.
        Lokasi tidak melipatgandakan baris: satu POS hanya ada di satu lokasi. */
    private static final String Q_GRAIN = """
            SELECT bulan, lokasi, pos, kasir, hari, jam,
                   COUNT(*)                                                   AS n_semua,
                   SUM(CASE WHEN v <= :batas THEN 1 ELSE 0 END)               AS n,
                   SUM(CASE WHEN v <= :batas THEN v ELSE 0 END)               AS total,
                   MAX(v)                                                     AS maks,
                   MIN(v)                                                     AS mins,
                   SUM(CASE WHEN v <= :e1 THEN 1 ELSE 0 END)                  AS b1,
                   SUM(CASE WHEN v >  :e1 AND v <= :e2 THEN 1 ELSE 0 END)     AS b2,
                   SUM(CASE WHEN v >  :e2 AND v <= :e3 THEN 1 ELSE 0 END)     AS b3,
                   SUM(CASE WHEN v >  :e3 AND v <= :batas THEN 1 ELSE 0 END)  AS b4,
                   MAX(waktu)                                                 AS terakhir
            FROM (SELECT DATEPART(MONTH, waktu)                   AS bulan,
                         lokasi, pos, kasir,
                         DATEDIFF(DAY, '19000101', waktu) % 7      AS hari,
                         DATEPART(HOUR, waktu)                    AS jam,
                         v, waktu
                  FROM (SELECT #KOLOM#
                        FROM #SUMBER# o
                        LEFT JOIN #POS# c ON c.id = o.config_id
                        #SARING#) a) t
            GROUP BY bulan, lokasi, pos, kasir, hari, jam""";

    /** Per struk, untuk export. Filter lokasi, POS, dan kasir disisipkan bila dipilih. */
    private static final String Q_DETAIL = """
            SELECT waktu, lokasi, pos, kasir, struk, v
            FROM (SELECT #KOLOM#,
                         o.pos_reference AS struk,
                         o.date_order    AS urut
                  FROM #SUMBER# o
                  LEFT JOIN #POS# c ON c.id = o.config_id
                  #SARING#) t
            WHERE 1 = 1 #TAMBAHAN#
            ORDER BY urut""";

    /* Dirakit dengan replace, bukan String.formatted: SQL dan printf jangan
       sampai bertemu -- pernah meledak gara-gara satu tanda persen. */
    private String rakit(String pola) {
        return pola.replace("#KOLOM#",  KOLOM_DASAR)
                   .replace("#SARING#", SARING)
                   .replace("#SUMBER#", sumber)
                   .replace("#POS#",    tabelPos);
    }

    /* ==========================================================
       lantai
       ==========================================================
       Odoo tidak menyimpan lantai; yang ada nama POS-nya. Kode lantai ada di
       bagian setelah tanda hubung: JKTTHM-DL101 dan JKTTHM-ML102 sama-sama
       Floor 1, JKTTHM-DGF02 Floor GF. Huruf pertama (D/M) jenis mesin, bukan
       lantai. Diuji terhadap kolom Floor di tarikan finance: cocok untuk
       semua POS kecuali JKTTHM-R01, yang namanya tidak memuat kode lantai.
       Labelnya sama dengan tab Lokasi & Lantai. */

    private static final java.util.regex.Pattern POLA_LANTAI =
            java.util.regex.Pattern.compile("L\\s*([1-9])");

    static String lantai(String pos) {
        if (pos == null || pos.isBlank()) return KOSONG;
        String t = pos.trim().toUpperCase(java.util.Locale.ROOT);
        int garis = t.lastIndexOf('-');
        String kode = (garis >= 0 && garis + 1 < t.length()) ? t.substring(garis + 1) : t;
        if (kode.contains("GF")) return "Floor GF";
        if (kode.contains("LG")) return "Floor LG";
        if (kode.contains("UG")) return "Floor UG";
        java.util.regex.Matcher m = POLA_LANTAI.matcher(kode);
        return m.find() ? "Floor " + m.group(1) : KOSONG;
    }

    /* ==========================================================
       bean
       ========================================================== */

    private final NamedParameterJdbcTemplate jdbc;
    private final String sumber;
    private final String tabelPos;
    private final double batas;
    private final double e1, e2, e3;
    private final Duration umurTahunIni;

    private final Map<Integer, Snapshot>      isi    = new ConcurrentHashMap<>();
    private final Map<Integer, AtomicBoolean> sedang = new ConcurrentHashMap<>();
    private final Semaphore jalurExport = new Semaphore(1);

    /**
     * @param sumber      salinan pos_order di SQL Server. Nama tiga bagian karena
     *                    koneksi jdbcSqlServer tersambung ke SARINAHDB.
     * @param tabelPos    POS_Config, untuk nama POS.
     * @param batas       menit; di atasnya struk dianggap ditinggalkan.
     * @param ember       tiga ambang sebaran dalam menit, dipisah koma.
     * @param segarMenit  umur data tahun berjalan sebelum diambil ulang.
     */
    public ScanTimeService(
            @Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc,
            @Value("${scantime.sumber:SARINAH_ODOO.dbo.pos_order}")    String sumber,
            @Value("${scantime.tabel-pos:SARINAH_ODOO.dbo.POS_Config}") String tabelPos,
            @Value("${scantime.batas:30}")        double batas,
            @Value("${scantime.ember:1,3,5}")     String ember,
            @Value("${scantime.segar-menit:15}")  long segarMenit) {
        this.jdbc         = jdbc;
        this.sumber       = sumber;
        this.tabelPos     = tabelPos;
        this.batas        = batas;
        this.umurTahunIni = Duration.ofMinutes(Math.max(1, segarMenit));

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
        log.warn("scantime.ember tidak terbaca atau tidak menaik di bawah batas ({}), dipakai 1/3/5.",
                ember);
        return new double[] { 1, 3, 5 };
    }

    public double batas()   { return batas; }
    public double cepat()   { return e2; }
    public double[] ember() { return new double[] { e1, e2, e3 }; }

    /* ==========================================================
       data
       ========================================================== */

    /** Satu baris grain: bulan x lokasi x POS x kasir x hari x jam. Lantai ikut POS. */
    public record Baris(int bulan, String lokasi, String lantai, String pos, String kasir, int hari, int jam,
                        long nSemua, long n, double total, double maks, double mins,
                        long b1, long b2, long b3, long b4) {
        long janggal() { return nSemua - n; }
    }

    /**
     * @param terakhir jam (WIB) transaksi paling akhir di salinan -- seberapa
     *                 baru sync sp_SyncOdoo. null kalau tahun itu kosong.
     */
    public record Snapshot(int tahun, List<Baris> baris, LocalDateTime terakhir,
                           LocalDateTime diambil, long detik, Duration umur) {
        boolean basi() {
            return Duration.between(diambil, LocalDateTime.now()).compareTo(umur) > 0;
        }
    }

    private Duration umur(int tahun) {
        return tahun >= LocalDateTime.now().getYear() ? umurTahunIni : UMUR_TAHUN_LALU;
    }

    public Snapshot snapshot(int tahun, boolean paksa) {
        Snapshot ada = isi.get(tahun);
        if (ada == null) return muat(tahun, false);    // memori kosong -- terpaksa menunggu
        if (paksa || ada.basi()) segarkanDiLatar(tahun);
        return ada;                                     // selama disegarkan, data lama tetap dipakai
    }

    /**
     * Tahun berjalan disegarkan sendiri, tanpa menunggu ada yang membuka tab.
     * Hanya kalau tahun itu sudah pernah dimuat sejak aplikasi start -- kalau
     * tab ini tidak pernah dibuka, SQL Server tidak perlu ditanya apa-apa.
     */
    @org.springframework.scheduling.annotation.Scheduled(
            initialDelayString = "${scantime.jeda-awal-ms:120000}",
            fixedDelayString   = "${scantime.segar-ms:900000}")
    public void segarkanTahunIni() {
        int tahun = LocalDateTime.now().getYear();
        if (isi.containsKey(tahun)) segarkanDiLatar(tahun);
    }

    private synchronized Snapshot muat(int tahun, boolean paksa) {
        Snapshot lagi = isi.get(tahun);
        if (!paksa && lagi != null && !lagi.basi()) return lagi;

        long t0 = System.currentTimeMillis();
        LocalDateTime[] akhir = { null };
        List<Baris> baris = jdbc.query(rakit(Q_GRAIN), param(tahun, null), (rs, i) -> {
            Timestamp t = rs.getTimestamp("terakhir");
            if (t != null) {
                LocalDateTime w = t.toLocalDateTime();
                if (akhir[0] == null || w.isAfter(akhir[0])) akhir[0] = w;
            }
            return new Baris(
                rs.getInt("bulan"), rs.getString("lokasi"), lantai(rs.getString("pos")),
                rs.getString("pos"), rs.getString("kasir"),
                rs.getInt("hari"), rs.getInt("jam"),
                rs.getLong("n_semua"), rs.getLong("n"), rs.getDouble("total"),
                rs.getDouble("maks"), rs.getDouble("mins"),
                rs.getLong("b1"), rs.getLong("b2"), rs.getLong("b3"), rs.getLong("b4"));
        });

        long detik = (System.currentTimeMillis() - t0) / 1000;
        Snapshot baru = new Snapshot(tahun, baris, akhir[0], LocalDateTime.now(), detik, umur(tahun));
        isi.put(tahun, baru);
        log.info("Lama pelayanan {}: {} baris grain dalam {} detik, transaksi terakhir {}",
                tahun, baris.size(), detik, akhir[0]);
        return baru;
    }

    private void segarkanDiLatar(int tahun) {
        AtomicBoolean kunci = sedang.computeIfAbsent(tahun, t -> new AtomicBoolean(false));
        if (!kunci.compareAndSet(false, true)) return;
        CompletableFuture.runAsync(() -> {
            try {
                muat(tahun, true);      // data lama baru diganti setelah yang baru siap
            } catch (Exception e) {
                log.warn("Penyegaran lama pelayanan {} gagal: {}", tahun, akar(e));
            } finally {
                kunci.set(false);
            }
        });
    }

    /** Batas tanggal digeser -7 jam karena date_order tersimpan dalam UTC. */
    private MapSqlParameterSource param(int tahun, Integer bulan) {
        LocalDateTime awal  = bulan == null ? LocalDateTime.of(tahun, 1, 1, 0, 0)
                                            : LocalDateTime.of(tahun, bulan, 1, 0, 0);
        LocalDateTime akhir = bulan == null ? awal.plusYears(1) : awal.plusMonths(1);
        return new MapSqlParameterSource()
                .addValue("awal",  Timestamp.valueOf(awal.minusHours(7)))
                .addValue("akhir", Timestamp.valueOf(akhir.minusHours(7)))
                .addValue("batas", batas)
                .addValue("e1", e1)
                .addValue("e2", e2)
                .addValue("e3", e3);
    }

    /* ==========================================================
       filter
       ========================================================== */

    public record Filter(Integer bulan, String lokasi, String lantai, String pos, String kasir) {

        private static boolean kosong(String s) { return s == null || s.isBlank(); }

        private boolean bulanCocok(Baris b)  { return bulan == null || b.bulan() == bulan; }
        private boolean lokasiCocok(Baris b) { return kosong(lokasi) || lokasi.equals(b.lokasi()); }
        private boolean lantaiCocok(Baris b) { return kosong(lantai) || lantai.equals(b.lantai()); }
        private boolean posCocok(Baris b)    { return kosong(pos)    || pos.equals(b.pos()); }
        private boolean kasirCocok(Baris b)  { return kosong(kasir)  || kasir.equals(b.kasir()); }

        /** Untuk export, yang lantainya baru diketahui per baris. */
        boolean lantaiCocok(String posBaris) { return kosong(lantai) || lantai.equals(ScanTimeService.lantai(posBaris)); }

        boolean cocok(Baris b) {
            return bulanCocok(b) && cocokTanpaBulan(b);
        }

        boolean cocokTanpaBulan(Baris b) {
            return lokasiCocok(b) && lantaiCocok(b) && posCocok(b) && kasirCocok(b);
        }

        /* Untuk mengisi tiap daftar pilihan: semua filter kecuali dirinya
           sendiri, supaya daftar saling menyempit tanpa mengunci diri. */
        boolean cocokTanpaLokasi(Baris b) { return bulanCocok(b) && lantaiCocok(b) && posCocok(b) && kasirCocok(b); }
        boolean cocokTanpaLantai(Baris b) { return bulanCocok(b) && lokasiCocok(b) && posCocok(b) && kasirCocok(b); }
        boolean cocokTanpaPos(Baris b)    { return bulanCocok(b) && lokasiCocok(b) && lantaiCocok(b) && kasirCocok(b); }
        boolean cocokTanpaKasir(Baris b)  { return bulanCocok(b) && lokasiCocok(b) && lantaiCocok(b) && posCocok(b); }
    }

    /* ==========================================================
       panel
       ========================================================== */

    /** Penampung jumlah-jumlah yang bisa dijumlahkan di rollup mana pun. */
    private static final class Kumpul {
        long nSemua, n, b1, b2, b3, b4;
        double total, maks, mins = Double.MAX_VALUE;

        void tambah(Baris b) {
            nSemua += b.nSemua();
            n      += b.n();
            total  += b.total();
            maks    = Math.max(maks, b.maks());
            if (b.nSemua() > 0) mins = Math.min(mins, b.mins());
            b1 += b.b1(); b2 += b.b2(); b3 += b.b3(); b4 += b.b4();
        }

        double rata()    { return n == 0 ? 0d : total / n; }
        long   janggal() { return nSemua - n; }
        double tercepat(){ return mins == Double.MAX_VALUE ? 0d : mins; }

        Map<String, Object> sel(String label) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label",    label);
            m.put("struk",    nSemua);
            m.put("nilai",    rata());
            m.put("tercepat", tercepat());
            m.put("terlama",  maks);
            m.put("janggal",  janggal());
            return m;
        }
    }

    public Map<String, Object> ringkasan(Snapshot s, Filter f) {
        Kumpul k = new Kumpul();
        Set<String> kasir = new HashSet<>();
        Set<String> pos   = new HashSet<>();
        for (Baris b : s.baris()) {
            if (!f.cocok(b)) continue;
            k.tambah(b);
            kasir.add(b.kasir());
            pos.add(b.pos());
        }
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("rata",      k.rata());
        h.put("cepat",     k.nSemua == 0 ? 0d : (k.b1 + k.b2) * 100.0 / k.nSemua);
        h.put("struk",     k.nSemua);
        h.put("janggal",   k.janggal());
        h.put("jml_kasir", kasir.size());
        h.put("jml_pos",   pos.size());
        return h;
    }

    /** Per bulan. Filter bulan diabaikan -- bulan jadi sumbunya. */
    public Map<String, Object> perBulan(Snapshot s, Filter f) {
        Kumpul[] k = baru(13);
        for (Baris b : s.baris()) {
            if (f.cocokTanpaBulan(b) && b.bulan() >= 1 && b.bulan() <= 12) k[b.bulan()].tambah(b);
        }
        List<String> label = new ArrayList<>();
        List<Double> nilai = new ArrayList<>();
        for (int m = 1; m <= 12; m++) {
            if (k[m].nSemua == 0) continue;
            label.add(NAMA_BULAN.get(m - 1));
            nilai.add(k[m].rata());
        }
        Map<String, Object> seri = new LinkedHashMap<>();
        seri.put("nama",  "Rata-rata");
        seri.put("warna", "#2563EB");
        seri.put("nilai", nilai);

        Map<String, Object> h = new LinkedHashMap<>();
        h.put("label", label);
        h.put("total", nilai);
        h.put("seri",  List.of(seri));
        return h;
    }

    /**
     * Per 2 jam: 08.00–10.00, 10.00–12.00, dan seterusnya. Per jam terlalu
     * rapat untuk dibaca dan jam-jam sepi dengan sedikit transaksi terlihat
     * ekstrem; per 2 jam polanya lebih jelas.
     *
     * Rentang dengan kurang dari MIN_PER_JAM transaksi tidak ditampilkan: dua
     * struk dini hari bisa menghasilkan batang terpanjang dan terbaca sebagai
     * jam terburuk, padahal hanya kebetulan.
     */
    public List<Map<String, Object>> perJam(Snapshot s, Filter f) {
        Kumpul[] k = baru(12);
        for (Baris b : s.baris()) {
            if (f.cocok(b) && b.jam() >= 0 && b.jam() < 24) k[b.jam() / 2].tambah(b);
        }
        List<Map<String, Object>> h = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            if (k[i].nSemua < MIN_PER_JAM) continue;
            h.add(k[i].sel(String.format("%02d.00 – %02d.00", i * 2, i * 2 + 2)));
        }
        return h;
    }

    public List<Map<String, Object>> perHari(Snapshot s, Filter f) {
        Kumpul[] k = baru(7);
        for (Baris b : s.baris()) {
            if (f.cocok(b) && b.hari() >= 0 && b.hari() < 7) k[b.hari()].tambah(b);
        }
        List<Map<String, Object>> h = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            if (k[i].nSemua > 0) h.add(k[i].sel(NAMA_HARI.get(i)));
        }
        return h;
    }

    /** Per POS, urut nama, beserta lantainya. */
    public List<Map<String, Object>> perPos(Snapshot s, Filter f) {
        List<Map<String, Object>> h = kelompok(s, f, Baris::pos);
        for (Map<String, Object> m : h) m.put("lantai", lantai(String.valueOf(m.get("label"))));
        return h;
    }

    public List<Map<String, Object>> sebaran(Snapshot s, Filter f) {
        Kumpul k = new Kumpul();
        for (Baris b : s.baris()) if (f.cocok(b)) k.tambah(b);

        long[] isiEmber = { k.b1, k.b2, k.b3, k.b4, k.janggal() };
        /* Rentang dan artinya, supaya tidak perlu menebak apa maksud angkanya.
           Rentang ikut scantime.ember dan scantime.batas. */
        String[] label = {
                "Di bawah " + bulat(e1) + " menit",
                bulat(e1) + " – " + bulat(e2) + " menit",
                bulat(e2) + " – " + bulat(e3) + " menit",
                bulat(e3) + " – " + bulat(batas) + " menit",
                "Lebih dari " + bulat(batas) + " menit"
        };
        String[] arti = { "Sangat cepat", "Cepat", "Sedang", "Lama", "Tidak wajar, tak dihitung" };
        List<Map<String, Object>> h = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label",  label[i]);
            m.put("sub",    arti[i]);
            m.put("struk",  isiEmber[i]);
            m.put("nilai",  isiEmber[i]);
            m.put("persen", k.nSemua == 0 ? 0d : isiEmber[i] * 100.0 / k.nSemua);
            h.add(m);
        }
        return h;
    }

    public List<String> daftarLokasi(Snapshot s, Filter f) {
        Set<String> h = new TreeSet<>();
        for (Baris b : s.baris()) if (f.cocokTanpaLokasi(b)) h.add(b.lokasi());
        return new ArrayList<>(h);
    }

    public List<String> daftarLantai(Snapshot s, Filter f) {
        Set<String> h = new TreeSet<>();
        for (Baris b : s.baris()) if (f.cocokTanpaLantai(b)) h.add(b.lantai());
        return new ArrayList<>(h);
    }

    public List<String> daftarPos(Snapshot s, Filter f) {
        Set<String> h = new TreeSet<>();
        for (Baris b : s.baris()) if (f.cocokTanpaPos(b)) h.add(b.pos());
        return new ArrayList<>(h);
    }

    public List<String> daftarKasir(Snapshot s, Filter f) {
        Set<String> h = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Baris b : s.baris()) if (f.cocokTanpaKasir(b)) h.add(b.kasir());
        return new ArrayList<>(h);
    }

    private List<Map<String, Object>> kelompok(Snapshot s, Filter f, Function<Baris, String> kunci) {
        Map<String, Kumpul> m = new LinkedHashMap<>();
        for (Baris b : s.baris()) {
            if (f.cocok(b)) m.computeIfAbsent(kunci.apply(b), x -> new Kumpul()).tambah(b);
        }
        List<Map<String, Object>> h = new ArrayList<>();
        m.forEach((nama, k) -> h.add(k.sel(nama)));
        h.sort(Comparator.comparing(x -> String.valueOf(x.get("label")), String.CASE_INSENSITIVE_ORDER));
        return h;
    }

    private static Kumpul[] baru(int n) {
        Kumpul[] k = new Kumpul[n];
        for (int i = 0; i < n; i++) k[i] = new Kumpul();
        return k;
    }

    /* ==========================================================
       export Excel
       ========================================================== */

    /** Dilempar kalau export lain masih berjalan. */
    public static class SedangSibuk extends RuntimeException {
        SedangSibuk() { super("Export lain sedang berjalan. Coba lagi sebentar."); }
    }

    /** Tujuan tulis yang baru dibuka setelah query terbukti berhasil. */
    @FunctionalInterface
    public interface Keluaran {
        OutputStream buka() throws IOException;
    }

    /* Letak kolom di sheet detail -- dirujuk rumus di sheet ringkasan. */
    private static final String SHEET_DETAIL   = "Detail Struk";
    private static final String SHEET_RINGKAS  = "Rata-rata per Kasir";
    private static final String[] KOLOM_DETAIL = {
            "Tanggal", "Waktu", "Hari", "Jam", "Lokasi", "Lantai", "POS", "Kasir",
            "No. Struk", "Lama (menit)", "> batas" };
    private static final int KOL_KASIR = 7;    // H
    private static final int KOL_LAMA  = 9;    // J

    /** Penampung angka satu kasir, untuk nilai cache rumus di sheet ringkasan. */
    private static final class AngkaKasir {
        final String nama;
        long semua, janggal;
        double totalDihitung;
        AngkaKasir(String nama) { this.nama = nama; }
    }

    /**
     * Menulis Excel dua sheet, langsung dari tabel salinan:
     *
     *   1. "Rata-rata per Kasir" -- ditaruh paling depan. Tiap angka berupa
     *      RUMUS yang merujuk sheet detail (COUNTIFS/SUMIFS), jadi cara
     *      hitungnya kelihatan dan bisa diperiksa sendiri: rata-rata = total
     *      menit dihitung / transaksi dihitung, struk di atas batas tidak
     *      dihitung. Urut nama kasir, bukan urut cepat-lambat.
     *   2. "Detail Struk" -- satu baris per struk.
     *
     * Urutannya disengaja: query dijalankan DULU, baru keluaran dibuka. Kalau
     * database menolak query-nya, belum ada satu bita pun yang terkirim, jadi
     * yang diterima pengguna pesan galat yang jelas -- bukan berkas rusak.
     *
     * Dibaca baris demi baris dengan fetch size 5.000, bukan jdbc.query biasa
     * yang menampung semuanya: setahun transaksi semua toko bisa ratusan ribu
     * baris. Sheet detail ditulis lebih dulu sambil menjumlah per kasir; sheet
     * ringkasan menyusul, dan posisi tab-nya diatur ke depan.
     */
    public void export(int tahun, Filter f, Keluaran keluaran) throws IOException {
        if (!jalurExport.tryAcquire()) throw new SedangSibuk();
        try {
            DataSource ds = jdbc.getJdbcTemplate().getDataSource();
            if (ds == null) throw new GagalBaca(new IllegalStateException("Koneksi SQL Server tidak tersedia."));

            List<Object> nilai = new ArrayList<>();
            String sql = sqlDetail(tahun, f, nilai);

            try (Connection c = ds.getConnection()) {
                boolean semula = c.getAutoCommit();
                c.setAutoCommit(false);
                try (PreparedStatement st = c.prepareStatement(sql)) {
                    for (int i = 0; i < nilai.size(); i++) st.setObject(i + 1, nilai.get(i));
                    st.setFetchSize(5_000);

                    try (ResultSet rs = st.executeQuery();
                         ExcelAliran x = new ExcelAliran(keluaran.buka())) {
                        Map<String, AngkaKasir> perKasir = tulisDetail(x, rs, f);
                        tulisRingkasan(x, perKasir, tahun, f);
                    }
                } finally {
                    try { c.rollback(); }            catch (Exception ignored) { /* hanya baca */ }
                    try { c.setAutoCommit(semula); } catch (Exception ignored) { /* kembali ke pool */ }
                }
            } catch (java.sql.SQLException e) {
                throw new GagalBaca(e);
            }
        } finally {
            jalurExport.release();
        }
    }

    /**
     * Sheet detail. Mengembalikan angka per kasir untuk sheet ringkasan.
     *
     * Peta kasir sengaja TIDAK peka huruf besar-kecil, karena COUNTIFS di
     * Excel juga tidak: "Budi" dan "BUDI" dihitung Excel sebagai satu orang,
     * jadi angka cache-nya harus begitu juga.
     */
    Map<String, AngkaKasir> tulisDetail(ExcelAliran x, ResultSet rs, Filter f)
            throws IOException, java.sql.SQLException {
        Map<String, AngkaKasir> perKasir = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        x.sheet(SHEET_DETAIL, 1, new int[] { 12, 10, 9, 6, 20, 10, 24, 26, 26, 12, 10 });
        x.baris();
        for (String k : KOLOM_DETAIL) x.teks(k.equals("> batas") ? "> " + bulat(batas) + " mnt" : k);
        x.judul();

        while (rs.next()) {
            /* Lantai tidak ada di database, jadi disaring di sini, bukan di WHERE. */
            String pos = rs.getString("pos");
            if (!f.lantaiCocok(pos)) continue;
            if (x.jumlahBaris() >= ExcelAliran.BARIS_MAKS) {
                x.baris().teks("Dipotong: melebihi batas baris Excel. "
                        + "Pilih bulan atau POS untuk mempersempit.").selesai();
                break;
            }
            LocalDateTime w = rs.getTimestamp("waktu").toLocalDateTime();
            double v = rs.getDouble("v");
            String kasir = rs.getString("kasir");
            x.baris().tanggal(w).jam(w)
                     .teks(NAMA_HARI.get(w.getDayOfWeek().getValue() - 1))
                     .angka(w.getHour())
                     .teks(rs.getString("lokasi"))
                     .teks(lantai(pos))
                     .teks(pos)
                     .teks(kasir)
                     .teks(rs.getString("struk"))
                     .desimal(v)
                     .teks(v > batas ? "Ya" : "")
                     .selesai();

            AngkaKasir a = perKasir.computeIfAbsent(kasir == null ? KOSONG : kasir, AngkaKasir::new);
            a.semua++;
            if (v > batas) a.janggal++;
            else           a.totalDihitung += v;
        }
        return perKasir;
    }

    /** Sheet ringkasan: satu baris per kasir, semua angka berupa rumus. */
    void tulisRingkasan(ExcelAliran x, Map<String, AngkaKasir> perKasir, int tahun, Filter f)
            throws IOException {
        String d = ExcelAliran.rujuk(SHEET_DETAIL);
        String kolKasir = "%s$%s:$%s".formatted(d, ExcelAliran.kolom(KOL_KASIR), ExcelAliran.kolom(KOL_KASIR));
        String kolLama  = "%s$%s:$%s".formatted(d, ExcelAliran.kolom(KOL_LAMA),  ExcelAliran.kolom(KOL_LAMA));
        String b = bulat(batas);

        x.sheet(SHEET_RINGKAS, 0, new int[] { 30, 12, 16, 16, 18, 16, 16 });
        x.baris().teks("Kasir").teks("Transaksi").teks("> " + b + " mnt (tidak dihitung)")
                 .teks("Transaksi dihitung").teks("Total menit dihitung")
                 .teks("Rata-rata (menit)").teks("Rata-rata (mnt:dtk)").judul();

        long tSemua = 0, tJanggal = 0;
        double tTotal = 0;
        int pertama = 2;
        for (AngkaKasir a : perKasir.values()) {
            int r = x.jumlahBaris() + 1;
            String krit = kriteria("$A" + r, a.nama);
            long dihitung = a.semua - a.janggal;
            double rata = dihitung == 0 ? Double.NaN : a.totalDihitung / dihitung;

            x.baris().teks(a.nama)
             .rumus("COUNTIFS(" + kolKasir + "," + krit + ")", a.semua, ExcelAliran.RIBUAN)
             .rumus("COUNTIFS(" + kolKasir + "," + krit + "," + kolLama + ",\">" + b + "\")",
                    a.janggal, ExcelAliran.RIBUAN)
             .rumus("B" + r + "-C" + r, dihitung, ExcelAliran.RIBUAN)
             .rumus("SUMIFS(" + kolLama + "," + kolKasir + "," + krit + "," + kolLama + ",\"<=" + b + "\")",
                    a.totalDihitung, ExcelAliran.DESIMAL)
             .rumus("IF(D" + r + "=0,\"\",E" + r + "/D" + r + ")", rata, ExcelAliran.DESIMAL)
             .rumus("IF(D" + r + "=0,\"\",F" + r + "/1440)", rata / 1440, ExcelAliran.MENIT_DETIK)
             .selesai();

            tSemua += a.semua; tJanggal += a.janggal; tTotal += a.totalDihitung;
        }

        int akhir = x.jumlahBaris();
        int r = akhir + 1;
        long tDihitung = tSemua - tJanggal;
        double tRata = tDihitung == 0 ? Double.NaN : tTotal / tDihitung;
        x.baris().teks("Semua kasir", ExcelAliran.JUDUL)
         .rumus(jumlah("B", pertama, akhir), tSemua,    ExcelAliran.TEBAL_RIBUAN)
         .rumus(jumlah("C", pertama, akhir), tJanggal,  ExcelAliran.TEBAL_RIBUAN)
         .rumus("B" + r + "-C" + r,          tDihitung, ExcelAliran.TEBAL_RIBUAN)
         .rumus(jumlah("E", pertama, akhir), tTotal,    ExcelAliran.TEBAL_DESIMAL)
         .rumus("IF(D" + r + "=0,\"\",E" + r + "/D" + r + ")", tRata, ExcelAliran.TEBAL_DESIMAL)
         .rumus("IF(D" + r + "=0,\"\",F" + r + "/1440)", tRata / 1440, ExcelAliran.TEBAL_MENIT_DETIK)
         .selesai();

        x.baris().selesai();
        x.baris().teks("Cara hitung", ExcelAliran.JUDUL).selesai();
        for (String catatan : new String[] {
                "Lama = menit dari barang pertama dipindai sampai transaksi dibayar (scan_time_min_timee_order di Odoo).",
                "Rata-rata = Total menit dihitung / Transaksi dihitung.",
                "Struk lebih dari " + b + " menit tidak dihitung: transaksi dibuka lalu ditinggalkan, "
                        + "bukan pelanggan yang dilayani selama itu. Jumlahnya tetap dicatat di kolom C.",
                "Semua angka di sheet ini adalah rumus yang membaca sheet '" + SHEET_DETAIL + "'.",
                "Filter: " + keterangan(tahun, f) + ". Urut nama kasir." }) {
            x.baris().teks(catatan, ExcelAliran.MIRING).selesai();
        }
    }

    private static String jumlah(String kol, int dari, int sampai) {
        return sampai >= dari ? "SUM(" + kol + dari + ":" + kol + sampai + ")" : "0";
    }

    /**
     * Kriteria COUNTIFS/SUMIFS untuk nama kasir. Excel membaca * ? ~ di
     * kriteria sebagai wildcard, jadi nama yang memuatnya di-escape dengan ~;
     * nama biasa cukup merujuk selnya supaya rumusnya tetap mudah dibaca.
     */
    private static String kriteria(String sel, String nama) {
        if (nama.indexOf('*') < 0 && nama.indexOf('?') < 0 && nama.indexOf('~') < 0) return sel;
        return "SUBSTITUTE(SUBSTITUTE(SUBSTITUTE(" + sel + ",\"~\",\"~~\"),\"*\",\"~*\"),\"?\",\"~?\")";
    }

    private String keterangan(int tahun, Filter f) {
        List<String> k = new ArrayList<>();
        k.add("tahun " + tahun);
        k.add(f.bulan() == null ? "semua bulan" : "bulan " + NAMA_BULAN_PANJANG.get(f.bulan() - 1));
        if (f.lokasi() != null && !f.lokasi().isBlank()) k.add("lokasi " + f.lokasi());
        if (f.lantai() != null && !f.lantai().isBlank()) k.add("lantai " + f.lantai());
        if (f.pos()    != null && !f.pos().isBlank())    k.add("POS " + f.pos());
        if (f.kasir()  != null && !f.kasir().isBlank())  k.add("kasir " + f.kasir());
        return String.join(", ", k);
    }

    /**
     * SQL export dengan parameter posisi. Ditulis sendiri karena jumlahnya
     * sedikit dan urutannya pasti: awal, akhir, lalu lokasi, pos, kasir bila dipilih.
     */
    String sqlDetail(int tahun, Filter f, List<Object> nilai) {
        MapSqlParameterSource p = param(tahun, f.bulan());
        nilai.add(p.getValue("awal"));
        nilai.add(p.getValue("akhir"));
        StringBuilder tambahan = new StringBuilder();
        if (f.lokasi() != null && !f.lokasi().isBlank()) {
            tambahan.append(" AND lokasi = ?");
            nilai.add(f.lokasi());
        }
        if (f.pos() != null && !f.pos().isBlank()) {
            tambahan.append(" AND pos = ?");
            nilai.add(f.pos());
        }
        if (f.kasir() != null && !f.kasir().isBlank()) {
            tambahan.append(" AND kasir = ?");
            nilai.add(f.kasir());
        }
        return rakit(Q_DETAIL)
                .replace(":awal", "?")
                .replace(":akhir", "?")
                .replace("#TAMBAHAN#", tambahan.toString());
    }

    /** Query ditolak database -- sebelum apa pun sempat dikirim ke pengguna. */
    public static class GagalBaca extends RuntimeException {
        GagalBaca(Throwable sebab) { super("Gagal membaca data: " + akar(sebab), sebab); }
    }

    /**
     * Pesan dari penyebab paling dasar. "Failed to obtain JDBC Connection"
     * dari Spring tidak memberi tahu apa-apa; yang berguna ada di bawahnya --
     * password salah, host ditolak pg_hba.conf, port tertutup, nama database
     * keliru. Pesan lapisan atas tetap disertakan supaya konteksnya tidak hilang.
     */
    public static String akar(Throwable e) {
        StringBuilder h = new StringBuilder();
        java.util.Set<Throwable> dilihat = new java.util.HashSet<>();
        for (Throwable t = e; t != null && dilihat.add(t); t = t.getCause()) {
            String m = t.getMessage();
            if (m == null || m.isBlank() || h.indexOf(m) >= 0) continue;
            if (h.length() > 0) h.append(" -- ");
            h.append(m);
        }
        return h.length() == 0 ? e.getClass().getSimpleName() : h.toString();
    }

    /* ==========================================================
       helper
       ========================================================== */

    private static String bulat(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    public static final int MIN_PER_JAM = 20;

    public static final List<String> NAMA_BULAN = List.of(
            "Jan", "Feb", "Mar", "Apr", "Mei", "Jun",
            "Jul", "Agu", "Sep", "Okt", "Nov", "Des");

    public static final List<String> NAMA_BULAN_PANJANG = List.of(
            "Januari", "Februari", "Maret", "April", "Mei", "Juni",
            "Juli", "Agustus", "September", "Oktober", "November", "Desember");

    public static final List<String> NAMA_HARI = List.of(
            "Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu", "Minggu");
}
