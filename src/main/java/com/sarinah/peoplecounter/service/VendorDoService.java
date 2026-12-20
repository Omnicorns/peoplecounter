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
 * Vendor DO (barang masuk dari vendor) dan Vendor DO Return (barang dikembalikan
 * ke vendor), harian per brand, vendor, dan lokasi. Sumber: salinan Odoo di
 * SARINAH_ODOO (stock_picking + stock_move yang sudah done).
 *
 * Jenis dokumen dikenali dari nama operation type (stock_picking_type.name):
 *   vendordo.pola-tipe=%Vendor DO%        semua yang ikut dihitung
 *   vendordo.pola-return=%Return%         di antaranya yang dihitung sebagai Return
 * Lokasi: DO = lokasi tujuan, Return = lokasi asal (gudang/gerai yang mengirim balik).
 */
@Service
public class VendorDoService {

    public static final int MAKS_HARI = 92;

    public record Baris(LocalDate tanggal, String jenis, String brand, String vendor, String lokasi,
                        long dokumen, double qty, double nilai) { }

    public record Hasil(LocalDate dari, LocalDate sampai, LocalDateTime waktuAmbil, List<Baris> data) { }

    private record Simpan(Hasil hasil, long kapan) { }

    private static final String SQL = """
        SELECT tanggal, jenis, brand, vendor, lokasi,
               COUNT(DISTINCT picking_id) AS dokumen, SUM(qty) AS qty, SUM(nilai) AS nilai
        FROM (
            SELECT CAST(DATEADD(HOUR, 7, pk.date_done) AS date) AS tanggal,
                   CASE WHEN t.name LIKE :polaReturn THEN 'RETURN' ELSE 'DO' END AS jenis,
                   ISNULL(NULLIF(LTRIM(RTRIM(b.name)), ''), '(Tanpa brand)') AS brand,
                   ISNULL(NULLIF(LTRIM(RTRIM(COALESCE(pc.name, p.name))), ''), '(Tanpa vendor)') AS vendor,
                   ISNULL(CASE WHEN t.name LIKE :polaReturn THEN ls.complete_name ELSE ld.complete_name END, '-') AS lokasi,
                   pk.id AS picking_id,
                   ISNULL(sm.product_uom_qty, 0) AS qty,
                   ISNULL(sm.product_uom_qty, 0) * ISNULL(sm.price_unit, 0) AS nilai
            FROM SARINAH_ODOO.dbo.vw_Stock_Picking pk
            JOIN SARINAH_ODOO.dbo.stock_picking_type t   ON t.id = pk.picking_type_id
            JOIN SARINAH_ODOO.dbo.vw_Stock_Move sm       ON sm.picking_id = pk.id AND sm.state = 'done'
            LEFT JOIN SARINAH_ODOO.dbo.vw_Product_Product pp  ON pp.id = sm.product_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Product_Template pt ON pt.id = pp.product_tmpl_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Product_Brand b     ON b.id = COALESCE(pp.brand_id, pt.brand_id)
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner p       ON p.id = pk.partner_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner pc      ON pc.id = p.commercial_partner_id
            LEFT JOIN SARINAH_ODOO.dbo.stock_location ls      ON ls.id = pk.location_id
            LEFT JOIN SARINAH_ODOO.dbo.stock_location ld      ON ld.id = pk.location_dest_id
            WHERE pk.state = 'done'
              AND t.name LIKE :polaTipe
              AND pk.date_done >= :dariUtc AND pk.date_done < :sampaiUtc
        ) x
        GROUP BY tanggal, jenis, brand, vendor, lokasi
        """;

    private final NamedParameterJdbcTemplate jdbc;
    private final String polaTipe, polaReturn;
    private final long umurCacheMs;
    private final Map<String, Simpan> cache = new ConcurrentHashMap<>();

    public VendorDoService(@Qualifier("jdbcSqlServer") NamedParameterJdbcTemplate jdbc,
                           @Value("${vendordo.pola-tipe:%Vendor DO%}") String polaTipe,
                           @Value("${vendordo.pola-return:%Return%}") String polaReturn,
                           @Value("${vendordo.cache-menit:10}") long cacheMenit) {
        this.jdbc = jdbc;
        this.polaTipe = polaTipe;
        this.polaReturn = polaReturn;
        this.umurCacheMs = Math.max(0, cacheMenit) * 60_000L;
    }

