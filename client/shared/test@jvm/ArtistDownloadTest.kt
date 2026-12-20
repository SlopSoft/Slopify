package slopsoft.slopify

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ArtistDownloadTest {
    @Test
    fun loadsOnlySelectedReleasesAsNeededAndKeepsTrackMetadata() {
        val first = LibraryAlbum(1, "A", "Artist", 2024, false)
        val second = LibraryAlbum(2, "B", "Artist", 2023, false)
        val other = LibraryAlbum(3, "C", "Other", 2025, false)
        val tracks = listOf(LibraryTrack(10, "One", 1), LibraryTrack(11, "Two", 2), LibraryTrack(12, "Three", 1))
        val requests = mutableListOf<Long>()
        val songs =
            listOf(second, other, first).albumsByArtist("Artist").artistSongs("Artist") { id ->
                requests.add(id)
                if (id == first.id) tracks.take(2) else tracks.drop(2)
            }

        runBlocking {
            assertEquals(listOf(Song(first, tracks[0])), songs.take(1).toList())
            assertEquals(listOf(first.id), requests)
            requests.clear()
            assertEquals(listOf(Song(first, tracks[0]), Song(first, tracks[1]), Song(second, tracks[2])), songs.toList())
            assertEquals(listOf(first.id, second.id), requests)
        }
    }
}
