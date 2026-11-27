package app.marlboroadvance.mpvex.ui.player

import android.content.Context
import android.os.Environment
import app.marlboroadvance.mpvex.domain.anime4k.Anime4KManager
import app.marlboroadvance.mpvex.preferences.AdvancedPreferences
import app.marlboroadvance.mpvex.preferences.AudioPreferences
import app.marlboroadvance.mpvex.preferences.DecoderPreferences
import app.marlboroadvance.mpvex.preferences.PlayerPreferences
import app.marlboroadvance.mpvex.preferences.SubtitlesPreferences
import app.marlboroadvance.mpvex.ui.player.controls.components.panels.toColorHexString

/**
 * Общие опции mpvEx для AAR- и Rust-ядра.
 *
 * Настройка вынесена из [MPVView], чтобы оба бэкенда получали одинаковый
 * набор опций. Порядок вызовов сохранён: `vo`/`gpu-api`/`hwdec` и кэш
 * выставляются до `mpv_initialize`, а `deband`/stats — после.
 */
class MpvOptionSetup(
    private val context: Context,
    private val decoderPreferences: DecoderPreferences,
    private val playerPreferences: PlayerPreferences,
    private val advancedPreferences: AdvancedPreferences,
    private val audioPreferences: AudioPreferences,
    private val subtitlesPreferences: SubtitlesPreferences,
    private val anime4kManager: Anime4KManager,
    private val setOption: (String, String) -> Unit,
    private val setVo: (String) -> Unit,
    private val command: (Array<String>) -> Unit,
) {
    fun applyPreInit() {
        val profile = decoderPreferences.profile.get()
        setOption("profile", profile)
        setVo(if (decoderPreferences.gpuNext.get()) "gpu-next" else "gpu")

        // Set GPU API context (Vulkan or OpenGL). The Rust path needs the
        // Android EGL context explicitly; mpv's desktop default (x11/drm)
        // would leave the SurfaceView black.
        if (decoderPreferences.useVulkan.get()) {
            setOption("gpu-api", "vulkan")
            setOption("gpu-context", "androidvk")
        } else {
            setOption("gpu-context", "android")
        }

        // Hardware decoding. Direct MediaCodec output (zero-copy GPU interop) is the
        // default: copy-back costs a full 1080p frame copy in each direction and was the
        // dominant CPU load on the phone. The compatibility switch restores copy-back for
        // damaged HLS segments / devices with broken interop.
        val hwdec =
            when {
                !decoderPreferences.tryHWDecoding.get() -> "no"
                decoderPreferences.hwdecCopy.get() -> "mediacodec-copy"
                else -> "mediacodec"
            }
        setOption("hwdec", hwdec)
        setOption("hwdec-codecs", "all")

        if (decoderPreferences.useYUV420P.get()) {
            setOption("vf", "format=yuv420p")
        }

        // Cap demuxer cache for mobile to prevent memory issues
        val cacheMegs =
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) 64 else 32
        setOption("demuxer-max-bytes", "${cacheMegs * 1024 * 1024}")
        setOption("demuxer-max-back-bytes", "${cacheMegs * 1024 * 1024}")
        // HLS streaming smoothness: keep a readahead buffer so segment-boundary rebuffers don't
        // read as a "skip a few seconds" stall. demuxer-readahead-secs governs how far ahead the
        // demuxer pulls; cache-secs is the target seconds of buffered data.
        setOption("demuxer-readahead-secs", "12")
        setOption("cache-secs", "10")
        // Drop late video frames at the VO to avoid backpressured stutter after a rebuffer.
        setOption("framedrop", "vo")

        // Optimization: adjust threads for video decoding
        setOption("vd-lavc-threads", "0") // auto
        // Use rgba8 instead of rgba16f to reduce GPU memory bandwidth significantly.
        // Anime4K CNN shaders don't require high-precision intermediate buffers.
        setOption("fbo-format", "rgba8")

        val logLevel = if (advancedPreferences.verboseLogging.get()) "v" else "warn"
        setOption("msg-level", "all=$logLevel")

        // keep-open/idle and input bindings are properties, but mpv accepts
        // them as pre-init options too; this matches the old MPVView calls.
        setOption("keep-open", "yes")
        // libmpv defaults to idle=no: a FAILED loadfile (404 CDN, expired cache link) emptied the
        // playlist, terminated the whole core ("event: shutdown") and every subsequent loadfile /
        // auto-retry became a silent no-op — the loading overlay spun forever. idle=yes keeps the
        // core alive after failures so retries can issue new loadfiles.
        setOption("idle", "yes")
        setOption("input-default-bindings", "yes")

        setOption("tls-verify", "yes")
        setOption("tls-ca-file", "${context.filesDir.path}/cacert.pem")

        val screenshotDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        screenshotDir.mkdirs()
        setOption("screenshot-directory", screenshotDir.path)
        // Notifications/PiP use a small JPEG; Rust `grabThumbnail` reads it back
        // via BitmapFactory.
        setOption("screenshot-format", "jpg")
        setOption("screenshot-jpeg-quality", "80")

        VideoFilters.entries.forEach {
            setOption(it.mpvProperty, it.preference(decoderPreferences).get().toString())
        }

        setOption("speed", playerPreferences.defaultSpeed.get().toString())
        setOption("vd-lavc-film-grain", "cpu")
        // HLS master playlists default to the FIRST listed variant, which for Kodik/Aniliberty is a
        // low rung — force the top-bandwidth one so "Auto" quality actually plays the best stream.
        setOption("hls-bitrate", "max")
        // Retry failed/stalled network reads (HLS segments, direct mp4) instead of letting the
        // demuxer skip a whole ~10s segment after a single transport error.
        // No reconnect_streamed for VOD HLS: a finished playlist (especially Collaps' separate
        // audio one) would be treated as a live stream, re-opened at EOF forever and reported as
        // "поток не найден" even though every segment is alive. Per-segment retries still come from
        // reconnect=1 and the HLS demuxer itself.
        setOption(
            "stream-lavf-o",
            "rw_timeout=15000000,reconnect=1,reconnect_delay_max=15",
        )

        val preciseSeek = playerPreferences.usePreciseSeeking.get()
        setOption("hr-seek", if (preciseSeek) "yes" else "no")
        setOption("hr-seek-framedrop", if (preciseSeek) "no" else "yes")

        // Anime4K shader initialization (MUST be before file load / initialize!)
        applyAnime4KShaders()

        setupSubtitlesOptions()
        setupAudioOptions()
    }

    fun applyPostInit() {
        when (decoderPreferences.debanding.get()) {
            Debanding.None -> {}
            Debanding.CPU -> command(arrayOf("vf", "add", "@deband:gradfun=radius=12"))
            Debanding.GPU -> setOption("deband", "yes")
        }

        advancedPreferences.enabledStatisticsPage.get().let {
            if (it != 0) {
                command(arrayOf("script-binding", "stats/display-stats-toggle"))
                command(arrayOf("script-binding", "stats/display-page-$it"))
            }
        }
    }

    private fun setupAudioOptions() {
        // Disable MPV's automatic audio selection
        // App will handle track selection manually via TrackSelector to respect user choices
        setOption("alang", "")
        setOption(
            "audio-delay",
            (audioPreferences.defaultAudioDelay.get() / 1000.0).toString(),
        )
        setOption(
            "audio-pitch-correction",
            audioPreferences.audioPitchCorrection.get().toString(),
        )
        setOption("volume-max", (audioPreferences.volumeBoostCap.get() + 100).toString())

        // Volume normalization using dynamic audio normalization filter
        if (audioPreferences.volumeNormalization.get()) {
            setOption("af", "dynaudnorm")
        }
    }

    private fun setupSubtitlesOptions() {
        // Disable MPV's automatic subtitle selection
        // App will handle track selection manually via TrackSelector to respect user choices
        setOption("slang", "")
        setOption("sub-auto", "no")
        setOption("sub-file-paths", "")
        setOption("subs-fallback", "no")

        val fontsDirPath = "${context.filesDir.path}/fonts/"
        setOption("sub-fonts-dir", fontsDirPath)

        // Delay and speed for both primary and secondary
        val subDelay = (subtitlesPreferences.defaultSubDelay.get() / 1000.0).toString()
        val subSpeed = subtitlesPreferences.defaultSubSpeed.get().toString()
        setOption("sub-delay", subDelay)
        setOption("sub-speed", subSpeed)
        setOption("secondary-sub-delay", subDelay)
        setOption("secondary-sub-speed", subSpeed)

        val preferredFont = subtitlesPreferences.font.get()
        if (preferredFont.isNotBlank()) {
            setOption("sub-font", preferredFont)
            setOption("secondary-sub-font", preferredFont)
        }
        // If blank, MPV uses its default font

        if (subtitlesPreferences.overrideAssSubs.get()) {
            setOption("sub-ass-override", "force")
            setOption("sub-ass-justify", "yes")
            setOption("secondary-sub-ass-override", "force")
        } else {
            setOption("sub-ass-override", "no")
            setOption("secondary-sub-ass-override", "no")
        }

        // Typography and styling for both primary and secondary
        val fontSize = subtitlesPreferences.fontSize.get().toString()
        val bold = if (subtitlesPreferences.bold.get()) "yes" else "no"
        val italic = if (subtitlesPreferences.italic.get()) "yes" else "no"
        val justify = subtitlesPreferences.justification.get().value
        val textColor = subtitlesPreferences.textColor.get().toColorHexString()
        val backgroundColor = subtitlesPreferences.backgroundColor.get().toColorHexString()
        val borderColor = subtitlesPreferences.borderColor.get().toColorHexString()
        val borderSize = subtitlesPreferences.borderSize.get().toString()
        val borderStyle = subtitlesPreferences.borderStyle.get().value
        val shadowOffset = subtitlesPreferences.shadowOffset.get().toString()
        val subPos = subtitlesPreferences.subPos.get().toString()
        val subScale = subtitlesPreferences.subScale.get().toString()

        setOption("sub-font-size", fontSize)
        setOption("sub-bold", bold)
        setOption("sub-italic", italic)
        setOption("sub-justify", justify)
        setOption("sub-color", textColor)
        setOption("sub-back-color", backgroundColor)
        setOption("sub-border-color", borderColor)
        setOption("sub-border-size", borderSize)
        setOption("sub-border-style", borderStyle)
        setOption("sub-shadow-offset", shadowOffset)
        setOption("sub-scale", subScale)
        setOption("sub-pos", subPos)

        setOption("secondary-sub-font-size", fontSize)
        setOption("secondary-sub-bold", bold)
        setOption("secondary-sub-italic", italic)
        setOption("secondary-sub-justify", justify)
        setOption("secondary-sub-color", textColor)
        setOption("secondary-sub-back-color", backgroundColor)
        setOption("secondary-sub-border-color", borderColor)
        setOption("secondary-sub-border-size", borderSize)
        setOption("secondary-sub-border-style", borderStyle)
        setOption("secondary-sub-shadow-offset", shadowOffset)
        setOption("secondary-sub-scale", subScale)
        // Position secondary subtitle at top (10) instead of bottom to avoid overlap with primary
        setOption("secondary-sub-pos", "10")

        val scaleByWindow = if (subtitlesPreferences.scaleByWindow.get()) "yes" else "no"
        setOption("sub-scale-by-window", scaleByWindow)
        setOption("sub-use-margins", scaleByWindow)
        setOption("secondary-sub-scale-by-window", scaleByWindow)
        setOption("secondary-sub-use-margins", scaleByWindow)
    }

    private fun applyAnime4KShaders() {
        runCatching {
            val modeStr = decoderPreferences.anime4kMode.get()
            if (modeStr == "OFF") return

            // Anime4K requires the legacy GPU path unless gpu-next is running on Vulkan.
            val gpuNextActive = decoderPreferences.gpuNext.get()
            val useVulkan = decoderPreferences.useVulkan.get()
            if (gpuNextActive && !useVulkan) {
                return // Abort shader loading to prevent incompatible state
            }

            // Initialize shader files if needed - THIS IS CRITICAL!
            if (!anime4kManager.initialize()) {
                return
            }

            // Parse user's selected mode
            val mode =
                try {
                    Anime4KManager.Mode.valueOf(modeStr)
                } catch (e: IllegalArgumentException) {
                    Anime4KManager.Mode.OFF
                }

            val qualityStr = decoderPreferences.anime4kQuality.get()
            val quality =
                try {
                    Anime4KManager.Quality.valueOf(qualityStr)
                } catch (e: IllegalArgumentException) {
                    Anime4KManager.Quality.BALANCED
                }

            // Get shader chain from manager
            val shaderChain = anime4kManager.getShaderChain(mode, quality)

            if (shaderChain.isNotEmpty()) {
                // Force mediacodec-copy when GLSL shaders are active so GPU texture pipeline
                // processes shaders.
                setOption("hwdec", "mediacodec-copy")
                // OpenGL-only tuning should not be pushed onto the Vulkan backend.
                if (!useVulkan) {
                    setOption("opengl-pbo", "yes")
                    setOption("opengl-early-flush", "no")
                }
                setOption("vd-lavc-dr", "yes")

                // initOptions runs before mpv starts playback. Do not mutate this
                // option after playback has started: some libmpv Android builds then
                // enqueue a bogus /null input after EOF.
                setOption("glsl-shaders", shaderChain)
            }
        }.onFailure {
            // Don't crash - just continue without shaders
        }
    }
}
