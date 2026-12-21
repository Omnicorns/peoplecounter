/* =========================================================================
   Tab Vendor DO & Return.

   Berdiri sendiri seperti scantime.js. Data dari /api/vendordo (per hari,
   brand, vendor, lokasi), diambil saat tab dibuka. Filter brand/vendor/lokasi
   diterapkan di peramban, jadi ganti filter tidak perlu ke server. Ganti
   tanggal = ambil ulang dari server.
   ========================================================================= */
(function () {
    var G = window.Grafik;
    var panel  = document.querySelector('.tab[data-panel="vendordo"]');
    var tautan = document.querySelector('#tabBar a[data-tab="vendordo"]');
    if (!G || !panel || !tautan) return;

    var semua = null;          // baris dari server
    var sedangMuat = false, antri = null, jedaTgl = null;
    var urutBrand = { kolom: 'qtyDo', turun: true };
    var hlmBrand = 1, hlmHarian = 1, PER_HLM = 25;

    var $ = function (id) { return document.getElementById(id); };
    var fDari = $('vdDari'), fSampai = $('vdSampai'),
        fBrand = $('vdBrand'), fVendor = $('vdVendor'), fLokasi = $('vdLokasi');
    var milikPos = [$('kpiBaris'), $('formFilter')];

    /* ---------------- format ---------------- */
    function aman(s) {
        return String(s).replace(/[&<>"']/g, function (c) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
        });
    }
    function n(v) { return G.angka(Math.round(v || 0)); }
    /** Rp 2,49 miliar / Rp 340,5 juta: satuan ditulis lengkap supaya jelas. */
    function rpJelas(v) {
        var a = Math.abs(v || 0);
        if (a >= 1e12) return 'Rp ' + G.desimal(v / 1e12, 2) + ' triliun';
        if (a >= 1e9)  return 'Rp ' + G.desimal(v / 1e9, 2) + ' miliar';
        if (a >= 1e6)  return 'Rp ' + G.desimal(v / 1e6, 1) + ' juta';
        return G.rupiah(v);
    }
    function pct(a, b) { return b > 0 ? G.desimal(a / b * 100, 1) + '%' : '-'; }
    function tgl(iso) {   // 2026-12-01 -> 01/12
        var p = String(iso).split('-'); return p[2] + '/' + p[1];
    }
    function isoHari(d) {
        return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' + String(d.getDate()).padStart(2, '0');
    }
    function pesan(t, gagal) {
        var el = $('vdPesan');
        el.textContent = t || '';
        el.classList.toggle('tersembunyi', !t);
        el.classList.toggle('kotak-gagal', !!gagal);
    }
    function keLogin() { window.location.href = '/sales/login?next=' + encodeURIComponent('/sales'); }

    /* ---------------- ambil data ---------------- */
    (function awal() {
        var kini = new Date();
        fSampai.value = isoHari(kini);
        fDari.value = isoHari(new Date(kini.getFullYear(), kini.getMonth(), 1));
    })();

    function param() {
        var p = new URLSearchParams();
        p.set('dari', fDari.value);
        p.set('sampai', fSampai.value);
        return p;
    }

    function muat(paksa) {
        if (sedangMuat) { antri = !!paksa || !!antri; return; }   // dijalankan lagi setelah yang ini selesai
        if (!fDari.value || !fSampai.value) { pesan('Isi tanggal dari dan sampai.', true); return; }
        sedangMuat = true;
        pesan('Memuat…', false);
        var p = param();
        if (paksa) p.set('muatUlang', 'true');
        fetch('/api/vendordo?' + p.toString(), { headers: { 'Accept': 'application/json' } })
            .then(function (r) {
                if (r.status === 401) { keLogin(); return new Promise(function () {}); }
                return r.json();
            })
            .then(function (j) {
                sedangMuat = false;
                if (antri !== null) { var p2 = antri; antri = null; muat(p2); return; }
                if (j.error) { pesan(j.error + (j.rinci ? ' (' + j.rinci + ')' : ''), true); return; }
                semua = j.data || [];
                $('vdWaktu').textContent = String(j.meta.waktuAmbil).replace('T', ' ').substring(0, 16);
                pesan(semua.length ? '' : 'Tidak ada Vendor DO / Return di periode ini.', false);
                isiPilihan();
                hlmBrand = hlmHarian = 1;
                gambar();
            })
            .catch(function (e) { sedangMuat = false; pesan('Server tidak bisa dihubungi. ' + e.message, true); });
    }

    /* ---------------- filter ---------------- */
    function isiSelect(el, nilai, label) {
        var lama = el.value;
        var unik = Array.from(new Set(nilai)).sort(function (a, b) { return a.localeCompare(b, 'id'); });
        el.innerHTML = '<option value="">Semua ' + label + '</option>'
            + unik.map(function (v) { return '<option>' + aman(v) + '</option>'; }).join('');
        if (unik.indexOf(lama) >= 0) el.value = lama;
    }
    function isiPilihan() {
        isiSelect(fBrand,  semua.map(function (b) { return b.brand; }),  'brand');
        isiSelect(fVendor, semua.map(function (b) { return b.vendor; }), 'vendor');
        isiSelect(fLokasi, semua.map(function (b) { return b.lokasi; }), 'lokasi');
    }
    function tersaring() {
        var br = fBrand.value, ve = fVendor.value, lo = fLokasi.value;
        return (semua || []).filter(function (b) {
            return (!br || b.brand === br) && (!ve || b.vendor === ve) && (!lo || b.lokasi === lo);
        });
    }

    /* ---------------- gambar ---------------- */
    function gambar() {
        if (!semua) return;
        var d = tersaring();
        var t = { qDo: 0, qRe: 0, dDo: 0, dRe: 0, nDo: 0, nRe: 0 };
        d.forEach(function (b) {
            if (b.jenis === 'RETURN') { t.qRe += b.qty; t.dRe += b.dokumen; t.nRe += b.nilai; }
            else { t.qDo += b.qty; t.dDo += b.dokumen; t.nDo += b.nilai; }
        });
        var kpi = [
            ['Qty DO', n(t.qDo), true], ['Qty Return', n(t.qRe), true], ['% Return', pct(t.qRe, t.qDo)],
            ['Jumlah DO', n(t.dDo)], ['Jumlah Return', n(t.dRe)], ['Nilai DO (harga jual)', rpJelas(t.nDo), false, G.rupiah(t.nDo)]
        ];
        $('kpiVd').innerHTML = kpi.map(function (k, i) {
            return '<div class="kpi' + (k[2] ? ' kpi-utama' : '') + ' masuk" style="--tunda:' + (i * 45) + 'ms">'
                 + '<span class="kpi-judul">' + k[0] + '</span><span class="kpi-angka">' + k[1] + '</span>'
                 + (k[3] ? '<span class="kpi-rinci">' + k[3] + '</span>' : '') + '</div>';
        }).join('');

        // per hari
        var hari = {}, kunci = [];
        var a = new Date(fDari.value + 'T00:00:00'), z = new Date(fSampai.value + 'T00:00:00');
        for (var x = new Date(a); x <= z; x.setDate(x.getDate() + 1)) { var k = isoHari(x); hari[k] = [0, 0]; kunci.push(k); }
        d.forEach(function (b) { if (hari[b.tanggal]) hari[b.tanggal][b.jenis === 'RETURN' ? 1 : 0] += b.qty; });
        G.kolomTren($('chart-vd-hari'), {
            label: kunci.map(tgl),
            seri: [
                { nama: 'DO',     warna: '#2563EB', nilai: kunci.map(function (k) { return hari[k][0]; }) },
                { nama: 'Return', warna: '#DC2626', nilai: kunci.map(function (k) { return hari[k][1]; }) }
            ],
            total: kunci.map(function (k) { return hari[k][0]; })
        }, { format: function (v) { return n(v) + ' pcs'; }, sumbu: G.singkat, judul: 'DO' });

        tabelBrand(d);
        tabelHarian(d);
    }

    function halaman(el, hlm, total, ganti) {
        var maks = Math.max(1, Math.ceil(total / PER_HLM));
        if (maks <= 1) { el.innerHTML = ''; return; }
        el.innerHTML = '<button class="btn btn-ghost" type="button"' + (hlm <= 1 ? ' disabled' : '') + ' data-k="-1">&lsaquo;</button>'
            + '<span> Halaman ' + hlm + ' / ' + maks + ' </span>'
            + '<button class="btn btn-ghost" type="button"' + (hlm >= maks ? ' disabled' : '') + ' data-k="1">&rsaquo;</button>';
        el.querySelectorAll('button').forEach(function (b) {
            b.onclick = function () { ganti(hlm + Number(b.getAttribute('data-k'))); };
        });
    }

    function tabelBrand(d) {
        var m = {};
        d.forEach(function (b) {
            var r = m[b.brand] || (m[b.brand] = { brand: b.brand, qtyDo: 0, qtyRe: 0, dokDo: 0, dokRe: 0, nilaiDo: 0, nilaiRe: 0 });
            if (b.jenis === 'RETURN') { r.qtyRe += b.qty; r.dokRe += b.dokumen; r.nilaiRe += b.nilai; }
            else { r.qtyDo += b.qty; r.dokDo += b.dokumen; r.nilaiDo += b.nilai; }
        });
        var baris = Object.keys(m).map(function (k) {
            var r = m[k]; r.persen = r.qtyDo > 0 ? r.qtyRe / r.qtyDo * 100 : (r.qtyRe > 0 ? Infinity : 0); return r;
        });
        var u = urutBrand;
        baris.sort(function (p, q) {
            var a = p[u.kolom], b = q[u.kolom];
            var h = typeof a === 'string' ? a.localeCompare(b, 'id') : a - b;
            return u.turun ? -h : h;
        });
        var kol = [['brand', 'Brand'], ['dokDo', 'Jumlah DO'], ['qtyDo', 'Qty DO'], ['dokRe', 'Jumlah Return'],
                   ['qtyRe', 'Qty Return'], ['persen', '% Return'], ['nilaiDo', 'Nilai DO'], ['nilaiRe', 'Nilai Return']];
        var awal = (hlmBrand - 1) * PER_HLM;
        var html = '<thead><tr>' + kol.map(function (c) {
            return '<th data-k="' + c[0] + '" style="cursor:pointer"' + (c[0] === 'brand' ? '' : ' class="ka"') + '>'
                 + c[1] + (u.kolom === c[0] ? (u.turun ? ' ▾' : ' ▴') : '') + '</th>';
        }).join('') + '</tr></thead><tbody>';
        html += baris.slice(awal, awal + PER_HLM).map(function (r) {
            return '<tr><td>' + aman(r.brand) + '</td><td class="ka num">' + n(r.dokDo) + '</td><td class="ka num">' + n(r.qtyDo)
                 + '</td><td class="ka num">' + n(r.dokRe) + '</td><td class="ka num">' + n(r.qtyRe)
                 + '</td><td class="ka num">' + pct(r.qtyRe, r.qtyDo) + '</td><td class="ka num">' + G.rupiah(r.nilaiDo)
                 + '</td><td class="ka num">' + G.rupiah(r.nilaiRe) + '</td></tr>';
        }).join('') + '</tbody>';
        var tb = $('tabelVdBrand');
        tb.innerHTML = baris.length ? html : '<tbody><tr><td class="kosong">Tidak ada data</td></tr></tbody>';
        tb.querySelectorAll('th').forEach(function (th) {
            th.onclick = function () {
                var k = th.getAttribute('data-k');
                urutBrand = { kolom: k, turun: urutBrand.kolom === k ? !urutBrand.turun : k !== 'brand' };
                hlmBrand = 1; tabelBrand(d);
            };
        });
        halaman($('halamanVdBrand'), hlmBrand, baris.length, function (h) { hlmBrand = h; tabelBrand(d); });
    }

    function tabelHarian(d) {
        var urut = d.slice().sort(function (p, q) {
            return q.tanggal.localeCompare(p.tanggal) || p.brand.localeCompare(q.brand, 'id');
        });
        var awal = (hlmHarian - 1) * PER_HLM;
        var html = '<thead><tr><th>Tanggal</th><th>Jenis</th><th>Brand</th><th>Vendor</th><th>Lokasi</th>'
                 + '<th class="ka">Jumlah</th><th class="ka">Qty</th><th class="ka">Nilai</th></tr></thead><tbody>'
                 + urut.slice(awal, awal + PER_HLM).map(function (b) {
                       return '<tr><td>' + tgl(b.tanggal) + '</td><td>' + (b.jenis === 'RETURN' ? 'Return' : 'DO') + '</td><td>'
                            + aman(b.brand) + '</td><td>' + aman(b.vendor) + '</td><td>' + aman(b.lokasi) + '</td><td class="ka num">'
                            + n(b.dokumen) + '</td><td class="ka num">' + n(b.qty) + '</td><td class="ka num">' + G.rupiah(b.nilai) + '</td></tr>';
                   }).join('') + '</tbody>';
        $('tabelVdHarian').innerHTML = urut.length ? html : '<tbody><tr><td class="kosong">Tidak ada data</td></tr></tbody>';
        halaman($('halamanVdHarian'), hlmHarian, urut.length, function (h) { hlmHarian = h; tabelHarian(d); });
    }

    /* ---------------- export ---------------- */
    function exportExcel() {
        var p = param();
        if (fBrand.value)  p.set('brand', fBrand.value);
        if (fVendor.value) p.set('vendor', fVendor.value);
        if (fLokasi.value) p.set('lokasi', fLokasi.value);
        window.location.href = '/api/vendordo/export?' + p.toString();
    }

    /* ---------------- bagian milik POS disembunyikan di tab ini ---------------- */
    function aturMilikPos() {
        if (panel.classList.contains('tersembunyi')) return;   // tab lain yang mengatur
        milikPos.forEach(function (el) { if (el) el.classList.add('tersembunyi'); });
    }
    if (window.MutationObserver) {
        new MutationObserver(function () {
            if (!panel.classList.contains('tersembunyi')) {
                aturMilikPos();
                if (!semua && !sedangMuat) muat(false); else gambar();
            }
        }).observe(panel, { attributes: true, attributeFilter: ['class'] });
    }

    /* ---------------- pemicu ---------------- */
    $('vdMuatUlang').addEventListener('click', function () { muat(true); });
    $('vdExport').addEventListener('click', exportExcel);
    [fDari, fSampai].forEach(function (el) {
        el.addEventListener('change', function () {
            clearTimeout(jedaTgl);
            jedaTgl = setTimeout(function () { muat(false); }, 500);   // tunggu kalau dua tanggal diganti berurutan
        });
    });
    [fBrand, fVendor, fLokasi].forEach(function (el) {
        el.addEventListener('change', function () { hlmBrand = hlmHarian = 1; gambar(); });
    });
    if (!panel.classList.contains('tersembunyi')) { aturMilikPos(); setTimeout(function () { muat(false); }, 300); }
})();
