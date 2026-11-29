/* =========================================================================
   Tab Durasi Pelayanan.

   Berdiri sendiri, tidak menyentuh app.js. Data diambil dari /api/scantime --
   bukan /api/dashboard -- dan baru diambil saat tabnya dibuka pertama kali.

   Penyembunyian dan penampilan panelnya tetap diurus app.js, lewat pasangan
   data-tab="scantime" di menu dan data-panel="scantime" di panel.
   ========================================================================= */
(function () {
    var G = window.Grafik;
    if (!G) return;

    var panel  = document.querySelector('.tab[data-panel="scantime"]');
    var tautan = document.querySelector('#tabBar a[data-tab="scantime"]');
    if (!panel || !tautan) return;

    var data = null;
    var sedangMuat = false;
    var filterTerisi = false;

    var elKpi   = document.getElementById('kpiScan');
    var elPesan = document.getElementById('scanPesan');
    var fTahun  = document.getElementById('stTahun');
    var fBulan  = document.getElementById('stBulan');
    var fLokasi = document.getElementById('stLokasi');

    /* Milik app.js, letaknya di luar semua panel tab. Filter dan KPI POS tidak
       berlaku di sini -- tab ini punya filter dan KPI-nya sendiri. */
    var milikPos = [document.getElementById('kpiBaris'),
                    document.getElementById('formFilter')];

    var BULAN = ['Januari', 'Februari', 'Maret', 'April', 'Mei', 'Juni',
                 'Juli', 'Agustus', 'September', 'Oktober', 'November', 'Desember'];

    /* ---------------- tampilan durasi ---------------- */

    /* Satuan kolom sumbernya ditentukan server lewat meta.satuan -- menit untuk
       scan_time_min_timee_order. Dua angka di belakang koma, bukan satu: angka
       pembanding dari finance pun dua desimal (2,25 menit), dan dengan satu
       desimal selisih yang nyata jadi tidak kelihatan. */
    function durasi(v) {
        if (v === null || v === undefined || isNaN(v)) return '-';
        var satuan = (data && data.meta && data.meta.satuan) || 'menit';
        if (satuan === 'detik') {
            if (v < 60) return G.desimal(v, 1) + ' dtk';
            var m = Math.floor(v / 60), d = Math.round(v % 60);
            return m + ' mnt ' + (d < 10 ? '0' : '') + d + ' dtk';
        }
        if (v <= 0) return '-';
        if (v < 1)    return Math.round(v * 60) + ' dtk';
        /* Lewat satu jam, menit sudah tidak terbaca sebagai lama pelayanan.
           Ditampilkan sebagai jam supaya ketara itu struk yang ditinggalkan. */
        if (v >= 60) return tetap(v / 60, 1) + ' jam';
        return tetap(v, 2) + ' mnt';
    }

    /* Desimalnya dipaksa tetap, tidak seperti G.desimal yang membuang nol di
       belakang: di tabel pembanding, 2,30 dan 2,3 harus sejajar di kolomnya. */
    function tetap(v, n) {
        return v.toLocaleString('id-ID',
                { minimumFractionDigits: n, maximumFractionDigits: n });
    }

    function persen(v) {
        if (v === null || v === undefined || isNaN(v)) return '-';
        return G.desimal(v, 1) + '%';
    }

    /* ---------------- pengambilan ---------------- */

    function alamat(paksa) {
        var p = new URLSearchParams();
        if (fTahun  && fTahun.value)  p.set('tahun',  fTahun.value);
        if (fBulan  && fBulan.value)  p.set('bulan',  fBulan.value);
        if (fLokasi && fLokasi.value) p.set('lokasi', fLokasi.value);
        if (paksa) p.set('muatUlang', 'true');
        return '/api/scantime?' + p.toString();
    }

    function muat(paksa) {
        if (sedangMuat) return;
        sedangMuat = true;
        pesan('Menghitung durasi pelayanan…', false);

        fetch(alamat(paksa), { headers: { 'Accept': 'application/json' } })
            .then(function (r) {
                if (!r.ok) throw new Error('HTTP ' + r.status);
                return r.json();
            })
            .then(function (j) {
                sedangMuat = false;
                if (j.error) { pesan(j.error + (j.rinci ? ' (' + j.rinci + ')' : ''), true); return; }
                data = j;
                pesan('', false);
                isiFilter();
                gambar();
            })
            .catch(function (e) {
                sedangMuat = false;
                pesan('Tidak bisa menghubungi server aplikasi. ' + e.message, true);
            });
    }

    function pesan(teks, gagal) {
        if (!elPesan) return;
        elPesan.textContent = teks || '';
        elPesan.classList.toggle('tersembunyi', !teks);
        elPesan.classList.toggle('kotak-gagal', !!gagal);
    }

    /* ---------------- filter ---------------- */

    function isiFilter() {
        var p = data.pilihan, m = data.meta;

        if (fTahun && !filterTerisi) {
            fTahun.innerHTML = (p.tahun || []).map(function (t) {
                return '<option value="' + t + '"'
                     + (String(t) === String(m.tahun) ? ' selected' : '') + '>' + t + '</option>';
            }).join('');
        }
        if (fBulan && !filterTerisi) {
            var h = '<option value="">Semua bulan</option>';
            for (var i = 0; i < 12; i++) {
                h += '<option value="' + (i + 1) + '">' + BULAN[i] + '</option>';
            }
            fBulan.innerHTML = h;
        }
        if (fLokasi) {
            var dipilih = fLokasi.value;
            fLokasi.innerHTML = '<option value="">Semua lokasi</option>'
                + (p.lokasi || []).map(function (x) {
                    return '<option value="' + x + '"'
                         + (x === dipilih ? ' selected' : '') + '>' + x + '</option>';
                }).join('');
        }
        filterTerisi = true;

        var waktu = document.getElementById('scanWaktu');
        if (waktu) waktu.textContent = m.waktuAmbil;

        var batas = document.getElementById('scanBatas');
        if (batas) batas.textContent = G.desimal(m.batas, 0);
    }

    /* ---------------- gambar ---------------- */

    function gambar() {
        if (!data) return;

        if (elKpi) {
            elKpi.innerHTML = '';
            data.kpi.forEach(function (k, i) {
                var nilai = k.format === 'durasi' ? durasi(k.nilai)
                          : k.format === 'persen' ? persen(k.nilai)
                          : G.angka(k.nilai);
                elKpi.insertAdjacentHTML('beforeend',
                    '<div class="kpi' + (k.utama ? ' kpi-utama' : '') + ' masuk" style="--tunda:'
                  + (i * 45) + 'ms">'
                  +   '<span class="kpi-judul">' + k.judul + '</span>'
                  +   '<span class="kpi-angka">' + nilai + '</span>'
                  + '</div>');
            });
        }

        var wJam = document.getElementById('chart-scan-jam');
        if (wJam) {
            G.batang(wJam, data.jam || [], {
                warna: '#1D9E75',
                format:     function (x) { return durasi(x.nilai); },
                keterangan: function (x) { return G.angka(x.struk_semua || x.struk) + ' transaksi'; },
                tip: function (x) {
                    return '<b>' + x.label + '</b><br>rata-rata ' + durasi(x.nilai)
                         + '<br>' + G.angka(x.struk_semua || x.struk) + ' transaksi';
                }
            });
        }

        var wTren = document.getElementById('chart-scan-tren');
        if (wTren) {
            G.kolomTren(wTren, data.tren || { label: [], total: [], seri: [] }, {
                format: durasi,
                sumbu:  function (x) { return G.desimal(x, 1); },
                judul:  'Rata-rata'
            });
        }

        var wHari = document.getElementById('chart-scan-hari');
        if (wHari) {
            G.batang(wHari, data.hari || [], {
                warna: '#7F77DD',
                format:     function (x) { return durasi(x.nilai); },
                keterangan: function (x) { return G.angka(x.struk_semua || x.struk) + ' transaksi'; },
                tip: function (x) {
                    return '<b>' + x.label + '</b><br>rata-rata ' + durasi(x.nilai)
                         + '<br>' + G.angka(x.struk_semua || x.struk) + ' transaksi';
                }
            });
        }

        var wSebar = document.getElementById('chart-scan-sebaran');
        if (wSebar) {
            G.batang(wSebar, data.sebaran || [], {
                warna: '#D4537E',
                format:     function (x) { return G.angka(x.struk); },
                keterangan: function (x) { return G.desimal(x.persen, 1) + '%'; },
                tip: function (x) {
                    return '<b>' + x.label + '</b><br>' + G.angka(x.struk) + ' transaksi<br>'
                         + G.desimal(x.persen, 1) + '% dari total';
                }
            });
        }

        var wLantai = document.getElementById('chart-scan-lantai');
        if (wLantai) {
            G.batang(wLantai, data.lantai || [], {
                warna: '#2A8FBD',
                format:     function (x) { return durasi(x.nilai); },
                keterangan: function (x) { return G.angka(x.struk_semua) + ' transaksi'; },
                tip: function (x) {
                    return '<b>' + x.label + '</b><br>rata-rata ' + durasi(x.nilai)
                         + '<br>' + G.angka(x.struk_semua) + ' transaksi'
                         + (x.pencilan ? '<br>' + G.angka(x.pencilan) + ' struk janggal' : '');
                }
            });
        }

        var wTerm = document.getElementById('chart-scan-terminal');
        if (wTerm) {
            G.batang(wTerm, data.terminal || [], {
                warna: '#BA7517',
                format:     function (x) { return durasi(x.nilai); },
                keterangan: function (x) { return G.angka(x.struk_semua || x.struk) + ' transaksi'; },
                tip: function (x) {
                    return '<b>' + x.label + '</b><br>rata-rata ' + durasi(x.nilai)
                         + '<br>' + G.angka(x.struk_semua || x.struk) + ' transaksi'
                         + '<br>paling lama ' + durasi(x.terlama);
                }
            });
        }

        tabel();
    }

    /* Satu kolom rata-rata saja di sini, yang sudah bersih dari struk janggal.
       Angka cara finance ada di panel pembanding sendiri -- dua kolom rata-rata
       berdampingan tanpa keterangan cuma bikin orang bertanya mana yang benar. */
    var KOLOM = '<thead><tr><th>%s</th><th class="ka">Transaksi</th>'
              + '<th class="ka">Rata-rata</th><th class="ka">Tercepat</th>'
              + '<th class="ka">Terlama</th><th class="ka">Struk Janggal</th>'
              + '</tr></thead><tbody>';

    function isiTabel(id, judul, baris) {
        var t = document.getElementById(id);
        if (!t) return;
        if (!baris || !baris.length) {
            t.innerHTML = '<tbody><tr><td class="kosong">Tidak ada data</td></tr></tbody>';
            return;
        }
        var h = KOLOM.replace('%s', judul);
        baris.forEach(function (x) {
            h += '<tr><td>' + x.label + '</td>'
               + '<td class="ka num">' + G.angka(x.struk_semua) + '</td>'
               + '<td class="ka num">' + durasi(x.nilai) + '</td>'
               + '<td class="ka num">' + durasi(x.tercepat) + '</td>'
               + '<td class="ka num">' + durasi(x.terlama) + '</td>'
               + '<td class="ka num">' + G.angka(x.pencilan) + '</td></tr>';
        });
        t.innerHTML = h + '</tbody>';
    }

    /* Pembanding dengan finance. Selisihnya ditulis dalam detik, bukan menit:
       bedanya di urutan 0,04 menit, yang kalau ditulis sebagai menit terbaca
       "0,04" dan tidak berarti apa-apa. */
    function tabelBanding() {
        var t = document.getElementById('tabelScanBanding');
        if (!t) return;
        var baris = data.lantai || [];
        if (!baris.length) {
            t.innerHTML = '<tbody><tr><td class="kosong">Tidak ada data</td></tr></tbody>';
            return;
        }
        var h = '<thead><tr><th>Lantai</th><th class="ka">Transaksi</th>'
              + '<th class="ka">Rata-rata halaman ini<br><small>tanpa struk janggal</small></th>'
              + '<th class="ka">Cara finance<br><small>semua struk dihitung</small></th>'
              + '<th class="ka">Selisih</th></tr></thead><tbody>';
        var nT = 0, sT = 0, sF = 0;
        baris.forEach(function (x) {
            var beda = (x.rata_semua - x.nilai) * 60;
            nT += x.struk_semua;
            sT += x.nilai      * x.struk_semua;
            sF += x.rata_semua * x.struk_semua;
            h += '<tr><td>' + x.label + '</td>'
               + '<td class="ka num">' + G.angka(x.struk_semua) + '</td>'
               + '<td class="ka num">' + durasi(x.nilai) + '</td>'
               + '<td class="ka num">' + durasi(x.rata_semua) + '</td>'
               + '<td class="ka num">' + (beda < 0.5 ? 'sama'
                                          : '+' + G.desimal(beda, 0) + ' dtk') + '</td></tr>';
        });
        if (nT) {
            var bedaT = (sF / nT - sT / nT) * 60;
            h += '<tr class="total"><td><strong>Semua lantai</strong></td>'
               + '<td class="ka num"><strong>' + G.angka(nT) + '</strong></td>'
               + '<td class="ka num"><strong>' + durasi(sT / nT) + '</strong></td>'
               + '<td class="ka num"><strong>' + durasi(sF / nT) + '</strong></td>'
               + '<td class="ka num"><strong>' + (bedaT < 0.5 ? 'sama'
                                          : '+' + G.desimal(bedaT, 0) + ' dtk')
               + '</strong></td></tr>';
        }
        t.innerHTML = h + '</tbody>';
    }

    function tabel() {
        isiTabel('tabelScanLantai', 'Lantai', data.lantai);
        isiTabel('tabelScanLokasi', 'Lokasi', data.lokasi);
        tabelBanding();
    }

    /* ---------------- bagian milik POS ---------------- */

    function aturMilikPos() {
        var disini = !panel.classList.contains('tersembunyi');
        milikPos.forEach(function (el) {
            if (el) el.classList.toggle('tersembunyi', disini);
        });
    }

    if (window.MutationObserver) {
        new MutationObserver(aturMilikPos)
            .observe(panel, { attributes: true, attributeFilter: ['class'] });
    }
    aturMilikPos();

    /* ---------------- pemicu ---------------- */

    /* Diambil saat tab dibuka pertama kali, bukan saat halaman dimuat. */
    tautan.addEventListener('click', function () {
        setTimeout(function () {
            aturMilikPos();
            if (!data && !sedangMuat) muat(false);
            else if (data) gambar();   // SVG yang digambar saat tersembunyi lebarnya nol
        }, 0);
    });

    Array.prototype.forEach.call(
        document.querySelectorAll('#tabBar a:not([data-tab="scantime"])'),
        function (a) {
            a.addEventListener('click', function () { setTimeout(aturMilikPos, 0); });
        });

    /* Kalau tab ini yang tersimpan terakhir kali, panelnya sudah terbuka saat
       halaman dimuat -- tidak ada klik yang menunggu. */
    if (!panel.classList.contains('tersembunyi')) {
        setTimeout(function () { muat(false); }, 300);
    }

    ['stTahun', 'stBulan', 'stLokasi'].forEach(function (id) {
        var el = document.getElementById(id);
        if (el) el.addEventListener('change', function () { muat(false); });
    });

    var tombol = document.getElementById('scanMuatUlang');
    if (tombol) tombol.addEventListener('click', function () { muat(true); });

    var jeda = null;
    window.addEventListener('resize', function () {
        clearTimeout(jeda);
        jeda = setTimeout(function () {
            if (data && !panel.classList.contains('tersembunyi')) gambar();
        }, 200);
    });
})();
