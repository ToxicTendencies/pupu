package app.pupu.watch.core.playback

import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local transcode for engines whose browser build lacks proprietary codecs.
 *
 * The bundled CEF (`jcefmaven`) is built without `proprietary_codecs`, so `MediaSource` rejects
 * `video/mp4; codecs="avc1..."` while `vp8/vp9 + opus` play natively — RuTube and VK only publish
 * H.264/AAC. Instead of rebuilding Chromium (hours, own artifact hosting) the desktop proxy pipes
 * the provider's HLS through a system ffmpeg into a WebM byte stream that MSE accepts, keeping the
 * original stream untouched on engines that do support H.264 (Android WebView).
 *
 * ffmpeg search order: `-Dpupu.ffmpeg`, `$PUPU_FFMPEG`, **the copy bundled inside the
 * package** (next to the launcher / next to pupu-watch.jar — a plain install must work on a
 * machine with nothing installed, like a normal consumer app), `~/.pupu-watch/bin`, then
 * `PATH`; when absent entirely the relay answers 501 and the page shows an actionable message.
 */
object WebmTranscoder {
    const val FMT = "webm"
    const val CODECS = "vp8,opus"
    private const val MAX_HEIGHT = 720
    private const val MAX_FPS = 30

    @Volatile
    private var cached: String? = null

    fun available(): Boolean = ffmpeg() != null

    /** Absolute path of a usable ffmpeg binary, or null when none is installed. */
    fun ffmpeg(): String? {
        cached?.let { return it }
        val found = locate() ?: return null
        cached = found
        return found
    }

    private fun locate(): String? {
        val names = executableNames()
        listOf(System.getProperty("pupu.ffmpeg"), System.getenv("PUPU_FFMPEG"))
            .filterNot { it.isNullOrBlank() }
            .map { File(it) }
            .firstOrNull { it.isFile }
            ?.let { return it.absolutePath }

        // The package carries its own ffmpeg (§ "запустил и пользуйся"): prefer that copy so a
        // fresh machine — no PATH, no winget — still transcodes instead of answering 501.
        bundledDirs().forEach { dir ->
            names.forEach { name ->
                File(dir, name).let { if (it.isFile) return it.absolutePath }
            }
        }

        val home = System.getProperty("user.home")
        if (!home.isNullOrBlank()) {
            names.map { File(File(home, ".pupu-watch/bin"), it) }
                .firstOrNull { it.isFile }
                ?.let { return it.absolutePath }
        }

        val path = System.getenv("PATH").orEmpty()
        for (entry in path.split(File.pathSeparator)) {
            if (entry.isBlank()) continue
            names.forEach { name ->
                val candidate = File(entry.trim(), name)
                if (candidate.isFile) return candidate.absolutePath
            }
        }
        return null
    }

    /**
     * Where the packaged app keeps the bundled binary: beside the launcher (`jpackage.app-path`
     * → `<image>/PupuWatch.exe`), beside the runtime image (`java.home` → `<image>/runtime`) and
     * beside the jar itself (the `--input` copy → `<image>/app/ffmpeg.exe`, and the desktop fat
     * jar's own directory when run from the repo). Relative to the program, never to the CWD.
     */
    internal fun bundledDirs(): List<File> {
        val dirs = mutableListOf<File>()
        fun addDirOf(path: String?) {
            if (path.isNullOrBlank()) return
            val dir = runCatching { File(path).absoluteFile.parentFile }.getOrNull()
            if (dir != null) dirs.add(dir)
        }
        addDirOf(System.getProperty("jpackage.app-path"))
        addDirOf(System.getProperty("java.home"))
        val location = runCatching {
            WebmTranscoder::class.java.protectionDomain?.codeSource?.location
        }.getOrNull()
        if (location != null) {
            val file = runCatching { File(location.toURI()) }.getOrNull()
            if (file != null) dirs.add(if (file.isFile) file.parentFile else file)
        }
        return dirs.distinct()
    }

