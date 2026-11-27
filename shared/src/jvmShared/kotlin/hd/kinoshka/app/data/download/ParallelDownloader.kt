package hd.kinoshka.app.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Parallel HTTP Range downloader for the application updaters.
 *
 * The update server is fast on disk but WAN throughput is limited per TCP flow, so the
 * download is split into a few byte ranges that are fetched concurrently and written
 * positionally into one preallocated file.
 *
 * The downloader is deliberately conservative: it probes range support first, refuses to
 * download small files in parallel, verifies every `Content-Range`, and removes the target
 * on any failure. Callers can then fall back to their existing single-stream download.
 */
object ParallelDownloader {

    private const val DEFAULT_USER_AGENT = "Kinoshka-Updater/1.0"
    private const val MIN_PARALLEL_BYTES = 2L * 1024 * 1024
    private const val MIN_SEGMENT_BYTES = 1L * 1024 * 1024
    private const val MAX_CONNECTIONS = 4
    private const val BUFFER_SIZE = 64 * 1024

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private data class Probe(
        val totalBytes: Long,
        val supportsRanges: Boolean,
    )

    private data class ByteRange(
        val start: Long,
        val end: Long,
    ) {
        val length: Long get() = end - start + 1L
    }

    private data class ContentRange(
        val start: Long,
        val end: Long,
        val total: Long,
    )

    private val contentRangeRegex =
        Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

    /**
     * Downloads [url] into [target] using [connections] parallel range requests.
     *
     * @return true only when the complete file was written and its length matches
     * [expectedSize] (when positive) or the size reported by the server. Returns false
     * without creating/keeping a partial [target] whenever parallel download is not
     * possible or any range fails.
     */
    suspend fun download(
        url: String,
        target: File,
        headers: Map<String, String> = emptyMap(),
        expectedSize: Long = 0L,
        connections: Int = 4,
        onProgress: (Int) -> Unit = {},
    ): Boolean = withContext(Dispatchers.IO) {
        if (url.isBlank() || connections < 2) return@withContext false

        try {
            val probe = probe(url, headers) ?: return@withContext false
            val totalBytes = probe.totalBytes
            if (!probe.supportsRanges || totalBytes <= MIN_PARALLEL_BYTES) {
                return@withContext false
            }

            val ranges = splitRanges(
                totalBytes = totalBytes,
                connections = connections.coerceAtMost(MAX_CONNECTIONS),
            )
            if (ranges.size < 2) return@withContext false

            target.parentFile?.mkdirs()
            if (target.exists() && !target.delete()) return@withContext false

            val expectedFinalSize = if (expectedSize > 0L) expectedSize else totalBytes
            val downloadedBytes = AtomicLong(0L)
            val lastReportedPercent = AtomicInteger(0)
            notifyProgress(onProgress, 0)

            val failures = ConcurrentLinkedQueue<Throwable>()
            val failed = AtomicBoolean(false)
            val activeCalls = ConcurrentHashMap.newKeySet<Call>()
            val latch = CountDownLatch(ranges.size)
            val executor = Executors.newFixedThreadPool(ranges.size) { runnable ->
                Thread(runnable, "kino-parallel-download").apply { isDaemon = true }
            }

            try {
                RandomAccessFile(target, "rw").use { file ->
                    file.setLength(totalBytes)
                    val channel = file.channel
                    ranges.forEach { range ->
                        executor.execute {
                            try {
                                if (!failed.get()) {
                                    downloadRange(
                                        url = url,
                                        headers = headers,
                                        range = range,
                                        totalBytes = totalBytes,
                                        channel = channel,
                                        activeCalls = activeCalls,
                                        downloadedBytes = downloadedBytes,
                                        lastReportedPercent = lastReportedPercent,
                                        onProgress = onProgress,
                                        failed = failed,
                                    )
                                }
                            } catch (error: Throwable) {
                                failures.add(error)
                                failed.set(true)
                                // Stop siblings immediately; the latch still waits for
                                // every worker so the file can be closed/deleted safely.
                                activeCalls.forEach { call -> runCatching { call.cancel() } }
                            } finally {
                                latch.countDown()
                            }
                        }
                    }
                    latch.await()
                }
            } finally {
                activeCalls.forEach { call -> runCatching { call.cancel() } }
                executor.shutdownNow()
                runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
            }

            if (failed.get() || failures.isNotEmpty()) {
                target.delete()
                return@withContext false
            }
            if (target.length() != expectedFinalSize) {
                target.delete()
                return@withContext false
            }

            notifyProgress(onProgress, 100)
            true
        } catch (cancelled: CancellationException) {
            target.delete()
            throw cancelled
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            target.delete()
            false
        } catch (_: Throwable) {
            target.delete()
            false
        }
    }

    /** One lightweight HEAD probe, with a one-byte GET fallback when HEAD is unhelpful. */
    private fun probe(url: String, headers: Map<String, String>): Probe? {
        var headTotal = -1L
        var headAcceptsRanges = false
        runCatching {
            client.newCall(requestBuilder(url, headers).head().build()).execute().use { response ->
                if (response.isSuccessful) {
                    headTotal = response.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0L }
                        ?: response.body.contentLength().takeIf { it > 0L }
                        ?: -1L
                    headAcceptsRanges = response.header("Accept-Ranges")
                        ?.contains("bytes", ignoreCase = true) == true
                }
            }
        }
        if (headAcceptsRanges && headTotal > 0L) {
            return Probe(totalBytes = headTotal, supportsRanges = true)
        }

