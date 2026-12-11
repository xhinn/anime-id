@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package com.animeid.app

import android.app.Activity
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// ================= Mini pemutar (PiP dalam aplikasi) =================
@Composable
@UnstableApi
internal fun MiniPemutar(
    onBuka: (Judul, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val j = KeadaanMini.judul ?: return
    androidx.compose.runtime.key(KeadaanMini.versi) {
        MiniIsi(j, KeadaanMini.indeks, KeadaanMini.jalur, KeadaanMini.posisi, onBuka, modifier)
    }
}

@Composable
@UnstableApi
internal fun MiniIsi(
    j: Judul,
    idx: Int,
    jalur: String,
    posAwal: Int,
    onBuka: (Judul, Int) -> Unit,
    modifier: Modifier,
) {
    val ctx = LocalContext.current
    val lingkup = rememberCoroutineScope()
    val kepadatan = LocalDensity.current
    var main by remember { mutableStateOf(true) }
    var buffering by remember { mutableStateOf(true) }
    var posisi by remember { mutableStateOf(posAwal) }
    var durasi by remember { mutableStateOf(0) }
    val paksaHls = remember { booleanArrayOf(false) }

    val exo =
        remember {
            val lewatCache =
                androidx.media3.datasource.cache.CacheDataSource
                    .Factory()
                    .setCache(CachePemutar.ambil(ctx))
                    .setUpstreamDataSourceFactory(CachePemutar.pabrikHttp())
                    .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val sumberData =
                androidx.media3.datasource.DefaultDataSource
                    .Factory(ctx, lewatCache)
            ExoPlayer
                .Builder(ctx)
                .setMediaSourceFactory(
                    androidx.media3.exoplayer.source
                        .DefaultMediaSourceFactory(sumberData),
                ).setAudioAttributes(
                    androidx.media3.common.AudioAttributes
                        .Builder()
                        .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                        .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true,
                ).setHandleAudioBecomingNoisy(true)
                .build()
                .apply {
                    setPlaybackSpeed(prefs(ctx).getFloat("kecepatan", 1f))
                    if (Setelan.hematAktif(ctx)) {
                        trackSelectionParameters =
                            trackSelectionParameters
                                .buildUpon()
                                .setMaxVideoSize(Int.MAX_VALUE, 480)
                                .build()
                    }
                }
        }

    fun muat(
        paksa: Boolean,
        mulaiDari: Long,
    ) {
        val uri = if (jalur.startsWith("lokal:")) "file://" + jalur.removePrefix("lokal:") else jalur
        val butir =
            MediaItem
                .Builder()
                .setUri(uri)
                .apply {
                    if (paksa || uri.contains(".m3u8", ignoreCase = true)) {
                        setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                    }
                }.build()
        exo.setMediaItem(butir)
        exo.prepare()
        if (mulaiDari > 0) exo.seekTo(mulaiDari)
    }

    fun simpan() {
        try {
            val d = exo.duration
            if (d > 0) {
                val pos = exo.currentPosition.toInt().coerceAtLeast(0)
                simpanProgres(ctx, Progres(j.id, idx, pos, d.toInt()))
                simpanPosisiEp(ctx, j.id, idx, pos, d.toInt())
            }
        } catch (e: Exception) {
            // abaikan
        }
    }

    LaunchedEffect(exo) {
        muat(false, posAwal.toLong())
        exo.playWhenReady = true
    }

    DisposableEffect(exo) {
        val pendengar =
            object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    buffering = state == Player.STATE_BUFFERING
                    if (state == Player.STATE_ENDED) KeadaanMini.tutup()
                }

                override fun onPlayWhenReadyChanged(
                    playWhenReady: Boolean,
                    reason: Int,
                ) {
                    main = playWhenReady
                    KeadaanPip.sedangMain = playWhenReady
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!paksaHls[0] && error.cause is androidx.media3.exoplayer.source.UnrecognizedInputFormatException) {
                        paksaHls[0] = true
                        muat(true, exo.currentPosition)
                    } else {
                        KeadaanMini.tutup()
                    }
                }
            }
        exo.addListener(pendengar)
        // jeda otomatis saat aplikasi tidak tampil (sama seperti pemutar utama)
        val pemilik = ctx.cariPemilikSiklus()
        val pengamat =
            androidx.lifecycle.LifecycleEventObserver { _, kejadian ->
                if (kejadian == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                    simpan()
                    exo.pause()
                }
            }
        pemilik?.lifecycle?.addObserver(pengamat)
        onDispose {
            pemilik?.lifecycle?.removeObserver(pengamat)
            exo.removeListener(pendengar)
            simpan()
            exo.release()
        }
    }

    // daftarkan pemutar aktif untuk tombol putar/jeda di jendela PiP sistem
    DisposableEffect(exo) {
        KeadaanPip.pemutar = exo
        KeadaanPip.sedangMain = exo.playWhenReady
        onDispose { if (KeadaanPip.pemutar === exo) KeadaanPip.pemutar = null }
    }

    LaunchedEffect(exo) {
        var tik = 0
        while (true) {
            val d = exo.duration
            durasi = if (d > 0) d.toInt() else 0
            posisi = exo.currentPosition.toInt().coerceAtLeast(0)
            tik += 1
            if (tik % 20 == 0) simpan()
            delay(500)
        }
    }

    // Tombol Beranda saat mini tampil: jendela kecil (PiP) sistem hanya menampilkan videonya
    // (tanpa kontrol), sama seperti PiP dari halaman putar penuh. Pemutar tetap yang sama,
    // jadi video lanjut tanpa putus.
    if (KeadaanPip.sedangPip) {
        Box(modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        player = exo
                        useController = false
                        terapkanGayaSub()
                        resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                    }
                },
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            LapisanSubPenuh(exo, jalur, Modifier.matchParentSize())
            if (buffering) {
                androidx.compose.material3.LoadingIndicator(
                    color = Zamrud,
                    modifier = Modifier.align(Alignment.Center).size(26.dp),
                )
            }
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
        return
    }
    val insetBawah = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val insetAtas = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    BoxWithConstraints(modifier.fillMaxSize()) {
        val lebarKartu = 176.dp
        val tinggiKartu = 99.dp
        val tepi = 14.dp
        val jarakBawah = insetBawah + 96.dp // di atas kapsul navigasi
        val px = { d: androidx.compose.ui.unit.Dp -> with(kepadatan) { d.toPx() } }
        // batas geser: kiri-kanan dan atas-bawah, supaya kartu tidak keluar layar
        val lebih = px(90.dp) // geser melewati tepi sejauh ini = tutup
        val minX = -(px(maxWidth) - px(lebarKartu) - 2f * px(tepi))
        // batas atas: tepat di bawah header Beranda (logo, cari, lonceng), jadi tidak menutupinya
        val ruangHeader = insetAtas + 64.dp
        val minY =
            -(px(maxHeight) - px(tinggiKartu) - px(jarakBawah) - px(ruangHeader))
                .coerceAtLeast(0f)
        // batas bawah: posisi awal (tepat di atas kapsul navigasi), tidak boleh menutupinya
        val maksY = 0f
        val gx =
            remember {
                androidx.compose.animation.core
                    .Animatable(if (KeadaanMini.diKanan) 0f else minX)
            }
        val gy =
            remember {
                androidx.compose.animation.core
                    .Animatable(if (KeadaanMini.diBawah) 0f else minY)
            }
        // rotasi / split-screen / kembali dari PiP sistem: tempelkan ulang ke sudut tersimpan
        LaunchedEffect(minX, minY) {
            gx.snapTo(if (KeadaanMini.diKanan) 0f else minX)
            gy.snapTo(if (KeadaanMini.diBawah) 0f else minY)
        }
        val masuk =
            remember {
                androidx.compose.animation.core
                    .Animatable(0f)
            }
        val hilang =
            remember {
                androidx.compose.animation.core
                    .Animatable(0f)
            }
        LaunchedEffect(Unit) {
            masuk.animateTo(
                1f,
                androidx.compose.animation.core
                    .spring(dampingRatio = 0.7f, stiffness = 380f),
            )
        }
        // Kontrol (putar/jeda, tutup, judul) tampil 2,5 dtk saat kartu muncul atau disentuh, lalu
        // hilang supaya videonya bersih. Ketuk saat kontrol tersembunyi = tampilkan kontrol;
        // ketuk saat kontrol tampil = buka pemutar penuh.
        var kontrol by remember { mutableStateOf(true) }
        var kunciKontrol by remember { mutableStateOf(0) }
        LaunchedEffect(kunciKontrol, kontrol) {
            if (kontrol) {
                delay(2500)
                kontrol = false
            }
        }
        val alfaKontrol by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (kontrol) 1f else 0f,
            animationSpec =
                androidx.compose.animation.core
                    .tween(250),
            label = "miniKontrol",
        )
        val bentuk = RoundedCornerShape(16.dp)
        val nomor = j.episodes.getOrNull(idx)?.number ?: (idx + 1)
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = tepi, bottom = jarakBawah)
                .offset {
                    androidx.compose.ui.unit
                        .IntOffset(gx.value.roundToInt(), gy.value.roundToInt())
                }.graphicsLayer {
                    val skala = 0.8f + 0.2f * masuk.value
                    scaleX = skala
                    scaleY = skala
                    // memudar saat diseret melewati tepi layar (tanda akan ditutup)
                    val lewat =
                        if (gx.value > 0f) {
                            gx.value
                        } else if (gx.value < minX) {
                            minX - gx.value
                        } else {
                            0f
                        }
                    this.alpha = masuk.value.coerceIn(0f, 1f) *
                        (1f - minOf(lewat, lebih) / (lebih * 1.45f)) * (1f - hilang.value)
                    transformOrigin =
                        androidx.compose.ui.graphics
                            .TransformOrigin(1f, 1f)
                }.size(lebarKartu, tinggiKartu)
                .onGloballyPositioned { KeadaanPip.rect = KeadaanPip.rectPip(it.boundsInWindow()) }
                .shadow(14.dp, bentuk)
                .clip(bentuk)
                .background(Color.Black)
                .border(1.dp, Color.White.copy(alpha = 0.14f), bentuk)
                .pointerInput(Unit) {
                    detectTapGestures {
                        if (kontrol) {
                            simpan()
                            onBuka(j, idx)
                        } else {
                            kontrol = true
                            kunciKontrol += 1
                        }
                    }
                }.pointerInput(minX, minY, maksY) {
                    detectDragGestures(
                        onDragStart = {
                            kontrol = true
                            kunciKontrol += 1
                        },
                        onDragEnd = {
                            lingkup.launch {
                                val tutupKanan = gx.value > px(55.dp)
                                val tutupKiri = gx.value < minX - px(55.dp)
                                if (tutupKanan || tutupKiri) {
                                    // dilempar ke luar layar sambil memudar, lalu ditutup
                                    launch {
                                        gx.animateTo(
                                            gx.value + (if (tutupKanan) px(160.dp) else -px(160.dp)),
                                            androidx.compose.animation.core
                                                .tween(300),
                                        )
                                    }
                                    hilang.animateTo(
                                        1f,
                                        androidx.compose.animation.core
                                            .tween(300),
                                    )
                                    KeadaanMini.tutup()
                                } else {
                                    // menempel ke sudut terdekat (empat sudut), lalu diingat
                                    KeadaanMini.diKanan = gx.value >= minX / 2f
                                    KeadaanMini.diBawah = gy.value >= minY / 2f
                                    val pegas =
                                        androidx.compose.animation.core
                                            .spring<Float>(dampingRatio = 0.8f, stiffness = 400f)
                                    launch { gy.animateTo(if (KeadaanMini.diBawah) 0f else minY, pegas) }
                                    gx.animateTo(if (KeadaanMini.diKanan) 0f else minX, pegas)
                                }
                            }
                        },
                    ) { change, geser ->
                        change.consume()
                        lingkup.launch {
                            gx.snapTo((gx.value + geser.x).coerceIn(minX - lebih, lebih))
                            gy.snapTo((gy.value + geser.y).coerceIn(minY, maksY))
                        }
                    }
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
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
            LapisanSubPenuh(exo, jalur, Modifier.matchParentSize())
            // scrim atas/bawah: hanya terlihat bersama kontrol
            Box(
                Modifier.fillMaxSize().graphicsLayer { this.alpha = alfaKontrol }.background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.5f),
                        0.42f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.7f),
                    ),
                ),
            )
            if (buffering) {
                androidx.compose.material3.LoadingIndicator(
                    color = Zamrud,
                    modifier = Modifier.align(Alignment.Center).size(26.dp),
                )
            }
            // tutup (X) — area sentuh 44dp, tampilan kaca tetap 26dp (putih transparan + garis tepi tipis)
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(enabled = kontrol) { KeadaanMini.tutup() },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(26.dp)
                        .graphicsLayer { this.alpha = alfaKontrol }
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.15f))
                        .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(10.dp)) {
                        val tebal = size.width * 0.26f
                        val ujung = androidx.compose.ui.graphics.StrokeCap.Round
                        drawLine(Color.White, Offset(0f, 0f), Offset(size.width, size.height), strokeWidth = tebal, cap = ujung)
                        drawLine(Color.White, Offset(size.width, 0f), Offset(0f, size.height), strokeWidth = tebal, cap = ujung)
                    }
                }
            }
            // putar / jeda: ikon berganti dengan animasi (mengecil + berputar, yang lain muncul membal)
            val pj by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (main) 1f else 0f,
                animationSpec =
                    androidx.compose.animation.core
                        .spring(dampingRatio = 0.55f, stiffness = 500f),
                label = "miniPutarJeda",
            )
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 1.dp, bottom = 8.dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(enabled = kontrol) {
                        kunciKontrol += 1
                        if (exo.playWhenReady) exo.pause() else exo.play()
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(32.dp)
                        .graphicsLayer { this.alpha = alfaKontrol }
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.15f))
                        .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    // ikon jeda (dua batang)
                    Canvas(
                        Modifier.size(14.dp).graphicsLayer {
                            val k = pj
                            this.alpha = k.coerceIn(0f, 1f)
                            scaleX = 0.3f + 0.7f * k
                            scaleY = 0.3f + 0.7f * k
                            rotationZ = (1f - k) * 90f
                        },
                    ) {
                        val lb = size.width * 3f / 14f
                        drawRoundRect(
                            Color.White,
                            Offset(size.width * 2.5f / 14f, size.height * 1.5f / 14f),
                            Size(lb, size.height * 11f / 14f),
                            CornerRadius(lb / 3f),
                        )
                        drawRoundRect(
                            Color.White,
                            Offset(size.width * 8.5f / 14f, size.height * 1.5f / 14f),
                            Size(lb, size.height * 11f / 14f),
                            CornerRadius(lb / 3f),
                        )
                    }
                    // ikon putar (segitiga)
                    Canvas(
                        Modifier.size(14.dp).graphicsLayer {
                            val k = 1f - pj
                            this.alpha = k.coerceIn(0f, 1f)
                            scaleX = 0.3f + 0.7f * k
                            scaleY = 0.3f + 0.7f * k
                            rotationZ = -(1f - k) * 90f
                        },
                    ) {
                        val tr = Path()
                        tr.moveTo(size.width * 3.5f / 14f, size.height * 1.8f / 14f)
                        tr.lineTo(size.width * 11.5f / 14f, size.height * 7f / 14f)
                        tr.lineTo(size.width * 3.5f / 14f, size.height * 12.2f / 14f)
                        tr.close()
                        drawPath(tr, Color.White, style = Fill)
                    }
                }
            }
            // judul: pil kaca gelap di samping tombol putar
            Text(
                "${j.judul} · Ep $nomor",
                color = Color.White,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 46.dp, end = 9.dp, bottom = 19.dp)
                        .graphicsLayer { this.alpha = alfaKontrol }
                        .clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.32f))
                        .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(50))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            // progres: garis rata dasar kartu (ikut sudut membulat lewat clip kartu);
            // 2dp saat kontrol tersembunyi, 4dp saat tampil, supaya subtitle video tidak tertimpa
            val tinggiProgres by androidx.compose.animation.core.animateDpAsState(
                targetValue = if (kontrol) 4.dp else 2.dp,
                animationSpec =
                    androidx.compose.animation.core
                        .tween(200),
                label = "miniProgres",
            )
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .height(tinggiProgres)
                    .background(Color.White.copy(alpha = 0.25f)),
            ) {
                val frac = if (durasi > 0) (posisi.toFloat() / durasi).coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth(frac).fillMaxHeight().background(Zamrud))
            }
        }
    }
}


