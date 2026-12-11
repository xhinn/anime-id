package com.animeid.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.github.peerless2012.ass.Ass
import io.github.peerless2012.ass.AssFrame
import io.github.peerless2012.ass.AssRender
import io.github.peerless2012.ass.AssTexType
import io.github.peerless2012.ass.AssTrack
import io.github.peerless2012.ass.AssVideoColorSpace
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

// ================= Subtitle ASS fansub (libass) =================
// Standar sub naik ke fansub penuh (keputusan pengguna 2026-12-12): typesetting
// tanda (\pos, gaya per baris), karaoke (\k), warna, dan outline digambar apa
// adanya oleh libass, bukan lagi teks polos. Berkasnya diterbitkan pabrik di
// folder episode yang sama dengan playlist: master.m3u8 -> sub-id-fansub.ass.
// Bila berkas itu tidak ada (404) atau gagal dimuat, lapisan jatuh kembali ke
// LapisanSub (VTT softsub dari HLS) seperti build 140, jadi episode lama yang
// belum punya ASS tetap tampil sub-nya.
//
// Jalur yang dipilih: ass-kt (inti libass-android peerless2012) digambar
// sebagai lapisan di atas PlayerView, tersinkron posisi ExoPlayer. Modul
// ass-media sengaja TIDAK dipakai: ia menuntut mengganti MediaSourceFactory +
// RenderersFactory dan berebut pemilihan trek teks dengan rendisi VTT di HLS,
// padahal lapisan sendiri ini bekerja sama persis di pemutar utama, mini
// pemutar, dan PiP tanpa menyentuh pipa pemutaran yang sudah stabil.

// Alamat berkas ASS turunan alamat playlist episode. Hanya playlist bernama
// master.m3u8 yang punya turunan; alamat lain (berkas lokal, playlist varian)
// kembali null dan pemutar memakai VTT.
internal fun urlAssDari(jalurEp: String): String? {
    if (!jalurEp.startsWith("http")) return null
    val bersih = jalurEp.substringBefore('?').substringBefore('#')
    if (!bersih.endsWith("/master.m3u8", ignoreCase = true)) return null
    return bersih.dropLast("master.m3u8".length) + "sub-id-fansub.ass"
}

// --- Ambil + cache berkas .ass ---
// Cache di cacheDir/sub_ass, satu berkas per URL (nama = hash URL). Cache
// dipakai seketika supaya sub langsung tampil, lalu disegarkan di latar dengan
// permintaan bersyarat (ETag): pabrik bisa memperbaiki sub di URL yang sama
// tanpa menunggu cache kedaluwarsa. 404 berarti episode memang belum punya
// ASS: cache lama dibuang dan lapisan kembali ke VTT.

private sealed interface HasilSegar {
    class Baru(val data: ByteArray) : HasilSegar

    object Hilang : HasilSegar

    object Tetap : HasilSegar
}

private fun berkasCacheAss(
    ctx: Context,
    url: String,
): File {
    val dir = File(ctx.applicationContext.cacheDir, "sub_ass")
    val hash =
        MessageDigest
            .getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    return File(dir, "$hash.ass")
}

// Berkas ASS sah harus memuat bagian [Events] dan baris Dialogue. Pemeriksaan
// ini menolak halaman galat HTML yang kebetulan berstatus 200.
private fun dataAssSah(data: ByteArray): Boolean {
    if (data.size < 200) return false
    val teks = String(data, Charsets.ISO_8859_1)
    return teks.contains("[Events]") && teks.contains("Dialogue:")
}

private fun bacaCacheAss(
    ctx: Context,
    url: String,
): ByteArray? =
    try {
        val berkas = berkasCacheAss(ctx, url)
        if (!berkas.isFile) {
            null
        } else {
            berkas.readBytes().takeIf { dataAssSah(it) }
        }
    } catch (e: Exception) {
        null
    }

