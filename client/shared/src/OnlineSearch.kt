package slopsoft.slopify

import kotlin.jvm.JvmInline

@JvmInline
internal value class CatalogTrackId(
    val value: Long,
)

internal sealed interface ImportEvent

internal data class ImportedRecording(
    val album: LibraryAlbum,
    val trackId: CatalogTrackId?,
) : ImportEvent

internal data class ImportProgress(
    val received: Long = 0,
    val total: Long = 0,
    val processing: Boolean = false,
) : ImportEvent

internal enum class SearchKind(
    val label: String,
) {
    Track("Треки"),
    Album("Альбомы"),
    Artist("Артисты"),
}

internal data class OnlineResults(
    val items: List<SearchTrack>,
    val unavailable: String,
)

internal data class SearchTrack(
    val ref: OnlineReference,
    val title: String,
    val artist: String,
    val source: String,
    val album: String = "",
    val coverUrl: String = "",
    val fallback: RecordingRef? = null,
) {
    val id get() = ref.path
    val kind get() = ref.kind
    val artistPlaylist get() = ref is CollectionRef && ref.artistPlaylist
    val providers = setOfNotNull((ref as? RecordingRef)?.provider, fallback?.provider)
}

internal suspend fun <T> SearchTrack.withFallback(action: suspend (RecordingRef) -> T): T {
    require(ref is RecordingRef)
    return try {
        action(ref)
    } catch (missing: TrackUnavailable) {
        action(fallback ?: throw missing)
    }
}
