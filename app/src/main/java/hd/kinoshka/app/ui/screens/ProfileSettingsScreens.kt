
package hd.kinoshka.app.ui.screens

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.widget.Toast
import hd.kinoshka.app.data.local.UserFilmStatus
import hd.kinoshka.app.data.model.ANIME_ID_OFFSET
import hd.kinoshka.app.data.model.PlaybackSequenceOption
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import hd.kinoshka.app.data.source.RutrackerResolver
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import coil.compose.AsyncImage
import hd.kinoshka.app.ui.components.KinoshkaAsyncImage
import hd.kinoshka.app.ui.components.RutrackerLoginDialog
import hd.kinoshka.app.BuildConfig
import hd.kinoshka.app.data.download.DownloadPhase
import hd.kinoshka.app.data.download.EpisodeDownloadManager
import hd.kinoshka.app.data.download.tryRequestNotificationPermission
import hd.kinoshka.app.data.diagnostics.AppDiagnostics
import hd.kinoshka.app.R
import hd.kinoshka.app.data.local.AppThemeMode
import hd.kinoshka.app.data.local.FilmTileSize
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ProfileScreen(
    avatar: String,
    library: List<LibraryUiItem>,
    onBack: () -> Unit,
    onAvatarSelected: (String) -> Unit,
    onExportLibrary: () -> String,
    onImportLibrary: (String) -> Result<Unit>,
    shikimoriAuthState: hd.kinoshka.app.data.local.ShikimoriAuthState = hd.kinoshka.app.data.local.ShikimoriAuthState(),
    onSaveShikimoriToken: (String) -> Unit = {},
    onSaveShikimoriSession: (token: String, userId: Int, nickname: String, avatarUrl: String?) -> Unit = { _, _, _, _ -> },
    onLogoutShikimori: () -> Unit = {},
    anixartAuthState: hd.kinoshka.app.data.local.AnixartAuthState = hd.kinoshka.app.data.local.AnixartAuthState(),
    onLoginAnixart: (String, String, (Boolean, String?) -> Unit) -> Unit = { _, _, _ -> },
    onSignUpAnixart: (String, String, String, (Boolean, String?, String?) -> Unit) -> Unit = { _, _, _, _ -> },
    onVerifySignUpAnixart: (String, String, String, String, String, (Boolean, String?) -> Unit) -> Unit = { _, _, _, _, _, _ -> },
    onRestoreAnixart: (String, (Boolean, String?, String?) -> Unit) -> Unit = { _, _ -> },
    onVerifyRestoreAnixart: (String, String, String, String, (Boolean, String?) -> Unit) -> Unit = { _, _, _, _, _ -> },
    onLogoutAnixart: () -> Unit = {},
    onOpenLibraryStatus: (UserFilmStatus, Boolean) -> Unit = { _, _ -> },
    anixartImportProgress: hd.kinoshka.app.ui.screens.AnixartImportProgress? = null,
    onOpenSettings: () -> Unit = {},
    onOpenSettingsEntry: ((SettingsSearchEntry) -> Unit)? = null,
    onOpenDownloads: () -> Unit = {},
    showBack: Boolean = true,
    sectionBottomPadding: Dp = 0.dp,
    /** Android TV: кнопка Загрузок скрыта (скачивание отключено). */
    showDownloads: Boolean = true,
    /** Открыть тайтл из «Продолжить просмотр» или поиска библиотеки. */
    onOpenTitle: (Int) -> Unit = {},
    onOpenAbout: () -> Unit = {},
    /** Ручное обновление библиотеки и серверных списков (Shikimori/Anixart). */
    onRefreshLibrary: () -> Unit = {},
    isRefreshing: Boolean = false,
    appVersion: String = ""
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cropSourceBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var showWebLoginDialog by remember { mutableStateOf(false) }
    var showAnixartLoginDialog by remember { mutableStateOf(false) }
    // Rutracker: вход нужен шиту «Торренты» (раздачи без сессии не ищутся).
    var showRutrackerLogin by remember { mutableStateOf(false) }
    var rutrackerLoggedIn by remember { mutableStateOf(hd.kinoshka.app.data.source.RutrackerResolver.isLoggedIn()) }
    var rutrackerUser by remember { mutableStateOf(hd.kinoshka.app.data.source.RutrackerResolver.savedUsername()) }

    // Cloud library backup (Yandex Disk / WebDAV) — reinstall survival for the whole library.
    LaunchedEffect(context) { hd.kinoshka.app.data.cloud.CloudBackupManager.init(context) }
    var showYandexLogin by remember { mutableStateOf(false) }
    var showWebDavDialog by remember { mutableStateOf(false) }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var cloudConfig by remember {
        mutableStateOf(hd.kinoshka.app.data.local.CloudSyncStore(context).getConfig())
    }
    val cloudStatus by hd.kinoshka.app.data.cloud.CloudBackupManager.status.collectAsState()

    if (showWebLoginDialog) {
        ShikimoriWebLoginDialog(
            onDismiss = { showWebLoginDialog = false },
            onSuccess = { code, userId, nickname, avatarUrl ->
                // With OAuth2 flow, 'code' is actually the authorization code
                // Call the proper handler to exchange it for tokens
                onSaveShikimoriToken(code)
            }
        )
    }

    if (showAnixartLoginDialog) {
        AnixartLoginDialog(
            onDismiss = { showAnixartLoginDialog = false },
            onLogin = { login, password, onResult ->
                // Длинный импорт после входа показывает системное уведомление —
                // разрешение просим тут, пока диалог в руках пользователя.
                context.tryRequestNotificationPermission()
                onLoginAnixart(login, password) { ok, message ->
                    if (ok) showAnixartLoginDialog = false
                    onResult(ok, message)
                }
            },
            onSignUp = { login, email, password, onResult ->
                onSignUpAnixart(login, email, password, onResult)
            },
            onVerifySignUp = { login, email, password, hash, code, onResult ->
                context.tryRequestNotificationPermission()
                onVerifySignUpAnixart(login, email, password, hash, code) { ok, message ->
                    if (ok) showAnixartLoginDialog = false
                    onResult(ok, message)
                }
            },
            onRestore = { login, onResult ->
                onRestoreAnixart(login, onResult)
            },
            onVerifyRestore = { login, newPassword, hash, code, onResult ->
                context.tryRequestNotificationPermission()
                onVerifyRestoreAnixart(login, newPassword, hash, code) { ok, message ->
                    if (ok) showAnixartLoginDialog = false
                    onResult(ok, message)
                }
            }
        )
    }

    if (showRutrackerLogin) {
        RutrackerLoginDialog(
            onDismiss = { showRutrackerLogin = false },
            onLoggedIn = { username ->
                showRutrackerLogin = false
                rutrackerLoggedIn = true
                rutrackerUser = username.ifBlank {
                    hd.kinoshka.app.data.source.RutrackerResolver.savedUsername()
                }
            }
        )
    }

    val pickAvatar = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                loadBitmapFromUri(context, uri)
            }
            if (bitmap == null) {
                Toast.makeText(context, "Не удалось открыть изображение", Toast.LENGTH_LONG).show()
            } else {
                cropSourceBitmap = bitmap
            }
        }
    }

    val createExportFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val json = onExportLibrary()
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(json.toByteArray(Charsets.UTF_8))
            } ?: error("Не удалось открыть файл для записи")
        }
            .onSuccess { Toast.makeText(context, "Экспорт завершен", Toast.LENGTH_SHORT).show() }
            .onFailure { ex -> Toast.makeText(context, "Ошибка экспорта: ${ex.message}", Toast.LENGTH_LONG).show() }
    }

    val openImportFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: error("Не удалось прочитать файл")
            onImportLibrary(text).getOrThrow()
        }
            .onSuccess { Toast.makeText(context, "Импорт завершен", Toast.LENGTH_SHORT).show() }
            .onFailure { ex -> Toast.makeText(context, "Ошибка импорта: ${ex.message}", Toast.LENGTH_LONG).show() }
    }

    val settingsEntries = remember {
        settingsSearchEntries(
            hasPlayerSettings = true,
            showDebugSettings = BuildConfig.DEBUG,
            hasProxySettings = true
        )
    }

    // Офлайн-копия аватара Shikimori: без интернета Coil грузит файл, а не URL.
    val shikiAvatar = shikimoriAuthState.avatarUrl
        ?: avatar.takeIf { it.startsWith("http") }
    val shikiAvatarModel = rememberShikimoriAvatarModel(shikiAvatar)
    val displayAvatar = if (shikimoriAuthState.isLoggedIn && shikiAvatarModel is String) {
        shikiAvatarModel
    } else {
        avatar
    }

    fun launchExport() {
        val fileName = "kinoshka-library-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())}.json"
        createExportFile.launch(fileName)
    }

    fun launchImport() {
        openImportFile.launch(arrayOf("application/json", "text/plain"))
    }

    fun connectYandex() {
        if (hd.kinoshka.app.data.cloud.CloudBackupManager.yandexConfigured()) {
            showYandexLogin = true
        } else {
            Toast.makeText(
                context,
                "Создайте приложение на oauth.yandex.ru (тип «Доступ к API», доступы Яндекс Диска: «информация о Диске» и «папка приложения») и добавьте YANDEX_DISK_CLIENT_ID и YANDEX_DISK_CLIENT_SECRET в local.properties",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun connectWebDav() {
        showWebDavDialog = true
    }

    fun disconnectCloud() {
        hd.kinoshka.app.data.cloud.CloudBackupManager.disconnect(context)
        cloudConfig = hd.kinoshka.app.data.local.CloudSyncStore(context).getConfig()
    }

    fun uploadCloud() {
        hd.kinoshka.app.data.cloud.CloudBackupManager.uploadBackup(context)
    }

    fun restoreCloud() {
        showRestoreConfirm = true
    }

    fun autoSyncChanged(enabled: Boolean) {
        hd.kinoshka.app.data.cloud.CloudBackupManager.setAutoSync(context, enabled)
        cloudConfig = hd.kinoshka.app.data.local.CloudSyncStore(context).getConfig()
    }

    fun logoutRutracker() {
        scope.launch(Dispatchers.IO) {
            hd.kinoshka.app.data.source.RutrackerResolver.logout()
        }
        rutrackerLoggedIn = false
        rutrackerUser = null
    }

    ProfileScreenContent(
        avatar = displayAvatar,
        library = library,
        shikimoriAuthState = shikimoriAuthState,
        anixartAuthState = anixartAuthState,
        rutrackerLoggedIn = rutrackerLoggedIn,
        rutrackerUser = rutrackerUser,
        anixartImportProgress = anixartImportProgress,
        settingsEntries = settingsEntries,
        showBack = showBack,
        onBack = onBack,
        showDownloads = showDownloads,
        onOpenDownloads = onOpenDownloads,
        onOpenSettings = onOpenSettings,
        onOpenSettingsEntry = onOpenSettingsEntry,
        onOpenAbout = onOpenAbout,
        onOpenTitle = onOpenTitle,
        onAvatarClick = { pickAvatar.launch(arrayOf("image/*")) },
        onRefresh = onRefreshLibrary,
        isRefreshing = isRefreshing,
        onOpenLibraryStatus = onOpenLibraryStatus,
        onLoginShikimori = { showWebLoginDialog = true },
        onLoginAnixart = { showAnixartLoginDialog = true },
        onLoginRutracker = { showRutrackerLogin = true },
        onLogoutShikimori = onLogoutShikimori,
        onLogoutAnixart = onLogoutAnixart,
        onLogoutRutracker = ::logoutRutracker,
        cloudConfig = cloudConfig,
        cloudStatus = cloudStatus,
        onConnectYandex = ::connectYandex,
        onConnectWebDav = ::connectWebDav,
        onDisconnectCloud = ::disconnectCloud,
        onUploadCloud = ::uploadCloud,
        onRestoreCloud = ::restoreCloud,
        onAutoSyncChanged = ::autoSyncChanged,
        onExportFile = ::launchExport,
        onImportFile = ::launchImport,
        appVersion = appVersion,
        sectionBottomPadding = sectionBottomPadding
    )

    cropSourceBitmap?.let { source ->
        AvatarCropDialog(
            sourceBitmap = source,
            onDismiss = { cropSourceBitmap = null },
            onCropped = { cropped ->
                scope.launch {
                    val savedUri = withContext(Dispatchers.IO) { saveAvatarBitmap(context, cropped) }
                    onAvatarSelected(savedUri.toString())
                    cropSourceBitmap = null
                }
            }
        )
    }

    if (showYandexLogin) {
        OAuthWebLoginDialog(
            title = "Вход через Яндекс ID",
            authorizeUrl = buildYandexAuthorizeUrl(),
            redirectUri = YANDEX_VERIFICATION_REDIRECT,
            onDismiss = { showYandexLogin = false },
            onCode = { code ->
                showYandexLogin = false
                scope.launch {
                    hd.kinoshka.app.data.cloud.CloudBackupManager.loginYandex(context, code)
                        .onSuccess { Toast.makeText(context, "Яндекс Диск подключен", Toast.LENGTH_LONG).show() }
                        .onFailure {
                            Toast.makeText(context, "Ошибка входа: ${it.message}", Toast.LENGTH_LONG).show()
                        }
                    cloudConfig = hd.kinoshka.app.data.local.CloudSyncStore(context).getConfig()
                }
            }
        )
    }

    if (showWebDavDialog) {
        WebDavConfigDialog(
            onDismiss = { showWebDavDialog = false },
            onSave = { url, user, pass ->
                runCatching { hd.kinoshka.app.data.cloud.CloudBackupManager.saveWebDav(context, url, user, pass) }
                    .onSuccess {
                        showWebDavDialog = false
                        Toast.makeText(context, "WebDAV подключен", Toast.LENGTH_LONG).show()
                    }
                    .onFailure {
                        Toast.makeText(context, "Ошибка: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                cloudConfig = hd.kinoshka.app.data.local.CloudSyncStore(context).getConfig()
            }
        )
    }

    if (showRestoreConfirm) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showRestoreConfirm = false },
            title = { Text("Восстановить из облака?") },
            text = {
                Text("Локальная библиотека (статусы, прогресс, оценки, история) будет заменена содержимым резервной копии.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestoreConfirm = false
                        hd.kinoshka.app.data.cloud.CloudBackupManager.restoreFromCloud(context)
                    }
                ) { Text("Восстановить") }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreConfirm = false }) { Text("Отмена") }
            }
        )
    }
}