private fun segarkanAss(
    ctx: Context,
    url: String,
): HasilSegar {
    val berkas = berkasCacheAss(ctx, url)
    val berkasEtag = File(berkas.path + ".etag")
    var sambungan: HttpURLConnection? = null
    return try {
        val c = URL(url).openConnection() as HttpURLConnection
        sambungan = c
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "AnimeId/1.1")
        val etagLama = try {
            if (berkas.isFile && berkasEtag.isFile) berkasEtag.readText().trim() else ""
        } catch (e: Exception) {
            ""
        }
        if (etagLama.isNotEmpty()) c.setRequestProperty("If-None-Match", etagLama)
        when (c.responseCode) {
            HttpURLConnection.HTTP_NOT_MODIFIED -> HasilSegar.Tetap
            HttpURLConnection.HTTP_OK -> {
                // Batas 16 MB: ASS dengan font tertanam bisa beberapa MB,
                // lebih dari itu hampir pasti bukan berkas sub.
                val batas = 16 * 1024 * 1024
                val data =
                    c.inputStream.use { aliran ->
                        val penampung = java.io.ByteArrayOutputStream()
                        val potong = ByteArray(64 * 1024)
                        while (true) {
                            val terbaca = aliran.read(potong)
                            if (terbaca < 0) break
                            penampung.write(potong, 0, terbaca)
                            if (penampung.size() > batas) break
                        }
                        penampung.toByteArray()
                    }
                if (data.size > batas || !dataAssSah(data)) {
                    HasilSegar.Tetap
                } else {
                    berkas.parentFile?.mkdirs()
                    val sementara = File(berkas.path + ".part")
                    sementara.writeBytes(data)
                    if (!sementara.renameTo(berkas)) {
                        berkas.writeBytes(data)
                        sementara.delete()
                    }
                    val etagBaru = c.getHeaderField("ETag") ?: ""
                    if (etagBaru.isNotEmpty()) {
                        berkasEtag.writeText(etagBaru)
                    } else {
                        berkasEtag.delete()
                    }
                    HasilSegar.Baru(data)
                }
            }
            HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_GONE -> {
                berkas.delete()
                berkasEtag.delete()
                HasilSegar.Hilang
            }
            else -> HasilSegar.Tetap
        }
    } catch (e: Exception) {
        // Jaringan gagal: cache lama (bila ada) tetap dipakai.
        HasilSegar.Tetap
    } finally {
        sambungan?.disconnect()
    }
}

// --- Mesin libass ---
// Satu mesin per berkas ASS yang sedang tampil. Semua panggilan native
// dikunci satu gembok: gambar berjalan di utas latar, pelepasan di utas utama.
private class MesinAss(
    ctx: Context,
    data: ByteArray,
) {
    private val gembok = Any()
    private var ass: Ass? = null
    private var trek: AssTrack? = null
    private var render: AssRender? = null

    @Volatile private var dilepas = false

    init {
        val a = Ass()
        ass = a
        val r = a.createRender()
        render = r
        // Font fansub tertanam: Springald (OFL) metriknya sama persis
        // dengan Trebuchet MS gaya fansub Erai-raws/Crunchyroll
        // (keputusan pengguna 2026-12-12 "Persiskan"). Trebuchet tidak
        // ada di Android dan tidak bebas disematkan; tanpa pendaftaran
        // ini libass jatuh ke font sistem asal. Urutan mengikuti
        // ass-media: renderer dibuat, font didaftarkan, baru trek.
        val sumber = ctx.applicationContext.resources
        val fontFansub =
            listOf(
                "Springald-Bold.ttf" to R.raw.springald_bold,
                "Springald-BoldItalic.ttf" to R.raw.springald_bold_italic,
                "Springald-Regular.ttf" to R.raw.springald_regular,
                "Springald-Italic.ttf" to R.raw.springald_italic,
            )
        for ((nama, id) in fontFansub) {
            try {
                sumber.openRawResource(id).use { a.addFont(nama, it.readBytes()) }
            } catch (e: Exception) {
                // Font gagal dimuat: libass memakai font sistem, sub tetap tampil.
            }
        }
        val t = a.createTrack()
        trek = t
        t.readBuffer(data)
        r.setTrack(t)
        // Cache glyph + bitmap libass: cukup untuk typesetting padat tanpa
        // memakan memori HP kecil (bawaan ass-media 10000 glyph / 128 MB).
        r.setCacheLimit(10000, 32)
    }

    fun aturUkuran(
        lebarBingkai: Int,
        tinggiBingkai: Int,
        lebarVideo: Int,
        tinggiVideo: Int,
    ) {
        synchronized(gembok) {
            if (dilepas) return
            val r = render ?: return
            if (lebarVideo > 0 && tinggiVideo > 0) r.setStorageSize(lebarVideo, tinggiVideo)
            if (lebarBingkai > 0 && tinggiBingkai > 0) r.setFrameSize(lebarBingkai, tinggiBingkai)
        }
    }

    fun gambar(posisiMs: Long): AssFrame? =
        synchronized(gembok) {
            if (dilepas) {
                null
            } else {
                // Warna sub disesuaikan ruang warna video; anime HLS pabrik
                // BT.709 rentang terbatas, sama seperti bawaan ass-media.
                render?.renderFrame(posisiMs, AssTexType.BITMAP_ALPHA, AssVideoColorSpace.BT709_TV)
            }
        }

    fun lepas() {
        synchronized(gembok) {
            if (dilepas) return
            dilepas = true
            try {
                render?.setTrack(null)
                render?.release()
            } catch (e: Exception) {
            }
            try {
                trek?.release()
            } catch (e: Exception) {
            }
            try {
                ass?.release()
            } catch (e: Exception) {
            }
            render = null
            trek = null
            ass = null
        }
    }
}

