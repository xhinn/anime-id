@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.animeid.app

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// ================= Pemutar Exo =================
// Pemutar Media3 untuk cara baru: memutar alamat langsung — berkas lokal
// hasil unduhan atau URL paket hasil pabrik (HLS adaptif oleh ExoPlayer).
// Posisi/durasi (ms) ditulis ke PeganganPosisi supaya simpan progres LayarPutar tetap bekerja.
internal fun fmtWaktuExo(ms: Int): String {
    if (ms <= 0) return "0:00"
    val dtk = ms / 1000
    val jam = dtk / 3600
    val menit = (dtk % 3600) / 60
    val sisa = dtk % 60
    return if (jam > 0) {
        String.format("%d:%02d:%02d", jam, menit, sisa)
    } else {
        String.format("%d:%02d", menit, sisa)
    }
}

// Cache segmen HLS (maks 200 MB, buang yang terlama): putar ulang & geser mundur
// tidak mengunduh ulang, dan segmen yang sudah dimuat tetap lancar saat sinyal naik-turun.
@UnstableApi
object CachePemutar {
    // Satu klien OkHttp dipakai bersama oleh pemutar dan pemanasan: HTTP/2 (banyak permintaan
    // dalam satu koneksi), koneksi dipakai ulang antar segmen (tanpa handshake TCP/TLS baru
    // tiap potongan), dan kolam koneksi tetap hangat. Menggantikan HttpURLConnection (HTTP/1.1).
    private val klienHttp: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient
            .Builder()
            .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
            .connectionPool(okhttp3.ConnectionPool(8, 5, java.util.concurrent.TimeUnit.MINUTES))
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun pabrikHttp(): androidx.media3.datasource.okhttp.OkHttpDataSource.Factory =
        androidx.media3.datasource.okhttp.OkHttpDataSource
            .Factory(klienHttp)

    @Volatile private var cache: androidx.media3.datasource.cache.SimpleCache? = null

    fun ambil(ctx: Context): androidx.media3.datasource.cache.SimpleCache =
        cache ?: synchronized(this) {
            cache ?: androidx.media3.datasource.cache
                .SimpleCache(
                    java.io.File(ctx.applicationContext.cacheDir, "media_cache"),
                    androidx.media3.datasource.cache
                        .LeastRecentlyUsedCacheEvictor(200L * 1024 * 1024),
                    androidx.media3.database.StandaloneDatabaseProvider(ctx.applicationContext),
                ).also { cache = it }
        }
}

// Jaringan tidak berbayar (Wi-Fi) atau bukan? Fungsi top-level, bukan anggota
// PemanasanVideo — isinya hanya ConnectivityManager (bukan API Media3), jadi pemakaian
// dari Pengaturan/Pengunduh tidak butuh @UnstableApi.
fun jaringanAman(ctx: Context): Boolean {
    return try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val cap = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            cap.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    } catch (e: Exception) {
        false
    }
}

