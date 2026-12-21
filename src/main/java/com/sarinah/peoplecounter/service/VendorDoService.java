package com.sarinah.peoplecounter.service;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.OutputStream;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Vendor DO (barang masuk dari vendor) dan DO Retur (barang dikembalikan ke vendor).
 * Sumber: salinan Odoo di SARINAH_ODOO, dokumen stock_picking yang sudah done.
 *
 * DO / Retur dikenali dari operation type, sama dengan laporan gudang:
 *   vendordo.tipe-masuk=RMA Receipts          -> DO masuk
 *   vendordo.tipe-retur=RMA Delivery Orders   -> DO retur
 * (Receipts biasa = pembelian, tidak ikut.)
 * Brand = brand produk (product_template.brand_id -> product_brand, dibaca langsung dari
 * Odoo lewat OPENQUERY karena salinan vw_Product_Brand tidak lengkap). Kalau kosong: vendor di dokumen ->
 * partner di stock move -> pemilik produk (owner_id) -> "(Tanpa vendor)".
 * Lokasi = gudang/gerai Sarinah: DO = lokasi tujuan, Retur = lokasi asal.
 *
 * Data dikirim ringkas (per bulan) dan dalam bentuk larik + kamus supaya kecil:
 *   overview : per tahun, bulan, jenis, lokasi       (semua tahun sejak vendordo.tahun-awal)
 *   brand    : per dokumen, brand, kategori (satu tahun); jumlah DO = dokumen unik
 */
@Service
public class VendorDoService {

    /** Baris dasar: satu stock move pada dokumen DO / Retur yang sudah done. */
    private static final String DASAR = """
            SELECT YEAR(DATEADD(HOUR, 7, pk.date_done))  AS tahun,
                   MONTH(DATEADD(HOUR, 7, pk.date_done)) AS bulan,
                   CASE WHEN t.name = :tipeRetur THEN 1 ELSE 0 END AS jenis,
                   ISNULL(NULLIF(LTRIM(RTRIM(COALESCE(obr.nama, b.name, opr.nama, pc.name, p.name, mpc.name, mp.name, opc.name, op.name))), ''), '(Tanpa vendor)') AS brand,
                   ISNULL(CASE WHEN t.name = :tipeRetur THEN ls.complete_name ELSE ld.complete_name END, '-') AS lokasi,
                   ISNULL(NULLIF(LEFT(c.complete_name, CHARINDEX(' / ', c.complete_name + ' / ') - 1), ''), '(Tanpa kategori)') AS kategori,
                   pk.id AS picking_id,
                   ISNULL(sm.product_uom_qty, 0) AS qty,
                   ISNULL(sm.product_uom_qty, 0) * ISNULL(pt.list_price, 0) AS nilai
            FROM SARINAH_ODOO.dbo.vw_Stock_Picking pk
            JOIN SARINAH_ODOO.dbo.stock_picking_type t        ON t.id = pk.picking_type_id
            JOIN SARINAH_ODOO.dbo.vw_Stock_Move sm            ON sm.picking_id = pk.id AND sm.state = 'done'
            LEFT JOIN SARINAH_ODOO.dbo.vw_Product_Product pp  ON pp.id = sm.product_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Product_Template pt ON pt.id = pp.product_tmpl_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_product_category c  ON c.id = pt.categ_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner p       ON p.id = pk.partner_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner pc      ON pc.id = p.commercial_partner_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner mp      ON mp.id = COALESCE(sm.partner_id, sm.restrict_partner_id)
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner mpc     ON mpc.id = mp.commercial_partner_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner op      ON op.id = pt.owner_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner opc     ON opc.id = op.commercial_partner_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Product_Brand b     ON b.id = COALESCE(pp.brand_id, pt.brand_id)
            -- Nama brand & vendor langsung dari Odoo: salinan vw_Product_Brand / vw_Res_Partner tidak lengkap.
            LEFT JOIN OPENQUERY(ODOO, 'SELECT v.id, b.name AS nama FROM product_product v
                                       JOIN product_template t ON t.id = v.product_tmpl_id
                                       JOIN product_brand b ON b.id = t.brand_id') obr ON obr.id = sm.product_id
            LEFT JOIN OPENQUERY(ODOO, 'SELECT p.id, COALESCE(c.name, p.name) AS nama FROM res_partner p
                                       LEFT JOIN res_partner c ON c.id = p.commercial_partner_id') opr ON opr.id = pk.partner_id
            LEFT JOIN SARINAH_ODOO.dbo.stock_location ls      ON ls.id = pk.location_id
            LEFT JOIN SARINAH_ODOO.dbo.stock_location ld      ON ld.id = pk.location_dest_id
            WHERE pk.state = 'done'
              AND pk.date_done >= :dariUtc AND pk.date_done < :sampaiUtc
              AND t.name IN (:tipeMasuk, :tipeRetur)
            """;

