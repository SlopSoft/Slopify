package slopsoft.slopify

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SignedIn(
    desktop: Boolean,
    api: SetupApi,
    endpoint: Url,
    account: AccountSession,
    username: String,
    storage: AppStorage,
    downloads: List<DownloadedTrack>,
    onDownloadsChanged: (List<DownloadedTrack>) -> Unit,
    onSessionExpired: () -> Unit,
    busy: Boolean,
    error: String?,
    themeFields: @Composable () -> Unit,
    onInvite: () -> Unit,
    onLogout: () -> Unit,
) {
    val token = account.token
    val scope = rememberCoroutineScope()
    val player = remember { PlayerState() }
    val search = remember { SearchState(scope) }
    val removal = remember { DownloadRemoval(scope, storage) }
    val screenState = rememberSaveableStateHolder()
    var tab by remember { mutableStateOf(AppTab.Library) }
    var album by remember { mutableStateOf<LibraryAlbum?>(null) }
    var showDownloads by remember { mutableStateOf(false) }
    var albums by remember { mutableStateOf<List<LibraryAlbum>?>(null) }
    var libraryError by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var librarySuggestion by remember { mutableStateOf<PlayerTrack?>(null) }
    var saving by remember { mutableStateOf<Long?>(null) }
    var downloadError by remember { mutableStateOf<String?>(null) }

    suspend fun albumCover(release: LibraryAlbum): ByteArray? =
        if (release.hasCover) api.cover(endpoint, token, release.id) else null

    fun albumTrack(release: LibraryAlbum, track: LibraryTrack): PlayerTrack {
        val id = storage.trackId(endpoint, username, track.id)
        return PlayerTrack(
            title = track.title,
            artist = release.artist,
            collection = release.title,
            load = {
                val remote = api.audio(endpoint, token, track.id)
                storage.cached(id, remote) ?: remote
            },
            cover = { albumCover(release) },
            cache = { storage.cache(id, it, api) },
        )
    }

    fun save(release: LibraryAlbum, track: LibraryTrack) {
        if (saving != null) return
        saving = track.id
        downloadError = null
        scope.launch {
            try {
                val id = storage.trackId(endpoint, username, track.id)
                val audio = api.audio(endpoint, token, track.id)
                storage.save(id, release, track, audio, api)
                onDownloadsChanged(storage.downloads())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                onSessionExpired()
            } catch (failure: SetupError) {
                downloadError = failure.message
            } catch (_: Exception) {
                downloadError = "Не удалось сохранить трек на устройстве."
            } finally {
                saving = null
            }
        }
    }

    LaunchedEffect(refresh) {
        libraryError = null
        val loaded = try {
            api.albums(endpoint, token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
            return@LaunchedEffect
        } catch (failure: SetupError) {
            libraryError = failure.message
            return@LaunchedEffect
        } catch (_: Exception) {
            libraryError = "Не удалось загрузить библиотеку."
            return@LaunchedEffect
        }
        albums = loaded
        if (librarySuggestion == null && player.request == null) {
            for (release in loaded.shuffled()) {
                val tracks = try {
                    api.tracks(endpoint, token, release.id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: SessionExpired) {
                    onSessionExpired()
                    break
                } catch (_: Exception) {
                    continue
                }
                val track = tracks.randomOrNull() ?: continue
                librarySuggestion = albumTrack(release, track)
                break
            }
        }
    }

    val localSuggestion = remember(downloads) { downloads.randomOrNull()?.playerTrack() }
    val selectedAlbum = album
    val inLibrary = tab == AppTab.Library
    val back: (() -> Unit)? = when {
        inLibrary && showDownloads -> { { showDownloads = false } }
        inLibrary && selectedAlbum != null -> { { album = null } }
        else -> null
    }
    AppLayout(
        desktop = desktop,
        storage = storage,
        player = player,
        suggestedTrack = librarySuggestion ?: localSuggestion,
        onSessionExpired = onSessionExpired,
        tab = tab,
        onTab = { next ->
            if (next == AppTab.Library && tab == next) {
                album = null
                showDownloads = false
            }
            tab = next
        },
        onBack = back,
    ) {
        ScreenBody(desktop) {
            val screenKey = when {
                inLibrary && showDownloads -> "downloads"
                inLibrary && selectedAlbum != null -> "album-${selectedAlbum.id}"
                else -> tab.name
            }
            screenState.SaveableStateProvider(screenKey) {
                when (tab) {
                    AppTab.Search -> Search(
                        state = search,
                        search = { api.search(endpoint, token, it) },
                        add = { api.importYouTubeTrack(endpoint, token, it).also { refresh++ } },
                        loadCover = { api.searchCover(endpoint, token, it) },
                        selectedPreview = player.request?.track?.previewId,
                        onPlay = { track ->
                            player.play(
                                PlayerTrack(
                                    title = track.title,
                                    artist = track.artist,
                                    collection = track.source,
                                    previewId = track.id,
                                    cover = { api.searchCover(endpoint, token, track.id) },
                                    load = { file ->
                                        storage.loadPreview(checkNotNull(file)) { write ->
                                            api.downloadYouTubeAudio(endpoint, token, track.id, write)
                                        }
                                    },
                                ),
                            )
                        },
                        onOpen = {
                            album = it
                            showDownloads = false
                            tab = AppTab.Library
                        },
                        onSessionExpired = onSessionExpired,
                    )
                    AppTab.Library -> when {
                        showDownloads -> OfflineLibrary(
                            downloads, removal, onDownloadsChanged,
                            onPlay = { player.play(it.playerTrack()) },
                            onRemove = player::removeDownload,
                        )
                        selectedAlbum != null -> AlbumScreen(
                            album = selectedAlbum,
                            loadTracks = { api.tracks(endpoint, token, selectedAlbum.id) },
                            loadCover = { albumCover(selectedAlbum) },
                            isSaved = { track ->
                                val id = storage.trackId(endpoint, username, track.id)
                                downloads.any { it.id == id }
                            },
                            saving = saving,
                            downloadError = downloadError,
                            onSave = { save(selectedAlbum, it) },
                            onPlay = { player.play(albumTrack(selectedAlbum, it)) },
                            onSessionExpired = onSessionExpired,
                        )
                        else -> Library(
                            albums, libraryError,
                            loadCover = ::albumCover,
                            onSessionExpired = onSessionExpired,
                            onRetry = { refresh++ },
                            onAlbum = { album = it },
                            onDownloads = { showDownloads = true },
                        )
                    }
                    AppTab.Settings -> Settings(
                        username, endpoint, busy, error, themeFields,
                        onInvite = onInvite.takeIf { account.isAdmin },
                        onLogout = onLogout,
                    )
                }
            }
        }
    }
}

@Composable
internal fun GuestDownloads(
    desktop: Boolean,
    downloads: List<DownloadedTrack>,
    storage: AppStorage,
    onChange: (List<DownloadedTrack>) -> Unit,
    onBack: () -> Unit,
) {
    val player = remember { PlayerState() }
    val scope = rememberCoroutineScope()
    val removal = remember { DownloadRemoval(scope, storage) }
    val suggestion = remember(downloads) { downloads.randomOrNull()?.playerTrack() }
    AppLayout(desktop, storage, player, suggestion, onBack = onBack) {
        ScreenBody(desktop) {
            OfflineLibrary(
                downloads, removal, onChange,
                onPlay = { player.play(it.playerTrack()) },
                onRemove = player::removeDownload,
            )
        }
    }
}

private fun DownloadedTrack.playerTrack(): PlayerTrack =
    PlayerTrack(track.title, artist, album, load = { audio }, downloadId = id)

@Composable
private fun ScreenBody(desktop: Boolean, content: @Composable () -> Unit) {
    Box(
        Modifier.widthIn(max = 1000.dp).fillMaxSize()
            .padding(horizontal = if (desktop) 28.dp else 16.dp, vertical = 14.dp),
    ) {
        content()
    }
}

@Composable
internal fun ScreenTitle(title: String) {
    Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
}

@Composable
private fun Settings(
    username: String,
    endpoint: Url,
    busy: Boolean,
    error: String?,
    themeFields: @Composable () -> Unit,
    onInvite: (() -> Unit)?,
    onLogout: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ScreenTitle("Настройки")
        Surface(color = colors.surfaceContainerLow, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Учётная запись", style = MaterialTheme.typography.titleMedium)
                Text(username)
                Text(endpoint.toString().removeSuffix("/setup"), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                onInvite?.let { TextButton(onClick = it, enabled = !busy) { Text("Пригласить пользователя") } }
            }
        }
        Surface(color = colors.surfaceContainerLow, shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Цвета интерфейса", style = MaterialTheme.typography.titleMedium)
                themeFields()
            }
        }
        Button(onClick = onLogout, enabled = !busy) { Text("Выйти") }
        error?.let { Text(it, color = colors.error) }
    }
}
