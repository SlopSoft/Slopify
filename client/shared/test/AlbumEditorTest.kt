package slopsoft.slopify

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

class AlbumEditorTest {
    @Test
    fun swapsStableIdsWithoutClosingGapsAndSendsExplicitRemovals() {
        val tracks = listOf(LibraryTrack(21, "B", 2), LibraryTrack(43, "A", 4))
        val moved = tracks.swapTracks(0, 1)
        assertEquals(listOf(43L, 21L), moved.map { it.id })
        assertEquals(listOf(2, 4), moved.map { it.number })
        val edit = AlbumEdit("Album", listOf("A, B", "C"), 2026, moved, listOf(70), byteArrayOf(1, 2, 3))
        val fields = Json.parseToJsonElement(edit.json(9)).jsonObject
        assertEquals("9", fields["revision"].toString())
        assertEquals("[70]", fields["removed"].toString())
        assertEquals("\"AQID\"", fields["cover"].toString())
        assertEquals("""[{"id":43,"title":"A","number":2},{"id":21,"title":"B","number":4}]""", fields["tracks"].toString())
    }
}
