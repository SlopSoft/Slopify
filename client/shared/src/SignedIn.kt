package slopsoft.slopify

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.ic_back
import kotlin.math.roundToInt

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
    onQuickLogin: () -> Unit,
    onInvite: () -> Unit,
    onLogout: () -> Unit,
) {
    val token = account.token
    val scope = rememberCoroutineScope()
    val ratings =
        remember(endpoint, token) {
            val remote = api.ratings(endpoint, token)
            Ratings(scope, remote::ratings, remote::rate, onSessionExpired)
        }
    RatingError(ratings)
    val trackDownloads = remember { TrackDownloads() }
    val search = remember { SearchState(scope, trackDownloads) }
    val thumbnails = remember(endpoint, username, storage.coverGeneration) { AlbumThumbnails() }
    val removal = remember { DownloadRemoval(scope, storage) }
    val screenState = rememberSaveableStateHolder()
    var tab by remember { mutableStateOf(AppTab.Library) }
    var artist by remember { mutableStateOf<String?>(null) }
    var downloadPage by remember { mutableStateOf<DownloadPage?>(null) }
    var album by remember { mutableStateOf<LibraryAlbum?>(null) }
    var playlists by remember { mutableStateOf(false) }
    var selectedList by remember { mutableStateOf<Long?>(null) }
    var adding by remember { mutableStateOf<LibraryTrack?>(null) }
    var waveLoading by remember { mutableStateOf(false) }
    var waveError by remember { mutableStateOf<String?>(null) }
    var showDownloads by remember { mutableStateOf(false) }
    var albums by remember { mutableStateOf<List<LibraryAlbum>?>(null) }
    var libraryError by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var photoRefresh by remember { mutableStateOf(0) }
    val playlistImport =
        remember(endpoint, token) {
            PlaylistImport(scope, api, endpoint, token, trackDownloads, onSessionExpired) { refresh++ }
        }
    var waveUnavailable by remember { mutableStateOf(false) }
    var savedArtists by remember(refresh) { mutableStateOf(emptySet<String>()) }
    val saving = remember { mutableStateListOf<SavingTrack>() }
    val reloadDownloads = remember { Mutex() }
    var downloadError by remember { mutableStateOf<String?>(null) }
    val savedIds = remember(downloads) { downloads.mapTo(mutableSetOf()) { it.id } }

    fun isSaved(track: LibraryTrack) = storage.trackId(endpoint, username, track.id) in savedIds

    fun belongsToAccount(download: DownloadedTrack) = storage.trackId(endpoint, username, download.track.id) == download.id

    fun finishAdding() {
        adding = null
        if (selectedList == null) playlists = false
    }

    suspend fun albumCover(release: LibraryAlbum): ByteArray? {
        if (!release.hasCover) return null
        return storage.albumCover(endpoint, username, release.id, release.revision) { api.cover(endpoint, token, release.id) }
    }

    val artistImages =
        remember(albums, endpoint, token, thumbnails) {
            ArtistImages(albums.orEmpty(), { api.artistPhoto(endpoint, token, it) }, ::albumCover)
        }

    fun albumTrack(
        release: LibraryAlbum,
        track: LibraryTrack,
    ): PlayerTrack {
        val id = storage.trackId(endpoint, username, track.id)
        return PlayerTrack(
            title = track.title,
            artist = track.credit(release.artist),
            artists = track.artists.ifEmpty { release.artists },
            collection = release.title,
            album = release,
            libraryId = track.id,
            cacheId = id,
            load = { _, _ -> api.audio(endpoint, token, track.id) },
            cover = { albumCover(release) },
            cache = { storage.cache(id, it, api) },
        )
    }

    fun previewTrack(track: SearchTrack): PlayerTrack =
        PlayerTrack(
            title = track.title,
            artist = track.artist,
            collection = track.source,
            previewId = track.id,
            fallbackId = track.fallback,
            cover = { api.searchCover(endpoint, token, track) },
            load = { file, progress ->
                storage.loadPreview(checkNotNull(file)) { write ->
                    api.downloadSearchAudio(endpoint, token, track, progress, write)
                }
            },
        )

    val devices =
        remember(endpoint, token) {
            Devices(
                api,
                endpoint,
                token,
                storage.deviceFile(endpoint, username),
                if (desktop) "Компьютер" else "Телефон",
                scope,
                onSessionExpired,
                libraryTrack = { albumTrack(it.album, it.track) },
                previewTrack = ::previewTrack,
            )
        }
    val pins = remember(endpoint, username) { PlaylistPins(storage.playlistPinsFile(endpoint, username), scope) }
    LaunchedEffect(pins) { pins.load() }
    LaunchedEffect(pins.ready, devices.connected) {
        if (pins.ready && devices.connected && pins.entries.any { it.id != LIKED }) {
            try {
                pins.reconcile(api.playlists(endpoint, token))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                onSessionExpired()
            } catch (_: Exception) {
                // Keep the cached names until the next successful playlist refresh.
            }
        }
    }
    pins.error?.let { message ->
        AlertDialog(
            onDismissRequest = { pins.error = null },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { pins.error = null }) { Text("Закрыть") } },
        )
    }

    val player = remember(devices) { PlayerState { devices.select(null) } }

    LaunchedEffect(devices.connected) {
        if (devices.connected) {
            ratings.runAction { ratings.refresh() }
            if (libraryError != null || waveUnavailable) refresh++
        }
    }

    LaunchedEffect(player, ratings) {
        snapshotFlow { player.waveDislikes(ratings::get) }.collect(player::excludeFromWave)
    }

    fun playSongs(
        songs: List<Song>,
        index: Int,
    ) {
        player.start(songs.map { albumTrack(it.album, it.track) }, index)
    }

    suspend fun loadWave(expandPlayer: (() -> Unit)? = null) {
        val previous = player.request
        waveLoading = true
        waveError = null
        waveUnavailable = false
        try {
            val tracks = api.songs(endpoint, token).map { albumTrack(it.album, it.track) }
            if (player.request !== previous) return
            if (expandPlayer == null) {
                player.prepareWave(tracks)
            } else if (tracks.isEmpty()) {
                waveError = "Нет треков для «Волны». Добавьте музыку или снимите дизлайки."
            } else {
                player.start(tracks, wave = true)
                expandPlayer()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (_: Exception) {
            waveUnavailable = true
            if (expandPlayer != null) waveError = "Не удалось запустить Волну."
        } finally {
            waveLoading = false
        }
    }

    LaunchedEffect(refresh, player.request == null) {
        if (player.request == null) loadWave()
    }

    fun wave(expandPlayer: () -> Unit) {
        val suggestion = player.waveSuggestion
        if (suggestion != null) {
            player.play(suggestion)
            expandPlayer()
        } else {
            scope.launch { loadWave(expandPlayer) }
        }
    }

    fun closePlaylists() {
        playlists = false
        selectedList = null
        adding = null
    }

    fun openLibrary(
        release: LibraryAlbum? = null,
        selectedArtist: String? = null,
        page: DownloadPage? = null,
    ) {
        closePlaylists()
        album = release
        artist = selectedArtist
        downloadPage = page
        showDownloads = page != null
        tab = AppTab.Library
    }

    fun save(
        songs: Flow<Song>,
        downloadArtist: String? = null,
    ) {
        downloadError = null
        scope.launch {
            try {
                try {
                    trackDownloads.collect(songs) { (release, track) ->
                        val id = storage.trackId(endpoint, username, track.id)
                        if (id in savedIds || saving.any { it.id == track.id }) return@collect
                        val current = SavingTrack(track.id, downloadArtist)
                        saving.add(current)
                        try {
                            val audio = api.audio(endpoint, token, track.id)
                            storage.save(id, release, track, audio, api, current.progress)
                            try {
                                storage.lyrics(id) { api.lyrics(endpoint, token, track.id) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (expired: SessionExpired) {
                                throw expired
                            } catch (_: Exception) {
                                // Keep the downloaded audio. Opening the lyrics can retry later.
                            }
                        } finally {
                            saving.remove(current)
                        }
                    }
                } finally {
                    reloadDownloads.withLock { onDownloadsChanged(storage.downloads()) }
                }
                if (downloadArtist != null) savedArtists += downloadArtist
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                onSessionExpired()
            } catch (failure: SetupError) {
                downloadError = failure.message
            } catch (_: Exception) {
                downloadError = "Не удалось сохранить трек на устройстве."
            }
        }
    }

    LaunchedEffect(refresh, photoRefresh) {
        libraryError = null
        val loaded =
            try {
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
    }

    val localSuggestion = remember(downloads) { downloads.randomOrNull()?.playerTrack(::belongsToAccount) }
    val selectedAlbum = album
    val inLibrary = tab == AppTab.Library
    val back: (() -> Unit)? =
        when {
            tab == AppTab.Search && search.collection != null -> {
                search::closeCollection
            }

            inLibrary && adding != null -> {
                ::finishAdding
            }

            inLibrary && selectedList != null -> {
                { selectedList = null }
            }

            inLibrary && playlists -> {
                ::closePlaylists
            }

            inLibrary && downloadPage != null -> {
                { downloadPage = null }
            }

            inLibrary && showDownloads -> {
                { showDownloads = false }
            }

            inLibrary && selectedAlbum != null -> {
                { album = null }
            }

            inLibrary && artist != null -> {
                { artist = null }
            }

            else -> {
                null
            }
        }
    AppLayout(
        desktop = desktop,
        storage = storage,
        player = player,
        devices = devices,
        ratings = ratings,
        loadLyrics = { track ->
            val id = track.libraryId
            if (id != null) {
                storage.lyrics(storage.trackId(endpoint, username, id)) { api.lyrics(endpoint, token, id) }
            } else {
                track.downloadId?.let { storage.lyrics(it) }
            }
        },
        suggestedTrack = player.waveSuggestion ?: localSuggestion.takeIf { waveUnavailable },
        onSessionExpired = onSessionExpired,
        tab = tab,
        onTab = { next ->
            if (next == AppTab.Library && artistImages.hasMissingPhotos) photoRefresh++
            if (next == AppTab.Library && tab == next) {
                openLibrary()
            }
            tab = next
        },
        desktopPlaylists = {
            PinnedPlaylists(pins, selectedList.takeIf { inLibrary && adding == null }) { id ->
                openLibrary()
                playlists = true
                selectedList = id
            }
        },
        onBack = back,
        onOpen = { track, destination ->
            when {
                track.downloadId != null -> openLibrary(page = track.downloadPage(destination))
                destination is PlayerDestination.Artist -> openLibrary(selectedArtist = destination.name)
                else -> openLibrary(release = track.album)
            }
        },
    ) { expandPlayer ->
        ScreenBody(desktop, back) {
            val screenKey =
                when {
                    inLibrary && adding != null -> "add-to-playlist"
                    inLibrary && playlists -> "playlists-$selectedList"
                    inLibrary && downloadPage != null -> "download-$downloadPage"
                    inLibrary && showDownloads -> "downloads"
                    inLibrary && selectedAlbum != null -> "album-${selectedAlbum.id}"
                    inLibrary && artist != null -> "artist-$artist"
                    else -> tab.name
                }
            screenState.SaveableStateProvider(screenKey) {
                when (tab) {
                    AppTab.Search -> {
                        Search(
                            ratings = ratings,
                            state = search,
                            albums = albums.orEmpty(),
                            albumCover = ::albumCover,
                            artistImages = artistImages,
                            onArtist = { openLibrary(selectedArtist = it) },
                            searchLibrary = { api.searchLibrary(endpoint, token, it) },
                            playSongs = { songs, index -> playSongs(songs, index) },
                            search = { query, collection -> api.search(endpoint, token, query, collection) },
                            add = { selection ->
                                val before = search.added.size
                                try {
                                    search.importTracks(selection) { track ->
                                        api.importTrack(endpoint, token, track) { search.progress[track.id] = it }
                                    }
                                } finally {
                                    if (search.added.size > before) refresh++
                                }
                            },
                            loadCover = { api.searchCover(endpoint, token, it) },
                            selectedPreview = player.request?.track?.previewId,
                            onPlay = { track ->
                                player.play(previewTrack(track))
                            },
                            onOpen = { openLibrary(release = it) },
                            onSessionExpired = onSessionExpired,
                        )
                    }

                    AppTab.Library -> {
                        when {
                            playlists -> {
                                Playlists(
                                    api,
                                    endpoint,
                                    token,
                                    username,
                                    selected = selectedList.takeIf { adding == null },
                                    adding = adding,
                                    ratings = ratings,
                                    pins = pins,
                                    importer = playlistImport,
                                    onSelect = { selectedList = it },
                                    onAdded = ::finishAdding,
                                    onAdd = { adding = it },
                                    loadCover = ::albumCover,
                                    isSaved = ::isSaved,
                                    onPlay = { songs, index -> playSongs(songs, index) },
                                    onSave = { save(it.asFlow()) },
                                    saving = saving,
                                    downloadError = downloadError,
                                    onSessionExpired = onSessionExpired,
                                )
                            }

                            showDownloads -> {
                                OfflineLibrary(
                                    downloads,
                                    downloadPage,
                                    removal,
                                    {
                                        savedArtists = emptySet()
                                        onDownloadsChanged(it)
                                    },
                                    onPlay = { tracks, index -> player.start(tracks.map { it.playerTrack(::belongsToAccount) }, index) },
                                    onRemove = player::removeDownload,
                                )
                            }

                            selectedAlbum != null -> {
                                AlbumScreen(
                                    ratings = ratings,
                                    album = selectedAlbum,
                                    editAlbum =
                                        if (account.isAdmin) {
                                            { edit ->
                                                api.editAlbum(endpoint, token, selectedAlbum, edit)
                                                player.prepareWave(emptyList())
                                                albums = null
                                                openLibrary()
                                                refresh++
                                            }
                                        } else {
                                            null
                                        },
                                    onArtist = { openLibrary(selectedArtist = it) },
                                    loadTracks = { api.tracks(endpoint, token, selectedAlbum.id) },
                                    loadCover = { albumCover(selectedAlbum) },
                                    isSaved = ::isSaved,
                                    saving = saving,
                                    downloadError = downloadError,
                                    onSave = { save(it.asFlow()) },
                                    onAdd = {
                                        adding = it
                                        playlists = true
                                    },
                                    onPlay = { tracks, index -> player.start(tracks.map { albumTrack(selectedAlbum, it) }, index) },
                                    onSessionExpired = onSessionExpired,
                                )
                            }

                            else -> {
                                Library(
                                    albums,
                                    artist,
                                    libraryError,
                                    thumbnails,
                                    artistImages,
                                    loadCover = ::albumCover,
                                    onSessionExpired = onSessionExpired,
                                    onRetry = { refresh++ },
                                    onArtist = { openLibrary(selectedArtist = it) },
                                    onAlbum = { album = it },
                                    onPlaylists = { playlists = true },
                                    onWave = { wave(expandPlayer) },
                                    waveLoading = waveLoading,
                                    waveError = waveError,
                                    onDownloads = { showDownloads = true },
                                    saving = saving,
                                    artistSaved = artist in savedArtists,
                                    downloadError = downloadError,
                                    onSaveArtist = { name, releases ->
                                        save(releases.artistSongs(name) { api.tracks(endpoint, token, it) }, name)
                                    },
                                )
                            }
                        }
                    }

                    AppTab.Settings -> {
                        Settings(
                            storage,
                            devices,
                            username,
                            endpoint,
                            busy,
                            error,
                            themeFields,
                            musicLogin = {
                                key(endpoint, token) {
                                    MusicLogin({ api.musicLogin(endpoint, token, it) }, onSessionExpired)
                                    MusicLogin({ api.musicLogin(endpoint, token, it, google = true) }, onSessionExpired, google = true)
                                }
                            },
                            onQuickLogin = onQuickLogin,
                            onInvite = onInvite.takeIf { account.isAdmin },
                            onLogout = onLogout,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun RestoringLibrary(
    desktop: Boolean,
    storage: AppStorage,
    onDownloads: () -> Unit,
) {
    AppLayout(
        desktop,
        storage,
        player = remember { PlayerState() },
        suggestedTrack = null,
        tab = AppTab.Library,
        onOpen = { _, _ -> },
    ) {
        ScreenBody(desktop, null) {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LibraryHeader(onDownloads)
                CircularProgressIndicator()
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
    var page by remember { mutableStateOf<DownloadPage?>(null) }
    val back: () -> Unit = { if (page == null) onBack() else page = null }
    AppLayout(
        desktop,
        storage,
        player,
        suggestion,
        onBack = back,
        onOpen = { track, destination -> page = track.downloadPage(destination) },
    ) {
        ScreenBody(desktop, back) {
            OfflineLibrary(
                downloads,
                page,
                removal,
                onChange,
                onPlay = { tracks, index -> player.start(tracks.map { it.playerTrack() }, index) },
                onRemove = player::removeDownload,
            )
        }
    }
}

private fun DownloadedTrack.playerTrack(inAccount: (DownloadedTrack) -> Boolean = { false }): PlayerTrack =
    PlayerTrack(
        track.title,
        track.credit(artist),
        album,
        artists = track.artists.ifEmpty { listOf(artist) },
        albumArtist = artist,
        load = { _, _ -> audio },
        libraryId = track.id.takeIf { inAccount(this) },
        downloadId = id,
        downloadedAlbumId = albumId,
    )

@Composable
private fun ScreenBody(
    desktop: Boolean,
    onBack: (() -> Unit)?,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier
            .widthIn(max = 1000.dp)
            .fillMaxSize()
            .padding(horizontal = if (desktop) 28.dp else 16.dp, vertical = if (desktop) 28.dp else 12.dp),
    ) {
        if (onBack != null) {
            TextButton(onClick = onBack) {
                Icon(painterResource(Res.drawable.ic_back), contentDescription = null)
                Text("Назад", modifier = Modifier.padding(start = 4.dp))
            }
        }
        content()
    }
}

@Composable
internal fun ScreenTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.headlineMedium,
        letterSpacing = (-0.8).sp,
        fontWeight = FontWeight.ExtraBold,
    )
}

@Composable
private fun Settings(
    storage: AppStorage,
    devices: Devices,
    username: String,
    endpoint: Url,
    busy: Boolean,
    error: String?,
    themeFields: @Composable () -> Unit,
    musicLogin: @Composable () -> Unit,
    onQuickLogin: () -> Unit,
    onInvite: (() -> Unit)?,
    onLogout: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ScreenTitle("Настройки")
        Column(Modifier.fillMaxWidth().musicPanel().padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Учётная запись", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            Text(username, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                serverLabel(endpoint.toString().removeSuffix("/setup")),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onQuickLogin, enabled = !busy) { Text("Быстрый вход") }
            onInvite?.let { TextButton(onClick = it, enabled = !busy) { Text("Пригласить пользователя") } }
        }
        Column(Modifier.fillMaxWidth().musicPanel().padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Управление плеером", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(devices.remote?.name ?: devices.name)
            TextButton(onClick = { devices.dialog = true }) { Text("Устройства") }
        }
        CrossfadeSettings(storage)
        LyricsSettings(storage)
        musicLogin()
        CacheSettings(storage)
        Surface(
            color = colors.surfaceContainerLow,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Цвета интерфейса", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                themeFields()
            }
        }
        TextButton(onClick = onLogout, enabled = !busy) { Text("Выйти", color = if (busy) colors.onSurfaceVariant else colors.error) }
        error?.let { Text(it, color = colors.error) }
    }
}

private fun cacheSizeLabel(bytes: Long): String {
    if (bytes < 1024) return "$bytes Б"
    if (bytes < 1024 * 1024) return "${bytes / 1024} КиБ"
    val mib = 1024L * 1024
    val gib = 1024 * mib
    val unit = if (bytes >= gib) gib else mib
    val label = if (unit == gib) "ГиБ" else "МиБ"
    val tenths = bytes * 10 / unit
    return if (tenths % 10 == 0L) "${tenths / 10} $label" else "${tenths / 10},${tenths % 10} $label"
}

@Composable
private fun CrossfadeSettings(storage: AppStorage) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val slider =
        remember(storage.crossfadeSeconds) {
            SliderState(
                value = storage.crossfadeSeconds.toFloat(),
                steps = MAX_CROSSFADE_SECONDS - 1,
                trackRange = 0f..MAX_CROSSFADE_SECONDS.toFloat(),
            )
        }
    val label = "Плавный переход между треками"
    Column(Modifier.fillMaxWidth().musicPanel().padding(20.dp)) {
        Text(label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        val seconds = slider.value.roundToInt()
        Text(if (seconds == 0) "Выкл." else "$seconds с")
        Slider(
            state = slider,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            enabled = !saving,
            onValueChange = { slider.value = it },
            onValueChangeFinished = {
                scope.launch {
                    saving = true
                    failed = false
                    try {
                        storage.saveCrossfade(slider.value.roundToInt())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        slider.value = storage.crossfadeSeconds.toFloat()
                        failed = true
                    } finally {
                        saving = false
                    }
                }
            },
        )
        if (failed) Text("Не удалось сохранить настройку.", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun LyricsSettings(storage: AppStorage) {
    val preferences = storage.lyricsPreferences
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val slider =
        remember(preferences.fontPercent) {
            SliderState(
                value = preferences.fontPercent.toFloat(),
                steps = (lyricsFontRange.last - lyricsFontRange.first) / 10 - 1,
                trackRange = lyricsFontRange.first.toFloat()..lyricsFontRange.last.toFloat(),
            )
        }

    fun save(updated: LyricsPreferences) {
        scope.launch {
            saving = true
            failed = false
            try {
                storage.saveLyricsPreferences(updated)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                slider.value = preferences.fontPercent.toFloat()
                failed = true
            } finally {
                saving = false
            }
        }
    }

    Column(Modifier.fillMaxWidth().musicPanel().padding(20.dp)) {
        Text("Текст песен", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text("Размер шрифта · ${slider.value.roundToInt()} %")
        Slider(
            state = slider,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Размер шрифта текста песен" },
            enabled = !saving,
            onValueChange = { slider.value = it },
            onValueChangeFinished = { save(preferences.copy(fontPercent = slider.value.roundToInt())) },
        )
        Row(
            Modifier.fillMaxWidth().toggleable(preferences.centered, enabled = !saving, role = Role.Switch) {
                save(preferences.copy(centered = it))
            },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("По центру", Modifier.weight(1f))
            Switch(checked = preferences.centered, onCheckedChange = null, enabled = !saving)
        }
        if (failed) Text("Не удалось сохранить настройку.", color = MaterialTheme.colorScheme.error)
    }
}

@Composable
private fun CacheSettings(storage: AppStorage) {
    val size by storage.cacheSize.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var clearing by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var limitFailed by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surfaceContainerLow,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Кеш", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            val usage = size
            if (usage == null) {
                Text("Подсчёт размера…")
            } else {
                Text("Занято ${cacheSizeLabel(usage.total)}")
                Text(
                    "Аудио — ${cacheSizeLabel(usage.audio)} · Обложки — ${cacheSizeLabel(usage.covers)}",
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Box {
                TextButton(onClick = { selecting = true }, enabled = !clearing && !saving) {
                    Text("Общий лимит кеша · ${cacheSizeLabel(storage.cacheLimit)}")
                }
                DropdownMenu(expanded = selecting, onDismissRequest = { selecting = false }) {
                    cacheLimits.forEach { limit ->
                        DropdownMenuItem(
                            text = { Text(cacheSizeLabel(limit)) },
                            onClick = {
                                selecting = false
                                saving = true
                                limitFailed = false
                                scope.launch {
                                    try {
                                        storage.saveCacheLimit(limit)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        limitFailed = true
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                        )
                    }
                }
            }
            if (limitFailed) Text("Не удалось применить лимит кеша.", color = colors.error)
            Text(
                "Треки и обложки делят один лимит. Скачанные треки хранятся отдельно.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(
                enabled = !clearing && !saving && (usage?.total ?: 0L) > 0L,
                onClick = {
                    clearing = true
                    failed = false
                    scope.launch {
                        try {
                            storage.clearCache()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            clearing = false
                        }
                    }
                },
            ) {
                Text(if (clearing) "Очистка…" else "Очистить кеш")
            }
            if (failed) Text("Не удалось полностью очистить кеш.", color = colors.error)
        }
    }
}
