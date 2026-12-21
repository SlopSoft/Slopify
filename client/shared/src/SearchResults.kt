package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal class SearchResults(
    val query: String,
) {
    var songs by mutableStateOf(emptyList<Song>())
        private set
    var online by mutableStateOf(emptyList<SearchTrack>())
        private set
    var libraryError by mutableStateOf<String?>(null)
        private set
    var onlineError by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(true)
        private set

    suspend fun load(
        searchLibrary: suspend (String) -> List<Song>,
        searchOnline: suspend (String) -> OnlineResults,
    ) {
        try {
            coroutineScope {
                launch {
                    libraryError =
                        searchSource("Библиотека") {
                            songs = searchLibrary(query)
                            null
                        }
                }
                launch {
                    onlineError =
                        searchSource("Онлайн-поиск") {
                            val result = searchOnline(query)
                            online = result.items
                            result.unavailable.takeIf { it.isNotBlank() }?.let { "Сервис «$it» недоступен." }
                        }
                }
            }
        } finally {
            loading = false
        }
    }

    private suspend fun searchSource(
        name: String,
        action: suspend () -> String?,
    ): String? =
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (expired: SessionExpired) {
            throw expired
        } catch (failure: SetupError) {
            "$name · ${failure.message}"
        } catch (_: Exception) {
            "$name · Не удалось связаться с сервером."
        }
}

internal sealed class SearchHit(
    val key: String,
    val kind: SearchKind,
    val title: String,
    val subtitle: String,
) {
    class Track(
        val song: Song,
        val index: Int,
    ) : SearchHit(
            "track/${song.track.id}",
            SearchKind.Track,
            song.track.title,
            "${song.track.credit(song.album.artist)} · ${song.album.title}",
        )

    class Album(
        val album: LibraryAlbum,
    ) : SearchHit("library/${album.id}", SearchKind.Album, album.title, "${album.artist} · Библиотека")

    class Artist(
        name: String,
    ) : SearchHit("library/artist/$name", SearchKind.Artist, name, "Библиотека")

    class Online(
        val item: SearchTrack,
    ) : SearchHit(
            item.id,
            item.kind,
            item.title,
            listOf(
                item.artist,
                if (item.artistPlaylist) "Плейлист артиста" else "",
                if (item.kind == SearchKind.Track) item.album else item.source,
            ).filter { it.isNotBlank() }
                .joinToString(" · "),
        )
}

internal fun SearchResults.sections(albums: List<LibraryAlbum>): Map<SearchKind, List<SearchHit>> {
    val hits =
        buildList {
            songs.forEachIndexed { index, song -> add(SearchHit.Track(song, index)) }
            val artists = mutableSetOf<String>()
            for (album in albums) {
                if (album.title.contains(query, ignoreCase = true)) add(SearchHit.Album(album))
                for (artist in album.artists) {
                    if (artist.contains(query, ignoreCase = true) && artists.add(artist)) add(SearchHit.Artist(artist))
                }
            }
            // Keep each service's first album and artist visible in collapsed sections.
            val collections = online.filter { it.kind != SearchKind.Track }.groupBy { it.kind to it.source }
            for (index in 0 until (collections.values.maxOfOrNull { it.size } ?: 0)) {
                for (items in collections.values) {
                    items.getOrNull(index)?.let { add(SearchHit.Online(it)) }
                }
            }
            online.filter { it.kind == SearchKind.Track }.forEach { add(SearchHit.Online(it)) }
        }

    fun rank(hit: SearchHit) =
        when {
            hit.title.equals(query, ignoreCase = true) -> 0

            hit is SearchHit.Online &&
                (
                    "${hit.item.artist} ${hit.title}".equals(query, ignoreCase = true) ||
                        "${hit.title} ${hit.item.artist}".equals(query, ignoreCase = true)
                ) -> 0

            hit.title.startsWith(query, ignoreCase = true) -> 1

            hit.title.contains(query, ignoreCase = true) -> 2

            else -> 3
        }

    return hits.sortedWith(compareBy(::rank, { it.kind })).groupBy { it.kind }
}
