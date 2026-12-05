package app.pupu.watch.desktop

import app.pupu.watch.client.ActiveTransport
import app.pupu.watch.client.ClientUiState
import app.pupu.watch.client.LoadMeter
import app.pupu.watch.client.PlayerPreferences
import app.pupu.watch.client.Reactions
import app.pupu.watch.client.RoomClientController
import app.pupu.watch.client.P2pPageSink
import app.pupu.watch.client.TileSpec
import app.pupu.watch.client.buildTileSpecs
import app.pupu.watch.client.streamRenderFor
import app.pupu.watch.client.youtube.YouTubeStreamResolver
import app.pupu.watch.client.youtube.YouTubeSubtitleTrack
import app.pupu.watch.core.playback.AudioMixer
import app.pupu.watch.core.playback.AudioStreamSpec
import app.pupu.watch.core.playback.FileMediaSource
import app.pupu.watch.core.playback.PlaybackProvider
import app.pupu.watch.core.playback.PlaybackProviders
import app.pupu.watch.core.playback.PlaybackQueueItem
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.playback.PlaybackSuggestion
import app.pupu.watch.core.playback.SubtitleAppearance
import app.pupu.watch.core.playback.SubtitleTrack
import app.pupu.watch.core.playback.Subtitles
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.ScreenShareInfo
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.source.SourceType
import javafx.animation.FadeTransition
import javafx.animation.TranslateTransition
import javafx.application.Platform
import javafx.embed.swing.JFXPanel
import javafx.scene.Scene
import javafx.scene.media.Media
import javafx.scene.media.MediaPlayer
import javafx.scene.media.MediaView
import javafx.scene.layout.Pane
import javafx.scene.layout.StackPane
import javafx.scene.text.Text
import javafx.util.Duration
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.BoxLayout
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JLayeredPane
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.JPanel
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.JTextField
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.SpinnerNumberModel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.border.EmptyBorder
import javax.swing.filechooser.FileNameExtensionFilter
import javax.swing.text.JTextComponent
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Window-level cinema («кино») mode. The window hides everything around the video card
 * (nav, status, room chrome) instead of moving the card itself: the card owns native peers
 * (JavaFX JFXPanel, CEF browser window) and reparenting them destroys those surfaces.
 */
internal interface CinemaHost {
    fun setCinemaMode(on: Boolean)
}

/** Room-sync suppression window after a local user action (pause/play/seek), in milliseconds. */
private const val SYNC_GUARD_MS = 2_000L

/** [SubtitleTrack.id] prefix for tracks downloaded from the video's own service (§69). */
private const val SOURCE_TRACK_PREFIX = "source::"

/** Height of the transport strip under the video (play/seek/speed/quality/sound/cinema). */
private const val TRANSPORT_HEIGHT = 48

