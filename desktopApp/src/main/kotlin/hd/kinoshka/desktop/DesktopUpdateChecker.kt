package hd.kinoshka.desktop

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

/**
 * Server-driven updater for the PC build. Reads the same updates.json as the
 * Android client, but from the `desktop` / `desktopBeta` sections and downloads
 * the MSI installer.
 */
object DesktopUpdateChecker {
    fun check(
        beta: Boolean,
        currentVersion: String = DesktopBuildInfo.versionName,
    ): Result<DesktopRelease?> = runCatching {
        val keys = buildList {
            if (beta) {
                add("desktopBeta")
                add("desktop")
            } else {
                add("desktop")
            }
        }
        val errors = mutableListOf<String>()
        var sawEntry = false
        for (manifestUrl in listOf(
            DesktopBuildInfo.updateServerUrl,
            DesktopBuildInfo.updateServerFallbackUrl,
        )) {
            val manifest = runCatching { fetchJson(manifestUrl) }.getOrElse {
                errors += "${it.message}"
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
                return@runCatching DesktopRelease(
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
        if (sawEntry) return@runCatching null
        error(if (errors.isEmpty()) "В манифесте нет desktop-обновления" else errors.joinToString())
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

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }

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
    fun isNewer(candidate: String, current: String): Boolean = compare(candidate, current) > 0

    private fun compare(a: String, b: String): Int {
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
