package app.pupu.watch.desktop

import app.pupu.watch.core.playback.PlaybackVideoRef
import app.pupu.watch.core.playback.PageMask
import app.pupu.watch.core.playback.PageMaskState
import app.pupu.watch.core.playback.PupuPlayerPage
import app.pupu.watch.core.playback.ResolvedStream
import app.pupu.watch.core.playback.StreamResolver
import app.pupu.watch.core.playback.SubtitleTrack
import me.friwi.jcefmaven.CefAppBuilder
import me.friwi.jcefmaven.IProgressHandler
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefMessageRouter
import org.cef.callback.CefQueryCallback
import org.cef.handler.CefMessageRouterHandlerAdapter
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JPanel
import javax.swing.SwingUtilities

/** Fixed render size of a stream's hidden browser — the same scale the main site stream uses. */
private const val STREAM_SITE_WIDTH = 1280
private const val STREAM_SITE_HEIGHT = 720

/** The dock cell a full-size widget is clipped into — a small live corner of the stream. */
private const val STREAM_CELL_WIDTH = 208
private const val STREAM_CELL_HEIGHT = 120

/** One HLS rendition reported by the player page: [level] is the index used by [setQuality]. */
internal data class WebVideoQuality(val level: Int, val height: Int, val bitrate: Int)

internal data class WebVideoState(
    val hasVideo: Boolean,
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val rate: Double,
    val error: String? = null,
    val loading: Boolean = false,
    /** HLS levels for the quality selector; empty for YouTube/Direct/transcode-less paths. */
    val levels: List<WebVideoQuality> = emptyList(),
    /** Chosen level, -1 = auto. */
    val currentLevel: Int = -1,
    /** When the page pushed this sample; lets the slider advance between the 300ms pushes. */
    val updatedAtMs: Long = 0L,
) {
    /** Forwards the pushed sample by the time it has been waiting here — the page ticks far
     *  less often than the UI, and displaying the raw sample made the slider step visibly. */
    fun positionMsNow(): Long {
        if (!playing || updatedAtMs <= 0L) return positionMs
        val elapsed = System.currentTimeMillis() - updatedAtMs
        if (elapsed <= 0L) return positionMs
        return (positionMs + (elapsed * rate).toLong()).coerceAtLeast(0L)
    }
}

/**
 * In-app video engine backed by a single embedded Chromium (JCEF) instance that hosts the shared
 * player page ([PupuPlayerPage]). All web providers (YouTube/RuTube/VK) are driven through the
 * page's uniform window.PupuPlayer API — the page pushes its state back every 500ms through the
 * CEF message router (window.cefQuery), so video switching never blocks on page readiness and a
 * stale load can no longer overwrite the newly started one.
 */
