This is a Kotlin Multiplatform project targeting Android, Desktop (JVM), built with the [Kotlin Toolchain](https://kotlin-toolchain.org/dev/).

- [/androidApp](./androidApp) contains the Android application.
- [/desktopApp](./desktopApp) contains the desktop (JVM) application.
- [/shared](./shared) holds the code shared across your applications — Compose UI, business logic, and platform-specific implementations. [src](./shared/src) is for common code; the sibling `src@<platform>` folders (for example `src@android`) hold code compiled only for the platform named in the folder.

The `kotlin` (macOS/Linux) and `kotlin.bat` (Windows) scripts in the project root are self-bootstrapping wrappers for the Kotlin Toolchain: they download the pinned toolchain version on first use, so no separate installation is required. Build the whole project with `./kotlin build`.

### Architecture and checks

[SetupApi](shared/src/SetupApi.kt) owns the HTTP client. Sign-in creates a [SessionApi](shared/src/SessionApi.kt) for one endpoint and token. [AccessState](shared/src/AccessState.kt) manages the lifetime of the session and its background work. [AppStorage](shared/src/AppStorage.kt) connects the session vault, preferences, offline tracks, temporary previews and the shared media cache.

[PlaybackQueue](shared/src/PlaybackQueue.kt) keeps the original list and a permutation of its positions. Turning shuffle off restores the selected occurrence even if a playlist contains the same track twice. [PlayerTracks](shared/src/PlayerTracks.kt) binds an entry to its audio source. [Playback](shared/src/Playback.kt) owns prefetch jobs and decoder slots. Disposing a slot closes its decoder and removes its preview file. [PlaybackTransfer](shared/src/PlaybackTransfer.kt) handles transfer events. [DeviceApi](shared/src/DeviceApi.kt) and [DeviceJson](shared/src/DeviceJson.kt) handle HTTP and JSON.

Run these checks in `client/` with the Android SDK installed. The build and JVM tests run independently of the server.

```sh
ktlint '**/*.{kt,kts}' '!**/build/**' '!**/.kotlin/**'
./kotlin build
JAVA_TOOL_OPTIONS=--enable-native-access=ALL-UNNAMED ./kotlin test -p jvm
```

### Running

Use the run configurations provided by the run widget in your IDE's toolbar. You can also run each module from the command line:

- Android app: `./kotlin run -m androidApp`
- Desktop app: `make` or `./kotlin run -m desktopApp --jvm-args=--enable-native-access=ALL-UNNAMED`

### Release builds

Run `make release` from `client` on Linux to build both applications. Use `make desktop-release` for the executable JAR or `make android-release` for the signed APK. Android signing prompts for the [keystore password](../README.md#релизная-сборка-клиента) and writes `build/Slopify-release.apk`.

Run the desktop JAR with Java 25 using `java --enable-native-access=ALL-UNNAMED -jar build/Slopify-release.jar`. The JAR includes the dependencies for the build host. It requires a separate JVM.

### Connecting to a server

Enter the HTTPS address of your Slopify server. From sign-in, use Back on Android or Esc on Linux to change the server. Local Compose uses `http://127.0.0.1:8067` for production and `http://127.0.0.1:8068` for development. For an Android device connected over ADB, run `adb reverse tcp:8067 tcp:8067` or `adb reverse tcp:8068 tcp:8068` on the server host.

On a fresh server the app asks for a username, password and one-time setup code. Retrieve the code using the command in the [server setup instructions](../server/README.md#регистрация-первого-администратора).

The app checks fields when you leave them, 600 ms after you finish editing a previously checked field, and when you submit. Registration requires a username of 3–32 characters, a password of 16–128 characters and the full 36-character code including hyphens. Only submission contacts the server to verify credentials or a code.

With a saved session, the client opens **Библиотека** directly. You can open **Скачанные** while the account is being restored. The client stores the username with the protected session so startup can finish without a server response. Older sessions need one successful `GET /session` to save the username. On a fresh installation, set up the server first. **Войти без сервера** opens local downloads and appears when the client restores a saved connection or finds downloaded tracks. A check mark at the bottom of the Linux sidebar or the left of the Android navigation bar means device sync is connected. A cross means disconnected. Signed-in clients retry automatically. Signing out or receiving HTTP 401 clears the saved session and keeps the address. Passwords and registration codes are excluded from session storage. Sharing a QR on Android creates a temporary PNG in the app cache.

On Android, the client encrypts the session with an Android Keystore key and keeps it outside backups. Linux requires `libsecret-1.so.0` and an unlocked Secret Service provider such as GNOME Keyring or KWallet for automatic sign-in. Slopify uses libsecret directly through JNA. If secure storage is unavailable, you can still sign in manually.

After signing in, select an artist in **Библиотека** to see their albums, newest first. Featured artists also appear in the library. On their guest releases, **Скачать всё** saves only tracks they appear on. Artists appear with a profile photo or the cover of their newest available release. Select **Библиотека** again to refresh photos fetched in the background. Open an album and select a track to play it. The mini-player stays available across tabs. Tap or drag its slider to seek while playing or paused. Select the track name or swipe up on the artwork to expand the player. Below the playback controls, rate a track on the left or open lyrics and devices on the right. On narrow screens these buttons stay at the bottom, including while reading lyrics. Press Esc on desktop to collapse the player. The stripes and thin circular outline of the header logo follow the accent color set in **Настройки → Цвета интерфейса**. Select the track title to open its album or the artist name to browse their albums. For downloaded tracks these links show saved music on the device. The [server library instructions](../server/README.md#локальная-библиотека) show how to add a local test album.

In **Настройки → Текст песен**, adjust the lyrics font size from 70% to 150% and toggle **По центру**. Both Android and Linux Desktop default to centered lyrics at 100% of the original size for each layout. Preferences are saved on the device.

After signing in, open **Настройки → Цвета интерфейса**. Select **Цвет фона** or **Акцентный цвет** to open the color wheel. Drag around the wheel to change hue or toward the center to reduce saturation. Adjust **Яркость** and select **Выбрать**. You can also edit **HEX** in the same dialog. Enter six hexadecimal digits with an optional leading `#` to update the marker and brightness, then select **Выбрать**. **Выбрать** applies and saves the selected color immediately. **Отмена** discards the change. **По умолчанию** immediately restores both original colors.

Saving an accent color updates the running window icon on Linux to the exact color. On Android, Slopify picks the closest of 14 icons by RGB distance and uses it for the launcher, the system splash screen when opened from the launcher, and the recent apps list. Some launchers cache icons or apply system colors when themed icons are enabled. If a pinned shortcut disappears after a color change, add it again from the app drawer.

In **Поиск**, enter a track, album or artist and press Enter or the search button. The client searches the library, YouTube Music and Yandex Music together. The library returns up to 100 matching tracks. Tracks, albums and artists appear in one list with the closest matches first. Select **Показать все** to expand a section. Select a library track to play the matching songs or use the library icon beside it to open the album. In **Скачанные**, you can search saved tracks offline.

Open an album or artist from YouTube Music or Yandex Music to browse tracks. If an album is missing from the regional YouTube Music results, **Плейлист артиста** marks a matching playlist on the artist’s page. Select **Скачать треки** to import its tracks. Recordings and metadata may differ from the album. Slopify loads YouTube Music album covers and artist photos through the server proxy. When both services match a track, the client tries Yandex Music first and switches to YouTube Music if the full recording is unavailable. The client loads Yandex cover images directly from Yandex without sending the Slopify token. Use the play button over the thumbnail to listen directly from the search results. Select the download icon on the right to import the track into the shared library. A circular progress indicator replaces the download icon while the import runs. Inside an album, select **Скачать альбом** to import all available tracks. The client retries a failed audio fetch once. If the server is busy, it retries after 1, 2, 4 and 8 seconds. A failed recording does not interrupt the rest of the album. Use **Скачать оставшиеся** to retry missing tracks. Online imports and offline saves share two download slots. The next track starts as soon as either slot becomes free. YouTube Music search requires a proxy configured on the server. [Proxy setup](../server/README.md#поиск-и-загрузка-с-youtube-music)

### Editing the shared library

As an administrator, open **Библиотека**, choose an artist and album, then select **Изменить альбом и треки**. Enter each artist on a separate line. Edit track titles, use **Выше** and **Ниже** to swap track positions, or choose **Сменить обложку** for a JPEG, PNG or WebP up to 5 MiB. **Сохранить** applies the changes to the server.

**Убрать** marks a track for deletion when saving. **Удалить альбом** requests deletion of the entire release. Confirmation permanently removes the selected server files and their playlist entries for everyone. **Отмена** discards the draft. Existing offline copies remain on the device. Download them again to refresh their tags.

### Crossfade

Use **Настройки → Плавный переход между треками** on the playback device to choose 0–10 seconds. The default is 1 second. Set the slider to 0 to disable crossfade. The setting is saved locally and also applies offline.

The player starts preparing the next track five seconds before the crossfade. With crossfade off, preparation starts five seconds before the current track ends and playback waits until it finishes. Short tracks overlap for at most half their duration. If the next track loads late, the overlap is shortened or skipped. Manual track changes are immediate.

### Remote playback controls

Sign in to the same account on both devices. Start playback on the laptop, then open the app on the phone. The mini-player shows the active device, track and position. Expand the player and tap the monitor and phone icon or the active device name to switch control. You can also use **Настройки → Управление плеером → Устройства** to select a player or rename this device.

To move playback, open **Устройства → Перенести воспроизведение** and select the destination. Select **На это устройство** to bring a remote track here. The destination prepares the track before the original player stops. It keeps the position, pause state, queue order, shuffle and repeat. Update both apps and the server first.

Under **Управлять без переноса**, pause, resume, seek, skip, shuffle and repeat affect the selected device. Audio and the queue stay there. Select **Это устройство** to return to local controls. Starting a new track from the library or search plays it locally. Keep both apps connected to the same API instance.

### Quick sign-in

On a signed-in device, open **Настройки → Быстрый вход**. On the other device, choose **Сканировать QR** in Slopify on Android or paste the QR image on Linux. This opens a separate session for the same account immediately. The address on the first device must also work on the second device. Update the server and both clients first.

Keep the QR private and scan only your own code. It works once for up to 60 seconds. The dialog closes automatically when the server confirms the code is no longer active, usually within a second of sign-in. Closing it manually requests revocation. A new code from the same session replaces the previous one. Quick sign-in accepts images only and cannot be triggered by an external link. Use **Пригласить пользователя** to create a different account.

### Invitations and offline listening

As an administrator, select **Настройки → Пригласить пользователя**. The QR contains the current server address and a single-use code valid for 24 hours. Connect using an address reachable from the recipient’s device before creating the invitation. A loopback address points to the recipient’s own device. Use **Поделиться** on Android to share a PNG, **Копировать QR** on Linux to copy the image, or **Копировать ссылку** on either platform. Share privately. Other apps can register the same custom URI scheme.

Open a `slopify://invite?server=…&code=…` link or use the connection or sign-in screen.

- On Android, choose **Сканировать QR** for the camera or **Из галереи** in the scanner for a saved image. The gallery works without camera access. Paste a copied invitation link into **Адрес сервера** on the connection screen.
- On Linux, use **Вставить QR** for images or Ctrl+V for an image or invitation link. To register the link handler, run `make install-desktop` from `client` with Java 25 and xdg-utils. This builds and installs the JAR and desktop entry under `$XDG_DATA_HOME` (default `~/.local/share`) and sets the per-user handler. Rerun after upgrades.
- For manual entry, connect to the server and choose **Регистрация по приглашению**. Enter the code from the administrator.

Check the server displayed on the registration form before choosing a username and password. To return to sign-in and choose another invitation or server, use Back on Android or Esc on Linux. Registration signs you in automatically. Opening an invitation while signed in does not replace your session.

Select the download arrow beside a track to keep it on the device. On an artist’s page, select **Скачать всё** to save all their tracks from the library. If interrupted, select it again to skip tracks already saved. Open **Скачанные** in **Библиотека** or choose **Войти без сервера** on the connection screen to play or remove saved audio without connecting to a server. Android and Linux Desktop start playback while buffering the full current library track, then the next and previous tracks in queue order. Shuffle and repeat affect which tracks are buffered. Linux may also keep a temporary playback file while streaming. Tracks and album covers share a 1 GiB cache by default. The previous audio limit carries over on upgrade. Choose between 128 MiB and 8 GiB under **Настройки → Кеш → Общий лимит кеша**. When space runs out, the oldest files are removed across both categories. Covers are refreshed on the next access after seven days. Open **Настройки → Кеш** to see usage by category and clear the cache. Saved tracks are kept.

### Playlists and playback

Connect Yandex Music or YouTube Music in **Настройки**. YouTube Music requires [server-side Google OAuth setup](../server/README.md#импорт-плейлистов). If the server needs configuration, the YouTube Music card explains what is missing. After setup, select **Проверить снова**.

- With a **Desktop app** client, choose **Подключить YouTube Music** on Linux and approve access in the browser on that computer. Keep settings open until Slopify confirms the connection. Android users can then select **Проверить снова** under the same Slopify account.
- With a **Web application** client, select **Подключить YouTube Music → Открыть Google**, grant read access and enter the eight-digit code from Slopify in the same app within ten minutes.

Use **Библиотека → Плейлисты → Импортировать плейлист** to select one of your playlists, including private ones. In **Яндекс Музыка**, choose **Мне нравится** at the top to import liked tracks as a separate playlist. This leaves Slopify ratings unchanged. The app creates a private copy and adds the audio to the shared library. Keep the app running. You can switch tabs, check progress or stop the import from the playlists screen. Completed entries remain in order. The result counts skipped duplicates and unavailable or failed tracks. Starting again creates a separate copy.

Choose **⋯ → Закрепить** beside a playlist or in its header to pin it, including **Мне нравится**. Pinned playlists appear first in **Библиотека → Плейлисты** and in the desktop sidebar. Select a sidebar entry to open it. Use **⋯ → Вверх** or **Вниз** to reorder pins and **Открепить** to remove a shortcut. Each device stores the order separately for each account and server.

Open **Библиотека → Плейлисты** to create a private playlist. In an album or playlist, select **+** beside a track to add it to a playlist. Use the **…** menu in the playlist header to manage the playlist. The owner can rename or delete the playlist and grant edit access immediately by entering an existing username under **Пригласить**. Members can use the **…** menu beside a track to remove or reorder it. Select **Обновить** to see changes by other users.

Select a track to play from that point in the album, playlist or downloaded tracks. Expand the player to skip tracks, shuffle or repeat one track or the queue. After sign-in, the mini-player shows the first track of **Волна** without starting playback. Press Play or **Волна** to start the same repeating queue of up to 100 library tracks. Tap it again for a new selection.

Use the download arrow in the playlist or album header to save individual tracks under **Скачанные**. Later playlist edits do not change saved files.

### Linux Desktop playback

During playback, Slopify asks the desktop to keep the display awake and prevent automatic suspend. The request stays active while a playing track buffers. Pausing, ending playback or closing the player releases it. This uses GIO and the session D-Bus portal `org.freedesktop.portal.Inhibit` with both suspend (4) and idle (8) flags. If the portal is unavailable or rejects the request, playback continues under the usual system power settings.

Install GStreamer 1.x with the base playback plugins, the `souphttpsrc` HTTP source, an MP3 decoder such as `mpg123audiodec`, and an audio output plugin for your system. On Debian-based distributions these are available in `gstreamer1.0-plugins-base`, `gstreamer1.0-plugins-good`, and an audio output package such as `gstreamer1.0-pulseaudio`.

Use `gst-inspect-1.0 playbin souphttpsrc mpg123audiodec` to check the plugins if the desktop client cannot play a track.

---

Learn more about [Kotlin Multiplatform](https://www.jetbrains.com/help/kotlin-multiplatform-dev/get-started.html), [Kotlin Toolchain](https://kotlin-toolchain.org/dev/), [Compose Multiplatform](https://kotlinlang.org/compose-multiplatform/).