    private static final String SQL_OVERVIEW = "SELECT tahun, bulan, jenis, lokasi, COUNT(DISTINCT picking_id) AS dok, SUM(qty) AS qty FROM ("
            + DASAR + ") x GROUP BY tahun, bulan, jenis, lokasi";

    /** Per dokumen x brand x kategori, supaya jumlah DO bisa dihitung persis (distinct) di peramban. */
    private static final String SQL_BRAND = "SELECT picking_id, bulan, jenis, brand, lokasi, kategori,"
            + " SUM(qty) AS qty, SUM(nilai) AS nilai FROM (" + DASAR + ") x GROUP BY picking_id, bulan, jenis, brand, lokasi, kategori";

    private final NamedParameterJdbcTemplate jdbc;
    private final int tahunAwal;
    private final String tipeMasuk, tipeRetur;
    private final long umurCacheMs;
    private record Simpan(Map<String, Object> isi, long kapan) { }
    private final Map<String, Simpan> cache = new ConcurrentHashMap<>();

    public VendorDoService(@Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc,
                           @Value("${vendordo.tahun-awal:2025}") int tahunAwal,
                           @Value("${vendordo.cache-menit:15}") long cacheMenit,
                           @Value("${vendordo.tipe-masuk:RMA Receipts}") String tipeMasuk,
                           @Value("${vendordo.tipe-retur:RMA Delivery Orders}") String tipeRetur) {
        this.tipeMasuk = tipeMasuk.trim();
        this.tipeRetur = tipeRetur.trim();
        this.jdbc = jdbc;
        this.tahunAwal = tahunAwal;
        this.umurCacheMs = Math.max(0, cacheMenit) * 60_000L;
    }

    public int tahunAwal() { return tahunAwal; }

    private MapSqlParameterSource rentang(int dari, int sampai) {
        return new MapSqlParameterSource()
                .addValue("tipeMasuk", tipeMasuk)
                .addValue("tipeRetur", tipeRetur)
                .addValue("dariUtc", Timestamp.valueOf(LocalDate.of(dari, 1, 1).atStartOfDay().minusHours(7)))
                .addValue("sampaiUtc", Timestamp.valueOf(LocalDate.of(sampai + 1, 1, 1).atStartOfDay().minusHours(7)));
    }

    private Map<String, Object> dariCache(String kunci, boolean muatUlang, java.util.function.Supplier<Map<String, Object>> buat) {
        Simpan s = cache.get(kunci);
        if (!muatUlang && s != null && System.currentTimeMillis() - s.kapan() < umurCacheMs) return s.isi();
        Map<String, Object> isi = buat.get();
        cache.put(kunci, new Simpan(isi, System.currentTimeMillis()));
        return isi;
    }

    /** Kamus teks -> indeks, supaya tiap baris cukup membawa angka. */
    private static final class Kamus {
        final List<String> isi = new ArrayList<>();
        final Map<String, Integer> idx = new HashMap<>();
        int id(String s) { return idx.computeIfAbsent(s, k -> { isi.add(k); return isi.size() - 1; }); }
    }

    /** Semua tahun sejak tahun-awal s.d. tahun ini: baris [tahun, bulan, jenis, iLokasi, dok, qty]. */
    public Map<String, Object> overview(boolean muatUlang) {
        int kini = LocalDate.now().getYear();
        return dariCache("overview", muatUlang, () -> {
            Kamus lok = new Kamus();
            List<Object[]> baris = jdbc.query(SQL_OVERVIEW, rentang(tahunAwal, kini), (rs, i) -> new Object[] {
                    rs.getInt("tahun"), rs.getInt("bulan"), rs.getInt("jenis"), lok.id(rs.getString("lokasi")),
                    rs.getLong("dok"), Math.round(rs.getDouble("qty")) });
            List<Integer> tahun = new ArrayList<>();
            for (int t = tahunAwal; t <= kini; t++) tahun.add(t);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tahun", tahun);
            m.put("lokasi", lok.isi);
            m.put("baris", baris);
            m.put("waktuAmbil", LocalDateTime.now().toString());
            return m;
        });
    }