internal class PlaybackPanel(
    private val controller: RoomClientController,
    /** Opens the room's «Общие права» dialog — the fix offered when SCREEN_SHARE is off. */
    private val onOpenRights: () -> Unit = {},
) : JPanel(BorderLayout()) {
    private val mediaView = MediaView().apply { isPreserveRatio = true }
    /**
     * §126 (разрез 3): reactions rise INSIDE the FX scene — a Swing overlay over the native
     *  video peer would never paint (the old overlay bug). Mouse-transparent; added lazily
     *  above the MediaView on the first reaction.
     */
    private val fxReactionLayer = Pane().apply { isMouseTransparent = true }

    private val fxRoot = StackPane().apply {
        style = "-fx-background-color: black;"
        children.add(mediaView)
    }
    private val fxPanel = JFXPanel().apply {
        preferredSize = Dimension(880, 495)
        scene = Scene(fxRoot)
    }
    private var mediaPlayer: MediaPlayer? = null
    private var loadedUrl: String? = null
    /**
     * Разность локальных и серверных часов. Считается ровно один раз — в момент прихода нового
     * состояния воспроизведения, а не на каждом рендере: пересчёт на рендере добавлял к разности
     * возраст снимка, экстраполяция замирала на позиции снимка, и любое обновление UI (например,
     * отправка сообщения в чат) уводило видео назад к этой застывшей позиции.
     */
    private var serverOffsetMs: Long = 0L
    private var serverOffsetState: PlaybackState? = null

    private val browserStatusLabel = JLabel("Запуск браузера…").apply {
        horizontalAlignment = JLabel.CENTER
        font = font.deriveFont(Font.PLAIN, 13f)
        foreground = Ui.onVideo
    }
    private val browserEngine = JcefVideoEngine(
        onStatus = { status -> SwingUtilities.invokeLater { browserStatusLabel.text = status } },
        onP2p = { json -> controller.onP2pPageMessage(json) },
    )
    /** §62: masks passwords/payment inputs in outgoing frames; shown only while we own a site. */
    private val maskInputsCheck = JCheckBox("Маскировать ввод").apply {
        isSelected = controller.playerPreferences().pageMaskInputs
        toolTipText = "Закрашивать пароли и платёжные поля в кадрах, которые видят зрители (§62)"
        isVisible = false
    }

    /** §126 (разрез 3): quick reactions — the «быстрые эмодзи» panel of UI-SCREENS 2.21. */
    private val reactionButton = JButton("😀").apply {
        toolTipText = "§126: быстрые реакции поверх просмотра"
        addActionListener {
            val popup = javax.swing.JPopupMenu()
            Reactions.QUICK.forEach { emoji ->
                popup.add(javax.swing.JMenuItem(emoji).apply {
                    addActionListener { controller.sendReaction(emoji) }
                })
            }
            popup.show(this, 0, -popup.preferredSize.height)
        }
    }

    /** §77 (разрез 5): local reaction settings — включение · плотность · размер ·
     *  прозрачность · скорость; applied live (showReaction re-reads the prefs per call). */
    private val reactionsCheck = JCheckBox("Реакции").apply {
        isSelected = controller.playerPreferences().reactionsEnabled
        toolTipText = "§77: показывать летящие эмодзи поверх просмотра (локальная настройка)"
        addActionListener { updatePlayerPrefs { it.copy(reactionsEnabled = isSelected) } }
    }

    private fun reactionsSlider(
        label: String, min: Int, max: Int,
        getter: (PlayerPreferences) -> Int,
        setter: (PlayerPreferences, Int) -> PlayerPreferences,
        tip: String,
    ) = JPanel(BorderLayout(4, 0)).apply {
        add(JLabel(label), BorderLayout.WEST)
        val slider = JSlider(min, max, getter(controller.playerPreferences()))
        slider.toolTipText = tip
        slider.addChangeListener {
            if (!slider.valueIsAdjusting) updatePlayerPrefs { setter(it, slider.value) }
        }
        add(slider, BorderLayout.CENTER)
    }

    private val reactionsSettingsRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
        add(reactionsCheck)
        add(reactionsSlider("Размер", 24, 72,
            { it.reactionsSize }, { p, v -> p.copy(reactionsSize = v) }, "§77: размер эмодзи"))
        add(reactionsSlider("Прозрачность", 30, 100,
            { it.reactionsOpacity }, { p, v -> p.copy(reactionsOpacity = v) }, "§77: прозрачность летящих эмодзи"))
        add(reactionsSlider("Плотность", 2, 20,
            { it.reactionsDensity }, { p, v -> p.copy(reactionsDensity = v) }, "§77: сколько реакций одновременно"))
        add(reactionsSlider("Скорость", 1, 5,
            { it.reactionsSpeed }, { p, v -> p.copy(reactionsSpeed = v) }, "§77: скорость подъёма (1 — медленно, 5 — быстро)"))
    }

    // --- screen share (§123, plan slice 2) --------------------------------------------
    /** The sharer's capture loop; it starts only once the room confirms our share. */
    private val screenSharer = ScreenSharer(controller) { message ->
        // Sticky: renderShareState rewrites the label on every push and must not erase it.
        SwingUtilities.invokeLater { if (!shutdownDone) captureProblem = message }
    }

    /** Surface the user picked, applied when the snapshot shows us as the sharer. */
    @Volatile private var pendingShareSurface: ShareSurface? = null
    /** The live red dashed marker of a shared region (§123): drag it to move the capture. */
    private var regionOverlay: RegionOverlay? = null
    private var captureProblem: String? = null
    private var stoppingShare = false
    private var shareRowShown = false

    private lateinit var shareRow: JPanel
    /** §124 разрез 4б: wraps the engine's capture dock; visible exactly while we pump a PAGE stream. */
    private lateinit var streamDockRow: JPanel
    private val shareStatusLabel = JLabel(" ", JLabel.LEFT).apply {
        foreground = Ui.onVideo
        font = font.deriveFont(Font.PLAIN, 13f)
    }
    private val shareScreenButton = JButton("Экран")
    private val shareRegionButton = JButton("Область")
    private val shareAppButton = JButton("Приложение")
    private val shareStopButton = JButton("Стоп показа").apply { isVisible = false }

    // §66 (plan slice6а): microphone in, shared voice out. The checkbox is the intent;
    // capture only runs while the room confirms we are the speaker.
    private lateinit var soundRow: JPanel
    private val micCheck = JCheckBox("Микрофон")
    private val systemCheck = JCheckBox("Системный звук")
    private val appCheck = JCheckBox("Звук приложения")

    /** §66/§63: Windows exposes no per-application render capture — the hint survives in
     *  the status line until a real state replaces it. */
    private var appAudioRefused = false
    private val audioStatusLabel = JLabel(" ", JLabel.LEFT).apply {
        foreground = Ui.onVideo
        font = font.deriveFont(Font.PLAIN, 13f)
    }
    // §66 (plan slice 6а): microphone and system sound feed one mixer; the sender thread
    // takes a mixed frame whenever the gate allows — the sources never encode or pace.
    // The checkboxes are the intent; capture only runs while the room confirms we speak.
    @Volatile private var micWanted = false
    @Volatile private var systemWanted = false
    private var soundRowShown = false
    private val voiceOutput = VoiceOutput()
    private val audioMixer = AudioMixer().apply {
        addSource(AudioMixer.SOURCE_MIC)
        addSource(AudioMixer.SOURCE_SYSTEM)
        addSource(AudioMixer.SOURCE_APP)
    }
    private val micCapture = MicCapture(audioMixer) { message ->
        SwingUtilities.invokeLater { if (!shutdownDone) audioStatusLabel.text = message }
    }
    private val loopback = WasapiLoopback(
        onFrame = { frame -> audioMixer.submit(AudioMixer.SOURCE_SYSTEM, frame) },
        onStatus = { message ->
            SwingUtilities.invokeLater { if (!shutdownDone) audioStatusLabel.text = message }
        },
    )
    @Volatile private var voiceSending = false
    private var voiceSenderThread: Thread? = null
    private val mixFrame = ShortArray(AudioStreamSpec.FRAME_SAMPLES)

    init {
        // The page stays a dumb pipe: the controller owns the channel, the engine only carries
        // the JSON in both directions.
        controller.p2pPageSink = object : P2pPageSink {
            override fun signal(type: String, payloadJson: String) = browserEngine.p2pSignal(type, payloadJson)
            override fun put(off: Long, b64: String, peer: String?) = browserEngine.p2pPut(off, b64, peer)
            override fun want(off: Long, len: Int) = browserEngine.p2pWant(off, len)
            override fun connect(toInstallationId: String, fileId: String, channel: String) =
                browserEngine.p2pConnect(toInstallationId, fileId, channel)

            override fun closeChannel(channel: String) = browserEngine.p2pClose(channel)
            override fun frame(messageB64: String, channel: String) = browserEngine.p2pFrame(messageB64, channel)
            override fun pageSend(json: String, channel: String) = browserEngine.p2pPageSend(json, channel)
            override fun pageMode(on: Boolean, channel: String) = browserEngine.p2pPageMode(on, channel)
        }
        // §122 (plan slice 3): the capture loop asks the controller whether a frame is due and
        // pushes the JPEG straight back; size and navigation keep page_meta/page_state honest.
        browserEngine.captureDue = { controller.pageFrameDue() }
        browserEngine.onPageFrame = { jpeg -> controller.pageFrameReady(jpeg) }
        browserEngine.onCaptureSize = { w, h -> controller.configurePageStream(w, h, controller.pageStreamFps()) }
        // §124 разрез 4б: the owner's per-stream capture feeds the multi-pump (разрез 3).
        // With viewers the pump's own gate decides; without them the visible self-tile keeps
        // the capture alive (the same «самому видно» deal as the screen preview).
        browserEngine.streamCaptureDue = { sourceId ->
            if (controller.streamActive(sourceId)) {
                controller.streamFrameDue(sourceId)
            } else {
                sourceId in tileBoard.renderedKeys
            }
        }
        browserEngine.onStreamFrame = { sourceId, jpeg ->
            controller.streamFrameReady(sourceId, jpeg)
            // §43 (разрез 7): decide BEFORE the expensive decode — a lazy or frozen tile
            // must not burn the CPU its viewer is trying to save.
            if (tileBoard.shouldRenderFrame(sourceId)) {
                val startedAt = System.nanoTime()
                val image = runCatching { ImageIO.read(ByteArrayInputStream(jpeg)) }.getOrNull()
                noteFrameWork((System.nanoTime() - startedAt) / 1_000_000)
                // Our own streams are captured here, so this IS the self-view: draw it too.
                if (image != null) {
                    SwingUtilities.invokeLater {
                        if (!shutdownDone) tileBoard.frame(sourceId, image)
                    }
                }
            }
        }
        browserEngine.onStreamCaptureSize = { sourceId, w, h ->
            controller.configureStream(sourceId, w, h, controller.streamFps(sourceId))
        }
        // §42 (разрез 7): the owner's class + load scale the snapshot down before the encode.
        browserEngine.streamScale = { sourceId -> controller.streamScale(sourceId) }
        // §43: the encode half of this device's frame work feeds the same load level.
        browserEngine.onCaptureWork = { workMs -> noteFrameWork(workMs) }
        // §126 (разрез 3): whatever owns the video draws the reaction (see showReaction).
        controller.onReaction = { _, emoji ->
            SwingUtilities.invokeLater { if (!shutdownDone) showReaction(emoji) }
        }
        browserEngine.onSiteState = { url ->
            controller.publishPageState(url)
            SwingUtilities.invokeLater { if (!shutdownDone) siteStatusLabel.text = url }
        }
        browserEngine.captureIntervalMs = { controller.pageStreamIntervalMs() }
        // §62: the owner decides whether sensitive inputs are masked (persisted, on by default).
        browserEngine.maskInputs = maskInputsCheck.isSelected
        maskInputsCheck.addActionListener {
            val on = maskInputsCheck.isSelected
            controller.updatePlayerPreferences { it.copy(pageMaskInputs = on) }
            browserEngine.maskInputs = on
        }
        // §122 (plan slice 4): the viewer draws what arrives — decode off the EDT, only the
        // icon swap happens on it.
        controller.onPageFrame = { jpeg ->
            val image = runCatching { ImageIO.read(ByteArrayInputStream(jpeg)) }.getOrNull()
            if (image != null) {
                SwingUtilities.invokeLater { if (!shutdownDone) renderPageFrame(image) }
            }
        }
        // §123 (plan slice 2): the viewer draws the sharer's frames the same way.
        controller.onScreenFrame = { jpeg ->
            val image = runCatching { ImageIO.read(ByteArrayInputStream(jpeg)) }.getOrNull()
            if (image != null) {
                SwingUtilities.invokeLater { if (!shutdownDone) renderScreenFrame(image) }
            }
        }
        // §123 preview: the sharer draws their own frames — with no viewer attached the
        // pump sends nothing, so this local copy is the only live picture of the share.
        // It feeds BOTH surfaces: the row thumbnail and (while it is showing) the big
        // SCREEN card — the Discord-style «самому же её видно».
        controller.onScreenPreview = { jpeg ->
            val image = runCatching { ImageIO.read(ByteArrayInputStream(jpeg)) }.getOrNull()
            if (image != null) {
                SwingUtilities.invokeLater {
                    if (shutdownDone) return@invokeLater
                    renderSharePreview(image)
                    renderScreenFrame(image)
                }
            }
        }
        // §124 (разрез 4): reassembled frames of the PAGE streams this device renders —
        // decoded off the EDT, drawn by the matching tile.
        controller.onStreamFrame = { sourceId, jpeg ->
            val image = runCatching { ImageIO.read(ByteArrayInputStream(jpeg)) }.getOrNull()
            if (image != null) {
                SwingUtilities.invokeLater {
                    if (!shutdownDone) tileBoard.frame(sourceId, image)
                }
            }
        }
        // §66 (slice6а): decoded shared voice straight to the sound line; the line's own
        // buffer paces the writes, so the pull chain never carries a clock.
        controller.onAudioPcm = { pcm -> voiceOutput.write(pcm) }
    }
    private val videoCards = CardLayout()
    /** Viewer of a foreign page: the received frames are drawn here (§122, plan slice 4). */
    private val pageFrameView = JLabel().apply {
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
    }
    /** Status strip of the viewer's frame card: waiting text, then the owner's live URL. */
    private val pageStatusLabel = JLabel("Ожидание кадров страницы владельца…", JLabel.CENTER).apply {
        foreground = Ui.onVideo
        font = font.deriveFont(Font.PLAIN, 13f)
    }
    /** Address strip of the owner's site card — the live URL reported by the site browser. */
    private val siteStatusLabel = JLabel(" ", JLabel.LEFT).apply {
        foreground = Ui.onVideo
        font = font.deriveFont(Font.PLAIN, 13f)
        border = EmptyBorder(4, 8, 4, 8)
    }
    /** Viewer's screen-share card (§123): the sharer's frames are drawn here. */
    private val screenFrameView = JLabel().apply {
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
    }
    /** Who is sharing and what — under the frames, or the honest LAN reason. */
    private val screenStatusLabel = JLabel(" ", JLabel.CENTER).apply {
        foreground = Ui.onVideo
        font = font.deriveFont(Font.PLAIN, 13f)
    }
    /** Sharer's own preview (§123, Discord-style): the JPEG that goes out to the viewers. */
    private val sharePreviewView = JLabel().apply {
        horizontalAlignment = SwingConstants.CENTER
        verticalAlignment = SwingConstants.CENTER
        preferredSize = Dimension(176, 99)
        minimumSize = Dimension(176, 99)
        background = Ui.videoBg
        isOpaque = true
        border = BorderFactory.createLineBorder(Color(74, 158, 255))
        isVisible = false
    }
    private var currentCard = "EMPTY"
    private var cardBeforeScreen: String? = null
    // §124 разрез 4: the tile board (Фокус/Плитка). Tiles are never moved between
    // containers — JavaFX peers die on reparenting (see the cinema note) — the board only
    // hides tiles and swaps its own layout.
    private val tileBoard = TileBoard(
        onFocused = { key -> focusTileSource(key) },
        onBackToGrid = { showTileMode() },
        // §41/§43: focus, resize or a load change — the watch set and the owner follow.
        onPrioritiesChanged = { pushRenderedStreams() },
    )
    private var cardBeforeTiles: String? = null
    private var focusedStreamKey: String? = null
    private var cardPausedForTiles = false
    private var cardWasPlayingBeforeTiles = false
    private val videoContainer = JPanel(videoCards).apply {
        preferredSize = Dimension(880, 495)
        // BoxLayout does not stretch children beyond preferredSize unless maximumSize allows it;
        // a large max lets the video card fill the window height/width as it grows.
        maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        minimumSize = Dimension(320, 180)
        // Unset, this panel inherits the light L&F colour and shows as a white frame around the
        // letterboxed video (most visible in «кино» mode).
        background = Ui.videoBg
        val emptyCard = JPanel(GridBagLayout()).apply {
            background = Ui.videoBg
            val hint = JLabel("Ссылка не задана — вставьте URL и нажмите «Играть»").apply {
                foreground = Ui.onVideo
                font = font.deriveFont(Font.PLAIN, 16f)
            }
            add(hint)
        }
        val browserCard = JPanel(BorderLayout()).apply {
            background = Ui.videoBg
            add(browserEngine.container, BorderLayout.CENTER)
            add(browserStatusLabel, BorderLayout.SOUTH)
        }
        // §122: the owner's site lives in its own browser so the player page (and with it the
        // direct channel) survives; the viewer's card draws the frames arriving over that channel.
        val siteCard = JPanel(BorderLayout()).apply {
            background = Ui.videoBg
            add(browserEngine.siteContainer, BorderLayout.CENTER)
            add(siteStatusLabel, BorderLayout.SOUTH)
        }
        val pageCard = JPanel(BorderLayout()).apply {
            background = Ui.videoBg
            add(pageFrameView, BorderLayout.CENTER)
            add(pageStatusLabel, BorderLayout.SOUTH)
        }
        val screenCard = JPanel(BorderLayout()).apply {
            background = Ui.videoBg
            add(screenFrameView, BorderLayout.CENTER)
            add(screenStatusLabel, BorderLayout.SOUTH)
        }
        add(fxPanel, "FX")
        add(browserCard, "BROWSER")
        add(siteCard, "SITE")
        add(pageCard, "PAGE")
        add(screenCard, "SCREEN")
        add(emptyCard, "EMPTY")
        add(tileBoard, "TILES")
    }
    private var activeEngine: PlaybackProvider? = null

    /** §122: the PAGE source currently on screen (null = no page open) and whether we own it. */
    private var loadedSiteUrl: String? = null
    private var siteSourceOwned = false

    /** YouTube extraction state: [youtubeResolving] — the stream is being extracted on this
     *  device (the picture is empty meanwhile); [nativeYoutube] — extraction succeeded and the
     *  JavaFX player owns the picture. */
    @Volatile private var youtubeResolving = false
    @Volatile private var nativeYoutube = false
    /** Bumped on every load/unload so an extraction that outlives its source is dropped. */
    @Volatile private var youtubeLoadToken = 0
    /** True while the picture comes from the page's HLS adapter for a YouTube source. */
    @Volatile private var youtubeHlsActive = false
    /** YouTube's own HLS manifest of the current source — the embed-free fallback for it. */
    @Volatile private var nativeYoutubeHls: String? = null
    @Volatile private var nativeYoutubeSubtitles: List<YouTubeSubtitleTrack> = emptyList()
    private val youtubeResolverExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "pupu-youtube-resolver").apply { isDaemon = true }
    }

    /** True while the JavaFX player (not the embedded browser) owns the picture. */
    private fun fxOwnsVideo(): Boolean = when (activeEngine) {
        PlaybackProvider.DIRECT -> true
        PlaybackProvider.YOUTUBE -> nativeYoutube
        else -> false
    }

    /** True while the embedded browser owns the picture (RuTube/VK, YouTube embed/HLS fallback). */
    private fun webOwnsVideo(): Boolean =
        activeEngine != null && !fxOwnsVideo() && !youtubeResolving

    /** Viewer-local subtitles (§69/§70); never leave the device. They live in a strip under the
     *  video: the JavaFX/JCEF surfaces are heavyweight and would paint over any lightweight
     *  label drawn inside the video area. */
    private val subtitleLabel = JLabel().apply {
        horizontalAlignment = SwingConstants.CENTER
        isOpaque = true
        isVisible = false
        border = EmptyBorder(6, 14, 6, 14)
    }
    /** Strip holding [subtitleLabel]; collapses (BorderLayout skips it) when no subtitle shows. */
    private val subtitleStrip = JPanel(BorderLayout()).apply {
        background = Ui.subtitleStrip
        isVisible = false
        add(subtitleLabel, BorderLayout.CENTER)
    }

    /** Video card (heavyweight surface + letterbox) plus the transport strip below it. */
    private val videoStack = JLayeredPane().apply {
        preferredSize = Dimension(880, 495)
        maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        minimumSize = Dimension(320, 180)
        background = Ui.videoBg
        isOpaque = true
    }
    var cinemaHost: CinemaHost? = null
    @Volatile private var inCinema = false

    @Volatile private var playerPrefs: PlayerPreferences = controller.playerPreferences()
    private val muteButton = JButton().apply {
        toolTipText = "Звук (M)"
        addActionListener { toggleMute() }
    }
    private val volumeSlider = JSlider(0, 100, playerPrefs.normalizedVolume()).apply {
        preferredSize = Dimension(110, 28)
        toolTipText = "Громкость источника — только для вас"
        addChangeListener {
            // Apply the slider position itself. playerPrefs is only persisted once the drag ends,
            // so reading it here kept re-applying the previous value on every tick and the sound
            // only jumped when the mouse was released.
            playerPrefs = playerPrefs.copy(volume = value)
            applySound()
            if (!valueIsAdjusting) updatePlayerPrefs { it.copy(volume = value) }
        }
    }
    private val subtitlesButton = JButton("Субтитры…").apply {
        toolTipText = "Загрузить файлы субтитров (.srt / .vtt) — только для вас"
        addActionListener { pickSubtitleFiles() }
    }
    private val subtitleEnabledCheck = JCheckBox("Субтитры").apply {
        isSelected = playerPrefs.subtitlesEnabled
        addActionListener {
            updatePlayerPrefs { it.copy(subtitlesEnabled = isSelected) }
            refreshSubtitleStyleEnabled()
            updateSubtitleOverlay(lastDisplayPositionMs)
        }
    }
    private val subtitleTrackCombo = JComboBox<String>().apply {
        toolTipText = "Дорожка субтитров: загруженные файлы или дорожки самого видео (из источника)"
        addActionListener {
            if (rebuildingSubtitleTracks) return@addActionListener
            if (selectedIndex > 0) {
                updatePlayerPrefs { it.copy(subtitlesEnabled = true) }
                subtitleEnabledCheck.isSelected = true
            }
            refreshSubtitleStyleEnabled()
            updateSubtitleOverlay(lastDisplayPositionMs)
        }
    }
    private val subtitleDelaySpinner = JSpinner(SpinnerNumberModel(playerPrefs.subtitleAppearance.offsetMs, -30_000L, 30_000L, 500L)).apply {
        toolTipText = "Временной сдвиг субтитров, мс (§70)"
        addChangeListener {
            if (updatingSubtitleControls) return@addChangeListener
            val delay = (value as Number).toLong()
            updatePlayerPrefs { it.copy(subtitleAppearance = it.subtitleAppearance.withOffsetMs(delay)) }
            updateSubtitleOverlay(lastDisplayPositionMs)
        }
    }
    private val subtitleStyleCombo = JComboBox(arrayOf("Классика", "Контраст", "Крупно")).apply {
        toolTipText = "Оформление субтитров на этом устройстве (пресеты Классика/Контраст/Крупно) " +
            "— меняет вид только у вас; активно, пока субтитры включены"
        addActionListener {
            if (updatingSubtitleControls) return@addActionListener
            updatePlayerPrefs { it.copy(subtitleAppearance = subtitlePreset(selectedItem as? String)) }
            applySubtitleAppearance()
            updateSubtitleOverlay(lastDisplayPositionMs)
        }
    }
    private val youtubeCaptionsCheck = JCheckBox("Субтитры YouTube").apply {
        toolTipText = "Сервисные субтитры YouTube; применяются при загрузке видео"
        isSelected = playerPrefs.youtubeCaptions
        isVisible = false
        addActionListener {
            updatePlayerPrefs { it.copy(youtubeCaptions = isSelected) }
            when {
                nativeYoutube || youtubeHlsActive -> applyNativeYoutubeCaptions(isSelected)
                activeEngine == PlaybackProvider.YOUTUBE && webOwnsVideo() ->
                    browserEngine.setCaptions(isSelected)
            }
        }
    }
    private val cinemaButton = JButton("Кино (F11)").apply {
        toolTipText = "Во весь экран (Esc — выйти)"
        addActionListener { toggleCinema() }
    }
    /** §124 разрез 4: switches the video area between the single card and the tile grid. */
    private val tilesButton = JButton("Плитка").apply {
        toolTipText = "Несколько источников сеткой 3×3 (Esc — назад)"
        addActionListener { toggleTileMode() }
    }
    private val subtitleTracks = mutableListOf<SubtitleTrack>()
    private var rebuildingSubtitleTracks = false
    private var updatingSubtitleControls = false
    @Volatile private var lastDisplayPositionMs: Long = 0L

    private val sourceLabel = JLabel("Нет активного источника").apply { font = font.deriveFont(Font.BOLD, 14f) }
    private val urlField = JTextField()
    private val playPauseButton = JButton("▶").apply { addActionListener { togglePlayPause() } }
    private val positionSlider = JSlider(0, 1_000, 0).apply {
        addChangeListener {
            if (valueIsAdjusting) {
                if (!scrubbing) {
                    scrubbing = true
                    // Room sync must not snap the picture back while the user is still dragging.
                    playbackSyncGuardUntil = System.currentTimeMillis() + SYNC_GUARD_MS
                }
                previewScrub(value)
            } else if (scrubbing) {
                scrubbing = false
                val source = controller.state().playback?.source
                val positionMs = sliderTargetMs(value)
                if (source != null && positionMs != null) {
                    // Guard the room-sync window: an in-flight pre-seek state used to snap the
                    // video back to the old position right after the user picked a new one.
                    playbackSyncGuardUntil = System.currentTimeMillis() + SYNC_GUARD_MS
                    controller.playbackCommand("seek", positionMs = positionMs)
                    applyLocalSeek(positionMs)
                }
            }
        }
    }
    private val timeLabel = JLabel("0:00 / 0:00")
    private val rateCombo = JComboBox(arrayOf("0.5", "0.75", "1.0", "1.25", "1.5", "2.0")).apply {
        toolTipText = "Скорость воспроизведения (только для вас)"
       addActionListener {
            val rate = (selectedItem as? String)?.toDoubleOrNull() ?: return@addActionListener
            applyRate(rate)
        }
    }

    /** Quality selector fed by [WebVideoState.levels] (HLS only; hidden for YouTube/Direct). */
    private var updatingQuality = false
    private var renderedLevelsSignature: String? = null
    private val qualityLabel = JLabel("Качество:").apply {
        foreground = Ui.onVideo
        isVisible = false
    }
    private val qualityCombo = JComboBox(arrayOf("Авто")).apply {
        toolTipText = "Качество видео: Авто или конкретное разрешение (только для HLS-источников, только для вас)"
        isVisible = false
        addActionListener {
            if (updatingQuality) return@addActionListener
            browserEngine.setQuality(selectedIndex - 1)
        }
    }

    /**
     * Transport strip under the video (play/seek/time/speed/quality/sound/cinema). It is a solid
     * Swing bar, not an overlay: the embedded browser (native HWND) and the JavaFX JFXPanel are
     * heavyweight surfaces that always paint over lightweight Swing children — a bar drawn on top
     * of the video could never be seen or clicked. Same strip in normal and cinema mode, so the
     * controls look and behave identically for every provider.
     */
    private val transportPanel = JPanel(BorderLayout(8, 0)).apply {
        isOpaque = true
        background = Ui.videoBar
        border = EmptyBorder(4, 10, 4, 10)
        preferredSize = Dimension(0, TRANSPORT_HEIGHT)
        maximumSize = Dimension(Int.MAX_VALUE, TRANSPORT_HEIGHT)
    }
    /** Video + subtitles + transport; never moves — cinema mode only hides the controls below. */
    private val videoColumn = JPanel(BorderLayout()).apply {
        background = Ui.videoBg
        add(videoStack, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            background = Ui.videoBg
            add(subtitleStrip, BorderLayout.NORTH)
            add(transportPanel, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
    }
    private val claimButton = JButton("Забрать управление").apply {
        isVisible = false
        addActionListener { controller.claimPlayback() }
    }

    private val queueModel = DefaultListModel<PlaybackQueueItem>()
    private val queueList = JList(queueModel).apply {
        visibleRowCount = 4
        cellRenderer = simpleRenderer<PlaybackQueueItem> { item -> item.title ?: item.url }
    }
    private val queueUrlField = JTextField()
    private val suggestionModel = DefaultListModel<PlaybackSuggestion>()
    private val suggestionList = JList(suggestionModel).apply {
        visibleRowCount = 4
        cellRenderer = simpleRenderer<PlaybackSuggestion> { item -> "${item.authorNickname}: ${item.title ?: item.url}" }
    }
    private val suggestUrlField = JTextField()

    private var renderedQueueSignature: String? = null
    private var renderedSuggestionSignature: String? = null
    private var scrubbing = false
    /** Slider range in milliseconds (0 until the first duration is known → permille fallback). */
    @Volatile private var sliderDurationMs = 0L
    /** Throttles the live drag preview: seeks are local, the room command still goes on release. */
    @Volatile private var lastScrubPreviewAt = 0L
    /**
     * After a local user action (pause/play/seek) the next authoritative playback_state may
     * still be the pre-action one; syncing to it used to rewind the video or toggle playback
     * back. Skip room-sync for this long so the local intent wins the race.
     */
    @Volatile private var playbackSyncGuardUntil = 0L
    @Volatile private var shutdownDone = false

    private val bodyPanel = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }

    private val controlsScroll = JScrollPane(bodyPanel).apply {
        border = null
        preferredSize = Dimension(0, 250)
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
    }

    private val positionTimer = Timer(250) { updatePositionUi() }

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { shutdown() }
        })
        // Fit the video into the card: letterboxed (preserveRatio), never cropped or stretched.
        fxRoot.widthProperty().addListener { _, _, w -> mediaView.fitWidth = w.toDouble() }
        fxRoot.heightProperty().addListener { _, _, h -> mediaView.fitHeight = h.toDouble() }
        videoContainer.maximumSize = Dimension(Int.MAX_VALUE, Int.MAX_VALUE)
        videoStack.add(videoContainer, JLayeredPane.DEFAULT_LAYER)
        transportPanel.add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(playPauseButton)
            add(timeLabel)
        }, BorderLayout.WEST)
        transportPanel.add(positionSlider, BorderLayout.CENTER)
        transportPanel.add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            add(qualityLabel)
            add(qualityCombo)
            add(rateCombo)
            add(muteButton)
            add(volumeSlider)
            add(reactionButton)
            add(tilesButton)
            add(cinemaButton)
        }, BorderLayout.EAST)
        videoStack.addMouseListener(object : MouseAdapter() {
            // Double-click on the video area toggles cinema, like every mainstream player.
            // In the tile view the double-click belongs to the tiles (grid ⇄ focus).
            override fun mouseClicked(e: MouseEvent?) {
                if (e?.clickCount == 2 && e.button == 1 && currentCard != "TILES") toggleCinema()
            }
        })
        videoStack.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) = layoutVideoCard()
        })
        layoutVideoCard()
        bodyPanel.add(sourceLabel.apply { border = EmptyBorder(6, 2, 2, 2) })

        val urlRow = JPanel(BorderLayout(6, 0))
        urlRow.add(urlField, BorderLayout.CENTER)
        urlRow.add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            add(JButton("Файл…").apply { addActionListener { pickLocalFile() } })
            add(JButton("Играть").apply { addActionListener { startFromUrlField() } })
            add(JButton("Открыть сайт").apply { addActionListener { openSiteFromUrlField() } })
            add(JButton("В плитку").apply {
                toolTipText = "Запустить ссылку как отдельный поток — появится плиткой (§124)"
                addActionListener { startStreamFromUrlField() }
            })
            add(JButton("Стоп").apply { addActionListener { controller.stopPlayback() } })
            add(maskInputsCheck)
            add(claimButton)
        }, BorderLayout.EAST)
        bodyPanel.add(urlRow)
        // §77 (разрез 5): local reaction settings — one compact row under the URL line.
        bodyPanel.add(reactionsSettingsRow)
        // Transport controls (play/seek/time/speed/quality/sound/cinema) live in the strip under
        // the video; the panel below keeps the URL, subtitle settings, queue and suggestions.

        // §123 screen share: what to share (screen / region / one window), the live state
        // and — while we are the sharer — the preview of what actually goes out.
        shareRow = JPanel(BorderLayout(6, 0)).apply {
            add(JLabel("Показ:"), BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                add(shareScreenButton)
                add(shareRegionButton)
                add(shareAppButton)
                add(shareStopButton)
                add(shareStatusLabel)
            }, BorderLayout.CENTER)
            add(sharePreviewView, BorderLayout.EAST)
        }
        shareScreenButton.addActionListener { pickScreen { startShare(it, "FULL_SCREEN") } }
        shareRegionButton.addActionListener {
            pickRegion { rect -> startShare(ShareSurface.Region(rect), "REGION") }
        }
        shareAppButton.addActionListener {
            pickApplication { window ->
                val sourceId = com.sun.jna.Pointer.nativeValue(window.handle).toString()
                startShare(window, "APPLICATION", sourceId)
            }
        }
        shareStopButton.addActionListener {
            stoppingShare = true
            screenSharer.stop()
            pendingShareSurface = null
            controller.stopScreenShare()
        }
        shareRow.isVisible = false
        bodyPanel.add(shareRow)

        // §124 разрез 4б: the capture dock — a visible row of small cells, each clipping a
        // FULL-SIZE hidden-behind browser. JOGL requires shown widgets (measured: GLException
        // when invisible, getGL()==null once hidden), so «hidden capture» is really «shown
        // but clipped to a corner» — and the corner doubles as the owner's live self-view.
        streamDockRow = JPanel(BorderLayout(6, 0)).apply {
            add(JLabel("Потоки (снимаются):").apply { border = EmptyBorder(0, 6, 0, 0) }, BorderLayout.WEST)
            add(browserEngine.streamDock, BorderLayout.CENTER)
            isVisible = false
        }
        bodyPanel.add(streamDockRow)

        // §66 (plan slice6а): the audio toggles. The microphone shipped in6а, the system
        // sound in6б (Windows WASAPI loopback); «Звук приложения» arrives with its own
        // slice and stays honest until then (§63: as far as the OS allows).
        soundRow = JPanel(BorderLayout(6, 0)).apply {
            add(JLabel("Звук:"), BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                add(micCheck)
                add(systemCheck)
                add(appCheck)
                add(audioStatusLabel)
            }, BorderLayout.CENTER)
        }
        val onAudioToggle = {
            micWanted = micCheck.isSelected
            systemWanted = systemCheck.isSelected
            applyAudioIntent()
            renderShareState(controller.state())
        }
        micCheck.addActionListener { onAudioToggle() }
        systemCheck.addActionListener { onAudioToggle() }
        appCheck.addActionListener {
            if (appCheck.isSelected) {
                // §63: WASAPI loopback captures the whole endpoint — Windows offers no way
                // to isolate one application's output, and «Системный звук» already carries
                // every application's sound. Refuse honestly instead of pretending.
                appCheck.isSelected = false
                appAudioRefused = true
                renderShareState(controller.state())
            }
        }
        soundRow.isVisible = false
        bodyPanel.add(soundRow)

        // Viewer-local player settings (§119): subtitles and their look.
        bodyPanel.add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(subtitlesButton)
            add(subtitleEnabledCheck)
            add(JLabel("Дорожка:"))
            add(subtitleTrackCombo)
        })
        bodyPanel.add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel("Сдвиг, мс:"))
            add(subtitleDelaySpinner)
            add(JLabel("Оформление субтитров:"))
            add(subtitleStyleCombo)
            add(youtubeCaptionsCheck)
        })

        bodyPanel.add(JLabel("Очередь").apply { border = EmptyBorder(6, 2, 2, 2) })
        bodyPanel.add(JScrollPane(queueList).apply {
            // The lists live inside the outer controls scroll; a content-sized list would push
            // everything below it off-screen, so cap them and let each list scroll itself.
            preferredSize = Dimension(400, 140)
            maximumSize = Dimension(Int.MAX_VALUE, 140)
        })
        bodyPanel.add(JPanel(BorderLayout(6, 0)).apply {
            add(queueUrlField, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                add(JButton("В очередь").apply { addActionListener { addQueueFromField() } })
                add(JButton("Убрать").apply {
                    addActionListener { queueList.selectedValue?.let { controller.removeFromPlaybackQueue(it.id) } }
                })
                add(JButton("Дальше").apply { addActionListener { controller.playbackQueueNext() } })
            }, BorderLayout.EAST)
        })

        bodyPanel.add(JLabel("Предложения").apply { border = EmptyBorder(6, 2, 2, 2) })
        bodyPanel.add(JScrollPane(suggestionList).apply {
            preferredSize = Dimension(400, 140)
            maximumSize = Dimension(Int.MAX_VALUE, 140)
        })
        bodyPanel.add(JPanel(BorderLayout(6, 0)).apply {
            add(suggestUrlField, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                add(JButton("Предложить").apply { addActionListener { suggestFromField() } })
                add(JButton("Сейчас").apply {
                    addActionListener { suggestionList.selectedValue?.let { controller.playbackSuggestionAction(it.id, "play_now") } }
                })
                add(JButton("Дальше").apply {
                    addActionListener { suggestionList.selectedValue?.let { controller.playbackSuggestionAction(it.id, "play_next") } }
                })
                add(JButton("В очередь").apply {
                    addActionListener { suggestionList.selectedValue?.let { controller.playbackSuggestionAction(it.id, "enqueue") } }
                })
                add(JButton("Отклонить").apply {
                    addActionListener { suggestionList.selectedValue?.let { controller.playbackSuggestionAction(it.id, "reject") } }
                })
            }, BorderLayout.EAST)
        })

        // The video card fills every leftover pixel of the panel (BorderLayout.CENTER); the
        // controls/queue/suggestions live in a bounded scroll area below. The old layout put
        // everything in one BoxLayout column, so a short window squeezed the video down to its
        // 180px minimum — the player became a tiny box while the lists kept their full height.
        add(videoColumn, BorderLayout.CENTER)
        add(controlsScroll, BorderLayout.SOUTH)
        // The controls area adapts to the panel height: at most ~42% of it (the rest scrolls
        // inside the pane), so shrinking the window shrinks the controls instead of squeezing
        // the video below a watchable size.
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                if (height <= 0) return
                val controlsHeight = ((height * 42) / 100).coerceIn(160, 300)
                if (controlsScroll.preferredSize.height != controlsHeight) {
                    controlsScroll.preferredSize = Dimension(0, controlsHeight)
                    revalidate()
                }
            }
        })
        videoCards.show(videoContainer, "EMPTY")
        installHotkeys()
        rebuildSubtitleTrackCombo()
        refreshSubtitleStyleEnabled()
        applySound()
        applySubtitleAppearance()
        positionTimer.start()
        // Source captions (§69) parsed by the engine land in the same «Дорожка» list as files.
        // The ref check runs on the EDT (where loadedUrl lives): a fetch that outlived its video
        // must not repopulate the tracks of the next one.
        browserEngine.onSourceSubtitleTracks = { ref, tracks ->
            SwingUtilities.invokeLater {
                if (ref != PlaybackProviders.videoRef(loadedUrl ?: "")) return@invokeLater
                replaceSourceSubtitleTracks(tracks)
            }
        }
        // Start the embedded browser + player page in the background so the first
        // YouTube/RuTube/VK video does not wait for CEF init on the critical path.
        browserEngine.prewarm()
    }

    /** Stops local timers/engines before the window closes; safe to call more than once. */
    fun shutdown() {
        if (shutdownDone) return
        shutdownDone = true
        positionTimer.stop()
        runCatching { browserEngine.p2pClose() }
        runCatching { controller.p2pPageSink = null }
        runCatching { controller.onPageFrame = null }
        runCatching { controller.onScreenFrame = null }
        runCatching { controller.onScreenPreview = null }
        runCatching { controller.onAudioPcm = null }
        micCapture.stop()
        loopback.stop()
        stopVoiceSender()
        voiceOutput.close()
        hideRegionOverlay()
        runCatching { controller.onStreamFrame = null }
        runCatching { tileBoard.shutdown() }
        controller.onReaction = null
        runCatching { screenSharer.shutdown() }
        runCatching { browserEngine.shutdown() }
        runCatching { youtubeResolverExecutor.shutdownNow() }
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) Platform.runLater { runCatching { player.stop(); player.dispose() } }
    }

    /* ---------------- viewer-local player settings (§119) ---------------- */

    private fun updatePlayerPrefs(transform: (PlayerPreferences) -> PlayerPreferences) {
        controller.updatePlayerPreferences(transform)
        playerPrefs = controller.playerPreferences()
    }

    private fun toggleMute() {
        updatePlayerPrefs { it.copy(muted = !it.muted) }
        applySound()
    }

    /** Pushes the viewer-local volume into whichever engine currently owns the video. */
    private fun applySound() {
        val volume = playerPrefs.normalizedVolume() / 100.0
        val muted = playerPrefs.muted
        when {
            fxOwnsVideo() -> {
                val player = mediaPlayer
                if (player != null) Platform.runLater {
                    runCatching { player.isMute = muted; player.volume = volume }
                }
            }
            else -> browserEngine.setVolume(if (muted) 0.0 else volume, muted)
        }
        muteButton.text = if (muted) "🔇" else "🔊"
    }

    private fun installHotkeys() {
        val map = getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
        val actions = actionMap
        fun bind(key: String, id: String, handler: () -> Unit) {
            map.put(KeyStroke.getKeyStroke(key), id)
            actions.put(id, object : AbstractAction() {
                override fun actionPerformed(e: ActionEvent?) = handler()
            })
        }
        // Space/arrows/M would collide with focused text fields; guard them.
        bind("SPACE", "pupuPlayPause") { if (!typingInField()) togglePlayPause() }
        bind("M", "pupuMute") { if (!typingInField()) toggleMute() }
        bind("UP", "pupuVolumeUp") { if (!typingInField()) volumeSlider.value = (volumeSlider.value + 5).coerceAtMost(100) }
        bind("DOWN", "pupuVolumeDown") { if (!typingInField()) volumeSlider.value = (volumeSlider.value - 5).coerceAtLeast(0) }
        bind("LEFT", "pupuSeekBack") { if (!typingInField()) seekBy(-5_000L) }
        bind("RIGHT", "pupuSeekForward") { if (!typingInField()) seekBy(5_000L) }
        bind("N", "pupuQueueNext") { if (!typingInField()) controller.playbackQueueNext() }
        // F11/Esc live on the window root pane (see Main.installCinemaHotkeys) so they work
        // regardless of which panel has focus.
    }

    private fun typingInField(): Boolean =
        KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner is JTextComponent

    private fun seekBy(deltaMs: Long) {
        val source = controller.state().playback?.source ?: return
        val durationMs = currentDurationMs()
        val current = if (activeEngine == null || youtubeResolving) {
            extrapolatedPositionMs(source)
        } else {
            lastDisplayPositionMs
        }
        var target = (current + deltaMs).coerceAtLeast(0L)
        if (durationMs != null && durationMs > 0) target = target.coerceAtMost(durationMs)
        playbackSyncGuardUntil = System.currentTimeMillis() + SYNC_GUARD_MS
        controller.playbackCommand("seek", positionMs = target)
        if (fxOwnsVideo()) {
            val player = mediaPlayer
            if (player != null) Platform.runLater {
                runCatching { player.seek(javafx.util.Duration.millis(target.toDouble())) }
            }
        } else if (webOwnsVideo()) {
            browserEngine.seekTo(target)
        }
    }

    /* ---------------- subtitles (§69/§70) ---------------- */

    private fun pickSubtitleFiles() {
        val chooser = JFileChooser().apply {
            dialogTitle = "Выберите файлы субтитров"
            isMultiSelectionEnabled = true
            fileFilter = FileNameExtensionFilter("Файлы субтитров (*.srt, *.vtt)", "srt", "vtt")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        var added = 0
        for (file in chooser.selectedFiles) {
            val content = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val track = Subtitles.parse(file.name, content) ?: continue
            subtitleTracks.removeAll { it.id == track.id }
            subtitleTracks += track
            added++
        }
        if (added > 0) {
            rebuildSubtitleTrackCombo(selectedIndex = subtitleTracks.size)
            updatePlayerPrefs { it.copy(subtitlesEnabled = true) }
            subtitleEnabledCheck.isSelected = true
            refreshSubtitleStyleEnabled()
            updateSubtitleOverlay(lastDisplayPositionMs)
        } else {
            sourceLabel.text = "Не удалось прочитать субтитры из выбранных файлов"
        }
    }

    private fun rebuildSubtitleTrackCombo(selectedIndex: Int = subtitleTrackCombo.selectedIndex) {
        rebuildingSubtitleTracks = true
        try {
            subtitleTrackCombo.removeAllItems()
            subtitleTrackCombo.addItem("— выключены —")
            subtitleTracks.forEach { track ->
                subtitleTrackCombo.addItem(
                    if (track.language != null) "${track.label} (${track.language})" else track.label
                )
            }
            subtitleTrackCombo.selectedIndex = selectedIndex.coerceIn(0, subtitleTracks.size)
        } finally {
            rebuildingSubtitleTracks = false
        }
    }

    /**
     * Delivered by the engine after each web load: the provider's own caption files (§69
     * «субтитры берутся из источника», e.g. RuTube). They replace the previous video's source
     * tracks — local files always stay — and land selected+enabled so they show up without the
     * viewer hunting for them. Runs on any thread; hops to the EDT itself.
     */
    private fun replaceSourceSubtitleTracks(tracks: List<SubtitleTrack>) {
        SwingUtilities.invokeLater {
            subtitleTracks.removeAll { it.id.startsWith(SOURCE_TRACK_PREFIX) }
            if (tracks.isNotEmpty()) {
                subtitleTracks += tracks
                rebuildSubtitleTrackCombo(selectedIndex = subtitleTracks.size - tracks.size + 1)
                updatePlayerPrefs { it.copy(subtitlesEnabled = true) }
                subtitleEnabledCheck.isSelected = true
                refreshSubtitleStyleEnabled()
                updateSubtitleOverlay(lastDisplayPositionMs)
            } else {
                rebuildSubtitleTrackCombo()
            }
        }
    }

    /** Drops the current video's source tracks (new video / stop); local files are untouched. */
    private fun clearSourceSubtitleTracks() {
        if (subtitleTracks.removeAll { it.id.startsWith(SOURCE_TRACK_PREFIX) }) {
            rebuildSubtitleTrackCombo()
        }
    }

    /**
     * Style presets do nothing while subtitles are off — greyed out says that better than a
     * tooltip. A method (not a lambda in a field initializer): direct cross-references between
     * the checkbox's and the combo's initializers send the Kotlin type checker into recursion.
     */
    private fun refreshSubtitleStyleEnabled() {
        subtitleStyleCombo.isEnabled = subtitleEnabledCheck.isSelected
    }

    private fun activeSubtitleTrack(): SubtitleTrack? = subtitleTracks.getOrNull(subtitleTrackCombo.selectedIndex - 1)

    private fun subtitlePreset(name: String?): SubtitleAppearance = when (name) {
        "Контраст" -> SubtitleAppearance()
            .withScale(1.25)
            .withColors("#FFFFFF", "#000000")
            .withBackgroundOpacity(0.9)
        "Крупно" -> SubtitleAppearance().withScale(2.0)
        else -> SubtitleAppearance()
    }

    /** Applies the persisted appearance (§70) to the overlay label. */
    private fun applySubtitleAppearance() {
        val appearance = playerPrefs.subtitleAppearance
        subtitleLabel.foreground = awtColor(appearance.textColor) ?: Color.WHITE
        val background = awtColor(appearance.backgroundColor) ?: Color.BLACK
        val alpha = (appearance.backgroundOpacity.coerceIn(0.0, 1.0) * 255).toInt()
        subtitleLabel.background = Color(background.red, background.green, background.blue, alpha)
        val style = if (appearance.outline) Font.BOLD else Font.PLAIN
        subtitleLabel.font = Font("SansSerif", style, (18 * appearance.scale).toInt().coerceIn(10, 48))
        subtitleStrip.revalidate()
        subtitleStrip.repaint()
    }

    private fun awtColor(hex: String): Color? {
        val raw = hex.removePrefix("#")
        if (raw.length != 6) return null
        return runCatching {
            Color(raw.substring(0, 2).toInt(16), raw.substring(2, 4).toInt(16), raw.substring(4, 6).toInt(16))
        }.getOrNull()
    }

    /** Keeps the video card filling the layered pane (the transport strip is outside it now). */
    private fun layoutVideoCard() {
        val w = videoStack.width
        val h = videoStack.height
        if (w <= 0 || h <= 0) return
        videoContainer.setBounds(0, 0, w, h)
    }

    /* ---------------- transport strip (always visible, under the video) ---------------- */

    /** Rebuilds the quality combo from the page's HLS level list and mirrors the current pick. */
    private fun syncQualityUi() {
        val webActive = webOwnsVideo()
        val state = browserEngine.latestState
        val levels = if (webActive) state.levels else emptyList()
        if (levels.isEmpty()) {
            if (renderedLevelsSignature != null || qualityCombo.isVisible) {
                renderedLevelsSignature = null
                updatingQuality = true
                try {
                    qualityCombo.isVisible = false
                    qualityLabel.isVisible = false
                } finally {
                    updatingQuality = false
                }
                transportPanel.repaint()
            }
            return
        }
        val signature = levels.joinToString(",") { "${it.height}x${it.bitrate}" }
        if (signature != renderedLevelsSignature) {
            renderedLevelsSignature = signature
            updatingQuality = true
            try {
                qualityCombo.removeAllItems()
                qualityCombo.addItem("Авто")
                levels.forEach { qualityCombo.addItem(formatQualityLevel(it)) }
            } finally {
                updatingQuality = false
            }
        }
        if (!qualityCombo.isVisible) {
            qualityCombo.isVisible = true
            qualityLabel.isVisible = true
            transportPanel.revalidate()
            transportPanel.repaint()
        }
        val wanted = (state.currentLevel + 1).coerceIn(0, levels.size)
        if (qualityCombo.selectedIndex != wanted) {
            updatingQuality = true
            try {
                qualityCombo.selectedIndex = wanted
            } finally {
                updatingQuality = false
            }
        }
    }

    private fun formatQualityLevel(level: WebVideoQuality): String = buildString {
        if (level.height > 0) append(level.height).append('p') else append("уровень ").append(level.level + 1)
        if (level.bitrate > 0) append(" · ").append(level.bitrate / 1_000).append(" kbps")
    }

    private fun updateSubtitleOverlay(positionMs: Long) {
        val track = if (playerPrefs.subtitlesEnabled) activeSubtitleTrack() else null
        val cue = track?.cueAt(positionMs, playerPrefs.subtitleAppearance.offsetMs)
        val text = cue?.text.orEmpty()
        if (subtitleLabel.text == text && subtitleStrip.isVisible == text.isNotEmpty()) return
        subtitleLabel.text = text
        subtitleLabel.isVisible = text.isNotEmpty()
        subtitleStrip.isVisible = text.isNotEmpty()
        // The strip collapses/expands between the video and the transport; let the column relayout.
        videoColumn.revalidate()
        videoColumn.repaint()
    }

    /* ---------------- cinema mode (F11) ---------------- */

    fun toggleCinema() {
        val host = cinemaHost ?: return
        inCinema = !inCinema
        host.setCinemaMode(inCinema)
    }

    /**
     * Hides the URL/queue/settings area so the video card fills the panel. The card itself never
     * moves: it owns native peers (JavaFX/CEF) that die on reparenting — see [CinemaHost].
     */
    fun setCinemaMode(on: Boolean) {
        controlsScroll.isVisible = !on
        cinemaButton.text = if (on) "Выйти из кино (Esc)" else "Кино (F11)"
        if (on && webOwnsVideo()) browserEngine.onCardShown()
        // The site browser's native widget was laid out for the normal card size.
        if (on && loadedSiteUrl != null && siteSourceOwned) browserEngine.onSiteCardShown()
        revalidate()
        repaint()
    }

    fun render(state: ClientUiState) {
        renderShareState(state)
        renderTiles(state)
        val playback = state.playback
        if (playback == null) {
            renderSource(null)
            return
        }
        if (playback !== serverOffsetState) {
            serverOffsetState = playback
            serverOffsetMs = System.currentTimeMillis() - playback.serverTimeMs
        }
        renderSource(playback.source)
        renderQueue(playback.queue)
        renderSuggestions(playback.suggestions)
    }

    // --- §124 разрез 4: the tile board (Фокус / Плитка) --------------------------------

    /** Keeps the board in step with the room's sources and tells the controller which
     *  PAGE-stream tiles are on screen — frames are only worth opening for those. */
    private fun renderTiles(state: ClientUiState) {
        tileBoard.render(tileSources(state))
        pushRenderedStreams()
        // §124 разрез 4б: our own PAGE streams are captured by their own browsers in the dock.
        val me = controller.identity.installationId
        val ownPageStreams = (state.room?.playbackStreams ?: emptyMap())
            .filterValues { it.ownerInstallationId == me && it.source.render == PlaybackRender.PAGE }
        streamDockRow.isVisible = ownPageStreams.isNotEmpty()
        browserEngine.syncStreamSites(ownPageStreams.mapValues { it.value.source.url })
    }

    /**
     * §41/§43 (разрез 7): the watched set follows the on-screen FRAME tiles (inside the §43
     * cap) and the owner is told what each of them deserves — priorities AFTER the watch, so
     * every class lands on an open channel (or its queue).
     */
    private fun pushRenderedStreams() {
        controller.setRenderedStreams(tileBoard.renderedKeys)
        pushStreamPriorities()
    }

    /** §41: tell the owner what each visible stream is on our board. */
    private fun pushStreamPriorities() {
        controller.setStreamPriorities(tileBoard.priorities())
    }

    /** §43 (разрез 7): measured frame work (encode + decode) → the load level that drives
     *  the §42 capture ladder and the §43 active cap. */
    private val frameLoadMeter = LoadMeter()

    private fun noteFrameWork(workMs: Long) {
        val level = frameLoadMeter.record(workMs)
        if (level == controller.streamLoad) return
        controller.setStreamLoad(level)
        // The cap decides which tiles stay active — re-evaluate on the EDT.
        SwingUtilities.invokeLater { tileBoard.load = level }
    }

    /**
     * §126 (разрез 3): reactions draw over the CURRENT video surface — the page overlay for
     * CEF/WebView (the surface is the page), the FX scene overlay for JavaFX. A Swing layer
     * over either native peer would never paint (the old overlay bug), so neither path uses one.
     */
    private fun showReaction(emoji: String) {
        val prefs = controller.playerPreferences()
        if (!prefs.reactionsEnabled) return
        if (fxOwnsVideo()) {
            if (fxReactionLayer.parent == null) fxRoot.children.add(fxReactionLayer)
            fxShowReaction(emoji, prefs)
        } else {
            browserEngine.showReaction(
                emoji,
                prefs.reactionsSize,
                Reactions.opacity01(prefs.reactionsOpacity),
                Reactions.durationMs(prefs.reactionsSpeed).toInt(),
                Reactions.densityMax(prefs.reactionsDensity),
            )
        }
    }

    /** §126: one emoji rises inside the FX scene and leaves with the transition. */
    private fun fxShowReaction(emoji: String, prefs: PlayerPreferences) {
        val text = Text(emoji)
        text.fill = javafx.scene.paint.Color.WHITE
        text.font = javafx.scene.text.Font.font(prefs.reactionsSize.toDouble())
        text.opacity = Reactions.opacity01(prefs.reactionsOpacity).toDouble()
        Platform.runLater {
            while (fxReactionLayer.children.size >= Reactions.densityMax(prefs.reactionsDensity)) {
                fxReactionLayer.children.removeAt(0)
            }
            fxReactionLayer.children.add(text)
            val width = fxReactionLayer.width
            val height = fxReactionLayer.height
            text.translateX = width * (0.10 + Math.random() * 0.65)
            text.translateY = height * 0.75
            val duration = Duration.millis(Reactions.durationMs(prefs.reactionsSpeed).toDouble())
            val rise = TranslateTransition(duration, text)
            rise.toY = -height * 0.35
            val fade = FadeTransition(duration, text)
            fade.toValue = 0.0
            rise.setOnFinished { fxReactionLayer.children.remove(text) }
            rise.play()
            fade.play()
        }
    }

    /** §36: main playback + every stream; capped at the3×3 grid with an honest «+N» badge. */
    private fun tileSources(state: ClientUiState): List<TileSpec> = buildTileSpecs(
        state = state,
        resolveMainUrl = { controller.playableUrlFor(it, state.activeTransport) },
        mainPositionMs = { extrapolatedPositionMs(it) },
    )

    /** The «Плитка»/«Фокус» toggle — one button, two states. */
    fun toggleTileMode() {
        if (currentCard == "TILES" && focusedStreamKey == null) focusMainSource() else showTileMode()
    }

    /**
     * Esc from the tile view: a focused stream goes back to the grid, the grid back to the
     * main card; returns false when the key belongs to someone else (cinema keeps it).
     */
    fun backFromTileFocus(): Boolean = when {
        currentCard == "TILES" && focusedStreamKey != null -> {
            showTileMode()
            true
        }
        currentCard == "TILES" -> {
            focusMainSource()
            true
        }
        else -> false
    }

    private fun showTileMode() {
        if (currentCard != "TILES") cardBeforeTiles = currentCard
        focusedStreamKey = null
        tileBoard.setFocused(null)
        showVideoCard("TILES")
        pauseCardForTiles()
        tilesButton.text = "Фокус"
    }

    private fun focusTileSource(key: String) {
        if (key == "more") return
        if (key == "main") {
            focusMainSource()
            return
        }
        if (currentCard != "TILES") cardBeforeTiles = currentCard
        focusedStreamKey = key
        tileBoard.setFocused(key)
        showVideoCard("TILES")
        pauseCardForTiles()
        tilesButton.text = "Фокус"
    }

    private fun focusMainSource() {
        focusedStreamKey = null
        tileBoard.setFocused(null)
        resumeCardFromTiles()
        showVideoCard(cardBeforeTiles ?: "EMPTY")
        cardBeforeTiles = null
        tilesButton.text = "Плитка"
    }

    /** The card keeps native peers: hide-and-pause instead of reparenting (§ cinema note). */
    private fun pauseCardForTiles() {
        val player = mediaPlayer ?: return
        if (cardPausedForTiles) return
        cardPausedForTiles = true
        cardWasPlayingBeforeTiles = player.status == MediaPlayer.Status.PLAYING
        player.pause()
    }

    private fun resumeCardFromTiles() {
        if (!cardPausedForTiles) return
        cardPausedForTiles = false
        if (cardWasPlayingBeforeTiles) mediaPlayer?.play()
    }

    /** §124: the URL field starts an independent stream — its own tile, its own position.
     *  Video links (YouTube/mp4/…) play in the tile's own player; anything else is a PAGE
     *  stream pumped as frames from this device's hidden per-source browser (разрез 4б). */
    private fun startStreamFromUrlField() {
        val url = urlField.text.trim()
        if (url.isEmpty()) {
            sourceLabel.text = "Вставьте ссылку, чтобы запустить поток"
            return
        }
        val render = streamRenderFor(url)
        controller.startPlaybackStream(url, render = render)
        sourceLabel.text = "Отправляю как поток — появится плиткой"
    }

    private fun renderSource(source: PlaybackSource?) {
        if (source == null) {
            sourceLabel.text = "Нет активного источника"
            claimButton.isVisible = false
            playPauseButton.isEnabled = false
            closePageSource()
            if (loadedUrl != null) unloadMedia()
            syncQualityUi()
            return
        }
        playPauseButton.isEnabled = true
        playPauseButton.text = if (source.playing) "⏸" else "▶"
        claimButton.isVisible = source.ownerInstallationId != controller.identity.installationId
        val stateText = when (source.state.name) {
            "ORPHANED" -> " · владелец отключился"
            else -> ""
        }
        val provider = PlaybackProviders.detect(source.url)
        val providerText = when {
            source.render == PlaybackRender.PAGE -> " · сайт"
            provider == PlaybackProvider.DIRECT -> ""
            else -> " · ${provider.name.lowercase()}"
        }
        sourceLabel.text = if (youtubeResolving && provider == PlaybackProvider.YOUTUBE) {
            "YouTube: извлекаю поток…"
        } else {
            "Ведёт: ${source.ownerNickname}$stateText$providerText · ${source.title ?: source.url}"
        }
        // §122: a page source is shown, not played — the owner opens the site in its own
        // browser (the player page must survive: it owns the direct channel), the viewer gets
        // frames over that channel (rendered from slice 4).
        if (source.render == PlaybackRender.PAGE) {
            renderPageSource(source)
            return
        }
        closePageSource()
        // A local file always plays from this machine's own loopback server: the owner reads its
        // own file, the viewer reads the cache fed by the direct channel. LAN rooms keep the
        // published URL — there the peers already reach each other.
        val playUrl = controller.playableUrl(source)
        if (playUrl != loadedUrl) {
            loadMedia(playUrl, provider, source.playing, source.positionMs, source.rate)
        } else {
            syncMedia(source)
        }
    }

    /** Owner/viewer of a PAGE source: opens the site or shows the viewer's frame card. */
    private fun renderPageSource(source: PlaybackSource) {
        val weAreOwner = source.ownerInstallationId == controller.identity.installationId
        if (loadedSiteUrl == source.url && siteSourceOwned == weAreOwner) return
        // Any media stops being the picture: the page is now what the room watches.
        if (loadedUrl != null) unloadMedia()
        loadedSiteUrl = source.url
        siteSourceOwned = weAreOwner
        if (weAreOwner) {
            pageFrameView.icon = null
            siteStatusLabel.text = source.url // live navigations overwrite it through onSiteState
            maskInputsCheck.isVisible = true
            browserEngine.openSite(source.url)
            showVideoCard("SITE")
        } else {
            browserEngine.closeSite()
            pageFrameView.icon = null
            maskInputsCheck.isVisible = false
            // LAN rooms have no direct channel (p2p_* lives only in the internet transport),
            // so the viewer gets the honest reason instead of an endless waiting screen.
            pageStatusLabel.text = when (controller.state().activeTransport) {
                ActiveTransport.INTERNET -> "Ожидание кадров страницы владельца…"
                else -> "Веб-источник показывается только в интернет-комнате"
            }
            showVideoCard("PAGE")
        }
    }

    /** The source stopped being a page (or went away): drop the site browser and the picture. */
    private fun closePageSource() {
        if (loadedSiteUrl == null) return
        loadedSiteUrl = null
        siteSourceOwned = false
        browserEngine.closeSite()
        pageFrameView.icon = null
        pageStatusLabel.text = "Ожидание кадров страницы владельца…"
        siteStatusLabel.text = " "
        maskInputsCheck.isVisible = false
        videoCards.show(videoContainer, "EMPTY")
    }

    /** Viewer: one frame arrived over the direct channel (§122) — draw it fitted into the card. */
    private fun renderPageFrame(image: BufferedImage) {
        if (loadedSiteUrl == null || siteSourceOwned) return
        val bounds = pageFrameView.size
        val maxW = if (bounds.width > 8) bounds.width else image.width
        val maxH = if (bounds.height > 8) bounds.height else image.height
        pageFrameView.icon = ImageIcon(fitImage(image, maxW, maxH))
        // The owner's live address doubles as the source state (§122 «состояние источника»).
        pageStatusLabel.text = controller.pageViewerUrl ?: "Кадры страницы владельца"
    }

    /** Letterbox-scale into at most (maxW × maxH); the card background fills the rest. */
    private fun fitImage(image: BufferedImage, maxW: Int, maxH: Int): BufferedImage {
        val scale = minOf(maxW.toDouble() / image.width, maxH.toDouble() / image.height, 1.0)
        val w = (image.width * scale).toInt().coerceAtLeast(1)
        val h = (image.height * scale).toInt().coerceAtLeast(1)
        if (w == image.width && h == image.height) return image
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.color = Color.BLACK
            g.fillRect(0, 0, w, h)
            g.drawImage(image, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return out
    }

    /* ---------------- screen share (§123, plan slice 2) ---------------- */

    /**
     * Drives everything §123: the share row, the capture loop (it starts only once the room
     * confirms we are the sharer — a refused command therefore starts nothing), the viewer's
     * card, and the honest LAN reason when the signalling cannot reach anyone.
     */
    private fun renderShareState(state: ClientUiState) {
        val room = state.room
        if (room == null) {
            screenSharer.stop()
            pendingShareSurface = null
            stoppingShare = false
            micCapture.stop()
            loopback.stop()
            stopVoiceSender()
            setShareRowVisible(false)
            setSoundRowVisible(false)
            setSharePreviewVisible(false)
            hideRegionOverlay()
            return
        }
        setShareRowVisible(true)
        setSoundRowVisible(true)
        val share = room.screenShare
        val weAreSharer = share?.sharedByInstallationId == controller.identity.installationId
        setSharePreviewVisible(weAreSharer)
        // The region marker lives exactly while WE share a region: before the confirmation
        // it follows the pending surface, after it the started one (dragging updates the
        // capture live, so the overlay is its own source of truth for the rectangle).
        val ourRegion = (screenSharer.activeSurface as? ShareSurface.Region)?.rect
            ?: (pendingShareSurface as? ShareSurface.Region)?.rect
        if (weAreSharer && ourRegion != null) showRegionOverlay(ourRegion) else hideRegionOverlay()

        // §66 (slice6а/6б): capture runs only while the room confirms we are the speaker
        // and a toggle still wants the source; both toggles lock while someone else speaks.
        val weAreSpeaker = room.audioShare?.sharedByInstallationId == controller.identity.installationId
        val someoneSpeaks = room.audioShare != null
        micCheck.isEnabled = weAreSpeaker || !someoneSpeaks
        systemCheck.isEnabled = weAreSpeaker || !someoneSpeaks
        val wantMic = weAreSpeaker && micWanted
        val wantSystem = weAreSpeaker && systemWanted
        audioMixer.setEnabled(AudioMixer.SOURCE_MIC, wantMic)
        audioMixer.setEnabled(AudioMixer.SOURCE_SYSTEM, wantSystem)
        if (wantMic) micCapture.start() else micCapture.stop()
        if (wantSystem) loopback.start() else loopback.stop()
        if (wantMic || wantSystem) startVoiceSender() else stopVoiceSender()
        audioStatusLabel.text = when {
            wantMic && wantSystem -> "Идёт передача: микрофон + системный звук"
            wantMic -> "Идёт передача: микрофон"
            wantSystem -> "Идёт передача: системный звук"
            someoneSpeaks -> "Звук: у другого участника"
            appAudioRefused -> "Windows: звук приложений входит в «Системный звук»"
            else -> " "
        }
        shareScreenButton.isEnabled = share == null
        shareRegionButton.isEnabled = share == null
        shareAppButton.isEnabled = share == null
        shareStopButton.isVisible = weAreSharer

        if (weAreSharer) {
            if (screenSharer.activeSurface == null) {
                val surface = pendingShareSurface
                when {
                    surface != null -> {
                        pendingShareSurface = null
                        screenSharer.start(surface)
                    }
                    // «Стоп» is already on its way; wait for the snapshot instead of re-sending.
                    stoppingShare -> Unit
                    // We restarted into a share we cannot produce (no surface): drop it
                    // rather than freeze the viewers.
                    else -> runCatching { controller.stopScreenShare() }
                }
            }
            shareStatusLabel.text = captureProblem ?: "Идёт показ: ${screenShareTypeLabel(share.sourceType)}"
        } else {
            stoppingShare = false
            if (screenSharer.activeSurface != null) screenSharer.stop()
            // A freshly clicked start is still waiting for the room's confirmation, and the
            // local state is pre-mutation for a moment after the click. Dropping the pending
            // surface HERE made that confirmed start fall into the "restarted without a
            // surface" branch above — which stops the very share it had just announced
            // («показ появляется на мгновение и отключается», live report 2026-12-02).
            // Only a foreign share cancels a pending start; nothing else.
            if (share != null) pendingShareSurface = null
            // captureProblem deliberately survives: after an auto-stop (§123 «корректное
            // завершение») the owner must still see WHY the share ended.
            shareStatusLabel.text = share?.let { screenShareStatusText(it, room) } ?: captureProblem ?: " "
        }

        // §123 + «как в Discord»: the SHARER sees their own demonstration in the big video
        // area too (fed from onScreenPreview below), not only as the row thumbnail — the
        // card restores itself the moment the share ends.
        val showScreenCard = share != null
        if (showScreenCard && currentCard != "SCREEN") {
            cardBeforeScreen = currentCard
            screenStatusLabel.text = when {
                weAreSharer || state.activeTransport == ActiveTransport.INTERNET ->
                    screenShareStatusText(share!!, room)
                else -> "Screen share доступен только в интернет-комнате"
            }
            screenFrameView.icon = null
            showVideoCard("SCREEN")
        } else if (!showScreenCard && currentCard == "SCREEN") {
            showVideoCard(cardBeforeScreen ?: "EMPTY")
            cardBeforeScreen = null
            screenFrameView.icon = null
        } else if (showScreenCard) {
            screenStatusLabel.text = screenShareStatusText(share!!, room)
        }
    }

    private fun setShareRowVisible(visible: Boolean) {
        if (shareRowShown == visible) return
        shareRowShown = visible
        shareRow.isVisible = visible
        shareRow.revalidate()
        shareRow.repaint()
    }

    private fun screenShareTypeLabel(type: SourceType): String = when (type) {
        SourceType.FULL_SCREEN -> "весь экран"
        SourceType.APPLICATION -> "приложение"
        SourceType.REGION -> "область"
        else -> type.name.lowercase()
    }

    private fun screenShareStatusText(share: ScreenShareInfo, room: RoomState): String {
        val type = screenShareTypeLabel(share.sourceType)
        if (share.sharedByInstallationId == controller.identity.installationId) {
            return "Идёт показ: $type"
        }
        val nickname = room.participants.values
            .find { it.installationId == share.sharedByInstallationId }?.nickname ?: "участник"
        return "Показывает $nickname · $type"
    }

    /** Publishes the chosen surface; the capture itself starts when the room confirms it. */
    private fun startShare(surface: ShareSurface, type: String, sourceId: String? = null) {
        val room = controller.state().room
        if (room == null) {
            shareStatusLabel.text = "Сначала войдите в комнату"
            return
        }
        // §24 «по правилам»: SCREEN_SHARE defaults to OFF and the room owner has no bypass —
        // offer the fix directly instead of hoping the status line gets read.
        if (!room.permissions.isAllowed(controller.identity.installationId, Permission.SCREEN_SHARE)) {
            val choice = JOptionPane.showOptionDialog(
                this,
                "Нет права «Показ экрана» в этой комнате (оно выключено по умолчанию).\n\n" +
                    "Включите: «Общие права» → SCREEN_SHARE → «Разрешено» → ОК,\n" +
                    "либо нажмите «Открыть права» здесь.",
                "Показ экрана",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE,
                null,
                arrayOf("Открыть права", "Позже"),
                "Открыть права",
            )
            if (choice == 0) onOpenRights()
            return
        }
        captureProblem = null
        pendingShareSurface = surface
        controller.startScreenShare(type, sourceId)
    }

    /** Viewer: one frame of the shared screen — same fitted draw as the page frames. */
    private fun renderScreenFrame(image: BufferedImage) {
        if (currentCard != "SCREEN") return
        val bounds = screenFrameView.size
        val maxW = if (bounds.width > 8) bounds.width else image.width
        val maxH = if (bounds.height > 8) bounds.height else image.height
        screenFrameView.icon = ImageIcon(fitImage(image, maxW, maxH))
    }

    /** Sharer: the preview thumbnail — the very JPEG the viewers receive (§123). */
    private fun renderSharePreview(image: BufferedImage) {
        if (!sharePreviewView.isVisible) return
        val maxW = sharePreviewView.width.takeIf { it > 8 } ?: sharePreviewView.preferredSize.width
        val maxH = sharePreviewView.height.takeIf { it > 8 } ?: sharePreviewView.preferredSize.height
        sharePreviewView.icon = ImageIcon(fitImage(image, maxW, maxH))
    }

    /** The preview exists exactly while we are the sharer; hiding it also drops the last frame. */
    private fun setSharePreviewVisible(visible: Boolean) {
        if (sharePreviewView.isVisible == visible) return
        sharePreviewView.isVisible = visible
        if (!visible) sharePreviewView.icon = null
        shareRow.revalidate()
        shareRow.repaint()
    }

    /** Shows (or repositions) the region marker; an unchanged rectangle keeps its overlay. */
    private fun showRegionOverlay(region: Rectangle) {
        val existing = regionOverlay
        if (existing != null && existing.currentRegion() == region) return
        existing?.dispose()
        regionOverlay = RegionOverlay(region) { moved -> screenSharer.moveRegion(moved) }.also { it.isVisible = true }
    }

    private fun hideRegionOverlay() {
        regionOverlay?.dispose()
        regionOverlay = null
    }

    private fun setSoundRowVisible(visible: Boolean) {
        if (soundRowShown == visible) return
        soundRowShown = visible
        soundRow.isVisible = visible
        soundRow.revalidate()
        soundRow.repaint()
    }

    /** §66: the toggles are the intent — on starts our share (unless someone else already
     *  speaks), off ends ours and the captures with it. */
    private fun applyAudioIntent() {
        val room = controller.state().room ?: return
        if (micWanted || systemWanted) {
            if (room.audioShare == null) runCatching { controller.startAudioShare() }
        } else if (room.audioShare?.sharedByInstallationId == controller.identity.installationId) {
            runCatching { controller.stopAudioShare() }
            micCapture.stop()
            loopback.stop()
            stopVoiceSender()
        }
    }

    /**
     * §66 owner side: whenever the gate allows a20 ms slot, mix one frame from every
     * enabled source and hand it to the controller (which encodes and fans it out).
     * Sources themselves never encode — a source nobody enabled simply stays drained.
     */
    private fun startVoiceSender() {
        if (voiceSending) return
        voiceSending = true
        voiceSenderThread = Thread({
            while (voiceSending) {
                if (controller.audioFrameDue() && audioMixer.mixInto(mixFrame)) {
                    runCatching { controller.audioFrameReady(mixFrame) }
                }
                Thread.sleep(5)
            }
        }, "pupu-voice-sender").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopVoiceSender() {
        voiceSending = false
        voiceSenderThread = null
    }

    /**
     * §63 «выбранная область»: a full-screen overlay where the user drags the rectangle.
     * The overlay itself is never part of the picture — sharing crops a plain full-screen
     * grab, so the visible selector stays on the sharer's screen only.
     */
    /** §123 «выбор экрана»: which monitor to demonstrate — or the whole virtual desktop. */
    private fun pickScreen(onPicked: (ShareSurface.Screen) -> Unit) {
        val devices = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
        val options = ArrayList<Any>(devices.size + 1)
        options.add("Все экраны сразу")
        devices.forEachIndexed { index, device ->
            val b = device.defaultConfiguration.bounds
            options.add("Монитор ${index + 1} — ${b.width}×${b.height}")
        }
        val choice = JOptionPane.showInputDialog(
            this,
            "Какой экран показывать?",
            "Показ экрана",
            JOptionPane.PLAIN_MESSAGE,
            null,
            options.toTypedArray(),
            options[0],
        ) ?: return
        val index = options.indexOf(choice)
        onPicked(if (index <= 0) ShareSurface.Screen() else ShareSurface.Screen(devices[index - 1].defaultConfiguration.bounds))
    }

    private fun pickRegion(onPicked: (Rectangle) -> Unit) {
        val bounds = ScreenCapture.virtualBounds()
        // A frozen grab behind the dim: the user must SEE what they are selecting. The plain
        // panel before showed only gray (its default background under the tint), and the
        // eventual capture is taken after this overlay is disposed, so it never lands in it.
        val snapshot = runCatching { ScreenCapture().screen() }.getOrNull()
        val selection = Rectangle()
        val overlay = object : JFrame("Выбор области") {
            init {
                isUndecorated = true
                isAlwaysOnTop = true
                defaultCloseOperation = DISPOSE_ON_CLOSE
                val panel = object : JPanel() {
                    override fun paintComponent(g: Graphics) {
                        super.paintComponent(g)
                        val g2 = g as Graphics2D
                        if (snapshot != null) {
                            g2.drawImage(snapshot, 0, 0, width, height, null)
                        }
                        g2.color = Color(0, 0, 0, 90)
                        g2.fillRect(0, 0, width, height)
                        if (!selection.isEmpty) {
                            g2.color = Color(0, 0, 0, 0)
                            g2.composite = AlphaComposite.Clear
                            g2.fillRect(selection.x, selection.y, selection.width, selection.height)
                            g2.composite = AlphaComposite.SrcOver
                            g2.color = Color(74, 158, 255)
                            g2.stroke = BasicStroke(2f)
                            g2.drawRect(selection.x, selection.y, selection.width, selection.height)
                        }
                        g2.dispose()
                    }
                }
                contentPane = panel
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.CROSSHAIR_CURSOR)
                var dragStart: Point? = null
                panel.addMouseListener(object : MouseAdapter() {
                    override fun mousePressed(e: MouseEvent) {
                        dragStart = e.point
                        selection.setBounds(0, 0, 0, 0)
                        repaint()
                    }

                    override fun mouseReleased(e: MouseEvent) {
                        val start = dragStart ?: return
                        dragStart = null
                        val rect = normalizeRectangle(start, e.point)
                        if (rect.width < 8 || rect.height < 8) return // a click cancels nothing yet
                        selection.setBounds(rect)
                        repaint()
                        val picked = Rectangle(rect.x + bounds.x, rect.y + bounds.y, rect.width, rect.height)
                        dispose()
                        onPicked(picked)
                    }
                })
                addKeyListener(object : KeyAdapter() {
                    override fun keyPressed(e: KeyEvent) {
                        if (e.keyCode == KeyEvent.VK_ESCAPE) dispose()
                    }
                })
                isFocusable = true
            }
        }
        overlay.bounds = bounds
        overlay.isVisible = true
        overlay.requestFocus()
    }

    /** §63 «отдельное приложение»: pick one of the visible top-level windows. */
    private fun pickApplication(onPicked: (ShareSurface.Application) -> Unit) {
        val windows = ScreenCapture().listWindows().filter { !it.title.startsWith("Pupu Watch") }
        if (windows.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Нет окон для показа", "Приложение", JOptionPane.WARNING_MESSAGE)
            return
        }
        val model = DefaultListModel<ShareWindow>().apply { windows.forEach(::addElement) }
        val list = JList(model).apply {
            visibleRowCount = minOf(windows.size, 12)
            selectionMode = ListSelectionModel.SINGLE_SELECTION
        }
        val result = JOptionPane.showConfirmDialog(
            this,
            JScrollPane(list),
            "Какое окно показывать?",
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE,
        )
        if (result != JOptionPane.OK_OPTION) return
        val selected = list.selectedValue ?: return
        onPicked(ShareSurface.Application(selected.handle, selected.title))
    }

    private fun normalizeRectangle(a: Point, b: Point): Rectangle = Rectangle(
        minOf(a.x, b.x),
        minOf(a.y, b.y),
        abs(a.x - b.x),
        abs(a.y - b.y),
    )

    private fun renderQueue(items: List<PlaybackQueueItem>) {
        val signature = items.joinToString("|") { it.id }
        if (signature == renderedQueueSignature) return
        renderedQueueSignature = signature
        queueModel.clear()
        items.forEach(queueModel::addElement)
    }

    private fun renderSuggestions(items: List<PlaybackSuggestion>) {
        val signature = items.joinToString("|") { it.id }
        if (signature == renderedSuggestionSignature) return
        renderedSuggestionSignature = signature
        suggestionModel.clear()
        items.forEach(suggestionModel::addElement)
    }

    private fun startFromUrlField() {
        val url = urlField.text.trim()
        if (url.isNotEmpty()) controller.startPlayback(url)
    }

    /**
     * §58 «Открыть сайт»: publish the URL as a PAGE source — viewers then watch this device's
     * page as frames over the direct channel instead of loading it themselves.
     */
    private fun openSiteFromUrlField() {
        val raw = urlField.text.trim()
        if (raw.isEmpty()) return
        val url = if (raw.contains("://")) raw else "https://$raw"
        controller.startPlayback(url, render = PlaybackRender.PAGE)
    }

    /**
     * Shares a video file from this machine with the room (master-spec §121): the file stays here
     * and viewers stream it straight from us — the room server never sees a byte of it.
     */
    private fun pickLocalFile() {
        val transport = controller.state().activeTransport
        if (transport == ActiveTransport.NONE) {
            JOptionPane.showMessageDialog(this, "Сначала войдите в комнату", "Локальный файл", JOptionPane.WARNING_MESSAGE)
            return
        }
        val chooser = JFileChooser().apply {
            dialogTitle = "Выберите видеофайл"
            fileFilter = FileNameExtensionFilter(
                "Видеофайлы (mp4, webm, mkv, avi, mov, m4v, ts, m4a, mp3)",
                "mp4", "webm", "mkv", "avi", "mov", "m4v", "ts", "m4a", "mp3",
            )
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile ?: return
        if (!file.isFile) {
            JOptionPane.showMessageDialog(this, "Файл не найден или недоступен", "Локальный файл", JOptionPane.WARNING_MESSAGE)
            return
        }
        val source = FileMediaSource(file)
        controller.startLocalFilePlayback(source, file.name, source.contentType)
    }

    private fun addQueueFromField() {
        val url = queueUrlField.text.trim()
        if (url.isNotEmpty()) controller.addToPlaybackQueue(url)
    }

    private fun suggestFromField() {
        val url = suggestUrlField.text.trim()
        if (url.isNotEmpty()) controller.suggestPlayback(url)
    }

    private fun togglePlayPause() {
        val source = controller.state().playback?.source ?: return
        val desired = !source.playing
        // The owner's player position is the ground truth at the moment of the press: send it
        // with the command so the room adopts it (no extrapolation drift → no seek-back for
        // anyone), and apply the intent locally right away so the press is never a no-op while
        // the round-trip is in flight (a delayed toggle made users press twice).
        val localPosMs = currentLocalPositionMs().coerceAtLeast(0L)
        controller.playbackCommand(if (desired) "play" else "pause", positionMs = localPosMs)
        playbackSyncGuardUntil = System.currentTimeMillis() + SYNC_GUARD_MS
        if (fxOwnsVideo()) {
            val player = mediaPlayer
            if (player != null) Platform.runLater {
                runCatching { if (desired) player.play() else player.pause() }
            }
        } else if (webOwnsVideo()) {
            browserEngine.applyState(desired, localPosMs, source.rate)
        }
    }

    /** Live position of this device's own player (the truth at the moment of a user action). */
    private fun currentLocalPositionMs(): Long = when {
        fxOwnsVideo() -> mediaPlayer?.currentTime?.toMillis()?.toLong() ?: lastDisplayPositionMs
        webOwnsVideo() -> browserEngine.latestState.positionMs.takeIf { it > 0 } ?: lastDisplayPositionMs
        else -> lastDisplayPositionMs
    }

    /**
     * The picked speed: applied to the local player right away (the press is never a no-op while
     * the round-trip is in flight) and sent to the room unless it is already there. The old
     * guard compared the combo against itself — [rateCombo] is the widget the listener fires on,
     * so the delta was always zero and the command never left this device.
     */
    private fun applyRate(rate: Double) {
        if (fxOwnsVideo()) {
            val player = mediaPlayer
            if (player != null) Platform.runLater {
                runCatching { player.rate = rate }
            }
        } else if (webOwnsVideo()) {
            val playing = controller.state().playback?.source?.playing
            // Rate only: sending a position as well made the page seek whenever the local
            // extrapolation drifted more than 1.5 s from its own clock, so changing speed
            // visibly jumped the video.
            if (playing != null) browserEngine.applyState(playing, currentLocalPositionMs(), rate, seek = false)
        }
        val roomRate = controller.state().playback?.source?.rate
        if (roomRate != null && abs(roomRate - rate) > 0.01) {
            controller.playbackCommand("rate", rate = rate)
        }
    }

    /**
     * Swaps in a video card and nudges its heavyweight surface. Both the JFXPanel (JavaFX) and
     * the CEF widget start at 0×0 inside the CardLayout: their native sides can then paint
     * nothing — audio plays over a frozen picture — until something forces a layout. A window
     * resize or a user seek used to be the only such triggers; this makes the swap itself one.
     */
    private fun showVideoCard(card: String) {
        currentCard = card
        videoCards.show(videoContainer, card)
        if (card == "SITE") browserEngine.onSiteCardShown()
        nudgeVideoSurface(0)
    }

    private fun nudgeVideoSurface(attempt: Int) {
        if (shutdownDone) return
        fxPanel.revalidate()
        fxPanel.repaint()
        videoContainer.revalidate()
        videoContainer.repaint()
        // The FX scene reports its size only after a layout pass re-fires the fit listeners.
        Platform.runLater { runCatching { fxRoot.requestLayout() } }
        val sized = fxPanel.width > 0 && fxPanel.height > 0
        if (sized && attempt > 0) return
        if (attempt < 8) {
            Timer(300) { nudgeVideoSurface(attempt + 1) }.apply { isRepeats = false; start() }
        }
    }

    private fun loadMedia(url: String, provider: PlaybackProvider, playWhenReady: Boolean, positionMs: Long, rate: Double) {
        unloadMedia()
        loadedUrl = url
        activeEngine = provider
        youtubeCaptionsCheck.isVisible = provider == PlaybackProvider.YOUTUBE
        youtubeCaptionsCheck.isSelected = playerPrefs.youtubeCaptions
        when (provider) {
            PlaybackProvider.DIRECT -> {
                showVideoCard("FX")
                val mediaUrl = PlaybackProviders.directUrl(url) ?: url
                startFxPlayer(url, mediaUrl, positionMs, playWhenReady, rate) {
                    if (loadedUrl == url) {
                        loadedUrl = null
                        sourceLabel.text = "Не удалось открыть источник — попробуйте ссылку другого типа"
                    }
                }
            }
            PlaybackProvider.YOUTUBE -> loadYoutubeNative(url, playWhenReady, positionMs, rate)
            else -> {
                showVideoCard("BROWSER")
                if (!startWebVideo(url, playWhenReady, positionMs, rate)) loadedUrl = null
            }
        }
    }

    /**
     * Hands a URL to the JavaFX player with the room's position/play state/rate already applied.
     * [sourceUrl] is the room URL being played: a player created after its source moved on
     * (or was stopped) is dropped instead of being attached to the stage.
     */
    private fun startFxPlayer(
        sourceUrl: String,
        mediaUrl: String,
        positionMs: Long,
        playWhenReady: Boolean,
        rate: Double,
        onFailure: () -> Unit,
    ) {
        Platform.runLater {
            if (loadedUrl != sourceUrl) return@runLater
            runCatching {
                val player = MediaPlayer(Media(mediaUrl))
                player.setOnReady {
                    if (mediaPlayer !== player) return@setOnReady
                    if (positionMs > 0) player.seek(javafx.util.Duration.millis(positionMs.toDouble()))
                    runCatching { player.rate = rate }
                    if (playWhenReady) player.play() else player.pause()
                }
                player.setOnError { SwingUtilities.invokeLater { onFailure() } }
                player.isMute = playerPrefs.muted
                player.volume = playerPrefs.normalizedVolume() / 100.0
                mediaView.mediaPlayer = player
                mediaPlayer = player
            }.onFailure { SwingUtilities.invokeLater { onFailure() } }
        }
    }

    /**
     * Native YouTube: the stream is extracted on this device (client-side, so the googlevideo
     * URL is bound to this viewer's IP) and played by JavaFX Media. While extracting, the label
     * says so; on failure (or when YouTube offers no progressive stream) the embed player takes
     * over — the room URL plays there as before.
     */
    private fun loadYoutubeNative(url: String, playWhenReady: Boolean, positionMs: Long, rate: Double) {
        val token = youtubeLoadToken + 1
        youtubeLoadToken = token
        youtubeResolving = true
        nativeYoutube = false
        nativeYoutubeSubtitles = emptyList()
        sourceLabel.text = "YouTube: извлекаю поток…"
        youtubeResolverExecutor.execute {
            val resolved = runCatching { YouTubeStreamResolver.resolve(url) }.getOrNull()
            val errorMessage = resolved?.errorMessage
            // JavaFX Media plays progressive MP4 only — no DASH demuxing, HLS is not reliable on
            // Windows — so the muxed stream is the only one handed to the native player.
            val mediaUrl = resolved?.bestProgressive()?.url
            nativeYoutubeHls = resolved?.hlsUrl
            SwingUtilities.invokeLater {
                if (token != youtubeLoadToken || loadedUrl != url) return@invokeLater
                youtubeResolving = false
                // Extraction takes seconds: re-read the room state, position/play/rate may have
                // moved while this device was resolving the stream.
                val current = controller.state().playback?.source?.takeIf { it.url == url }
                val startPosMs = current?.let { extrapolatedPositionMs(it) } ?: positionMs
                val startPlaying = current?.playing ?: playWhenReady
                val startRate = current?.rate ?: rate
                if (mediaUrl == null) {
                    val hls = resolved?.hlsUrl
                    if (hls != null) {
                        // No progressive MP4, but YouTube serves its own HLS manifest: play it
                        // through the page's hls adapter. The embed player would refuse the video
                        // outright when the owner disabled embedding ("playback on other websites
                        // has been disabled by the video owner").
                        sourceLabel.text = "YouTube: нет прямого MP4 — играю HLS-поток"
                        showVideoCard("BROWSER")
                        youtubeHlsActive = true
                        startWebHls(hls, startPlaying, startPosMs, startRate)
                        if (controller.playerPreferences().youtubeCaptions) applyNativeYoutubeCaptions(true)
                        return@invokeLater
                    }
                    sourceLabel.text = errorMessage ?: "YouTube: нет прямого потока — встраиваю плеер"
                    showVideoCard("BROWSER")
                    startWebVideo(url, startPlaying, startPosMs, startRate)
                    return@invokeLater
                }
                nativeYoutube = true
                youtubeHlsActive = false
                nativeYoutubeSubtitles = resolved.subtitles
                showVideoCard("FX")
                if (current != null) {
                    sourceLabel.text =
                        "Ведёт: ${current.ownerNickname} · youtube · ${current.title ?: current.url}"
                }
                startFxPlayer(url, mediaUrl, startPosMs, startPlaying, startRate) {
                    handleFxFailure(url, errorMessage)
                }
                if (controller.playerPreferences().youtubeCaptions) applyNativeYoutubeCaptions(true)
            }
        }
    }

    /**
     * A failed JavaFX stream: YouTube retries through its own HLS manifest (the room URL is
     * still valid there and the embed player may be disabled by the owner), other sources report
     * the failure like the old load did.
     */
    private fun handleFxFailure(url: String, hint: String?) {
        if (loadedUrl != url) return
        val provider = activeEngine
        val youtubeSubtitles = nativeYoutubeSubtitles
        youtubeLoadToken++
        youtubeResolving = false
        nativeYoutube = false
        nativeYoutubeSubtitles = emptyList()
        clearSourceSubtitleTracks()
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) Platform.runLater { runCatching { player.stop(); player.dispose() } }
        when (provider) {
            PlaybackProvider.YOUTUBE -> {
                val current = controller.state().playback?.source?.takeIf { it.url == url }
                val hls = nativeYoutubeHls
                if (hls != null) {
                    // The MP4 could not be played by JavaFX, but YouTube's own HLS manifest is
                    // still available: keep the video in-app instead of the embed player, which
                    // refuses the video when the owner disabled embedding.
                    sourceLabel.text = hint ?: "Не удалось открыть MP4 — играю HLS-поток"
                    showVideoCard("BROWSER")
                    youtubeHlsActive = true
                    nativeYoutubeSubtitles = youtubeSubtitles
                    startWebHls(hls, current?.playing ?: true, current?.let { extrapolatedPositionMs(it) } ?: 0L, current?.rate ?: 1.0)
                    if (controller.playerPreferences().youtubeCaptions) applyNativeYoutubeCaptions(true)
                } else {
                    sourceLabel.text = hint ?: "Не удалось открыть поток — встраиваю плеер"
                    showVideoCard("BROWSER")
                    startWebVideo(
                        url,
                        current?.playing ?: true,
                        current?.let { extrapolatedPositionMs(it) } ?: 0L,
                        current?.rate ?: 1.0,
                    )
                }
            }
            PlaybackProvider.DIRECT -> {
                loadedUrl = null
                sourceLabel.text = "Не удалось открыть источник — попробуйте ссылку другого типа"
            }
            else -> {}
        }
    }

    /** Hands an already-resolved YouTube HLS manifest to the embedded page's hls adapter. */
    private fun startWebHls(hls: String, playWhenReady: Boolean, positionMs: Long, rate: Double): Boolean {
        // Same preconditions as startWebVideo: CEF drops loadURL until the card is on screen,
        // and the viewer-local sound must reach the page before the stream boots.
        browserEngine.onCardShown()
        applySound()
        browserEngine.loadHls(hls, playWhenReady, positionMs, rate)
        return true
    }

    /** Boots the embedded player page (YouTube embed fallback / RuTube / VK). */
    private fun startWebVideo(url: String, playWhenReady: Boolean, positionMs: Long, rate: Double): Boolean {
        val ref = PlaybackProviders.videoRef(url)
        if (ref == null) {
            sourceLabel.text = "Не удалось распознать видео по ссылке"
            return false
        }
        // CEF silently drops loadURL until the component is inside a visible window;
        // the BROWSER card starts hidden in CardLayout, so tell the engine it is now on
        // screen before requesting the first web video.
        browserEngine.onCardShown()
        // Viewer-local sound and YouTube captions are pushed before the first video load
        // so a freshly booted adapter boots with them already applied.
        applySound()
        browserEngine.setCaptions(playerPrefs.youtubeCaptions)
        browserEngine.loadVideo(ref, playWhenReady, positionMs, rate)
        return true
    }

    /** Applies the «Субтитры YouTube» toggle to the native player (source captions, §69). */
    private fun applyNativeYoutubeCaptions(enabled: Boolean) {
        if (!enabled) {
            clearSourceSubtitleTracks()
            return
        }
        val subtitles = nativeYoutubeSubtitles
        if (subtitles.isEmpty()) return
        val token = youtubeLoadToken
        youtubeResolverExecutor.execute {
            val tracks = subtitles.mapNotNull { track ->
                runCatching {
                    val vtt = YouTubeStreamResolver.fetchVtt(track.vttUrl)
                    Subtitles.parse("${track.label}.vtt", vtt)
                }.getOrNull()
            }.map { it.copy(id = SOURCE_TRACK_PREFIX + it.id) }
            SwingUtilities.invokeLater {
                if (token != youtubeLoadToken || !(nativeYoutube || youtubeHlsActive)) return@invokeLater
                replaceSourceSubtitleTracks(tracks)
            }
        }
    }

    private fun unloadMedia() {
        loadedUrl = null
        activeEngine = null
        youtubeLoadToken++
        youtubeResolving = false
        nativeYoutube = false
        youtubeHlsActive = false
        nativeYoutubeHls = null
        nativeYoutubeSubtitles = emptyList()
        youtubeCaptionsCheck.isVisible = false
        clearSourceSubtitleTracks()
        val player = mediaPlayer
        mediaPlayer = null
        if (player != null) Platform.runLater { runCatching { player.stop(); player.dispose() } }
        browserEngine.unload()
        videoCards.show(videoContainer, "EMPTY")
    }

    private fun syncMedia(source: PlaybackSource) {
        // While the user drags the timeline, every room position is by definition stale —
        // syncing to it used to yank the picture back to the pre-drag position mid-drag.
        if (scrubbing) return
        // While a local user action is in flight, the authoritative state that arrives may
        // still be the pre-action one — syncing to it used to rewind the video.
        if (System.currentTimeMillis() < playbackSyncGuardUntil) return
        val expected = extrapolatedPositionMs(source)
        when {
            fxOwnsVideo() -> {
                val player = mediaPlayer ?: return
                Platform.runLater {
                    runCatching {
                        when {
                            source.playing && player.status != MediaPlayer.Status.PLAYING -> player.play()
                            !source.playing && player.status == MediaPlayer.Status.PLAYING -> player.pause()
                        }
                        val actual = player.currentTime.toMillis().toLong()
                        if (abs(actual - expected) > 1_500) {
                            player.seek(javafx.util.Duration.millis(expected.toDouble()))
                        }
                        if (abs(player.rate - source.rate) > 0.01) player.rate = source.rate
                    }
                }
            }
            webOwnsVideo() -> browserEngine.applyState(source.playing, expected, source.rate)
            else -> {}
        }
    }

    private fun extrapolatedPositionMs(source: PlaybackSource): Long {
        if (!source.playing) return source.positionMs
        val localNow = System.currentTimeMillis()
        val serverNow = source.anchorAtMs + serverOffsetMs
        val elapsed = (localNow - serverNow).coerceAtLeast(0L)
        return (source.positionMs + (elapsed * source.rate).toLong()).coerceAtLeast(0L)
    }

    private fun currentDurationMs(): Long? = when {
        fxOwnsVideo() -> mediaPlayer?.media?.duration?.toMillis()?.toLong()?.takeIf { it > 0 }
        webOwnsVideo() -> browserEngine.latestState.durationMs.takeIf { it > 0 }
        else -> null
    }

    /** Slider value → milliseconds; permille math only until the first rescale to the ms range. */
    private fun sliderTargetMs(value: Int): Long? {
        sliderDurationMs.takeIf { it > 0 }?.let { return value.toLong().coerceIn(0L, it) }
        val durationMs = currentDurationMs()?.takeIf { it > 0 } ?: return null
        return (durationMs * value.toLong()) / 1_000L
    }

    /**
     * Live drag preview: the picture follows the thumb while the user drags (throttled — JavaFX
     * seeks are cheap, the web path hops through the page) instead of only on release. The
     * authoritative command still goes out once, on release, exactly as before.
     */
    private fun previewScrub(sliderValue: Int) {
        val positionMs = sliderTargetMs(sliderValue) ?: return
        lastDisplayPositionMs = positionMs
        timeLabel.text = "${formatTime(positionMs)} / ${formatTime(currentDurationMs() ?: 0L)}"
        val now = System.currentTimeMillis()
        val interval = if (fxOwnsVideo()) 150L else 350L
        if (now - lastScrubPreviewAt < interval) return
        lastScrubPreviewAt = now
        applyLocalSeek(positionMs)
    }

    private fun applyLocalSeek(positionMs: Long) {
        if (fxOwnsVideo()) {
            val player = mediaPlayer ?: return
            Platform.runLater { runCatching { player.seek(javafx.util.Duration.millis(positionMs.toDouble())) } }
        } else if (webOwnsVideo()) {
            browserEngine.seekTo(positionMs)
        }
    }

    /**
     * The slider measures milliseconds, so the thumb moves as smoothly as the video really is
     * (1000 permille steps jumped whole seconds on long videos). The scale is rebuilt whenever
     * the duration becomes known or changes, carrying the current thumb position over.
     */
    private fun rescalePositionSlider(durationMs: Long) {
        val oldMax = positionSlider.maximum.toLong().coerceAtLeast(1L)
        val carried = ((positionSlider.value.toLong() * durationMs) / oldMax).toInt()
        sliderDurationMs = durationMs
        positionSlider.maximum = durationMs.toInt().coerceAtLeast(1)
        positionSlider.value = carried.coerceIn(0, positionSlider.maximum)
    }

    private fun updatePositionUi() {
        val source = controller.state().playback?.source ?: run {
            updateSubtitleOverlay(lastDisplayPositionMs)
            return
        }
        var positionMs = extrapolatedPositionMs(source)
        var durationMs: Long? = null
        when {
            fxOwnsVideo() -> {
                val player = mediaPlayer
                durationMs = player?.media?.duration?.toMillis()?.toLong()?.takeIf { it > 0 }
                positionMs = when {
                    player == null -> extrapolatedPositionMs(source)
                    player.status == MediaPlayer.Status.PLAYING || player.status == MediaPlayer.Status.PAUSED ->
                        player.currentTime.toMillis().toLong()
                    else -> extrapolatedPositionMs(source)
                }
            }
            webOwnsVideo() -> {
                browserEngine.refreshState()
                val state = browserEngine.latestState
                positionMs = if (state.hasVideo) state.positionMsNow() else extrapolatedPositionMs(source)
                durationMs = state.durationMs.takeIf { it > 0 }
            }
            else -> {}
        }
        lastDisplayPositionMs = if (scrubbing) lastDisplayPositionMs else positionMs
        // While the thumb is dragged the label/subtitles follow the drag target (set by
        // previewScrub), not the video — the tick used to overwrite them with the old position.
        val displayMs = if (scrubbing) lastDisplayPositionMs else positionMs
        if (!scrubbing && durationMs != null && durationMs > 0) {
            if (sliderDurationMs != durationMs) rescalePositionSlider(durationMs)
            positionSlider.value = displayMs.coerceIn(0L, sliderDurationMs).toInt()
        }
        timeLabel.text = "${formatTime(displayMs)} / ${formatTime(durationMs ?: 0L)}"
        updateSubtitleOverlay(displayMs)
        syncQualityUi()
    }

    private fun formatTime(millis: Long): String {
        val totalSeconds = (millis / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "$minutes:${seconds.toString().padStart(2, '0')}"
    }

    private fun <T> simpleRenderer(text: (T) -> String): DefaultListCellRenderer = object : DefaultListCellRenderer() {
        @Suppress("UNCHECKED_CAST")
        override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
            val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
            if (value != null) c.text = text(value as T)
            c.border = EmptyBorder(3, 6, 3, 6)
            return c
        }
    }
}
