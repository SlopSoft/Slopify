package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryTest {
    private val download = DownloadedTrack("id", LibraryTrack(1, "Лето", 1), "Сезоны", "Artist", TrackAudio.Local("file"))

    @Test
    fun searchesDownloadsByTitleAlbumAndArtist() {
        assertTrue(download.matches("ЛЕТ"))
        assertTrue(download.matches("зоны"))
        assertTrue(download.matches("artist"))
        assertTrue(download.matches(""))
        assertFalse(download.matches("%"))
    }
}
