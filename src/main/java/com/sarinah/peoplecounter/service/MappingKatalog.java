package com.sarinah.peoplecounter.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Daftar data mapping aplikasi (1 ERP Odoo, 2 POS Web, 3 Tenant Sales) dan query-nya.
 *
 * Aturan SQL:
 *  - Tanpa ORDER BY (diurutkan oleh MappingService lewat kolom "urut").
 *  - Parameter SQL Server: :dari, :sampai (eksklusif), :dariUtc, :sampaiUtc (untuk date_order UTC).
 *  - Di dalam OPENQUERY parameter tidak bisa dipakai, jadi pakai token #DARI# / #SAMPAI#
 *    yang diganti tanggal hasil parse LocalDate (aman, formatnya pasti yyyy-MM-dd).
 */
public final class MappingKatalog {

    public static final String ODOO = "ERP Odoo – Hedging Management";
    public static final String POS = "POS Web";
    public static final String TENANT = "Tenant Sales Omzet Service";
    public static final String LEGAL = "Legal Contract Management System";
    static final String SQ = "SARINAH_ODOO";
    static final String OQ = "Odoo langsung (OPENQUERY)";
    /** Sumber MySQL osTicket. Token #L# = mapping.db.legal + "." + mapping.legal.prefix */
    public static final String OT = "osTicket legal (MySQL)";
    public static final String SG = "SIGMA (PostgreSQL)";

    public record Data(String kode, List<String> aplikasi, String judul, List<String> idData,
                       String sumber, boolean periode, String urut, String sql) {}

    public static final Map<String, Data> SEMUA = new LinkedHashMap<>();

    private static void d(String kode, List<String> app, String judul, String ids,
                          String sumber, boolean periode, String urut, String sql) {
        List<String> id = ids.isBlank() ? List.of() : java.util.Arrays.stream(ids.split(","))
                .map(s -> "SRNH-RIN-" + s.trim()).toList();
        SEMUA.put(kode, new Data(kode, app, judul, id, sumber, periode, urut, sql));
    }

