package slopsoft.slopify

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.FileDialog

fun main() =
    application {
        var icon by remember { mutableStateOf(windowIcon()) }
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
            icon = icon,
        ) {
            val picker: CoverPicker = { receive ->
                {
                    val dialog = FileDialog(window, "Выберите обложку", FileDialog.LOAD)
                    try {
                        dialog.isVisible = true
                        dialog.files.firstOrNull()?.let { file ->
                            receive { file.inputStream().use { it.readNBytes(COVER_LIMIT + 1) } }
                        }
                    } finally {
                        dialog.dispose()
                    }
                }
            }
            CompositionLocalProvider(LocalCoverPicker provides picker) {
                App(desktop = true, onAccentChanged = { icon = windowIcon(it) }) { enabled, collapse ->
                    val current = rememberUpdatedState(collapse)
                    DisposableEffect(enabled) {
                        if (enabled) escape.action = { current.value() }
                        onDispose { escape.action = null }
                    }
                }
            }
        }
    }

private class EscapeHandler {
    var action: (() -> Unit)? = null
}
