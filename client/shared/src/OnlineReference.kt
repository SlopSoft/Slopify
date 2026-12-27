package slopsoft.slopify

private val youtubeRecording = Regex("youtube_music/[A-Za-z0-9_-]{11}")
private val yandexRecording = Regex("yandex/[0-9]{1,32}-[0-9]{1,32}")
private val collection =
    Regex(
        "(artist|album)/[0-9]{1,32}|artist/UC[A-Za-z0-9_-]{22}|album/MPRE[A-Za-z0-9_-]{1,60}|album/VLPL[A-Za-z0-9_-]{32}",
    )

internal sealed interface OnlineReference {
    val path: String
    val kind: SearchKind
    val proxyCover: Boolean
}

internal data class RecordingRef(
    override val path: String,
) : OnlineReference {
    override val kind = SearchKind.Track
    private val youtube = youtubeRecording.matches(path)
    override val proxyCover get() = youtube

    init {
        require(youtube || yandexRecording.matches(path))
    }

    val provider = if (youtube) "youtube_music" else "yandex_music"

    fun searchFallback(path: String): RecordingRef? = if (youtube) null else fallbackRecording(path)
}

internal data class CollectionRef(
    override val path: String,
) : OnlineReference {
    init {
        require(collection.matches(path))
    }

    val type = path.substringBefore('/')
    val key = path.substringAfter('/')
    val artistPlaylist = key.startsWith("VLPL")
    override val kind = if (type == "album") SearchKind.Album else SearchKind.Artist
    override val proxyCover = artistPlaylist || key.startsWith("MPRE")
}

internal fun onlineReference(path: String): OnlineReference =
    if (path.startsWith("artist/") || path.startsWith("album/")) CollectionRef(path) else RecordingRef(path)

internal fun fallbackRecording(path: String): RecordingRef? = path.takeIf(youtubeRecording::matches)?.let(::RecordingRef)
