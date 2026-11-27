package hd.kinoshka.app.ui.components

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext

/**
 * Запускает единственный полноэкранный экран входа в Rutracker.
 *
 * Никаких режимов «WebView / логин-пароль / cookie»: Cloudflare managed
 * challenge проходит только реальный браузерный движок, поэтому пользователь
 * видит обычную страницу Rutracker в WebView на весь экран.
 */
@Composable
fun RutrackerLoginDialog(
    onDismiss: () -> Unit,
    onLoggedIn: (String) -> Unit,
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            onLoggedIn(
                result.data?.getStringExtra(RutrackerLoginActivity.EXTRA_USERNAME)
                    ?: "Rutracker"
            )
        }
        onDismiss()
    }
    LaunchedEffect(Unit) {
        launcher.launch(Intent(context, RutrackerLoginActivity::class.java))
    }
}
