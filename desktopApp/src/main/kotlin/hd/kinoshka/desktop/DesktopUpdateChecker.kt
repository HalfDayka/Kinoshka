package hd.kinoshka.desktop

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import hd.kinoshka.app.data.download.ParallelDownloader
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

data class DesktopRelease(
    val versionName: String,
    val msiUrl: String,
    val pageUrl: String?,
    val changelog: String,
    val sha256: String?,
    val sizeBytes: Long,
    val prerelease: Boolean,
)

/** Outcome of selecting a desktop release from a GitHub Releases API payload. */
internal sealed interface GitHubReleaseLookup {
    data class Update(val release: DesktopRelease) : GitHubReleaseLookup
    data object UpToDate : GitHubReleaseLookup
    data class Fallback(val reason: String) : GitHubReleaseLookup
}

/**
 * Updater for the PC build. Checks GitHub Releases first (primary source) and
 * falls back to the updates.json server manifest (`desktop` / `desktopBeta`
 * sections) when GitHub is unavailable. Downloads the MSI installer.
 */
object DesktopUpdateChecker {
    fun check(
        beta: Boolean,
        currentVersion: String = DesktopBuildInfo.versionName,
    ): Result<DesktopRelease?> = runCatching {
        var githubError: String? = null
        when (val github = checkGitHub(beta, currentVersion)) {
            is GitHubAttempt.Resolved -> return@runCatching github.release
            is GitHubAttempt.Unavailable -> githubError = github.error
        }
        checkServer(beta, currentVersion, githubError)
    }

    /**
     * Parses a GitHub Releases API response (`/releases` array or `/releases/latest`
     * object) and picks the newest installable desktop release. Pure and network-free
     * so it can be unit-tested directly.
     */
    internal fun selectGitHubRelease(
        json: String,
        beta: Boolean,
        currentVersion: String,
    ): GitHubReleaseLookup {
        val entries = when (val payload = JsonParser.parseString(json)) {
            is JsonObject -> listOf(payload)
            is JsonArray -> payload.mapNotNull { it as? JsonObject }
            else -> error("Некорректный ответ GitHub")
        }
        return if (beta) {
            selectBetaRelease(entries, currentVersion)
        } else {
            selectStableRelease(entries, currentVersion)
        }
    }

    /** Extracts owner/repo from a GitHub releases URL such as .../owner/repo/releases. */
    internal fun parseGitHubRepository(releasesUrl: String): Pair<String, String>? {
        val uri = runCatching { URI(releasesUrl.trim()) }.getOrNull() ?: return null
        val segments = uri.path.orEmpty().split('/').filter { it.isNotBlank() }
        val repository = when (uri.host?.lowercase()) {
            "github.com", "www.github.com" -> {
                if (segments.size < 2) return null
                segments[0] to segments[1].removeSuffix(".git")
            }
            "api.github.com" -> {
                val reposIndex = segments.indexOf("repos")
                if (reposIndex < 0 || segments.size <= reposIndex + 2) return null
                segments[reposIndex + 1] to segments[reposIndex + 2].removeSuffix(".git")
            }
            else -> return null
        }
        return repository.takeIf { it.first.isNotBlank() && it.second.isNotBlank() }
    }

    private sealed interface GitHubAttempt {
        data class Resolved(val release: DesktopRelease?) : GitHubAttempt
        data class Unavailable(val error: String) : GitHubAttempt
    }

    private fun checkGitHub(beta: Boolean, currentVersion: String): GitHubAttempt {
        val repository = parseGitHubRepository(DesktopBuildInfo.releasesUrl)
            ?: return GitHubAttempt.Unavailable("GitHub: не удалось разобрать URL релизов")
        val url = if (beta) {
            "https://api.github.com/repos/${repository.first}/${repository.second}/releases?per_page=30"
        } else {
            "https://api.github.com/repos/${repository.first}/${repository.second}/releases/latest"
        }
        val body = try {
            fetchGitHubJson(url)
        } catch (e: Exception) {
            return GitHubAttempt.Unavailable("GitHub: ${e.message ?: e.javaClass.simpleName}")
        }
        val lookup = try {
            selectGitHubRelease(body, beta, currentVersion)
        } catch (e: Exception) {
            return GitHubAttempt.Unavailable("GitHub: ${e.message ?: e.javaClass.simpleName}")
        }
        return when (lookup) {
            is GitHubReleaseLookup.Update -> GitHubAttempt.Resolved(lookup.release)
            GitHubReleaseLookup.UpToDate -> GitHubAttempt.Resolved(null)
            is GitHubReleaseLookup.Fallback -> GitHubAttempt.Unavailable("GitHub: ${lookup.reason}")
        }
    }