internal class JcefVideoEngine(
    private val onStatus: (String) -> Unit,
    /** One `P:` payload from the player page; the controller decides what it means. */
    private val onP2p: (String) -> Unit = {},
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-jcef-video").apply { isDaemon = true }
    }
    private val lastState = AtomicReference(WebVideoState(false, false, 0L, 0L, 1.0))

    /** Container placed into the video card of PlaybackPanel; hosts the embedded browser component. */
    val container = JPanel(BorderLayout()).apply {
        // CEF's own default backdrop is white; without this the letterboxed video sits on a white
        // frame until (and around) the page paints black.
        background = Ui.videoBg
    }

    @Volatile private var client: CefClient? = null
    @Volatile private var browser: CefBrowser? = null
    @Volatile private var started = false
    @Volatile private var disposed = false
    @Volatile private var pageUrl: String? = null
    @Volatile private var pageServer: com.sun.net.httpserver.HttpServer? = null
    @Volatile private var pageLoaded = false
    @Volatile private var cacheDir: File? = null
    /**
     * CEF silently drops loadURL while the browser component is not shown by a real, visible
     * window (an off-screen holder still leaves the browser on about:blank). The BROWSER card
     * starts hidden inside PlaybackPanel's CardLayout, so navigation is deferred until the
     * engine is told the card is on screen via [onCardShown].
     */
    @Volatile private var navigationRequested = false
    private val pendingEval = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private val navRetryTimer = java.util.Timer("pupu-jcef-nav-retry", true)
    /** Bumped on every load/unload so a slow source-captions fetch can never land on a newer video. */
    private val subtitleGen = java.util.concurrent.atomic.AtomicInteger()

    val latestState: WebVideoState get() = lastState.get()

    /**
     * Source-provided subtitle tracks (§69 «субтитры берутся из источника»): parsed off the UI
     * thread after [loadVideo] resolves the stream, delivered as `emptyList()` when the current
     * video has none (so the panel can drop the previous video's tracks). Carries the [ref] the
     * tracks belong to so a fetch that outlived its video can be recognised and dropped.
     * Invoked on any thread — consumers must hop to the EDT themselves.
     */
    @Volatile var onSourceSubtitleTracks: ((PlaybackVideoRef, List<SubtitleTrack>) -> Unit)? = null

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { shutdownNow() }
        })
    }

    /**
     * Starts the embedded browser and loads the player page in the background so the first
     * web video (YouTube/RuTube/VK) does not pay CEF init + page load + iframe_api fetch
     * on the critical path. Safe to call multiple times; no-op after [shutdown].
     */
    fun prewarm() {
        executor.execute {
            if (disposed) return@execute
            runCatching { ensureStarted() }
        }
    }

    fun loadVideo(ref: PlaybackVideoRef, playing: Boolean, positionMs: Long, rate: Double) {
        executor.execute {
            if (disposed) return@execute
            try {
                ensureStarted()
            } catch (t: Throwable) {
                if (!disposed) onStatus("Не удалось открыть встроенный браузер: ${t.message}")
                return@execute
            }
            lastState.set(WebVideoState(false, false, 0L, 0L, rate, error = null, loading = true))
            onStatus("Загрузка видео…")
            maybeNavigate()
            val resolved = StreamResolver.resolve(ref)
            val spec = if (resolved != null) {
                hlsSpec(resolved.url, playing, positionMs, rate)
            } else {
                "{\"provider\":\"" + ref.provider.name.lowercase() + "\"," +
                    "\"id\":" + jsonString(ref.id) + "," +
                    "\"ownerId\":" + (ref.ownerId?.let { jsonString(it) } ?: "null") + "," +
                    "\"autoplay\":" + (if (playing) "true" else "false") + "," +
                    "\"positionSec\":" + (positionMs / 1000.0) + "," +
                    "\"rate\":" + rate + "}"
            }
            eval("PupuPlayer.load($spec)")
            dispatchSourceCaptions(ref, resolved)
        }
    }

    /**
     * Plays an already-resolved HLS URL through the player page's hls adapter (hls.js behind
     * [HlsProxy]). Used for YouTube videos that expose no progressive MP4: their own HLS manifest
     * plays here instead of the embed player, which the video owner may have disabled
     * ("playback on other websites has been disabled").
     */
    fun loadHls(src: String, playing: Boolean, positionMs: Long, rate: Double) {
        executor.execute {
            if (disposed) return@execute
            try {
                ensureStarted()
            } catch (t: Throwable) {
                if (!disposed) onStatus("Не удалось открыть встроенный браузер: ${t.message}")
                return@execute
            }
            lastState.set(WebVideoState(false, false, 0L, 0L, rate, error = null, loading = true))
            onStatus("Загрузка видео…")
            onCardShown()
            maybeNavigate()
            eval("PupuPlayer.load(" + hlsSpec(src, playing, positionMs, rate) + ")")
        }
    }

    /** The `{provider:"hls", …}` spec the player page consumes; shared by resolved and raw HLS. */
    private fun hlsSpec(src: String, playing: Boolean, positionMs: Long, rate: Double): String {
        val port = runCatching { java.net.URI(ensurePageUrl()).port }.getOrDefault(0)
        return "{\"provider\":\"hls\"," +
            "\"src\":" + jsonString(src) + "," +
            "\"proxy\":" + jsonString(HlsProxy.prefix(port)) + "," +
            "\"autoplay\":" + (if (playing) "true" else "false") + "," +
            "\"positionSec\":" + (positionMs / 1000.0) + "," +
            "\"rate\":" + rate + "}"
    }

    /**
     * Delivers the provider's own caption tracks (§69 «из источника»), fetched and parsed off the
     * JCEF thread — this executor also runs commands()/state evals, which must not wait on the
     * network. Bumping [subtitleGen] on every load/unload drops any fetch still in flight; the
     * [ref] lets the panel double-check a callback that raced past the generation guard.
     */
    private fun dispatchSourceCaptions(ref: PlaybackVideoRef, resolved: ResolvedStream?) {
        val gen = subtitleGen.incrementAndGet()
        val captions = resolved?.captions.orEmpty()
        val callback = onSourceSubtitleTracks ?: return
        if (captions.isEmpty()) {
            callback(ref, emptyList())
            return
        }
        Thread({
            val tracks = runCatching { StreamResolver.captionTracks(captions) }.getOrElse { emptyList() }
            if (!disposed && subtitleGen.get() == gen) callback(ref, tracks)
        }, "pupu-source-subs").apply { isDaemon = true }.start()
    }

    fun applyState(playing: Boolean, positionMs: Long, rate: Double, seek: Boolean = true) {
        executor.execute {
            if (disposed || browser == null) return@execute
            runCatching { eval("PupuPlayer.commands($playing,${positionMs / 1000.0},$rate,$seek)") }
        }
    }

    /**
     * Viewer-local sound (§38 «громкость источника регулируется зрителем отдельно»).
     * The page remembers the value and re-applies it whenever an adapter boots.
     */
    /** §126 (разрез 3): the page draws the reaction itself — this surface IS the page. */
    fun showReaction(emoji: String, size: Int, opacity: Float, durationMs: Int, maxCount: Int) {
        runCatching {
            eval("PupuPlayer.reaction(${jsString(emoji)},$size,$opacity,$durationMs,$maxCount)")
        }
    }

    private fun jsString(value: String): String = buildString {
        append('"')
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                else -> append(c)
            }
        }
        append('"')
    }

    fun setVolume(volume01: Double, muted: Boolean) {
        executor.execute {
            if (disposed) return@execute
            runCatching { eval("PupuPlayer.volume(${volume01.coerceIn(0.0, 1.0)},${muted})") }
        }
    }

    /**
     * YouTube service captions. Toggling while a video is up reloads it in place at its position;
     * calling this before [loadVideo] only stores the preference for the next boot.
     */
    fun setCaptions(on: Boolean) {
        executor.execute {
            if (disposed) return@execute
            runCatching { eval("PupuPlayer.captions(${on})") }
        }
    }

    /**
     * Viewer-local quality pick (§ «нет настройки качества»): -1 = auto, otherwise a level index
     * from [WebVideoState.levels]. The page applies it to hls.js or restarts the transcode.
     */
    fun setQuality(level: Int) {
        executor.execute {
            if (disposed) return@execute
            runCatching { eval("PupuPlayer.quality($level)") }
        }
    }

    fun seekTo(positionMs: Long) {
        executor.execute {
            if (disposed || browser == null) return@execute
            runCatching {
                val state = lastState.get()
                val clamped = if (state.durationMs > 0) {
                    positionMs.coerceIn(0L, (state.durationMs - 300).coerceAtLeast(0L))
                } else {
                    positionMs.coerceAtLeast(0L)
                }
                eval("PupuPlayer.seek(${clamped / 1000.0})")
            }
        }
    }

    fun refreshState() {
        // The player page pushes its state every 500ms; nothing to poll.
    }

    fun unload() {
        subtitleGen.incrementAndGet()
        executor.execute {
            runCatching { eval("PupuPlayer.clear()") }
            lastState.set(WebVideoState(false, false, 0L, 0L, 1.0))
        }
    }

    fun shutdown() {
        disposed = true
        executor.shutdownNow()
        runCatching { shutdownNow() }
    }

    /** CEF tears down natively once; a second call (panel shutdown + JVM hook) is a crash. */
    private val shutdownRan = java.util.concurrent.atomic.AtomicBoolean()

    private fun shutdownNow() {
        if (!shutdownRan.compareAndSet(false, true)) return
        runCatching { navRetryTimer.cancel() }
        runCatching { captureScheduler.shutdownNow() }
        runCatching { jpegExecutor.shutdownNow() }
        // The client is disposed by CefApp.dispose() below — disposing it here as well made
        // CefClient.dispose() (not idempotent) fire clientWasDisposed twice and CEF crash in
        // a second N_Shutdown.
        runCatching { disposeBrowser(disposeClient = false) }
        runCatching { pageServer?.stop(0) }
        pageServer = null
        pageUrl = null
        runCatching {
            val app = synchronized(companionLock) {
                val current = existingApp
                existingApp = null
                current
            }
            app?.dispose()
        }
        // Per-instance cache: drop it after the browser process is gone so restarts start clean
        // and dead leftovers never accumulate in ~/.pupu-watch.
        cacheDir?.let { dir ->
            runCatching { dir.deleteRecursively() }
        }
        cacheDir = null
    }

    /**
     * CEF refuses to open a second browser against the same root_cache_path ("Opening in
     * existing browser session") — the new client then silently attaches to the foreign
     * process, its message router never sees page queries, and web playback hangs on
     * "Загрузка видео…" forever. Give every app instance its own cache directory and sweep
     * leftovers of dead processes on startup.
     */
    private fun resolveCacheDir(home: File): File {
        System.getProperty("pupu.jcef.cache")?.let { return File(it) }
        sweepStaleCaches(home)
        val pid = ProcessHandle.current().pid()
        val dir = File(home, "jcef-cache-$pid")
        cacheDir = dir
        return dir
    }

    private fun sweepStaleCaches(home: File) {
        val entries = home.listFiles { f -> f.isDirectory && f.name.startsWith("jcef-cache-") } ?: return
        for (f in entries) {
            val pid = f.name.removePrefix("jcef-cache-").toLongOrNull() ?: continue
            val alive = try {
                ProcessHandle.of(pid).map { p -> p.isAlive }.orElse(false)
            } catch (e: Exception) {
                false
            }
            if (!alive) runCatching { f.deleteRecursively() }
        }
    }

    private fun ensureStarted() {
        if (disposed) return
        if (started && browser != null) return
        val app = ensureApp()
        disposeBrowser()
        val newClient = app.createClient()
        val router = CefMessageRouter.create(object : CefMessageRouterHandlerAdapter() {
            override fun onQuery(
                browser: CefBrowser?,
                frame: org.cef.browser.CefFrame?,
                queryId: Long,
                query: String?,
                persistent: Boolean,
                callback: CefQueryCallback?,
            ): Boolean {
                val q = query ?: return false
                when {
                    q.startsWith("S:") -> {
                        handleStatePush(q.removePrefix("S:"))
                        callback?.success("")
                        return true
                    }
                    q.startsWith("E:") -> {
                        handleStatusPush(q.removePrefix("E:"))
                        callback?.success("")
                        return true
                    }
                    q.startsWith("P:") -> {
                        // Direct-channel traffic: the page only reports, the controller routes.
                        onP2p(q.removePrefix("P:"))
                        callback?.success("")
                        return true
                    }
                    q.startsWith("M:") -> {
                        // §62: the site page pushes its sensitive-field rectangles.
                        handleMaskPush(q.removePrefix("M:"))
                        callback?.success("")
                        return true
                    }
                }
                return false
            }
        })
        newClient.addMessageRouter(router)
        pageLoaded = false
        pendingEval.clear()
        newClient.addLoadHandler(object : org.cef.handler.CefLoadHandlerAdapter() {
            override fun onLoadEnd(browser: CefBrowser?, frame: org.cef.browser.CefFrame?, httpStatusCode: Int) {
                if (frame?.isMain != true) return
                // §62: (re)install the mask script on every site navigation — SPA navigations
                // keep the installed copy, full loads need it again.
                if (browser != null && browser === siteBrowser) {
                    runCatching { frame.executeJavaScript(PageMask.SCRIPT, browser.url ?: "", 0) }
                }
                // Ignore the initial about:blank load — only the served player page arms the queue.
                val url = browser?.url
                val expected = pageUrl
                if (expected == null || url == null || !url.startsWith(expected)) return
                pageLoaded = true
                while (true) {
                    val expr = pendingEval.poll() ?: break
                    runCatching { evalNow(expr) }
                }
            }
        })
        // §122: the site browser's main-frame navigations become `page_state` for the viewers.
        // The player page reports nothing here — it never navigates away from its loopback URL
        // in a way the viewers care about.
        newClient.addDisplayHandler(object : org.cef.handler.CefDisplayHandlerAdapter() {
            override fun onAddressChange(browser: CefBrowser?, frame: org.cef.browser.CefFrame?, url: String?) {
                if (browser == null || browser !== siteBrowser || url == null) return
                if (frame?.isMain != true) return
                runCatching { onSiteState?.invoke(url) }
            }
        })
        var newBrowser: CefBrowser? = null
        // CEF silently drops loadURL() calls issued after creation until the native window is
        // fully realized and painted, even when Swing reports the component isShowing with a
        // real size. Create the browser directly at the player page URL so the first navigation
        // happens at creation time, when CEF always honors it; maybeNavigate() still re-issues
        // later navigations (page reloads) once the component is shown.
        val startUrl = ensurePageUrl()
        SwingUtilities.invokeAndWait {
            newBrowser = newClient.createBrowser(startUrl, false, false)
        }
        val created = newBrowser ?: error("Browser creation failed")
        client = newClient
        browser = created
        pageLoaded = false
        SwingUtilities.invokeAndWait {
            container.removeAll()
            container.add(created.uiComponent, BorderLayout.CENTER)
            container.revalidate()
            container.repaint()
        }
        started = true
        // The initial navigation was issued at creation time; only re-issue if it was dropped.
        maybeNavigate()
    }

    /**
     * Must be called on the EDT once the [container] is inside a visible window. CEF ignores
     * loadURL until then, so the first web video would otherwise hang on "Загрузка видео…"
     * forever when the BROWSER card starts hidden in PlaybackPanel's CardLayout.
     */
    fun onCardShown() {
        navigationRequested = true
        // The BROWSER card is 0×0 while hidden in CardLayout; the CEF native window can keep
        // that initial pixel size after the card is shown and render the page (the video) in
        // the top-left corner of the enlarged area. Nudge a resize to the real bounds.
        SwingUtilities.invokeLater { nudgeBounds() }
        // The card can still be un-sized for several layout passes — the old single 300ms shot
        // gave up there and the video stayed black (audio played) until a window resize.
        retryNudge(300, 10)
    }

    /** Resizes the CEF widget to its parent; false while the card is still 0×0 (retry later). */
    private fun nudgeBounds(): Boolean {
        if (disposed) return false
        val ui = browser?.uiComponent ?: return false
        val parent = ui.parent ?: return false
        if (parent.width <= 0 || parent.height <= 0) return false
        ui.setSize(parent.width, parent.height)
        parent.revalidate()
        parent.repaint()
        return true
    }

    private fun retryNudge(delayMs: Long, attemptsLeft: Int) {
        if (attemptsLeft <= 0 || disposed) return
        navRetryTimer.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (disposed) return
                SwingUtilities.invokeLater {
                    if (!disposed && !nudgeBounds()) retryNudge(delayMs, attemptsLeft - 1)
                }
            }
        }, delayMs)
    }

    private fun maybeNavigate() {
        if (disposed || !navigationRequested) return
        val expected = pageUrl ?: return
        val b = browser ?: return
        if (b.url == expected && pageLoaded) return
        // CEF silently drops loadURL until the embedded component is actually shown and laid
        // out inside the visible BROWSER card (isDisplayable alone is not enough — a hidden
        // CardLayout child is displayable yet its native window never paints, so loadURL is a
        // no-op). Issue the navigation from the EDT after a layout pass has sized the widget,
        // and retry until it takes; onLoadEnd then re-arms the pending-eval queue.
        fun issueOrRetry() {
            val shown = container.isShowing && container.width > 0 && container.height > 0
            if (!shown) {
                navRetryTimer.schedule(object : java.util.TimerTask() {
                    override fun run() { if (!disposed) SwingUtilities.invokeLater { issueOrRetry() } }
                }, 200)
                return
            }
            pageLoaded = false
            b.loadURL(expected)
        }
        if (SwingUtilities.isEventDispatchThread()) issueOrRetry()
        else SwingUtilities.invokeLater { issueOrRetry() }
    }

    /**
     * JCEF has no loadHTML API, so the shared player page is served from a loopback HTTP server.
     * The server starts on the first web video and is stopped together with the engine.
     */
    private fun ensurePageUrl(): String {
        pageUrl?.let { return it }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool { r ->
            Thread(r, "pupu-player-http").apply { isDaemon = true }
        }
        server.createContext("/p") { exchange ->
            val bytes = PupuPlayerPage.HTML.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            runCatching { exchange.responseBody.use { it.write(bytes) } }
            exchange.close()
        }
        server.createContext(HlsProxy.SCRIPT_PATH) { exchange ->
            runCatching { HlsProxy.serveScript(exchange) }
            runCatching { exchange.close() }
        }
        server.createContext(HlsProxy.PATH) { exchange ->
            runCatching { HlsProxy.serve(exchange) }
        }
        server.start()
        pageServer = server
        val url = "http://127.0.0.1:${server.address.port}/p"
        pageUrl = url
        return url
    }

    private fun handleStatePush(json: String) {
        if (!json.contains("\"hasVideo\":true")) {
            // Keep the last playing position while the page reloads, but drop "video ready".
            val current = lastState.get()
            if (current.hasVideo) lastState.set(current.copy(hasVideo = false, positionMs = 0L))
            return
        }
        val positionMs = ((Regex(""""pos":([\d.]+)""").find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) * 1000).toLong()
        val durationMs = ((Regex(""""dur":([\d.]+)""").find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0) * 1000).toLong()
        val rate = Regex(""""rate":([\d.]+)""").find(json)?.groupValues?.get(1)?.toDoubleOrNull() ?: 1.0
        val playing = !json.contains("\"paused\":true")
        val currentLevel = Regex(""""q":(-?\d+)""").find(json)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val levels = parseQualities(json)
        lastState.set(
            WebVideoState(
                true, playing, positionMs, durationMs, rate,
                levels = levels, currentLevel = currentLevel,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    /** Parses `"levels":[{"i":0,"h":720,"bw":2500000},…]` — the exact key order the page emits. */
    private fun parseQualities(json: String): List<WebVideoQuality> {
        val inner = Regex(""""levels":\[(.*?)\]""").find(json)?.groupValues?.get(1) ?: return emptyList()
        return Regex("""\{"i":(\d+),"h":(\d+),"bw":(\d+)\}""").findAll(inner).map { match ->
            WebVideoQuality(
                level = match.groupValues[1].toIntOrNull() ?: 0,
                height = match.groupValues[2].toIntOrNull() ?: 0,
                bitrate = match.groupValues[3].toIntOrNull() ?: 0,
            )
        }.toList()
    }

    private fun handleStatusPush(json: String) {
        val error = when {
            json.contains("\"error\":null") -> null
            else -> Regex(""""error":"([^"]*)"""").find(json)?.groupValues?.get(1)
        }
        val loading = json.contains("\"loading\":true")
        val status = when {
            error != null -> error
            loading -> "Загрузка видео…"
            else -> "Видео воспроизводится внутри приложения"
        }
        onStatus(status)
        if (error != null) {
            lastState.updateAndGet { it.copy(error = error, loading = false, hasVideo = false) }
        }
    }

    private fun eval(expr: String) {
        // Queue commands until the player page has finished loading, so the first load() call
        // is never executed against about:blank and lost.
        if (!pageLoaded) {
            pendingEval.add(expr)
            return
        }
        evalNow(expr)
    }

    /** Host → page (direct channel): apply a frame the room relayed to us. */
    fun p2pSignal(type: String, payloadJson: String) {
        eval("window.PupuP2P && window.PupuP2P.signal(" + jsonString(type) + "," + payloadJson + ")")
    }

    /** Host → page: a window of this device's own file, ready to be framed and sent to the
     *  viewer that asked for it (§123 multi-peer; null = the single attached peer). */
    fun p2pPut(off: Long, b64: String, peer: String? = null) {
        val peerArg = if (peer == null) "null" else jsonString(peer)
        eval("window.PupuP2P && window.PupuP2P.put(" + off + "," + jsonString(b64) + "," + peerArg + ")")
    }

    /** Host → page: close one named channel; without a name both channels go away (shutdown). */
    fun p2pClose(channel: String? = null) {
        eval(
            if (channel == null) {
                "window.PupuP2P && window.PupuP2P.close()"
            } else {
                "window.PupuP2P && window.PupuP2P.close(" + jsonString(channel) + ")"
            },
        )
    }

    /** Host → page (viewer): ask the owner for a window of the file being watched. */
    fun p2pWant(off: Long, len: Int) {
        eval("window.PupuP2P && window.PupuP2P.want(" + off + "," + len + ")")
    }

    /** Host → page (viewer): open one named channel towards the source's owner. */
    fun p2pConnect(toInstallationId: String, fileId: String, channel: String) {
        eval(
            "window.PupuP2P && window.PupuP2P.connect(" +
                jsonString(toInstallationId) + "," + jsonString(fileId) + "," + jsonString(channel) + ")",
        )
    }

    /** Host → page (owner): one already-framed binary message of a frame stream (§122/§123). */
    fun p2pFrame(messageB64: String, channel: String) {
        eval("window.PupuP2P && window.PupuP2P.frame(" + jsonString(messageB64) + "," + jsonString(channel) + ")")
    }

    /** Host → page: a control string for the peer (`page_on`/`page_off`/`page_ack`/…). */
    fun p2pPageSend(json: String, channel: String) {
        eval("window.PupuP2P && window.PupuP2P.pageSend(" + jsonString(json) + "," + jsonString(channel) + ")")
    }

    /** Host → page: which binary format incoming messages use (frame stream or file window). */
    fun p2pPageMode(on: Boolean, channel: String) {
        eval(
            "window.PupuP2P && window.PupuP2P.pageMode(" +
                (if (on) "true" else "false") + "," + jsonString(channel) + ")",
        )
    }

    // --- Web source (§122): the owner's site browser and page capture (plan slice 3) -----

    /** Component hosting the owner's site; PlaybackPanel places it into the SITE card. */
    val siteContainer = JPanel(BorderLayout()).apply { background = Ui.videoBg }

    /** Asks the controller whether a frame is due right now — no viewer waiting, no snapshot. */
    @Volatile var captureDue: (() -> Boolean)? = null

    /** One JPEG straight from the capture; the controller owns the send/no-send decision. */
    @Volatile var onPageFrame: ((ByteArray) -> Unit)? = null

    /** Reports the real capture size (once, and whenever it changes) so `page_meta` stays honest. */
    @Volatile var onCaptureSize: ((Int, Int) -> Unit)? = null

    /** Every main-frame navigation of the site becomes `page_state` for the viewers. */
    @Volatile var onSiteState: ((String) -> Unit)? = null

    /** Capture cadence from the owner's `fps`; the pump still has the final say per frame. */
    @Volatile var captureIntervalMs: (() -> Long)? = null

    /** §62: mask passwords/payment inputs in outgoing frames (owner's toggle, on by default). */
    @Volatile var maskInputs: Boolean = true
    @Volatile private var maskState: PageMaskState? = null
    @Volatile private var maskChangedAtMs = 0L

    /** Last mask pushed by the site page (§62); exposed for probes and diagnostics. */
    val currentMask: PageMaskState? get() = maskState

    @Volatile private var siteBrowser: CefBrowser? = null
    @Volatile private var siteUrl: String? = null
    private val captureScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pupu-page-capture").apply { isDaemon = true }
    }
    private val jpegExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-page-jpeg").apply { isDaemon = true }
    }
    /** Touched only on the capture paths (self-rescheduling task → jpegExecutor). */
    private var captureWidth = 0
    private var captureHeight = 0
    @Volatile private var captureArmed = false

    // --- §124 разрез 4б: one hidden browser per OWN PAGE stream (multi-view) -------------

    /**
     * The capture dock (§124 разрез 4б): a small ALWAYS-VISIBLE row hosting the streams'
     * browser widgets. Measured on the test machine (`StreamSiteCaptureProbe`): JOGL cannot
     * even initialize a GLCanvas in an invisible parent (GLException «Unable to determine
     * GraphicsConfiguration» — the site path only works because its container sits in a
     * visible card) and `createScreenshot` dies the moment the widget hides (`getGL() ==
     * null`). So the widget must stay shown. Each cell CLIPS a FULL-SIZE (1280×720) widget
     * into a small live corner: the browser renders at the widget's size — exactly the frame
     * viewers receive — while Swing clipping only limits what the owner sees. Hidden while
     * no stream exists.
     */
    val streamDock = JPanel(FlowLayout(FlowLayout.LEFT, 4, 4)).apply {
        background = Ui.videoBg
        isVisible = false
    }

    /** Asks whether a specific stream's frame is due right now (its own fps gate). */
    @Volatile var streamCaptureDue: ((String) -> Boolean)? = null

    /** One JPEG of a stream; the controller owns the send/no-send decision. */
    @Volatile var onStreamFrame: ((String, ByteArray) -> Unit)? = null

    /** Reports a stream's real capture size once per change (honest `page_meta`). */
    @Volatile var onStreamCaptureSize: ((String, Int, Int) -> Unit)? = null

    /** §42 (разрез 7): resolution scale for a stream's snapshot — class + load, 1 = full. */
    @Volatile var streamScale: ((String) -> Float)? = null

    /** §43 (разрез 7): how long THIS device spent encoding a stream frame (load meter). */
    @Volatile var onCaptureWork: ((Long) -> Unit)? = null

    /** Concurrent: the capture tick iterates while the executor opens/closes entries. */
    private val streamSites = ConcurrentHashMap<String, CefBrowser>()
    private val streamSiteUrls = ConcurrentHashMap<String, String>()
    private val streamSiteContainers = ConcurrentHashMap<String, JPanel>()
    private val streamSiteSizes = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val streamSiteReady = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var streamSitePlan: Map<String, String> = emptyMap()
    @Volatile private var lastStreamCaptureErrorAtMs = 0L

    /**
     * Owner: opens the shared site (§58 «Открыть сайт») in a **second** browser. The player
     * page keeps running in the first one — it owns the direct channel, and navigating it to
     * the site would silently kill the stream (the page would no longer exist).
     */
    fun openSite(url: String) {
        executor.execute {
            if (disposed) return@execute
            if (siteUrl == url && siteBrowser != null) return@execute
            try {
                ensureStarted()
            } catch (t: Throwable) {
                if (!disposed) onStatus("Не удалось открыть браузер: ${t.message}")
                return@execute
            }
            siteUrl = url
            val existing = siteBrowser
            if (existing != null) {
                navigateSite(existing, url)
                return@execute
            }
            val cefClient = client ?: return@execute
            var created: CefBrowser? = null
            // Off-screen rendering, same creation rule as the player page: navigating at
            // creation time is the one moment CEF never drops, even before the card is on
            // screen. OSR is not a detail — `createScreenshot` refuses windowed browsers, and
            // the GLCanvas that JCEF returns renders and forwards input like any component.
            SwingUtilities.invokeAndWait { created = cefClient.createBrowser(url, true, false) }
            val site = created ?: return@execute
            siteBrowser = site
            SwingUtilities.invokeLater {
                if (disposed || siteBrowser !== site) {
                    runCatching { site.close(true) }
                    return@invokeLater
                }
                // A broken JOGL setup (missing sun.awt export on JDK 16+) throws here; without
                // this guard the exception would kill the EDT task silently and the site would
                // simply never appear.
                val added = runCatching {
                    siteContainer.removeAll()
                    siteContainer.add(site.uiComponent, BorderLayout.CENTER)
                    siteContainer.revalidate()
                    siteContainer.repaint()
                }.isSuccess
                if (!added) {
                    siteBrowser = null
                    runCatching { siteContainer.remove(site.uiComponent) }
                    runCatching { site.close(true) }
                    onStatus(
                        "Не удалось показать сайт: не инициализировался рендер браузера — " +
                            "запускайте приложение с --add-exports=java.desktop/sun.awt=ALL-UNNAMED",
                    )
                    return@invokeLater
                }
                nudgeSiteBounds()
            }
            armCapture()
        }
    }

    /** Re-issues the navigation until the SITE card is on screen (CEF drops hidden loadURL). */
    private fun navigateSite(site: CefBrowser, url: String) {
        fun issue() {
            if (disposed || siteBrowser !== site) return
            val shown = siteContainer.isShowing && siteContainer.width > 0 && siteContainer.height > 0
            if (!shown) {
                navRetryTimer.schedule(object : java.util.TimerTask() {
                    override fun run() { if (!disposed) SwingUtilities.invokeLater { issue() } }
                }, 200)
                return
            }
            SwingUtilities.invokeLater { runCatching { site.loadURL(url) } }
        }
        issue()
    }

    /** Owner: the source went away (or stopped being a page) — drop the site browser. */
    fun closeSite() {
        siteUrl = null
        executor.execute {
            val site = siteBrowser ?: return@execute
            siteBrowser = null
            SwingUtilities.invokeLater {
                runCatching { siteContainer.remove(site.uiComponent) }
                runCatching { site.close(true) }
                siteContainer.revalidate()
                siteContainer.repaint()
            }
        }
    }

    /** Must be called on the EDT once the SITE card is visible: the native widget starts 0×0. */
    fun onSiteCardShown() {
        SwingUtilities.invokeLater { nudgeSiteBounds() }
        retrySiteNudge(300, 10)
    }

    private fun nudgeSiteBounds(): Boolean {
        val ui = siteBrowser?.uiComponent ?: return false
        val parent = ui.parent ?: return false
        if (parent.width <= 0 || parent.height <= 0) return false
        ui.setSize(parent.width, parent.height)
        parent.revalidate()
        parent.repaint()
        return true
    }

    private fun retrySiteNudge(delayMs: Long, attemptsLeft: Int) {
        if (attemptsLeft <= 0 || disposed) return
        navRetryTimer.schedule(object : java.util.TimerTask() {
            override fun run() {
                if (disposed) return
                SwingUtilities.invokeLater {
                    if (!disposed && !nudgeSiteBounds()) retrySiteNudge(delayMs, attemptsLeft - 1)
                }
            }
        }, delayMs)
    }

    /**
     * §124: makes the captured set exactly [streams] (sourceId → url) — opens the missing
     * browsers, closes the gone ones, reopens on a URL change. Idempotent: the panel calls
     * it on every render, the plan comparison keeps that free.
     */
    fun syncStreamSites(streams: Map<String, String>) {
        if (streams == streamSitePlan) return
        streamSitePlan = streams
        // The dock must be SHOWING before the widgets are added (the JOGL requirement above);
        // the panel mirrors this on the wrapping row, which is what makes the cells visible.
        streamDock.isVisible = streams.isNotEmpty()
        if (streamDock.isVisible) {
            streamDock.revalidate()
            streamDock.repaint()
        }
        if (streams.isNotEmpty()) armCapture()
        executor.execute {
            if (disposed) return@execute
            for ((sourceId, browser) in streamSites.toMap()) {
                val wanted = streams[sourceId]
                if (wanted == null || wanted != streamSiteUrls[sourceId]) closeStreamSiteLocked(sourceId, browser)
            }
            for ((sourceId, url) in streams) {
                if (streamSites[sourceId] == null) openStreamSiteLocked(sourceId, url)
            }
        }
    }

    private fun openStreamSiteLocked(sourceId: String, url: String) {
        try {
            ensureStarted()
        } catch (t: Throwable) {
            if (!disposed) onStatus("Не удалось открыть браузер: ${t.message}")
            return
        }
        val cefClient = client ?: return
        // The cell clips; the widget inside stays FULL-SIZE — the browser renders at the
        // widget's size, so the viewers receive1280×720 while the owner sees a corner.
        val container = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
            preferredSize = Dimension(STREAM_CELL_WIDTH, STREAM_CELL_HEIGHT)
            maximumSize = Dimension(STREAM_CELL_WIDTH, STREAM_CELL_HEIGHT)
            background = Ui.videoBg
        }
        var created: CefBrowser? = null
        try {
            // Off-screen, same creation rule as the site browser (§122): `createScreenshot`
            // only exists for OSR, and navigating at creation is the one moment CEF keeps.
            SwingUtilities.invokeAndWait { created = cefClient.createBrowser(url, true, false) }
        } catch (t: Throwable) {
            if (!disposed) onStatus("Не удалось открыть поток: ${t.message}")
            return
        }
        val browser = created ?: return
        streamSites[sourceId] = browser
        streamSiteUrls[sourceId] = url
        streamSiteContainers[sourceId] = container
        SwingUtilities.invokeLater {
            if (disposed || streamSites[sourceId] !== browser) {
                runCatching { browser.close(true) }
                return@invokeLater
            }
            val failure = runCatching {
                streamDock.add(container)
                // The cell must have a size before the GLCanvas is added — JOGL resolves its
                // GraphicsConfiguration through the parent chain (measured: GLException
                // «Unable to determine GraphicsConfiguration» without it/the add-exports flag).
                container.setSize(STREAM_CELL_WIDTH, STREAM_CELL_HEIGHT)
                val widget = browser.uiComponent
                // FULL-SIZE inside the small cell: Swing clips the corner the owner sees,
                // while the browser renders at the widget's size — the viewers' frame size.
                widget.setSize(STREAM_SITE_WIDTH, STREAM_SITE_HEIGHT)
                container.add(widget)
                container.revalidate()
                streamDock.revalidate()
            }.exceptionOrNull()
            if (failure == null) {
                streamSiteReady.add(sourceId)
                onStatus("Поток открыт: $sourceId (${STREAM_SITE_WIDTH}x$STREAM_SITE_HEIGHT)")
            } else {
                onStatus(
                    "Не удалось инициализировать рендер потока: $sourceId — " +
                        "${failure::class.simpleName}: ${failure.message} @ " +
                        failure.stackTrace.take(6).joinToString(" | ") {
                            "${it.className.substringAfterLast('.')}.${it.methodName}"
                        },
                )
                streamSites.remove(sourceId)
                streamSiteUrls.remove(sourceId)
                streamSiteContainers.remove(sourceId)
                runCatching { streamDock.remove(container) }
                runCatching { browser.close(true) }
            }
        }
    }

    private fun closeStreamSiteLocked(sourceId: String, browser: CefBrowser) {
        streamSites.remove(sourceId)
        streamSiteUrls.remove(sourceId)
        streamSiteSizes.remove(sourceId)
        streamSiteReady.remove(sourceId)
        val container = streamSiteContainers.remove(sourceId)
        SwingUtilities.invokeLater {
            if (container != null) runCatching { streamDock.remove(container) }
            runCatching { browser.close(true) }
        }
    }

    private fun captureStreamsTick() {
        // A minimized/hidden app cannot paint (getGL() == null): pause quietly instead of
        // spamming the status line — the frames resume when the window is back.
        if (!streamDock.isShowing) return
        for ((sourceId, browser) in streamSites) {
            // The widget must have its size first — a screenshot of a 0×0 browser is nothing.
            if (sourceId !in streamSiteReady) continue
            val due = runCatching { streamCaptureDue?.invoke(sourceId) }.getOrNull() == true
            if (!due) continue
            captureStreamFrame(sourceId, browser)
        }
    }

    /** Status line is shared: a broken capture must not re-report itself every200 ms. */
    private fun streamCaptureError(message: Any?) {
        val now = System.currentTimeMillis()
        if (now - lastStreamCaptureErrorAtMs < 5_000L) return
        lastStreamCaptureErrorAtMs = now
        onStatus("Захват потока не удался: $message")
    }

    private fun captureStreamFrame(sourceId: String, site: CefBrowser) {
        val shot = runCatching { site.createScreenshot(false) }.getOrElse { t ->
            streamCaptureError(t.message)
            return
        }
        // The screenshot future completes on the canvas's next GL pass; a page that never
        // repaints would otherwise leave a listener behind on every tick.
        shot.orTimeout(3, TimeUnit.SECONDS)
        shot.whenComplete { image, failure ->
            if (failure != null) {
                streamCaptureError(failure.message)
                return@whenComplete
            }
            if (image == null || disposed) return@whenComplete
            jpegExecutor.execute {
                if (disposed || streamSites[sourceId] !== site) return@execute
                // §62's mask rectangles belong to the MAIN site's page — a stream's own
                // page never pushed them, so the frames go out unmasked (documented in the
                // multi-view plan; masking per stream page is a separate question).
                // §42 (разрез 7): the owner's class + load decide the WIRE resolution —
                // scale before the encode, and report the size the viewers actually get.
                val encodeStartedAt = System.nanoTime()
                val scale = runCatching { streamScale?.invoke(sourceId) }.getOrNull() ?: 1f
                val encoded = if (scale >= 0.999f || scale <= 0f) image else scaleImage(image, scale)
                val jpeg = runCatching { jpegBytes(encoded) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@execute
                runCatching { onCaptureWork?.invoke((System.nanoTime() - encodeStartedAt) / 1_000_000) }
                val size = encoded.width to encoded.height
                if (streamSiteSizes.put(sourceId, size) != size) {
                    runCatching { onStreamCaptureSize?.invoke(sourceId, size.first, size.second) }
                }
                runCatching { onStreamFrame?.invoke(sourceId, jpeg) }
            }
        }
    }

    /** §42: quality rung of the ladder — same aspect, fewer pixels to encode and carry. */
    private fun scaleImage(image: BufferedImage, scale: Float): BufferedImage {
        val width = (image.width * scale).toInt().coerceAtLeast(1)
        val height = (image.height * scale).toInt().coerceAtLeast(1)
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = out.createGraphics()
        graphics.drawImage(image, 0, 0, width, height, null)
        graphics.dispose()
        return out
    }

    /** Starts the self-rescheduling capture loop (once); it no-ops while no frame is due. */
    private fun armCapture() {
        if (captureArmed) return
        captureArmed = true
        scheduleCapture(200L)
    }

    private fun scheduleCapture(delayMs: Long) {
        if (disposed) return
        captureScheduler.schedule({
            runCatching { captureTick() }
            val next = runCatching { captureIntervalMs?.invoke() }.getOrNull()
                ?.coerceIn(50L, 5_000L) ?: 200L
            scheduleCapture(next)
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    /**
     * One capture opportunity: skip unless a viewer is actually waiting for a frame (§122 —
     * capture nobody needs is pure CPU), then take a page screenshot and JPEG it off the CEF
     * callback thread. The screenshot is at the browser's *logical* resolution (`false` = not
     * the physical HiDPI pixels) — exactly the pixels the owner sees, and a quarter of the
     * data on a scaled display.
     */
    private fun captureTick() {
        if (disposed) return
        captureSiteTick()
        captureStreamsTick()
    }

    /** The §122 site capture (unchanged) — split out so the streams share this loop. */
    private fun captureSiteTick() {
        val site = siteBrowser ?: return
        val due = runCatching { captureDue?.invoke() }.getOrNull() == true
        if (!due) return
        val capturedAtMs = System.currentTimeMillis()
        val shot = runCatching { site.createScreenshot(false) }.getOrElse { t ->
            onStatus("Захват страницы недоступен: ${t.message}")
            return
        }
        // The screenshot future completes on the canvas's next GL pass; a page that never
        // repaints would otherwise leave a listener behind on every tick.
        shot.orTimeout(3, TimeUnit.SECONDS)
        shot.whenComplete { image, failure ->
            if (failure != null) {
                onStatus("Захват страницы не удался: ${failure.message}")
                return@whenComplete
            }
            if (image == null || disposed) return@whenComplete
            jpegExecutor.execute {
                if (disposed || siteBrowser !== site) return@execute
                // §62: a frame captured before the newest mask arrived may show a field that
                // just appeared or moved — drop it; the next tick carries current rectangles.
                if (maskInputs && capturedAtMs < maskChangedAtMs) return@execute
                if (maskInputs) applyMask(image)
                val jpeg = runCatching { jpegBytes(image) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@execute
                if (image.width != captureWidth || image.height != captureHeight) {
                    captureWidth = image.width
                    captureHeight = image.height
                    runCatching { onCaptureSize?.invoke(image.width, image.height) }
                }
                runCatching { onPageFrame?.invoke(jpeg) }
            }
        }
    }

    /** §62: one mask push from the site page; a payload change restarts the drop window. */
    private fun handleMaskPush(payload: String) {
        val state = PageMask.parse(payload) ?: return
        if (state != maskState) {
            maskState = state
            maskChangedAtMs = System.currentTimeMillis()
        }
    }

    /** Paints the current sensitive-field rectangles over the frame (§62); the owner's own
     *  view is a live browser and never sees these rectangles — only the outgoing image does. */
    private fun applyMask(image: BufferedImage) {
        val state = maskState ?: return
        val rects = PageMask.scaled(state, image.width, image.height)
        if (rects.isEmpty()) return
        val g = image.createGraphics()
        try {
            g.color = java.awt.Color.BLACK
            for (rect in rects) {
                val x = rect.x.toInt().coerceAtLeast(0)
                val y = rect.y.toInt().coerceAtLeast(0)
                val w = rect.w.toInt().coerceAtMost(image.width - x)
                val h = rect.h.toInt().coerceAtMost(image.height - y)
                if (w > 0 && h > 0) g.fillRect(x, y, w, h)
            }
        } finally {
            g.dispose()
        }
    }

    /**
     * JPEG at the plan's quality (~70): small enough for 5 fps over a home link, sharp enough
     * for text. The shared encoder (§122/§123) also flattens the ARGB screenshot onto black.
     */
    private fun jpegBytes(image: BufferedImage): ByteArray = Jpeg.encode(image, JPEG_QUALITY)

    private fun evalNow(expr: String) {
        val b = browser ?: return
        val url = pageUrl ?: "about:blank"
        SwingUtilities.invokeLater { b.executeJavaScript(expr, url, 0) }
    }

    private fun disposeBrowser(disposeClient: Boolean = true) {
        val b = browser
        val c = client
        val site = siteBrowser
        browser = null
        client = null
        siteBrowser = null
        started = false
        pageLoaded = false
        navigationRequested = false
        pendingEval.clear()
        if (b != null) {
            SwingUtilities.invokeLater {
                runCatching { container.remove(b.uiComponent) }
                runCatching { b.close(true) }
            }
        }
        if (site != null) {
            SwingUtilities.invokeLater {
                runCatching { siteContainer.remove(site.uiComponent) }
                runCatching { site.close(true) }
            }
        }
        for ((sourceId, stream) in streamSites) {
            streamSiteUrls.remove(sourceId)
            streamSiteSizes.remove(sourceId)
            streamSiteReady.remove(sourceId)
            val container = streamSiteContainers.remove(sourceId)
            SwingUtilities.invokeLater {
                if (container != null) runCatching { streamDock.remove(container) }
                runCatching { stream.close(true) }
            }
        }
        streamSites.clear()
        streamSitePlan = emptyMap()
        if (c != null && disposeClient) {
            SwingUtilities.invokeLater { runCatching { c.dispose() } }
        }
    }

    private fun ensureApp(): CefApp {
        synchronized(companionLock) {
            existingApp?.let { return it }
            val home = File(System.getProperty("user.home"), ".pupu-watch")
            val bundle = File(home, "jcef-bundle")
            val cache = resolveCacheDir(home).absolutePath
            val builder = CefAppBuilder()
            builder.setInstallDir(bundle)
            builder.setProgressHandler(IProgressHandler { state, percent ->
                val text = when {
                    state.name.contains("DOWNLOAD") -> "Загрузка встроенного браузера… ${"%.0f".format(percent)}%"
                    state.name.contains("EXTRACT") -> "Распаковка встроенного браузера…"
                    else -> "Инициализация встроенного браузера…"
                }
                onStatus(text)
            })
            builder.addJcefArgs("--autoplay-policy=no-user-gesture-required")
            val settings = builder.getCefSettings()
            settings.root_cache_path = cache
            // Required for the site browser (§122): `CefBrowser.createScreenshot` only exists
            // for off-screen rendering — a windowed browser answers "Unsupported for windowed
            // rendering". Windowed browsers (the player page) keep working with this enabled;
            // CEF only warns against turning it on when OSR is never used.
            settings.windowless_rendering_enabled = true
            val app = builder.build()
            existingApp = app
            return app
        }
    }

    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
            }
        }
        append('"')
    }

    companion object {
        private val companionLock = Any()
        @Volatile private var existingApp: CefApp? = null

        /** Plan slice 2/3: JPEG quality of a captured page frame (~70). */
        private const val JPEG_QUALITY = 0.70f
    }
}
