package slopsoft.slopify

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibraryTest {
    private val download = DownloadedTrack("id", LibraryTrack(1, "Лето", 1), "Сезоны", "Artist", TrackAudio.Local("file"))

    @Test
    fun guestPhotosRefreshIndependentlyOfAlbumCredits() =
        runBlocking {
            val guest = "Guest, Jr."
            val album = LibraryAlbum(1, "Release", "A", 2024, true, artistPhotos = mapOf("A" to 10L), guestArtists = listOf(guest))
            val releases = listOf(album).albumsByArtist(guest)
            assertEquals(listOf("A", guest), releases.artistNames())
            val before = ArtistImages(releases, { null }, { byteArrayOf(1) })
            assertTrue(before.hasMissingPhotos)
            assertEquals(1, before.load(guest)?.single()?.toInt())
            val updated = album.copy(artistPhotos = mapOf("A" to 10L, guest to 11L))
            val after = ArtistImages(listOf(updated), { byteArrayOf(it.toByte()) }, { null })
            assertFalse(after.hasMissingPhotos)
            assertEquals(11, after.load(guest)?.single()?.toInt())
            val duet = LibraryTrack(2, "Duet", 2, artists = listOf("A", guest))
            val songs = releases.artistSongs(guest) { listOf(LibraryTrack(1, "Solo", 1), duet) }
            assertEquals(listOf(Song(album, duet)), songs.toList())
        }

    @Test
    fun artistPhotosTakePriorityOverLatestAvailableRelease() =
        runBlocking {
            val duet = LibraryAlbum(5, "Duet", "A, B", 2024, true, listOf("A", "B"), artistPhotos = mapOf("A" to 10L))
            val albums =
                listOf(
                    duet,
                    LibraryAlbum(6, "Missing", "B", 2025, false),
                    LibraryAlbum(4, "Earlier", "B", 2024, true),
                    LibraryAlbum(9, "Old", "B", 1999, true),
                )
            val images = ArtistImages(albums, { byteArrayOf(it.toByte()) }, { byteArrayOf(it.id.toByte()) })
            assertEquals(10, images.load("A")?.single()?.toInt())
            assertEquals(5, images.load("B")?.single()?.toInt())
            assertEquals(null, images.load("C"))
            val missing = ArtistImages(albums, { null }, { byteArrayOf(it.id.toByte()) })
            assertEquals(5, missing.load("A")?.single()?.toInt())
        }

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
                source = TrackSource.Offline(song.audio),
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
            PlayerTrack(
                "Лето",
                "Artist",
                "Сезоны",
                source = TrackSource.Offline(download.audio),
                downloadId = download.id,
                downloadedAlbumId = 1,
            )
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