// Pemanasan episode berikutnya (versi aman): hanya playlist + 2 segmen pertama
// rendisi terendah (3 segmen), ditulis ke cache yang sama dengan pemutar. Hanya dijalankan
// di jaringan tidak berbayar (Wi-Fi), saat episode berjalan >=70% dan penyangga
// sudah cukup. Semua kegagalan diabaikan; tidak pernah mengganggu pemutaran.
@UnstableApi
object PemanasanVideo {
    private val sudah = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun fabrik(ctx: Context): androidx.media3.datasource.cache.CacheDataSource.Factory {
        val http = CachePemutar.pabrikHttp()
        return androidx.media3.datasource.cache.CacheDataSource
            .Factory()
            .setCache(CachePemutar.ambil(ctx))
            .setUpstreamDataSourceFactory(http)
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private fun bacaTeks(
        f: androidx.media3.datasource.cache.CacheDataSource.Factory,
        alamat: String,
    ): String {
        val sumber = f.createDataSource()
        val aliran =
            androidx.media3.datasource.DataSourceInputStream(
                sumber,
                androidx.media3.datasource.DataSpec(Uri.parse(alamat)),
            )
        return aliran.use { String(it.readBytes(), Charsets.UTF_8) }
    }

    // true = selesai / tak perlu dikerjakan; false = gagal (boleh dicoba lagi)
    fun panaskan(
        ctx: Context,
        url: String,
    ): Boolean {
        if (!sudah.add(url)) return true
        try {
            val f = fabrik(ctx)
            val master = bacaTeks(f, url)
            var alamatMedia = url
            var teksMedia = master
            if (master.contains("#EXT-X-STREAM-INF")) {
                var bwTerendah = Long.MAX_VALUE
                var uriTerendah: String? = null
                val baris = master.lines()
                for (i in baris.indices) {
                    val b = baris[i].trim()
                    if (!b.startsWith("#EXT-X-STREAM-INF")) continue
                    val bw =
                        Regex("(?<![A-Z-])BANDWIDTH=(\\d+)")
                            .find(b)
                            ?.groupValues
                            ?.get(1)
                            ?.toLongOrNull() ?: (Long.MAX_VALUE - 1)
                    var j = i + 1
                    while (j < baris.size && (baris[j].isBlank() || baris[j].startsWith("#"))) j++
                    if (j < baris.size && bw < bwTerendah) {
                        bwTerendah = bw
                        uriTerendah = baris[j].trim()
                    }
                }
                val u = uriTerendah ?: return true
                alamatMedia =
                    java.net
                        .URI(url)
                        .resolve(u)
                        .toString()
                teksMedia = bacaTeks(f, alamatMedia)
            }
            // segmen berbasis byte-range = satu berkas besar: jangan dipanaskan
            if (teksMedia.contains("#EXT-X-BYTERANGE")) return true
            val daftar = ArrayList<String>()
            Regex("#EXT-X-MAP:[^\\n]*URI=\"([^\"]+)\"")
                .find(teksMedia)
                ?.groupValues
                ?.get(1)
                ?.let { daftar.add(it) }
            var jumlah = 0
            for (b in teksMedia.lines()) {
                val t = b.trim()
                if (t.isNotEmpty() && !t.startsWith("#")) {
                    daftar.add(t)
                    jumlah++
                    if (jumlah >= 3) break
                }
            }
            val dasar = java.net.URI(alamatMedia)
            for (rel in daftar) {
                val spek = androidx.media3.datasource.DataSpec(Uri.parse(dasar.resolve(rel).toString()))
                androidx.media3.datasource.cache
                    .CacheWriter(f.createDataSource(), spek, null, null)
                    .cache()
            }
            return true
        } catch (e: Exception) {
            sudah.remove(url) // gagal: boleh dicoba lagi lain kali
            return false
        }
    }
}

// Gaya sub softsub (VTT dari HLS) disetarakan dengan sub menempel judul lama.
// Hasil ukur frame Journal with Witch 720p vs Saintess: huruf lama medium
// (bukan bold kasar), outline hitam tipis 2-3px + bayangan lembut, ukuran
// font +-5,6% tinggi video, garis dasar 8,1% dari tepi bawah. Outline bawaan
// Media3 terlalu tebal dan memakan huruf, jadi sub digambar lapisan sendiri
// (LapisanSub) dan SubtitleView bawaan disembunyikan.
@UnstableApi
internal fun PlayerView.terapkanGayaSub() {
    subtitleView?.visibility = android.view.View.GONE
}

// Lapisan sub softsub: dengarkan cue ExoPlayer, gambar teks putih medium
// dengan outline hitam tipis + bayangan lembut, sama seperti sub bakar lama.
@Composable
@UnstableApi
internal fun LapisanSub(exo: ExoPlayer, modifier: Modifier = Modifier) {
    var teks by remember(exo) { mutableStateOf("") }
    DisposableEffect(exo) {
        val pendengar =
            object : Player.Listener {
                override fun onCues(cueGroup: CueGroup) {
                    teks =
                        cueGroup.cues
                            .mapNotNull { it.text?.toString()?.trim() }
                            .filter { it.isNotEmpty() }
                            .joinToString("\n")
                }
            }
        exo.addListener(pendengar)
        onDispose { exo.removeListener(pendengar) }
    }
    if (teks.isEmpty()) return
    BoxWithConstraints(modifier.fillMaxSize()) {
        val ukuran = with(LocalDensity.current) { (maxHeight * 0.058f).toSp() }
        val gayaDasar =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = ukuran,
                lineHeight = ukuran * 1.18f,
                textAlign = TextAlign.Center,
            )
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 28.dp)
                .padding(bottom = maxHeight * 0.062f),
            contentAlignment = Alignment.Center,
        ) {
            // lapisan outline hitam tipis di belakang
            Text(
                teks,
                style =
                    gayaDasar.copy(
                        color = Color.Black,
                        drawStyle = Stroke(width = ukuran.value * 0.14f),
                    ),
            )
            // lapisan isi putih + bayangan lembut di depan
            Text(
                teks,
                style =
                    gayaDasar.copy(
                        color = Color.White,
                        shadow =
                            Shadow(
                                color = Color.Black.copy(alpha = 0.85f),
                                offset = Offset(0f, ukuran.value * 0.045f),
                                blurRadius = ukuran.value * 0.09f,
                            ),
                    ),
            )
        }
    }
}

