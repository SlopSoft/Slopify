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
import kotlinx.coroutines.withContext
import kotlin.math.floor

internal const val INVITE_PREFIX = "slopify://invite?"
internal const val INVALID_INVITE = "Не удалось прочитать приглашение Slopify."

internal class Invitation(
    val server: String,
    val code: String,
) {
    val link get() = "${INVITE_PREFIX}server=${server.encodeURLParameter()}&code=$code"
}

internal fun parseInvitation(text: String): Invitation? {
    if (text.length > 4096 || !text.startsWith(INVITE_PREFIX)) return null
    val parts = text.removePrefix(INVITE_PREFIX).split('&')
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
    receive: (String) -> Unit,
)

@Composable
internal fun InviteDialog(
    invite: Invitation,
    close: () -> Unit,
) {
    val qr by produceState<InviteQr?>(null, invite) {
        value = withContext(Dispatchers.Default) { runCatching { encodeInvite(invite.link) }.getOrNull() }
    }
    AlertDialog(
        onDismissRequest = close,
        modifier = Modifier.padding(horizontal = 16.dp).width(480.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = { Text("Пригласить пользователя") },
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
                SelectionContainer { Text(invite.server, style = MaterialTheme.typography.titleMedium) }
                SelectionContainer { Text(invite.code) }
                Text("Для одной регистрации в течение 24 часов.", style = MaterialTheme.typography.bodySmall)
                InviteActions(invite, qr)
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Закрыть") } },
    )
}