@Composable
internal fun Modifier.profileTopFadingEdge(
    state: LazyListState,
    fadeHeight: Dp = 96.dp
): Modifier {
    val bg = MaterialTheme.colorScheme.background
    return drawWithContent {
        drawContent()
        val fadePx = fadeHeight.toPx()
        val offset = (if (state.firstVisibleItemIndex > 0) Int.MAX_VALUE else state.firstVisibleItemScrollOffset)
            .coerceAtLeast(0)
        if (offset > 0 && fadePx > 0f) {
            val t = (offset / fadePx).coerceIn(0f, 1f)
            // smootherstep — появление без рывка на старте и мягкое насыщение.
            val strength = t * t * t * (t * (t * 6f - 15f) + 10f)
            if (strength > 0.01f) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0f to bg.copy(alpha = strength),
                        0.6f to bg.copy(alpha = strength * 0.45f),
                        1f to bg.copy(alpha = 0f),
                        startY = 0f,
                        endY = fadePx
                    )
                )
            }
        }
    }
}


/**
 * Анимация скачивания кнопки загрузок в шапке профиля — той же иконкой
 * (Icons.Rounded.Download): она съезжает вниз и гаснет, затем цикл заново.
 * Отдельно отрисованная стрелка выглядела слишком худой; вращение всей иконки
 * целиком — сломанно. Это компромисс: родной глиф + классическое движение вниз.
 */
