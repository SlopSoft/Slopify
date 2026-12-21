package slopsoft.slopify

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.delay

internal class FieldValidation(
    private val validate: () -> String?,
) {
    private var focused = false
    var checked = false
        private set
    var error by mutableStateOf<String?>(null)
        private set

    fun check(): Boolean {
        checked = true
        error = validate()
        return error == null
    }

    fun focusChanged(hasFocus: Boolean) {
        if (focused && !hasFocus) check()
        focused = hasFocus
    }

    fun modifier() = Modifier.onFocusChanged { focusChanged(it.isFocused) }

    fun supportingText(hint: String? = null): (@Composable () -> Unit)? {
        val message = error ?: hint ?: return null
        return { Text(message) }
    }
}

@Composable
internal fun rememberValidation(
    value: CharSequence,
    validate: () -> String?,
): FieldValidation {
    val field = remember { FieldValidation(validate) }
    LaunchedEffect(value) {
        if (field.checked) {
            delay(600)
            field.check()
        }
    }
    return field
}

internal fun addressError(address: String): String? {
    if (address.isBlank()) return "Введите адрес сервера."
    return try {
        setupEndpoint(address)
        null
    } catch (failure: SetupError) {
        failure.message
    }
}

// Rust counts Unicode scalar values. A surrogate pair represents one character.
private fun CharSequence.characterCount() = count { !it.isLowSurrogate() }

internal fun usernameError(
    value: String,
    register: Boolean,
): String? {
    val name = value.trim()
    val length = name.characterCount()
    return when {
        name.isEmpty() -> "Введите имя пользователя."
        name.any { it.isISOControl() } -> "Уберите управляющие символы из имени."
        register && length !in 3..32 -> "Имя пользователя должно содержать от 3 до 32 символов."
        length > 64 -> "Имя пользователя должно содержать не более 64 символов."
        else -> null
    }
}

internal fun passwordError(
    value: CharSequence,
    register: Boolean,
): String? {
    val length = value.characterCount()
    return when {
        length == 0 -> "Введите пароль."
        register && length < 16 -> "Пароль должен содержать не менее 16 символов."
        length > 128 -> "Пароль должен содержать не более 128 символов."
        else -> null
    }
}

private val registrationCode = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

internal fun codeError(value: CharSequence): String? =
    when {
        value.isBlank() -> "Введите код."
        !registrationCode.matches(value.trim()) -> "Скопируйте код целиком — 36 символов вместе с дефисами."
        else -> null
    }