    private fun checkServer(
        beta: Boolean,
        currentVersion: String,
        githubError: String?,
    ): DesktopRelease? {
        val keys = buildList {
            if (beta) {
                add("desktopBeta")
                add("desktop")
            } else {
                add("desktop")
            }
        }
        val serverErrors = mutableListOf<String>()
        var sawEntry = false
        for (manifestUrl in listOf(
            DesktopBuildInfo.updateServerUrl,
            DesktopBuildInfo.updateServerFallbackUrl,
        )) {
            val manifest = runCatching { fetchJson(manifestUrl) }.getOrElse {
                serverErrors += "${it.message}"
                continue
            }
            for (key in keys) {
                val obj = manifest.getAsJsonObject(key) ?: continue
                val version = obj.string("versionName") ?: continue
                sawEntry = true
                // A beta build may be older than the stable release: keep looking
                // instead of stopping at an equal desktopBeta entry.
                if (!isNewer(version, currentVersion)) continue
                val rawMsi = obj.string("msiUrl") ?: continue
                val absoluteMsi = URI(manifestUrl).resolve(rawMsi).toString()
                val page = obj.string("pageUrl")
                    ?.let { URI(manifestUrl).resolve(it).toString() }
                return DesktopRelease(
                    versionName = version,
                    msiUrl = absoluteMsi,
                    pageUrl = page,
                    changelog = obj.string("changelog").orEmpty(),
                    sha256 = obj.string("sha256"),
                    sizeBytes = obj.get("sizeBytes")?.asLong ?: 0L,
                    prerelease = obj.get("prerelease")?.asBoolean ?: (key == "desktopBeta"),
                )
            }
        }
        if (sawEntry) return null
        val errors = buildList {
            if (githubError != null) add(githubError)
            addAll(serverErrors)
            if (serverErrors.isEmpty()) add("В манифесте нет desktop-обновления")
        }
        error(errors.joinToString())
    }

    private fun selectBetaRelease(
        entries: List<JsonObject>,
        currentVersion: String,
    ): GitHubReleaseLookup {
        var best: Triple<JsonObject, String, MsiAsset>? = null
        for (obj in entries) {
            if (obj.bool("draft")) continue
            val tag = releaseTag(obj) ?: continue
            val asset = pickMsiAsset(obj) ?: continue
            val currentBest = best
            if (currentBest == null || compareVersions(tag, currentBest.second) > 0) {
                best = Triple(obj, tag, asset)
            }
        }
        val selected = best ?: return GitHubReleaseLookup.UpToDate
        if (!isNewer(selected.second, currentVersion)) return GitHubReleaseLookup.UpToDate
        return GitHubReleaseLookup.Update(
            desktopRelease(selected.first, selected.second, selected.third)
        )
    }

    private fun selectStableRelease(
        entries: List<JsonObject>,
        currentVersion: String,
    ): GitHubReleaseLookup {
        var best: Pair<JsonObject, String>? = null
        for (obj in entries) {
            if (obj.bool("draft") || obj.bool("prerelease")) continue
            val tag = releaseTag(obj) ?: continue
            val currentBest = best
            if (currentBest == null || compareVersions(tag, currentBest.second) > 0) {
                best = obj to tag
            }
        }
        val (obj, tag) = best
            ?: return GitHubReleaseLookup.Fallback("нет стабильного релиза")
        val asset = pickMsiAsset(obj)
            ?: return GitHubReleaseLookup.Fallback("в релизе $tag нет MSI-установщика")
        if (!isNewer(tag, currentVersion)) return GitHubReleaseLookup.UpToDate
        return GitHubReleaseLookup.Update(desktopRelease(obj, tag, asset))
    }

    private fun releaseTag(obj: JsonObject): String? =
        obj.string("tag_name")?.let { raw ->
            val trimmed = raw.trim()
            if (
                trimmed.length > 1 &&
                (trimmed[0] == 'v' || trimmed[0] == 'V') &&
                trimmed[1].isDigit()
            ) {
                trimmed.substring(1)
            } else {
                trimmed
            }
        }?.takeIf { it.isNotBlank() }

    private fun desktopRelease(
        obj: JsonObject,
        tag: String,
        asset: MsiAsset,
    ): DesktopRelease = DesktopRelease(
        versionName = tag,
        msiUrl = asset.downloadUrl,
        pageUrl = obj.string("html_url"),
        changelog = obj.string("body").orEmpty(),
        sha256 = asset.sha256,
        sizeBytes = asset.sizeBytes,
        prerelease = obj.bool("prerelease"),
    )

    private data class MsiAsset(
        val downloadUrl: String,
        val sizeBytes: Long,
        val sha256: String?,
    )

