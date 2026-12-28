package slopsoft.slopify

internal sealed interface TrackSource {
    class Library(
        val id: String,
        val open: suspend () -> TrackAudio.Remote,
        val store: suspend (TrackAudio.Remote) -> Unit,
    ) : TrackSource

    class Preview(
        val recording: RecordingRef,
        val fallback: RecordingRef?,
        val open: suspend (AppFile, DownloadProgress) -> TrackAudio.Local,
    ) : TrackSource

    class Offline(
        val audio: TrackAudio.Local,
    ) : TrackSource

    data object RemoteDevice : TrackSource
}

internal class PlayerTrack(
    val title: String,
    val artist: String,
    val collection: String,
    val source: TrackSource = TrackSource.RemoteDevice,
    val cover: suspend () -> ByteArray? = { null },
    val libraryId: Long? = null,
    val downloadId: String? = null,
    val album: LibraryAlbum? = null,
    val downloadedAlbumId: Long? = null,
    val artists: List<String> = album?.artists ?: listOfNotNull(artist.takeIf { it.isNotBlank() }),
    val albumArtist: String = album?.artist ?: artist,
) {
    val cacheId = (source as? TrackSource.Library)?.id
    val previewId = (source as? TrackSource.Preview)?.recording
    val fallbackId = (source as? TrackSource.Preview)?.fallback
}

internal class PlayerTracks(
    private val api: SessionApi,
    private val storage: AppStorage,
    private val username: String,
) {
    suspend fun albumCover(release: LibraryAlbum): ByteArray? {
        if (!release.hasCover) return null
        return storage.cache.albumCover(api.endpoint, username, release.id, release.revision) { api.cover(release.id) }
    }

    fun library(
        release: LibraryAlbum,
        track: LibraryTrack,
    ): PlayerTrack {
        val id = storage.trackId(api.endpoint, username, track.id)
        return PlayerTrack(
            title = track.title,
            artist = track.credit(release.artist),
            artists = track.artists.ifEmpty { release.artists },
            collection = release.title,
            album = release,
            libraryId = track.id,
            cover = { albumCover(release) },
            source =
                TrackSource.Library(
                    id,
                    open = { api.audio(track.id) },
                    store = { audio -> storage.cache.store(id, audio) { write -> api.download(audio, write) } },
                ),
        )
    }

    fun preview(track: SearchTrack): PlayerTrack =
        PlayerTrack(
            title = track.title,
            artist = track.artist,
            collection = track.source,
            cover = { api.search.cover(track) },
            source =
                TrackSource.Preview(track.ref as RecordingRef, track.fallback) { file, progress ->
                    storage.previews.load(file) { write -> api.search.downloadPreview(track, progress, write) }
                },
        )
}

internal fun DownloadedTrack.playerTrack(inAccount: (DownloadedTrack) -> Boolean = { false }): PlayerTrack =
    PlayerTrack(
        track.title,
        track.credit(artist),
        album,
        artists = track.artists.ifEmpty { listOf(artist) },
        albumArtist = artist,
        source = TrackSource.Offline(audio),
        libraryId = track.id.takeIf { inAccount(this) },
        downloadId = id,
        downloadedAlbumId = albumId,
    )
