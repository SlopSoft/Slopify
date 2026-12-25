package slopsoft.slopify

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

internal enum class SetupStep { Restore, Connect, Register, Invited, Created, Configured, SignedIn }

internal class ActiveSession(
    val api: SessionApi,
    val username: String,
    val isAdmin: Boolean,
    parent: CoroutineScope,
) {
    val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
}

// Transitions run on the application scope. Guest playback can overlay a pending restore.
internal class AccessState(
    private val api: SetupApi,
    private val sessions: SessionStore,
    private val scope: CoroutineScope,
) {
    var step by mutableStateOf(SetupStep.Restore)
        private set
    var address by mutableStateOf("")
        private set
    var session by mutableStateOf<ActiveSession?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var registrationMessage by mutableStateOf<String?>(null)
        private set
    var quickLogin by mutableStateOf<QuickLogin?>(null)
        private set
    var outgoing by mutableStateOf<Invitation?>(null)
        private set
    var incoming by mutableStateOf<Invitation?>(null)
        private set
    var offline by mutableStateOf(false)
    var restoredConnection by mutableStateOf(false)
        private set

    private fun request(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                disconnect(expired = true)
                rememberConnection()
            } catch (failure: SetupError) {
                error = failure.message
            } catch (_: Exception) {
                error = "Проверьте адрес сервера, сертификат и подключение к сети."
            } finally {
                busy = false
            }
        }
    }

    private suspend fun rememberConnection(account: AccountSession? = null) {
        try {
            sessions.save(address, account)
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

    private suspend fun activate(
        account: AccountSession,
        persist: Boolean = true,
    ) {
        val remote = api.session(setupEndpoint(address), account.token)
        val username = account.username ?: remote.currentUsername()
        if (persist || account.username == null) {
            rememberConnection(AccountSession(account.token, account.isAdmin, username))
        }
        session = ActiveSession(remote, username, account.isAdmin, scope)
        step = SetupStep.SignedIn
    }

    fun restore() =
        request {
            val connection =
                try {
                    sessions.load()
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
            address = connection.address
            if (connection.secret == null) {
                step = SetupStep.Configured
                return@request
            }
            val saved =
                try {
                    sessions.unlock(connection)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    throw SetupError("Не удалось открыть сессию. Разблокируйте хранилище или войдите заново.")
                }
            activate(saved, persist = false)
        }

    fun clearError() {
        error = null
    }

    fun editAddress(value: String) {
        address = value
        clearError()
    }

    fun changeServer() {
        step = SetupStep.Connect
        clearError()
    }

    fun connect() =
        request {
            val required = api.registrationRequired(setupEndpoint(address))
            address = address.trim().trimEnd('/')
            if (!required) rememberConnection()
            registrationMessage = null
            step = if (required) SetupStep.Register else SetupStep.Configured
        }

    fun login(
        username: String,
        password: String,
    ) = request {
        activate(api.login(setupEndpoint(address), username, password))
    }

    fun register(
        username: String,
        password: String,
        code: String,
    ) = request {
        val invited = step == SetupStep.Invited
        val target = setupEndpoint(address)
        val created = api.register(target, username, password, code, invited)
        rememberConnection()
        incoming = null
        registrationMessage = if (invited) "Учётная запись создана." else "Учётная запись администратора создана."
        step = if (created) SetupStep.Created else SetupStep.Configured
        if (invited && created) activate(api.login(target, username, password))
    }

    fun acceptInvite(
        text: String,
        fromImage: Boolean = false,
    ) {
        if (busy || offline || session != null || step == SetupStep.Restore) return
        val login = if (fromImage) parseQuickLogin(text) else null
        if (login != null) {
            request {
                val account = api.redeemQuickLogin(setupEndpoint(login.server), login.code)
                address = login.server
                activate(account)
            }
            return
        }
        val invite = parseInvitation(text)
        if (invite == null) {
            error = INVALID_INVITE
            return
        }
        address = invite.server
        incoming = invite
        enterInvite()
    }

    fun enterInvite() {
        step = SetupStep.Invited
        clearError()
    }

    fun cancelInvite() {
        incoming = null
        step = SetupStep.Configured
        clearError()
    }

    private fun disconnect(expired: Boolean) {
        session?.scope?.cancel()
        session = null
        outgoing = null
        quickLogin = null
        step = SetupStep.Configured
        error = if (expired) "Сессия истекла. Войдите снова." else null
    }

    fun forgetSession() =
        request {
            disconnect(expired = false)
            rememberConnection()
        }

    fun logout(active: ActiveSession) {
        if (session !== active) return
        disconnect(expired = false)
        busy = false
        request {
            rememberConnection()
            active.api.logout()
        }
    }

    fun expire(active: ActiveSession) {
        if (session !== active) return
        disconnect(expired = true)
        busy = true
        scope.launch {
            try {
                rememberConnection()
            } finally {
                busy = false
            }
        }
    }

    private fun sessionRequest(
        active: ActiveSession,
        action: suspend () -> Unit,
    ) {
        if (busy || session !== active) return
        busy = true
        error = null
        active.scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expire(active)
            } catch (failure: Exception) {
                if (session === active) error = (failure as? SetupError)?.message ?: "Не удалось связаться с сервером."
            } finally {
                if (session === active) busy = false
            }
        }
    }

    fun invite(active: ActiveSession) =
        sessionRequest(active) {
            val code = active.api.invite()
            if (session === active) outgoing = Invitation(address, code)
        }

    fun dismissInvite() {
        outgoing = null
    }

    fun issueQuickLogin(active: ActiveSession) =
        sessionRequest(active) {
            val started = TimeSource.Monotonic.markNow()
            val code = active.api.issueQuickLogin()
            if (session === active) quickLogin = QuickLogin(code, started)
        }

    suspend fun pollQuickLogin(
        active: ActiveSession,
        login: QuickLogin,
    ) {
        while (session === active && quickLogin === login) {
            delay(1000)
            try {
                when (active.api.quickLoginStatus(login.code)) {
                    HttpStatusCode.Gone -> if (quickLogin === login) quickLogin = null
                    HttpStatusCode.NotFound -> return // Older server, keep the countdown.
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expire(active)
                return
            } catch (_: Exception) {
                // Retry until dismissed or expired.
            }
        }
    }

    fun revokeQuickLogin(
        active: ActiveSession,
        login: QuickLogin,
    ) {
        if (session !== active || quickLogin !== login) return
        quickLogin = null
        active.scope.launch {
            try {
                active.api.revokeQuickLogin(login.code)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SessionExpired) {
                expire(active)
            } catch (_: Exception) {
                if (session === active && quickLogin == null) {
                    error = "Не удалось отозвать QR. Срок действия — до одной минуты с момента создания."
                }
            }
        }
    }
}