@Composable
internal fun DownloadingArrowIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "downloadsArrow")
    val fraction by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Restart),
        label = "downloadsArrowFraction"
    )
    Icon(
        imageVector = Icons.Rounded.Download,
        contentDescription = "Загрузки",
        tint = tint.copy(alpha = 1f - fraction * 0.45f),
        modifier = modifier.graphicsLayer { translationY = fraction * 7.dp.toPx() }
    )
}




@Composable
private fun AvatarCropDialog(
    sourceBitmap: Bitmap,
    onDismiss: () -> Unit,
    onCropped: (Bitmap) -> Unit
) {
    var zoom by remember(sourceBitmap) { mutableStateOf(1f) }
    var offset by remember(sourceBitmap) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }

    val imageBitmap = remember(sourceBitmap) { sourceBitmap.asImageBitmap() }
    val density = LocalDensity.current

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background.copy(alpha = 0.96f)),
            color = Color.Transparent
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Кадрирование аватарки", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    text = "Масштабируйте и перемещайте изображение внутри круга",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color.Black.copy(alpha = 0.65f))
                        .onSizeChanged { size ->
                            viewportSize = size
                            offset = clampCropOffset(offset, zoom, viewportSize, sourceBitmap)
                        }
                        .pointerInput(sourceBitmap, viewportSize) {
                            detectTransformGestures { _, pan, gestureZoom, _ ->
                                val newZoom = (zoom * gestureZoom).coerceIn(1f, 6f)
                                val newOffset = clampCropOffset(
                                    offset = offset + pan,
                                    zoom = newZoom,
                                    viewportSize = viewportSize,
                                    sourceBitmap = sourceBitmap
                                )
                                zoom = newZoom
                                offset = newOffset
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val baseScale = calculateBaseScale(viewportSize, sourceBitmap)
                    val baseWidthDp = with(density) { (sourceBitmap.width * baseScale).toDp() }
                    val baseHeightDp = with(density) { (sourceBitmap.height * baseScale).toDp() }

                    Image(
                        bitmap = imageBitmap,
                        contentDescription = "Исходная аватарка",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .size(baseWidthDp, baseHeightDp)
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = offset.x
                                translationY = offset.y
                            }
                    )

                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                    ) {
                        drawRect(Color.Black.copy(alpha = 0.45f))
                        val radius = size.minDimension / 2f
                        drawCircle(
                            color = Color.Transparent,
                            radius = radius,
                            center = center,
                            blendMode = BlendMode.Clear
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.92f),
                            radius = radius,
                            center = center,
                            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OutlinedButton(onClick = onDismiss) { Text("Отмена") }
                    androidx.compose.foundation.layout.Spacer(modifier = Modifier.size(8.dp))
                    Button(
                        onClick = {
                            if (viewportSize.width > 0 && viewportSize.height > 0) {
                                onCropped(
                                    cropAvatarCircle(
                                        sourceBitmap = sourceBitmap,
                                        viewportSize = viewportSize,
                                        zoom = zoom,
                                        offset = offset
                                    )
                                )
                            }
                        }
                    ) {
                        Text("Применить")
                    }
                }
            }
        }
    }
}

