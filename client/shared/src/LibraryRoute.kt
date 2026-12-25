package slopsoft.slopify

internal sealed interface LibraryRoute {
    data object Home : LibraryRoute

    data class Artist(
        val name: String,
    ) : LibraryRoute

    data class Album(
        val album: LibraryAlbum,
        val fromArtist: String? = null,
    ) : LibraryRoute

    data class Playlists(
        val selected: Long? = null,
    ) : LibraryRoute

    data class Downloads(
        val page: DownloadPage? = null,
    ) : LibraryRoute

    val screenKey: String
        get() =
            when (this) {
                Home -> AppTab.Library.name
                is Artist -> "artist-$name"
                is Album -> "album-${album.id}"
                is Playlists -> "playlists-$selected"
                is Downloads -> if (page == null) "downloads" else "download-$page"
            }

    fun parent(): LibraryRoute? =
        when (this) {
            Home -> null
            is Artist -> Home
            is Album -> fromArtist?.let(::Artist) ?: Home
            is Playlists -> if (selected == null) Home else Playlists()
            is Downloads -> if (page == null) Home else Downloads()
        }
}