    static {
        List<String> o = List.of(ODOO), p = List.of(POS), t = List.of(TENANT);

        // ---------------- 1. ERP Odoo ----------------
        d("akun-mutasi", o, "Mutasi Akun per Periode", "0001,0005", OQ, true, "periode, kode_akun", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT to_char(l.date, ''YYYY-MM'') AS periode, a.code AS kode_akun, a.name AS nama_akun,
                   b.name AS cabang,
                   SUM(l.debit)::numeric(18,2) AS debit, SUM(l.credit)::numeric(18,2) AS kredit,
                   SUM(l.balance)::numeric(18,2) AS mutasi
            FROM account_move_line l
            JOIN account_account a ON a.id = l.account_id
            LEFT JOIN res_branch b ON b.id = l.branch_id
            WHERE l.parent_state = ''posted'' AND l.date >= ''#DARI#'' AND l.date < ''#SAMPAI#''
            GROUP BY 1, 2, 3, 4')""");

        d("akun-saldo", o, "Saldo Akhir Akun (s.d. tanggal sampai)", "0002", OQ, true, "kode_akun", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT a.code AS kode_akun, a.name AS nama_akun, SUM(l.balance)::numeric(18,2) AS saldo_akhir
            FROM account_move_line l JOIN account_account a ON a.id = l.account_id
            WHERE l.parent_state = ''posted'' AND l.date < ''#SAMPAI#''
            GROUP BY 1, 2')""");

        d("akun", o, "Kode Akun GL", "0003", SQ, false, "kode_akun", """
            SELECT id, code AS kode_akun, name AS nama_akun, internal_type AS tipe, internal_group AS kelompok,
                   code_harmonisasi, name_harmonisasi, group_harmonisasi, deprecated AS tidak_dipakai
            FROM SARINAH_ODOO.dbo.account_account""");

        d("cabang", o, "Entitas / Gerai / Unit", "0004,0027", SQ, false, "gerai_unit", """
            SELECT id, name AS gerai_unit, prefix, address AS alamat, company_id, department_id
            FROM SARINAH_ODOO.dbo.res_branch""");

        d("mutasi-departemen", o, "Mutasi per Departemen / Analytic", "0006", OQ, true, "periode, departemen, kode_akun", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT to_char(l.date, ''YYYY-MM'') AS periode, d.complete_name AS departemen,
                   aa.name AS analytic, a.code AS kode_akun, a.name AS nama_akun,
                   SUM(l.balance)::numeric(18,2) AS mutasi
            FROM account_move_line l
            JOIN account_account a ON a.id = l.account_id
            LEFT JOIN hr_department d ON d.id = l.department_id
            LEFT JOIN account_analytic_account aa ON aa.id = l.analytic_account_id
            WHERE l.parent_state = ''posted'' AND l.date >= ''#DARI#'' AND l.date < ''#SAMPAI#''
            GROUP BY 1, 2, 3, 4, 5')""");

        d("closing-buku", o, "Tanggal Closing Buku", "0008", OQ, false, "id", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT id, name AS perusahaan, period_lock_date AS kunci_periode,
                   fiscalyear_lock_date AS kunci_tahun_buku, tax_lock_date AS kunci_pajak
            FROM res_company')""");

        d("arus-kas", o, "Arus Kas dari Pembayaran", "0009,0012", SQ, true, "periode, arus", """
            SELECT FORMAT(payment_date, 'yyyy-MM') AS periode,
                   CASE payment_type WHEN 'inbound' THEN 'Masuk' WHEN 'outbound' THEN 'Keluar' ELSE 'Transfer' END AS arus,
                   COUNT(*) AS jumlah_transaksi, SUM(amount) AS nominal
            FROM SARINAH_ODOO.dbo.vw_Account_Payment
            WHERE state IN ('posted', 'reconciled') AND payment_date >= :dari AND payment_date < :sampai
            GROUP BY FORMAT(payment_date, 'yyyy-MM'), payment_type""");

        d("piutang", o, "Tagihan Piutang (Invoice)", "0013,0015,0016,0018", SQ, true, "tgl_invoice, no_invoice", """
            SELECT m.name AS no_invoice, m.invoice_date AS tgl_invoice, m.invoice_date_due AS tgl_jatuh_tempo,
                   p.name AS pelanggan, m.amount_total AS nilai_tagihan,
                   m.amount_total - m.amount_residual AS sudah_dibayar, m.amount_residual AS sisa,
                   m.invoice_payment_state AS status_bayar
            FROM SARINAH_ODOO.dbo.vw_Account_Move m
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner p ON p.id = m.partner_id
            WHERE m.type = 'out_invoice' AND m.state = 'posted'
              AND m.invoice_date >= :dari AND m.invoice_date < :sampai""");

        d("mitra", List.of(ODOO, TENANT), "Mitra / Pelanggan / Vendor", "0014,0022,0199,0200", SQ, false, "id_mitra", """
            SELECT id AS id_mitra, name AS nama_mitra, ref, vat, npwp,
                   CASE WHEN supplier_rank > 0 THEN 'Ya' ELSE '' END AS vendor,
                   CASE WHEN customer_rank > 0 OR is_customer = 1 THEN 'Ya' ELSE '' END AS pelanggan,
                   is_merchant, is_property AS tenant_properti, member_type, create_date AS tgl_terdaftar
            FROM SARINAH_ODOO.dbo.vw_Res_Partner
            WHERE active = 1""");

        d("pelunasan-piutang", o, "Tanggal Pelunasan Piutang", "0019", SQ, true, "tgl_pelunasan, no_invoice", """
            SELECT m.name AS no_invoice, MAX(pay.payment_date) AS tgl_pelunasan
            FROM SARINAH_ODOO.dbo.vw_Account_Move m
            JOIN SARINAH_ODOO.dbo.account_invoice_payment_rel r ON r.invoice_id = m.id
            JOIN SARINAH_ODOO.dbo.vw_Account_Payment pay ON pay.id = r.payment_id
            WHERE m.type = 'out_invoice' AND m.invoice_payment_state = 'paid'
              AND pay.state IN ('posted', 'reconciled')
            GROUP BY m.name
            HAVING MAX(pay.payment_date) >= :dari AND MAX(pay.payment_date) < :sampai""");

        d("tagihan-vendor", o, "Tagihan Vendor", "0022,0023", SQ, true, "tgl_tagihan, no_tagihan", """
            SELECT m.name AS no_tagihan, m.ref AS no_tagihan_vendor, m.invoice_date AS tgl_tagihan,
                   m.invoice_date_due AS tgl_jatuh_tempo, p.id AS id_vendor, p.name AS vendor,
                   m.amount_total AS nilai_tagihan, m.amount_residual AS sisa, m.is_consignment AS konsinyasi
            FROM SARINAH_ODOO.dbo.vw_Account_Move m
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner p ON p.id = m.partner_id
            WHERE m.type = 'in_invoice' AND m.state = 'posted'
              AND m.invoice_date >= :dari AND m.invoice_date < :sampai""");

        d("aset", o, "Daftar Aset Tetap", "0025,0026,0028,0031,0034", OQ, false, "id_aset", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT a.id AS id_aset, a.name AS aset, a.state AS status, acc.code AS akun_aset,
                   acc.name AS jenis_aset, a.acquisition_date AS tgl_perolehan,
                   a.original_value::numeric(18,2) AS nilai_perolehan,
                   a.book_value::numeric(18,2) AS nilai_buku,
                   a.value_residual::numeric(18,2) AS sisa_disusutkan
            FROM account_asset a LEFT JOIN account_account acc ON acc.id = a.account_asset_id
            WHERE a.asset_type = ''purchase''')""");

        d("penyusutan", o, "Beban Penyusutan per Periode", "0030", SQ, true, "periode, id_aset", """
            SELECT FORMAT([date], 'yyyy-MM') AS periode, asset_id AS id_aset,
                   SUM(amount_total) AS beban_penyusutan, MIN(asset_remaining_value) AS nilai_buku_akhir,
                   MAX(asset_depreciated_value) AS akumulasi_penyusutan
            FROM SARINAH_ODOO.dbo.vw_Account_Move
            WHERE asset_id IS NOT NULL AND state = 'posted' AND [date] >= :dari AND [date] < :sampai
            GROUP BY FORMAT([date], 'yyyy-MM'), asset_id""");

        d("pajak", o, "Pajak per Jenis per Masa", "0099,0100,0101", OQ, true, "masa_pajak, jenis_pajak", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT to_char(l.date, ''YYYY-MM'') AS masa_pajak, t.name AS jenis_pajak,
                   t.type_tax_use AS penjualan_pembelian, t.custom_tax_type AS tipe_pajak,
                   SUM(l.tax_base_amount)::numeric(18,2) AS dpp, SUM(l.balance)::numeric(18,2) AS nilai_pajak
            FROM account_move_line l JOIN account_tax t ON t.id = l.tax_line_id
            WHERE l.parent_state = ''posted'' AND l.date >= ''#DARI#'' AND l.date < ''#SAMPAI#''
            GROUP BY 1, 2, 3, 4')""");

        // ---------------- 2. POS Web ----------------
        d("pos-transaksi", p, "Header Transaksi POS", "0204,0205,0209,0210,0262,0263,0264", SQ, true, "tgl_transaksi_wib, no_struk", """
            SELECT o.name AS no_transaksi, o.pos_reference AS no_struk,
                   DATEADD(HOUR, 7, o.date_order) AS tgl_transaksi_wib, c.name AS pos, o.loc_name AS lokasi,
                   c.lantai_pos_config AS lantai, o.cashier AS kasir, o.amount_total AS nilai_transaksi,
                   o.partner_id AS id_pelanggan, o.state AS status
            FROM SARINAH_ODOO.dbo.vw_POS_Order o
            JOIN SARINAH_ODOO.dbo.POS_Config c ON c.id = o.config_id
            WHERE o.date_order >= :dariUtc AND o.date_order < :sampaiUtc
              AND o.state IN ('paid', 'done', 'invoiced')""");

        d("pos-detail", p, "Detail Barang Terjual", "0206,0207,0208,0266,0267,0268,0269,0270,0271", SQ, true, "tgl_wib, no_struk, id_baris", """
            SELECT l.id AS id_baris, o.pos_reference AS no_struk, DATEADD(HOUR, 7, o.date_order) AS tgl_wib,
                   c.name AS pos, pp.default_code AS sku, pt.name AS nama_barang, cat.complete_name AS kategori,
                   CASE WHEN pt.is_consignment = 1 THEN 'Konsinyasi' ELSE 'Beli Putus' END AS skema_pengadaan,
                   l.qty AS jumlah_terjual, l.price_unit AS harga_satuan, l.qty * l.price_unit AS penjualan_bruto,
                   l.discount AS diskon_persen, l.qty * l.price_unit - l.price_subtotal_incl AS nilai_diskon,
                   l.discount_name AS jenis_diskon, l.price_subtotal_incl AS penjualan_neto,
                   l.consignment_margin AS margin_konsinyasi
            FROM SARINAH_ODOO.dbo.vw_POS_Order_Line l
            JOIN SARINAH_ODOO.dbo.vw_POS_Order o ON o.id = l.order_id
            JOIN SARINAH_ODOO.dbo.POS_Config c ON c.id = o.config_id
            JOIN SARINAH_ODOO.dbo.vw_Product_Product pp ON pp.id = l.product_id
            JOIN SARINAH_ODOO.dbo.vw_Product_Template pt ON pt.id = pp.product_tmpl_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_product_category cat ON cat.id = pt.categ_id
            WHERE o.date_order >= :dariUtc AND o.date_order < :sampaiUtc""");

        d("promo", p, "Daftar Promo", "0272", SQ, false, "mulai DESC, kode_promo", """
            SELECT promotion_code AS kode_promo, promotion_type AS jenis_promo, from_date AS mulai,
                   to_date AS selesai, discount AS diskon_persen, total_discount AS diskon_nominal,
                   vendor_shared AS tanggungan_vendor, sarinah_shared AS tanggungan_sarinah,
                   state AS status, keterangan
            FROM SARINAH_ODOO.dbo.vw_POS_Promotion
            WHERE active = 1""");

        d("umur-barang", p, "Umur Barang saat Terjual", "0273", SQ, true, "tgl_jual_wib, no_struk, id_baris", """
            SELECT l.id AS id_baris, o.pos_reference AS no_struk, pp.default_code AS sku,
                   DATEADD(HOUR, 7, o.date_order) AS tgl_jual_wib, DATEADD(HOUR, 7, m.tgl_masuk) AS tgl_masuk_wib,
                   DATEDIFF(DAY, m.tgl_masuk, o.date_order) AS umur_hari
            FROM SARINAH_ODOO.dbo.vw_POS_Order_Line l
            JOIN SARINAH_ODOO.dbo.vw_POS_Order o ON o.id = l.order_id
            JOIN SARINAH_ODOO.dbo.vw_Product_Product pp ON pp.id = l.product_id
            LEFT JOIN (SELECT sm.product_id, MIN(sm.date) AS tgl_masuk
                       FROM SARINAH_ODOO.dbo.vw_Stock_Move sm
                       JOIN SARINAH_ODOO.dbo.stock_picking_type t ON t.id = sm.picking_type_id
                       WHERE t.code = 'incoming' AND sm.state = 'done'
                       GROUP BY sm.product_id) m ON m.product_id = l.product_id
            WHERE o.date_order >= :dariUtc AND o.date_order < :sampaiUtc""");

        d("penerimaan-barang", p, "Tanggal Penerimaan Barang dari Pemasok", "0274", SQ, true, "tgl_terima_wib, no_penerimaan", """
            SELECT pk.name AS no_penerimaan, pk.origin AS no_po, p.name AS vendor,
                   DATEADD(HOUR, 7, pk.date_done) AS tgl_terima_wib
            FROM SARINAH_ODOO.dbo.vw_Stock_Picking pk
            JOIN SARINAH_ODOO.dbo.stock_picking_type t ON t.id = pk.picking_type_id
            LEFT JOIN SARINAH_ODOO.dbo.vw_Res_Partner p ON p.id = pk.partner_id
            WHERE t.code = 'incoming' AND pk.state = 'done'
              AND pk.date_done >= :dariUtc AND pk.date_done < :sampaiUtc""");

        // ---------------- 3. Tenant Sales ----------------
        d("area-sewa", t, "Area Sewa", "0222,0223,0225,0226,0227", SQ, false, "kode_properti, id_area", """
            SELECT id AS id_area, name AS area_sewa, property_code AS kode_properti, category AS jenis_objek,
                   tenant_large AS luas_m2, total_large AS luas_total, total_large_available AS luas_tersedia,
                   rent_price AS tarif_sewa, rent_price_month AS tarif_sewa_bulanan,
                   service_charge_price_month AS service_charge_bulanan, revenue_sharing AS bagi_hasil,
                   available AS tersedia
            FROM SARINAH_ODOO.dbo.vw_Product_Template
            WHERE is_property = 1""");

        // Kolom srn_tenant_sales belum diketahui: sementara ambil 500 data terbaru apa adanya.
        d("omzet-tenant", t, "Omzet Tenant (sementara, kolom belum dipetakan)", "0229", OQ, false, "id DESC", """
            SELECT * FROM OPENQUERY(ODOO, 'SELECT * FROM srn_tenant_sales ORDER BY id DESC LIMIT 500')""");
    }

    static {
        // ---------------- 4. Legal (osTicket, database legal_siap) ----------------
        d("legal-kontrak", List.of(LEGAL), "Kontrak / Dokumen Legal",
          "0139,0140,0141,0142,0211,0212,0213,0216,0217", OT, true, "tgl_dibuat DESC, no_dokumen", """
            SELECT t.number AS no_dokumen, fm.title AS jenis_form, ht.topic AS jenis_layanan, s.name AS status,
                   o.name AS mitra, t.created AS tgl_dibuat,
                   MAX(CASE WHEN f.label LIKE 'Perihal%' THEN v.value END) AS perihal_kontrak,
                   MAX(CASE WHEN f.label LIKE 'Nama Penandatangan%' THEN v.value END) AS penandatangan_partner,
                   MAX(CASE WHEN f.label LIKE 'Jabatan Penandatangan%' THEN v.value END) AS jabatan_partner,
                   MAX(CASE WHEN f.label LIKE 'Durasi%' THEN v.value END) AS durasi,
                   MAX(CASE WHEN f.label LIKE 'Tanggal Mulai%' THEN v.value END) AS tgl_mulai,
                   MAX(CASE WHEN f.label LIKE 'Tanggal Berakhir%' THEN v.value END) AS tgl_berakhir,
                   MAX(CASE WHEN f.label LIKE 'Jaminan Pelaksanaan%' THEN v.value END) AS jaminan_pelaksanaan,
                   MAX(CASE WHEN f.label LIKE 'Jaminan Uang Muka%' THEN v.value END) AS jaminan_uang_muka,
                   MAX(CASE WHEN f.label LIKE 'Syarat dan Ketentuan%' THEN v.value END) AS syarat_khusus
            FROM #L#ticket t
            LEFT JOIN #L#ticket_status s ON s.id = t.status_id
            LEFT JOIN #L#help_topic ht ON ht.topic_id = t.topic_id
            LEFT JOIN #L#user u ON u.id = t.user_id
            LEFT JOIN #L#organization o ON o.id = u.org_id
            JOIN #L#form_entry e ON e.object_id = t.ticket_id AND e.object_type = 'T'
            JOIN #L#form fm ON fm.id = e.form_id
                 AND (fm.title IN ('Form Layanan', 'Surat Perintah Kerja') OR fm.title LIKE 'Perjanjian Pengadaan%')
            JOIN #L#form_entry_values v ON v.entry_id = e.id
            JOIN #L#form_field f ON f.id = v.field_id
            WHERE t.created >= :dari AND t.created < :sampai
            GROUP BY t.ticket_id, t.number, fm.title, ht.topic, s.name, o.name, t.created""");
    }

    static {
        // ---------------- ERP Sales (sale_order, langsung ke Odoo) ----------------
        List<String> sl = List.of("ERP Sarinah - Sales");
        d("penjualan-order", sl, "Order Penjualan (Sales Order)", "0204,0205,0209,0210", OQ, true, "tgl_order_wib, no_order", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT so.name AS no_order, so.date_order + interval ''7 hour'' AS tgl_order_wib,
                   p.name AS pelanggan, so.client_order_ref AS ref_pelanggan, so.state AS status,
                   so.invoice_status AS status_tagih,
                   so.amount_untaxed::numeric(18,2) AS nilai_sebelum_pajak,
                   so.amount_tax::numeric(18,2) AS pajak, so.amount_total::numeric(18,2) AS nilai_total
            FROM sale_order so LEFT JOIN res_partner p ON p.id = so.partner_id
            WHERE so.state IN (''sale'', ''done'')
              AND so.date_order >= timestamp ''#DARI#'' - interval ''7 hour''
              AND so.date_order <  timestamp ''#SAMPAI#'' - interval ''7 hour''')""");

        d("penjualan-detail", sl, "Detail Barang / Jasa Terjual (Sales Order)", "0206,0207,0208,0209", OQ, true, "tgl_order_wib, no_order, id_baris", """
            SELECT * FROM OPENQUERY(ODOO, '
            SELECT l.id AS id_baris, so.name AS no_order, so.date_order + interval ''7 hour'' AS tgl_order_wib,
                   pp.default_code AS sku, pt.name AS produk_layanan, pt.type AS jenis_produk,
                   c.complete_name AS kategori,
                   l.product_uom_qty::numeric(18,2) AS kuantitas, l.price_unit::numeric(18,2) AS harga_satuan,
                   l.discount::numeric(18,2) AS diskon_persen, l.price_subtotal::numeric(18,2) AS nilai_sebelum_pajak,
                   l.price_total::numeric(18,2) AS nilai_total
            FROM sale_order_line l
            JOIN sale_order so ON so.id = l.order_id
            LEFT JOIN product_product pp ON pp.id = l.product_id
            LEFT JOIN product_template pt ON pt.id = pp.product_tmpl_id
            LEFT JOIN product_category c ON c.id = pt.categ_id
            WHERE so.state IN (''sale'', ''done'') AND l.display_type IS NULL
              AND so.date_order >= timestamp ''#DARI#'' - interval ''7 hour''
              AND so.date_order <  timestamp ''#SAMPAI#'' - interval ''7 hour''')""");
    }

    static {
        // ---------------- SIGMA (PostgreSQL): listrik, air, efluen ----------------
        List<String> sg = List.of("SIGMA");
        d("sigma-listrik", sg, "Catatan Meter Listrik", "", SG, true, "tgl_catat, kode_catat", """
            SELECT r.id, r.record_code AS kode_catat, r.location_id AS id_lokasi, r.period_key AS periode,
                   r.record_date AS tgl_catat,
                   r.prev_stand_lwbp AS stand_lwbp_lalu, r.stand_lwbp, r.prev_stand_wbp AS stand_wbp_lalu, r.stand_wbp,
                   r.multiplier AS faktor_kali, r.kwh_lwbp, r.kwh_wbp, r.total_kwh,
                   r.cost_lwbp AS biaya_lwbp, r.cost_wbp AS biaya_wbp, r.sub_total AS total_biaya,
                   r.status, r.notes AS catatan, r.recorded_by AS dicatat_oleh, r.created_at, r.updated_at
            FROM electricity_meter_records r
            WHERE r.deleted_at IS NULL AND r.record_date >= :dari AND r.record_date < :sampai""");

        d("sigma-air", sg, "Catatan Meter Air", "", SG, true, "tgl_catat, kode_catat", """
            SELECT r.id, r.record_code AS kode_catat, r.location_id AS id_lokasi, r.record_date AS tgl_catat,
                   r.previous_meter AS meter_lalu, r.current_meter AS meter_sekarang, r.usage_m3 AS pemakaian_m3,
                   r.rate_per_m3 AS tarif_per_m3, r.usage_cost AS biaya,
                   r.status, r.notes AS catatan, r.recorded_by AS dicatat_oleh, r.created_at, r.updated_at
            FROM water_meter_records r
            WHERE r.deleted_at IS NULL AND r.record_date >= :dari AND r.record_date < :sampai""");

        d("sigma-efluen", sg, "Catatan Meter Efluen (Air Limbah)", "", SG, true, "tgl_catat, kode_catat", """
            SELECT r.id, r.record_code AS kode_catat, r.location_id AS id_lokasi, r.record_date AS tgl_catat,
                   r.previous_meter AS meter_lalu, r.current_meter AS meter_sekarang, r.usage_m3 AS pemakaian_m3,
                   r.status, r.notes AS catatan, r.recorded_by AS dicatat_oleh, r.created_at, r.updated_at
            FROM efluen_meter_records r
            WHERE r.deleted_at IS NULL AND r.record_date >= :dari AND r.record_date < :sampai""");

        // Kolom tabel lokasi belum dicek: sementara diambil apa adanya.
        d("sigma-lokasi-listrik", sg, "Lokasi Meter Listrik", "", SG, false, "id", "SELECT * FROM electricity_locations");
        d("sigma-lokasi-air", sg, "Lokasi Meter Air", "", SG, false, "id", "SELECT * FROM water_locations");
        d("sigma-lokasi-efluen", sg, "Lokasi Meter Efluen", "", SG, false, "id", "SELECT * FROM efluen_locations");
    }

    private MappingKatalog() {}
}