    private fun pickMsiAsset(release: JsonObject): MsiAsset? {
        val assets = release.get("assets")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return null
        var best: MsiAsset? = null
        var bestScore = Int.MIN_VALUE
        for (element in assets) {
            val asset = element as? JsonObject ?: continue
            val name = asset.string("name")?.trim().orEmpty()
            if (!name.endsWith(".msi", ignoreCase = true)) continue
            val downloadUrl = asset.string("browser_download_url")?.trim().orEmpty()
            if (downloadUrl.isEmpty()) continue
            val score = if (name.contains("Kinoshka", ignoreCase = true)) 2 else 1
            if (score > bestScore) {
                bestScore = score
                best = MsiAsset(
                    downloadUrl = downloadUrl,
                    sizeBytes = asset.get("size")
                        ?.takeIf { it.isJsonPrimitive }
                        ?.let { runCatching { it.asLong }.getOrNull() }
                        ?: 0L,
                    sha256 = asset.string("digest")
                        ?.trim()
                        ?.takeIf { it.startsWith("sha256:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                )
            }
        }
        return best
    }

    /** Downloads the MSI to [dir], verifies SHA-256 when present, returns the file. */
    suspend fun download(
        release: DesktopRelease,
        dir: File,
        onProgress: (Int) -> Unit,
    ): File {
        dir.mkdirs()
        val target = File(dir, release.msiUrl.substringAfterLast('/').ifBlank { "Kinoshka.msi" })
        val part = File(target.absolutePath + ".part")
        val headers = mapOf(
            "User-Agent" to "Kinoshka-Desktop/${DesktopBuildInfo.versionName}",
            "Accept" to "application/octet-stream",
        )
        val parallelDownloaded = runCatching {
            ParallelDownloader.download(
                url = release.msiUrl,
                target = part,
                headers = headers,
                expectedSize = release.sizeBytes,
                connections = 4,
                onProgress = onProgress,
            )
        }.getOrDefault(false)

        if (!parallelDownloaded) {
            part.delete()
            val connection = URI(release.msiUrl).toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("User-Agent", "Kinoshka-Desktop/${DesktopBuildInfo.versionName}")
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val total = release.sizeBytes.takeIf { it > 0 }
                        ?: connection.contentLengthLong.takeIf { it > 0 }
                        ?: 0L
                    val buffer = ByteArray(64 * 1024)
                    var readTotal = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        readTotal += read
                        if (total > 0) onProgress(((readTotal * 100) / total).toInt())
                    }
                }
            }
        }
        if (!release.sha256.isNullOrBlank()) {
            val actual = sha256(part)
            if (!actual.equals(release.sha256, ignoreCase = true)) {
                part.delete()
                error("SHA-256 не совпал")
            }
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) error("Не удалось переименовать установщик")
        onProgress(100)
        return target
    }

    fun install(msi: File): Boolean = runCatching {
        // Give the app a moment to exit before Windows Installer replaces files;
        // otherwise it may schedule the update for the next reboot.
        val command = "timeout /t 2 /nobreak >nul & msiexec /i \"${msi.absolutePath}\" /passive /norestart"
        ProcessBuilder("cmd.exe", "/c", command).start()
        true
    }.getOrDefault(false)

    private fun fetchJson(url: String): JsonObject {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("Cache-Control", "no-cache")
        connection.setRequestProperty("User-Agent", "Kinoshka-Desktop/${DesktopBuildInfo.versionName}")
        try {
            if (connection.responseCode !in 200..299) error("HTTP ${connection.responseCode}")
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            return JsonParser.parseString(body).asJsonObject
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchGitHubJson(url: String): String {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        connection.setRequestProperty("Cache-Control", "no-cache")
        connection.setRequestProperty("User-Agent", "Kinoshka-Desktop/${DesktopBuildInfo.versionName}")
        try {
            if (connection.responseCode !in 200..299) error("HTTP ${connection.responseCode}")
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

    private fun JsonObject.bool(name: String): Boolean =
        get(name)?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Compares 1.1.10[-beta.N] versions; stable is newer than its beta. */
    fun isNewer(candidate: String, current: String): Boolean = compareVersions(candidate, current) > 0

    internal fun compareVersions(a: String, b: String): Int {
        fun parse(v: String): Pair<List<Int>, List<Int>?> {
            val clean = v.substringBefore(' ')
            val core = clean.substringBefore('-')
            val pre = clean.substringAfter('-', "").takeIf { it.isNotBlank() }
            val nums = core.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
            val preNums = pre?.split('.')?.map { part ->
                part.filter(Char::isDigit).toIntOrNull() ?: 0
            }
            return nums to preNums
        }
        val (ac, ap) = parse(a)
        val (bc, bp) = parse(b)
        for (i in 0 until maxOf(ac.size, bc.size)) {
            val av = ac.getOrElse(i) { 0 }
            val bv = bc.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        if (ap == null && bp == null) return 0
        if (ap == null) return 1
        if (bp == null) return -1
        for (i in 0 until maxOf(ap.size, bp.size)) {
            val av = ap.getOrElse(i) { 0 }
            val bv = bp.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }
}
