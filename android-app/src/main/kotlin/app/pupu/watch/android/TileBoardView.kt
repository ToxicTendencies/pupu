package app.pupu.watch.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import app.pupu.watch.client.LoadMeter
import app.pupu.watch.client.SourceSoundBoard
import app.pupu.watch.client.TileClass
import app.pupu.watch.client.TileKind
import app.pupu.watch.client.TilePolicy
import app.pupu.watch.client.TileSpec
import app.pupu.watch.client.youtube.YouTubeStreamResolver
import app.pupu.watch.core.playback.PlaybackProvider
import app.pupu.watch.core.playback.PlaybackProviders
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max

/**
 * §124 разрез 5: the Android tile board — §37 allows «1×2 / 2×2 / адаптивные сетки /
 * прокрутку» instead of the desktop's literal 3×3, while the *logical* model of sources
 * stays shared (the list comes from [app.pupu.watch.client.buildTileSpecs] — the very same
 * one the desktop renders).
 *
 * The board lays its tiles itself: [BoardLayout] positions the cells in an adaptive grid —
 * one column on a narrow board («1×2»), two once a second cell fits («2×2»), and a taller
 * stack keeps its natural 16:9 cells and scrolls inside the board (§37 «прокрутка»).
 * Nothing is ever reparented (a moved TextureView loses its surface — the desktop's
 * JavaFX rule in Android form): tiles are added once, only their bounds change.
 *
 * Each tile mirrors the desktop set: header (source · owner), surface (own ExoPlayer for
 * MEDIA, arriving frames for PAGE, honest placeholder otherwise) and the sound row
 * («Звук» · volume · «В фокус», only where there is a player to sound). Sound (§38–§40,
 * slice 6) lives ONE step away from the tiles, in [SourceSoundBoard] — the very same class
 * the desktop projects: level and audible per source are the viewer's own, focus raises
 * only the focus (§39), a manual choice survives focus changes (§39), a hidden tile the
 * viewer wants to hear keeps playing (§40 «несколько источников звучат одновременно»).
 */
