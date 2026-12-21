package slopsoft.slopify

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark

internal const val INVITE_PREFIX = "slopify://invite?"
private const val QUICK_PREFIX = "slopify://login?"
internal const val INVALID_INVITE = "Не удалось прочитать QR или ссылку Slopify."

internal class Invitation(
    val server: String,
    val code: String,
) {
    val link get() = "${INVITE_PREFIX}server=${server.encodeURLParameter()}&code=$code"
}

internal class QuickLogin(
    val code: String,
    val started: TimeMark,
)

internal fun quickLoginLink(
    server: String,
    code: String,
) = "${QUICK_PREFIX}server=${server.encodeURLParameter()}&code=$code"

internal fun parseInvitation(text: String): Invitation? = parseCode(text, INVITE_PREFIX)

internal fun parseQuickLogin(text: String): Invitation? = parseCode(text, QUICK_PREFIX)

private fun parseCode(
    text: String,
    prefix: String,
): Invitation? {
    if (text.length > 4096 || !text.startsWith(prefix)) return null
    val parts = text.removePrefix(prefix).split('&')
    if (parts.size != 2 || parts.any { '=' !in it }) return null
    val fields = parts.associate { it.substringBefore('=') to it.substringAfter('=') }
    val code = fields["code"] ?: return null
    if (code.length != 36 || codeError(code) != null) return null
    val encoded = fields["server"] ?: return null
    val server = runCatching { encoded.decodeURLQueryComponent() }.getOrNull() ?: return null
    val authority = server.substringAfter("://", "").substringBefore('/')
    if (server != server.trim() || authority.isBlank() || '%' in authority || '@' in authority ||
        server.any { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' } || addressError(server) != null
    ) {
        return null
    }
    return Invitation(server.trimEnd('/'), code)
}

internal expect class InviteQr {
    val side: Int
    val dark: BooleanArray
}

internal expect fun encodeInvite(link: String): InviteQr

@Composable
internal expect fun InviteActions(
    invite: Invitation,
    qr: InviteQr?,
)

@Composable
internal expect fun InviteInput(
    enabled: Boolean,
    receive: (text: String, fromImage: Boolean) -> Unit,
)

@Composable
internal fun InviteDialog(
    invite: Invitation,
    close: () -> Unit,
) {
    QrDialog("Пригласить пользователя", invite.link, close) { qr ->
        SelectionContainer { Text(serverLabel(invite.server), style = MaterialTheme.typography.titleMedium) }
        SelectionContainer { Text(invite.code) }
        Text("Для одной регистрации в течение 24 часов.", style = MaterialTheme.typography.bodySmall)
        InviteActions(invite, qr)
    }
}

@Composable
internal fun QuickLoginDialog(
    server: String,
    username: String,
    login: QuickLogin,
    close: () -> Unit,
) {
    val remaining by produceState(60, login) {
        while (true) {
            val left = 60.seconds - login.started.elapsedNow()
            value = ((left.inWholeMilliseconds + 999) / 1000).toInt().coerceAtLeast(0)
            if (value == 0) break
            delay(500)
        }
    }
    if (remaining == 0) {
        LaunchedEffect(login) { close() }
        return
    }
    QrDialog("Быстрый вход", quickLoginLink(server, login.code), close) {
        Text(username, style = MaterialTheme.typography.titleMedium)
        Text(serverLabel(server))
        Text("Осталось $remaining с", color = MaterialTheme.colorScheme.primary)
        Text("Отсканируйте QR на экране входа Slopify. Любой, кто его отсканирует, получит доступ к вашему аккаунту.")
    }
}

@Composable
private fun QrDialog(
    title: String,
    link: String,
    close: () -> Unit,
    content: @Composable (InviteQr?) -> Unit,
) {
    val qr by produceState<InviteQr?>(null, link) {
        value = withContext(Dispatchers.Default) { runCatching { encodeInvite(link) }.getOrNull() }
    }
    AlertDialog(
        onDismissRequest = close,
        modifier = Modifier.padding(horizontal = 16.dp).width(480.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text(title) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                qr?.let { matrix ->
                    Canvas(Modifier.width(320.dp).aspectRatio(1f).background(Color.White, RoundedCornerShape(14.dp))) {
                        val cell = floor(size.minDimension / matrix.side)
                        val start = floor((size.minDimension - cell * matrix.side) / 2)
                        matrix.dark.forEachIndexed { index, dark ->
                            if (dark) {
                                drawRect(
                                    Color.Black,
                                    Offset(start + index % matrix.side * cell, start + index / matrix.side * cell),
                                    Size(cell, cell),
                                )
                            }
                        }
                    }
                }
                content(qr)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}