// Permukaan gambar ASS: bitmap alpha dari libass diwarnai per potongan,
// persis cara ass-media (AssSubtitleCanvasView) menggambarnya.
private class TampilanAss(ctx: Context) : View(ctx) {
    var bingkai: AssFrame? = null
    var kiri = 0f
    var atas = 0f
    var skalaX = 1f
    var skalaY = 1f

    private val cat =
        Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
            isFilterBitmap = true
        }
    private val tujuan = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val daftar = bingkai?.images ?: return
        for (potong in daftar) {
            val bitmap = potong.bitmap ?: continue
            // Warna libass: RGBA dengan alpha terbalik (0 = pekat).
            val r = potong.color shr 24 and 0xFF
            val g = potong.color shr 16 and 0xFF
            val b = potong.color shr 8 and 0xFF
            val a = 0xFF - (potong.color and 0xFF)
            cat.color = (a shl 24) or (r shl 16) or (g shl 8) or b
            tujuan.set(
                kiri + potong.x * skalaX,
                atas + potong.y * skalaY,
                kiri + (potong.x + bitmap.width) * skalaX,
                atas + (potong.y + bitmap.height) * skalaY,
            )
            canvas.drawBitmap(bitmap, null, tujuan, cat)
        }
    }
}

// Lapisan sub penuh: ASS fansub bila berkasnya ada, VTT bila tidak.
// Dipakai pemutar utama, mini pemutar, dan PiP (semuanya lewat fungsi ini).
@Composable
@UnstableApi
internal fun LapisanSubPenuh(
    exo: ExoPlayer,
    jalurEp: String,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    var dataAss by remember(jalurEp) { mutableStateOf<ByteArray?>(null) }
    var assGagal by remember(jalurEp) { mutableStateOf(false) }

    LaunchedEffect(jalurEp) {
        val url = urlAssDari(jalurEp) ?: return@LaunchedEffect
        // Cache dulu supaya sub langsung tampil, segarkan menyusul di latar.
        val cache = withContext(Dispatchers.IO) { bacaCacheAss(ctx, url) }
        if (cache != null) dataAss = cache
        when (val segar = withContext(Dispatchers.IO) { segarkanAss(ctx, url) }) {
            is HasilSegar.Baru -> if (!segar.data.contentEquals(dataAss)) dataAss = segar.data
            HasilSegar.Hilang -> dataAss = null
            HasilSegar.Tetap -> Unit
        }
    }

    val data = dataAss
    if (data == null || assGagal) {
        LapisanSub(exo, modifier)
    } else {
        LapisanAss(exo, data, modifier) { assGagal = true }
    }
}

