package slopsoft.slopify

internal data class LibraryAlbum(
    val id: Long,
    val title: String,
    val artist: String,
    val releaseYear: Int,
    val hasCover: Boolean,
    val artists: List<String> = listOf(artist),
    val revision: Long = 0,
    val artistPhotos: Map<String, Long> = emptyMap(),
    val guestArtists: List<String> = emptyList(),
) {
    val creditedArtists get() = artists + guestArtists
}

internal data class LibraryTrack(
    val id: Long,
    val title: String,
    val number: Int,
    val providers: Set<String> = emptySet(),
    val artists: List<String> = emptyList(),
) {
    fun credit(albumArtist: String) = if (artists.isEmpty()) albumArtist else artists.joinToString(", ")
}

internal data class Song(
    val album: LibraryAlbum,
    val track: LibraryTrack,
)

internal data class Playlist(
    val id: Long,
    val name: String,
    val owner: String,
    val members: List<String>,
)

internal sealed interface PlaylistCommand {
    class Create(
        val name: String,
    ) : PlaylistCommand

    class Rename(
        val id: Long,
        val name: String,
    ) : PlaylistCommand

    class Delete(
        val id: Long,
    ) : PlaylistCommand

    class Invite(
        val id: Long,
        val username: String,
    ) : PlaylistCommand

    class Revoke(
        val id: Long,
        val username: String,
    ) : PlaylistCommand

    class Add(
        val id: Long,
        val track: Long,
    ) : PlaylistCommand

    class Remove(
        val id: Long,
        val track: Long,
    ) : PlaylistCommand

    class Move(
        val id: Long,
        val track: Long,
        val up: Boolean,
    ) : PlaylistCommand
}
