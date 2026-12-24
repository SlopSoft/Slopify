package slopsoft.slopify

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContentPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.reload.DevelopmentEntryPoint
import kotlin.time.TimeSource

internal fun serverLabel(address: String) = "Сервер: $address"

private enum class SetupStep { Restore, Connect, Register, Invited, Created, Configured, SignedIn }

@Composable
@DevelopmentEntryPoint
fun App(
    desktop: Boolean = false,
    invitations: Flow<String> = emptyFlow(),
    onAccentChanged: (Int) -> Unit = {},
    backHandler: @Composable (Boolean, () -> Unit) -> Unit = { _, _ -> },
) {
    val api = remember { SetupApi() }
    val storage = rememberAppStorage()
    DisposableEffect(api) { onDispose { api.close() } }
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(SetupStep.Restore) }
    var address by remember { mutableStateOf("") }
    var endpoint by remember { mutableStateOf<Url?>(null) }
    var session by remember { mutableStateOf<AccountSession?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var registrationMessage by remember { mutableStateOf<String?>(null) }
    var quickLogin by remember { mutableStateOf<QuickLogin?>(null) }
    var outgoing by remember { mutableStateOf<Invitation?>(null) }
    var incoming by remember { mutableStateOf<Invitation?>(null) }
    var offline by remember { mutableStateOf(false) }
    var restoredConnection by remember { mutableStateOf(false) }
    var downloads by remember { mutableStateOf(emptyList<DownloadedTrack>()) }
    var colors by remember { mutableStateOf(ThemeColors()) }
    var savingTheme by remember { mutableStateOf(false) }
    var themeSaveError by remember { mutableStateOf(false) }

    fun saveTheme(updated: ThemeColors) {
        if (savingTheme || updated == colors) return
        val accentChanged = updated.accent != colors.accent
        savingTheme = true
        themeSaveError = false
        scope.launch {
            try {
                storage.saveTheme(updated)
                colors = updated
                if (accentChanged) onAccentChanged(updated.accent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                themeSaveError = true
            } finally {
                savingTheme = false
            }
        }
    }

    val themeFields: @Composable () -> Unit = {
        ThemeColorFields(colors, savingTheme, themeSaveError, ::saveTheme)
    }

    LaunchedEffect(storage) {
        colors = storage.theme()
        onAccentChanged(colors.accent)
        storage.loadPlaybackSettings()
    }
    LaunchedEffect(storage, offline, step) {
        downloads = storage.downloads()
    }

    suspend fun rememberConnection(account: AccountSession? = null) {
        try {
            storage.sessions.save(address, account)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error =
                if (account == null) {
                    "Не удалось обновить сохранённое подключение."
                } else {
                    "Не удалось сохранить сессию в защищённом хранилище. При следующем запуске потребуется вход."
                }
        }
    }

    suspend fun finishSession(expired: Boolean = false) {
        session = null
        outgoing = null
        quickLogin = null
        step = SetupStep.Configured
        if (expired) error = "Сессия истекла. Войдите снова."
        rememberConnection()
    }

    fun request(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                finishSession(expired = true)
            } catch (failure: SetupError) {
                error = failure.message
            } catch (_: Exception) {
                error = "Проверьте адрес сервера, сертификат и подключение к сети."
            } finally {
                busy = false
            }
        }
    }

    fun restore() {
        request {
            val connection =
                try {
                    storage.sessions.load()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    step = SetupStep.Connect
                    throw SetupError("Не удалось прочитать сохранённое подключение.")
                }
            if (connection == null) {
                step = SetupStep.Connect
                return@request
            }
            restoredConnection = true
            endpoint = connection.endpoint
            address = connection.address
            if (connection.secret == null) {
                step = SetupStep.Configured
                return@request
            }
            val saved =
                try {
                    storage.sessions.unlock(connection)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw SetupError("Не удалось открыть сессию. Разблокируйте хранилище или войдите заново.")
                }
            session =
                if (saved.username != null) {
                    saved
                } else {
                    // Older vault entries need one successful lookup to cache the account name.
                    val name = api.currentUsername(connection.endpoint, saved.token)
                    AccountSession(saved.token, saved.isAdmin, name).also { rememberConnection(it) }
                }
            step = SetupStep.SignedIn
        }
    }

    LaunchedEffect(storage) { restore() }

    fun acceptInvite(
        text: String,
        fromImage: Boolean = false,
    ) {
        if (busy || offline || session != null || step == SetupStep.Restore) return
        val login = if (fromImage) parseQuickLogin(text) else null
        if (login != null) {
            request {
                val target = setupEndpoint(login.server)
                val account = api.redeemQuickLogin(target, login.code)
                address = login.server
                endpoint = target
                rememberConnection(account)
                session = account
                step = SetupStep.SignedIn
            }
            return
        }
        val invite = parseInvitation(text)
        if (invite == null) {
            error = INVALID_INVITE
            return
        }
        address = invite.server
        endpoint = setupEndpoint(address)
        incoming = invite
        error = null
        step = SetupStep.Invited
    }

    // Defer cold-start links until a saved session has been checked.
    if (step != SetupStep.Restore) {
        LaunchedEffect(invitations) { invitations.collect { if (it.isNotEmpty()) acceptInvite(it) } }
    }

    suspend fun signIn(
        username: String,
        password: String,
    ) {
        val account = api.login(checkNotNull(endpoint), username, password)
        rememberConnection(account)
        session = account
        step = SetupStep.SignedIn
    }

    MaterialTheme(colorScheme = colors.scheme()) {
        outgoing?.let { InviteDialog(it) { outgoing = null } }
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().safeContentPadding(), contentAlignment = Alignment.Center) {
                if (offline || step == SetupStep.SignedIn) {
                    CompositionLocalProvider(LocalBackHandler provides backHandler) {
                        if (offline) {
                            GuestDownloads(desktop, downloads, storage, { downloads = it }) { offline = false }
                        } else {
                            val account = checkNotNull(session)
                            val signedInAs = checkNotNull(account.username)
                            val target = checkNotNull(endpoint)
                            quickLogin?.let { login ->
                                LaunchedEffect(login) {
                                    while (quickLogin === login) {
                                        delay(1000)
                                        val status =
                                            try {
                                                api.quickLoginStatus(target, account.token, login.code)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                continue
                                            }
                                        when (status) {
                                            HttpStatusCode.Gone -> {
                                                if (quickLogin === login) quickLogin = null
                                                break
                                            }

                                            HttpStatusCode.NotFound -> {
                                                break // Older server, keep the countdown.
                                            }
                                        }
                                    }
                                }
                                QuickLoginDialog(address, signedInAs, login) {
                                    quickLogin = null
                                    scope.launch {
                                        try {
                                            api.revokeQuickLogin(target, account.token, login.code)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            if (session === account && quickLogin == null) {
                                                error = "Не удалось отозвать QR. Срок действия — до одной минуты с момента создания."
                                            }
                                        }
                                    }
                                }
                            }
                            key(target, account.token) {
                                SignedIn(
                                    desktop = desktop,
                                    api = api,
                                    endpoint = target,
                                    account = account,
                                    username = signedInAs,
                                    storage = storage,
                                    downloads = downloads,
                                    onDownloadsChanged = { downloads = it },
                                    onSessionExpired = {
                                        if (session === account) {
                                            request { finishSession(expired = true) }
                                        }
                                    },
                                    busy = busy,
                                    error = error,
                                    themeFields = themeFields,
                                    onQuickLogin = {
                                        request {
                                            val started = TimeSource.Monotonic.markNow()
                                            quickLogin = QuickLogin(api.issueQuickLogin(target, account.token), started)
                                        }
                                    },
                                    onInvite = { request { outgoing = Invitation(address, api.invite(target, account.token)) } },
                                    onLogout = {
                                        request {
                                            finishSession()
                                            api.logout(target, account.token)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    return@Box
                }
                if (step == SetupStep.Restore && error == null) {
                    if (restoredConnection) {
                        RestoringLibrary(desktop, storage, onDownloads = { offline = true })
                    }
                    return@Box
                }
                val palette = MaterialTheme.colorScheme
                Box(Modifier.fillMaxSize().background(Brush.radialGradient(listOf(palette.primary.copy(alpha = 0.2f), palette.surface))))
                Column(
                    modifier =
                        Modifier
                            .widthIn(max = 480.dp)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                            .background(palette.surfaceContainerLow, RoundedCornerShape(28.dp))
                            .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Brand()
                    when (step) {
                        SetupStep.Restore -> {
                            Button(onClick = ::restore) { Text("Повторить") }
                            TextButton(onClick = { request { finishSession() } }) { Text("Войти заново") }
                        }

                        SetupStep.Connect -> {
                            val server = rememberValidation(address) { addressError(address) }

                            fun connect() {
                                if (busy || !server.check()) return
                                request {
                                    val target = setupEndpoint(address)
                                    val required = api.registrationRequired(target)
                                    endpoint = target
                                    address = address.trim().trimEnd('/')
                                    if (!required) rememberConnection()
                                    registrationMessage = null
                                    step = if (required) SetupStep.Register else SetupStep.Configured
                                }
                            }

                            ScreenTitle("Подключение")
                            OutlinedTextField(
                                shape = RoundedCornerShape(14.dp),
                                value = address,
                                isError = server.error != null,
                                supportingText = server.supportingText(),
                                onValueChange = {
                                    if (it.trim().startsWith(INVITE_PREFIX)) {
                                        acceptInvite(it.trim())
                                    } else {
                                        address = it
                                        error = null
                                    }
                                },
                                label = { Text("Адрес сервера") },
                                placeholder = { Text("https://music.example.org") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(onGo = { connect() }),
                                singleLine = true,
                                enabled = !busy,
                                modifier = server.modifier().fillMaxWidth(),
                            )
                            Button(enabled = !busy, onClick = ::connect, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
                                Text(if (busy) "Подключение…" else "Подключиться")
                            }
                        }

                        SetupStep.Register, SetupStep.Invited -> {
                            val invited = step == SetupStep.Invited
                            key(step, incoming) {
                                CredentialsForm(busy, step, incoming, onEdit = { error = null }) { username, password, code ->
                                    val target = checkNotNull(endpoint)
                                    request {
                                        val created = api.register(target, username, password, code, invited)
                                        rememberConnection()
                                        incoming = null
                                        registrationMessage =
                                            if (invited) "Учётная запись создана." else "Учётная запись администратора создана."
                                        step = if (created) SetupStep.Created else SetupStep.Configured
                                        if (invited && created) signIn(username, password)
                                    }
                                }
                            }
                            if (invited) {
                                backHandler(!busy) {
                                    incoming = null
                                    step = SetupStep.Configured
                                    error = null
                                }
                            }
                        }

                        SetupStep.Configured, SetupStep.Created -> {
                            backHandler(!busy) {
                                step = SetupStep.Connect
                                error = null
                            }
                            if (step == SetupStep.Created) registrationMessage?.let { Text(it) }
                            CredentialsForm(busy, step, onEdit = { error = null }) { username, password, _ ->
                                request { signIn(username, password) }
                            }
                            TextButton(enabled = !busy, onClick = {
                                step = SetupStep.Invited
                                error = null
                            }) { Text("Регистрация по приглашению") }
                        }

                        SetupStep.SignedIn -> {}
                    }
                    if (step == SetupStep.Connect || step == SetupStep.Configured || step == SetupStep.Created) {
                        InviteInput(!busy) { text, image -> acceptInvite(text, image) }
                    }
                    if ((restoredConnection || downloads.isNotEmpty()) && (!busy || step == SetupStep.Restore)) {
                        TextButton(onClick = { offline = true }) { Text("Войти без сервера") }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (step != SetupStep.Connect && address.isNotBlank() && incoming == null) {
                        Text(serverLabel(address), style = MaterialTheme.typography.bodySmall)
                    }
                    if ((step == SetupStep.Restore || step == SetupStep.Register) && address.isNotBlank()) {
                        TextButton(enabled = !busy, onClick = {
                            step = SetupStep.Connect
                            error = null
                        }) {
                            Text("Сменить сервер")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CredentialsForm(
    busy: Boolean,
    step: SetupStep,
    invite: Invitation? = null,
    onEdit: () -> Unit,
    submit: (String, String, String) -> Unit,
) {
    val register = step == SetupStep.Register || step == SetupStep.Invited
    var username by remember { mutableStateOf("") }
    val password = remember { TextFieldState() }
    val code = remember { TextFieldState(invite?.code.orEmpty()) }
    val nameField = rememberValidation(username) { usernameError(username, register) }
    val passwordField = rememberValidation(password.text) { passwordError(password.text, register) }
    val codeField = if (register) rememberValidation(code.text) { codeError(code.text) } else null
    LaunchedEffect(password, code) {
        snapshotFlow { password.text to code.text }.drop(1).collect { onEdit() }
    }
    val complete = username.isNotBlank() && password.text.isNotEmpty() && (!register || code.text.isNotBlank())

    fun send() {
        if (busy) return
        val nameValid = nameField.check()
        val passwordValid = passwordField.check()
        val codeValid = codeField?.check() ?: true
        if (nameValid && passwordValid && codeValid) submit(username.trim(), password.text.toString(), code.text.trim().toString())
    }

    val passwordAction = if (register && invite == null && !complete) ImeAction.Next else ImeAction.Done
    val title =
        when (step) {
            SetupStep.Register -> "Первый администратор"
            SetupStep.Invited -> "Регистрация по приглашению"
            else -> "Вход"
        }
    ScreenTitle(title)
    if (invite != null) Text(serverLabel(invite.server), style = MaterialTheme.typography.titleMedium)
    OutlinedTextField(
        shape = RoundedCornerShape(14.dp),
        value = username,
        onValueChange = {
            username = it
            onEdit()
        },
        isError = nameField.error != null,
        supportingText = nameField.supportingText(if (register) "От 3 до 32 символов" else null),
        label = { Text("Имя пользователя") },
        keyboardOptions = KeyboardOptions(imeAction = if (complete) ImeAction.Done else ImeAction.Next),
        keyboardActions = KeyboardActions(onDone = { send() }),
        singleLine = true,
        enabled = !busy,
        modifier = nameField.modifier().fillMaxWidth(),
    )
    OutlinedSecureTextField(
        shape = RoundedCornerShape(14.dp),
        state = password,
        label = { Text("Пароль") },
        isError = passwordField.error != null,
        supportingText = passwordField.supportingText(if (register) "От 16 до 128 символов" else null),
        textObfuscationMode = TextObfuscationMode.Hidden,
        keyboardOptions =
            KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = passwordAction,
            ),
        onKeyboardAction = { if (passwordAction == ImeAction.Next) it() else send() },
        enabled = !busy,
        modifier = passwordField.modifier().fillMaxWidth(),
    )
    if (codeField != null && invite == null) {
        OutlinedSecureTextField(
            shape = RoundedCornerShape(14.dp),
            state = code,
            isError = codeField.error != null,
            supportingText = codeField.supportingText(),
            label = { Text(if (step == SetupStep.Invited) "Код приглашения" else "Одноразовый код сервера") },
            textObfuscationMode = TextObfuscationMode.Hidden,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            onKeyboardAction = { send() },
            enabled = !busy,
            modifier = codeField.modifier().fillMaxWidth(),
        )
    }
    Button(enabled = !busy, onClick = ::send, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) {
        Text(
            when {
                busy -> "Подождите…"
                step == SetupStep.Register -> "Создать администратора"
                step == SetupStep.Invited -> "Зарегистрироваться"
                else -> "Войти"
            },
        )
    }
}
