package com.sarinah.peoplecounter.service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Penulis .xlsx yang menulis baris demi baris langsung ke aliran keluaran,
 * tanpa menampung seluruh isinya di memori.
 *
 * Kenapa tidak Apache POI: untuk tabel polos, POI menambah belasan megabita
 * dependensi, dan versi tanpa-aliran-nya menampung seluruh workbook di memori
 * -- ratusan ribu baris transaksi setahun bisa menghabiskan heap. Berkas .xlsx
 * hanya zip berisi beberapa XML, dan yang dibutuhkan di sini sedikit: teks,
 * angka, tanggal, jam, rumus, baris judul tebal yang dibekukan, dan beberapa
 * sheet.
 *
 * BEBERAPA SHEET
 * Sheet ditulis satu per satu -- isi zip tidak bisa diselang-seling -- tapi
 * urutan tampilnya di Excel bebas: parameter "posisi" pada sheet() menentukan
 * letak tab-nya. Dengan begitu sheet detail bisa ditulis lebih dulu (sambil
 * mengumpulkan angka ringkasan), lalu sheet ringkasan ditaruh paling depan.
 *
 * RUMUS
 * Disimpan bersama nilai hasilnya (cache), jadi berkas langsung menampilkan
 * angka meski dibuka di penampil yang tidak menghitung rumus, dan workbook
 * ditandai fullCalcOnLoad supaya Excel tetap menghitung ulang saat dibuka.
 *
 * Pemakaian:
 *   try (ExcelAliran x = new ExcelAliran(out)) {
 *       x.sheet("Detail", 1, lebar);
 *       x.baris().teks("Tanggal").teks("Lama").judul();
 *       x.baris().tanggal(waktu).desimal(2.5).selesai();
 *       x.sheet("Ringkasan", 0, lebar2);
 *       x.baris().teks("Rata-rata").rumus("AVERAGE(Detail!B:B)", 2.5, ExcelAliran.DESIMAL).selesai();
 *   }
 */
public final class ExcelAliran implements AutoCloseable {

    /** Batas Excel 1.048.576 baris, disisakan sedikit untuk judul dan catatan. */
    public static final int BARIS_MAKS = 1_048_000;

    /* Gaya, sesuai urutan cellXfs di styles.xml di bawah. */
    public static final int BIASA        = 0;
    public static final int JUDUL        = 1;   // tebal
    public static final int TANGGAL      = 2;   // numFmt 14, ikut format tanggal Windows pengguna
    public static final int JAM          = 3;   // numFmt 21, h:mm:ss
    public static final int DESIMAL      = 4;   // 0.00
    public static final int MENIT_DETIK  = 5;   // [m]:ss -- pecahan hari ditampilkan menit:detik
    public static final int RIBUAN       = 6;   // #,##0
    public static final int TEBAL_DESIMAL = 7;
    public static final int TEBAL_RIBUAN  = 8;
    public static final int TEBAL_MENIT_DETIK = 9;
    public static final int MIRING       = 10;  // catatan

    private static final LocalDateTime NOL_EXCEL = LocalDateTime.of(1899, 12, 30, 0, 0);

    private final ZipOutputStream zip;
    private final Writer w;
    private final StringBuilder sel = new StringBuilder(256);

    private record Sheet(String nama, int posisi, int nomor) { }
    private final List<Sheet> sheets = new ArrayList<>();
    private boolean sheetTerbuka = false;
    private int nomorBaris = 0;
    private int nomorKolom = 0;

    public ExcelAliran(OutputStream keluar) {
        this.zip = new ZipOutputStream(keluar, StandardCharsets.UTF_8);
        this.w   = new OutputStreamWriter(zip, StandardCharsets.UTF_8);
    }