        return runCatching {
            val request = requestBuilder(url, headers)
                .header("Range", "bytes=0-0")
                .build()
            client.newCall(request).execute().use { response ->
                when (response.code) {
                    206 -> {
                        val contentRange = parseContentRange(response.header("Content-Range"))
                            ?: return@use null
                        if (contentRange.start != 0L || contentRange.total <= 0L) {
                            return@use null
                        }
                        Probe(totalBytes = contentRange.total, supportsRanges = true)
                    }

                    200 -> {
                        val total = response.header("Content-Length")?.toLongOrNull()
                            ?.takeIf { it > 0L }
                            ?: response.body.contentLength().takeIf { it > 0L }
                            ?: headTotal
                        Probe(totalBytes = total, supportsRanges = false)
                    }

                    else -> null
                }
            }
        }.getOrNull()
    }

    /**
     * Splits [totalBytes] into at most [connections] ranges of at least one megabyte.
     * The caller already guarantees that the file is larger than two megabytes.
     */
    private fun splitRanges(totalBytes: Long, connections: Int): List<ByteRange> {
        val parts = minOf(connections, (totalBytes / MIN_SEGMENT_BYTES).toInt())
            .coerceAtLeast(2)
        val partSize = totalBytes / parts
        return (0 until parts).map { index ->
            val start = index * partSize
            val end = if (index == parts - 1) totalBytes - 1L else start + partSize - 1L
            ByteRange(start = start, end = end)
        }
    }

    private fun downloadRange(
        url: String,
        headers: Map<String, String>,
        range: ByteRange,
        totalBytes: Long,
        channel: FileChannel,
        activeCalls: MutableSet<Call>,
        downloadedBytes: AtomicLong,
        lastReportedPercent: AtomicInteger,
        onProgress: (Int) -> Unit,
        failed: AtomicBoolean,
    ) {
        val request = requestBuilder(url, headers)
            .header("Range", "bytes=${range.start}-${range.end}")
            .build()
        val call = client.newCall(request)
        activeCalls.add(call)
        try {
            call.execute().use { response ->
                if (response.code != 206) {
                    throw IOException("Expected HTTP 206, got ${response.code}.")
                }
                val contentRange = parseContentRange(response.header("Content-Range"))
                    ?: throw IOException("Missing or invalid Content-Range.")
                if (contentRange.start != range.start ||
                    contentRange.end != range.end ||
                    contentRange.total != totalBytes
                ) {
                    throw IOException("Unexpected Content-Range for the requested range.")
                }

                val input = response.body.byteStream()
                val buffer = ByteArray(BUFFER_SIZE)
                var filePosition = range.start
                var remaining = range.length
                while (remaining > 0L) {
                    if (failed.get()) throw IOException("Download cancelled.")
                    val maxRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, maxRead)
                    if (read < 0) break
                    if (read == 0) continue

                    var bufferOffset = 0
                    while (bufferOffset < read) {
                        val written = channel.write(
                            ByteBuffer.wrap(buffer, bufferOffset, read - bufferOffset),
                            filePosition + bufferOffset,
                        )
                        if (written <= 0) throw IOException("Unable to write downloaded bytes.")
                        bufferOffset += written
                    }

                    filePosition += read
                    remaining -= read.toLong()
                    downloadedBytes.addAndGet(read.toLong())
                    publishProgress(
                        downloaded = downloadedBytes.get(),
                        totalBytes = totalBytes,
                        lastReportedPercent = lastReportedPercent,
                        onProgress = onProgress,
                    )
                }
                if (remaining != 0L) {
                    throw IOException("Range ended before all bytes were received.")
                }
            }
        } finally {
            activeCalls.remove(call)
        }
    }

    private fun publishProgress(
        downloaded: Long,
        totalBytes: Long,
        lastReportedPercent: AtomicInteger,
        onProgress: (Int) -> Unit,
    ) {
        val percent = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 99)
        // Keep callbacks monotonic: a fast worker may otherwise report a higher
        // percentage before a slower one reports its lower value.
        synchronized(lastReportedPercent) {
            if (percent > lastReportedPercent.get()) {
                lastReportedPercent.set(percent)
                notifyProgress(onProgress, percent)
            }
        }
    }

    private fun notifyProgress(onProgress: (Int) -> Unit, percent: Int) {
        runCatching { onProgress(percent) }
    }

    private fun requestBuilder(url: String, headers: Map<String, String>): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", DEFAULT_USER_AGENT)
        headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) {
                builder.header(name, value)
            }
        }
        // Range boundaries are byte offsets in the original representation.
        return builder.header("Accept-Encoding", "identity")
    }

    private fun parseContentRange(rawHeader: String?): ContentRange? {
        val value = rawHeader?.trim() ?: return null
        val match = contentRangeRegex.matchEntire(value) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        if (start < 0L || end < start || total <= end) return null
        return ContentRange(start = start, end = end, total = total)
    }
}
