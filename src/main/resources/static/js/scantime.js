/* =========================================================================
   Tab Pelayanan Kasir.

   Berdiri sendiri, tidak menyentuh app.js. Data dari /api/scantime, diambil
   saat tab dibuka pertama kali. Export Excel lewat /api/scantime/export
   dengan filter yang sama.
   ========================================================================= */
(function () {
    var G = window.Grafik;
    if (!G) return;

    var panel  = document.querySelector('.tab[data-panel="scantime"]');
    var tautan = document.querySelector('#tabBar a[data-tab="scantime"]');
    if (!panel || !tautan) return;

    var data = null;
    var sedangMuat = false;
    var tahunTerisi = false;

    var elKpi   = document.getElementById('kpiScan');
    var elPesan = document.getElementById('scanPesan');
    var fTahun  = document.getElementById('stTahun');
    var fBulan  = document.getElementById('stBulan');
    var fLokasi = document.getElementById('stLokasi');
    var fLantai = document.getElementById('stLantai');
    var fPos    = document.getElementById('stPos');
    var fKasir  = document.getElementById('stKasir');

    /* Milik app.js, di luar semua panel: filter dan KPI POS tidak berlaku di sini. */
    var milikPos = [document.getElementById('kpiBaris'),
                    document.getElementById('formFilter')];

    var BULAN = ['Januari', 'Februari', 'Maret', 'April', 'Mei', 'Juni',
                 'Juli', 'Agustus', 'September', 'Oktober', 'November', 'Desember'];

    /* ---------------- format ---------------- */

    function tetap(v, n) {
        return v.toLocaleString('id-ID', { minimumFractionDigits: n, maximumFractionDigits: n });
    }

    function durasi(v) {
        if (v === null || v === undefined || isNaN(v) || v <= 0) return '-';
        if (v < 1)   return Math.round(v * 60) + ' dtk';
        if (v >= 60) return tetap(v / 60, 1) + ' jam';
        return tetap(v, 2) + ' mnt';
    }

    function persen(v) {
        return (v === null || v === undefined || isNaN(v)) ? '-' : tetap(v, 1) + '%';
    }

    function aman(s) {
        return String(s).replace(/[&<>"']/g, function (c) {
            return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
        });
    }

    /* ---------------- pengambilan ---------------- */

    function filter() {
        var p = new URLSearchParams();
        if (fTahun && fTahun.value) p.set('tahun', fTahun.value);
        if (fBulan && fBulan.value) p.set('bulan', fBulan.value);
        if (fLokasi && fLokasi.value) p.set('lokasi', fLokasi.value);
        if (fLantai && fLantai.value) p.set('lantai', fLantai.value);
        if (fPos   && fPos.value)   p.set('pos',   fPos.value);
        if (fKasir && fKasir.value) p.set('kasir', fKasir.value);
        return p;
    }

    function muat(paksa) {
        if (sedangMuat) return;
        sedangMuat = true;
        pesan('Memuat…', false);

        var p = filter();
        if (paksa) p.set('muatUlang', 'true');

        fetch('/api/scantime?' + p.toString(), { headers: { 'Accept': 'application/json' } })
            .then(function (r) {
                if (r.status === 401) { keLogin(); return new Promise(function () {}); }
                if (!r.ok) throw new Error('HTTP ' + r.status);
                return r.json();
            })
            .then(function (j) {
                sedangMuat = false;
                if (j.error) { pesan(j.error + (j.rinci ? ' (' + j.rinci + ')' : ''), true); return; }
                data = j;
                halamanPos = 1;
                pesan('', false);
                isiFilter();
                gambar();
            })
            .catch(function (e) {
                sedangMuat = false;
                pesan('Server tidak bisa dihubungi. ' + e.message, true);
            });
    }

    /* Session habis selagi halaman terbuka: kembali ke login, lalu ke sini lagi. */
    function keLogin() {
        window.location.href = '/sales/login?next=' + encodeURIComponent('/sales');
    }

    /* ---------------- penyegaran otomatis ----------------
       Server mengambil ulang data tahun berjalan tiap 15 menit; halaman ini
       menanyakannya tiap 5 menit dan menggambar ulang hanya kalau memang ada
       yang baru (waktuAmbil berubah). Diam-diam: tanpa pesan "Memuat", tanpa
       kembali ke halaman 1 tabel POS.

       Ditandai X-Otomatis supaya server tidak menghitungnya sebagai aktivitas
       pengguna -- kalau dihitung, dashboard yang ditinggal terbuka akan
       memperpanjang session-nya sendiri dan tidak pernah keluar otomatis.
       Tidak jalan saat tab ini tidak terlihat atau jendelanya disembunyikan. */
    var JEDA_SEGAR = 5 * 60 * 1000;

    function muatDiam() {
        if (!data || sedangMuat || document.hidden || panel.classList.contains('tersembunyi')) return;
        fetch('/api/scantime?' + filter().toString(),
              { headers: { 'Accept': 'application/json', 'X-Otomatis': '1' } })
            .then(function (r) {
                if (r.status === 401) { keLogin(); return null; }
                return r.ok ? r.json() : null;
            })
            .then(function (j) {
                if (!j || j.error || !data) return;
                if (j.meta && data.meta && j.meta.waktuAmbil === data.meta.waktuAmbil) return;   // belum ada yang baru
                data = j;
                isiFilter();
                gambar();
            })
            .catch(function () { /* coba lagi lima menit lagi */ });
    }
    setInterval(muatDiam, JEDA_SEGAR);
    document.addEventListener('visibilitychange', function () {
        if (!document.hidden) muatDiam();     // kembali ke tab ini: langsung cek yang baru
    });

    function pesan(teks, gagal) {
        if (!elPesan) return;
        elPesan.textContent = teks || '';
        elPesan.classList.toggle('tersembunyi', !teks);
        elPesan.classList.toggle('kotak-gagal', !!gagal);
    }

    /* ---------------- filter ---------------- */

    function isiPilihan(el, semua, daftar) {
        if (!el) return;
        var dipilih = el.value;
        /* Pilihan yang sedang aktif tetap dipertahankan meskipun tidak ada di
           daftar baru, supaya filter tidak terlepas diam-diam. */
        if (dipilih && daftar.indexOf(dipilih) < 0) daftar = [dipilih].concat(daftar);
        el.innerHTML = '<option value="">' + semua + '</option>'
            + daftar.map(function (x) {
                return '<option value="' + aman(x) + '"' + (x === dipilih ? ' selected' : '')
                     + '>' + aman(x) + '</option>';
            }).join('');
    }

    function isiFilter() {
        var p = data.pilihan, m = data.meta;

        if (!tahunTerisi) {
            if (fTahun) {
                fTahun.innerHTML = (p.tahun || []).map(function (t) {
                    return '<option value="' + t + '"'
                         + (String(t) === String(m.tahun) ? ' selected' : '') + '>' + t + '</option>';
                }).join('');
            }
            if (fBulan) {
                var h = '<option value="">Semua</option>';
                for (var i = 0; i < 12; i++) h += '<option value="' + (i + 1) + '">' + BULAN[i] + '</option>';
                fBulan.innerHTML = h;
            }
            tahunTerisi = true;
        }
        isiPilihan(fLokasi, 'Semua', (p.lokasi || []).slice());
        isiPilihan(fLantai, 'Semua', (p.lantai || []).slice());
        isiPilihan(fPos,   'Semua', (p.pos   || []).slice());
        isiPilihan(fKasir, 'Semua', (p.kasir || []).slice());

        var w = document.getElementById('scanWaktu');
        if (w) w.textContent = m.waktuAmbil;
        var akhir = document.getElementById('scanTerakhir');
        if (akhir) akhir.textContent = m.terakhir || '-';
        var b = document.getElementById('scanBatas');
        if (b) b.textContent = G.desimal(m.batas, 0);
        Array.prototype.forEach.call(document.querySelectorAll('.scan-batas'), function (el) {
            el.textContent = G.desimal(m.batas, 0);
        });
    }

    /* ---------------- gambar ---------------- */

    function batangDurasi(id, isi, warna) {
        var el = document.getElementById(id);
        if (!el) return;
        G.batang(el, isi || [], {
            warna: warna,
            format:     function (x) { return durasi(x.nilai); },
            keterangan: function (x) { return G.angka(x.struk) + ' transaksi'; },
            tip: function (x) {
                return '<b>' + aman(x.label) + '</b>' + (x.sub ? ' &middot; ' + aman(x.sub) : '')
                     + '<br>rata-rata ' + durasi(x.nilai)
                     + '<br>' + G.angka(x.struk) + ' transaksi';
            }
        });
    }

    /* Per Jam dan Per Hari: tandai yang paling ramai dan yang pelayanannya
       paling lama, supaya dua hal yang biasanya dicari langsung terlihat
       tanpa membandingkan batang. */
    function tandai(daftar) {
        if (!daftar || !daftar.length) return daftar;
        var ramai = daftar[0], lama = daftar[0];
        daftar.forEach(function (x) {
            if (x.struk > ramai.struk) ramai = x;
            if (x.nilai > lama.nilai)  lama  = x;
        });
        return daftar.map(function (x) {
            var t = [];
            if (x === ramai) t.push('paling ramai');
            if (x === lama)  t.push('pelayanan paling lama');
            var y = {};
            for (var k in x) y[k] = x[k];
            if (t.length) y.sub = t.join(' · ');
            return y;
        });
    }

    function gambar() {
        if (!data) return;

        if (elKpi) {
            elKpi.innerHTML = data.kpi.map(function (k, i) {
                var v = k.format === 'durasi' ? durasi(k.nilai)
                      : k.format === 'persen' ? persen(k.nilai)
                      : G.angka(k.nilai);
                return '<div class="kpi' + (k.utama ? ' kpi-utama' : '') + ' masuk" style="--tunda:'
                     + (i * 45) + 'ms"><span class="kpi-judul">' + aman(k.judul) + '</span>'
                     + '<span class="kpi-angka">' + v + '</span></div>';
            }).join('');
        }

        var wSebar = document.getElementById('chart-scan-sebaran');
        if (wSebar) {
            G.batang(wSebar, data.sebaran || [], {
                warna: '#D4537E',
                format:     function (x) { return G.angka(x.struk) + ' trx'; },
                keterangan: function (x) { return persen(x.persen) + ' dari semua'; },
                tip: function (x) {
                    return '<b>' + aman(x.label) + '</b>' + (x.sub ? ' &middot; ' + aman(x.sub) : '')
                         + '<br>' + G.angka(x.struk) + ' transaksi<br>' + persen(x.persen) + ' dari semua transaksi';
                }
            });
        }

        batangDurasi('chart-scan-hari', tandai(data.hari), '#7F77DD');
        batangDurasi('chart-scan-jam',  tandai(data.jam),  '#1D9E75');

        var wBulan = document.getElementById('chart-scan-bulan');
        if (wBulan) {
            var bln = data.bulan || { label: [], total: [], seri: [] };
            G.kolomTren(wBulan, bln, {
                format: durasi,
                sumbu:  function (x) { return G.desimal(x, 1) + ' mnt'; },
                judul:  'Rata-rata',
                tambahan: function (i) {
                    return bln.struk && bln.struk[i] != null ? '<br>' + G.angka(bln.struk[i]) + ' transaksi' : '';
                }
            });
            ringkasBulan(bln);
        }

        tabelPos();
    }

    /* Per POS dipecah per halaman: satu lokasi bisa punya puluhan mesin. */
    var PER_HALAMAN = 10;
    var halamanPos = 1;

    /* Satu baris ringkas di bawah judul Per Bulan: bulan tercepat dan terlama.
       Bulan dengan kurang dari 20 transaksi tidak ikut dibandingkan -- tiga
       struk saja bisa menjadikannya "terlama", seperti aturan di Per Jam. */
    var MIN_BULAN = 20;
    function ringkasBulan(bln) {
        var el = document.getElementById('ringkasBulan');
        if (!el) return;
        var calon = [];
        (bln.label || []).forEach(function (x, i) {
            if (!bln.struk || bln.struk[i] >= MIN_BULAN) calon.push(i);
        });
        if (calon.length < 2) { el.textContent = ''; return; }
        var cepat = calon[0], lama = calon[0];
        calon.forEach(function (i) {
            if (bln.total[i] < bln.total[cepat]) cepat = i;
            if (bln.total[i] > bln.total[lama])  lama  = i;
        });
        el.innerHTML = 'Tercepat <strong>' + aman(bln.label[cepat]) + '</strong> (' + durasi(bln.total[cepat]) + ')'
                     + ' &middot; terlama <strong>' + aman(bln.label[lama]) + '</strong> (' + durasi(bln.total[lama]) + ')';
    }

    function tabelPos() {
        var t = document.getElementById('tabelScanPos');
        var nav = document.getElementById('halamanPos');
        if (!t) return;
        var baris = data.pos || [];
        if (!baris.length) {
            t.innerHTML = '<tbody><tr><td class="kosong">Tidak ada data</td></tr></tbody>';
            if (nav) nav.innerHTML = '';
            return;
        }

        var jumlahHal = Math.ceil(baris.length / PER_HALAMAN);
        if (halamanPos > jumlahHal) halamanPos = jumlahHal;
        if (halamanPos < 1) halamanPos = 1;
        var dari = (halamanPos - 1) * PER_HALAMAN;
        var potong = baris.slice(dari, dari + PER_HALAMAN);

        var batas = G.desimal(data.meta.batas, 0);
        var h = '<thead><tr>'
              + '<th title="Nama mesin kasir di Odoo">POS</th>'
              + '<th title="Dibaca dari nama POS; - kalau nama POS tidak memuat kode lantai">Lantai</th>'
              + '<th class="ka" title="Jumlah struk di POS ini">Transaksi</th>'
              + '<th class="ka" title="Rata-rata lama pelayanan per transaksi, tanpa struk di atas ' + batas + ' menit">Rata-rata</th>'
              + '<th class="ka" title="Transaksi paling cepat di POS ini">Tercepat</th>'
              + '<th class="ka" title="Transaksi paling lama di POS ini, termasuk struk tidak wajar">Terlama</th>'
              + '<th class="ka" title="Struk tidak wajar: tidak dihitung dalam rata-rata">&gt; ' + batas + ' mnt</th>'
              + '</tr></thead><tbody>';
        potong.forEach(function (x) {
            h += '<tr><td>' + aman(x.label) + '</td><td>' + aman(x.lantai || '-') + '</td>'
               + '<td class="ka num">' + G.angka(x.struk) + '</td>'
               + '<td class="ka num">' + durasi(x.nilai) + '</td>'
               + '<td class="ka num">' + durasi(x.tercepat) + '</td>'
               + '<td class="ka num">' + durasi(x.terlama) + '</td>'
               + '<td class="ka num">' + G.angka(x.janggal) + '</td></tr>';
        });
        t.innerHTML = h + '</tbody>';

        if (!nav) return;
        if (jumlahHal <= 1) {
            nav.innerHTML = '<span class="halaman-info">' + G.angka(baris.length) + ' POS</span>';
            return;
        }
        nav.innerHTML =
              '<span class="halaman-info">' + G.angka(dari + 1) + '–' + G.angka(dari + potong.length)
            + ' dari ' + G.angka(baris.length) + ' POS</span>'
            + '<span class="halaman-tombol">'
            +   '<button type="button" class="btn btn-ghost" data-hal="' + (halamanPos - 1) + '"'
            +     (halamanPos === 1 ? ' disabled' : '') + ' aria-label="Halaman sebelumnya">‹</button>'
            +   '<span class="halaman-ke">' + halamanPos + ' / ' + jumlahHal + '</span>'
            +   '<button type="button" class="btn btn-ghost" data-hal="' + (halamanPos + 1) + '"'
            +     (halamanPos === jumlahHal ? ' disabled' : '') + ' aria-label="Halaman berikutnya">›</button>'
            + '</span>';
    }

    var navPos = document.getElementById('halamanPos');
    if (navPos) navPos.addEventListener('click', function (ev) {
        var b = ev.target.closest('button[data-hal]');
        if (!b || b.disabled) return;
        halamanPos = parseInt(b.getAttribute('data-hal'), 10) || 1;
        tabelPos();
    });

    /* ---------------- export ---------------- */

    function exportExcel() {
        var tombol = document.getElementById('scanExport');
        if (tombol) { tombol.disabled = true; tombol.textContent = 'Menyiapkan…'; }

        fetch('/api/scantime/export?' + filter().toString())
            .then(function (r) {
                if (r.status === 401) { keLogin(); return new Promise(function () {}); }
                if (!r.ok) return r.text().then(function (t) { throw new Error(t || ('HTTP ' + r.status)); });
                var cd = r.headers.get('Content-Disposition') || '';
                var m  = /filename="([^"]+)"/.exec(cd);
                return r.blob().then(function (b) { return { blob: b, nama: m ? m[1] : 'pelayanan-kasir.xlsx' }; });
            })
            .then(function (x) {
                var url = URL.createObjectURL(x.blob);
                var a = document.createElement('a');
                a.href = url;
                a.download = x.nama;
                document.body.appendChild(a);
                a.click();
                a.remove();
                setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
            })
            .catch(function (e) { pesan('Export gagal: ' + e.message, true); })
            .then(function () {
                if (tombol) { tombol.disabled = false; tombol.textContent = 'Export Excel'; }
            });
    }

    /* ---------------- bagian milik POS ---------------- */

    function aturMilikPos() {
        /* Tab non-POS (Pelayanan Kasir, Vendor DO): filter dan KPI POS disembunyikan. */
        var disini = Array.prototype.some.call(
            document.querySelectorAll('.tab[data-panel="scantime"], .tab[data-panel="vendordo"]'),
            function (p) { return !p.classList.contains('tersembunyi'); });
        milikPos.forEach(function (el) { if (el) el.classList.toggle('tersembunyi', disini); });
    }

    if (window.MutationObserver) {
        new MutationObserver(aturMilikPos).observe(panel, { attributes: true, attributeFilter: ['class'] });
    }
    aturMilikPos();

    /* ---------------- pemicu ---------------- */

    tautan.addEventListener('click', function () {
        setTimeout(function () {
            aturMilikPos();
            if (!data && !sedangMuat) muat(false);
            else if (data) gambar();   // SVG yang digambar saat tersembunyi lebarnya nol
        }, 0);
    });

    Array.prototype.forEach.call(
        document.querySelectorAll('#tabBar a:not([data-tab="scantime"])'),
        function (a) { a.addEventListener('click', function () { setTimeout(aturMilikPos, 0); }); });

    if (!panel.classList.contains('tersembunyi')) setTimeout(function () { muat(false); }, 300);

    /* Ganti tahun: daftar lokasi, POS, dan kasir tahun lalu belum tentu ada tahun ini. */
    if (fTahun) fTahun.addEventListener('change', function () {
        if (fLokasi) fLokasi.value = '';
        if (fLantai) fLantai.value = '';
        if (fPos)   fPos.value = '';
        if (fKasir) fKasir.value = '';
        muat(false);
    });
    ['stBulan', 'stLokasi', 'stLantai', 'stPos', 'stKasir'].forEach(function (id) {
        var el = document.getElementById(id);
        if (el) el.addEventListener('change', function () { muat(false); });
    });

    var tMuat = document.getElementById('scanMuatUlang');
    if (tMuat) tMuat.addEventListener('click', function () { muat(true); });
    var tExport = document.getElementById('scanExport');
    if (tExport) tExport.addEventListener('click', exportExcel);

    var jeda = null;
    window.addEventListener('resize', function () {
        clearTimeout(jeda);
        jeda = setTimeout(function () {
            if (data && !panel.classList.contains('tersembunyi')) gambar();
        }, 200);
    });
})();
