package com.sarinah.peoplecounter.service;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Penulis .xlsx satu sheet yang menulis baris demi baris langsung ke aliran
 * keluaran, tanpa menampung seluruh isinya di memori.
 *
 * Kenapa tidak Apache POI: untuk satu tabel polos, POI menambah belasan
 * megabita dependensi, dan versi tanpa-aliran-nya menampung seluruh workbook
 * di memori -- ratusan ribu baris transaksi setahun bisa menghabiskan heap.
 * Berkas .xlsx sendiri hanya zip berisi beberapa XML, dan yang dibutuhkan di
 * sini cukup: teks, angka, tanggal, jam, dan baris judul tebal yang dibekukan.
 *
 * Pemakaian:
 *   try (ExcelAliran x = new ExcelAliran(out, "Lama Pelayanan", lebarKolom)) {
 *       x.baris().teks("Tanggal").teks("Lama").judul();
 *       x.baris().tanggal(waktu).angka(2.5).selesai();
 *   }
 */
public final class ExcelAliran implements AutoCloseable {

    /** Batas Excel 1.048.576 baris, disisakan sedikit untuk judul dan catatan. */
    public static final int BARIS_MAKS = 1_048_000;

    /* Gaya, sesuai urutan cellXfs di styles.xml di bawah. */
    private static final int GAYA_BIASA   = 0;
    private static final int GAYA_JUDUL   = 1;
    private static final int GAYA_TANGGAL = 2;   // numFmt 14, ikut format tanggal Windows pengguna
    private static final int GAYA_JAM     = 3;   // numFmt 21, h:mm:ss
    private static final int GAYA_DESIMAL = 4;   // numFmt 2, 0.00

    private static final LocalDateTime NOL_EXCEL = LocalDateTime.of(1899, 12, 30, 0, 0);

    private final ZipOutputStream zip;
    private final Writer w;
    private final StringBuilder sel = new StringBuilder(256);
    private int nomorBaris = 0;
    private int nomorKolom = 0;

    public ExcelAliran(OutputStream keluar, String namaSheet, int[] lebarKolom) throws IOException {
        this.zip = new ZipOutputStream(keluar, StandardCharsets.UTF_8);
        this.w   = new OutputStreamWriter(zip, StandardCharsets.UTF_8);

        tulisBerkas("[Content_Types].xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                <Default Extension="xml" ContentType="application/xml"/>
                <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
                </Types>""");

        tulisBerkas("_rels/.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>""");

        tulisBerkas("xl/workbook.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                <sheets><sheet name="#NAMA#" sheetId="1" r:id="rId1"/></sheets>
                </workbook>""".replace("#NAMA#", escape(namaSheetAman(namaSheet))));

        tulisBerkas("xl/_rels/workbook.xml.rels", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
                </Relationships>""");

        tulisBerkas("xl/styles.xml", """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                <fonts count="2">
                <font><sz val="11"/><name val="Calibri"/></font>
                <font><b/><sz val="11"/><name val="Calibri"/></font>
                </fonts>
                <fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>
                <borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>
                <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
                <cellXfs count="5">
                <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
                <xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/>
                <xf numFmtId="14" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="21" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                <xf numFmtId="2" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>
                </cellXfs>
                <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>
                </styleSheet>""");

        /* Sheet-nya dibiarkan terbuka sampai close(): baris ditulis langsung ke
           dalam entri zip ini satu per satu. */
        zip.putNextEntry(new ZipEntry("xl/worksheets/sheet1.xml"));
        w.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<sheetViews><sheetView workbookViewId=\"0\">"
                + "<pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>"
                + "</sheetView></sheetViews>");
        if (lebarKolom != null && lebarKolom.length > 0) {
            w.write("<cols>");
            for (int i = 0; i < lebarKolom.length; i++) {
                w.write("<col min=\"" + (i + 1) + "\" max=\"" + (i + 1) + "\" width=\""
                        + lebarKolom[i] + "\" customWidth=\"1\"/>");
            }
            w.write("</cols>");
        }
        w.write("<sheetData>");
    }

    public int jumlahBaris() { return nomorBaris; }

    /* ------------------------------------------------------------------ */

    public ExcelAliran baris() {
        nomorBaris++;
        nomorKolom = 0;
        sel.setLength(0);
        return this;
    }

    public ExcelAliran teks(String v) {
        String ref = ref();
        if (v == null || v.isEmpty()) return this;      // sel kosong cukup dilewati
        sel.append("<c r=\"").append(ref).append("\" t=\"inlineStr\"")
           .append(gaya(GAYA_BIASA)).append("><is><t xml:space=\"preserve\">")
           .append(escape(v)).append("</t></is></c>");
        return this;
    }

    public ExcelAliran angka(double v) {
        return angka(v, GAYA_BIASA);
    }

    public ExcelAliran desimal(double v) {
        return angka(v, GAYA_DESIMAL);
    }

    /** Tanggal saja; jamnya dibuang dari nilai, bukan sekadar disembunyikan. */
    public ExcelAliran tanggal(LocalDateTime v) {
        if (v == null) { ref(); return this; }
        return angka(ChronoUnit.DAYS.between(NOL_EXCEL.toLocalDate(), v.toLocalDate()), GAYA_TANGGAL);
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
        return angka(detik / 86_400.0, GAYA_JAM);
    }

    /** Menutup baris biasa. */
    public void selesai() throws IOException {
        tulisBaris(false);
    }

    /** Menutup baris judul: tebal. */
    public void judul() throws IOException {
        /* Gaya tebal disisipkan ke tiap sel teks yang sudah terkumpul. */
        String isi = sel.toString().replace(" t=\"inlineStr\">", " t=\"inlineStr\" s=\"" + GAYA_JUDUL + "\">");
        sel.setLength(0);
        sel.append(isi);
        tulisBaris(true);
    }

    @Override
    public void close() throws IOException {
        w.write("</sheetData></worksheet>");
        w.flush();
        zip.closeEntry();
        zip.finish();
        w.close();
    }

    /* ------------------------------------------------------------------ */

    private ExcelAliran angka(double v, int gaya) {
        String ref = ref();
        if (Double.isNaN(v) || Double.isInfinite(v)) return this;
        sel.append("<c r=\"").append(ref).append('"').append(gaya(gaya))
           .append("><v>").append(angkaXml(v)).append("</v></c>");
        return this;
    }

    private void tulisBaris(boolean judul) throws IOException {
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

    private static String kolom(int i) {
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
