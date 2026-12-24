package slopsoft.slopify

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.painterResource
import slopsoft.slopify.resources.Res
import slopsoft.slopify.resources.yandex_device

internal typealias DesktopGoogleLogin = suspend (suspend (String) -> MusicStatus, (String) -> Unit) -> MusicStatus

internal expect val desktopGoogleLogin: DesktopGoogleLogin?

internal data class MusicStatus(
    val state: String,
    val code: String = "",
    val interval: Int = 0,
    val remaining: Int = 0,
)

@Composable
internal fun MusicLogin(
    request: suspend (String) -> MusicStatus,
    onSessionExpired: () -> Unit,
    google: Boolean = false,
) {
    var status by remember { mutableStateOf(MusicStatus("loading")) }
    var action by remember { mutableStateOf("status") }
    val browser = LocalUriHandler.current
    LaunchedEffect(action) {
        if (action.isEmpty()) return@LaunchedEffect
        status = MusicStatus("loading")
        try {
            status =
                if (google && action == "desktop") {
                    status = MusicStatus("browser")
                    checkNotNull(desktopGoogleLogin)(request, browser::openUri)
                } else {
                    request(action)
                }
            while (!google && status.state == "pending") {
                val wait = status.interval.coerceAtLeast(1).coerceAtMost(status.remaining.coerceAtLeast(1))
                repeat(wait) {
                    delay(1000)
                    status = status.copy(remaining = (status.remaining - 1).coerceAtLeast(0))
                }
                status = request("poll")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SessionExpired) {
            onSessionExpired()
        } catch (_: Exception) {
            status = MusicStatus("unavailable")
        }
        action = ""
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                if (google) "YouTube Music" else "Яндекс Музыка",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            if (status.state == "disabled" || status.state == "unsupported") {
                Text(
                    when {
                        status.state == "unsupported" -> "Вход недоступен. Проверьте версию сервера и подключение загрузчика."
                        google -> "Для входа в YouTube Music администратору нужно настроить Google OAuth на сервере Slopify."
                        else -> "Вход в Яндекс Музыку отключён на сервере Slopify."
                    },
                )
                TextButton(onClick = { action = "status" }) { Text("Проверить снова") }
                return@Column
            }
            Text(
                "Подключение сохраняется для вашего аккаунта Slopify и доступно на всех ваших устройствах.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (status.state) {
                "loading" -> {
                    Text("Проверяем подключение…")
                }

                "desktop" -> {
                    if (desktopGoogleLogin == null) {
                        Text("Подключите YouTube Music в настройках Slopify на компьютере под этим же аккаунтом.")
                        TextButton(onClick = { action = "status" }) { Text("Проверить снова") }
                    } else {
                        Button(onClick = { action = "desktop" }) { Text("Подключить YouTube Music") }
                    }
                }

                "browser" -> {
                    Text("Подтвердите доступ в браузере на этом компьютере. Оставьте настройки открытыми до завершения входа.")
                    TextButton(onClick = { action = "cancel" }) { Text("Отмена") }
                }

                "connected" -> {
                    Text("Аккаунт подключён")
                    TextButton(onClick = { action = "disconnect" }) { Text("Отключить") }
                }

                "locked" -> {
                    Text("Сервер не смог расшифровать подключение. Обратитесь к администратору или отключите аккаунт и войдите заново.")
                    TextButton(onClick = { action = "disconnect" }) { Text("Отключить") }
                }

                "pending" -> {
                    if (google) {
                        var pin by remember { mutableStateOf("") }
                        var failed by remember { mutableStateOf(false) }
                        Text("Откройте Google и разрешите чтение плейлистов. Введите код со страницы Slopify в течение 10 минут.")
                        Button(onClick = {
                            failed =
                                runCatching {
                                    require(status.code.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"))
                                    browser.openUri(status.code)
                                }.isFailure
                        }) { Text("Открыть Google") }
                        if (failed) Text("Не удалось открыть браузер.")
                        OutlinedTextField(
                            value = pin,
                            onValueChange = { pin = it.filter { c -> c in '0'..'9' }.take(8) },
                            label = { Text("Код подтверждения") },
                            singleLine = true,
                        )
                        Button(enabled = pin.length == 8, onClick = { action = "confirm:$pin" }) { Text("Подтвердить") }
                        TextButton(onClick = { action = "cancel" }) { Text("Отмена") }
                    } else {
                        Text("Сканируйте QR-код или откройте ya.ru/device. Введите код и подтвердите вход для Slopify.")
                        Text("Яндекс может показать приложение «Яндекс Музыка» для Android.", style = MaterialTheme.typography.bodySmall)
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Image(painterResource(Res.drawable.yandex_device), "Открыть ya.ru/device", Modifier.size(196.dp))
                            SelectionContainer {
                                Text(status.code, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                            }
                            val seconds = status.remaining
                            Text("Осталось ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
                            var browserFailed by remember { mutableStateOf(false) }
                            Button(onClick = {
                                browserFailed = runCatching { browser.openUri("https://ya.ru/device") }.isFailure
                            }) { Text("Открыть Яндекс") }
                            if (browserFailed) {
                                Text("Не удалось открыть браузер. Перейдите на ya.ru/device вручную.")
                            }
                            TextButton(onClick = { action = "cancel" }) { Text("Отмена") }
                        }
                    }
                }

                "idle", "expired", "denied" -> {
                    if (status.state == "expired") Text("Срок действия кода истёк.")
                    if (status.state == "denied") Text("Не удалось подтвердить доступ. Начните вход заново.")
                    Button(onClick = { action = "start" }) { Text(if (google) "Подключить YouTube Music" else "Подключить по QR-коду") }
                }

                else -> {
                    Text(if (status.state == "busy") "Вход уже выполняется." else "Не удалось проверить подключение.")
                    TextButton(onClick = { action = "status" }) { Text("Повторить") }
                }
            }
        }
    }
}
