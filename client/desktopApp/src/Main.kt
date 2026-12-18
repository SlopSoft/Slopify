package slopsoft.slopify

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.slopify_icon

fun main() =
    application {
        val escape = remember { EscapeHandler() }
        Window(
            onKeyEvent = { event ->
                if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                    escape.action?.invoke() != null
                } else {
                    false
                }
            },
            onCloseRequest = ::exitApplication,
            state = rememberWindowState(placement = WindowPlacement.Maximized),
            title = "Slopify",
            icon = painterResource(Res.drawable.slopify_icon),
        ) {
            App(desktop = true) { enabled, collapse ->
                val current = rememberUpdatedState(collapse)
                DisposableEffect(enabled) {
                    if (enabled) escape.action = { current.value() }
                    onDispose { escape.action = null }
                }
            }
        }
    }

private class EscapeHandler {
    var action: (() -> Unit)? = null
}