@Composable
@UnstableApi
private fun LapisanAss(
    exo: ExoPlayer,
    data: ByteArray,
    modifier: Modifier,
    onGagal: () -> Unit,
) {
    val ctx = LocalContext.current
    var mesin by remember(data) { mutableStateOf<MesinAss?>(null) }
    val pegangan = remember(data) { arrayOfNulls<MesinAss>(1) }
    var bingkai by remember(data) { mutableStateOf<AssFrame?>(null) }
    var wadah by remember { mutableStateOf(IntSize.Zero) }
    var lebarVideo by remember { mutableStateOf(0) }
    var tinggiVideo by remember { mutableStateOf(0) }
    var rasioPiksel by remember { mutableStateOf(1f) }
    var perluGambar by remember { mutableStateOf(true) }

    // Mesin dibuat di utas latar: memuat pustaka native + mengurai ASS bisa
    // memakan waktu, jangan sampai menahan utas UI. Gagal (mis. arsitektur
    // tidak didukung) -> jatuh ke VTT, pemutaran tidak ikut gagal.
    LaunchedEffect(data) {
        val dibuat =
            withContext(Dispatchers.Default) {
                try {
                    MesinAss(ctx, data)
                } catch (e: Throwable) {
                    null
                }
            }
        when {
            dibuat == null -> onGagal()
            !coroutineContext.isActive -> dibuat.lepas()
            else -> {
                pegangan[0] = dibuat
                mesin = dibuat
                perluGambar = true
            }
        }
    }
    DisposableEffect(data) {
        onDispose {
            pegangan[0]?.lepas()
            pegangan[0] = null
        }
    }

    // Kotak video sebenarnya di dalam wadah (PlayerView RESIZE_MODE_FIT:
    // video di tengah, sisa ruang jadi bilah hitam). Typesetting \pos harus
    // menempel ke kotak video ini, bukan ke seluruh wadah.
    val aspekVideo =
        if (lebarVideo > 0 && tinggiVideo > 0) {
            lebarVideo * rasioPiksel / tinggiVideo
        } else {
            16f / 9f
        }
    val lebarKotak: Float
    val tinggiKotak: Float
    if (wadah.width > 0 && wadah.height > 0) {
        if (wadah.width.toFloat() / wadah.height > aspekVideo) {
            tinggiKotak = wadah.height.toFloat()
            lebarKotak = tinggiKotak * aspekVideo
        } else {
            lebarKotak = wadah.width.toFloat()
            tinggiKotak = lebarKotak / aspekVideo
        }
    } else {
        lebarKotak = 0f
        tinggiKotak = 0f
    }
    val kiriKotak = (wadah.width - lebarKotak) / 2f
    val atasKotak = (wadah.height - tinggiKotak) / 2f

    // Ukuran gambar libass dibatasi 1920x1080 piksel: di layar lebih besar
    // bitmap diskalakan naik saat digambar, hemat CPU tanpa terlihat kasar.
    val batasPiksel = 1920L * 1080L
    val pikselKotak = lebarKotak.toLong() * tinggiKotak.toLong()
    val skalaRender =
        if (pikselKotak > batasPiksel) {
            sqrt(batasPiksel.toDouble() / pikselKotak).toFloat()
        } else {
            1f
        }
    val lebarRender = (lebarKotak * skalaRender).toInt() and 0x7FFFFFFE
    val tinggiRender = (tinggiKotak * skalaRender).toInt() and 0x7FFFFFFE

    LaunchedEffect(mesin, lebarRender, tinggiRender, lebarVideo, tinggiVideo) {
        val m = mesin ?: return@LaunchedEffect
        if (lebarRender <= 0 || tinggiRender <= 0) return@LaunchedEffect
        withContext(Dispatchers.Default) {
            m.aturUkuran(lebarRender, tinggiRender, lebarVideo, tinggiVideo)
        }
        perluGambar = true
    }

    // Gambar ulang mengikuti posisi pemutar, maks +-30x/detik: cukup halus
    // untuk karaoke \k dan animasi \t, tanpa membakar CPU tiap vsync.
    // Posisi tidak berubah (jeda) = tidak digambar ulang, kecuali ukuran
    // berubah atau baru selesai seek.
    LaunchedEffect(mesin) {
        val m = mesin ?: return@LaunchedEffect
        var posisiTerakhir = -1L
        var waktuTerakhir = 0L
        while (true) {
            val waktu = withFrameMillis { it }
            if (waktu - waktuTerakhir < 33L) continue
            val ukuranVideo = exo.videoSize
            if (ukuranVideo.width != lebarVideo || ukuranVideo.height != tinggiVideo) {
                lebarVideo = ukuranVideo.width
                tinggiVideo = ukuranVideo.height
                rasioPiksel = ukuranVideo.pixelWidthHeightRatio
            }
            val posisi = exo.currentPosition.coerceAtLeast(0L)
            if (posisi == posisiTerakhir && !perluGambar) continue
            waktuTerakhir = waktu
            posisiTerakhir = posisi
            perluGambar = false
            val hasil = withContext(Dispatchers.Default) { m.gambar(posisi) }
            // changed == 0: gambar sama persis dengan sebelumnya, bitmap lama
            // tetap dipakai (bitmap hasil panggilan ini tidak boleh dipakai).
            if (hasil != null && (hasil.changed != 0 || bingkai == null)) {
                hasil.images?.forEach { it.bitmap?.prepareToDraw() }
                bingkai = hasil
            }
        }
    }

    AndroidView(
        factory = { c ->
            TampilanAss(c).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        },
        update = { tampilan ->
            tampilan.bingkai = bingkai
            tampilan.kiri = kiriKotak
            tampilan.atas = atasKotak
            tampilan.skalaX = if (lebarRender > 0) lebarKotak / lebarRender else 1f
            tampilan.skalaY = if (tinggiRender > 0) tinggiKotak / tinggiRender else 1f
            tampilan.invalidate()
        },
        modifier = modifier.onSizeChanged { wadah = it },
    )
}