@Composable
internal fun ActivityBars(
    values: List<Pair<String, Int>>,
    chartHeight: Dp = 110.dp,
    labelEvery: Int = 1
) {
    if (values.isEmpty()) return

    var selectedIndex by remember(values) { mutableIntStateOf(values.lastIndex) }
    val max = values.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
    var chartWidthPx by remember { mutableIntStateOf(0) }
    var headerWidthPx by remember { mutableIntStateOf(0) }

    val pickIndex: (Float, Int) -> Unit = { x, width ->
        selectedIndex = (x / width.coerceAtLeast(1) * values.size).toInt().coerceIn(0, values.size - 1)
    }

    // Дата и число просмотров над графиком, прижаты к выбранному столбцу,
    // но не уезжают за края: смещение клампится под измеренную ширину хедера.
    val slotWidthPx = chartWidthPx.toFloat() / values.size
    val headerCenterPx = slotWidthPx * selectedIndex + slotWidthPx / 2f
    val maxHeaderOffsetPx = (chartWidthPx - headerWidthPx).coerceAtLeast(0).toFloat()
    val headerOffsetPx = (headerCenterPx - headerWidthPx / 2f).coerceIn(0f, maxHeaderOffsetPx)
    val selectedValue = values[selectedIndex].second
    val barColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
    val haloColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { chartWidthPx = it.width }
        ) {
            Column(
                modifier = Modifier
                    .onSizeChanged { headerWidthPx = it.width }
                    .offset { IntOffset(headerOffsetPx.roundToInt(), 0) },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = values[selectedIndex].first,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = when {
                        selectedValue == 0 -> "нет просмотров"
                        selectedValue == 1 -> "1 просмотр"
                        selectedValue in 2..4 -> "$selectedValue просмотра"
                        else -> "$selectedValue просмотров"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(chartHeight)
                .semantics {
                    contentDescription = "Активность за ${values.size} дней. " +
                        "${values[selectedIndex].first}: $selectedValue просмотров"
                }
                .pointerInput(values) {
                    detectTapGestures { offset -> pickIndex(offset.x, size.width) }
                }
                .pointerInput(values) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset -> pickIndex(offset.x, size.width) },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            pickIndex(change.position.x, size.width)
                        }
                    )
                }
        ) {
            val slotWidth = size.width / values.size
            val barWidth = (slotWidth * 0.6f).coerceAtMost(24.dp.toPx())
            val corner = CornerRadius(4.dp.toPx())
            values.forEachIndexed { index, (_, value) ->
                // Halo под выбранным столбцом: выделение видно и на пустом дне
                if (index == selectedIndex) {
                    drawRoundRect(
                        color = haloColor,
                        topLeft = Offset(index * slotWidth + 1.dp.toPx(), 0f),
                        size = Size(slotWidth - 2.dp.toPx(), size.height),
                        cornerRadius = CornerRadius(6.dp.toPx())
                    )
                }
                val barHeight = when {
                    value > 0 -> (size.height * (value.toFloat() / max.toFloat())).coerceAtLeast(6.dp.toPx())
                    else -> 3.dp.toPx()
                }
                val left = index * slotWidth + (slotWidth - barWidth) / 2f
                drawRoundRect(
                    color = when {
                        value == 0 && index == selectedIndex -> barColor.copy(alpha = 0.45f)
                        value == 0 -> trackColor
                        else -> barColor
                    },
                    topLeft = Offset(left, size.height - barHeight),
                    size = Size(barWidth, barHeight),
                    cornerRadius = corner
                )
            }
        }

        // Под столбцами только число дня без месяца: «дд.мм» в слот не влезает
        // и режется эллипсисом. Число короткое — помещаются все 14, месяц виден в хедере.
        // Для длинных диапазонов (30 дней) подписи идут через шаг, чтобы не слипались.
        val labelStep = labelEvery.coerceAtLeast(1)
        Row(modifier = Modifier.fillMaxWidth()) {
            values.forEachIndexed { index, (label, _) ->
                val isSelected = index == selectedIndex
                val showLabel = index % labelStep == 0 || isSelected
                Text(
                    text = if (showLabel) label.substringBefore('.') else "",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    fontSize = if (values.size > 21) 9.sp else 10.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                    color = if (isSelected) barColor else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}


/** file://-модель для Coil: всегда с //, в отличие от File.toURI() («file:/…»). */
private fun avatarFileModel(file: File): String = "file://" + file.absolutePath

/** Сериализует докачку аватара: шапка и строка аккаунта дергают её одновременно. */
private val shikimoriAvatarDownloadLock = Any()

/**
 * Локальная офлайн-копия аватара Shikimori (`filesDir/avatars/shikimori_<hash>.png`):
 * без интернета Coil удалённый URL не грузит, а файл — грузит. Возвращает `file://`
 * модель, если копия уже скачана, иначе исходный URL; докачка идёт в фоне при каждом
 * показе. Хэш URL в имени: смена аватара на сайте не отдаёт stale-копию, соседи под
 * другие URL чистятся.
 */
@Composable
private fun rememberShikimoriAvatarModel(remoteUrl: String?): Any? {
    val context = LocalContext.current
    val targetName = remember(remoteUrl) {
        remoteUrl?.takeIf { it.isNotBlank() }
            ?.let { "shikimori_${it.hashCode().toUInt().toString(36)}.png" }
    }
    var localModel by remember(remoteUrl) {
        mutableStateOf(
            targetName?.let { name ->
                runCatching {
                    File(File(context.filesDir, "avatars"), name)
                        .takeIf { it.exists() }?.let(::avatarFileModel)
                }.getOrNull()
            }
        )
    }
    LaunchedEffect(remoteUrl) {
        if (targetName == null || remoteUrl.isNullOrBlank()) return@LaunchedEffect
        val fresh = withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "avatars").apply { mkdirs() }
                // Всё файловое — под локом: два показа (шапка + строка аккаунта)
                // иначе чистят чужой tmp и пишут один файл параллельно.
                synchronized(shikimoriAvatarDownloadLock) {
                    dir.listFiles { f ->
                        f.isFile && f.name.startsWith("shikimori_") &&
                            (f.name.endsWith(".tmp") || (f.name.endsWith(".png") && f.name != targetName))
                    }?.forEach { it.delete() }
                    val target = File(dir, targetName)
                    if (!target.exists()) {
                        downloadToFile(remoteUrl, File(dir, "$targetName.tmp"), target)
                    }
                    target.takeIf { it.exists() }?.let(::avatarFileModel)
                }
            }.getOrNull()
        }
        if (fresh != null) localModel = fresh
    }
    return localModel ?: remoteUrl?.takeIf { it.isNotBlank() }
}

