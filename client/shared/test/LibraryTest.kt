package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryTest {
    private val download = DownloadedTrack("id", LibraryTrack(1, "Лето", 1), "Сезоны", "Artist", TrackAudio.Local("file"))

    @Test
    fun downloadProgressUsesReceivedBytesAndResetsForEachTrack() {
        val progress = DownloadProgress()
        progress.update(100, 0)
        assertEquals(null, progress.fraction)
        progress.update(0, 1000)
        assertEquals(0f, progress.fraction)
        progress.update(250, 1000)
        assertEquals(0.25f, progress.fraction)
        progress.update(999, 1000)
        assertEquals(0.999f, progress.fraction)
        progress.update(1000, 1000)
        assertEquals(1f, progress.fraction)
        assertEquals(null, DownloadProgress().fraction)
    }

    @Test
    fun libraryListsEachArtistOnceAndShowsTheirNewestAlbumsFirst() {
        val oldest = LibraryAlbum(1, "A", "Artist", 1999, false)
        val newer = LibraryAlbum(2, "B", "Artist", 2024, false)
        val sameYear = LibraryAlbum(3, "C", "Artist", 2024, false)
        val newest = LibraryAlbum(4, "D", "Other", 2026, false)
        val albums = listOf(newest, oldest, newer, sameYear)

        assertEquals(listOf("Artist", "Other"), albums.artistNames())
        assertEquals(listOf(newer, sameYear, oldest), albums.albumsByArtist("Artist"))
    }

    @Test
    fun collaborationAppearsUnderEachArtistWithoutSplittingNames() {
        val artists = listOf("A, B", "C")
        val album = LibraryAlbum(1, "Song", "A, B, C", 2026, false, artists)
        assertEquals(artists, listOf(album).artistNames())
        artists.forEach { assertEquals(listOf(album), listOf(album).albumsByArtist(it)) }
    }

    @Test
    fun guestCreditsKeepTheOriginalAlbumAndSeparateArtistLinks() {
        val artists = listOf("Artist", "Guest, Jr.")
        val song = download.copy(track = download.track.copy(artists = artists), albumId = 1)
        assertEquals("Artist", download.track.credit(download.artist))
        assertEquals("Artist, Guest, Jr.", song.track.credit(song.artist))
        assertTrue(song.matches("guest"))
        val track =
            PlayerTrack(
                song.track.title,
                song.track.credit(song.artist),
                song.album,
                load = { _, _ -> song.audio },
                artists = artists,
                albumArtist = song.artist,
                downloadedAlbumId = song.albumId,
            )
        assertTrue(track.downloadPage(PlayerDestination.Album).includes(download))
        assertTrue(track.downloadPage(PlayerDestination.Artist("Guest, Jr.")).includes(song))
    }

    @Test
    fun searchesDownloadsByTitleAlbumAndArtist() {
        assertTrue(download.matches("ЛЕТ"))
        assertTrue(download.matches("зоны"))
        assertTrue(download.matches("artist"))
        assertTrue(download.matches(""))
        assertFalse(download.matches("%"))
    }

    @Test
    fun downloadLinksScopeAlbumsToTheirArtist() {
        val track =
            PlayerTrack("Лето", "Artist", "Сезоны", load = { _, _ -> download.audio }, downloadId = download.id, downloadedAlbumId = 1)
        val album = track.downloadPage(PlayerDestination.Album)
        val artist = track.downloadPage(PlayerDestination.Artist(track.artist))
        assertTrue(album.includes(download))
        assertFalse(album.includes(download.copy(albumId = 2)))
        assertFalse(album.includes(download.copy(artist = "Other")))
        assertFalse(album.includes(download.copy(album = "Other")))
        assertTrue(artist.includes(download.copy(album = "Other")))
        assertFalse(artist.includes(download.copy(artist = "Other")))
    }
}
