package app.pupu.watch.desktop

import app.pupu.watch.client.SourceSoundBoard
import app.pupu.watch.client.TileClass
import app.pupu.watch.client.TileKind
import app.pupu.watch.client.TilePolicy
import app.pupu.watch.client.TileSpec
import app.pupu.watch.client.youtube.YouTubeStreamResolver
import app.pupu.watch.core.playback.PlaybackProvider
import app.pupu.watch.core.playback.PlaybackProviders
import javafx.embed.swing.JFXPanel
import javafx.scene.Scene
import javafx.scene.media.Media
import javafx.scene.media.MediaPlayer
import javafx.scene.media.MediaView
import javafx.scene.layout.StackPane
import javafx.util.Duration
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.Image
import java.awt.LayoutManager
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.swing.BorderFactory
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.min

/**
 * §124 разрез 4: the desktop tile board — a 3×3 grid of the room's sources (the main playback
 * plus every multi-view stream), each tile with its own sound controls (mute · volume · «в
 * фокус» · status) and a FOCUS layout that shows one tile full size.
 *
 * Nothing is ever reparented: JavaFX/CEF heavyweight peers die on a move (see the cinema note
 * in PlaybackPanel), so the board only flips tile VISIBILITY and lays out via its own
 * manager (stock GridLayout reserves cells for hidden components — verified — hence the
 * custom one). Sound (§38–§40, slice 6) lives ONE step away from the tiles, in
 * [SourceSoundBoard]: the tile widgets are projections of it, so a tile that comes back
 * from a re-render keeps its viewer's level and choice, focus raises only the focus (§39)
 * and never overturns a manual choice, and a hidden tile the viewer wants to HEAR keeps
 * playing.
 */