/** Скачивание по URL в [target] через временный файл, с ручным обходом редиректов. */
private fun downloadToFile(url: String, tmp: File, target: File) {
    var current = java.net.URL(url)
    var redirects = 0
    while (true) {
        val conn = (current.openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", "KinoshkaApp")
        }
        try {
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                    ?: throw java.io.IOException("redirect without Location")
                if (redirects++ >= 5) throw java.io.IOException("too many redirects")
                current = java.net.URL(current, location)
                continue
            }
            if (code != java.net.HttpURLConnection.HTTP_OK) {
                throw java.io.IOException("http $code")
            }
            conn.inputStream.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            conn.disconnect()
        }
        break
    }
    if (tmp.length() == 0L) {
        tmp.delete()
        throw java.io.IOException("empty body")
    }
    if (!tmp.renameTo(target)) {
        tmp.copyTo(target, overwrite = true)
        tmp.delete()
    }
}

private fun loadBitmapFromUri(context: Context, uri: Uri): Bitmap? {
    return runCatching {
        val decoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
            android.graphics.ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Media.getBitmap(context.contentResolver, uri)
        }
        if (decoded.config != Bitmap.Config.ARGB_8888) {
            decoded.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            decoded
        }
    }.getOrNull()
}

private fun calculateBaseScale(viewportSize: IntSize, sourceBitmap: Bitmap): Float {
    if (viewportSize.width == 0 || viewportSize.height == 0) return 1f
    val sw = sourceBitmap.width.toFloat()
    val sh = sourceBitmap.height.toFloat()
    val vw = viewportSize.width.toFloat()
    val vh = viewportSize.height.toFloat()
    return max(vw / sw, vh / sh)
}

private fun clampCropOffset(
    offset: Offset,
    zoom: Float,
    viewportSize: IntSize,
    sourceBitmap: Bitmap
): Offset {
    if (viewportSize.width == 0 || viewportSize.height == 0) return Offset.Zero
    val baseScale = calculateBaseScale(viewportSize, sourceBitmap)
    val drawWidth = sourceBitmap.width * baseScale * zoom
    val drawHeight = sourceBitmap.height * baseScale * zoom
    val maxX = max(0f, (drawWidth - viewportSize.width) / 2f)
    val maxY = max(0f, (drawHeight - viewportSize.height) / 2f)
    return Offset(
        x = offset.x.coerceIn(-maxX, maxX),
        y = offset.y.coerceIn(-maxY, maxY)
    )
}

