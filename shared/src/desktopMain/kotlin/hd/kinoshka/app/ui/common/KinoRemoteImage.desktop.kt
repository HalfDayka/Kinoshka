package hd.kinoshka.app.ui.common

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import hd.kinoshka.app.utils.DohFallbackDns
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

private val imageCacheDir: File =
    File(System.getProperty("user.home"), ".kino-desktop/image-cache").apply { mkdirs() }

private val imageHttp: OkHttpClient = OkHttpClient.Builder()
    // Тот же DoH, что у Android-загрузчика: системный DNS на РФ-сетях
    // отравлен для shikimori/smarthard, из-за чего обложки «не грузятся».
    .dns(DohFallbackDns)
    .cache(Cache(imageCacheDir, 256L * 1024L * 1024L))
    .dispatcher(Dispatcher().apply {
        maxRequests = 12
        maxRequestsPerHost = 6
    })
    .addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        val isImage = response.isSuccessful &&
            response.body?.contentType()?.type?.startsWith("image") == true
        if (isImage) {
            response.newBuilder()
                .header("Cache-Control", "public, max-age=604800, immutable")
                .build()
        } else {
            response
        }
    }
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS)
    .build()

private const val IMAGE_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

// ---- Decoded bitmap LRU + in-flight dedupe ----
// Without this every navigation re-downloaded and re-decoded every cover.
private const val DECODED_CACHE_BUDGET = 128L * 1024L * 1024L
private val decodedLock = Any()
private val decodedCache = LinkedHashMap<String, ImageBitmap>(64, 0.75f, true)
private var decodedBytes = 0L

private val loaderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val inFlight = ConcurrentHashMap<String, Deferred<ImageBitmap?>>()

private fun targetBucket(targetMaxPx: Int): Int =
    if (targetMaxPx <= 0) 0 else ((targetMaxPx + 63) / 64) * 64

private fun cacheKey(url: String, targetMaxPx: Int): String =
    "$url@${targetBucket(targetMaxPx)}"

private fun getDecoded(key: String): ImageBitmap? = synchronized(decodedLock) {
    decodedCache[key]
}

private fun putDecoded(key: String, bitmap: ImageBitmap) = synchronized(decodedLock) {
    decodedCache.put(key, bitmap)?.let {
        decodedBytes -= it.width.toLong() * it.height * 4
    }
    decodedBytes += bitmap.width.toLong() * bitmap.height * 4
    val iterator = decodedCache.entries.iterator()
    while (decodedBytes > DECODED_CACHE_BUDGET && iterator.hasNext()) {
        val eldest = iterator.next()
        decodedBytes -= eldest.value.width.toLong() * eldest.value.height * 4
        iterator.remove()
    }
}

private fun loadImage(url: String, targetMaxPx: Int): Deferred<ImageBitmap?> {
    val key = cacheKey(url, targetMaxPx)
    getDecoded(key)?.let { return CompletableDeferred(it) }
    val created = loaderScope.async {
        decodeUrl(url, targetMaxPx)?.also { putDecoded(key, it) }
    }
    val existing = inFlight.putIfAbsent(key, created)
    if (existing != null) {
        created.cancel()
        return existing
    }
    created.invokeOnCompletion { inFlight.remove(key, created) }
    return created
}

private suspend fun decodeUrl(url: String, targetMaxPx: Int): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        if (url.startsWith("file:", ignoreCase = true)) {
            java.io.File(java.net.URI(url)).readBytes()
        } else {
            val request = Request.Builder().url(url).header("User-Agent", IMAGE_UA).build()
            imageHttp.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else response.body.bytes()
            }
        }
    }.getOrNull()?.let { bytes ->
        runCatching {
            val image = Image.makeFromEncoded(bytes)
            // HD anime posters are 1000+ px tall. Decode a tile-sized bitmap for grids —
            // otherwise every visible cover would hold a multi-megabyte Skia image.
            val scaled = downscaleForTile(image, targetMaxPx)
            scaled.toComposeImageBitmap()
        }.getOrNull()
    }
}

