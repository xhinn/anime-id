package com.animeid.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

// Test unit alamat berkas ASS turunan playlist episode (SubAss.kt).
// Fungsi ini murni (tanpa Android), jadi bisa diuji tanpa emulator.
class SubAssTest {
    @Test
    fun urlAssDari_masterPlaylist_jadiBerkasAssDiFolderSama() {
        assertEquals(
            "https://contoh.pages.dev/judul/s01/e01/sub-id-fansub.ass",
            urlAssDari("https://contoh.pages.dev/judul/s01/e01/master.m3u8"),
        )
    }

    @Test
    fun urlAssDari_masterDenganQuery_queryDibuang() {
        assertEquals(
            "https://contoh.pages.dev/judul/s01/e01/sub-id-fansub.ass",
            urlAssDari("https://contoh.pages.dev/judul/s01/e01/master.m3u8?v=2"),
        )
    }

    @Test
    fun urlAssDari_bukanMaster_kembaliNull() {
        assertNull(urlAssDari("https://contoh.pages.dev/judul/s01/e01/720p.m3u8"))
        assertNull(urlAssDari("lokal:/data/unduhan/episode.ts"))
        assertNull(urlAssDari(""))
    }
}
