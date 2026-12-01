package hd.kinoshka.app.ui.components

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.framework.CastContext
import hd.kinoshka.app.data.cast.CastDiagnostics
import hd.kinoshka.app.data.cast.CastDiscovery
import hd.kinoshka.app.data.cast.PcCastClient
import hd.kinoshka.app.data.cast.PcCastDevice
import kotlinx.coroutines.launch

/**
 * Единый каст-пикер в стиле приложения: вместо квадратного системного
 * MediaRouteChooserDialog — скруглённая карточка 28.dp с компьютерами
 * «Киношки» и Google Cast-маршрутами.
 *
 * @param onPcSelected null — секция компьютеров скрыта (например, в плеере,
 *   где уже играет локальный поток и отправить его на ПК нечем).
 * @param onSystemChooser безопасный фолбэк на системный выбор ТВ, если
 *   маршрут не удалось выбрать средствами MediaRouter.
 */
@Composable
fun CastTargetPickerDialog(
    onDismiss: () -> Unit,
    onCastRouteSelected: (MediaRouter.RouteInfo) -> Unit,
    onPcSelected: ((PcCastDevice) -> Unit)? = null,
    onSystemChooser: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val mediaRouter = remember(appContext) { MediaRouter.getInstance(appContext) }
    // CastContext регистрирует Cast-провайдер и знает mergedSelector (категория
    // default-receiver + app id из CastOptions). Без него MediaRouter видел
    // только Bluetooth-наушники и не запускал поиск ТВ.
    val discoverySelector = remember(appContext) {
        val builder = MediaRouteSelector.Builder()
        CastDiscovery.discoverySelector.controlCategories.forEach { builder.addControlCategory(it) }
        runCatching {
            CastContext.getSharedInstance(appContext).mergedSelector?.controlCategories
        }.getOrNull()?.forEach { builder.addControlCategory(it) }
        builder.build()
    }
    var refreshTick by remember { mutableIntStateOf(0) }

    var castRoutes by remember { mutableStateOf<List<MediaRouter.RouteInfo>>(emptyList()) }
    var pcs by remember { mutableStateOf<List<PcCastDevice>>(emptyList()) }
    var discovering by remember { mutableStateOf(onPcSelected != null) }
    var manualHost by remember { mutableStateOf("") }
    var connecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var diagnosticsExpanded by remember { mutableStateOf(false) }
    var diagnosticsDump by remember { mutableStateOf("") }

    // Android 13+ отдаёт mDNS-пакеты только с NEARBY_WIFI_DEVICES. Без него
    // системный Google Cast видит ТВ (у него разрешение есть), а приложение — нет.
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshTick++ }
    LaunchedEffect(Unit) {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (ContextCompat.checkSelfPermission(appContext, permission) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { permissionLauncher.launch(permission) }
        }
    }

    // Широкий discovery: слушаем ВСЕ не-дефолтные маршруты, а не только
    // categoryForCast(default receiver). Иначе ТВ, который умеет лишь
    // зеркалирование или рекламирует собственный Cast-канал, пропадал из списка.
    DisposableEffect(mediaRouter, discoverySelector, refreshTick) {
        CastDiagnostics.probe(
            appContext,
            mediaRouter,
            if (refreshTick == 0) "открытие пикера" else "пересканирование #$refreshTick",
        )

        // Диагностику обновляем в том числе из route-callback'ов: при выключенном
        // ТВ важно видеть весь список MediaRouter (default/disabled тоже), а не
        // только отфильтрованные строки UI.
        fun refreshRoutes() {
            val allRoutes = mediaRouter.routes
            // Bluetooth-наушники/колонки приходят в MediaRouter как remote playback
            // и раньше попадали в список «Телевизоры». Для каста видео они бесполезны:
            // оставляем ТВ/приставки/компьютеры, аудио-маршруты скрываем.
            val all = allRoutes.filter { route ->
                !route.isDefault && route.isEnabled &&
                    route.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH &&
                    route.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER &&
                    route.deviceType != MediaRouter.RouteInfo.DEVICE_TYPE_GROUP
            }
            castRoutes = all.sortedWith(
                compareByDescending<MediaRouter.RouteInfo> { CastDiscovery.isCastRoute(it) }
                    .thenBy { it.name.lowercase() }
            )
            CastDiagnostics.recordRoutes(mediaRouter)
            diagnosticsDump = CastDiagnostics.dump()
            CastDiagnostics.log()
            Log.i(
                "CastDiscovery",
                "found=${all.size} " + all.joinToString("; ") { route ->
                    "${route.name}|cast=${CastDiscovery.isCastRoute(route)}" +
                        "|mirror=${CastDiscovery.isRemoteDisplay(route)}"
                }
            )
        }
        val callback = object : MediaRouter.Callback() {
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
            override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refreshRoutes()
        }
        mediaRouter.addCallback(
            discoverySelector,
            callback,
            MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or
                MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN or
                MediaRouter.CALLBACK_FLAG_UNFILTERED_EVENTS
        )
        refreshRoutes()
        onDispose { mediaRouter.removeCallback(callback) }
    }

    fun refreshPcs() {
        if (onPcSelected == null) return
        discovering = true
        error = null
        scope.launch {
            val discovered = runCatching { PcCastClient.discover(appContext) }.getOrDefault(emptyList())
            pcs = discovered
            discovering = false
        }
    }

    LaunchedEffect(Unit) {
        if (onPcSelected != null) {
            val discovered = runCatching { PcCastClient.discover(appContext) }.getOrDefault(emptyList())
            pcs = discovered
            discovering = false
        }
    }

    fun openSystemCastSettings() {
        val intent = Intent("android.settings.CAST_SETTINGS")
        val opened = runCatching { context.startActivity(intent) }.isSuccess
        if (!opened) onSystemChooser?.invoke()
        Toast.makeText(
            context,
            "Этот ТВ умеет только зеркалирование — включите трансляцию экрана " +
                "в системном Google Cast",
            Toast.LENGTH_LONG
        ).show()
    }

    fun connect(host: String) {
        val clean = host.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore('/')
            .trim()
        if (clean.isBlank()) {
            error = "Введите IP-адрес компьютера"
            return
        }
        val hostPart = clean.substringBefore(':').trim()
        val port = clean.substringAfter(':', PcCastClient.DEFAULT_PORT.toString()).toIntOrNull()
            ?: PcCastClient.DEFAULT_PORT
        if (hostPart.isBlank()) {
            error = "Введите IP-адрес компьютера"
            return
        }
        connecting = true
        error = null
        scope.launch {
            val device = PcCastClient.info(hostPart, port)
            connecting = false
            if (device == null) {
                error = "ПК не отвечает. Проверьте, что «Киношка» запущена на компьютере " +
                    "и разрешена в брандмауэре Windows (частная сеть)."
            } else {
                onPcSelected?.invoke(device)
            }
        }
    }

    val discoveryPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }
    val discoveryPermissionDenied =
        ContextCompat.checkSelfPermission(appContext, discoveryPermission) !=
            PackageManager.PERMISSION_GRANTED

    fun rescan() {
        // refreshTick пересоздаёт DisposableEffect: callback снимается и
        // добавляется заново, а probe пишет свежий снимок в CastDiagnostics.
        refreshTick++
        Toast.makeText(context, "Сканирую заново…", Toast.LENGTH_SHORT).show()
    }

    fun refreshDiagnostics(reason: String) {
        CastDiagnostics.probe(appContext, mediaRouter, reason)
        diagnosticsDump = CastDiagnostics.dump()
        CastDiagnostics.log()
    }

    fun copyDiagnostics() {
        refreshDiagnostics("копирование диагностики")
        val clipboard = appContext.getSystemService(ClipboardManager::class.java)
        val copied = clipboard != null && runCatching {
            clipboard.setPrimaryClip(
                ClipData.newPlainText("Kino Cast diagnostics", diagnosticsDump)
            )
        }.isSuccess
        Toast.makeText(
            context,
            if (copied) "Диагностика скопирована" else "Не удалось скопировать диагностику",
            Toast.LENGTH_SHORT,
        ).show()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = Modifier
                    .width((maxWidth * 0.92f).coerceAtMost(560.dp))
                    .heightIn(max = maxHeight * 0.92f)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 10.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 22.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .background(
                                    MaterialTheme.colorScheme.primaryContainer,
                                    CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Cast,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Транслировать на",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Телевизор или компьютер в этой сети",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = "Закрыть",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    // ---- Google Cast ----
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Телевизоры",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        if (castRoutes.isEmpty()) {
                            Text(
                                text = "поиск…",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(
                            onClick = { refreshTick++ },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = "Искать телевизоры снова",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (castRoutes.isEmpty()) {
                        if (discoveryPermissionDenied) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Нет разрешения на поиск устройств рядом — " +
                                        "Cast не сможет найти ТВ.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    onClick = {
                                        runCatching { permissionLauncher.launch(discoveryPermission) }
                                    },
                                ) {
                                    Text("Разрешить")
                                }
                            }
                        }
                        Text(
                            text = "Пока не найдены. Включите ТВ/приставку и проверьте, " +
                                "что телефон и ТВ в одной Wi-Fi сети. Если системный " +
                                "Google Cast видит ТВ, нажмите «Пересканировать» и " +
                                "откройте «Диагностику».",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        if (castRoutes.any { !CastDiscovery.isCastRoute(it) }) {
                            Text(
                                text = "Устройства с подписью «Зеркалирование экрана» " +
                                    "не принимают видео напрямую — для них откроется " +
                                    "системный Google Cast.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        castRoutes.forEach { route ->
                            DeviceRow(
                                icon = Icons.Filled.Tv,
                                title = route.name,
                                subtitle = CastDiscovery.subtitle(route),
                                onClick = {
                                    if (CastDiscovery.isCastRoute(route)) {
                                        onCastRouteSelected(route)
                                    } else {
                                        openSystemCastSettings()
                                    }
                                },
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            onClick = ::rescan,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Пересканировать")
                        }
                        TextButton(
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            onClick = {
                                if (!diagnosticsExpanded) {
                                    refreshDiagnostics("открытие диагностики")
                                }
                                diagnosticsExpanded = !diagnosticsExpanded
                            },
                        ) {
                            Text("Диагностика")
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                imageVector = if (diagnosticsExpanded) {
                                    Icons.Filled.ExpandLess
                                } else {
                                    Icons.Filled.ExpandMore
                                },
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    if (diagnosticsExpanded) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "Снимок для проверки Cast",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        onClick = ::copyDiagnostics,
                                    ) {
                                        Text("Скопировать")
                                    }
                                }
                                SelectionContainer {
                                    Text(
                                        text = diagnosticsDump.ifBlank {
                                            "Диагностика ещё не собрана"
                                        },
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }

                    // ---- Компьютеры с «Киношкой» ----
                    if (onPcSelected != null) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Компьютеры",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = ::refreshPcs,
                                enabled = !discovering,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Refresh,
                                    contentDescription = "Искать снова",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        when {
                            discovering -> Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = "Ищу компьютеры в сети…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            pcs.isEmpty() -> Text(
                                text = "ПК не найден. Проверьте Wi-Fi и брандмауэр Windows — " +
                                    "или введите IP компьютера ниже.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            else -> pcs.forEach { pc ->
                                DeviceRow(
                                    icon = Icons.Filled.Computer,
                                    title = pc.name,
                                    subtitle = "http://${pc.host}:${pc.port}",
                                    onClick = { onPcSelected?.invoke(pc) },
                                )
                            }
                        }

                        Text(
                            text = "Не нашли компьютер? Введите IP",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = manualHost,
                                onValueChange = { manualHost = it },
                                placeholder = { Text("192.168.1.10") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = { connect(manualHost) },
                                enabled = !connecting,
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                if (connecting) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                } else {
                                    Text("Подключить")
                                }
                            }
                        }
                        error?.let {
                            Text(
                                text = it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    if (onSystemChooser != null) {
                        TextButton(
                            onClick = onSystemChooser,
                            modifier = Modifier.align(Alignment.CenterHorizontally),
                        ) {
                            Text("Не видно устройство? Системный выбор ТВ")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.Filled.Cast,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