internal class TileBoard(
    private val onFocused: (key: String) -> Unit,
    private val onBackToGrid: () -> Unit,
    private val onPrioritiesChanged: () -> Unit = {},
) : JPanel(BorderLayout()) {

    private val grid = JPanel(TileGridLayout()).apply { background = Ui.videoBg }
    private val tiles = LinkedHashMap<String, SourceTile>()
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

    /** Class snapshot for [shouldRenderFrame] — written on the EDT, read off it: iterating
     *  [tiles] from a frame thread would race a re-render (CME). */
    @Volatile
    private var classSnapshot: Map<String, TileClass> = emptyMap()

    /**
     * Streams whose tiles are ON SCREEN right now — the panel (and the owner's capture
     * tick, on ANOTHER thread) watches exactly those. Volatile snapshot, updated on the EDT:
     * live iteration over [tiles] from the capture thread would race render().
     */
    @Volatile
    private var visibleFrameKeys: Set<String> = emptySet()

    val renderedKeys: Set<String> get() = visibleFrameKeys

    private val youtubeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-tile-youtube").apply { isDaemon = true }
    }

    init {
        background = Ui.videoBg
        add(grid, BorderLayout.CENTER)
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                // §41 (разрез 7): a resize can change a tile's class — re-tell the owner.
                // Deferred: sending inside a layout pass would re-enter the toolkit.
                SwingUtilities.invokeLater { onPrioritiesChanged() }
            }
        })
    }

    /** Creates/destroys tiles to match [sources]; surviving tiles keep their player. */
    fun render(sources: List<TileSpec>) {
        val wanted = sources.map { it.key }
        for (key in tiles.keys.filter { it !in wanted }) removeTile(key)
        for (source in sources) {
            val existing = tiles[source.key]
            if (existing == null) {
                val tile = SourceTile(source)
                tiles[source.key] = tile
                grid.add(tile)
            } else {
                existing.updateSource(source)
            }
        }
        // §38: a stream that left the room takes its viewer-local sound with it.
        sounds.prune(wanted.toSet())
        applyVisibility()
        grid.revalidate()
        grid.repaint()
    }

    /** Grid mode (null) or one tile full size — hidden tiles pause, except a tile the
     *  viewer is deliberately hearing (§39 manual override keeps its sound alive). */
    fun setFocused(key: String?) {
        focusedKey = key
        // Focus decides sound BEFORE visibility: an audible hidden tile must keep playing.
        sounds.focus(key)
        tiles.values.forEach { it.syncSound() }
        applyVisibility()
        grid.revalidate()
        grid.repaint()
        // §41: focus is a class change — the owner must retune this stream.
        onPrioritiesChanged()
    }

    /**
     * §41/§43 (разрез 7): the class of every visible FRAME tile — the wire domain. Geometry
     * comes from [cellSize] (the layout's own math), the cap from [TilePolicy.activeCap]
     * under this viewer's [load]; a lone PLAYER tile does not make a frame fill the board,
     * so [TilePolicy.assignClasses] counts every visible cell.
     */
    private fun boardClasses(): Map<String, TileClass> {
        val allVisible = tiles.values.filter { it.isVisible }
        if (allVisible.isEmpty()) return emptyMap()
        val frames = allVisible.filter { it.source.kind == TileKind.FRAMES }
        if (frames.isEmpty()) return emptyMap()
        val boardArea = grid.width.toLong() * grid.height.toLong()
        val (cellWidth, cellHeight) = cellSize(allVisible.size)
        val cellArea = cellWidth.toLong() * cellHeight.toLong()
        return TilePolicy.assignClasses(
            focusedKey = focusedKey,
            orderedVisible = frames.map { it.source.key },
            cellAreaOf = { cellArea },
            boardArea = boardArea,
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

    /** The cell [TileGridLayout] gives [visibleCount] tiles — mirrors its formulas. */
    private fun cellSize(visibleCount: Int): Pair<Int, Int> {
        val width = grid.width
        val height = grid.height
        if (visibleCount <= 1) return width to height
        val rows = (visibleCount + 2) / 3 // columns are always 3 in the grid layout
        return ((width - GAP * 2) / 3) to ((height - GAP * (rows - 1)) / rows)
    }

    /** One decoded stream frame for its tile; unknown or hidden sources drop it. */
    fun frame(sourceId: String, image: BufferedImage) {
        val tile = tiles[sourceId] ?: return
        if (tile.isVisible) tile.showFrame(image)
    }

    fun shutdown() {
        youtubeExecutor.shutdownNow()
        tiles.values.forEach { it.dispose() }
        tiles.clear()
    }

    private fun removeTile(key: String) {
        val tile = tiles.remove(key) ?: return
        tile.dispose()
        grid.remove(tile)
        if (focusedKey == key) setFocused(null)
    }

    private fun applyVisibility() {
        for ((key, tile) in tiles) {
            tile.isVisible = focusedKey == null || key == focusedKey
            // §39: a hidden tile the viewer explicitly wants to hear keeps playing its sound;
            // everything else hidden pauses (it only sounded by the focus rule, if at all).
            if (tile.isVisible || sounds.isAudible(key)) tile.resume() else tile.pause()
        }
        // §43 (разрез 7): only what the budget still allows is worth frames off the wire —
        // an over-cap (LAZY) tile at extreme load shows its frozen preview instead.
        val classes = boardClasses()
        classSnapshot = classes
        visibleFrameKeys = classes
            .filterValues { TilePolicy.budget(it, load).subscribed }
            .keys
    }

    /**
     * One visible tile fills the board (focus, or a lone source); several lay out as a 3×3
     * grid with gaps. Stock GridLayout cannot do this — it reserves cells for hidden
     * components (measured: a hidden tile leaves a hole and squeezes the visible one).
     */
    private inner class TileGridLayout : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component?) = Unit
        override fun removeLayoutComponent(comp: Component?) = Unit

        override fun preferredLayoutSize(parent: Container): Dimension {
            val visible = tiles.values.filter { it.isVisible }
            var tileWidth = 240
            var tileHeight = 160
            for (tile in visible) {
                val preferred = tile.preferredSize
                if (preferred.width > tileWidth) tileWidth = preferred.width
                if (preferred.height > tileHeight) tileHeight = preferred.height
            }
            return if (visible.size <= 1) {
                Dimension(tileWidth, tileHeight)
            } else {
                Dimension(tileWidth * 3 + GAP * 2, tileHeight * 3 + GAP * 2)
            }
        }

        override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

        override fun layoutContainer(parent: Container) {
            val visible = tiles.values.filter { it.isVisible }
            if (visible.isEmpty()) return
            val width = parent.width
            val height = parent.height
            if (visible.size == 1) {
                visible[0].setBounds(0, 0, width, height)
                return
            }
            val columns = 3
            val rows = (visible.size + columns - 1) / columns
            val cellWidth = (width - GAP * (columns - 1)) / columns
            val cellHeight = (height - GAP * (rows - 1)) / rows
            visible.forEachIndexed { index, tile ->
                val column = index % columns
                val row = index / columns
                tile.setBounds(
                    column * (cellWidth + GAP),
                    row * (cellHeight + GAP),
                    cellWidth,
                    cellHeight,
                )
            }
        }
    }

    /**
     * One source as a card: surface (player / frames / placeholder), a header with the
     * source's status and the sound row (mute · volume · «в фокус»). Click on the picture
     * focuses (double-click returns to the grid — a300 ms click timer tells them apart).
     */
    private inner class SourceTile(source0: TileSpec) : JPanel(BorderLayout(0, 4)) {
        var source: TileSpec = source0
            private set

        private var pendingFocus: String? = null
        private val surface = object : JPanel(BorderLayout()) {
            init {
                background = Ui.videoBg
                addMouseListener(object : MouseAdapter() {
                    private val clickTimer = Timer(300) {
                        pendingFocus?.let { onFocused(it) }
                        pendingFocus = null
                    }.apply { isRepeats = false }

                    override fun mouseClicked(e: MouseEvent) {
                        if (e.clickCount >= 2) {
                            clickTimer.stop()
                            pendingFocus = null
                            onBackToGrid()
                        } else {
                            pendingFocus = source.key
                            clickTimer.restart()
                        }
                    }
                })
            }
        }

        private val statusLabel = JLabel().apply {
            foreground = Ui.onVideo
            font = font.deriveFont(Font.PLAIN, 11f)
        }

        /** True while [syncSound] projects board state into the widgets: a projection is
         *  not the viewer's decision and must not be recorded as a manual choice. */
        private var syncingSound = false

        private val muteCheck = JCheckBox("Звук").apply {
            // §38: the viewer's own state lives in the board — a recreated tile reads it back.
            isSelected = sounds.isAudible(source0.key)
            addActionListener {
                if (!syncingSound) {
                    // «isSelected» is the apply-receiver — naming `muteCheck` here would
                    // make the type checker recurse into the property being initialised.
                    sounds.setAudible(source.key, isSelected)
                    pushSound()
                }
            }
        }
        private val volume = JSlider(0, 100, sounds.volume(source0.key)).apply {
            addChangeListener {
                if (!syncingSound) {
                    sounds.setVolume(source.key, value)
                    pushSound()
                }
            }
        }
        private val focusButton = JButton("В фокус").apply {
            addActionListener { onFocused(source.key) }
        }

        private var fxPanel: JFXPanel? = null
        private var player: MediaPlayer? = null
        private var frameLabel: JLabel? = null
        private var disposed = false

        init {
            background = Ui.videoBg
            border = BorderFactory.createLineBorder(java.awt.Color(74, 158, 255))
            updateHeader(source0)
            when (source0.kind) {
                TileKind.PLAYER -> attachPlayer(source0.url ?: "")
                TileKind.FRAMES -> {
                    val label = JLabel().apply {
                        horizontalAlignment = JLabel.CENTER
                        foreground = Ui.onVideo
                    }
                    frameLabel = label
                    surface.add(label, BorderLayout.CENTER)
                }
                TileKind.PLACEHOLDER -> {
                    surface.add(JLabel(source0.placeholder ?: "").apply {
                        foreground = Ui.onVideo
                        horizontalAlignment = JLabel.CENTER
                    }, BorderLayout.CENTER)
                }
            }
            add(surface, BorderLayout.CENTER)
            add(statusLabel, BorderLayout.NORTH)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                background = Ui.videoBg
                add(muteCheck)
                add(volume)
                add(focusButton)
            }, BorderLayout.SOUTH)
            applySoundRowVisibility()
        }

        fun updateSource(next: TileSpec) {
            source = next
            statusLabel.text = "${next.title} · ${next.owner}"
            applySoundRowVisibility()
        }

        private fun updateHeader(tileSource: TileSpec) {
            statusLabel.text = "${tileSource.title} · ${tileSource.owner}"
        }

        /** §38: only a PLAYER tile has anything to sound — frames and placeholders show
         *  their «в фокус» button alone rather than controls that would do nothing. */
        private fun applySoundRowVisibility() {
            val hasSound = source.kind == TileKind.PLAYER
            muteCheck.isVisible = hasSound
            volume.isVisible = hasSound
        }

        /** §38–§40: projects the board's sound (level + audible) onto the widgets and player. */
        fun syncSound() {
            val sound = sounds.soundOf(source.key)
            syncingSound = true
            try {
                if (muteCheck.isSelected != sound.audible) muteCheck.isSelected = sound.audible
                if (volume.value != sound.volume) volume.value = sound.volume
            } finally {
                syncingSound = false
            }
            pushSound()
        }

        private fun pushSound() {
            player?.let {
                it.isMute = !sounds.isAudible(source.key)
                it.volume = sounds.volume(source.key) / 100.0
            }
        }

        /** Mirrors [applyVisibility]: run when on screen, or when the viewer wants to hear it. */
        private fun shouldBePlaying(): Boolean = isVisible || sounds.isAudible(source.key)

        fun resume() {
            if (source.kind == TileKind.PLAYER && !disposed) player?.play()
        }

        fun pause() {
            player?.pause()
        }

        fun showFrame(image: BufferedImage) {
            val label = frameLabel ?: return
            val w = surface.width.takeIf { it > 8 } ?: image.width
            val h = surface.height.takeIf { it > 8 } ?: image.height
            label.icon = ImageIcon(fit(image, w, h))
        }

        fun dispose() {
            disposed = true
            player?.let { p ->
                runCatching { p.stop() }
                runCatching { p.dispose() }
            }
            player = null
            fxPanel = null
            frameLabel = null
        }

        /** Own JavaFX player for a MEDIA tile; YouTube goes through the resolver first. */
        private fun attachPlayer(url: String) {
            if (PlaybackProviders.detect(url) == PlaybackProvider.YOUTUBE) {
                statusLabel.text = "YouTube: извлекаю поток…"
                youtubeExecutor.execute {
                    val resolved = runCatching { YouTubeStreamResolver.resolve(url) }.getOrNull()
                    val mediaUrl = resolved?.bestProgressive()?.url
                    SwingUtilities.invokeLater {
                        if (disposed) return@invokeLater
                        if (mediaUrl == null) {
                            statusLabel.text = resolved?.errorMessage ?: "YouTube: нет прямого потока"
                            return@invokeLater
                        }
                        statusLabel.text = "${source.title} · ${source.owner}"
                        startPlayer(mediaUrl)
                    }
                }
                return
            }
            startPlayer(url)
        }

        private fun startPlayer(mediaUrl: String) {
            if (disposed) return
            try {
                val view = MediaView().apply { isPreserveRatio = true }
                val root = StackPane(view).apply { style = "-fx-background-color: black;" }
                val panel = JFXPanel().apply { scene = Scene(root) }
                val media = MediaPlayer(Media(mediaUrl))
                media.setOnError {
                    statusLabel.text = "Ошибка: ${media.error?.message ?: "не удалось воспроизвести"}"
                }
                media.setOnReady {
                    if (source.positionMs > 0) media.seek(Duration.millis(source.positionMs.toDouble()))
                    // §39: an on-screen tile starts, a hidden one only if the viewer hears it.
                    if (shouldBePlaying()) media.play() else media.pause()
                }
                view.mediaPlayer = media
                surface.removeAll()
                surface.add(panel, BorderLayout.CENTER)
                surface.revalidate()
                surface.repaint()
                fxPanel = panel
                player = media
                // §38: a late (YouTube-resolved) player joins the viewer's current sound
                // state — focus may have moved while the stream was being extracted.
                pushSound()
            } catch (t: Throwable) {
                statusLabel.text = "Ошибка: ${t.message ?: "не удалось открыть источник"}"
            }
        }
    }

    private companion object {
        const val GAP = 6

        /** Letterboxed draw of a frame into the tile — same idea as the panel's fitImage. */
        fun fit(image: BufferedImage, maxW: Int, maxH: Int): Image {
            val scale = min(maxW.toDouble() / image.width, maxH.toDouble() / image.height)
                .coerceAtMost(1.0)
            val w = (image.width * scale).toInt().coerceAtLeast(1)
            val h = (image.height * scale).toInt().coerceAtLeast(1)
            val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = out.createGraphics()
            try {
                g.drawImage(image, 0, 0, w, h, null)
            } finally {
                g.dispose()
            }
            return out
        }
    }
}