private fun cropAvatarCircle(
    sourceBitmap: Bitmap,
    viewportSize: IntSize,
    zoom: Float,
    offset: Offset
): Bitmap {
    val outSize = 720
    val viewportW = viewportSize.width.coerceAtLeast(1)
    val viewportH = viewportSize.height.coerceAtLeast(1)
    val baseScale = calculateBaseScale(viewportSize, sourceBitmap)
    val drawWidth = sourceBitmap.width * baseScale * zoom
    val drawHeight = sourceBitmap.height * baseScale * zoom

    // First render exactly what user sees in crop viewport.
    val viewportBitmap = Bitmap.createBitmap(viewportW, viewportH, Bitmap.Config.ARGB_8888)
    val viewportCanvas = AndroidCanvas(viewportBitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    val left = (viewportW - drawWidth) / 2f + offset.x
    val top = (viewportH - drawHeight) / 2f + offset.y
    val dstRect = RectF(left, top, left + drawWidth, top + drawHeight)
    viewportCanvas.drawBitmap(sourceBitmap, null, dstRect, paint)

    val cropSize = min(viewportW, viewportH)
    val cropLeft = ((viewportW - cropSize) / 2f).toInt().coerceAtLeast(0)
    val cropTop = ((viewportH - cropSize) / 2f).toInt().coerceAtLeast(0)
    val srcCropRect = Rect(
        cropLeft,
        cropTop,
        (cropLeft + cropSize).coerceAtMost(viewportW),
        (cropTop + cropSize).coerceAtMost(viewportH)
    )
    val dstSquareRect = RectF(0f, 0f, outSize.toFloat(), outSize.toFloat())

    val square = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
    val squareCanvas = AndroidCanvas(square)
    squareCanvas.drawBitmap(viewportBitmap, srcCropRect, dstSquareRect, paint)
    viewportBitmap.recycle()

    val circle = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
    val circleCanvas = AndroidCanvas(circle)
    val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    circleCanvas.drawCircle(outSize / 2f, outSize / 2f, outSize / 2f, maskPaint)
    maskPaint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
    circleCanvas.drawBitmap(square, 0f, 0f, maskPaint)

    return circle
}

private fun saveAvatarBitmap(context: Context, bitmap: Bitmap): Uri {
    val dir = File(context.filesDir, "avatars").apply { mkdirs() }
    val file = File(dir, "avatar_${System.currentTimeMillis()}.png")
    FileOutputStream(file).use { output ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
    }
    return Uri.fromFile(file)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShikimoriWebLoginDialog(
    onDismiss: () -> Unit,
    onSuccess: (token: String, userId: Int, nickname: String, avatarUrl: String?) -> Unit
) {
    var isLoading by remember { mutableStateOf(true) }
    val clientId = hd.kinoshka.app.BuildConfig.SHIKIMORI_CLIENT_ID
    // Без скоупа user_rates Shikimori отклоняет создание/обновление/удаление оценок (403):
    // библиотека тогда только читалась, а любые правки «не сохранялись». Существующим
    // пользователям нужен перелогин — токены со старым (пустым) скоупом права не получат.
    val oauthUrl = "https://shiki-mori.com/oauth/authorize?client_id=$clientId&redirect_uri=urn:ietf:wg:oauth:2.0:oob&response_type=code&scope=user_rates"

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Вход через Shikimori (OAuth2)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Закрыть")
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { ctx ->
                            val webView = WebView(ctx)
                            webView.layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            webView.settings.javaScriptEnabled = true
                            webView.settings.domStorageEnabled = true
                            webView.settings.userAgentString = "KinoshkaApp"

                            webView.webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    isLoading = true
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    isLoading = false
                                    // With OOB redirect, the code is displayed as text on the page
                                    // Try to extract it using JavaScript
                                    view?.evaluateJavascript(
                                        """
                                        (function() {
                                            var body = document.body.innerText;
                                            var match = body.match(/Код авторизации[:\s]*([a-zA-Z0-9_-]+)/i) || body.match(/Authorization code[:\s]*([a-zA-Z0-9_-]+)/i);
                                            if (match && match[1]) {
                                                console.log('AUTH_CODE:' + match[1]);
                                            }
                                        })();
                                        """.trimIndent(),
                                        null
                                    )
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val url = request?.url?.toString() ?: return false
                                    // Check if the URL contains the authorization code
                                    if (url.contains("code=")) {
                                        val code = url.substringAfter("code=").substringBefore("&")
                                        if (code.isNotBlank()) {
                                            onSuccess(code, 0, "", null)
                                            onDismiss()
                                            return true
                                        }
                                    }
                                    return false
                                }
                            }
                            webView.webChromeClient = object : WebChromeClient() {
                                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                    val msg = consoleMessage?.message() ?: ""
                                    if (msg.startsWith("AUTH_CODE:")) {
                                        val code = msg.removePrefix("AUTH_CODE:").trim()
                                        if (code.isNotBlank()) {
                                            onSuccess(code, 0, "", null)
                                            onDismiss()
                                        }
                                    }
                                    return super.onConsoleMessage(consoleMessage)
                                }
                            }
                            webView.loadUrl(oauthUrl)
                            webView
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
        }
    }
}

// Yandex's built-in "confirmation code" redirect (always registered, can't be removed):
// after consent the webview lands on this page carrying ?code=..., which the login dialog
// captures — no custom redirect URI needs to be registered in the OAuth console.
internal const val YANDEX_VERIFICATION_REDIRECT = "https://oauth.yandex.ru/verification_code"

internal fun buildYandexAuthorizeUrl(): String {
    // No redirect_uri: Yandex serves the code on its verification page (OOB-style flow).
    return "https://oauth.yandex.ru/authorize?response_type=code" +
        "&client_id=${hd.kinoshka.app.BuildConfig.YANDEX_DISK_CLIENT_ID}"
}


@Composable
internal fun WebDavConfigDialog(
    onDismiss: () -> Unit,
    onSave: (url: String, user: String, password: String) -> Unit
) {
    // Как хосты в Termius: адрес, порт, путь и доступ — URL собирается сам.
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("443") }
    var path by remember { mutableStateOf("/") }
    var useHttps by remember { mutableStateOf(true) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val portNumber = port.toIntOrNull()?.takeIf { it in 1..65535 }
    val cleanHost = host.trim().trimEnd('/')
    val cleanPath = path.trim().trim('/').let { if (it.isEmpty()) "" else "/$it" }
    val previewUrl = if (cleanHost.isEmpty()) {
        ""
    } else {
        "${if (useHttps) "https" else "http"}://$cleanHost${if (portNumber != null) ":$portNumber" else ""}$cleanPath"
    }
    val canSave = cleanHost.isNotEmpty() && portNumber != null && user.isNotBlank() && password.isNotBlank()
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Подключение WebDAV") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("Адрес (IP или домен)") },
                    placeholder = { Text("192.168.1.10") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit).take(5) },
                        label = { Text("Порт") },
                        singleLine = true,
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                        ),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = path,
                        onValueChange = { path = it },
                        label = { Text("Папка") },
                        placeholder = { Text("/") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(text = "HTTPS", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = useHttps, onCheckedChange = { useHttps = it })
                }
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it },
                    label = { Text("Логин") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Пароль") },
                    singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (previewUrl.isNotEmpty()) {
                    Text(
                        text = "Копия: $previewUrl/Kinoshka/library_backup.json",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(previewUrl, user, password) },
                enabled = canSave && previewUrl.isNotEmpty()
            ) { Text("Подключить") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Отмена") }
        }
    )
}