    private fun executableNames(): List<String> =
        if (System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).startsWith("win")) {
            listOf("ffmpeg.exe")
        } else {
            listOf("ffmpeg")
        }

    /**
     * Spawns ffmpeg reading [target] (master or media playlist) and emitting a WebM/VP8+Opus byte
     * stream. [audioUrl] carries a separate audio playlist when the provider demuxes audio from
     * video (YouTube): a video-only variant alone would produce WebM without opus, Chromium would
     * reject the initialization segment (`CHUNK_DEMUXER_ERROR_APPEND_FAILED`) and every following
     * `appendBuffer` would throw on the removed SourceBuffer — so both renditions go in as two
     * inputs. Returns null when ffmpeg is not installed so the caller can answer 501.
     */
    fun start(target: String, positionSec: Double, audioUrl: String? = null): RelayOutcome? {
        val binary = ffmpeg() ?: return null
        val duration = runCatching { HlsRelay.durationSeconds(target) }.getOrDefault(0.0)
        val process = ProcessBuilder(arguments(binary, target, positionSec, audioUrl)).start()
        val closedByUs = AtomicBoolean(false)
        watchStderr(process, closedByUs)
        return RelayOutcome(
            status = 200,
            reason = "OK",
            contentType = "video/webm",
            headers = linkedMapOf(
                HlsRelay.HEADER_DURATION to String.format(Locale.ROOT, "%.3f", duration),
                HlsRelay.HEADER_CODECS to CODECS,
            ),
            body = null,
            contentLength = 0L,
            // Cluster timecodes from ffmpeg read negative in Chromium unless widened (see WebmTimecodeFixer).
            streamFactory = { WebmTimecodeFixer.wrap(process.inputStream) },
            onClose = {
                closedByUs.set(true)
                process.destroy()
            },
        )
    }

    internal fun arguments(
        binary: String,
        target: String,
        positionSec: Double,
        audioUrl: String? = null,
    ): List<String> {
        val args = mutableListOf(
            binary, "-nostdin", "-hide_banner", "-loglevel", "error",
        )
        // Input options (-fflags/-user_agent/-headers/-ss) bind to the NEXT -i only, so with a
        // separate audio playlist both inputs get the identical identity and the same seek —
        // otherwise the two renditions would start at different positions.
        val inputs = listOfNotNull(target, audioUrl?.takeIf { it != target })
        for (input in inputs) {
            args += listOf("-fflags", "+genpts", "-user_agent", StreamResolver.USER_AGENT)
            StreamResolver.refererFor(input)?.let { args += listOf("-headers", "Referer: $it\r\n") }
            if (positionSec > 0.5) {
                args += listOf("-ss", String.format(Locale.ROOT, "%.3f", positionSec))
            }
            args += listOf("-i", input)
        }
        args += if (inputs.size == 2) {
            // Demuxed master: video from input 0, the #EXT-X-MEDIA audio group from input 1.
            listOf("-map", "0:v:0", "-map", "1:a:0")
        } else {
            // Muxed playlist (RuTube/VK): both tracks in one input, audio optional.
            listOf("-map", "0:v:0", "-map", "0:a:0?")
        }
        args += listOf(
            // Quotes protect the comma inside min() — a bare filtergraph comma starts a new filter.
            "-vf", "scale=-2:'min($MAX_HEIGHT,ih)',fps=$MAX_FPS",
            "-c:v", "libvpx",
            // Pinned 2s GOP (30fps × 2): the default (128+ frames, build-dependent) left a
            // decoder that lost sync waiting up to ~4-8s for the next keyframe — audio kept
            // playing over a frozen picture until the user seeked. A short GOP bounds that
            // recovery and makes mid-stream seeks present a frame quickly.
            "-g", (MAX_FPS * 2).toString(),
            "-b:v", "1400k", "-maxrate", "2000k", "-bufsize", "2800k",
            "-crf", "33", "-qmin", "4", "-qmax", "48",
            "-deadline", "realtime", "-cpu-used", "5",
            "-c:a", "libopus", "-b:a", "128k", "-ac", "2", "-ar", "48000",
            "-f", "webm", "pipe:1",
        )
        return args
    }

    /**
     * Keeps stderr drained (an unread pipe would stall ffmpeg) and reports the tail when ffmpeg
     * dies on its own: `-loglevel error` means every line is a real failure worth surfacing.
     */
    private fun watchStderr(process: Process, closedByUs: AtomicBoolean) {
        Thread({
            val tail = StringBuilder()
            runCatching {
                process.errorStream.bufferedReader().use { reader ->
                    reader.forEachLine { line ->
                        synchronized(tail) {
                            if (tail.length < 4096) tail.append(line).append('\n')
                        }
                    }
                }
            }
            runCatching { process.waitFor() }
            if (!closedByUs.get() && process.exitValue() != 0) {
                System.err.println("ffmpeg failed (${process.exitValue()}): ${tail.toString().trim()}")
            }
        }, "pupu-ffmpeg-stderr").apply { isDaemon = true; start() }
    }
}