    /**
     * Membuka sheet baru; sheet sebelumnya otomatis ditutup.
     *
     * @param posisi urutan tab di Excel, 0 = paling kiri
     * @param barisBeku jumlah baris atas yang dibekukan (0 = tidak ada)
     */
    public ExcelAliran sheet(String nama, int posisi, int[] lebarKolom, int barisBeku) throws IOException {
        tutupSheet();
        Sheet s = new Sheet(namaSheetAman(nama), posisi, sheets.size() + 1);
        sheets.add(s);
        zip.putNextEntry(new ZipEntry("xl/worksheets/sheet" + s.nomor() + ".xml"));
        w.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">");
        if (barisBeku > 0) {
            w.write("<sheetViews><sheetView workbookViewId=\"0\">"
                    + "<pane ySplit=\"" + barisBeku + "\" topLeftCell=\"A" + (barisBeku + 1)
                    + "\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>");
        }
        if (lebarKolom != null && lebarKolom.length > 0) {
            w.write("<cols>");
            for (int i = 0; i < lebarKolom.length; i++) {
                w.write("<col min=\"" + (i + 1) + "\" max=\"" + (i + 1) + "\" width=\""
                        + lebarKolom[i] + "\" customWidth=\"1\"/>");
            }
            w.write("</cols>");
        }
        w.write("<sheetData>");
        sheetTerbuka = true;
        nomorBaris = 0;
        return this;
    }

    public ExcelAliran sheet(String nama, int posisi, int[] lebarKolom) throws IOException {
        return sheet(nama, posisi, lebarKolom, 1);
    }

    /** Nama sheet yang aman dipakai di rumus: 'Nama Sheet'!A1. */
    public static String rujuk(String namaSheet) {
        return "'" + namaSheetAman(namaSheet).replace("'", "''") + "'!";
    }

    public int jumlahBaris() { return nomorBaris; }

    /* ------------------------------------------------------------------ */

    public ExcelAliran baris() {
        nomorBaris++;
        nomorKolom = 0;
        sel.setLength(0);
        return this;
    }

    /** Melompati satu sel. */
    public ExcelAliran kosong() { ref(); return this; }

    public ExcelAliran teks(String v) { return teks(v, BIASA); }

    public ExcelAliran teks(String v, int gaya) {
        String ref = ref();
        if (v == null || v.isEmpty()) return this;      // sel kosong cukup dilewati
        sel.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"")
           .append(gaya(gaya)).append("><is><t xml:space=\"preserve\">")
           .append(escape(v)).append("</t></is></c>");
        return this;
    }

    public ExcelAliran angka(double v)            { return angka(v, BIASA); }
    public ExcelAliran desimal(double v)          { return angka(v, DESIMAL); }

    public ExcelAliran angka(double v, int gaya) {
        String ref = ref();
        if (Double.isNaN(v) || Double.isInfinite(v)) return this;
        sel.append("<c r=\"").append(ref).append('"').append(gaya(gaya))
           .append("><v>").append(angkaXml(v)).append("</v></c>");
        return this;
    }

    /**
     * Rumus beserta hasilnya. Tanpa tanda "=" di depan.
     * @param cache nilai yang ditampilkan sebelum Excel menghitung ulang;
     *              NaN kalau hasilnya teks kosong ("").
     */
    public ExcelAliran rumus(String rumus, double cache, int gaya) {
        String ref = ref();
        sel.append("<c r=\"").append(ref).append('"').append(gaya(gaya));
        if (Double.isNaN(cache) || Double.isInfinite(cache)) {
            sel.append(" t=\"str\"><f>").append(escape(rumus)).append("</f><v></v></c>");
        } else {
            sel.append("><f>").append(escape(rumus)).append("</f><v>")
               .append(angkaXml(cache)).append("</v></c>");
        }
        return this;
    }

    /** Tanggal saja; jamnya dibuang dari nilai, bukan sekadar disembunyikan. */
    public ExcelAliran tanggal(LocalDateTime v) {
        if (v == null) { ref(); return this; }
        return angka(ChronoUnit.DAYS.between(NOL_EXCEL.toLocalDate(), v.toLocalDate()), TANGGAL);
    }

    /**
     * Jam saja, sebagai pecahan hari -- tetap bisa diurutkan dan dihitung di Excel.
     *
     * Dihitung langsung dari detik dalam sehari, BUKAN serial penuh dikurangi
     * bagian bulatnya. Cara yang kedua mengurangkan dua bilangan sekitar
     * 46.000 dan kehilangan presisi di belakang koma: 23:59:59 terbaca
     * 23:59:58 di LibreOffice.
     */
    public ExcelAliran jam(LocalDateTime v) {
        if (v == null) { ref(); return this; }
        double detik = v.toLocalTime().toSecondOfDay() + v.getNano() / 1e9;
        return angka(detik / 86_400.0, JAM);
    }

    /** Menutup baris biasa. */
    public void selesai() throws IOException {
        tulisBaris();
    }

    /** Menutup baris judul: semua sel teks di baris ini ditebalkan. */
    public void judul() throws IOException {
        String isi = sel.toString().replace(" t=\"inlineStr\">", " t=\"inlineStr\" s=\"" + JUDUL + "\">");
        sel.setLength(0);
        sel.append(isi);
        tulisBaris();
    }

    @Override
    public void close() throws IOException {
        tutupSheet();
        if (sheets.isEmpty()) sheet("Data", 0, null, 0);   // xlsx wajib punya satu sheet
        tutupSheet();

        List<Sheet> urut = new ArrayList<>(sheets);
        urut.sort((a, b) -> Integer.compare(a.posisi(), b.posisi()));

        StringBuilder tipe = new StringBuilder("""
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
                """);
        StringBuilder daftar = new StringBuilder();
        StringBuilder rels = new StringBuilder("""
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                """);
        for (Sheet s : sheets) {
            tipe.append("<Override PartName=\"/xl/worksheets/sheet").append(s.nomor())
                .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>\n");
            rels.append("<Relationship Id=\"rId").append(s.nomor())
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
                .append(s.nomor()).append(".xml\"/>\n");
        }
        for (Sheet s : urut) {
            daftar.append("<sheet name=\"").append(escape(s.nama())).append("\" sheetId=\"")
                  .append(s.nomor()).append("\" r:id=\"rId").append(s.nomor()).append("\"/>");
        }
        tipe.append("</Types>");
        rels.append("<Relationship Id=\"rIdGaya\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>\n")
            .append("</Relationships>");

        tulisBerkas("[Content_Types].xml", tipe.toString());
        tulisBerkas("_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>""");
        tulisBerkas("xl/workbook.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                <sheets>#DAFTAR#</sheets>
                <calcPr calcId="191029" fullCalcOnLoad="1"/>
                </workbook>""".replace("#DAFTAR#", daftar.toString()));
        tulisBerkas("xl/_rels/workbook.xml.rels", rels.toString());
        tulisBerkas("xl/styles.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                <numFmts count="1"><numFmt numFmtId="164" formatCode="[m]:ss"/></numFmts>
                <fonts count="3">
                <font><sz val="11"/><name val="Calibri"/></font>
                <font><b/><sz val="11"/><name val="Calibri"/></font>
                <font><i/><sz val="10"/><color rgb="FF666666"/><name val="Calibri"/></font>
                </fonts>
                <fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>
                <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
                <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
                <cellXfs count="11">
                <xf numFmtId="0"   fontId="0" fillId="0" borderId="0" xfId="0"/>
                <xf numFmtId="0"   fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>
                <xf numFmtId="14"  fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="21"  fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="2"   fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="164" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="3"   fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="2"   fontId="1" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyFont="1"/>
                <xf numFmtId="3"   fontId="1" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyFont="1"/>
                <xf numFmtId="164" fontId="1" fillId="0" borderId="0" xfId="0" applyNumberFormat="1" applyFont="1"/>
                <xf numFmtId="0"   fontId="2" fillId="0" borderId="0" xfId="0" applyFont="1"/>
                </cellXfs>
                <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>
                </styleSheet>""");
        zip.finish();
        w.close();
    }

    /* ------------------------------------------------------------------ */

    private void tutupSheet() throws IOException {
        if (!sheetTerbuka) return;
        w.write("</sheetData></worksheet>");
        w.flush();
        zip.closeEntry();
        sheetTerbuka = false;
    }

    private void tulisBaris() throws IOException {
        if (!sheetTerbuka) throw new IllegalStateException("Panggil sheet() dulu.");
        w.write("<row r=\"" + nomorBaris + "\">");
        w.write(sel.toString());
        w.write("</row>");
    }

    private String ref() {
        String r = kolom(nomorKolom) + nomorBaris;
        nomorKolom++;
        return r;
    }

    private static String gaya(int g) {
        return g == 0 ? "" : " s=\"" + g + "\"";
    }

    /** 0 -> A, 25 -> Z, 26 -> AA. */
    public static String kolom(int i) {
        StringBuilder b = new StringBuilder();
        i++;
        while (i > 0) {
            int sisa = (i - 1) % 26;
            b.insert(0, (char) ('A' + sisa));
            i = (i - 1) / 26;
        }
        return b.toString();
    }

    private static String angkaXml(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return Long.toString((long) v);
        return Double.toString(v);
    }

    private void tulisBerkas(String nama, String isi) throws IOException {
        zip.putNextEntry(new ZipEntry(nama));
        w.write(isi);
        w.flush();
        zip.closeEntry();
    }

    /** Nama sheet: maksimal 31 karakter dan tanpa : \ / ? * [ ] */
    private static String namaSheetAman(String s) {
        String t = (s == null || s.isBlank() ? "Data" : s).replaceAll("[:\\\\/?*\\[\\]]", " ");
        return t.length() > 31 ? t.substring(0, 31) : t;
    }

    /** Escape XML, sekaligus membuang karakter kendali yang ditolak Excel. */
    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> b.append("&amp;");
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '"' -> b.append("&quot;");
                default -> {
                    if (c == '\t' || c == '\n' || c == '\r' || c >= 0x20) b.append(c);
                }
            }
        }
        return b.toString();
    }
}