@Composable
@UnstableApi
fun PemutarExo(
    jalurEp: String,
    jalurBerikut: String? = null,
    judulTeks: String,
    posisiAwal: Int,
    pegangan: PeganganPosisi,
    onKembali: () -> Unit,
    onTogglePenuh: () -> Unit,
    modifier: Modifier = Modifier,
    urlPoster: String = "",
    onSelesai: () -> Unit = {},
    jeda: Boolean = false,
) {
    val ctx = LocalContext.current
    val aksiSelesai by rememberUpdatedState(onSelesai)
    var gagalTotal by remember(jalurEp) { mutableStateOf(false) }
    var pesanGagal by remember(jalurEp) { mutableStateOf("") }
    var kunciMuat by remember(jalurEp) { mutableStateOf(0) }
    var main by remember { mutableStateOf(true) }
    var buffering by remember { mutableStateOf(true) }
    var memuatAwal by remember(jalurEp) { mutableStateOf(true) }
    var posisi by remember { mutableStateOf(posisiAwal) }
    var durasi by remember { mutableStateOf(0) }
    var tampil by remember { mutableStateOf(true) }
    var kecepatan by remember { mutableStateOf(prefs(ctx).getFloat("kecepatan", 1f)) }
    var menuKecepatan by remember { mutableStateOf(false) }
    var menuKualitas by remember { mutableStateOf(false) }
    var daftarKualitas by remember { mutableStateOf<List<Int>>(emptyList()) }
    // 0 = otomatis. Hemat data (di data seluler) mengabaikan pilihan tersimpan di atas 480p.
    var kualitasPilih by remember {
        mutableStateOf(prefs(ctx).getInt("kualitas", 0).let { q -> if (Setelan.hematAktif(ctx) && q > 480) 0 else q })
    }
    var tinggiAktif by remember { mutableStateOf(0) }
    // Pilihan kualitas yang BENAR-BENAR berlaku di episode ini: pilihan tersimpan (mis. 1080p)
    // bisa tidak ada di episode lain; saat itu pemutar berjalan Otomatis dan label harus jujur.
    val kualitasAktif = if (kualitasPilih > 0 && kualitasPilih in daftarKualitas) kualitasPilih else 0
    val percobaan = remember { intArrayOf(0) }
    var sudahTamat by remember(jalurEp) { mutableStateOf(false) }
    var muatPertama by remember(jalurEp) { mutableStateOf(true) }
    var paksaHls by remember(jalurEp) { mutableStateOf(false) }
    var ingin by remember { mutableStateOf(true) }
    var berakhir by remember { mutableStateOf(false) }
    var seret by remember { mutableStateOf(false) }
    // Lompat ketuk dua kali (gaya YouTube): kiri = mundur, kanan = maju, tengah = putar/jeda.
    // Setelah ketukan ganda pertama, ketukan tunggal berikutnya menumpuk (+10, +20, +30 ...)
    // selama jeda antar ketukan < 0,8 dtk.
    val detikLompat = 10
    var lompatAktif by remember { mutableStateOf(false) }
    var lompatArah by remember { mutableStateOf(1) } // -1 mundur, 1 maju
    var lompatTotal by remember { mutableStateOf(0) }
    var lompatKunci by remember { mutableStateOf(0) }
    var lompatTitik by remember { mutableStateOf(Offset.Zero) }
    var ketukTerakhir by remember { mutableStateOf(0L) }
    var zonaTerakhir by remember { mutableStateOf(-9) }
    // jendela kecil (PiP): kontrol disembunyikan supaya tidak menutupi video mungil
    val konfigPemutar = androidx.compose.ui.platform.LocalConfiguration.current
    val modePip =
        KeadaanPip.sedangPip || konfigPemutar.screenHeightDp < 260 ||
            (ctx as? android.app.Activity)?.isInPictureInPictureMode == true

    // Perkiraan kecepatan: mulai dari kecepatan terukur terakhir (disimpan di prefs),
    // bukan angka tetap, jadi episode baru langsung mulai di kualitas yang pantas.
    // Diambil 70% dan dijepit 0,4-8 Mbps supaya aman bila jaringan berganti.
    val meter =
        remember {
            val tersimpan = prefs(ctx).getLong("bw_terakhir", 0L)
            val awal = if (tersimpan > 0L) (tersimpan * 7 / 10).coerceIn(400_000L, 8_000_000L) else 900_000L
            androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
                .Builder(ctx)
                .setInitialBitrateEstimate(awal)
                .setSlidingWindowMaxWeight(1000)
                .build()
        }
    // bitrateEstimate sebelum ada sampel = angka awal tebakan, BUKAN hasil ukur. Menyimpannya
    // (mis. memutar berkas unduhan / segmen dari cache / gagal sebelum mengunduh) membuat
    // tebakan awal menyusut 30% di tiap sesi sampai terkunci di 0,4 Mbps -> video selalu
    // mulai di kualitas terendah. Maka hanya simpan bila meter pernah menerima sampel nyata.
    val adaSampelBw = remember { booleanArrayOf(false) }
    DisposableEffect(meter) {
        val pendengarBw =
            androidx.media3.exoplayer.upstream.BandwidthMeter.EventListener { _, byteDipindah, _ ->
                if (byteDipindah > 0L) adaSampelBw[0] = true
            }
        meter.addEventListener(android.os.Handler(android.os.Looper.getMainLooper()), pendengarBw)
        onDispose { meter.removeEventListener(pendengarBw) }
    }
    val simpanKecepatan: () -> Unit = {
        val b = meter.bitrateEstimate
        if (adaSampelBw[0] && b > 0L) prefs(ctx).edit().putLong("bw_terakhir", b).apply()
    }
    val exo =
        remember {
            // Pemutar diatur supaya LANCAR dan kualitas ADAPTIF bekerja:
            // - mulai dari kecepatan terukur terakhir lalu naik/turun sendiri;
            // - naik kualitas hanya setelah penyangga aman (>=15 dtk), turun cepat
            //   begitu penyangga menipis (<12 dtk) dan memakai 65% kecepatan terukur;
            // - penyangga 30-90 dtk DIBATASI 48 MB (memori aman di HP kecil) + cache
            //   segmen 200 MB di disk;
            // - macet diam-diam dianggap gagal setelah 8 dtk lalu dicoba ulang;
            // - gagal muat: dicoba ulang 6x per potongan, lalu 3x ulang total, baru pindah pintu.
            val kontrolMuat =
                androidx.media3.exoplayer.DefaultLoadControl
                    .Builder()
                    .setBufferDurationsMs(30_000, 90_000, 2_000, 6_000)
                    .setTargetBufferBytes(48 * 1024 * 1024)
                    .setBackBuffer(20_000, true)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            val http = CachePemutar.pabrikHttp()
            val lewatCache =
                androidx.media3.datasource.cache.CacheDataSource
                    .Factory()
                    .setCache(CachePemutar.ambil(ctx))
                    .setUpstreamDataSourceFactory(http)
                    .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            // cache hanya membungkus jaringan; berkas lokal tetap dibaca langsung
            val sumberData =
                androidx.media3.datasource.DefaultDataSource
                    .Factory(ctx, lewatCache)
            val pabrikSumber =
                androidx.media3.exoplayer.source
                    .DefaultMediaSourceFactory(sumberData)
                    .setLoadErrorHandlingPolicy(
                        androidx.media3.exoplayer.upstream
                            .DefaultLoadErrorHandlingPolicy(6),
                    )
            val adaptif =
                androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection.Factory(
                    15_000,
                    12_000,
                    25_000,
                    0.65f,
                )
            val pembangunRender =
                androidx.media3.exoplayer
                    .DefaultRenderersFactory(ctx)
                    .setEnableDecoderFallback(true)
            ExoPlayer
                .Builder(ctx, pembangunRender)
                // Fokus audio: tanpa ini pemutar tidak pernah meminta fokus, jadi suara video
                // menimpa musik/aplikasi lain, tidak berhenti saat ada telepon masuk, dan tidak
                // mengecil saat ada notifikasi bersuara.
                .setAudioAttributes(
                    androidx.media3.common.AudioAttributes
                        .Builder()
                        .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                        .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true,
                ).setBandwidthMeter(meter)
                .setLoadControl(kontrolMuat)
                .setMediaSourceFactory(pabrikSumber)
                .setTrackSelector(
                    androidx.media3.exoplayer.trackselection
                        .DefaultTrackSelector(ctx, adaptif),
                ).setHandleAudioBecomingNoisy(true)
                .build()
                .apply {
                    setPlaybackSpeed(prefs(ctx).getFloat("kecepatan", 1f))
                    // Hemat data: batasi video ke 480p selama memakai data seluler
                    if (Setelan.hematAktif(ctx)) {
                        trackSelectionParameters =
                            trackSelectionParameters
                                .buildUpon()
                                .setMaxVideoSize(Int.MAX_VALUE, 480)
                                .build()
                    }
                }
        }

    // Pilih kualitas: 0 = otomatis (ABR), selain itu kunci ke tinggi tertentu (mis. 720).
    val terapkanKualitas: (Int) -> Unit = { h ->
        val ubah =
            exo.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
        if (h > 0) {
            val grup =
                exo.currentTracks.groups.firstOrNull {
                    it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO
                }
            if (grup != null) {
                var terbaik = -1
                var bitrateTerbaik = -1
                for (i in 0 until grup.length) {
                    val f = grup.getTrackFormat(i)
                    if (grup.isTrackSupported(i) && f.height == h && f.bitrate >= bitrateTerbaik) {
                        terbaik = i
                        bitrateTerbaik = f.bitrate
                    }
                }
                if (terbaik >= 0) {
                    ubah.setOverrideForType(
                        androidx.media3.common.TrackSelectionOverride(grup.mediaTrackGroup, listOf(terbaik)),
                    )
                }
            }
        }
        exo.trackSelectionParameters = ubah.build()
    }

    // Muat alamat langsung tiap episode berubah / diminta ulang: berkas lokal
    // hasil unduhan, atau URL paket hasil pabrik (HLS — kualitas adaptif
    // dipilih ExoPlayer sendiri dari daftar rendisi di master playlist).
    LaunchedEffect(jalurEp, kunciMuat, paksaHls) {
        percobaan[0] = 0
        gagalTotal = false
        memuatAwal = true
        // Pintu putar kini SATU alamat (Pages proyek judulnya); mekanisme pintu
        // cadangan cermin lama dibuang 2026-11-25 — sumber selalu jalurEp.
        val sumber = jalurEp
        val uri =
            when {
                sumber.startsWith("lokal:") -> "file://" + sumber.removePrefix("lokal:")
                sumber.startsWith("http") -> sumber
                else -> null
            }
        if (uri == null) {
            gagalTotal = true
            memuatAwal = false
            return@LaunchedEffect
        }
        try {
            // alamat tanpa ekstensi .m3u8 (mis. lewat proksi) tidak dikenali ExoPlayer;
            // tandai HLS secara eksplisit bila alamatnya memuat m3u8 atau setelah gagal dikenali.
            val butir =
                MediaItem
                    .Builder()
                    .setUri(uri)
                    .apply {
                        if (paksaHls || uri.contains(".m3u8", ignoreCase = true)) {
                            setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                        }
                    }.build()
            exo.setMediaItem(butir)
            exo.prepare()
            val pertama = muatPertama
            val target = if (pertama) posisiAwal else pegangan.posisi
            if (target > 0) exo.seekTo(target.toLong())
            muatPertama = false
            // Putar otomatis hanya pada muat pertama episode. Saat muat ulang / paksa HLS
            // keadaan jeda pengguna (atau jeda otomatis ON_STOP) dipertahankan, kalau tidak
            // gangguan jaringan di latar bisa menyalakan suara lagi padahal aplikasi tertutup.
            if (pertama) exo.playWhenReady = true
        } catch (e: Exception) {
            pesanGagal = "tangkap: " + e.toString()
            gagalTotal = true
            memuatAwal = false
        }
    }

    // daftarkan pemutar aktif untuk tombol putar/jeda di jendela PiP sistem
    DisposableEffect(exo) {
        KeadaanPip.pemutar = exo
        KeadaanPip.sedangMain = exo.playWhenReady
        onDispose { if (KeadaanPip.pemutar === exo) KeadaanPip.pemutar = null }
    }

    DisposableEffect(exo) {
        var dilepas = false
        val pendengar =
            object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    buffering = state == Player.STATE_BUFFERING
                    berakhir = state == Player.STATE_ENDED
                    if (state == Player.STATE_READY || state == Player.STATE_ENDED) memuatAwal = false
                    if (state == Player.STATE_READY) percobaan[0] = 0
                    if (state != Player.STATE_ENDED) sudahTamat = false
                    if (state == Player.STATE_ENDED && !sudahTamat) {
                        sudahTamat = true
                        aksiSelesai()
                    }
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    main = playing
                    KeadaanPip.sedangMain = playing
                }

                override fun onPlayWhenReadyChanged(
                    playWhenReady: Boolean,
                    reason: Int,
                ) {
                    ingin = playWhenReady
                }

                override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                    val tinggi = ArrayList<Int>()
                    tracks.groups.forEach { g ->
                        if (g.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) {
                            for (i in 0 until g.length) {
                                if (g.isTrackSupported(i)) {
                                    val h = g.getTrackFormat(i).height
                                    if (h > 0) tinggi.add(h)
                                }
                            }
                        }
                    }
                    daftarKualitas = tinggi.distinct().sortedDescending()
                    // Kunci kualitas lama menempel di trackSelectionParameters walau episode berganti.
                    // Dulu pilihan tersimpan hanya diterapkan bila overrides KOSONG, jadi pada episode
                    // berikutnya override basi (grup trek lama) menghalangi dan video diam-diam jalan
                    // Otomatis padahal menu menunjukkan 1080p. Sekarang yang dicek: apakah ada
                    // override yang cocok dengan grup trek episode INI.
                    val adaOverrideCocok =
                        tracks.groups.any { g ->
                            g.type == androidx.media3.common.C.TRACK_TYPE_VIDEO &&
                                exo.trackSelectionParameters.overrides.containsKey(g.mediaTrackGroup)
                        }
                    if (!adaOverrideCocok) {
                        if (kualitasPilih > 0 && kualitasPilih in daftarKualitas) {
                            terapkanKualitas(kualitasPilih)
                        } else if (exo.trackSelectionParameters.overrides.values
                                .any { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                        ) {
                            // rendisi pilihan tak ada di episode ini: buang override basi, kembali Otomatis
                            terapkanKualitas(0)
                        }
                    }
                }

                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    tinggiAktif = videoSize.height
                }

                override fun onPlayerError(error: PlaybackException) {
                    // gangguan jaringan sesaat: coba lagi alamat yang sama (posisi dipertahankan)
                    // sebelum menyerah
                    // 4xx (selain 408/429) = alamatnya memang tidak ada / ditolak: diulang pun
                    // sama saja dan hanya membuang ~9 detik sebelum menyerah.
                    val kodeHttp = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                    val galatKlien = kodeHttp != null && kodeHttp in 400..499 && kodeHttp != 408 && kodeHttp != 429
                    val gangguanJaringan =
                        !galatKlien && (
                            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                                error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                        )
                    if (gangguanJaringan && percobaan[0] < 3) {
                        percobaan[0] += 1
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (dilepas) return@postDelayed
                            try {
                                // prepare() saja: playWhenReady tetap sesuai pilihan pengguna
                                exo.prepare()
                            } catch (e: Exception) {
                            }
                        }, 1500L * percobaan[0])
                        return
                    }
                    // sumber memang mati (pintu putar kini satu alamat Pages — tidak ada
                    // pintu cadangan lagi): nyatakan gagal total
                    val sebab = error.errorCodeName + " | " + (error.cause?.toString() ?: error.message ?: "?")
                    pesanGagal = sebab
                    val tidakDikenal =
                        error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                            error.cause is androidx.media3.exoplayer.source.UnrecognizedInputFormatException
                    if (tidakDikenal && !paksaHls) {
                        // format tidak terdeteksi dari alamat: coba lagi sebagai HLS sebelum menyerah
                        paksaHls = true
                    } else {
                        gagalTotal = true
                        memuatAwal = false
                    }
                }
            }
        exo.addListener(pendengar)
        onDispose {
            dilepas = true
            exo.removeListener(pendengar)
            simpanKecepatan()
            exo.release()
        }
    }

    // Jeda otomatis saat aplikasi tidak lagi tampil (Beranda tanpa PiP, atau jendela PiP ditutup),
    // supaya suara tidak terus berjalan di latar.
    DisposableEffect(exo) {
        val pemilik = ctx.cariPemilikSiklus()
        val pengamat =
            androidx.lifecycle.LifecycleEventObserver { _, kejadian ->
                if (kejadian == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                    simpanKecepatan()
                    exo.pause()
                }
            }
        pemilik?.lifecycle?.addObserver(pengamat)
        onDispose { pemilik?.lifecycle?.removeObserver(pengamat) }
    }

    // Halaman putar sedang animasi keluar: suara/video berhenti seketika.
    LaunchedEffect(jeda) {
        if (jeda) {
            simpanKecepatan()
            exo.pause()
        }
    }

    // Polling posisi untuk bilah geser + pegangan progres
    LaunchedEffect(exo) {
        while (true) {
            val d = exo.duration
            durasi = if (d > 0) d.toInt() else 0
            // saat bilah digeser, waktu mengikuti jari, bukan posisi pemutar
            if (!seret) posisi = exo.currentPosition.toInt().coerceAtLeast(0)
            pegangan.posisi = posisi
            pegangan.durasi = durasi
            delay(500)
        }
    }

    // Sembunyikan kontrol sendiri saat sedang memutar
    LaunchedEffect(tampil, main, menuKecepatan, menuKualitas, seret) {
        if (tampil && main && !menuKecepatan && !menuKualitas && !seret) {
            delay(3500)
            tampil = false
        }
    }

    // Pemanasan episode berikutnya (sekali, hanya Wi-Fi/tidak berbayar)
    LaunchedEffect(jalurBerikut, jalurEp) {
        if (jalurBerikut == null || !jalurBerikut.startsWith("http")) return@LaunchedEffect
        var gagalPanas = 0
        while (gagalPanas < 3) {
            delay(5000)
            val hampirTamat = durasi > 0 && posisi.toLong() * 100 >= durasi.toLong() * 70
            if (hampirTamat && !buffering && exo.totalBufferedDuration >= 15_000 &&
                Setelan.bolehPanaskan(ctx)
            ) {
                // sebelumnya loop berhenti walau pemanasan gagal, jadi tidak pernah dicoba lagi
                val ok = withContext(Dispatchers.IO) { PemanasanVideo.panaskan(ctx, jalurBerikut) }
                if (ok) break
                gagalPanas++
            }
        }
    }

    fun lompat(arah: Int) {
        if (durasi <= 0) return
        if (!lompatAktif || arah != lompatArah) lompatTotal = 0
        lompatArah = arah
        lompatTotal += detikLompat
        lompatAktif = true
        val target = (exo.currentPosition + arah * detikLompat * 1000L).coerceIn(0L, durasi.toLong())
        sudahTamat = false
        exo.seekTo(target)
        posisi = target.toInt()
        lompatKunci += 1
    }
    // mode lompat berakhir bila tidak ada ketukan baru dalam 0,8 dtk
    LaunchedEffect(lompatKunci) {
        if (lompatKunci > 0) {
            delay(800)
            lompatAktif = false
        }
    }

    var pecahanGeser by remember { mutableStateOf(0f) }
    LaunchedEffect(posisi, durasi, seret) {
        if (!seret) pecahanGeser = if (durasi > 0) posisi.toFloat() / durasi else 0f
    }

    Box(
        modifier.background(Color.Black).onGloballyPositioned {
            KeadaanPip.rect = KeadaanPip.rectPip(it.boundsInWindow())
        },
    ) {
        AndroidView(
            factory = { c ->
                PlayerView(c).apply {
                    player = exo
                    useController = false
                    terapkanGayaSub()
                    resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            },
            // lepas pemutar sebelum exo.release() supaya view tidak menyentuh pemutar yang sudah dilepas
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )
        // ASS fansub bila berkasnya ada di folder episode, VTT bila tidak.
        LapisanSubPenuh(exo, jalurEp, Modifier.matchParentSize())
        // Lapisan ketuk: ketuk tunggal = tampil/sembunyi kontrol, ketuk dua kali di
        // kiri/kanan = mundur/maju 10 dtk (menumpuk), ketuk dua kali di tengah = putar/jeda.
        // Deteksi ganda dibuat manual (bukan onDoubleTap) agar ketuk tunggal tidak tertunda.
        Box(
            Modifier.fillMaxSize().pointerInput(modePip) {
                detectTapGestures { titik ->
                    val lebar = size.width.toFloat()
                    val zona =
                        when {
                            titik.x < lebar / 3f -> -1
                            titik.x > lebar * 2f / 3f -> 1
                            else -> 0
                        }
                    val sekarang = android.os.SystemClock.uptimeMillis()
                    if (lompatAktif && zona != 0) {
                        lompatTitik = titik
                        lompat(zona)
                    } else if (zona == zonaTerakhir && sekarang - ketukTerakhir < 300L) {
                        ketukTerakhir = 0L
                        zonaTerakhir = -9
                        tampil = false
                        menuKecepatan = false
                        menuKualitas = false
                        if (zona != 0) {
                            lompatTitik = titik
                            lompat(zona)
                        } else if (exo.playbackState == Player.STATE_ENDED) {
                            sudahTamat = false
                            exo.seekTo(0)
                            exo.play()
                        } else if (exo.playWhenReady) {
                            exo.pause()
                        } else {
                            exo.play()
                        }
                    } else {
                        ketukTerakhir = sekarang
                        zonaTerakhir = zona
                        tampil = !tampil
                        if (!tampil) {
                            menuKecepatan = false
                            menuKualitas = false
                        }
                    }
                }
            },
        )
        // Umpan balik lompat: setengah layar yang diketuk menyala + panah + "+20 detik"
        UmpanBalikLompat(
            aktif = lompatAktif && !gagalTotal && !modePip,
            arah = lompatArah,
            total = lompatTotal,
            kunci = lompatKunci,
            titik = lompatTitik,
            modifier = Modifier.matchParentSize(),
        )

        if (memuatAwal && !gagalTotal) {
            // poster episode meredup di belakang indikator, bukan layar hitam kosong
            if (urlPoster.isNotBlank()) {
                Gambar(urlPoster, Modifier.fillMaxSize().graphicsLayer { alpha = 0.35f })
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.75f))),
                    ),
                )
            }
            Column(
                Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                androidx.compose.material3.LoadingIndicator(color = Zamrud, modifier = Modifier.size(if (modePip) 26.dp else 48.dp))
                if (!modePip) {
                    Spacer(Modifier.height(12.dp))
                    Text("Memuat video…", color = Color.White, fontSize = 14.sp)
                }
            }
        }

        if (gagalTotal) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Sumber tidak bisa diputar", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(6.dp))
                Text("Periksa koneksi, lalu coba lagi.", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
                val bisaDebug = (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
                if (bisaDebug && pesanGagal.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(pesanGagal, color = Color.White.copy(alpha = 0.55f), fontSize = 10.sp)
                }
                Spacer(Modifier.height(14.dp))
                Row {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(Zamrud)
                            .clickable {
                                paksaHls = false
                                kunciMuat += 1
                                exo.playWhenReady = true
                            }.padding(horizontal = 18.dp, vertical = 9.dp),
                    ) { Text("Coba lagi", color = DiAtasZamrud, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.width(10.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(Kartu2)
                            .clickable { onKembali() }
                            .padding(horizontal = 18.dp, vertical = 9.dp),
                    ) { Text("Kembali", color = Teks, fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }

        if (buffering && !memuatAwal && !gagalTotal) {
            androidx.compose.material3.LoadingIndicator(
                color = Zamrud,
                modifier = Modifier.align(Alignment.Center).size(if (modePip) 26.dp else 44.dp),
            )
        }

        // PiP sistem: garis progres 2dp rata dasar, identik dengan kartu mini dalam aplikasi
        if (modePip && !gagalTotal) {
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(2.dp)
                    .background(Color.White.copy(alpha = 0.25f)),
            ) {
                val frac = if (durasi > 0) (posisi.toFloat() / durasi).coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Zamrud))
            }
        }

        if (tampil && !gagalTotal && !modePip) {
            // Tombol putar/jeda tengah: disembunyikan selama memuat/buffering
            // (di tengah sudah ada indikator putar), supaya tidak bertumpuk.
            if (!buffering && !memuatAwal) {
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .size(66.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable {
                            if (exo.playbackState == Player.STATE_ENDED) {
                                // sudah tamat: ulang dari awal
                                sudahTamat = false
                                exo.seekTo(0)
                                exo.play()
                            } else if (exo.playWhenReady) {
                                exo.pause()
                            } else {
                                exo.play()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Ikon(if (ingin && !berakhir) "jeda" else "putar", Modifier.size(32.dp), Color.White, terisi = true)
                }
            }
            // Bilah atas: kembali + judul
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 24.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.35f))
                        .clickable { onKembali() },
                    contentAlignment = Alignment.Center,
                ) { Ikon("kembali", Modifier.size(20.dp), Color.White) }
                Spacer(Modifier.width(10.dp))
                Text(
                    judulTeks,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            // Bilah bawah: waktu + geser + kecepatan/layar penuh
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.75f))))
                    .padding(start = 12.dp, end = 12.dp, top = 20.dp, bottom = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(fmtWaktuExo(posisi), color = Color.White, fontSize = 12.sp)
                    // Bilah geser rancangan sendiri: area sentuh tinggi, seret
                    // mendatar untuk menggeser, ketuk untuk lompat.
                    BoxWithConstraints(
                        Modifier
                            .weight(1f)
                            .height(36.dp)
                            .padding(horizontal = 8.dp)
                            .pointerInput(durasi) {
                                detectTapGestures { titik ->
                                    if (durasi > 0 && size.width > 0) {
                                        val frac = (titik.x / size.width).coerceIn(0f, 1f)
                                        pecahanGeser = frac
                                        posisi = (frac * durasi).toInt()
                                        exo.seekTo((frac * durasi).toLong())
                                    }
                                }
                            }.pointerInput(durasi) {
                                detectHorizontalDragGestures(
                                    onDragStart = { awal ->
                                        seret = true
                                        if (size.width > 0 && durasi > 0) {
                                            val frac = (awal.x / size.width).coerceIn(0f, 1f)
                                            pecahanGeser = frac
                                            posisi = (frac * durasi).toInt()
                                        }
                                    },
                                    onDragEnd = {
                                        if (durasi > 0) exo.seekTo((pecahanGeser * durasi).toLong())
                                        seret = false
                                    },
                                    onDragCancel = { seret = false },
                                ) { change, _ ->
                                    change.consume()
                                    if (size.width > 0) {
                                        val frac = (change.position.x / size.width).coerceIn(0f, 1f)
                                        pecahanGeser = frac
                                        posisi = (frac * durasi).toInt()
                                    }
                                }
                            },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(CircleShape)
                                .background(Color(0x55FFFFFF)),
                        ) {
                            Box(Modifier.fillMaxWidth(pecahanGeser).fillMaxHeight().background(Zamrud))
                        }
                        Box(
                            Modifier
                                .offset(x = maxWidth * pecahanGeser - 7.dp)
                                .size(14.dp)
                                .background(Zamrud, CircleShape),
                        )
                    }
                    Text(fmtWaktuExo(durasi), color = Color.White, fontSize = 12.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .height(34.dp)
                            .clip(RoundedCornerShape(17.dp))
                            .background(Color.Black.copy(alpha = 0.5f))
                            .clickable {
                                menuKecepatan = !menuKecepatan
                                menuKualitas = false
                            }.padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(labelKecepatan(kecepatan), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                    if (daftarKualitas.size > 1) {
                        Spacer(Modifier.width(8.dp))
                        Box(
                            Modifier
                                .height(34.dp)
                                .clip(RoundedCornerShape(17.dp))
                                .background(Color.Black.copy(alpha = 0.5f))
                                .clickable {
                                    menuKualitas = !menuKualitas
                                    menuKecepatan = false
                                }.padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                when {
                                    kualitasAktif > 0 -> "${kualitasAktif}p"
                                    tinggiAktif > 0 -> "Auto · ${tinggiAktif}p"
                                    else -> "Auto"
                                },
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.5f))
                            .clickable { onTogglePenuh() },
                        contentAlignment = Alignment.Center,
                    ) { Ikon("layarpenuh", Modifier.size(19.dp), Color.White) }
                }
            }
            // Menu kualitas — jangkar bawah 8dp (bukan 104dp): kotak video potret
            // hanya ±202dp, jangkar lama menyisakan ±98dp sehingga baris 720p ke bawah
            // terpotong klip sudut bundar menu. Tinggi dibatasi + bisa digulir untuk berjaga.
            if (menuKualitas && daftarKualitas.size > 1) {
                Column(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 12.dp, bottom = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Kartu)
                        .heightIn(max = 188.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(6.dp),
                ) {
                    (listOf(0) + daftarKualitas).forEach { h ->
                        Text(
                            if (h == 0) "Otomatis" else "${h}p",
                            color = if (h == kualitasAktif) Zamrud else Teks,
                            fontSize = 14.sp,
                            modifier =
                                Modifier
                                    .clickable {
                                        kualitasPilih = h
                                        prefs(ctx).edit().putInt("kualitas", h).apply()
                                        terapkanKualitas(h)
                                        menuKualitas = false
                                    }.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                }
            }
            // Menu kecepatan — jangkar sama seperti menu kualitas (lihat catatan di atas).
            if (menuKecepatan) {
                Column(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 12.dp, bottom = 8.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Kartu)
                        .heightIn(max = 188.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(6.dp),
                ) {
                    listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { k ->
                        Text(
                            labelKecepatan(k),
                            color = if (k == kecepatan) Zamrud else Teks,
                            fontSize = 14.sp,
                            modifier =
                                Modifier
                                    .clickable {
                                        kecepatan = k
                                        exo.setPlaybackSpeed(k)
                                        prefs(ctx).edit().putFloat("kecepatan", k).apply()
                                        menuKecepatan = false
                                    }.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}


