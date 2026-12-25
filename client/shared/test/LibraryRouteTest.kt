package slopsoft.slopify

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LibraryRouteTest {
    @Test
    fun albumReturnsToItsOrigin() {
        val album = LibraryAlbum(7, "Title", "Artist", 2024, false)
        val artist = LibraryRoute.Artist("Guest")
        val nested = LibraryRoute.Album(album, artist.name)
        assertEquals(artist, nested.parent())
        assertEquals(LibraryRoute.Home, artist.parent())
        assertEquals(LibraryRoute.Home, LibraryRoute.Album(album).parent())
        assertNull(LibraryRoute.Home.parent())
    }

    @Test
    fun nestedPagesKeepIndependentScrollKeys() {
        val list = LibraryRoute.Playlists(42)
        assertEquals(LibraryRoute.Playlists(), list.parent())
        assertNotEquals(list.screenKey, LibraryRoute.Playlists(LIKED).screenKey)
        val saved = LibraryRoute.Downloads(DownloadPage("Artist", "Album", 7))
        assertEquals(LibraryRoute.Downloads(), saved.parent())
        assertNotEquals(saved.screenKey, LibraryRoute.Downloads().screenKey)
    }
}