    public Hasil ambil(LocalDate dari, LocalDate sampai, boolean muatUlang) {
        String kunci = dari + "|" + sampai;
        Simpan s = cache.get(kunci);
        if (!muatUlang && s != null && System.currentTimeMillis() - s.kapan() < umurCacheMs) return s.hasil();

        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("polaTipe", polaTipe)
                .addValue("polaReturn", polaReturn)
                .addValue("dariUtc", Timestamp.valueOf(dari.atStartOfDay().minusHours(7)))
                .addValue("sampaiUtc", Timestamp.valueOf(sampai.plusDays(1).atStartOfDay().minusHours(7)));
        List<Baris> data = jdbc.query(SQL, p, (rs, i) -> new Baris(
                rs.getDate("tanggal").toLocalDate(), rs.getString("jenis"), rs.getString("brand"),
                rs.getString("vendor"), rs.getString("lokasi"), rs.getLong("dokumen"),
                rs.getDouble("qty"), rs.getDouble("nilai")));
        data = new ArrayList<>(data);
        data.sort(Comparator.comparing(Baris::tanggal).thenComparing(Baris::brand)
                .thenComparing(Baris::vendor).thenComparing(Baris::lokasi).thenComparing(Baris::jenis));
        Hasil h = new Hasil(dari, sampai, LocalDateTime.now(), List.copyOf(data));
        if (cache.size() > 50) cache.clear();
        cache.put(kunci, new Simpan(h, System.currentTimeMillis()));
        return h;
    }

    /** Filter teks persis (kosong = semua). */
    public static List<Baris> saring(List<Baris> data, String brand, String vendor, String lokasi) {
        return data.stream()
                .filter(b -> kosong(brand) || b.brand().equals(brand))
                .filter(b -> kosong(vendor) || b.vendor().equals(vendor))
                .filter(b -> kosong(lokasi) || b.lokasi().equals(lokasi))
                .toList();
    }

    private static boolean kosong(String s) { return s == null || s.isBlank(); }

    /** Excel: ringkasan per brand + rincian harian. */
    public void export(Hasil h, List<Baris> data, OutputStream keluar) throws IOException {
        Map<String, double[]> perBrand = new TreeMap<>();   // qtyDO, qtyRet, nilaiDO, nilaiRet, dokDO, dokRet
        for (Baris b : data) {
            double[] v = perBrand.computeIfAbsent(b.brand(), k -> new double[6]);
            int j = "RETURN".equals(b.jenis()) ? 1 : 0;
            v[j] += b.qty(); v[2 + j] += b.nilai(); v[4 + j] += b.dokumen();
        }
        try (ExcelAliran x = new ExcelAliran(keluar)) {
            x.sheet("Per Brand", 0, new int[] { 34, 12, 12, 14, 14, 12, 18, 18 }, 3);
            x.baris().teks("Vendor DO & Return per brand, " + h.dari() + " s.d. " + h.sampai(), ExcelAliran.JUDUL).selesai();
            x.baris().selesai();
            x.baris().teks("Brand", ExcelAliran.JUDUL).teks("Dok DO", ExcelAliran.JUDUL).teks("Dok Return", ExcelAliran.JUDUL)
             .teks("Qty DO", ExcelAliran.JUDUL).teks("Qty Return", ExcelAliran.JUDUL).teks("% Return", ExcelAliran.JUDUL)
             .teks("Nilai DO", ExcelAliran.JUDUL).teks("Nilai Return", ExcelAliran.JUDUL).selesai();
            for (Map.Entry<String, double[]> e : perBrand.entrySet()) {
                double[] v = e.getValue();
                x.baris().teks(e.getKey()).angka(v[4], ExcelAliran.RIBUAN).angka(v[5], ExcelAliran.RIBUAN)
                 .angka(v[0], ExcelAliran.RIBUAN).angka(v[1], ExcelAliran.RIBUAN)
                 .angka(v[0] == 0 ? 0 : v[1] / v[0] * 100, ExcelAliran.DESIMAL)
                 .angka(v[2], ExcelAliran.RIBUAN).angka(v[3], ExcelAliran.RIBUAN).selesai();
            }
            x.baris().selesai();
            x.baris().teks("% Return = qty return / qty DO x 100. Nilai = qty x harga pokok di stock move.", ExcelAliran.MIRING).selesai();

            x.sheet("Harian", 1, new int[] { 12, 9, 30, 34, 34, 8, 12, 16 }, 1);
            x.baris().teks("Tanggal", ExcelAliran.JUDUL).teks("Jenis", ExcelAliran.JUDUL).teks("Brand", ExcelAliran.JUDUL)
             .teks("Vendor", ExcelAliran.JUDUL).teks("Lokasi", ExcelAliran.JUDUL).teks("Dok", ExcelAliran.JUDUL)
             .teks("Qty", ExcelAliran.JUDUL).teks("Nilai", ExcelAliran.JUDUL).selesai();
            for (Baris b : data) {
                x.baris().tanggal(b.tanggal().atStartOfDay()).teks("RETURN".equals(b.jenis()) ? "Return" : "DO")
                 .teks(b.brand()).teks(b.vendor()).teks(b.lokasi()).angka(b.dokumen(), ExcelAliran.RIBUAN)
                 .angka(b.qty(), ExcelAliran.RIBUAN).angka(b.nilai(), ExcelAliran.RIBUAN).selesai();
            }
        }
    }
}
