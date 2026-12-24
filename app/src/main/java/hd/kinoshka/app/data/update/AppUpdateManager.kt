package hd.kinoshka.app.data.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import hd.kinoshka.app.BuildConfig
import hd.kinoshka.app.data.download.ParallelDownloader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class AppUpdateManager(private val appContext: Context) {

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Checks GitHub Releases first as the primary update source. If GitHub fails (for example,
     * the API is unreachable on some ISPs, rate-limited, or returns an error), falls back to the
     * project update server ([serverUpdatesUrl], then [serverFallbackUrl]). [includePrereleases]
     * selects the beta channel; otherwise the stable channel is used. When every source fails,
     * returns the last server error if one was attempted, otherwise the GitHub error.
     */
    suspend fun checkForUpdate(
        releasesUrl: String,
        currentVersionName: String,
        includePrereleases: Boolean = false,
        serverUpdatesUrl: String? = null,
        serverFallbackUrl: String? = null,
    ): UpdateCheckResult {
        val github = checkGitHubUpdate(releasesUrl, currentVersionName, includePrereleases)
        if (github !is UpdateCheckResult.Error) return github

        var serverFailure: UpdateCheckResult.Error? = null
        val serverUrls = listOfNotNull(
            serverUpdatesUrl?.takeIf { it.isNotBlank() },
            serverFallbackUrl?.takeIf { it.isNotBlank() && it != serverUpdatesUrl },
        )
        for (serverUrl in serverUrls) {
            when (val server = checkServerUpdate(serverUrl, currentVersionName, includePrereleases)) {
                is UpdateCheckResult.Error -> serverFailure = server
                else -> return server
            }
        }
        return serverFailure ?: github
    }

    private suspend fun checkServerUpdate(
        manifestUrl: String,
        currentVersionName: String,
        includePrereleases: Boolean,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(manifestUrl)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", "Kinoshka-Android/${BuildConfig.VERSION_NAME}")
            .build()
        runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use UpdateCheckResult.Error(
                        message = "Сервер обновлений ответил HTTP ${response.code}."
                    )
                }
                val body = response.body.string().orEmpty()
                if (body.isBlank()) {
                    return@use UpdateCheckResult.Error(message = "Сервер обновлений вернул пустой ответ.")
                }
                val root = JSONObject(body)
                val channel = if (includePrereleases) "beta" else "stable"
                val release = root.optJSONObject(channel)
                    ?: return@use UpdateCheckResult.Error(
                        message = "Канал «$channel» пока не опубликован на сервере."
                    )
                val tag = release.optString("versionName").trim()
                    .ifBlank { release.optString("tag_name").trim() }
                if (tag.isBlank()) {
                    return@use UpdateCheckResult.Error(message = "В манифесте нет versionName.")
                }
                val directoryUrl = manifestUrl.substringBeforeLast('/') + "/"
                fun resolveUrl(value: String, fallback: String): String {
                    val raw = value.trim()
                    if (raw.isBlank()) return fallback
                    return runCatching { java.net.URI(manifestUrl).resolve(raw).toString() }
                        .getOrDefault(raw)
                }
                val pageUrl = resolveUrl(release.optString("pageUrl"), directoryUrl)
                if (!isRemoteVersionNewer(tag, currentVersionName)) {
                    return@use UpdateCheckResult.UpToDate(latestTag = tag, releasesUrl = pageUrl)
                }
                val rawApkUrl = release.optString("apkUrl").trim()
                    .ifBlank { release.optString("apk_url").trim() }
                if (rawApkUrl.isBlank()) {
                    return@use UpdateCheckResult.NoApkAsset(latestTag = tag, htmlUrl = pageUrl)
                }
                val apkUrl = resolveUrl(rawApkUrl, rawApkUrl)
                val apkName = release.optString("apkName").trim()
                    .ifBlank { rawApkUrl.substringAfterLast('/') }
                UpdateCheckResult.UpdateAvailable(
                    release = AppRelease(
                        tagName = tag,
                        apkName = apkName,
                        apkDownloadUrl = apkUrl,
                        htmlUrl = pageUrl,
                        body = release.optString("changelog").ifBlank { release.optString("body") },
                        apkSizeBytes = release.optLong("sizeBytes", 0L),
                        publishedAt = release.optString("publishedAt"),
                        isPrerelease = release.optBoolean("prerelease", includePrereleases),
                    )
                )
            }
        }.getOrElse { error ->
            UpdateCheckResult.Error(
                message = error.message ?: "Не удалось проверить обновления на сервере."
            )
        }
    }

    private suspend fun checkGitHubUpdate(
        releasesUrl: String,
        currentVersionName: String,
        includePrereleases: Boolean = false
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val repository = parseRepositoryFromUrl(releasesUrl)
            ?: return@withContext UpdateCheckResult.Error(
                message = "Invalid GitHub Releases URL."
            )
        val apiUrl = if (includePrereleases) {
            "https://api.github.com/repos/${repository.owner}/${repository.repo}/releases?per_page=30"
        } else {
            "https://api.github.com/repos/${repository.owner}/${repository.repo}/releases/latest"
        }

        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Kinoshka-Android/${BuildConfig.VERSION_NAME}")
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@use UpdateCheckResult.Error(
                        message = "GitHub API error: HTTP ${response.code}."
                    )
                }
                val body = response.body.string().orEmpty()
                if (body.isBlank()) {
                    return@use UpdateCheckResult.Error(
                        message = "GitHub API returned an empty response."
                    )
                }

                val payloads = if (body.trimStart().startsWith("[")) {
                    val array = org.json.JSONArray(body)
                    buildList {
                        for (index in 0 until array.length()) {
                            array.optJSONObject(index)?.let(::add)
                        }
                    }
                } else {
                    listOf(JSONObject(body))
                }

                val eligible = payloads.filter { payload ->
                    !payload.optBoolean("draft", false) &&
                        (includePrereleases || !payload.optBoolean("prerelease", false))
                }
                if (eligible.isEmpty()) {
                    return@use UpdateCheckResult.Error(
                        message = "No suitable releases found."
                    )
                }

                // GitHub sorts by creation date; version order is authoritative here.
                val ordered = eligible.sortedWith(Comparator { a, b ->
                    compareVersions(
                        b.optString("tag_name"),
                        a.optString("tag_name")
                    )
                })
                val newest = ordered.first()
                val latestTag = newest.optString("tag_name").trim()
                val releasePageUrl = newest.optString("html_url")
                    .takeIf { it.isNotBlank() }
                    ?: releasesUrl
                if (latestTag.isBlank()) {
                    return@use UpdateCheckResult.Error(
                        message = "The latest release has no tag_name."
                    )
                }

                // Prefer the newest release that actually carries an APK; a broken beta asset
                // must not hide an older installable one.
                val releasePayload = ordered.firstOrNull { pickApkAsset(it) != null }
                    ?: return@use UpdateCheckResult.NoApkAsset(
                        latestTag = latestTag,
                        htmlUrl = releasePageUrl
                    )
                val apkAsset = pickApkAsset(releasePayload)
                    ?: return@use UpdateCheckResult.NoApkAsset(
                        latestTag = latestTag,
                        htmlUrl = releasePageUrl
                    )
                val installableTag = releasePayload.optString("tag_name").trim()

                if (!isRemoteVersionNewer(installableTag, currentVersionName)) {
                    return@use UpdateCheckResult.UpToDate(
                        latestTag = installableTag,
                        releasesUrl = releasePageUrl
                    )
                }

                var assetSize = 0L
                releasePayload.optJSONArray("assets")?.let { assets ->
                    for (index in 0 until assets.length()) {
                        val asset = assets.optJSONObject(index) ?: continue
                        if (asset.optString("browser_download_url").trim() == apkAsset.downloadUrl) {
                            assetSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                }

                UpdateCheckResult.UpdateAvailable(
                    release = AppRelease(
                        tagName = installableTag,
                        apkName = apkAsset.name,
                        apkDownloadUrl = apkAsset.downloadUrl,
                        htmlUrl = releasePayload.optString("html_url")
                            .takeIf { it.isNotBlank() } ?: releasePageUrl,
                        body = releasePayload.optString("body").orEmpty(),
                        apkSizeBytes = assetSize,
                        publishedAt = releasePayload.optString("published_at").orEmpty(),
                        isPrerelease = releasePayload.optBoolean("prerelease", false)
                    )
                )
            }
        }.getOrElse { error ->
            UpdateCheckResult.Error(
                message = error.message ?: "Failed to check for updates."
            )
        }
    }

    /**
     * Downloads the release APK into the cache dir. If the same asset is already fully
     * downloaded (a previous install attempt was cancelled by the unknown-sources dialog),
     * the cached file is returned as-is instead of re-downloading. [onProgress] reports
     * 0..100 as known byte fractions; it is not called when the total size is unknown.
     */
    suspend fun downloadApk(
        release: AppRelease,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val safeFileName = sanitizeApkFileName(release.apkName)
            val tempFile = File(updatesDir, "$safeFileName.part")
            val targetFile = File(updatesDir, safeFileName)

            // Cache hit: the installer flow may come here right after the user granted the
            // install permission — downloading the whole APK again would be wasteful.
            if (targetFile.exists() && targetFile.length() > 0L) {
                onProgress(100)
                return@runCatching targetFile
            }

            // WAN throughput is limited per TCP flow, so try a few parallel Range
            // requests first. Any probe/range failure leaves no .part behind and we
            // fall back to the original single-stream download below.
            val downloadHeaders = mapOf(
                "Accept" to "application/octet-stream",
                "User-Agent" to "Kinoshka-Android/${BuildConfig.VERSION_NAME}",
            )
            val parallelDownloaded = runCatching {
                ParallelDownloader.download(
                    url = release.apkDownloadUrl,
                    target = tempFile,
                    headers = downloadHeaders,
                    expectedSize = release.apkSizeBytes,
                    connections = 4,
                    onProgress = onProgress,
                )
            }.getOrDefault(false)

            if (!parallelDownloaded) {
                if (tempFile.exists()) tempFile.delete()
                val request = Request.Builder()
                    .url(release.apkDownloadUrl)
                    .header("Accept", "application/octet-stream")
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", "Kinoshka-Android/${BuildConfig.VERSION_NAME}")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("Unable to download APK (HTTP ${response.code}).")
                    }
                    val body = response.body
                    val totalBytes = body.contentLength()
                    var reportedProgress = -1
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var readBytes = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                readBytes += read
                                if (totalBytes > 0) {
                                    val percent = ((readBytes * 100) / totalBytes).toInt().coerceIn(0, 99)
                                    if (percent != reportedProgress) {
                                        reportedProgress = percent
                                        onProgress(percent)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                }
            }

            if (!tempFile.exists() || tempFile.length() == 0L) {
                throw IllegalStateException("Downloaded APK is empty.")
            }
            if (targetFile.exists() && !targetFile.delete()) {
                throw IllegalStateException("Unable to replace existing APK file.")
            }
            if (!tempFile.renameTo(targetFile)) {
                throw IllegalStateException("Unable to prepare APK for installation.")
            }
            updatesDir.listFiles()
                ?.filter { it != targetFile }
                ?.forEach { staleFile ->
                    runCatching { staleFile.delete() }
                }
            onProgress(100)
            targetFile
        }
    }

    /** Fully downloaded APK of [release] from a previous attempt, if it is still on disk. */
    fun findCachedApk(release: AppRelease): File? {
        val target = File(File(appContext.cacheDir, "updates"), sanitizeApkFileName(release.apkName))
        return target.takeIf { it.exists() && it.length() > 0L }
    }

    fun canInstallPackages(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            appContext.packageManager.canRequestPackageInstalls()
    }

    fun openUnknownSourcesSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${appContext.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }

    fun launchApkInstaller(apkFile: File): Result<Unit> = runCatching {
        val apkUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(apkUri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        appContext.startActivity(installIntent)
    }

    private fun parseRepositoryFromUrl(url: String): GitHubRepository? {
        if (url.isBlank()) return null
        val uri = Uri.parse(url.trim())
        val host = uri.host?.lowercase() ?: return null
        val segments = uri.pathSegments.filter { it.isNotBlank() }

        return when (host) {
            "github.com", "www.github.com" -> {
                if (segments.size < 2) return null
                GitHubRepository(
                    owner = segments[0],
                    repo = segments[1].removeSuffix(".git")
                )
            }

            "api.github.com" -> {
                val reposIndex = segments.indexOf("repos")
                if (reposIndex < 0 || segments.size <= reposIndex + 2) return null
                GitHubRepository(
                    owner = segments[reposIndex + 1],
                    repo = segments[reposIndex + 2].removeSuffix(".git")
                )
            }

            else -> null
        }
    }

    private fun pickApkAsset(payload: JSONObject): ApkAsset? {
        val assets = payload.optJSONArray("assets") ?: return null
        var selectedAsset: ApkAsset? = null
        var bestScore = Int.MIN_VALUE

        for (index in 0 until assets.length()) {
            val asset = assets.optJSONObject(index) ?: continue
            val name = asset.optString("name").trim()
            val downloadUrl = asset.optString("browser_download_url").trim()
            val contentType = asset.optString("content_type").trim()
            if (downloadUrl.isBlank()) continue

            val isApk = name.endsWith(".apk", ignoreCase = true) ||
                downloadUrl.contains(".apk", ignoreCase = true) ||
                contentType.equals("application/vnd.android.package-archive", ignoreCase = true)
            if (!isApk) continue

            val score = when {
                name.contains("release", ignoreCase = true) -> 3
                name.contains("universal", ignoreCase = true) -> 2
                else -> 1
            }
            if (score > bestScore) {
                bestScore = score
                selectedAsset = ApkAsset(
                    name = if (name.isBlank()) "app-release.apk" else name,
                    downloadUrl = downloadUrl
                )
            }
        }

        return selectedAsset
    }

    private fun isRemoteVersionNewer(remoteTag: String, currentVersion: String): Boolean =
        compareVersions(remoteTag, currentVersion) > 0

    private data class ParsedVersion(
        val numbers: List<Int>,
        val prerelease: String?
    )

    /**
     * Semver-ish comparison: numeric core first, then prerelease. A stable release is newer
     * than any prerelease with the same core (`1.1.8` > `1.1.8-beta.2`), while
     * `1.1.8-beta.2` is newer than `1.1.7`.
     */
    private fun compareVersions(a: String, b: String): Int {
        val left = parseVersion(a)
        val right = parseVersion(b)
        if (left == null && right == null) return 0
        if (left == null) return -1
        if (right == null) return 1

        val maxLength = maxOf(left.numbers.size, right.numbers.size)
        for (index in 0 until maxLength) {
            val l = left.numbers.getOrElse(index) { 0 }
            val r = right.numbers.getOrElse(index) { 0 }
            if (l != r) return l.compareTo(r)
        }

        val leftPre = left.prerelease
        val rightPre = right.prerelease
        if (leftPre == null && rightPre == null) return 0
        if (leftPre == null) return 1
        if (rightPre == null) return -1
        return comparePrerelease(leftPre, rightPre)
    }

    private fun comparePrerelease(a: String, b: String): Int {
        val left = a.lowercase().split('.', '-', '_')
        val right = b.lowercase().split('.', '-', '_')
        val maxLength = maxOf(left.size, right.size)
        for (index in 0 until maxLength) {
            val l = left.getOrNull(index) ?: return -1
            val r = right.getOrNull(index) ?: return 1
            val lNumber = l.toIntOrNull()
            val rNumber = r.toIntOrNull()
            when {
                lNumber != null && rNumber != null -> {
                    if (lNumber != rNumber) return lNumber.compareTo(rNumber)
                }
                lNumber != null -> return 1   // numeric identifiers rank above alphabetic
                rNumber != null -> return -1
                else -> {
                    val comparison = l.compareTo(r)
                    if (comparison != 0) return comparison
                }
            }
        }
        return 0
    }

    private fun parseVersion(rawVersion: String): ParsedVersion? {
        val cleaned = rawVersion.trim().removePrefix("v").removePrefix("V")
        if (cleaned.isEmpty()) return null
        val withoutBuild = cleaned.substringBefore('+')
        val core = withoutBuild.substringBefore('-')
        val numbers = Regex("\\d+")
            .findAll(core)
            .mapNotNull { it.value.toIntOrNull() }
            .toList()
        if (numbers.isEmpty()) return null
        val prerelease = withoutBuild.substringAfter('-', "")
            .takeIf { it.isNotBlank() }
        return ParsedVersion(numbers, prerelease)
    }

    private fun sanitizeApkFileName(rawName: String): String {
        val cleaned = rawName
            .ifBlank { "app-release.apk" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('_')
        val normalized = if (cleaned.isBlank()) "app-release.apk" else cleaned
        return if (normalized.endsWith(".apk", ignoreCase = true)) normalized else "$normalized.apk"
    }
}

private data class GitHubRepository(
    val owner: String,
    val repo: String
)

private data class ApkAsset(
    val name: String,
    val downloadUrl: String
)

data class AppRelease(
    val tagName: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val htmlUrl: String,
    val body: String,
    val apkSizeBytes: Long = 0L,
    val publishedAt: String = "",
    val isPrerelease: Boolean = false
)

sealed interface UpdateCheckResult {
    data class UpToDate(
        val latestTag: String,
        val releasesUrl: String
    ) : UpdateCheckResult

    data class UpdateAvailable(
        val release: AppRelease
    ) : UpdateCheckResult

    data class NoApkAsset(
        val latestTag: String,
        val htmlUrl: String
    ) : UpdateCheckResult

    data class Error(
        val message: String
    ) : UpdateCheckResult
}