internal class TileBoardView(
    context: Context,
    private val onFocused: (key: String) -> Unit,
    private val onBackToGrid: () -> Unit,
    private val onPrioritiesChanged: () -> Unit = {},
) : ScrollView(context) {

    /** Single child holding every tile; computes the adaptive grid and scrolls it. */
    private val board = BoardLayout()

    private val tiles = LinkedHashMap<String, TileTile>()
    private var focusedKey: String? = null

    /** §38: this viewer's own sound for every source — local, session-scoped, authoritative. */
    private val sounds = SourceSoundBoard()

    /**
     * §43 (разрез 7): this viewer's measured load (0 = fine). Setting it re-evaluates which
     * FRAME tiles stay fully active (the §43 cap), what the owner is told, and — through
     * [onPrioritiesChanged] — the watched set itself. UI thread only.
     */
    var load: Int = 0
        set(value) {
            if (field == value) return
            field = value
            applyVisibility()
            onPrioritiesChanged()
        }

    /** Last accepted frame per LAZY tile — §43 «очень редкие обновления» (background threads). */
    private val lastLazyFrameAt = ConcurrentHashMap<String, Long>()

    /** Class snapshot for [shouldRenderFrame] — written on the UI thread, read off it:
     *  iterating [tiles] from a frame thread would race a re-render (CME). */
    @Volatile
    private var classSnapshot: Map<String, TileClass> = emptyMap()

    /** Board viewport in px (from this ScrollView's own size) — drives focus and stretch. */
    private var viewportHeight: Int = 0

    /** True while one tile is shown full size (the toggle/back semantics need it). */
    val hasFocusTile: Boolean get() = focusedKey != null

    /**
     * Board is on screen. Off it: players pause (battery, §43) and FRAME tiles stop counting
     * as rendered — no channel is worth frames for a tile nobody sees.
     */
    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyVisibility()
        }

    /** Visible FRAME tiles — the controller watches exactly these streams. */
    val renderedKeys: Set<String>
        get() = if (active) visibleFrameKeys else emptySet()

    @Volatile
    private var visibleFrameKeys: Set<String> = emptySet()

    private val youtubeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-android-tile-youtube").apply { isDaemon = true }
    }

    init {
        isFillViewport = false
        addView(board, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h != viewportHeight) {
            viewportHeight = h
            board.requestLayout()
        }
    }

    /** Creates/destroys tiles to match [sources]; surviving tiles keep their player. */
    fun render(sources: List<TileSpec>) {
        val wanted = sources.map { it.key }
        for (key in tiles.keys.filter { it !in wanted }) removeTile(key)
        for (source in sources) {
            val existing = tiles[source.key]
            if (existing == null) {
                val tile = TileTile(source)
                tiles[source.key] = tile
                board.addView(tile)
            } else {
                existing.updateSource(source)
            }
        }
        // §38: a stream that left the room takes its viewer-local sound with it.
        sounds.prune(wanted.toSet())
        applyVisibility()
        board.requestLayout()
    }

    /** Grid mode (null) or one tile full size. */
    fun setFocused(key: String?) {
        if (focusedKey == key) return
        focusedKey = key
        // Focus decides sound BEFORE visibility: an audible hidden tile must keep playing (§39).
        sounds.focus(key)
        tiles.values.forEach { it.syncSound() }
        applyVisibility()
        scrollTo(0, 0)
        board.requestLayout()
        // §41: focus is a class change — the owner must retune this stream.
        onPrioritiesChanged()
    }

    /**
     * §41/§43 (разрез 7): the class of every visible FRAME tile — the wire domain, from the
     * laid-out geometry (the same cell math [BoardLayout] uses) and this viewer's [load]
     * cap. A lone PLAYER tile does not make a frame fill the board — it counts as a cell.
     */
    private fun boardClasses(): Map<String, TileClass> {
        val allVisible = tiles.values.filter { it.visibility == View.VISIBLE }
        if (allVisible.isEmpty()) return emptyMap()
        val frames = allVisible.filter { it.source.kind == TileKind.FRAMES }
        if (frames.isEmpty()) return emptyMap()
        val boardWidth = if (board.width > 0) board.width else width
        val boardHeight = if (board.height > 0) board.height else height
        val columns = columnsFor(boardWidth, allVisible.size)
        val cellWidth = cellWidthFor(boardWidth, columns, focused = focusedKey != null)
        val cellHeight = if (focusedKey != null) boardHeight else cellWidth * 9 / 16 + dp(CHROME_DP)
        return TilePolicy.assignClasses(
            focusedKey = focusedKey,
            orderedVisible = frames.map { it.source.key },
            cellAreaOf = { cellWidth.toLong() * cellHeight.toLong() },
            boardArea = boardWidth.toLong() * boardHeight.toLong(),
            load = load,
            visibleTileCount = allVisible.size,
        )
    }

    /** §41: the wire class of every visible FRAME tile (1 focus / 2 large / 3 small). */
    fun priorities(): Map<String, Int> = boardClasses().mapValues { (_, cls) -> cls.wirePriority() }

    /**
     * §43 (разрез 7): may THIS arriving frame be decoded and drawn? The owner gates the
     * wire by fps, but a LAZY tile also drops work here («редкие обновления») and a frozen
     * one drops it entirely — decided BEFORE the expensive decode, on the caller's thread.
     */
    fun shouldRenderFrame(sourceId: String): Boolean {
        val cls = classSnapshot[sourceId] ?: return false
        val budget = TilePolicy.budget(cls, load)
        if (!budget.decode) return false
        if (cls != TileClass.LAZY) return true
        val now = System.currentTimeMillis()
        val gap = 1_000L / budget.fps.coerceAtLeast(1)
        val last = lastLazyFrameAt[sourceId] ?: 0L
        if (now - last < gap) return false
        lastLazyFrameAt[sourceId] = now
        return true
    }

    /** One decoded stream frame for its tile; unknown or hidden sources drop it. */
    fun frame(sourceId: String, bitmap: Bitmap) {
        val tile = tiles[sourceId] ?: return
        if (tile.visibility == View.VISIBLE) tile.showFrame(bitmap)
    }

    fun shutdown() {
        youtubeExecutor.shutdownNow()
        tiles.values.forEach { it.dispose() }
        tiles.clear()
    }

    private fun removeTile(key: String) {
        val tile = tiles.remove(key) ?: return
        tile.dispose()
        board.removeView(tile)
        if (focusedKey == key) setFocused(null)
    }

    private fun applyVisibility() {
        for ((key, tile) in tiles) {
            val visible = focusedKey == null || key == focusedKey
            tile.visibility = if (visible) View.VISIBLE else View.GONE
            // §39: a hidden tile the viewer explicitly wants to hear keeps playing its sound;
            // everything else hidden pauses (battery/§43 — it sounded only by the rule).
            if (active && (visible || sounds.isAudible(key))) tile.resume() else tile.pause()
        }
        // §43 (разрез 7): only what the budget still allows is worth frames off the wire.
        val classes = boardClasses()
        classSnapshot = classes
        visibleFrameKeys = classes
            .filterValues { TilePolicy.budget(it, load).subscribed }
            .keys
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** §41/§37 grid: one column when a second cell would be useless, else two. The focus
     *  (and a lone tile) always fills the board. Shared with [priorities] — the class of a
     *  tile and its layout must never disagree. */
    private fun columnsFor(width: Int, count: Int): Int = when {
        focusedKey != null || count <= 1 -> 1
        width < dp(MIN_CELL_DP) * 2 -> 1
        else -> 2
    }

    private fun cellWidthFor(width: Int, columns: Int, focused: Boolean): Int =
        if (focused || columns <= 1) width else (width - dp(GAP_DP) * (columns - 1)) / columns

    /**
     * §37 adaptive grid, computed from the board width:
     * - focus → one cell filling the whole board;
     * - a cell narrower than [MIN_CELL_DP] after halving → one column («1×2»);
     * - otherwise two columns («2×2» once rows fill).
     *
     * Cells stretch to the viewport while the rows still fit it and otherwise keep their
     * natural 16:9 height — the taller stack scrolls inside the board.
     */
    private inner class BoardLayout : ViewGroup(context) {

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val visible = tiles.values.filter { it.visibility != View.GONE }
            if (visible.isEmpty()) {
                setMeasuredDimension(width, 0)
                return
            }
            val columns = columnsFor(width, visible.size)
            val rows = ceil(visible.size / columns.toFloat()).toInt()
            val cellWidth = cellWidthFor(width, columns, focused = false)
            val naturalHeight = cellWidth * 9 / 16 + dp(CHROME_DP)
            val fit = if (viewportHeight > 0 && rows > 0) viewportHeight / rows else 0
            val cellHeight = when {
                focusedKey != null && viewportHeight > 0 -> viewportHeight
                fit >= naturalHeight -> fit
                else -> naturalHeight
            }
            for (tile in visible) {
                tile.measure(
                    MeasureSpec.makeMeasureSpec(cellWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(cellHeight, MeasureSpec.EXACTLY),
                )
            }
            val contentHeight = rows * cellHeight + dp(GAP_DP) * (rows - 1)
            setMeasuredDimension(width, contentHeight)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val visible = tiles.values.filter { it.visibility != View.GONE }
            if (visible.isEmpty()) return
            val columns = columnsFor(width, visible.size)
            val cellWidth = cellWidthFor(width, columns, focused = focusedKey != null)
            val cellHeight = if (focusedKey != null) height else visible.first().measuredHeight
            var index = 0
            var y = 0
            while (index < visible.size) {
                var x = 0
                for (column in 0 until columns) {
                    if (index >= visible.size) break
                    val tile = visible[index]
                    val h = if (focusedKey != null) height else cellHeight
                    tile.layout(x, y, x + cellWidth, y + h)
                    x += cellWidth + dp(GAP_DP)
                    index++
                }
                y += cellHeight + dp(GAP_DP)
            }
            // §41 (разрез 7): the cells just moved — their classes may have too.
            post { onPrioritiesChanged() }
        }
    }

    /**
     * One source as a card: header (source · owner), the surface (own ExoPlayer / arriving
     * frames / honest placeholder) and the sound row (§39: «Звук» · volume · «В фокус»).
     */
    private inner class TileTile(spec0: TileSpec) : LinearLayout(context) {
        var source: TileSpec = spec0
            private set

        private var disposed = false
        private var player: ExoPlayer? = null

        private val header = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(3), dp(4), 0)
        }

        private val surface = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }

        /** True while [syncSound] projects board state into the widgets: a projection is
         *  not the viewer's decision and must not be recorded as a manual choice. */
        private var syncingSound = false

        private val muteCheck = CheckBox(context).apply {
            text = "Звук"
            textSize = 12f
            // §38: the viewer's own state lives in the board — a recreated tile reads it back.
            isChecked = sounds.isAudible(spec0.key)
            setOnCheckedChangeListener { _, _ ->
                // Android fires this on PROGRAMMATIC set too — [syncingSound] tells the
                // projection apart from the viewer's own tap.
                if (!syncingSound) {
                    sounds.setAudible(source.key, isChecked)
                    pushSound()
                }
            }
        }

        private val volume = SeekBar(context).apply {
            max = 100
            progress = sounds.volume(spec0.key)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && !syncingSound) {
                        sounds.setVolume(source.key, progress)
                        pushSound()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

        private val focusButton = Button(context).apply {
            text = "В фокус"
            textSize = 12f
            isAllCaps = false
            setOnClickListener { onFocused(source.key) }
        }

        private var frameImage: ImageView? = null

        init {
            orientation = VERTICAL
            setBackgroundColor(Color.parseColor("#141821"))
            header.text = "${source.title} · ${source.owner}"
            addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(
                surface,
                LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    topMargin = dp(2)
                    bottomMargin = dp(2)
                },
            )
            addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), 0, dp(4), dp(2))
                addView(muteCheck, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
                addView(volume, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(focusButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            applySoundRowVisibility()
            buildSurface()
            // Tap the picture to focus; in focus a tap goes back to the grid; the «+N»
            // badge is not a source and swallows taps (desktop parity: no focus on "more").
            surface.setOnClickListener {
                if (source.key == "more") return@setOnClickListener
                if (focusedKey == source.key) onBackToGrid() else onFocused(source.key)
            }
        }

        fun updateSource(next: TileSpec) {
            val contentChanged = next.kind != source.kind || next.url != source.url
            source = next
            header.text = "${next.title} · ${next.owner}"
            if (contentChanged) buildSurface()
            applySoundRowVisibility()
        }

        /** §38: only a PLAYER tile has anything to sound — frames and placeholders keep
         *  their «В фокус» button alone rather than controls that would do nothing. */
        private fun applySoundRowVisibility() {
            val hasSound = source.kind == TileKind.PLAYER
            muteCheck.visibility = if (hasSound) View.VISIBLE else View.GONE
            volume.visibility = if (hasSound) View.VISIBLE else View.GONE
        }

        /** §38–§40: projects the board's sound (level + audible) onto the widgets and player. */
        fun syncSound() {
            val sound = sounds.soundOf(source.key)
            syncingSound = true
            try {
                if (muteCheck.isChecked != sound.audible) muteCheck.isChecked = sound.audible
                if (volume.progress != sound.volume) volume.progress = sound.volume
            } finally {
                syncingSound = false
            }
            pushSound()
        }

        private fun pushSound() {
            player?.volume = sounds.volume01(source.key)
        }

        /** Mirrors [applyVisibility]: run when on screen, or when the viewer wants to hear it. */
        private fun shouldBePlaying(): Boolean =
            active && (visibility == View.VISIBLE || sounds.isAudible(source.key))

        fun resume() {
            player?.playWhenReady = true
        }

        fun pause() {
            player?.playWhenReady = false
        }

        fun showFrame(bitmap: Bitmap) {
            val image = frameImage ?: return
            image.visibility = View.VISIBLE
            image.setImageBitmap(bitmap)
        }

        fun dispose() {
            disposed = true
            releasePlayer()
        }

        /** Rebuilds the surface for a changed kind/url — children swap, no reparenting out. */
        private fun buildSurface() {
            releasePlayer()
            surface.removeAllViews()
            frameImage = null
            when (source.kind) {
                TileKind.PLAYER -> attachPlayer(source)
                TileKind.FRAMES -> {
                    val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
                    frameImage = image
                    surface.addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                }
                TileKind.PLACEHOLDER -> {
                    val text = TextView(context).apply {
                        setTextColor(Color.parseColor("#8E8E93"))
                        textSize = 12f
                        gravity = Gravity.CENTER
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        text = source.placeholder ?: ""
                    }
                    surface.addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                }
            }
        }

        private fun releasePlayer() {
            player?.let { p ->
                runCatching { p.stop() }
                runCatching { p.release() }
            }
            player = null
        }

        /** Own ExoPlayer for a MEDIA tile; YouTube goes through the shared resolver first. */
        private fun attachPlayer(spec: TileSpec) {
            val url = spec.url ?: return
            if (PlaybackProviders.detect(url) == PlaybackProvider.YOUTUBE) {
                header.text = "YouTube: извлекаю поток…"
                youtubeExecutor.execute {
                    val resolved = runCatching { YouTubeStreamResolver.resolve(url) }.getOrNull()
                    val mediaUrl = resolved?.let { it.bestProgressive()?.url ?: it.hlsUrl }
                    post {
                        if (disposed) return@post
                        if (mediaUrl == null) {
                            header.text = resolved?.errorMessage ?: "YouTube: нет прямого потока"
                            return@post
                        }
                        header.text = "${source.title} · ${source.owner}"
                        startPlayer(mediaUrl, source.positionMs)
                    }
                }
                return
            }
            startPlayer(url, spec.positionMs)
        }

        private fun startPlayer(mediaUrl: String, positionMs: Long) {
            if (disposed) return
            val view = LayoutInflater.from(context).inflate(R.layout.tile_player, surface, false) as PlayerView
            val exo = ExoPlayer.Builder(context).build()
            exo.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    if (disposed) return
                    header.text = "Ошибка: ${error.errorCodeName}"
                }
            })
            exo.setMediaItem(MediaItem.fromUri(mediaUrl))
            if (positionMs > 0) exo.seekTo(positionMs)
            exo.prepare()
            exo.playWhenReady = true
            view.player = exo
            surface.removeAllViews()
            surface.addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            player = exo
            // §38: a late (YouTube-resolved) player joins the viewer's current sound state,
            // and a tile that must not run (hidden and unheard) stays paused.
            pushSound()
            if (!shouldBePlaying()) pause()
        }
    }

    private companion object {
        const val GAP_DP = 4

        /** Below this width a second cell would be useless — stack («1×2») instead. */
        const val MIN_CELL_DP = 150

        /** Header + sound row + paddings above/below the surface. */
        const val CHROME_DP = 56
    }
}
