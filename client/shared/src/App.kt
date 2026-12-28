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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.reload.DevelopmentEntryPoint

internal fun serverLabel(address: String) = "Сервер: $address"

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
    val access = remember(api, storage) { AccessState(api, storage.sessions, scope) }
    val step = access.step
    val address = access.address
    val busy = access.busy
    val error = access.error
    val incoming = access.incoming
    val offline = access.offline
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
                storage.settings.saveTheme(updated)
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
        colors = storage.settings.theme()
        onAccentChanged(colors.accent)
        storage.cache.loadLimit()
        storage.settings.loadPlaybackSettings()
    }
    LaunchedEffect(storage, offline, step) {
        downloads = storage.offline.downloads()
    }

    LaunchedEffect(access) { access.restore() }
    // Defer cold-start links until a saved session has been checked.
    if (step != SetupStep.Restore) {
        LaunchedEffect(invitations) { invitations.collect { if (it.isNotEmpty()) access.acceptInvite(it) } }
    }

    MaterialTheme(colorScheme = colors.scheme()) {
        access.outgoing?.let { InviteDialog(it, access::dismissInvite) }
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().safeContentPadding(), contentAlignment = Alignment.Center) {
                if (offline || step == SetupStep.SignedIn) {
                    CompositionLocalProvider(LocalBackHandler provides backHandler) {
                        if (offline) {
                            GuestDownloads(desktop, downloads, storage, { downloads = it }) { access.offline = false }
                        } else {
                            val session = checkNotNull(access.session)
                            key(session) {
                                access.quickLogin?.let { login ->
                                    LaunchedEffect(login) { access.pollQuickLogin(session, login) }
                                    QuickLoginDialog(address, session.username, login) { access.revokeQuickLogin(session, login) }
                                }
                                SignedIn(
                                    desktop = desktop,
                                    api = session.api,
                                    isAdmin = session.isAdmin,
                                    username = session.username,
                                    scope = session.scope,
                                    storage = storage,
                                    downloads = downloads,
                                    onDownloadsChanged = { if (access.session === session) downloads = it },
                                    onSessionExpired = { access.expire(session) },
                                    busy = busy,
                                    error = error,
                                    themeFields = themeFields,
                                    onQuickLogin = { access.issueQuickLogin(session) },
                                    onInvite = { access.invite(session) },
                                    onLogout = { access.logout(session) },
                                )
                            }
                        }
                    }
                    return@Box
                }
                if (step == SetupStep.Restore && error == null) {
                    if (access.restoredConnection) {
                        RestoringLibrary(desktop, storage, onDownloads = { access.offline = true })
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
                            Button(onClick = access::restore) { Text("Повторить") }
                            TextButton(onClick = { access.forgetSession() }) { Text("Войти заново") }
                        }

                        SetupStep.Connect -> {
                            val server = rememberValidation(address) { addressError(address) }

                            fun connect() {
                                if (busy || !server.check()) return
                                access.connect()
                            }

                            ScreenTitle("Подключение")
                            OutlinedTextField(
                                shape = RoundedCornerShape(14.dp),
                                value = address,
                                isError = server.error != null,
                                supportingText = server.supportingText(),
                                onValueChange = {
                                    if (it.trim().startsWith(INVITE_PREFIX)) {
                                        access.acceptInvite(it.trim())
                                    } else {
                                        access.editAddress(it)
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
                                CredentialsForm(busy, step, incoming, onEdit = access::clearError, submit = access::register)
                            }
                            if (invited) backHandler(!busy, access::cancelInvite)
                        }

                        SetupStep.Configured, SetupStep.Created -> {
                            backHandler(!busy, access::changeServer)
                            if (step == SetupStep.Created) access.registrationMessage?.let { Text(it) }
                            CredentialsForm(busy, step, onEdit = access::clearError) { username, password, _ ->
                                access.login(username, password)
                            }
                            TextButton(enabled = !busy, onClick = access::enterInvite) { Text("Регистрация по приглашению") }
                        }

                        SetupStep.SignedIn -> {}
                    }
                    if (step == SetupStep.Connect || step == SetupStep.Configured || step == SetupStep.Created) {
                        InviteInput(!busy) { text, image -> access.acceptInvite(text, image) }
                    }
                    if ((access.restoredConnection || downloads.isNotEmpty()) && (!busy || step == SetupStep.Restore)) {
                        TextButton(onClick = { access.offline = true }) { Text("Войти без сервера") }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (step != SetupStep.Connect && address.isNotBlank() && incoming == null) {
                        Text(serverLabel(address), style = MaterialTheme.typography.bodySmall)
                    }
                    if ((step == SetupStep.Restore || step == SetupStep.Register) && address.isNotBlank()) {
                        TextButton(enabled = !busy, onClick = access::changeServer) {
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