private fun downscaleForTile(image: Image, targetMaxPx: Int): Image {
    val w = image.width
    val h = image.height
    val sourceMax = maxOf(w, h)
    if (targetMaxPx <= 0 || sourceMax <= targetMaxPx || w <= 0 || h <= 0) return image
    val scale = targetMaxPx.toFloat() / sourceMax
    val nw = (w * scale).toInt().coerceAtLeast(1)
    val nh = (h * scale).toInt().coerceAtLeast(1)
    return runCatching {
        val surface = Surface.makeRasterN32Premul(nw, nh)
        surface.canvas.drawImageRect(
            image,
            Rect.makeWH(w.toFloat(), h.toFloat()),
            Rect.makeWH(nw.toFloat(), nh.toFloat()),
            SamplingMode.LINEAR,
            null,
            true
        )
        surface.makeImageSnapshot()
    }.getOrDefault(image)
}

@Composable
actual fun KinoRemoteImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier,
    contentScale: ContentScale,
    useOriginalSize: Boolean,
    fadeDurationMs: Int,
    fallbackModel: Any?,
    transparentWhileLoading: Boolean,
    onLoaded: (() -> Unit)?,
) {
    // На desktop модель — всегда строка-URL (ImageRequest-упаковка Coil здесь не существует).
    val rawUrl = model?.toString()

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        val density = LocalDensity.current
        val targetMaxPx = if (useOriginalSize) {
            0
        } else {
            with(density) { maxOf(maxWidth.roundToPx(), maxHeight.roundToPx()) }
        }
        val bucket = targetBucket(targetMaxPx)
        val key = remember(rawUrl, bucket) {
            if (rawUrl == null) "" else cacheKey(rawUrl, targetMaxPx)
        }
        var bitmap by remember(rawUrl, bucket) {
            mutableStateOf(if (key.isEmpty()) null else getDecoded(key))
        }
        var failed by remember(rawUrl, bucket) { mutableStateOf(false) }

        LaunchedEffect(rawUrl, targetMaxPx) {
            if (rawUrl == null) {
                failed = true
                return@LaunchedEffect
            }
            if (bitmap != null) return@LaunchedEffect
            val urls = buildImageUrlFallbacks(rawUrl)
            for (url in urls) {
                if (AnimePosterHealth.smarthardBlocked && url.contains("smarthard.net")) continue
                val loaded = loadImage(url, targetMaxPx).await()
                if (loaded != null) {
                    bitmap = loaded
                    failed = false
                    return@LaunchedEffect
                }
                if (url.contains("smarthard.net")) {
                    AnimePosterHealth.markSmarthardFailed()
                }
            }
            failed = true
        }

        val loaded = bitmap
        if (loaded != null) {
            var visible by remember(loaded) { mutableStateOf(false) }
            LaunchedEffect(loaded) {
                visible = true
                onLoaded?.invoke()
            }
            val fadeProgress by animateFloatAsState(
                targetValue = if (visible) 1f else 0f,
                animationSpec = tween(
                    durationMillis = fadeDurationMs,
                    easing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)
                ),
                label = "imageFadeIn"
            )
            Image(
                bitmap = loaded,
                contentDescription = contentDescription,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = fadeProgress },
                contentScale = contentScale,
            )
        } else if (!failed) {
            if (!transparentWhileLoading) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
        } else if (fallbackModel != null && fallbackModel != model) {
            KinoRemoteImage(
                model = fallbackModel,
                contentDescription = contentDescription,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
                fadeDurationMs = fadeDurationMs,
                transparentWhileLoading = transparentWhileLoading
            )
        }
        // Полный «нет постера»-заглушки нет: фон бокса уже служит плейсхолдером.
    }
}
