package hd.kinoshka.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import hd.kinoshka.app.data.source.RutrackerResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.Image as SkiaImage

/**
 * Вход в Rutracker для desktop. В отличие от старого AlertDialog умеет капчу:
 * логин/пароль → картинка + код → повтор при неверном коде. Пароль нигде не
 * сохраняется, остаётся только сессия в [RutrackerResolver].
 */
@Composable
fun DesktopRutrackerLoginDialog(
    onDismiss: () -> Unit,
    onLoggedIn: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var captcha by remember { mutableStateOf<RutrackerResolver.LoginCaptcha?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var hint by remember {
        mutableStateOf("Введите логин и пароль. Если Rutracker попросит капчу — появится картинка.")
    }
    var busy by remember { mutableStateOf(false) }

    val captchaBitmap = remember(captcha) {
        captcha?.image
            ?.takeIf { it.isNotEmpty() }
            ?.let { bytes ->
                runCatching { SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
            }
    }

    fun submit() {
        if (busy) return
        val user = login.trim()
        if (user.isEmpty() || password.isEmpty()) {
            error = "Введите логин и пароль"
            return
        }
        val challenge = captcha
        if (challenge != null && code.isBlank()) {
            error = "Введите код с картинки"
            return
        }
        busy = true
        error = null
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    if (challenge == null) {
                        RutrackerResolver.login(user, password)
                    } else {
                        RutrackerResolver.loginWithCaptcha(user, password, code.trim(), challenge)
                    }
                }
            }.getOrElse {
                RutrackerResolver.LoginResult(false, "Ошибка входа: ${it.message ?: "неизвестная ошибка"}")
            }
            busy = false
            when {
                result.ok -> onLoggedIn(
                    RutrackerResolver.savedUsername()?.takeIf { it.isNotBlank() } ?: user
                )
                result.captcha != null -> {
                    captcha = result.captcha
                    code = ""
                    error = null
                    hint = "Введите код с картинки и нажмите «Войти»"
                    if (result.message.isNotBlank()) {
                        // «Неверный код…» показываем как подсказку, а не как
                        // сетевую ошибку — новая капча уже загружена.
                        hint = result.message
                    }
                }
                else -> {
                    error = result.message
                    captcha = null
                    code = ""
                }
            }
        }
    }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            shadowElevation = 24.dp,
            modifier = Modifier.widthIn(min = 380.dp, max = 460.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Вход в Rutracker",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = "Пароль не сохраняется — только сессия. Капча решается здесь же.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = login,
                    onValueChange = {
                        login = it
                        error = null
                    },
                    label = { Text("Логин") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        error = null
                    },
                    label = { Text("Пароль") },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )

                if (captcha != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 64.dp, max = 140.dp)
                                .background(
                                    MaterialTheme.colorScheme.surfaceContainerHigh,
                                    RoundedCornerShape(12.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            if (captchaBitmap != null) {
                                Image(
                                    bitmap = captchaBitmap,
                                    contentDescription = "Капча Rutracker",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.height(72.dp)
                                )
                            } else {
                                Text(
                                    text = "Не удалось загрузить картинку капчи",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.padding(12.dp)
                                )
                            }
                        }
                        OutlinedTextField(
                            value = code,
                            onValueChange = {
                                code = it
                                error = null
                            },
                            label = { Text("Код с картинки") },
                            singleLine = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (captcha != null) {
                        TextButton(
                            onClick = {
                                captcha = null
                                code = ""
                                error = null
                                hint = "Введите логин и пароль заново — Rutracker выдаст новую капчу."
                            },
                            enabled = !busy
                        ) { Text("Начать заново") }
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    TextButton(onClick = { if (!busy) onDismiss() }, enabled = !busy) {
                        Text("Отмена")
                    }
                    Button(onClick = { submit() }, enabled = !busy) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.width(16.dp).height(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            when {
                                busy -> "Вход…"
                                captcha != null -> "Подтвердить"
                                else -> "Войти"
                            }
                        )
                    }
                }
            }
        }
    }
}