    /** Satu tahun: baris [bulan, jenis, iBrand, iLokasi, iKategori, iDokumen, qty, nilai]. */
    public Map<String, Object> brand(int tahun, boolean muatUlang) {
        return dariCache("brand-" + tahun, muatUlang, () -> {
            Kamus br = new Kamus(), lok = new Kamus(), kat = new Kamus(), dok = new Kamus();
            List<Object[]> baris = jdbc.query(SQL_BRAND, rentang(tahun, tahun), (rs, i) -> new Object[] {
                    rs.getInt("bulan"), rs.getInt("jenis"), br.id(rs.getString("brand")), lok.id(rs.getString("lokasi")),
                    kat.id(rs.getString("kategori")), dok.id(rs.getString("picking_id")), Math.round(rs.getDouble("qty")),
                    Math.round(rs.getDouble("nilai")) });
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tahun", tahun);
            m.put("brand", br.isi);
            m.put("lokasi", lok.isi);
            m.put("kategori", kat.isi);
            m.put("baris", baris);
            m.put("waktuAmbil", LocalDateTime.now().toString());
            return m;
        });
    }

    /** Excel peringkat brand untuk satu tahun, mengikuti filter (kosong / 0 = semua). */
    @SuppressWarnings("unchecked")
    public void export(int tahun, String lokasi, String kategori, int bulan, OutputStream keluar) throws IOException {
        Map<String, Object> d = brand(tahun, false);
        List<String> br = (List<String>) d.get("brand"), lok = (List<String>) d.get("lokasi"), kat = (List<String>) d.get("kategori");
        Map<String, double[]> per = new TreeMap<>();   // qtyDO, qtyRetur, dokDO, dokRetur, nilaiDO
        Set<String> sudah = new HashSet<>();            // brand|jenis|dokumen yang sudah dihitung
        for (Object[] b : (List<Object[]>) d.get("baris")) {
            if (bulan > 0 && (int) b[0] != bulan) continue;
            if (lokasi != null && !lokasi.isBlank() && !lok.get((int) b[3]).equals(lokasi)) continue;
            if (kategori != null && !kategori.isBlank() && !kat.get((int) b[4]).equals(kategori)) continue;
            double[] v = per.computeIfAbsent(br.get((int) b[2]), k -> new double[5]);
            int j = (int) b[1];
            v[j] += (long) b[6];
            if (sudah.add(b[2] + "|" + j + "|" + b[5])) v[2 + j] += 1;
            if (j == 0) v[4] += (long) b[7];
        }
        List<Map.Entry<String, double[]>> urut = new ArrayList<>(per.entrySet());
        urut.sort((a, b) -> Double.compare(b.getValue()[0], a.getValue()[0]));
        try (ExcelAliran x = new ExcelAliran(keluar)) {
            x.sheet("Peringkat Brand", 0, new int[] { 6, 40, 14, 12, 14, 12, 11, 18 }, 4);
            x.baris().teks("Vendor DO & Retur per brand, tahun " + tahun
                    + (bulan > 0 ? ", bulan " + bulan : "") + (lokasi == null || lokasi.isBlank() ? "" : ", " + lokasi)
                    + (kategori == null || kategori.isBlank() ? "" : ", " + kategori), ExcelAliran.JUDUL).selesai();
            x.baris().teks("DO = " + tipeMasuk + ", Retur = " + tipeRetur + ". Brand = brand produk (kosong: vendor). % Retur = qty retur / qty DO masuk.", ExcelAliran.MIRING).selesai();
            x.baris().selesai();
            x.baris().teks("#", ExcelAliran.JUDUL).teks("Brand", ExcelAliran.JUDUL).teks("Qty DO Masuk", ExcelAliran.JUDUL)
             .teks("Jumlah DO", ExcelAliran.JUDUL).teks("Qty Retur", ExcelAliran.JUDUL).teks("Jumlah Retur", ExcelAliran.JUDUL)
             .teks("% Retur", ExcelAliran.JUDUL).teks("Nilai DO (harga jual)", ExcelAliran.JUDUL).selesai();
            int no = 0;
            for (Map.Entry<String, double[]> e : urut) {
                double[] v = e.getValue();
                x.baris().angka(++no, ExcelAliran.RIBUAN).teks(e.getKey()).angka(v[0], ExcelAliran.RIBUAN)
                 .angka(v[2], ExcelAliran.RIBUAN).angka(v[1], ExcelAliran.RIBUAN).angka(v[3], ExcelAliran.RIBUAN)
                 .angka(v[0] == 0 ? 0 : v[1] / v[0] * 100, ExcelAliran.DESIMAL).angka(v[4], ExcelAliran.RIBUAN).selesai();
            }
        }
    }
}