private enum class AnixartAuthMode {
    LOGIN,
    SIGN_UP_FORM,
    SIGN_UP_CODE,
    RESTORE_FORM,
    RESTORE_CODE
}

@Composable
internal fun AnixartLoginDialog(
    onDismiss: () -> Unit,
    onLogin: (login: String, password: String, onResult: (Boolean, String?) -> Unit) -> Unit,
    onSignUp: (login: String, email: String, password: String, onResult: (Boolean, String?, String?) -> Unit) -> Unit = { _, _, _, _ -> },
    onVerifySignUp: (login: String, email: String, password: String, hash: String, code: String, onResult: (Boolean, String?) -> Unit) -> Unit = { _, _, _, _, _, _ -> },
    onRestore: (login: String, onResult: (Boolean, String?, String?) -> Unit) -> Unit = { _, _ -> },
    onVerifyRestore: (login: String, newPassword: String, hash: String, code: String, onResult: (Boolean, String?) -> Unit) -> Unit = { _, _, _, _, _ -> }
) {
    var mode by remember { mutableStateOf(AnixartAuthMode.LOGIN) }
    var login by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var pendingHash by remember { mutableStateOf<String?>(null) }
    var passwordVisible by remember { mutableStateOf(false) }
    var newPasswordVisible by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun switchMode(next: AnixartAuthMode) {
        mode = next
        error = null
        busy = false
    }

    val titleText = when (mode) {
        AnixartAuthMode.LOGIN -> "Вход в Anixart"
        AnixartAuthMode.SIGN_UP_FORM -> "Регистрация в Anixart"
        AnixartAuthMode.SIGN_UP_CODE -> "Подтверждение почты"
        AnixartAuthMode.RESTORE_FORM -> "Восстановление пароля"
        AnixartAuthMode.RESTORE_CODE -> "Новый пароль"
    }
    val subtitleText = when (mode) {
        AnixartAuthMode.LOGIN -> "Синхронизируются списки (статусы). Пароль нигде не сохраняется."
        AnixartAuthMode.SIGN_UP_FORM -> "Придумайте логин и пароль, код подтверждения придёт на почту."
        AnixartAuthMode.SIGN_UP_CODE -> "Введите код из письма, отправленного на $email."
        AnixartAuthMode.RESTORE_FORM -> "Введите логин аккаунта — код придёт на привязанную почту."
        AnixartAuthMode.RESTORE_CODE -> "Введите код из письма и придумайте новый пароль."
    }
    val primaryText = when (mode) {
        AnixartAuthMode.LOGIN -> "Войти"
        AnixartAuthMode.SIGN_UP_FORM -> "Продолжить"
        AnixartAuthMode.SIGN_UP_CODE -> "Подтвердить"
        AnixartAuthMode.RESTORE_FORM -> "Отправить код"
        AnixartAuthMode.RESTORE_CODE -> "Сменить пароль и войти"
    }
    val primaryEnabled = !busy && when (mode) {
        AnixartAuthMode.LOGIN -> login.isNotBlank() && password.isNotEmpty()
        AnixartAuthMode.SIGN_UP_FORM -> login.isNotBlank() && email.isNotBlank() && password.isNotEmpty()
        AnixartAuthMode.SIGN_UP_CODE -> code.isNotBlank() && pendingHash != null
        AnixartAuthMode.RESTORE_FORM -> login.isNotBlank()
        AnixartAuthMode.RESTORE_CODE -> code.isNotBlank() && newPassword.isNotEmpty() && pendingHash != null
    }

    fun onPrimary() {
        busy = true
        error = null
        when (mode) {
            AnixartAuthMode.LOGIN -> onLogin(login, password) { ok, message ->
                busy = false
                if (!ok) error = message ?: "Вход не удался"
            }
            AnixartAuthMode.SIGN_UP_FORM -> onSignUp(login, email, password) { ok, message, hash ->
                busy = false
                if (ok && hash != null) {
                    pendingHash = hash
                    code = ""
                    switchMode(AnixartAuthMode.SIGN_UP_CODE)
                } else {
                    error = message ?: "Регистрация не удалась"
                }
            }
            AnixartAuthMode.SIGN_UP_CODE -> {
                val hash = pendingHash
                if (hash == null) {
                    busy = false
                    error = "Сессия устарела — запросите код заново"
                } else {
                    onVerifySignUp(login, email, password, hash, code) { ok, message ->
                        busy = false
                        if (!ok) error = message ?: "Подтверждение не удалось"
                    }
                }
            }
            AnixartAuthMode.RESTORE_FORM -> onRestore(login) { ok, message, hash ->
                busy = false
                if (ok && hash != null) {
                    pendingHash = hash
                    code = ""
                    newPassword = ""
                    switchMode(AnixartAuthMode.RESTORE_CODE)
                } else {
                    error = message ?: "Не удалось отправить код"
                }
            }
            AnixartAuthMode.RESTORE_CODE -> {
                val hash = pendingHash
                if (hash == null) {
                    busy = false
                    error = "Сессия устарела — запросите код заново"
                } else {
                    onVerifyRestore(login, newPassword, hash, code) { ok, message ->
                        busy = false
                        if (!ok) error = message ?: "Смена пароля не удалась"
                    }
                }
            }
        }
    }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Image(
                    painter = painterResource(hd.kinoshka.app.R.drawable.ic_src_anixart),
                    contentDescription = null,
                    modifier = Modifier.size(40.dp)
                )
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                when (mode) {
                    AnixartAuthMode.LOGIN -> {
                        OutlinedTextField(
                            value = login,
                            onValueChange = { login = it; error = null },
                            label = { Text("Логин") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it; error = null },
                            label = { Text("Пароль") },
                            singleLine = true,
                            visualTransformation = if (passwordVisible) {
                                androidx.compose.ui.text.input.VisualTransformation.None
                            } else {
                                androidx.compose.ui.text.input.PasswordVisualTransformation()
                            },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                            ),
                            trailingIcon = {
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(
                                        imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = if (passwordVisible) "Скрыть пароль" else "Показать пароль"
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            TextButton(
                                onClick = { switchMode(AnixartAuthMode.RESTORE_FORM) },
                                enabled = !busy
                            ) { Text("Забыли пароль?") }
                        }
                    }
                    AnixartAuthMode.SIGN_UP_FORM -> {
                        OutlinedTextField(
                            value = login,
                            onValueChange = { login = it; error = null },
                            label = { Text("Логин") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it; error = null },
                            label = { Text("Email") },
                            placeholder = { Text("you@example.com") },
                            singleLine = true,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Email
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it; error = null },
                            label = { Text("Пароль") },
                            singleLine = true,
                            visualTransformation = if (passwordVisible) {
                                androidx.compose.ui.text.input.VisualTransformation.None
                            } else {
                                androidx.compose.ui.text.input.PasswordVisualTransformation()
                            },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                            ),
                            trailingIcon = {
                                IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                    Icon(
                                        imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = if (passwordVisible) "Скрыть пароль" else "Показать пароль"
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    AnixartAuthMode.SIGN_UP_CODE -> {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it.filter(Char::isDigit).take(8); error = null },
                            label = { Text("Код из письма") },
                            placeholder = { Text("0000") },
                            singleLine = true,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        TextButton(
                            onClick = {
                                busy = true
                                error = null
                                onSignUp(login, email, password) { ok, message, hash ->
                                    busy = false
                                    if (ok && hash != null) {
                                        pendingHash = hash
                                        error = null
                                    } else {
                                        error = message ?: "Не удалось отправить код повторно"
                                    }
                                }
                            },
                            enabled = !busy
                        ) { Text("Отправить код повторно") }
                    }
                    AnixartAuthMode.RESTORE_FORM -> {
                        OutlinedTextField(
                            value = login,
                            onValueChange = { login = it; error = null },
                            label = { Text("Логин") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    AnixartAuthMode.RESTORE_CODE -> {
                        OutlinedTextField(
                            value = code,
                            onValueChange = { code = it.filter(Char::isDigit).take(8); error = null },
                            label = { Text("Код из письма") },
                            placeholder = { Text("0000") },
                            singleLine = true,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newPassword,
                            onValueChange = { newPassword = it; error = null },
                            label = { Text("Новый пароль") },
                            singleLine = true,
                            visualTransformation = if (newPasswordVisible) {
                                androidx.compose.ui.text.input.VisualTransformation.None
                            } else {
                                androidx.compose.ui.text.input.PasswordVisualTransformation()
                            },
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Password
                            ),
                            trailingIcon = {
                                IconButton(onClick = { newPasswordVisible = !newPasswordVisible }) {
                                    Icon(
                                        imageVector = if (newPasswordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = if (newPasswordVisible) "Скрыть пароль" else "Показать пароль"
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (mode == AnixartAuthMode.LOGIN) {
                    HorizontalDivider()
                    OutlinedButton(
                        onClick = { switchMode(AnixartAuthMode.SIGN_UP_FORM) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("Создать аккаунт") }
                } else {
                    TextButton(
                        onClick = { switchMode(AnixartAuthMode.LOGIN) },
                        enabled = !busy
                    ) { Text("Назад к входу") }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = ::onPrimary,
                enabled = primaryEnabled
            ) { Text(primaryText) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Отмена") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OAuthWebLoginDialog(
    title: String,
    authorizeUrl: String,
    redirectUri: String,
    onDismiss: () -> Unit,
    onCode: (String) -> Unit
) {
    var isLoading by remember { mutableStateOf(true) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Закрыть")
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        factory = { ctx ->
                            val webView = WebView(ctx)
                            webView.layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            webView.settings.javaScriptEnabled = true
                            webView.settings.domStorageEnabled = true
                            var codeHandled = false

                            fun deliverCode(code: String?): Boolean {
                                if (codeHandled || code.isNullOrBlank()) return false
                                codeHandled = true
                                onCode(code)
                                return true
                            }

                            webView.webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    isLoading = true
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    isLoading = false
                                    if (url?.startsWith(redirectUri) != true) return
                                    // Primary path: ?code=... in the URL. Fallback: some providers
                                    // (Yandex verification_code) render the code only in the page
                                    // body — scrape it like the Shikimori dialog does.
                                    val fromUrl = Uri.parse(url).getQueryParameter("code")
                                    if (deliverCode(fromUrl)) return
                                    view?.evaluateJavascript(
                                        """
                                        (function() {
                                            var m = window.location.search.match(/code=([a-zA-Z0-9_-]+)/);
                                            if (m && m[1]) return m[1];
                                            var text = (document.body && document.body.innerText) || '';
                                            var t = text.match(/(?:код подтверждения|verification code|confirmation code)[^a-zA-Z0-9]*([a-zA-Z0-9_-]{4,})/i);
                                            return t ? t[1] : '';
                                        })();
                                        """.trimIndent()
                                    ) { result ->
                                        val scraped = result?.trim()?.removeSurrounding("\"")
                                        deliverCode(scraped?.ifBlank { null })
                                    }
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean {
                                    val url = request?.url?.toString() ?: return false
                                    if (url.startsWith(redirectUri)) {
                                        val code = Uri.parse(url).getQueryParameter("code")
                                        if (deliverCode(code)) return true
                                    }
                                    return false
                                }
                            }
                            webView.loadUrl(authorizeUrl)
                            webView
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (isLoading) {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }
                }
            }
        }
    }
}
