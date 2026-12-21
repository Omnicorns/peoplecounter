/* =========================================================================
   Tab Vendor DO & Retur: dua tampilan.

   Warehouse Overview : DO masuk vs DO retur per tahun (sejak vendordo.tahun-awal),
                        filter lokasi + bulan (berlaku semua tahun), tren per bulan.
   Brand              : satu tahun, filter lokasi / kategori / bulan, Top 30 brand
                        (volume, jumlah DO, retur) + peringkat dengan pencarian.

   Server mengirim data ringkas per bulan (larik + kamus). Semua filter dihitung
   di peramban; hanya ganti tahun (Brand) dan Sinkronkan Data yang ke server.
   ========================================================================= */
(function () {
    var G = window.Grafik;
    var panel  = document.querySelector('.tab[data-panel="vendordo"]');
    var tautan = document.querySelector('#tabBar a[data-tab="vendordo"]');
    if (!G || !panel || !tautan) return;

    var $ = function (id) { return document.getElementById(id); };
    var BULAN = ['Jan', 'Feb', 'Mar', 'Apr', 'Mei', 'Jun', 'Jul', 'Agu', 'Sep', 'Okt', 'Nov', 'Des'];
    var BULAN_PANJANG = ['Januari', 'Februari', 'Maret', 'April', 'Mei', 'Juni', 'Juli', 'Agustus',
                         'September', 'Oktober', 'November', 'Desember'];
    var WARNA_TAHUN = ['#3B82F6', '#10B981', '#8B5CF6', '#F59E0B', '#EF4444'];
    var milikPos = [$('kpiBaris'), $('formFilter')];

    var mode = 'overview';           // overview | brand
    var ov = null, br = null;        // data dari server
    var top = 'qty';
    var sedangMuat = false;

    /* ---------------- bantu ---------------- */
    function aman(s) {
        return String(s).replace(/[&<>"']/g, function (c) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
        });
    }
    function n(v) { return G.angka(Math.round(v || 0)); }
    function pct(a, b) { return b > 0 ? G.desimal(a / b * 100, 1) + '%' : '-'; }
    function pesan(t, gagal) {
        var el = $('vdPesan');
        el.textContent = t || '';
        el.classList.toggle('tersembunyi', !t);
        el.classList.toggle('kotak-gagal', !!gagal);
    }
    function keLogin() { window.location.href = '/sales/login?next=' + encodeURIComponent('/sales'); }
    function ambil(url) {
        return fetch(url, { headers: { 'Accept': 'application/json' } }).then(function (r) {
            if (r.status === 401) { keLogin(); return new Promise(function () {}); }
            return r.json().then(function (j) {
                if (j.error) throw new Error(j.error + (j.rinci ? ' (' + j.rinci + ')' : ''));
                return j;
            });
        });
    }
    function isiSelect(el, daftar, semua, nilaiLama) {
        el.innerHTML = (semua ? '<option value="">' + semua + '</option>' : '')
            + daftar.map(function (x) {
                var v = Array.isArray(x) ? x[0] : x, t = Array.isArray(x) ? x[1] : x;
                return '<option value="' + aman(v) + '">' + aman(t) + '</option>';
            }).join('');
        if (nilaiLama != null && Array.prototype.some.call(el.options, function (o) { return o.value === String(nilaiLama); }))
            el.value = nilaiLama;
    }
    function urutTeks(a) { return a.slice().sort(function (x, y) { return x.localeCompare(y, 'id'); }); }
    function waktu(s) { $('vdWaktu').textContent = String(s || '').replace('T', ' ').substring(0, 16); }

    /* ---------------- grafik garis per tahun ---------------- */
    function garis(wadah, seri) {
        var W = 1000, H = 320, L = 62, R = 20, A = 24, B = 34;
        var maks = 0;
        seri.forEach(function (s) { s.nilai.forEach(function (v) { if (v > maks) maks = v; }); });
        if (!maks) { wadah.innerHTML = '<p class="kosong">Tidak ada data</p>'; return; }
        var langkah = Math.pow(10, Math.floor(Math.log10(maks)));
        var atas = Math.ceil(maks / langkah * 1.1) * langkah;
        var x = function (i) { return L + (W - L - R) * (i + 0.5) / 12; };
        var y = function (v) { return A + (H - A - B) * (1 - v / atas); };
        var svg = '<svg viewBox="0 0 ' + W + ' ' + H + '" preserveAspectRatio="none">';
        for (var g = 0; g <= 4; g++) {
            var gv = atas * g / 4, gy = y(gv);
            svg += '<line x1="' + L + '" x2="' + (W - R) + '" y1="' + gy + '" y2="' + gy + '" stroke="#eef1f6"/>'
                 + '<text x="' + (L - 8) + '" y="' + (gy + 4) + '" text-anchor="end" font-size="11" fill="#667085">'
                 + G.singkat(gv) + '</text>';
        }
        BULAN.forEach(function (b, i) {
            svg += '<text x="' + x(i) + '" y="' + (H - 10) + '" text-anchor="middle" font-size="12" fill="#667085">' + b + '</text>';
        });
        seri.forEach(function (s) {
            var d = s.nilai.map(function (v, i) { return (i ? 'L' : 'M') + x(i) + ' ' + y(v); }).join(' ');
            svg += '<path d="' + d + '" fill="none" stroke="' + s.warna + '" stroke-width="2.5" stroke-linejoin="round"/>';
            s.nilai.forEach(function (v, i) {
                svg += '<circle cx="' + x(i) + '" cy="' + y(v) + '" r="3.5" fill="#fff" stroke="' + s.warna + '" stroke-width="2">'
                     + '<title>' + s.nama + ' ' + BULAN_PANJANG[i] + ': ' + n(v) + ' pcs</title></circle>';
                if (v > 0) svg += '<text x="' + x(i) + '" y="' + (y(v) - 9) + '" text-anchor="middle" font-size="10" fill="#475467">'
                                + n(v) + '</text>';
            });
        });
        svg += '</svg>';
        wadah.innerHTML = '<div style="text-align:center;margin-bottom:6px">' + seri.map(function (s) {
            return '<span class="lg"><i style="border-color:' + s.warna + ';background:' + s.warna + '22"></i>' + s.nama + '</span>';
        }).join('') + '</div>' + svg;
    }

    /* =====================================================================
       WAREHOUSE OVERVIEW
       baris: [tahun, bulan, jenis(0 DO / 1 retur), iLokasi, dok, qty]
       ===================================================================== */
    function muatOverview(paksa) {
        if (sedangMuat) return;
        sedangMuat = true; pesan('Memuat…');
        ambil('/api/vendordo/overview' + (paksa ? '?muatUlang=true' : '')).then(function (j) {
            sedangMuat = false; pesan('');
            ov = j; waktu(j.waktuAmbil);
            isiSelect($('vdOvLokasi'), urutTeks(j.lokasi), 'Semua Lokasi', $('vdOvLokasi').value);
            gambarOverview();
        }).catch(function (e) { sedangMuat = false; pesan(e.message, true); });
    }

    function gambarOverview() {
        if (!ov) return;
        var lok = $('vdOvLokasi').value, bln = Number($('vdOvBulan').value || 0);
        var iLok = lok ? ov.lokasi.indexOf(lok) : -1;
        var per = {};   // tahun -> {q:[do,retur], d:[do,retur], b:[[12 bulan DO],[12 bulan retur]]}
        ov.tahun.forEach(function (t) { per[t] = { q: [0, 0], d: [0, 0], b: [new Array(12).fill(0), new Array(12).fill(0)] }; });
        ov.baris.forEach(function (r) {
            if (iLok >= 0 && r[3] !== iLok) return;
            var p = per[r[0]]; if (!p) return;
            p.b[r[2]][r[1] - 1] += r[5];
            if (bln && r[1] !== bln) return;
            p.q[r[2]] += r[5]; p.d[r[2]] += r[4];
        });
        var kartu = [['Qty Received (Masuk)', 'vd-biru', 'q', 0], ['Qty Received (Retur)', 'vd-merah', 'q', 1],
                     ['Dokumen (Masuk)', 'vd-ungu', 'd', 0], ['Dokumen (Retur)', 'vd-oranye', 'd', 1]];
        $('vdKartuTahun').innerHTML = kartu.map(function (k) {
            return '<div class="vd-kt ' + k[1] + '"><h4>' + k[0] + '</h4>' + ov.tahun.map(function (t) {
                return '<div class="baris"><span class="thn">' + t + '</span><span class="nil">' + n(per[t][k[2]][k[3]]) + '</span></div>';
            }).join('') + '</div>';
        }).join('');
        var label = ' [' + (lok || 'Semua Lokasi') + ' | ' + (bln ? BULAN_PANJANG[bln - 1] : 'Semua Bulan') + ']';
        $('vdJudulMasuk').textContent = 'Tren Qty Received per Bulan (DO Masuk)' + label;
        $('vdJudulRetur').textContent = 'Tren Qty Received per Bulan (DO Retur)' + label;
        [0, 1].forEach(function (j) {
            garis($(j ? 'vdTrenRetur' : 'vdTrenMasuk'), ov.tahun.map(function (t, i) {
                var v = per[t].b[j].slice();
                if (bln) v = v.map(function (x, k) { return k === bln - 1 ? x : 0; });
                return { nama: String(t), warna: WARNA_TAHUN[i % WARNA_TAHUN.length], nilai: v };
            }));
        });
    }

    /* =====================================================================
       BRAND
       baris: [bulan, jenis, iBrand, iLokasi, iKategori, iDokumen, qty, nilai]
       Satu dokumen bisa muncul di beberapa baris (beda brand/kategori), jadi
       jumlah DO dihitung dari dokumen unik, bukan dijumlah.
       ===================================================================== */
    function muatBrand(paksa) {
        if (sedangMuat) return;
        var t = $('vdBrTahun').value;
        sedangMuat = true; pesan('Memuat data brand ' + t + '…');
        ambil('/api/vendordo/brand?tahun=' + encodeURIComponent(t) + (paksa ? '&muatUlang=true' : '')).then(function (j) {
            sedangMuat = false; pesan('');
            br = j; waktu(j.waktuAmbil);
            isiSelect($('vdBrLokasi'), urutTeks(j.lokasi), 'Semua Lokasi', $('vdBrLokasi').value);
            isiSelect($('vdBrKategori'), urutTeks(j.kategori), 'Semua Kategori', $('vdBrKategori').value);
            gambarBrand();
        }).catch(function (e) { sedangMuat = false; pesan(e.message, true); });
    }

    function hitungBrand() {
        var lok = $('vdBrLokasi').value, kat = $('vdBrKategori').value, bln = Number($('vdBrBulan').value || 0);
        var iLok = lok ? br.lokasi.indexOf(lok) : -1, iKat = kat ? br.kategori.indexOf(kat) : -1;
        var m = {}, dokTotal = [new Set(), new Set()];
        br.baris.forEach(function (r) {
            if (bln && r[0] !== bln) return;
            if (iLok >= 0 && r[3] !== iLok) return;
            if (iKat >= 0 && r[4] !== iKat) return;
            var b = m[r[2]] || (m[r[2]] = { nama: br.brand[r[2]], qty: 0, retur: 0, dSet: [new Set(), new Set()] });
            if (r[1] === 1) b.retur += r[6]; else b.qty += r[6];
            b.dSet[r[1]].add(r[5]);
            dokTotal[r[1]].add(r[5]);
        });
        var hasil = Object.keys(m).map(function (k) {
            var b = m[k]; b.dok = b.dSet[0].size; b.dokRetur = b.dSet[1].size; delete b.dSet; return b;
        });
        hasil.dokMasuk = dokTotal[0].size;
        hasil.dokRetur = dokTotal[1].size;
        return hasil;
    }

    function gambarBrand() {
        if (!br) return;
        var semua = hitungBrand();
        var aktif = semua.filter(function (b) { return b.qty > 0; });
        var tq = 0, td = 0, tr = 0;
        semua.forEach(function (b) { tq += b.qty; tr += b.retur; });
        td = semua.dokMasuk;
        var kartu = [
            ['b1', 'Total Volume', n(tq) + ' PCS', 'Total unit produk masuk'],
            ['b2', 'Jumlah DO Masuk', n(td) + ' DO', 'DO tervalidasi'],
            ['b3', 'Brand Aktif', n(aktif.length), 'Mitra dengan DO masuk'],
            ['b4', 'Total Retur', n(tr) + ' PCS', pct(tr, tq) + ' dari volume masuk']
        ];
        $('vdKartuBrand').innerHTML = kartu.map(function (k) {
            return '<div class="vd-kb ' + k[0] + '"><span class="jdl">' + k[1] + '</span><span class="ang">' + k[2]
                 + '</span><span class="ket2">' + k[3] + '</span></div>';
        }).join('');

        var kunci = top === 'dok' ? 'dok' : top === 'retur' ? 'retur' : 'qty';
        var urut = semua.filter(function (b) { return b[kunci] > 0; })
                        .sort(function (a, b) { return b[kunci] - a[kunci] || a.nama.localeCompare(b.nama, 'id'); });
        var judul = { qty: 'Volume Quantity (PCS)', dok: 'Jumlah DO Masuk', retur: 'Volume Retur (PCS)' }[kunci];
        $('vdJudulTop').textContent = 'Top 30 Brand Berdasarkan ' + judul;
        G.batang($('vdTopChart'), urut.slice(0, 30).map(function (b) {
            return { label: aman(b.nama.toUpperCase()), nilai: b[kunci], b: b };
        }), {
            warna: kunci === 'retur' ? '#EF4444' : kunci === 'dok' ? '#F59E0B' : '#2563EB',
            format: function (x) { return n(x.nilai) + (kunci === 'dok' ? ' DO' : ' PCS'); },
            tip: function (x) {
                return '<b>' + x.label + '</b><br>DO masuk: ' + n(x.b.qty) + ' pcs (' + n(x.b.dok) + ' DO)'
                     + '<br>Retur: ' + n(x.b.retur) + ' pcs (' + pct(x.b.retur, x.b.qty) + ')';
            }
        });

        var cari = $('vdCari').value.trim().toLowerCase();
        var peringkat = urut.map(function (b, i) { b.no = i + 1; return b; })
                            .filter(function (b) { return !cari || b.nama.toLowerCase().indexOf(cari) >= 0; });
        $('vdTabelBrand').innerHTML = '<thead><tr><th>#</th><th>Nama Brand</th><th class="ka">Qty DO</th><th class="ka">Jml DO</th>'
            + '<th class="ka">Qty Retur</th><th class="ka">% Retur</th></tr></thead><tbody>'
            + (peringkat.length ? peringkat.map(function (b) {
                  return '<tr><td class="no">' + b.no + '</td><td class="nm">' + aman(b.nama) + '</td><td class="ka num">'
                       + n(b.qty) + '</td><td class="ka num">' + n(b.dok) + '</td><td class="ka num">' + n(b.retur)
                       + '</td><td class="ka num">' + pct(b.retur, b.qty) + '</td></tr>';
              }).join('') : '<tr><td colspan="6" class="kosong">Tidak ada data</td></tr>')
            + '</tbody>';
    }

    /* ---------------- ganti tampilan ---------------- */
    function pilihMode(m) {
        mode = m;
        document.querySelectorAll('.vd-subtab a[data-vd]').forEach(function (a) {
            a.classList.toggle('aktif', a.getAttribute('data-vd') === m);
        });
        $('vdOverview').classList.toggle('tersembunyi', m !== 'overview');
        $('vdBrand').classList.toggle('tersembunyi', m !== 'brand');
        $('vdJudul').textContent = m === 'overview' ? 'Warehouse Overview' : 'Dashboard Brand';
        $('vdSub').firstChild.textContent = m === 'overview'
            ? 'Perbandingan DO masuk dan DO retur per tahun. Diambil '
            : 'Performa DO masuk dan retur per brand (mitra). Diambil ';
        if (m === 'overview') { if (ov) gambarOverview(); else muatOverview(false); }
        else { if (br && String(br.tahun) === $('vdBrTahun').value) gambarBrand(); else muatBrand(false); }
    }

    function exportExcel() {
        var p = new URLSearchParams();
        if (mode === 'brand') {
            p.set('tahun', $('vdBrTahun').value);
            if ($('vdBrLokasi').value) p.set('lokasi', $('vdBrLokasi').value);
            if ($('vdBrKategori').value) p.set('kategori', $('vdBrKategori').value);
            if ($('vdBrBulan').value) p.set('bulan', $('vdBrBulan').value);
        } else {
            p.set('tahun', String(new Date().getFullYear()));
            if ($('vdOvBulan').value) p.set('bulan', $('vdOvBulan').value);
            if ($('vdOvLokasi').value) p.set('lokasi', $('vdOvLokasi').value);
        }
        window.location.href = '/api/vendordo/export?' + p.toString();
    }

    /* ---------------- isi awal filter ---------------- */
    (function awal() {
        var bln = BULAN_PANJANG.map(function (b, i) { return [String(i + 1), b]; });
        isiSelect($('vdOvBulan'), bln, 'Semua Bulan');
        isiSelect($('vdBrBulan'), bln, 'Semua Bulan');
        var kini = new Date().getFullYear(), th = [];
        for (var t = kini; t >= 2025; t--) th.push([String(t), 'Tahun ' + t]);
        isiSelect($('vdBrTahun'), th, null, String(kini));
    })();

    /* ---------------- filter POS disembunyikan di tab ini ---------------- */
    function aturMilikPos() {
        if (panel.classList.contains('tersembunyi')) return;
        milikPos.forEach(function (el) { if (el) el.classList.add('tersembunyi'); });
    }
    if (window.MutationObserver) {
        new MutationObserver(function () {
            if (!panel.classList.contains('tersembunyi')) { aturMilikPos(); pilihMode(mode); }
        }).observe(panel, { attributes: true, attributeFilter: ['class'] });
    }

    /* ---------------- pemicu ---------------- */
    document.querySelectorAll('.vd-subtab a[data-vd]').forEach(function (a) {
        a.addEventListener('click', function (e) { e.preventDefault(); pilihMode(a.getAttribute('data-vd')); });
    });
    document.querySelectorAll('#vdTopTab a').forEach(function (a) {
        a.addEventListener('click', function (e) {
            e.preventDefault();
            top = a.getAttribute('data-top');
            document.querySelectorAll('#vdTopTab a').forEach(function (x) { x.classList.toggle('aktif', x === a); });
            gambarBrand();
        });
    });
    $('vdSinkron').addEventListener('click', function () { if (mode === 'overview') muatOverview(true); else muatBrand(true); });
    $('vdExport').addEventListener('click', exportExcel);
    ['vdOvLokasi', 'vdOvBulan'].forEach(function (id) { $(id).addEventListener('change', gambarOverview); });
    ['vdBrLokasi', 'vdBrKategori', 'vdBrBulan'].forEach(function (id) { $(id).addEventListener('change', gambarBrand); });
    $('vdBrTahun').addEventListener('change', function () { muatBrand(false); });
    $('vdCari').addEventListener('input', gambarBrand);
    if (!panel.classList.contains('tersembunyi')) { aturMilikPos(); setTimeout(function () { pilihMode(mode); }, 300); }
})();
