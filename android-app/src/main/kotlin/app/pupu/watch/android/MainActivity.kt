package app.pupu.watch.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.util.Rational
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import app.pupu.watch.client.*
import app.pupu.watch.client.youtube.YouTubeStreamResolver
import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.chat.ChatLimits
import app.pupu.watch.core.chat.ChatMessage
import app.pupu.watch.core.chat.ChatMessageKind
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.playback.AudioMixer
import app.pupu.watch.core.playback.AudioStreamSpec
import app.pupu.watch.core.playback.HlsRelay
import app.pupu.watch.core.playback.PageMask
import app.pupu.watch.core.playback.PageMaskState
import app.pupu.watch.core.playback.PlaybackProvider
import app.pupu.watch.core.playback.PlaybackProviders
import app.pupu.watch.core.playback.PlaybackQueueItem
import app.pupu.watch.core.playback.PlaybackRender
import app.pupu.watch.core.playback.PlaybackSource
import app.pupu.watch.core.playback.PlaybackState
import app.pupu.watch.core.playback.PlaybackSuggestion
import app.pupu.watch.core.playback.PupuPlayerPage
import app.pupu.watch.core.playback.StreamResolver
import app.pupu.watch.core.playback.SubtitleAppearance
import app.pupu.watch.core.playback.SubtitlePosition
import app.pupu.watch.core.playback.SubtitleTrack
import app.pupu.watch.core.playback.Subtitles
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.lan.DiscoveredLanRoom
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomVisibility
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** Host of [PupuPlayerPage.BASE_URL]; its `/hls.js` and `/hls` endpoints are answered in-process. */
private val PAGE_HOST = Uri.parse(PupuPlayerPage.BASE_URL).host.orEmpty()

/** Same-origin HLS prefix handed to the page; requests for it are served by [HlsRelay]. */
private val HLS_PROXY_PREFIX = HlsRelay.prefix(PupuPlayerPage.BASE_URL)

/** Stage-1 Android shell. Media, screen capture and background service arrive in later stages. */
class MainActivity : Activity() {
    private lateinit var controller: RoomClientController
    private lateinit var status: TextView
    /** Button beside [status]; enabled only while a room is active. */
    private lateinit var refreshButton: Button
    /** One-line room header pinned above the player (title + code); the full card lives in the scroll. */
    private lateinit var roomHeader: TextView
    private lateinit var roomCard: LinearLayout
    private lateinit var roomTitle: TextView
    private lateinit var roomCodeLine: TextView
    private lateinit var roomMeta: TextView
    private lateinit var primaryActions: LinearLayout
    private lateinit var localRooms: LinearLayout
    private lateinit var participants: LinearLayout
    private lateinit var requests: LinearLayout
    private lateinit var lanSectionTitle: TextView
    private lateinit var participantsSectionTitle: TextView
    private lateinit var requestsSectionTitle: TextView
    private lateinit var chatSectionTitle: TextView
    private lateinit var localRoomsScroll: View
    private lateinit var participantsScroll: View
    private lateinit var requestsScroll: View
    private lateinit var chatScroll: View
    private lateinit var chatMessagesScroll: ScrollView
    private lateinit var emptyHint: TextView
    private lateinit var chatMessages: LinearLayout
    private lateinit var chatInput: EditText
    private var renderedChatIds: List<String> = emptyList()
    private val chatBitmapCache = mutableMapOf<String, Bitmap?>()
    private lateinit var playbackSectionTitle: TextView
    private lateinit var playbackScroll: View

    /** Native player surface (ExoPlayer) for DIRECT streams and client-resolved YouTube. */
    private lateinit var playerView: PlayerView
    private var exoPlayer: ExoPlayer? = null

    /** Source URL currently owned by the native player; null while a web provider owns the picture. */
    private var nativeLoadedUrl: String? = null

    /** True while the native player owns (or is about to own) the picture. */
    private var nativeModeActive = false

    /** Cancels an in-flight YouTube extraction when the source or player mode changes. */
    private var nativeLoadToken = 0
    private lateinit var playbackSourceLabel: TextView
    private lateinit var playbackUrlRow: LinearLayout
    /** §62: masks passwords/payment inputs in outgoing frames; shown only while we own a site. */
    private lateinit var maskInputsCheck: CheckBox
    private lateinit var playbackControlRow: LinearLayout
    private lateinit var playbackUrlInput: EditText
    private lateinit var playbackPlayPause: Button
    private lateinit var playbackClaim: Button
    private lateinit var playbackSeek: SeekBar
    private lateinit var playbackTimeLabel: TextView
    private lateinit var playbackQueueList: LinearLayout
    private lateinit var playbackQueueInput: EditText
    private lateinit var playbackSuggestionsList: LinearLayout
    private lateinit var playbackSuggestInput: EditText
    private var playbackLoadedUrl: String? = null
    /**
     * Разность локальных и серверных часов. Считается ровно один раз — в момент прихода нового
     * состояния воспроизведения: пересчёт на каждом рендере добавлял к разности возраст снимка,
     * экстраполяция замирала на позиции снимка, и любое обновление UI (например, отправка
     * сообщения в чат) уводило видео назад к этой застывшей позиции.
     */
    private var playbackServerOffsetMs: Long = 0L
    private var playbackServerOffsetState: PlaybackState? = null
    private var playbackScrubbing = false
    /** Drag target shown in the time label/subtitles while scrubbing (the tick reads it back). */
    private var scrubTargetPositionMs = 0L
    /** Throttles the live drag preview; the authoritative room command still goes on release. */
    private var scrubPreviewAt = 0L
    @Volatile private var playbackSyncGuardUntil = 0L
    private var playbackProvider: PlaybackProvider? = null
    private var playbackVideoContainer: FrameLayout? = null

    /** YouTube caption tracks of the currently extracted video (for the YT-суб toggle). */
    private var nativeYoutubeSubtitles: List<app.pupu.watch.client.youtube.YouTubeSubtitleTrack> = emptyList()
    /**
     * HLS manifest extracted alongside the progressive MP4. When ExoPlayer rejects the MP4, the
     * native player retries this manifest before the embed fallback — the embed is what refuses
     * the video when the owner disabled embedding ("playback on other websites has been
     * disabled"), so it must stay the last resort, as on desktop.
     */
    private var nativeYoutubeHls: String? = null
    /** True once [nativeYoutubeHls] was already retried for the current source (no loop). */
    private var nativeYoutubeHlsTried = false
    private var playbackWebView: WebView? = null
    private var webPageReady = false
    private var pendingWebLoad: String? = null
    private var webLoadToken = 0
    private val streamResolverExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "pupu-stream-resolver").apply { isDaemon = true }
    }
    private var webPositionMs: Long = 0L
    private var webDurationMs: Long = 0L
    private var selectedQueueItemId: String? = null
    private var selectedSuggestionId: String? = null
    private var renderedQueueSignature: String? = null
    private var renderedSuggestionSignature: String? = null
    private lateinit var subtitleView: TextView
    private lateinit var playbackMute: Button
    private lateinit var playbackVolume: SeekBar
    private lateinit var playbackSubtitleToggle: Button
    private lateinit var playbackYtCaptions: Button
    private lateinit var playbackFullscreen: Button
    private lateinit var playbackQualityLabel: TextView
    private lateinit var playbackQualitySpinner: Spinner
    private lateinit var playbackQualityAdapter: ArrayAdapter<String>
    private var playbackQualitySignature: String? = null
    private var updatingPlaybackQuality = false
    private data class WebQualityLevel(val level: Int, val height: Int, val bitrate: Int)
    private lateinit var audioManager: AudioManager
    private val subtitleTracks = mutableListOf<SubtitleTrack>()
    private var activeSubtitleIndex = -1
    @Volatile private var lastSubtitlePositionMs: Long = 0L
    private var fullscreenOn = false
    private val playbackUiHandler = Handler(Looper.getMainLooper())
    private val playbackPositionTick = object : Runnable {
        override fun run() {
            updatePlaybackPositionUi()
            // 250ms: with 500 the thumb visibly stepped between page pushes.
            playbackUiHandler.postDelayed(this, 250)
        }
    }
    // §122 (plan slice 3/4): the owner's site browser, the page capture loop and the viewer's
    // frame surface.
    private var siteWebView: WebView? = null
    private var siteFrameView: ImageView? = null
    private var siteStatusView: TextView? = null
    private var loadedSiteUrl: String? = null
    private var siteSourceOwned = false
    @Volatile private var siteMaskState: PageMaskState? = null
    @Volatile private var siteMaskChangedAtMs = 0L
    private var lastCaptureWidth = 0
    private var lastCaptureHeight = 0

    // §124 разрез 5 (плитка Android): the adaptive tile board and the owner-side capture
    // of N PAGE-stream browsers (the boundary deferred from разрез 4б).
    private var tileBoard: TileBoardView? = null
    private var tilesButton: Button? = null

    /** §81.1 (разрез 2): standard picture-in-picture — the window shrinks to the video. */
    private var pipButton: Button? = null
    private var pipActive = false

    /** Chrome hidden on entering PiP — restored verbatim (rows have conditional visibility). */
    private var pipHidden: List<Pair<View, Int>> = emptyList()

    /** §126 (разрез 4): the emoji layer inside the video container (topmost child). */
    private var reactionOverlay: FrameLayout? = null

    /** §81.2 (разрез 3): the bubble «поверх приложений» — its own window, its own PlayerView
     *  on the process-scoped player (§95); no activity view is ever moved (the reparent ban). */
    private var overlayActive = false
    private var overlayPermissionPending = false
    private var overlayJustAdopted = false
    private var overlayButton: Button? = null
    /** True while the board covers the video area — main card players must stay silent. */
    private var tileModeOn = false
    /** Root layout + the settings scroll — [fitVideoHeight] measures its growth against them. */
    private var rootLayout: LinearLayout? = null
    private var settingsScroll: ScrollView? = null
    /** Stream id → its browser + loaded url; the dock renders these, the tick captures them. */
    private val streamSites = LinkedHashMap<String, android.webkit.WebView>()
    private val streamSiteUrls = mutableMapOf<String, String>()
    private val streamSiteSizes = mutableMapOf<String, Pair<Int, Int>>()
    private lateinit var streamDockRow: LinearLayout
    private lateinit var streamDockLabel: TextView
    // §123 screen share (plan slice 3): the projection itself lives in [ScreenShareService]
    // (process scope, survives rotations); the activity owns the consent flow, the region
    // picker, the share row and the viewer's card.
    private lateinit var shareRow: LinearLayout
    private lateinit var shareStartButton: Button
    private lateinit var shareRegionButton: Button
    private lateinit var shareAppButton: Button
    private lateinit var shareStopButton: Button
    private lateinit var shareStatusLabel: TextView
    private var screenFrameView: ImageView? = null
    private var screenStatusView: TextView? = null
    private var screenCardShown = false
    private var pendingShareAtMs: Long? = null
    private var pickingRegion = false
    private var pendingRegionPick = false

    // §66 (plan slice6а): the audio toggles — the microphone now, the other sources with
    // their own slices. Capture is process-scoped (MicCapture), playback dies with the activity.
    private lateinit var soundRow: LinearLayout
    private lateinit var micCheck: CheckBox
    private lateinit var systemCheck: CheckBox
    private lateinit var appCheck: CheckBox
    private lateinit var audioStatusLabel: TextView
    @Volatile private var micWanted = false
    @Volatile private var systemWanted = false
    @Volatile private var appAudioWanted = false
    private var appAudioUid: Int? = null
    private var suppressAppToggle = false
    private var voiceTrack: AudioTrack? = null
    private val voiceTrackLock = Any()
    private val pageEncodeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pupu-page-jpeg").apply { isDaemon = true }
    }
    private val pageCaptureTick = object : Runnable {
        override fun run() {
            captureSiteFrame()
            captureStreamSites()
            // §124: the main page's cadence AND every own stream's own fps gate — the tick
            // may never run slower than the fastest pump it feeds.
            var delay = controller.pageStreamIntervalMs()
            for (id in streamSites.keys) {
                delay = minOf(delay, controller.streamFrameIntervalMs(id))
            }
            playbackUiHandler.postDelayed(this, delay.coerceAtLeast(33L))
        }
    }
    private var multicastLock: WifiManager.MulticastLock? = null
    private var lanActionAfterPermission: (() -> Unit)? = null
    // Held as a field so onDestroy can unregister it: the controller outlives configuration
    // changes, and a leaked listener keeps rendering into destroyed views forever.
    private val stateListener = ClientStateListener { state -> runOnUiThread { render(state) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Debug builds only: lets the WebRTC capability probe attach DevTools to the player
        // WebView from adb and read `RTCPeerConnection` support straight out of the real engine.
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        super.onCreate(savedInstanceState)
        controller = (lastNonConfigurationInstance as? RoomClientController)
            ?: RoomClientController(filesDir, BackendEndpoints(BuildConfig.PUPU_BACKEND_URL))
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        setContentView(buildUi())
        applySound()
        // §81.2: a rotation left the bubble running — adopt it instead of opening a second one
        // (the activity's own view must not claim the surface back).
        if (liveBubble != null) {
            overlayActive = true
            overlayJustAdopted = true
            playerView.player = null
        }
        controller.addListener(stateListener)
        intent?.dataString?.let { locator -> window.decorView.post { showJoinDialog(locator) } }
        render(controller.state())
        playbackUiHandler.post(playbackPositionTick)
        playbackUiHandler.post(pageCaptureTick)
        // §122 (plan slice 4): the viewer draws what arrives — decode on the frame's thread,
        // only the bitmap swap happens on the UI thread.
        controller.onPageFrame = { jpeg -> handleIncomingPageFrame(jpeg) }
        // §124 (plan slice 5): a reassembled PAGE-stream frame → its tile. Same pattern —
        // decode here (background), swap the bitmap on the UI thread.
        controller.onStreamFrame = { sourceId, jpeg -> handleIncomingStreamFrame(sourceId, jpeg) }
        // §126 (разрез 4): whatever owns the video draws the reaction (see showReaction).
        controller.onReaction = { _, emoji -> runOnUiThread { showReaction(emoji) } }
        // §123 (plan slice 3): same for the sharer's frames.
        controller.onScreenFrame = { jpeg -> handleIncomingScreenFrame(jpeg) }
        // §123 preview: the sharer sees their own output (Discord-style) — same draw path,
        // the frames come from the local capture instead of the channel.
        controller.onScreenPreview = { jpeg -> handleIncomingScreenFrame(jpeg) }
        // §66 (slice6а): decoded shared voice goes to the sound track; the microphone
        // capture lives in MicCapture (process scope, survives rotations).
        controller.onAudioPcm = { pcm -> playSharedVoice(pcm) }
        VoiceSender.controller = controller
        ScreenShareService.controller = controller
        // Prewarm the shared player WebView (page + YouTube IFrame API) so the first
        // YouTube/RuTube/VK video does not wait for WebView init on the critical path.
        window.decorView.post { runCatching { ensurePlayerWebView().visibility = View.GONE } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.dataString?.let(::showJoinDialog)
    }

    override fun onRetainNonConfigurationInstance(): Any = controller

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.bg)
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        rootLayout = root

        root.addView(TextView(this).apply {
            // Build stamp: lets a user confirm the new APK is actually installed.
            text = "Pupu Watch · b${BUILD_STAMP}"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })
        status = TextView(this).apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        // Safety net next to the connection status: reconnection is automatic, but a user who sees
        // «чат/видео не обновляются» can force a health check and a resync without leaving the room.
        refreshButton = smallButton("Обновить") { controller.refreshConnection() }.apply { isEnabled = false }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(8))
            addView(status)
            addView(refreshButton)
        })

        roomHeader = TextView(this).apply {
            visibility = View.GONE
            textSize = 14f
            setTextColor(Ui.accent)
            setPadding(0, dp(2), 0, dp(6))
            setOnClickListener {
                val room = controller.state().room ?: return@setOnClickListener
                copyToClipboard(RoomLocator.displayCode(room.id), "Код комнаты скопирован — отправьте его другу")
            }
        }.also(root::addView)

        roomCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(14)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Ui.card)
            }
        }
        roomTitle = TextView(this).apply {
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }.also(roomCard::addView)
        roomCodeLine = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Ui.accent)
            setPadding(0, dp(6), 0, 0)
            setOnClickListener {
                val room = controller.state().room ?: return@setOnClickListener
                copyToClipboard(RoomLocator.displayCode(room.id), "Код комнаты скопирован — отправьте его другу")
            }
        }.also(roomCard::addView)
        roomMeta = TextView(this).apply {
            textSize = 13f
            setTextColor(Ui.textSecondary)
            setPadding(0, dp(4), 0, 0)
        }.also(roomCard::addView)
        // The full room card and the action buttons live in the scroll below the player (added
        // after the scroll body is built): keeping them pinned above the video pushed the chat
        // input off small screens, where the non-scrolling root made it unreachable.
        primaryActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, dp(4))
        }

        emptyHint = TextView(this).apply {
            text = "Создайте комнату или войдите по коду/ссылке.\nКнопки действий — в меню «⋯»."
            textSize = 14f
            setTextColor(Ui.hint)
            setPadding(0, dp(10), 0, dp(4))
            gravity = Gravity.CENTER
        }
        root.addView(emptyHint)

        val scroll = ScrollView(this)
        settingsScroll = scroll
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        lanSectionTitle = sectionTitle("Комнаты в локальной сети")
        body.addView(lanSectionTitle)
        localRooms = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        participantsSectionTitle = sectionTitle("Участники")
        body.addView(participantsSectionTitle)
        participants = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        requestsSectionTitle = sectionTitle("Запросы на вход")
        body.addView(requestsSectionTitle)
        requests = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)

        // The player lives above the scroll list (not inside it): a fixed 240dp box below the
        // chat made the screen tiny and let the video scroll out of view; now it is pinned at
        // the top of the room screen and sized 16:9 up to ~35% of the display height.
        playbackSectionTitle = sectionTitle("Видео")
        root.addView(playbackSectionTitle)
        val videoContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(240))
            setBackgroundColor(Ui.bg)
        }
        // Must be attached here: without this addView the VideoView/WebView subtree stays
        // detached and nothing ever renders («плеер не видно» on every build before 22.10.2).
        root.addView(videoContainer)
        videoContainer.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            if (right - left > 0) fitVideoHeight()
        }
        videoContainer.post { fitVideoHeight() }
        playbackVideoContainer = videoContainer
        // §124 разрез 5: the tile board OVERLAYS the video area (elevation keeps it on top
        // of runtime-added frame views; it never covers the site browser's rendering —
        // a GONE parent would stop the WebView and freeze the main PAGE stream).
        tileBoard = TileBoardView(
            this,
            onFocused = ::focusTileKey,
            onBackToGrid = ::backFromTileFocus,
            // §41/§43: focus, resize or a load change — the owner and the watch set follow.
            onPrioritiesChanged = { pushRenderedStreams() },
        ).apply {
            visibility = View.GONE
            elevation = dp(6).toFloat()
        }
        videoContainer.addView(
            tileBoard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        // ExoPlayer surface: RESIZE_MODE_FIT letterboxes any aspect inside the black box
        // (replaces the manual VideoView letterbox math).
        playerView = PlayerView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        videoContainer.addView(playerView)
        subtitleView = TextView(this).apply {
            visibility = View.GONE
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        videoContainer.addView(
            subtitleView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM),
        )
        // §126 (разрез 4): the emoji layer — topmost child; Android paints window children in
        // order, so an overlay inside the container works without any heavyweight trick.
        reactionOverlay = FrameLayout(this)
        videoContainer.addView(
            reactionOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        applySubtitleAppearance()
        playbackSourceLabel = TextView(this).apply { text = "Нет активного источника"; textSize = 13f }.also(root::addView)
        playbackUrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        playbackUrlInput = EditText(this).apply {
            hint = "Ссылка: YouTube, RuTube, VK, Google Drive или mp4/webm"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        playbackUrlRow.addView(playbackUrlInput)
        playbackUrlRow.addView(smallButton("Файл") { pickLocalFile() })
        playbackUrlRow.addView(smallButton("Играть") {
            val url = playbackUrlInput.text.toString().trim()
            if (url.isNotEmpty()) controller.startPlayback(url)
        })
        // §58 «Открыть сайт»: publish the URL as a PAGE source — viewers watch this device's
        // page as frames over the direct channel instead of loading it themselves.
        playbackUrlRow.addView(smallButton("Сайт") {
            val raw = playbackUrlInput.text.toString().trim()
            if (raw.isEmpty()) return@smallButton
            val url = if (raw.contains("://")) raw else "https://$raw"
            controller.startPlayback(url, render = PlaybackRender.PAGE)
        })
        // §124: the URL field starts an INDEPENDENT stream — its own tile, its own position.
        // Video links play in the tile's own player, anything else is pumped as a page
        // from this device's browser (разрез 5 — the owner-side WebView dock below).
        playbackUrlRow.addView(smallButton("В плитку") {
            val raw = playbackUrlInput.text.toString().trim()
            if (raw.isEmpty()) {
                playbackSourceLabel.text = "Вставьте ссылку, чтобы запустить поток"
                return@smallButton
            }
            val url = if (raw.contains("://")) raw else "https://$raw"
            controller.startPlaybackStream(url, render = streamRenderFor(url))
            playbackSourceLabel.text = "Отправляю как поток — появится плиткой"
        })
        playbackUrlRow.addView(smallButton("Стоп") { controller.stopPlayback() })
        maskInputsCheck = CheckBox(this).apply {
            text = "Маска"
            isChecked = controller.playerPreferences().pageMaskInputs
            visibility = View.GONE
            setOnCheckedChangeListener { _, checked ->
                controller.updatePlayerPreferences { it.copy(pageMaskInputs = checked) }
            }
        }
        playbackUrlRow.addView(maskInputsCheck)
        playbackClaim = smallButton("Забрать") { controller.claimPlayback() }.apply { visibility = View.GONE }
        playbackUrlRow.addView(playbackClaim)

        // §123 screen share (plan slice 3): consent flow + honest Android limitation.
        shareRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
        }
        shareStartButton = smallButton("Экран") { requestScreenShare(wantRegion = false) }
        shareRegionButton = smallButton("Область") { requestScreenShare(wantRegion = true) }
        shareAppButton = smallButton("Приложение") {
            // §63: Android provides no API to grab another app's window — say it, don't fake it.
            Toast.makeText(this, "На Android доступен только показ всего экрана", Toast.LENGTH_LONG).show()
        }
        shareStopButton = smallButton("Стоп") {
            pendingShareAtMs = null
            ScreenShareService.stop(this)
            runCatching { controller.stopScreenShare() }
        }.apply { visibility = View.GONE }
        shareStatusLabel = TextView(this).apply {
            setTextColor(Color.parseColor(Ui.TEXT))
            textSize = 13f
        }
        shareRow.addView(shareStartButton)
        shareRow.addView(shareRegionButton)
        shareRow.addView(shareAppButton)
        shareRow.addView(shareStopButton)
        shareRow.addView(shareStatusLabel)
        playbackControlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        playbackPlayPause = smallButton("Пауза") { togglePlaybackPlayPause() }.apply { isEnabled = false }
        playbackControlRow.addView(playbackPlayPause)
        playbackSeek = SeekBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    playbackScrubbing = true
                    scrubTargetPositionMs = progress.toLong()
                    // The picture follows the drag locally (throttled — the web path hops
                    // through the page); the room command still goes out once, on release.
                    val now = System.currentTimeMillis()
                    if (now - scrubPreviewAt >= if (nativeModeActive) 150L else 300L) {
                        scrubPreviewAt = now
                        seekActivePlayback(progress.toLong())
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { playbackScrubbing = true }
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    playbackScrubbing = false
                    seekBar?.let {
                        // Guard the room-sync window: an in-flight pre-seek state used to snap
                        // the video back to the old position right after the user picked a new one.
                        playbackSyncGuardUntil = System.currentTimeMillis() + SYNC_GUARD_MS
                        controller.playbackCommand("seek", positionMs = it.progress.toLong())
                        seekActivePlayback(it.progress.toLong())
                    }
                }
            })
        }
        playbackControlRow.addView(playbackSeek)
        playbackTimeLabel = TextView(this).apply { text = "0:00 / 0:00"; textSize = 12f; setPadding(dp(8), 0, 0, 0) }
        playbackControlRow.addView(playbackTimeLabel)
        // §124 разрез 5: «Плитка»/«Фокус» — the same two-state toggle as the desktop
        // transport row; grid ⇄ main screen, a focused tile returns to the grid.
        tilesButton = smallButton("Плитка") { toggleTileMode() }.apply { isEnabled = false }
        playbackControlRow.addView(tilesButton)
        // §81.1 (разрез 2): the standard small-video window — only where the system has it.
        pipButton = smallButton("PiP") { enterPipMode() }.apply {
            visibility = if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        playbackControlRow.addView(pipButton)
        // §81.2 (разрез 3): bubble поверх приложений — permission + native sources only.
        overlayButton = smallButton("Поверх") { enterOverlayMode() }
        playbackControlRow.addView(overlayButton)
        // §126 (разрез 3/4): quick reactions — the «быстрые эмодзи» panel (UI-SCREENS 2.21).
        playbackControlRow.addView(Button(this).apply {
            text = "😀"
            setOnClickListener { anchor ->
                val popup = PopupMenu(this@MainActivity, anchor)
                Reactions.QUICK.forEach { emoji ->
                    popup.menu.add(emoji).setOnMenuItemClickListener {
                        controller.sendReaction(emoji)
                        true
                    }
                }
                popup.show()
            }
        })
        root.addView(playbackControlRow)
        root.addView(playbackUrlRow)
        // §124 разрез 5: the owner's dock of PAGE-stream browsers (desktop 4б's boundary —
        // Android keeps the cells VISIBLE while we own a stream: a GONE/invisible WebView
        // stops rendering and the capture loop would push frozen frames). Each cell clips a
        // full capture-sized WebView, so the corner the owner sees is the live self-preview.
        streamDockLabel = TextView(this).apply {
            text = "Потоки (снимаются):"
            textSize = 13f
            setTextColor(Ui.hint)
            setPadding(0, dp(6), 0, dp(2))
            visibility = View.GONE
        }
        root.addView(streamDockLabel)
        streamDockRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        root.addView(
            android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(streamDockRow)
            },
        )
        root.addView(shareRow)

        // §66 (plan slice6а): the audio toggles — only the microphone ships in this slice;
        // «Системный звук»/«Звук приложения» arrive with their own slices and stay honest
        // until then (§63: as far as the OS allows).
        soundRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            visibility = View.GONE
            addView(TextView(this@MainActivity).apply {
                text = "Звук:"
                setTextColor(Color.parseColor(Ui.TEXT))
            })
            micCheck = CheckBox(this@MainActivity).apply {
                text = "Микрофон"
                setOnCheckedChangeListener { _, checked ->
                    micWanted = checked
                    applyAudioIntent()
                    render(controller.state())
                }
            }
            addView(micCheck)
            systemCheck = CheckBox(this@MainActivity).apply {
                text = "Системный звук"
                setOnCheckedChangeListener { _, checked ->
                    systemWanted = checked
                    applyAudioIntent()
                    render(controller.state())
                }
            }
            addView(systemCheck)
            appCheck = CheckBox(this@MainActivity).apply {
                text = "Звук приложения"
                setOnCheckedChangeListener { _, checked ->
                    if (suppressAppToggle) return@setOnCheckedChangeListener
                    if (checked && appAudioUid == null) {
                        // §66 slice6в: pick whose sound gets shared before the flag is set
                        // (per-UID playback capture needs the choice first).
                        showAppAudioPicker()
                        return@setOnCheckedChangeListener
                    }
                    appAudioWanted = checked
                    applyAudioIntent()
                    render(controller.state())
                }
            }
            addView(appCheck)
            audioStatusLabel = TextView(this@MainActivity).apply {
                setTextColor(Color.parseColor(Ui.TEXT))
                textSize = 13f
            }
            addView(audioStatusLabel)
        }
        root.addView(soundRow)

        // §77 (разрез 5): local reaction settings — включение · размер · прозрачность ·
        // плотность · скорость; applied live (showReaction re-reads them on every call).
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(TextView(this@MainActivity).apply {
                text = "Реакции (§77)"
                textSize = 13f
                setPadding(0, 0, 0, dp(2))
            })
            addView(CheckBox(this@MainActivity).apply {
                text = "Показывать поверх видео"
                isChecked = controller.playerPreferences().reactionsEnabled
                setOnCheckedChangeListener { _, on ->
                    controller.updatePlayerPreferences { it.copy(reactionsEnabled = on) }
                }
            })
            fun reactionRow(
                label: String, from: Int, to: Int,
                read: (PlayerPreferences) -> Int,
                write: (PlayerPreferences, Int) -> PlayerPreferences,
            ) {
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = label
                        textSize = 12f
                        setPadding(0, 0, dp(8), 0)
                    })
                    addView(SeekBar(this@MainActivity).apply {
                        min = from
                        max = to
                        progress = read(controller.playerPreferences())
                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                                if (fromUser) controller.updatePlayerPreferences { write(it, value) }
                            }

                            override fun onStartTrackingTouch(sb: SeekBar?) = Unit

                            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
                        })
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                })
            }
            reactionRow("Размер", 24, 72, { it.reactionsSize }, { p, v -> p.copy(reactionsSize = v) })
            reactionRow("Прозрачность", 30, 100, { it.reactionsOpacity }, { p, v -> p.copy(reactionsOpacity = v) })
            reactionRow("Плотность", 2, 20, { it.reactionsDensity }, { p, v -> p.copy(reactionsDensity = v) })
            reactionRow("Скорость", 1, 5, { it.reactionsSpeed }, { p, v -> p.copy(reactionsSpeed = v) })
        })
        // Chat sits right under the player (bounded 140dp list + input): messages must be
        // visible without digging through the settings/sections scroll below.
        val chatBlock = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        chatSectionTitle = sectionTitle("Чат")
        chatBlock.addView(chatSectionTitle)
        chatMessages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatMessagesScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(120))
            addView(chatMessages)
        }
        chatBlock.addView(chatMessagesScroll)
        val chatRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        chatInput = EditText(this).apply {
            hint = "Сообщение"
            // Explicit single-line: the default multi-line flag makes IMEs show Enter
            // (newline) instead of the Send action, so the keyboard could not send.
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) { sendChatText(); true } else false
            }
        }
        chatRow.addView(chatInput)
        chatRow.addView(smallButton("Отправить") { sendChatText() })
        chatRow.addView(smallButton("Картинка") { showImageDialog() })
        chatBlock.addView(chatRow)
        root.addView(chatBlock)
        // Viewer-local player settings (§119): sound, subtitles, fullscreen.
        val playerRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        playbackMute = smallButton("🔊") { toggleMute() }
        playerRow1.addView(playbackMute)
        playerRow1.addView(TextView(this).apply {
            text = "Громкость"
            textSize = 12f
            setPadding(dp(4), 0, dp(4), 0)
        })
        playbackVolume = SeekBar(this).apply {
            max = 100
            progress = controller.playerPreferences().normalizedVolume()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // Apply live, persist on release: rewriting player.properties on every tick of
                    // the drag is what made the slider feel sticky.
                    liveVolume = progress
                    applySound()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    val value = seekBar?.progress ?: return
                    updatePlayerPrefs { it.copy(volume = value, muted = false) }
                    liveVolume = null
                    applySound()
                }
            })
        }
        playerRow1.addView(playbackVolume)
        // Quality selector (HLS levels arrive with the page's S-state push).
        playbackQualityLabel = TextView(this).apply {
            text = "Качество"
            textSize = 12f
            setPadding(dp(8), 0, dp(4), 0)
            visibility = View.GONE
        }
        playerRow1.addView(playbackQualityLabel)
        playbackQualitySpinner = Spinner(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        playbackQualityAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, mutableListOf("Авто"))
        playbackQualityAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        playbackQualitySpinner.adapter = playbackQualityAdapter
        playbackQualitySpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingPlaybackQuality) return
                playbackWebView?.evaluateJavascript("PupuPlayer.quality(${position - 1})", null)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        playerRow1.addView(playbackQualitySpinner)
        playbackFullscreen = smallButton("Экран") { toggleFullscreen() }
        playerRow1.addView(playbackFullscreen)
        // Viewer settings live in the scroll below the player/chat — the top of the screen
        // keeps only the video, transport and chat.
        body.addView(playerRow1, 0)
        val playerRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        playerRow2.addView(smallButton("Субтитры…") { pickSubtitleFiles() })
        playbackSubtitleToggle = smallButton(subtitleToggleLabel()) { cycleSubtitleTrack() }
        playerRow2.addView(playbackSubtitleToggle)
        playerRow2.addView(smallButton("Сдвиг−") { shiftSubtitles(-500L) })
        playerRow2.addView(smallButton("Сдвиг+") { shiftSubtitles(500L) })
        playerRow2.addView(smallButton("Оформление") { chooseSubtitleStyle() }.apply {
            tooltipText = "Как выглядят субтитры на этом устройстве: Классика / Контраст / Крупно"
        })
        playbackYtCaptions = smallButton("YT-суб") { toggleYoutubeCaptions() }.apply { visibility = View.GONE }
        playerRow2.addView(playbackYtCaptions)
        body.addView(playerRow2, 1)
        body.addView(sectionTitle("Очередь"))
        playbackQueueList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        val queueRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        playbackQueueInput = EditText(this).apply {
            hint = "Ссылка в очередь"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        queueRow.addView(playbackQueueInput)
        queueRow.addView(smallButton("В очередь") {
            val url = playbackQueueInput.text.toString().trim()
            if (url.isNotEmpty()) controller.addToPlaybackQueue(url)
        })
        queueRow.addView(smallButton("Убрать") {
            selectedQueueItemId?.let { controller.removeFromPlaybackQueue(it) }
        })
        queueRow.addView(smallButton("Дальше") { controller.playbackQueueNext() })
        body.addView(queueRow)
        body.addView(sectionTitle("Предложения"))
        playbackSuggestionsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        val suggestRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        playbackSuggestInput = EditText(this).apply {
            hint = "Предложить ссылку"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        suggestRow.addView(playbackSuggestInput)
        suggestRow.addView(smallButton("Предложить") {
            val url = playbackSuggestInput.text.toString().trim()
            if (url.isNotEmpty()) controller.suggestPlayback(url)
        })
        suggestRow.addView(smallButton("Сейчас") {
            selectedSuggestionId?.let { controller.playbackSuggestionAction(it, "play_now") }
        })
        suggestRow.addView(smallButton("Дальше") {
            selectedSuggestionId?.let { controller.playbackSuggestionAction(it, "play_next") }
        })
        suggestRow.addView(smallButton("В очередь") {
            selectedSuggestionId?.let { controller.playbackSuggestionAction(it, "enqueue") }
        })
        suggestRow.addView(smallButton("Отклонить") {
            selectedSuggestionId?.let { controller.playbackSuggestionAction(it, "reject") }
        })
        body.addView(suggestRow)
        // Room card + actions go to the top of the scroll body (see the roomCard note above).
        body.addView(roomCard, 0)
        body.addView(primaryActions, 1)
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        localRoomsScroll = lanSectionTitle
        participantsScroll = participantsSectionTitle
        requestsScroll = requestsSectionTitle
        chatScroll = chatBlock
        playbackScroll = playbackSectionTitle
        return root
    }

    override fun onResume() {
        super.onResume()
        // §81.2: coming back to the app retires the bubble; returning from the permission
        // screen with the grant opens it right away.
        when {
            overlayJustAdopted -> overlayJustAdopted = false
            overlayActive -> exitOverlayMode(false)
            overlayPermissionPending -> {
                overlayPermissionPending = false
                if (Settings.canDrawOverlays(this)) enterOverlayMode()
            }
        }
    }

    private fun render(state: ClientUiState) {
        // §81.2: the bubble carries a native player — a page source (or no source at all)
        // has no surface there, so the mode ends honestly instead of freezing on a still.
        if (overlayActive) {
            val source = state.playback?.source
            if (source == null || source.render == PlaybackRender.PAGE) exitOverlayMode(false)
        }
        renderShareState(state)
        status.text = state.statusText
        refreshButton.isEnabled = state.room != null ||
            state.awaitingApproval ||
            state.activeTransport != ActiveTransport.NONE
        val room = state.room

        if (room == null) {
            roomCard.visibility = View.GONE
            roomHeader.visibility = View.GONE
            emptyHint.visibility = View.VISIBLE
            renderPrimaryActions(inRoom = false)
        } else {
            roomCard.visibility = View.VISIBLE
            roomHeader.visibility = View.VISIBLE
            emptyHint.visibility = View.GONE
            roomTitle.text = room.settings.name
            roomCodeLine.text = "Код: ${RoomLocator.displayCode(room.id)} · нажмите, чтобы скопировать"
            roomHeader.text = "${room.settings.name} · код ${RoomLocator.displayCode(room.id)} · " +
                "${room.participants.size} уч. (нажмите, чтобы скопировать)"
            val flags = listOf(
                room.settings.visibility.name.lowercase(),
                room.settings.accessMode.name.lowercase(),
                "${room.participants.size} уч.",
            ).joinToString(" · ")
            roomMeta.text = if (state.awaitingApproval) "Ожидаем подтверждение владельца" else flags
            renderPrimaryActions(inRoom = true)
        }

        localRoomsScroll.visibility = View.VISIBLE
        localRooms.removeAllViews()
        if (state.localRooms.isEmpty()) {
            localRooms.addView(TextView(this).apply {
                text = "Нет видимых комнат в локальной сети"
                textSize = 13f
                setTextColor(Ui.hint)
            })
        } else {
            state.localRooms.forEach { found ->
                localRooms.addView(button(localRoomLabel(found)) { showLanJoinDialog(found) })
            }
        }

        participantsScroll.visibility = if (room == null) View.GONE else View.VISIBLE
        participants.removeAllViews()
        room?.participants?.values?.sortedBy { it.joinedAtMs }?.forEach { participant ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                val role = when (participant.installationId) {
                    room.primaryOwnerInstallationId -> "владелец"
                    room.temporaryOwnerInstallationId -> "временный владелец"
                    else -> "участник"
                }
                text = "${participant.nickname} · $role"
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (participant.installationId != controller.identity.installationId) {
                row.addView(smallButton("⋯") { showParticipantActionsDialog(participant) })
            }
            participants.addView(row)
        }

        requestsScroll.visibility = if (state.pendingRequests.isEmpty()) View.GONE else View.VISIBLE
        requests.removeAllViews()
        state.pendingRequests.forEach { request ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(this).apply {
                text = request.nickname
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(smallButton("Принять") { controller.approveJoin(request.requestId, true) })
            row.addView(smallButton("Отклонить") { controller.approveJoin(request.requestId, false) })
            requests.addView(row)
        }

        chatScroll.visibility = if (room == null) View.GONE else View.VISIBLE
        val chatIds = state.chatMessages.map { it.id }
        if (chatIds != renderedChatIds) {
            renderedChatIds = chatIds
            chatMessages.removeAllViews()
            state.chatMessages.forEach { message ->
                chatMessages.addView(chatMessageView(message))
            }
            if (state.chatMessages.isNotEmpty()) {
                chatMessagesScroll.post { chatMessagesScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }

        renderPlayback(state)
        renderTiles(state)
    }

    // --- §124 разрез 5: the tile board (Android) ------------------------------------------

    /**
     * Keeps the board in step with the room's sources, tells the controller which
     * PAGE-stream tiles are on screen (frames are only worth a channel for those) and
     * syncs OUR own PAGE-stream browsers in the dock. The tile list itself comes from the
     * shared builder — desktop and Android show the same tiles.
     */
    private fun renderTiles(state: ClientUiState) {
        val board = tileBoard ?: return
        val specs = buildTileSpecs(
            state = state,
            resolveMainUrl = { controller.playableUrl(it) },
            mainPositionMs = { extrapolatedPlaybackPositionMs(it) },
        )
        board.render(specs)
        pushRenderedStreams()
        val me = controller.identity.installationId
        val ownPageStreams = (state.room?.playbackStreams ?: emptyMap())
            .filterValues { it.ownerInstallationId == me && it.source.render == PlaybackRender.PAGE }
        syncStreamSites(ownPageStreams.mapValues { it.value.source.url })
        // The button only promises tiles when the board can actually show something.
        tilesButton?.isEnabled = state.room != null && specs.isNotEmpty()
    }

    private fun toggleTileMode() {
        val board = tileBoard ?: return
        when {
            !tileModeOn -> setTileMode(true)
            board.hasFocusTile -> board.setFocused(null)
            else -> setTileMode(false)
        }
    }

    /** Focus a tile by key; the «main» tile means "back to the main screen" (desktop parity). */
    private fun focusTileKey(key: String) {
        if (key == "main") {
            setTileMode(false)
            return
        }
        tileBoard?.setFocused(key)
        pushRenderedStreams()
    }

    private fun backFromTileFocus() {
        tileBoard?.setFocused(null)
        pushRenderedStreams()
    }

    /** The watched set follows the on-screen FRAME tiles — focus changes it too. */
    private fun pushRenderedStreams() {
        controller.setRenderedStreams(tileBoard?.renderedKeys ?: emptySet())
        // §41 (разрез 7): and so does what each of them deserves on our board.
        pushStreamPriorities()
    }

    /** §41 (разрез 7): the owner pumps each stream at the class THIS board gives it —
     *  after [controller.setRenderedStreams], so every priority lands on an open channel. */
    private fun pushStreamPriorities() {
        val board = tileBoard ?: return
        controller.setStreamPriorities(board.priorities())
    }

    /**
     * §126 (разрез 4): reactions draw over the CURRENT video surface — the emoji layer inside
     * the container for the native player, the page's own overlay (`PupuPlayer.reaction`) for
     * a WebView video (the surface IS the page there; a native view over a WebView would only
     * cover part of it). §77 knobs are re-read per call, so the sliders apply live.
     */
    private fun showReaction(emoji: String) {
        val prefs = controller.playerPreferences()
        if (!prefs.reactionsEnabled) return
        if (nativeModeActive) {
            val overlay = reactionOverlay ?: return
            while (overlay.childCount >= Reactions.densityMax(prefs.reactionsDensity)) {
                overlay.removeViewAt(0)
            }
            val label = TextView(this).apply {
                text = emoji
                textSize = prefs.reactionsSize.toFloat()
                alpha = Reactions.opacity01(prefs.reactionsOpacity)
            }
            overlay.addView(
                label,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START,
                ),
            )
            label.post {
                if (label.parent !== overlay) return@post
                val width = overlay.width
                val height = overlay.height
                val params = label.layoutParams as FrameLayout.LayoutParams
                params.leftMargin = (width * (0.10 + Math.random() * 0.65)).toInt()
                params.bottomMargin = (height * 0.20).toInt()
                label.layoutParams = params
                label.animate()
                    .translationY(-(height * 0.75f))
                    .alpha(0f)
                    .setDuration(Reactions.durationMs(prefs.reactionsSpeed))
                    .withEndAction { overlay.removeView(label) }
                    .start()
            }
        } else {
            playbackWebView?.evaluateJavascript(
                "PupuPlayer.reaction(" +
                    jsQuote(emoji) + "," +
                    prefs.reactionsSize + "," +
                    Reactions.opacity01(prefs.reactionsOpacity) + "," +
                    Reactions.durationMs(prefs.reactionsSpeed).toInt() + "," +
                    Reactions.densityMax(prefs.reactionsDensity) + ")",
                null,
            )
        }
    }

    private fun jsQuote(value: String): String = buildString {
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

    private fun setTileMode(on: Boolean) {
        val board = tileBoard ?: return
        if (tileModeOn == on) return
        tileModeOn = on
        if (on) {
            // The board OVERLAYS the video area: the owner's site browser stays visible to
            // the system (a GONE WebView stops rendering → the main PAGE stream would freeze)
            // and only the players go silent — otherwise the main card and its tile
            // double-play the same source.
            pauseMainCardForTiles()
            playbackVideoContainer?.bringChildToFront(board)
            board.visibility = View.VISIBLE
            board.active = true
        } else {
            board.visibility = View.GONE
            board.active = false
            board.setFocused(null)
            // Nothing on screen may have loaded mid-mode (in-flight YouTube extraction);
            // force render() to rebuild the main card from the room state instead of
            // syncing a card that lost its media.
            if (!nativeModeActive && playbackWebView?.visibility != View.VISIBLE) {
                playbackLoadedUrl = null
            }
        }
        fitVideoHeight()
        tilesButton?.text = if (on) "Фокус" else "Плитка"
        playbackSyncGuardUntil = 0
        // Full re-render: leaving the mode re-loads or re-syncs the main card from the
        // authoritative room state (entering it, conversely, only pauses — no room command).
        render(controller.state())
    }

    private fun pauseMainCardForTiles() {
        val source = controller.state().playback?.source ?: return
        if (nativeModeActive) {
            runCatching { exoPlayer?.pause() }
        } else {
            playbackWebView?.let { web ->
                if (web.visibility == View.VISIBLE) {
                    // Local-only pause: no room command — the room state must not change.
                    web.evaluateJavascript(
                        "PupuPlayer.commands(false,${webPositionMs / 1000.0},${source.rate})",
                        null,
                    )
                }
            }
        }
    }

    /**
     * §81.1 (разрез 2): the standard PiP — the system shrinks the window to 16:9, so only the
     * video may be on screen; everything else is HIDDEN with a snapshot restore (the rows are
     * conditional — dock, hints, tile overlay — a blanket restore would lie about their state).
     * Manual entry only (кнопка) — auto-entry on Home is a separate, live-tested decision.
     */
    private fun enterPipMode() {
        if (pipActive) return
        if (overlayActive) return // the bubble already carries the video elsewhere
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        if (tileModeOn) setTileMode(false) // the board lives INSIDE the video container
        pipActive = true
        applyPipChrome(true)
        runCatching {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build(),
            )
        }.onFailure {
            pipActive = false
            applyPipChrome(false)
        }
    }

    /**
     * §81: in PiP the video fills the little window, everything else disappears — «прятать,
     * не двигать» (the desktop cinema rule: moving views around breaks surfaces). Snapshots
     * and restores are idempotent, so the system callback and our own entry can't double-hide.
     */
    private fun applyPipChrome(inPip: Boolean) {
        val root = rootLayout ?: return
        val container = playbackVideoContainer ?: return
        if (inPip) {
            if (pipHidden.isNotEmpty()) return
            val saved = ArrayList<Pair<View, Int>>(root.childCount)
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                if (child === container) continue
                saved.add(child to child.visibility)
                child.visibility = View.GONE
            }
            pipHidden = saved
            val lp = container.layoutParams as LinearLayout.LayoutParams
            lp.height = LinearLayout.LayoutParams.MATCH_PARENT
            container.layoutParams = lp
        } else {
            if (pipHidden.isEmpty()) return
            pipHidden.forEach { (view, visibility) -> view.visibility = visibility }
            pipHidden = emptyList()
            fitVideoHeight()
        }
        root.requestLayout()
    }

    /** System side of the toggle: the user can also leave PiP by tapping it open. */
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, config)
        pipActive = isInPictureInPictureMode
        applyPipChrome(isInPictureInPictureMode)
    }

    /**
     * §81.2 (разрез 3): the «expanded overlay» — a bubble window over other apps behind
     * `SYSTEM_ALERT_WINDOW`. Nothing is moved: the bubble owns its OWN PlayerView bound to
     * the process-scoped player (§95), so no surface is reparented and the audio/video
     * survive the activity coming and going. Native sources only — a page WebView cannot
     * leave the activity; that case is an honest toast pointing at PiP (§81.1).
     */
    private fun enterOverlayMode() {
        if (overlayActive) return
        if (pipActive) return // §81.1 already has the video in its own little window
        if (!nativeModeActive) {
            Toast.makeText(this, "Поверх работает с видео-источниками; для сайта используйте PiP", Toast.LENGTH_LONG)
                .show()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            overlayPermissionPending = true
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            }.onFailure { overlayPermissionPending = false }
            return
        }
        val player = runCatching { NativePlayer.get(this) }.getOrNull() ?: return
        overlayActive = true
        // The activity's view must stop claiming the surface — the bubble owns it now.
        playerView.player = null

        val video = PlayerView(this).apply {
            this@apply.player = player
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#DD0B0E14"))
            addView(TextView(this@MainActivity).apply {
                text = "  Поверх"
                setTextColor(Color.WHITE)
                textSize = 13f
            })
            addView(Button(this@MainActivity).apply {
                text = "В приложение"
                setOnClickListener { exitOverlayMode(bringToFront = true) }
            })
        }
        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#E6141821"))
            addView(video, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val params = WindowManager.LayoutParams(
            dp(OVERLAY_WIDTH_DP),
            dp(OVERLAY_HEIGHT_DP),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(96)
        }
        try {
            windowManager.addView(bubble, params)
        } catch (t: Throwable) {
            overlayActive = false
            playerView.player = NativePlayer.get(this)
            Toast.makeText(this, "Не удалось открыть окно поверх: ${t.message}", Toast.LENGTH_LONG).show()
            return
        }
        liveBubble = OverlayBubble(bubble, params, video)

        // The bar drags the bubble; the button consumes its own clicks (children first).
        val drag = object : View.OnTouchListener {
            private var startX = 0
            private var startY = 0
            private var originX = 0
            private var originY = 0
            override fun onTouch(v: View, event: MotionEvent): Boolean = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX.toInt()
                    startY = event.rawY.toInt()
                    originX = params.x
                    originY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = originX + (event.rawX.toInt() - startX)
                    params.y = originY + (event.rawY.toInt() - startY)
                    runCatching { windowManager.updateViewLayout(bubble, params) }
                    true
                }
                else -> false
            }
        }
        bar.setOnTouchListener(drag)
    }

    private fun exitOverlayMode(bringToFront: Boolean) {
        if (!overlayActive) return
        overlayActive = false
        val current = liveBubble
        liveBubble = null
        current?.video?.player = null
        current?.let { runCatching { windowManager.removeView(it.view) } }
        // Hand the surface back to the activity's own view.
        playerView.player = null
        playerView.player = NativePlayer.get(this)
        render(controller.state())
        if (bringToFront) {
            runCatching {
                startActivity(
                    Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            }
        }
    }

    /** Real exit (not a rotation): the bubble goes with the activity — §95 keeps the audio. */
    private fun destroyOverlayQuietly() {
        if (!overlayActive) return
        overlayActive = false
        val current = liveBubble
        liveBubble = null
        current?.video?.player = null
        current?.let { runCatching { windowManager.removeView(it.view) } }
    }

    /**
     * Video box height: 16:9 up to 35% of the screen normally (§ screen budget — transport
     * and chat must fit one screen); in tile mode the board may grow to 45%, but never past
     * what's left after the fixed rows — the settings scroll absorbs the rest.
     */
    private fun fitVideoHeight() {
        // §81.1: in PiP the container is MATCH_PARENT by definition — state pushes must not
        // shrink it back while the little window is up.
        if (pipActive) return
        val container = playbackVideoContainer ?: return
        val screenH = resources.displayMetrics.heightPixels
        val height = if (tileModeOn) {
            val root = rootLayout ?: return
            var fixed = 0
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                if (child === container || child === settingsScroll) continue
                if (child.visibility == View.VISIBLE) fixed += child.height
            }
            ((screenH * 45) / 100).coerceAtMost(screenH - fixed).coerceAtLeast(dp(180))
        } else {
            val width = container.width
            if (width <= 0) return
            ((width * 9) / 16).coerceIn(dp(180), (screenH * 35) / 100)
        }
        val params = container.layoutParams
        if (params.height != height) {
            params.height = height
            container.layoutParams = params
        }
    }

    private fun chatMessageView(message: ChatMessage): View = when (message.kind) {
        ChatMessageKind.SYSTEM -> chatTextView("— ${message.text.orEmpty()}")
        ChatMessageKind.TEXT -> chatTextView("${message.authorNickname ?: "Участник"}: ${message.text.orEmpty()}")
        ChatMessageKind.IMAGE -> {
            val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(2), 0, dp(2)) }
            val author = message.authorNickname ?: "Участник"
            val bitmap = chatImageBitmap(message.imageUrl)
            if (bitmap != null) {
                container.addView(chatTextView("$author:"))
                container.addView(ImageView(this).apply {
                    setImageBitmap(bitmap)
                    adjustViewBounds = true
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    setPadding(0, dp(2), 0, 0)
                })
            } else {
                val reference = message.imageUrl.orEmpty()
                val shown = if (reference.startsWith("data:image/")) "[изображение]" else reference.take(200)
                container.addView(chatTextView("$author: $shown"))
            }
            container
        }
    }

    private fun chatTextView(value: String) = TextView(this).apply {
        text = value
        textSize = 14f
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun sendChatText() {
        val text = chatInput.text.toString()
        if (text.isBlank()) return
        controller.sendChatText(text)
        chatInput.text?.clear()
    }

    private fun renderPlayback(state: ClientUiState) {
        val playback = state.playback
        val visible = state.room != null && playback != null
        val source = playback?.source
        playbackScroll.visibility = if (visible) View.VISIBLE else View.GONE
        playbackVideoContainer?.visibility = if (visible) View.VISIBLE else View.GONE
        playbackControlRow.visibility = if (visible) View.VISIBLE else View.GONE
        playbackUrlRow.visibility = if (visible) View.VISIBLE else View.GONE
        playbackSourceLabel.visibility = if (visible) View.VISIBLE else View.GONE
        // The native surface shows only while ExoPlayer owns the picture for this source;
        // a web provider drives the WebView, and a not-yet-extracted YouTube shows the black box.
        // Flipping GONE→VISIBLE only on a real change (every state push recomputed it before)
        // and forcing the layout pass: a SurfaceView laid out while GONE can come back showing
        // nothing — audio over a black rectangle — until something re-lays it out.
        val nativeVisible = visible && source != null && nativeModeActive && nativeLoadedUrl == source.url
        val targetVisibility = if (nativeVisible) View.VISIBLE else View.GONE
        if (playerView.visibility != targetVisibility) {
            playerView.visibility = targetVisibility
            if (nativeVisible) {
                playerView.requestLayout()
                playerView.invalidate()
                playbackVideoContainer?.requestLayout()
            }
        }
        if (playback == null) {
            closePageSource()
            return
        }
        if (playback !== playbackServerOffsetState) {
            playbackServerOffsetState = playback
            playbackServerOffsetMs = System.currentTimeMillis() - playback.serverTimeMs
        }
        renderPlaybackQueue(playback.queue)
        renderPlaybackSuggestions(playback.suggestions)
        if (source == null) {
            playbackSourceLabel.text = "Нет активного источника"
            playbackPlayPause.isEnabled = false
            playbackClaim.visibility = View.GONE
            subtitleView.visibility = View.GONE
            playbackYtCaptions.visibility = View.GONE
            closePageSource()
            if (playbackLoadedUrl != null) {
                hideWebPlayback()
                stopNativePlayback()
                playbackLoadedUrl = null
                playbackProvider = null
                // No source on air: the foreground service (and its notification) is not needed.
                PlaybackService.stop(this)
            }
            return
        }
        playbackPlayPause.isEnabled = true
        playbackPlayPause.text = if (source.playing) "Пауза" else "Играть"
        playbackClaim.visibility = if (source.ownerInstallationId == controller.identity.installationId) View.GONE else View.VISIBLE
        val orphanSuffix = if (source.state.name == "ORPHANED") " · владелец отключился" else ""
        val provider = PlaybackProviders.detect(source.url)
        playbackProvider = provider
        playbackYtCaptions.visibility = if (provider == PlaybackProvider.YOUTUBE) View.VISIBLE else View.GONE
        playbackYtCaptions.text = if (controller.playerPreferences().youtubeCaptions) "YT-суб ✓" else "YT-суб"
        val providerSuffix = when {
            source.render == PlaybackRender.PAGE -> " · сайт"
            provider == PlaybackProvider.DIRECT -> ""
            provider == PlaybackProvider.YOUTUBE -> " · youtube"
            provider == PlaybackProvider.RUTUBE -> " · rutube"
            provider == PlaybackProvider.VK -> " · vk"
            else -> ""
        }
        playbackSourceLabel.text = "Ведёт: ${source.ownerNickname}$orphanSuffix$providerSuffix · ${source.title ?: source.url}"
        // §122: a page source is shown, not played — the owner opens the site in its own
        // WebView (the player WebView must survive: it owns the direct channel), the viewer
        // gets frames over that channel (rendered from slice 4).
        if (source.render == PlaybackRender.PAGE) {
            renderPageSource(source)
            return
        }
        closePageSource()
        // A local file plays from this device's own loopback server: the owner reads its own
        // file, the viewer reads the cache fed by the direct channel (internet rooms only; LAN
        // keeps the published URL because the peers already reach each other).
        // §124 тайл-режим: never (re)start/sync the main card while the board covers it —
        // the exit re-render does that from the room state.
        if (tileModeOn) return
        val playUrl = controller.playableUrl(source)
        if (playUrl != playbackLoadedUrl) {
            playbackLoadedUrl = playUrl
            // §95: keep playback (and the room connection) alive under any app screen state.
            requestPlaybackNotificationPermission()
            PlaybackService.ensureStarted(this)
            nativeLoadToken++ // cancel any in-flight YouTube extraction for the previous source
            when (provider) {
                PlaybackProvider.DIRECT -> {
                    hideWebPlayback()
                    loadDirectNative(source)
                }
                PlaybackProvider.YOUTUBE -> {
                    hideWebPlayback()
                    loadYoutubeNative(source)
                }
                else -> {
                    stopNativePlayback()
                    loadWebPlayback(source)
                }
            }
        } else if (nativeModeActive) {
            syncNative(source)
        } else {
            syncWebPlayback(source)
        }
    }

    /** Native playback of a DIRECT (plain http media) source through ExoPlayer. */
    private fun loadDirectNative(source: PlaybackSource) {
        nativeModeActive = true
        val playUrl = controller.playableUrl(source)
        nativeLoadedUrl = playUrl
        nativeYoutubeSubtitles = emptyList()
        nativeYoutubeHls = null
        nativeYoutubeHlsTried = false
        clearSourceSubtitleTracks()
        playerView.visibility = View.VISIBLE
        val mediaUrl = PlaybackProviders.directUrl(playUrl) ?: playUrl
        setNativeMedia(mediaUrl, source.title, extrapolatedPlaybackPositionMs(source), source.playing, source.rate)
    }

    /**
     * Native YouTube: the stream is extracted on this device (client-side, so the googlevideo
     * URL is bound to this viewer's IP) and played by ExoPlayer — progressive MP4 first, the
     * YouTube HLS manifest when there is no MP4. On extraction failure the WebView embed takes
     * over — the honest error text stays in the source label.
     */
    private fun loadYoutubeNative(source: PlaybackSource) {
        val token = ++nativeLoadToken
        nativeModeActive = false
        nativeLoadedUrl = null
        nativeYoutubeSubtitles = emptyList()
        nativeYoutubeHls = null
        nativeYoutubeHlsTried = false
        playerView.visibility = View.GONE
        playbackSourceLabel.text = "YouTube: извлекаю поток…"
        streamResolverExecutor.execute {
            val resolved = runCatching { YouTubeStreamResolver.resolve(source.url) }.getOrNull()
            val errorMessage = resolved?.errorMessage
            val mediaUrl = resolved?.let { it.bestProgressive()?.url ?: it.hlsUrl }
            playbackUiHandler.post {
                // §124 tile mode: an extraction that finishes under the board must not
                // start the card — the exit re-render reloads it from the room state.
                if (token != nativeLoadToken || playbackLoadedUrl != source.url || tileModeOn) return@post
                if (mediaUrl == null) {
                    playbackSourceLabel.text = errorMessage
                        ?: "YouTube: не удалось получить поток — встраиваю плеер"
                    loadWebPlayback(source)
                    return@post
                }
                // Re-read the room state: extraction takes seconds, so position/rate/play may
                // have moved while this device was resolving the stream.
                val current = controller.state().playback?.source?.takeIf { it.url == source.url }
                    ?: source
                nativeModeActive = true
                nativeLoadedUrl = current.url
                nativeYoutubeSubtitles = resolved.subtitles.orEmpty()
                // Remembered for the error path: a rejected MP4 retries through YouTube's own
                // HLS manifest instead of the embed player (which may be disabled by the owner).
                nativeYoutubeHls = resolved.hlsUrl?.takeIf { it != mediaUrl }
                playerView.visibility = View.VISIBLE
                playbackSourceLabel.text =
                    "Ведёт: ${current.ownerNickname} · youtube · ${current.title ?: current.url}"
                setNativeMedia(
                    mediaUrl,
                    current.title,
                    extrapolatedPlaybackPositionMs(current),
                    current.playing,
                    current.rate,
                )
                if (controller.playerPreferences().youtubeCaptions) applyNativeYoutubeCaptions(true)
            }
        }
    }

    /** Hands a URL to ExoPlayer with the room's position/play state/rate already applied. */
    private fun setNativeMedia(url: String, title: String?, positionMs: Long, playing: Boolean, rate: Double) {
        val player = ensureExoPlayer()
        runCatching {
            // The title reaches the media notification (§95) through the session's metadata.
            val item = MediaItem.Builder()
                .setUri(url)
                .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(title ?: url).build())
                .build()
            player.setMediaItem(item)
            if (positionMs > 0) player.seekTo(positionMs)
            player.playWhenReady = playing
            player.setPlaybackParameters(androidx.media3.common.PlaybackParameters(rate.toFloat()))
            player.prepare()
        }.onFailure {
            playbackSourceLabel.text = "Не удалось открыть источник"
        }
    }

    private fun ensureExoPlayer(): ExoPlayer {
        // The player itself is process-scoped (§95) so playback survives a destroyed activity;
        // only the error handler is (re)installed here, where the UI reporting it is alive.
        NativePlayer.onError = { playbackUiHandler.post { handleNativePlaybackError() } }
        return NativePlayer.get(this).also { player ->
            exoPlayer = player
            // §81.2: while the overlay bubble owns the surface, the activity's view must not
            // steal it back — exitOverlayMode rebinds on the way out.
            playerView.player = if (overlayActive) null else player
        }
    }

    /**
     * A failed native stream: YouTube retries through its own HLS manifest first (the embed
     * player refuses the video when the owner disabled embedding), other sources just report
     * the failure like the old VideoView did.
     */
    private fun handleNativePlaybackError() {
        val source = controller.state().playback?.source ?: return
        if (!nativeModeActive || nativeLoadedUrl != controller.playableUrl(source)) return
        val fallbackToWeb = PlaybackProviders.detect(source.url) == PlaybackProvider.YOUTUBE
        nativeModeActive = false
        nativeLoadedUrl = null
        playerView.visibility = View.GONE
        exoPlayer?.let { player -> runCatching { player.stop(); player.clearMediaItems() } }
        val hls = nativeYoutubeHls
        if (fallbackToWeb && hls != null && !nativeYoutubeHlsTried) {
            // The MP4 could not be played, but YouTube's own HLS manifest is still available:
            // keep the video in-app instead of the embed player.
            nativeYoutubeHlsTried = true
            nativeModeActive = true
            nativeLoadedUrl = source.url
            playerView.visibility = View.VISIBLE
            playbackSourceLabel.text = "Не удалось открыть MP4 — играю HLS-поток"
            setNativeMedia(hls, source.title, extrapolatedPlaybackPositionMs(source), source.playing, source.rate)
            return
        }
        if (fallbackToWeb) {
            playbackSourceLabel.text = "Не удалось открыть поток — встраиваю плеер"
            loadWebPlayback(source)
        } else {
            playbackSourceLabel.text = "Не удалось открыть источник"
        }
    }

    private fun stopNativePlayback() {
        nativeLoadToken++
        nativeModeActive = false
        nativeLoadedUrl = null
        nativeYoutubeSubtitles = emptyList()
        nativeYoutubeHls = null
        nativeYoutubeHlsTried = false
        playerView.visibility = View.GONE
        exoPlayer?.let { player -> runCatching { player.stop(); player.clearMediaItems() } }
    }

    /** Applies the YT-суб toggle to the native YouTube player (source captions, §69). */
    private fun applyNativeYoutubeCaptions(enabled: Boolean) {
        if (!enabled) {
            clearSourceSubtitleTracks()
            return
        }
        val subtitles = nativeYoutubeSubtitles
        if (subtitles.isEmpty()) return
        val token = nativeLoadToken
        streamResolverExecutor.execute {
            val tracks = subtitles.mapNotNull { track ->
                runCatching {
                    val vtt = YouTubeStreamResolver.fetchVtt(track.vttUrl)
                    Subtitles.parse("${track.label}.vtt", vtt)
                }.getOrNull()
            }.map { it.copy(id = SOURCE_TRACK_PREFIX + it.id) }
            playbackUiHandler.post {
                if (token != nativeLoadToken || !nativeModeActive) return@post
                replaceSourceSubtitleTracks(tracks)
            }
        }
    }

    private fun syncNative(source: PlaybackSource) {
        // §124 тайл-режим: the main card is paused under the board — a state push must not
        // resurrect it (the tile plays its own copy); resume happens on the exit re-render.
        if (tileModeOn) return
        val player = exoPlayer ?: return
        if (player.duration <= 0) return
        // While the user drags the timeline every room position is stale — syncing to it used
        // to yank the picture back to the pre-drag position mid-drag.
        if (playbackScrubbing) return
        // While a local user action is in flight, the authoritative state that arrives may
        // still be the pre-action one — syncing to it used to rewind/pause the wrong way.
        if (System.currentTimeMillis() < playbackSyncGuardUntil) return
        runCatching {
            if (source.playing && !player.isPlaying) player.play()
            if (!source.playing && player.isPlaying) player.pause()
            val expected = extrapolatedPlaybackPositionMs(source)
            val actual = player.currentPosition
            if (kotlin.math.abs(actual - expected) > 1_500) player.seekTo(expected)
            if (kotlin.math.abs(player.playbackParameters.speed - source.rate) > 0.01) {
                player.setPlaybackParameters(androidx.media3.common.PlaybackParameters(source.rate.toFloat()))
            }
        }
    }

    private fun renderPlaybackQueue(items: List<PlaybackQueueItem>) {
        val signature = items.joinToString("|") { it.id }
        if (signature == renderedQueueSignature) return
        renderedQueueSignature = signature
        playbackQueueList.removeAllViews()
        if (items.isEmpty()) {
            playbackQueueList.addView(TextView(this).apply {
                text = "Очередь пуста"
                textSize = 13f
                setTextColor(Ui.hint)
            })
            selectedQueueItemId = null
            return
        }
        items.forEach { item ->
            val selected = item.id == selectedQueueItemId
            playbackQueueList.addView(TextView(this).apply {
                text = item.title ?: item.url
                textSize = 14f
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setBackgroundColor(if (selected) Ui.selection else Color.TRANSPARENT)
                setOnClickListener {
                    selectedQueueItemId = item.id
                    renderedQueueSignature = null
                    renderPlaybackQueue(items)
                }
            })
        }
    }

    private fun renderPlaybackSuggestions(items: List<PlaybackSuggestion>) {
        val signature = items.joinToString("|") { it.id }
        if (signature == renderedSuggestionSignature) return
        renderedSuggestionSignature = signature
        playbackSuggestionsList.removeAllViews()
        if (items.isEmpty()) {
            playbackSuggestionsList.addView(TextView(this).apply {
                text = "Предложений нет"
                textSize = 13f
                setTextColor(Ui.hint)
            })
            selectedSuggestionId = null
            return
        }
        items.forEach { item ->
            val selected = item.id == selectedSuggestionId
            playbackSuggestionsList.addView(TextView(this).apply {
                text = "${item.authorNickname}: ${item.title ?: item.url}"
                textSize = 14f
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setBackgroundColor(if (selected) Ui.selection else Color.TRANSPARENT)
                setOnClickListener {
                    selectedSuggestionId = item.id
                    renderedSuggestionSignature = null
                    renderPlaybackSuggestions(items)
                }
            })
        }
    }

    private fun togglePlaybackPlayPause() {
        val source = controller.state().playback?.source ?: return
        val desired = !source.playing
        // The owner's player position is the ground truth at the moment of the press: send it
        // with the command so the room adopts it (no extrapolation drift → no seek-back for
        // anyone), and apply the intent locally right away so the press is never a no-op while
        // the round-trip is in flight (a delayed toggle made users press twice).
        val localPosMs = currentLocalPlaybackPositionMs()
        controller.playbackCommand(if (desired) "play" else "pause", positionMs = localPosMs)
        playbackSyncGuardUntil = System.currentTimeMillis() + SYNC_GUARD_MS
        // §124 tile mode: the command still goes out (it is the user's intent for the room),
        // but the hidden card must not start under the board — the exit re-render syncs it.
        if (tileModeOn) return
        if (nativeModeActive) {
            runCatching {
                val player = exoPlayer ?: return@runCatching
                if (desired) player.play() else player.pause()
            }
        } else playbackWebView?.let { web ->
            if (web.visibility == View.VISIBLE) {
                web.evaluateJavascript(
                    "PupuPlayer.commands($desired,${localPosMs / 1000.0},${source.rate})",
                    null,
                )
            }
        }
    }

    /** Live position of this device's own player (the truth at the moment of a user action). */
    private fun currentLocalPlaybackPositionMs(): Long = when {
        nativeModeActive -> exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
        playbackProvider == null -> 0L
        else -> webPositionMs.coerceAtLeast(0L)
    }

    private fun hideWebPlayback() {
        webLoadToken++
        clearSourceSubtitleTracks()
        playbackWebView?.let { web ->
            web.visibility = View.GONE
            web.evaluateJavascript("PupuPlayer.clear()", null)
        }
        webPositionMs = 0L
        webDurationMs = 0L
    }

    /**
     * Single WebView hosting the shared player page ([PupuPlayerPage]). The page is created once
     * and reused for every web provider, so switching videos is just a PupuPlayer.load() call.
     * Navigation is restricted to http/https sub-frames: top-level navigation and custom schemes
     * (intent://, vkvideo://, ...) are always blocked — provider pages can never hand the playback
     * off to an external app.
     */
    private fun ensurePlayerWebView(): WebView {
        playbackWebView?.let { return it }
        val web = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.isForMainFrame) return true
                    val scheme = request.url.scheme?.lowercase()
                    return scheme != "http" && scheme != "https"
                }

                @Deprecated("Deprecated in Java")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    val scheme = Uri.parse(url).scheme?.lowercase()
                    return scheme != "http" && scheme != "https"
                }

                /**
                 * Serves the player page's own endpoints from the shared [HlsRelay] instead of the
                 * network: the page origin is https://app.pupu.local, so hls.js, the manifests and
                 * the segments are same-origin, CORS never applies, no local port is opened and the
                 * app keeps `usesCleartextTraffic="false"`.
                 */
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url ?: return null
                    if (!url.scheme.equals("https", ignoreCase = true)) return null
                    if (!url.host.equals(PAGE_HOST, ignoreCase = true)) return null
                    return when (url.path.orEmpty()) {
                        HlsRelay.SCRIPT_PATH -> hlsScriptResponse()
                        HlsRelay.PATH -> hlsRelayResponse(url.encodedQuery, request.requestHeaders["Range"])
                        else -> null
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    webPageReady = true
                    val pending = pendingWebLoad
                    if (pending != null) {
                        pendingWebLoad = null
                        view?.evaluateJavascript(pending, null)
                    }
                }
            }
            addJavascriptInterface(PlayerBridge(), "AndroidBridge")
            // The page is a dumb pipe: the controller owns the direct channel and only needs
            // somewhere to push frames back into the page.
            controller.p2pPageSink = object : P2pPageSink {
                override fun signal(type: String, payloadJson: String) {
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.signal(" + JSONObject.quote(type) + "," + payloadJson + ")",
                    )
                }

                override fun put(off: Long, b64: String, peer: String?) {
                    // `peer` picks the viewer that asked — JSON null when the host has none.
                    val peerArg = peer?.let { JSONObject.quote(it) } ?: "null"
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.put(" + off + "," + JSONObject.quote(b64) + "," + peerArg + ")",
                    )
                }

                override fun want(off: Long, len: Int) {
                    this@MainActivity.evalP2p("window.PupuP2P && window.PupuP2P.want(" + off + "," + len + ")")
                }

                override fun connect(toInstallationId: String, fileId: String, channel: String) {
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.connect(" +
                            JSONObject.quote(toInstallationId) + "," + JSONObject.quote(fileId) + "," +
                            JSONObject.quote(channel) + ")",
                    )
                }

                override fun closeChannel(channel: String) {
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.close(" + JSONObject.quote(channel) + ")",
                    )
                }

                override fun frame(messageB64: String, channel: String) {
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.frame(" +
                            JSONObject.quote(messageB64) + "," + JSONObject.quote(channel) + ")",
                    )
                }

                override fun pageSend(json: String, channel: String) {
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.pageSend(" +
                            JSONObject.quote(json) + "," + JSONObject.quote(channel) + ")",
                    )
                }

                override fun pageMode(on: Boolean, channel: String) {
                    this@MainActivity.evalP2p(
                        "window.PupuP2P && window.PupuP2P.pageMode(" +
                            (if (on) "true" else "false") + "," + JSONObject.quote(channel) + ")",
                    )
                }
            }
            // Insert below the last child (the subtitle TextView): FrameLayout draws later
            // children on top, and a WebView added last used to cover the subtitle overlay.
            playbackVideoContainer?.let { container ->
                container.addView(this, (container.childCount - 1).coerceAtLeast(0))
            }
        }
        playbackWebView = web
        web.loadDataWithBaseURL(PupuPlayerPage.BASE_URL, PupuPlayerPage.HTML, "text/html", "utf-8", null)
        return web
    }

    /** Host → page (direct channel): evaluate an expression against the player WebView. */
    private fun evalP2p(expr: String) {
        val web = playbackWebView ?: return
        runOnUiThread { runCatching { web.evaluateJavascript(expr, null) } }
    }

    private fun hlsScriptResponse(): WebResourceResponse? {
        val bytes = HlsRelay.script()
        if (bytes.isEmpty()) return null
        return WebResourceResponse(
            "application/javascript",
            "UTF-8",
            200,
            "OK",
            mapOf("Cache-Control" to "max-age=86400"),
            ByteArrayInputStream(bytes),
        )
    }

    private fun hlsRelayResponse(query: String?, range: String?): WebResourceResponse {
        val outcome = try {
            HlsRelay.serve(query, range, HLS_PROXY_PREFIX)
        } catch (failure: Throwable) {
            return relayFailed()
        }
        return try {
            val mime = outcome.contentType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
            val textual = mime.startsWith("text/") || mime == "application/javascript" ||
                mime == "application/vnd.apple.mpegurl"
            // The stream stays open past this call: WebView reads it on its own loader thread and
            // closes it, which in turn releases the upstream connection / ffmpeg process.
            WebResourceResponse(
                mime,
                if (textual) "UTF-8" else null,
                outcome.status,
                outcome.reason,
                outcome.headers,
                outcome.openStream(),
            )
        } catch (failure: Throwable) {
            outcome.close()
            relayFailed()
        }
    }

    private fun relayFailed(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        502,
        "Bad Gateway",
        null,
        ByteArrayInputStream("502 relay failed\n".toByteArray()),
    )

    private fun loadWebPlayback(source: PlaybackSource) {
        val ref = PlaybackProviders.videoRef(source.url)
        if (ref == null) {
            playbackSourceLabel.text = "Не удалось распознать видео по ссылке"
            return
        }
        // The web provider owns the picture now; drop any native YouTube (embed fallback path).
        nativeModeActive = false
        nativeLoadedUrl = null
        nativeYoutubeHls = null
        nativeYoutubeHlsTried = false
        playerView.visibility = View.GONE
        exoPlayer?.let { player -> runCatching { player.stop(); player.clearMediaItems() } }
        val web = ensurePlayerWebView()
        web.visibility = View.VISIBLE
        // A WebView that was laid out while GONE keeps its old content size (the video then
        // renders tiny in the top-left corner); force a fresh layout pass on show.
        web.requestLayout()
        playbackVideoContainer?.requestLayout()
        val token = ++webLoadToken
        clearSourceSubtitleTracks()
        val autoplay = source.playing
        val positionMs = source.positionMs
        val rate = source.rate
        streamResolverExecutor.execute {
            val resolved = StreamResolver.resolve(ref)
            // §69 «субтитры берутся из источника»: the provider's own caption files are fetched
            // and parsed here, off the UI thread, alongside the stream resolution.
            val sourceTracks = resolved?.captions
                ?.takeIf { it.isNotEmpty() }
                ?.let { captions -> runCatching { StreamResolver.captionTracks(captions) }.getOrNull() }
                .orEmpty()
            playbackUiHandler.post {
                if (token != webLoadToken || playbackWebView !== web) return@post
                val spec = buildString {
                    if (resolved != null) {
                        append("{\"provider\":\"hls\"")
                        append(",\"src\":").append(JSONObject.quote(resolved.url))
                        append(",\"proxy\":").append(JSONObject.quote(HLS_PROXY_PREFIX))
                    } else {
                        append("{\"provider\":\"").append(ref.provider.name.lowercase()).append('"')
                        append(",\"id\":").append(JSONObject.quote(ref.id))
                        append(",\"ownerId\":").append(ref.ownerId?.let { JSONObject.quote(it) } ?: "null")
                    }
                    append(",\"autoplay\":").append(if (autoplay) "true" else "false")
                    append(",\"positionSec\":").append(positionMs / 1000.0)
                    append(",\"rate\":").append(rate)
                    append('}')
                }
                val call = "PupuPlayer.load($spec)"
                if (webPageReady) web.evaluateJavascript(call, null) else pendingWebLoad = call
                replaceSourceSubtitleTracks(sourceTracks)
            }
        }
    }

    private fun syncWebPlayback(source: PlaybackSource) {
        if (tileModeOn) return // see syncNative: no resume while the board covers the card
        val web = playbackWebView ?: return
        if (web.visibility != View.VISIBLE) return
        // While the user drags the timeline every room position is stale (see syncNative).
        if (playbackScrubbing) return
        // While a local user action is in flight, the authoritative state that arrives may
        // still be the pre-action one — syncing to it used to rewind the video.
        if (System.currentTimeMillis() < playbackSyncGuardUntil) return
        val expectedSec = extrapolatedPlaybackPositionMs(source) / 1000.0
        web.evaluateJavascript("PupuPlayer.commands(${source.playing},$expectedSec,${source.rate})", null)
    }

    /* ---------------- viewer-local player settings (§119) ---------------- */

    private fun updatePlayerPrefs(transform: (PlayerPreferences) -> PlayerPreferences) {
        controller.updatePlayerPreferences(transform)
    }

    private fun toggleMute() {
        updatePlayerPrefs { it.copy(muted = !it.muted) }
        applySound()
    }

    /**
     * Viewer-local volume on Android is this device's music stream (§38 «громкость источника
     * регулируется зрителем отдельно»): it never reaches the room state.
     */
    /** Volume while the slider is being dragged; null once it is released and persisted. */
    @Volatile private var liveVolume: Int? = null
    private var lastAppliedLevel: Int? = null
    private var lastAppliedMuted: Boolean? = null

    private fun applySound() {
        val prefs = controller.playerPreferences()
        val volume = liveVolume ?: prefs.normalizedVolume()
        val muted = if (liveVolume != null) false else prefs.muted
        val stream = AudioManager.STREAM_MUSIC
        val max = audioManager.getStreamMaxVolume(stream)
        val level = ((volume * max) / 100f).toInt().coerceIn(0, max)
        // STREAM_MUSIC only has ~15 steps and every call is a binder round trip: skip the ones
        // that would not change anything, which is most ticks of a 0..100 drag.
        if (level != lastAppliedLevel) {
            audioManager.setStreamVolume(stream, level, 0)
            lastAppliedLevel = level
        }
        if (muted != lastAppliedMuted) {
            audioManager.adjustStreamVolume(
                stream,
                if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                0,
            )
            lastAppliedMuted = muted
        }
        playbackMute.text = if (muted) "🔇" else "🔊"
        playbackVolume.progress = volume
    }

    private fun toggleFullscreen() {
        fullscreenOn = !fullscreenOn
        applyFullscreen(fullscreenOn)
    }

    private fun applyFullscreen(on: Boolean) {
        val decor = window.decorView
        if (on) {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            playbackFullscreen.text = "Экран ✓"
        } else {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            playbackFullscreen.text = "Экран"
        }
    }

    private fun toggleYoutubeCaptions() {
        val next = !controller.playerPreferences().youtubeCaptions
        updatePlayerPrefs { it.copy(youtubeCaptions = next) }
        playbackYtCaptions.text = if (next) "YT-суб ✓" else "YT-суб"
        playbackWebView?.evaluateJavascript("PupuPlayer.captions($next)", null)
        // Native YouTube renders captions through the shared overlay: fetch/drop them in place.
        if (playbackProvider == PlaybackProvider.YOUTUBE) applyNativeYoutubeCaptions(next)
    }

    private fun pickSubtitleFiles() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(Intent.createChooser(intent, "Файлы субтитров"), REQUEST_SUBTITLES)
    }

    private fun loadSubtitleUris(uris: List<Uri>) {
        var added = 0
        for (uri in uris) {
            val name = subtitleDisplayName(uri)
            val content = runCatching {
                contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            }.getOrNull() ?: continue
            val track = Subtitles.parse(name, content) ?: continue
            subtitleTracks.removeAll { it.id == track.id }
            subtitleTracks += track
            added++
        }
        if (added == 0) {
            Toast.makeText(this, "Не удалось прочитать субтитры", Toast.LENGTH_SHORT).show()
            return
        }
        activeSubtitleIndex = subtitleTracks.lastIndex
        updatePlayerPrefs { it.copy(subtitlesEnabled = true) }
        playbackSubtitleToggle.text = subtitleToggleLabel()
        Toast.makeText(this, "Загружено дорожек: $added", Toast.LENGTH_SHORT).show()
    }

    /**
     * The video's own caption files (§69, e.g. RuTube): replace the previous video's source
     * tracks — local files always stay — and land selected+enabled so they show up without the
     * viewer hunting for them. Runs on the UI thread (posted from the resolver executor).
     */
    private fun replaceSourceSubtitleTracks(tracks: List<SubtitleTrack>) {
        subtitleTracks.removeAll { it.id.startsWith(SOURCE_TRACK_PREFIX) }
        if (tracks.isNotEmpty()) {
            subtitleTracks += tracks
            activeSubtitleIndex = subtitleTracks.size - tracks.size
            updatePlayerPrefs { it.copy(subtitlesEnabled = true) }
            updateSubtitleOverlay(lastSubtitlePositionMs)
        } else if (activeSubtitleIndex >= subtitleTracks.size) {
            activeSubtitleIndex = subtitleTracks.size - 1
        }
        playbackSubtitleToggle.text = subtitleToggleLabel()
    }

    /** Drops the current video's source tracks (new video / stop); local files are untouched. */
    private fun clearSourceSubtitleTracks() {
        if (!subtitleTracks.removeAll { it.id.startsWith(SOURCE_TRACK_PREFIX) }) return
        if (activeSubtitleIndex >= subtitleTracks.size) activeSubtitleIndex = subtitleTracks.size - 1
        playbackSubtitleToggle.text = subtitleToggleLabel()
    }

    private fun subtitleDisplayName(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment ?: "subtitles"

    /** Cycles: off → first track → next track → off. */
    private fun cycleSubtitleTrack() {
        val next = when {
            !controller.playerPreferences().subtitlesEnabled -> 0
            activeSubtitleIndex + 1 >= subtitleTracks.size -> -1
            else -> activeSubtitleIndex + 1
        }
        activeSubtitleIndex = next
        updatePlayerPrefs { it.copy(subtitlesEnabled = next >= 0) }
        playbackSubtitleToggle.text = subtitleToggleLabel()
        updateSubtitleOverlay(lastSubtitlePositionMs)
    }

    private fun subtitleToggleLabel(): String {
        val track = subtitleTracks.getOrNull(activeSubtitleIndex)
        return when {
            !controller.playerPreferences().subtitlesEnabled || track == null -> "Субтитры: выкл"
            else -> "Субтитры: ${track.language ?: track.label}"
        }
    }

    private fun shiftSubtitles(deltaMs: Long) {
        updatePlayerPrefs {
            it.copy(subtitleAppearance = it.subtitleAppearance.withOffsetMs(it.subtitleAppearance.offsetMs + deltaMs))
        }
        updateSubtitleOverlay(lastSubtitlePositionMs)
    }

    private fun chooseSubtitleStyle() {
        val names = arrayOf("Классика", "Контраст", "Крупно")
        AlertDialog.Builder(this).setTitle("Оформление субтитров")
            .setItems(names) { _, which ->
                updatePlayerPrefs { it.copy(subtitleAppearance = subtitlePreset(names[which])) }
                applySubtitleAppearance()
                updateSubtitleOverlay(lastSubtitlePositionMs)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun subtitlePreset(name: String): SubtitleAppearance = when (name) {
        "Контраст" -> SubtitleAppearance()
            .withScale(1.25)
            .withColors("#FFFFFF", "#000000")
            .withBackgroundOpacity(0.9)
        "Крупно" -> SubtitleAppearance().withScale(2.0)
        else -> SubtitleAppearance()
    }

    /** Applies the persisted appearance (§70) to the overlay TextView. */
    private fun applySubtitleAppearance() {
        val appearance = controller.playerPreferences().subtitleAppearance
        subtitleView.setTextColor(Color.parseColor(appearance.textColor))
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, (16.0 * appearance.scale).coerceIn(9.0, 40.0).toFloat())
        subtitleView.typeface = if (appearance.outline) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        subtitleView.background = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(Color.parseColor(appearance.backgroundArgb()))
        }
        val params = subtitleView.layoutParams as? FrameLayout.LayoutParams
        if (params != null) {
            params.gravity = when (appearance.position) {
                SubtitlePosition.TOP -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
                SubtitlePosition.MIDDLE -> Gravity.CENTER
                SubtitlePosition.BOTTOM -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
            subtitleView.layoutParams = params
        }
        subtitleView.translationY = when (appearance.position) {
            SubtitlePosition.BOTTOM -> -dp(appearance.offsetYdp).toFloat()
            SubtitlePosition.TOP -> dp(appearance.offsetYdp).toFloat()
            SubtitlePosition.MIDDLE -> 0f
        }
    }

    private fun updateSubtitleOverlay(positionMs: Long) {
        val prefs = controller.playerPreferences()
        val track = if (prefs.subtitlesEnabled) subtitleTracks.getOrNull(activeSubtitleIndex) else null
        val cue = track?.cueAt(positionMs, prefs.subtitleAppearance.offsetMs)
        val text = cue?.text.orEmpty()
        subtitleView.text = text
        subtitleView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun seekActivePlayback(positionMs: Long) {
        when {
            nativeModeActive -> runCatching { exoPlayer?.seekTo(positionMs) }
            playbackProvider == null -> {}
            else -> playbackWebView?.evaluateJavascript("PupuPlayer.seek(${positionMs / 1000.0})", null)
        }
    }

    inner class PlayerBridge {
        @JavascriptInterface
        fun onStateJson(json: String) {
            runOnUiThread {
                val obj = runCatching { JSONObject(json) }.getOrNull() ?: return@runOnUiThread
                webPositionMs = (obj.optDouble("pos", 0.0) * 1000).toLong()
                webDurationMs = (obj.optDouble("dur", 0.0) * 1000).toLong()
                updatePlaybackQuality(obj.optJSONArray("levels"), obj.optInt("q", -1))
            }
        }

        @JavascriptInterface
        fun onP2pJson(json: String) {
            // No UI thread: the controller routes it (cache write, room sender) on its own.
            controller.onP2pPageMessage(json)
        }

        @JavascriptInterface
        fun onEvent(event: String) {
            runOnUiThread {
                val obj = runCatching { JSONObject(event) }.getOrNull() ?: return@runOnUiThread
                val error = if (obj.isNull("error")) null else obj.optString("error").takeIf { it.isNotEmpty() }
                if (error != null) {
                    playbackSourceLabel.text = error
                } else if (!obj.optBoolean("loading", false)) {
                    val state = controller.state()
                    if (state.playback?.source != null) render(state)
                }
            }
        }
    }

    /** Quality selector: HLS levels from the page's S-state; hidden without a web HLS video. */
    private fun updatePlaybackQuality(levelsJson: JSONArray?, q: Int) {
        if (!::playbackQualitySpinner.isInitialized) return
        val levels = mutableListOf<WebQualityLevel>()
        if (levelsJson != null) {
            for (index in 0 until levelsJson.length()) {
                val item = levelsJson.optJSONObject(index) ?: continue
                levels.add(WebQualityLevel(item.optInt("i", index), item.optInt("h", 0), item.optInt("bw", 0)))
            }
        }
        val webVisible = playbackWebView?.visibility == View.VISIBLE && !nativeModeActive
        val show = levels.isNotEmpty() && webVisible && playbackProvider != null
        if (!show) {
            playbackQualitySpinner.visibility = View.GONE
            playbackQualityLabel.visibility = View.GONE
            playbackQualitySignature = null
            return
        }
        playbackQualitySpinner.visibility = View.VISIBLE
        playbackQualityLabel.visibility = View.VISIBLE
        val signature = levels.joinToString(",") { "${it.height}x${it.bitrate}" }
        if (signature != playbackQualitySignature) {
            playbackQualitySignature = signature
            updatingPlaybackQuality = true
            playbackQualityAdapter.clear()
            playbackQualityAdapter.add("Авто")
            levels.forEach { playbackQualityAdapter.add(qualityOptionLabel(it)) }
            playbackQualityAdapter.notifyDataSetChanged()
            updatingPlaybackQuality = false
        }
        val wanted = (q + 1).coerceIn(0, levels.size)
        if (playbackQualitySpinner.selectedItemPosition != wanted) {
            updatingPlaybackQuality = true
            playbackQualitySpinner.setSelection(wanted)
            updatingPlaybackQuality = false
        }
    }

    private fun qualityOptionLabel(level: WebQualityLevel): String = buildString {
        if (level.height > 0) append(level.height).append('p') else append("уровень ").append(level.level + 1)
        if (level.bitrate > 0) append(" · ").append(level.bitrate / 1_000).append(" kbps")
    }

    private fun extrapolatedPlaybackPositionMs(source: PlaybackSource): Long {
        if (!source.playing) return source.positionMs
        val localNow = System.currentTimeMillis()
        val serverNow = source.anchorAtMs + playbackServerOffsetMs
        val elapsed = (localNow - serverNow).coerceAtLeast(0L)
        return (source.positionMs + (elapsed * source.rate).toLong()).coerceAtLeast(0L)
    }

    private fun updatePlaybackPositionUi() {
        val webVisible = playbackWebView?.visibility == View.VISIBLE && !nativeModeActive
        if (webVisible && playbackLoadedUrl != null) {
            val position = webPositionMs
            val duration = webDurationMs
            if (duration > 0) {
                playbackSeek.max = duration.toInt()
                if (!playbackScrubbing) playbackSeek.progress = position.toInt().coerceIn(0, duration.toInt())
            }
            // While scrubbing the label/subtitles follow the drag target, not the old position.
            val display = if (playbackScrubbing) scrubTargetPositionMs else position
            playbackTimeLabel.text = "${formatPlaybackTime(display)} / ${formatPlaybackTime(duration)}"
            lastSubtitlePositionMs = display
            updateSubtitleOverlay(display)
            return
        }
        val player = exoPlayer
        if (!nativeModeActive || player == null || player.duration <= 0) {
            updateSubtitleOverlay(lastSubtitlePositionMs)
            return
        }
        val position = player.currentPosition.coerceAtLeast(0L)
        val duration = player.duration.coerceAtLeast(0L)
        playbackSeek.max = duration.toInt()
        if (!playbackScrubbing) playbackSeek.progress = position.toInt().coerceIn(0, duration.toInt())
        val display = if (playbackScrubbing) scrubTargetPositionMs else position
        playbackTimeLabel.text = "${formatPlaybackTime(display)} / ${formatPlaybackTime(duration)}"
        lastSubtitlePositionMs = display
        updateSubtitleOverlay(display)
    }

    private fun formatPlaybackTime(millis: Long): String {
        val totalSeconds = (millis / 1000).coerceAtLeast(0)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "$minutes:${seconds.toString().padStart(2, '0')}"
    }

    private fun showImageDialog() {
        AlertDialog.Builder(this).setTitle("Изображение в чат")
            .setItems(arrayOf("Выбрать изображения", "Ссылка…")) { _, which ->
                when (which) {
                    0 -> pickChatImages()
                    1 -> showImageUrlDialog()
                }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showImageUrlDialog() {
        val url = EditText(this).apply { hint = "Ссылка на изображение (http/https)" }
        AlertDialog.Builder(this).setTitle("Изображение по ссылке").setView(url)
            .setPositiveButton("Отправить") { _, _ ->
                val value = url.text.toString().trim()
                if (value.isNotEmpty()) controller.sendChatImage(value)
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun pickChatImages() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(Intent.createChooser(intent, "Изображение в чат"), REQUEST_CHAT_IMAGES)
    }

    /**
     * Shares a video from this device with the room (master-spec §121): the file never leaves the
     * phone except as bytes streamed directly to whoever is watching.
     */
    private fun pickLocalFile() {
        if (controller.state().room == null) {
            Toast.makeText(this, "Сначала войдите в комнату", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        startActivityForResult(Intent.createChooser(intent, "Видеофайл"), REQUEST_LOCAL_FILE)
    }

    private fun startLocalFileFrom(uri: Uri) {
        val source = ContentUriMediaSource.open(this, uri)
        if (source == null) {
            Toast.makeText(this, "Не удалось определить размер файла", Toast.LENGTH_SHORT).show()
            return
        }
        val name = source.uri.lastPathSegment?.substringAfterLast('/') ?: "Видео"
        controller.startLocalFilePlayback(source, name, source.contentType)
    }

    // --- Web source (§122): the owner's site browser, capture and viewer frames ----------

    /** Owner/viewer of a PAGE source: opens the site or shows the viewer's frame surface. */
    private fun renderPageSource(source: PlaybackSource) {
        val weAreOwner = source.ownerInstallationId == controller.identity.installationId
        if (loadedSiteUrl == source.url && siteSourceOwned == weAreOwner) return
        // Media stops being the picture: the page is now what the room watches.
        if (playbackLoadedUrl != null) {
            hideWebPlayback()
            stopNativePlayback()
            playbackLoadedUrl = null
            playbackProvider = null
            PlaybackService.stop(this)
        }
        playerView.visibility = View.GONE
        subtitleView.visibility = View.GONE
        loadedSiteUrl = source.url
        siteSourceOwned = weAreOwner
        if (weAreOwner) {
            ensureSiteFrameView().visibility = View.GONE
            maskInputsCheck.visibility = View.VISIBLE
            val status = ensureSiteStatus()
            status.text = source.url // live navigations overwrite it in doUpdateVisitedHistory
            status.visibility = View.VISIBLE
            val web = ensureSiteWebView()
            web.visibility = View.VISIBLE
            web.loadUrl(source.url)
        } else {
            siteWebView?.stopLoading()
            siteWebView?.visibility = View.GONE
            maskInputsCheck.visibility = View.GONE
            val frame = ensureSiteFrameView()
            frame.setImageDrawable(null)
            frame.visibility = View.GONE
            val status = ensureSiteStatus()
            // LAN rooms have no direct channel (p2p_* lives only in the internet transport),
            // so the viewer gets the honest reason instead of an endless waiting screen.
            status.text = when (controller.state().activeTransport) {
                ActiveTransport.INTERNET -> "Ожидание кадров страницы владельца…"
                else -> "Веб-источник показывается только в интернет-комнате"
            }
            status.visibility = View.VISIBLE
        }
    }

    /** The source stopped being a page (or went away): hide the site browser and the picture. */
    private fun closePageSource() {
        if (loadedSiteUrl == null) return
        loadedSiteUrl = null
        siteSourceOwned = false
        siteWebView?.let { it.stopLoading(); it.visibility = View.GONE }
        siteFrameView?.let { it.setImageDrawable(null); it.visibility = View.GONE }
        siteStatusView?.visibility = View.GONE
        maskInputsCheck.visibility = View.GONE
    }

    /**
     * The owner's site browser. Deliberately a **second** WebView: the player WebView hosts the
     * shared page and with it the direct channel — navigating it to the site would kill the
     * stream. Unlike the player WebView, main-frame navigation is the whole point here (§61).
     * Added at index 0 so the frame surface and status strip always draw above it.
     */
    private fun ensureSiteWebView(): WebView {
        siteWebView?.let { return it }
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            webViewClient = object : WebViewClient() {
                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    url?.let {
                        controller.publishPageState(it)
                        siteStatusView?.text = it // runs on the UI thread — the address strip
                    }
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // §62: (re)install the mask script on every navigation; SPA navigations
                    // keep the installed copy.
                    view?.evaluateJavascript(PageMask.SCRIPT, null)
                }
            }
            // §62: the site page pushes its sensitive-field rectangles into this host.
            addJavascriptInterface(SiteMaskBridge(), "PupuMask")
        }
        playbackVideoContainer?.let { container -> container.addView(web, 0) }
        siteWebView = web
        return web
    }

    /** Viewer's frame surface (§122): one ImageView, FIT_CENTER scales every frame into it. */
    private fun ensureSiteFrameView(): ImageView {
        siteFrameView?.let { return it }
        val view = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        playbackVideoContainer?.let { container -> container.addView(view) }
        siteFrameView = view
        return view
    }

    /** Address/status strip above the site and the frames: live URL, or why nothing shows. */
    private fun ensureSiteStatus(): TextView {
        siteStatusView?.let { return it }
        val view = TextView(this).apply {
            setTextColor(Color.parseColor(Ui.TEXT))
            textSize = 13f
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(Color.parseColor("#CC101014"))
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        playbackVideoContainer?.let { container ->
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
            container.addView(view, params)
        }
        siteStatusView = view
        return view
    }

    /** Viewer: one frame arrived over the direct channel — decode here, swap on the UI thread. */
    private fun handleIncomingPageFrame(jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        runOnUiThread {
            if (loadedSiteUrl == null || siteSourceOwned) return@runOnUiThread
            val frame = ensureSiteFrameView()
            frame.setImageBitmap(bitmap)
            frame.visibility = View.VISIBLE
            ensureSiteStatus().text = controller.pageViewerUrl ?: "Кадры страницы владельца"
        }
    }

    /** §124: a PAGE-stream frame for its tile (viewer side; the owner's own tiles get their frames from the dock capture). */
    private fun handleIncomingStreamFrame(sourceId: String, jpeg: ByteArray) {
        // §43 (разрез 7): decide BEFORE the expensive decode — a lazy or frozen tile must
        // not burn the CPU its viewer is trying to save.
        if (tileBoard?.shouldRenderFrame(sourceId) != true) return
        val startedAt = System.nanoTime()
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        noteFrameWork((System.nanoTime() - startedAt) / 1_000_000)
        runOnUiThread { tileBoard?.frame(sourceId, bitmap) }
    }

    /** §43 (разрез 7): measured frame work (encode + decode) → the load level that drives
     *  the §42 capture ladder and the §43 active cap. */
    private val frameLoadMeter = LoadMeter()

    private fun noteFrameWork(workMs: Long) {
        val level = frameLoadMeter.record(workMs)
        if (level == controller.streamLoad) return
        controller.setStreamLoad(level)
        // The cap decides which tiles stay active — re-evaluate on the UI thread.
        runOnUiThread { tileBoard?.load = level }
    }

    /** §62: the site page pushes its sensitive-field rectangles; a payload change restarts
     *  the drop window so a moved field is never covered by a stale rectangle. */
    private inner class SiteMaskBridge {
        @JavascriptInterface
        fun push(payload: String) {
            val state = PageMask.parse(payload) ?: return
            if (state != siteMaskState) {
                siteMaskState = state
                siteMaskChangedAtMs = System.currentTimeMillis()
            }
        }
    }

    /** §62: paints the current sensitive-field rectangles over the frame the viewers get. */
    private fun applySiteMask(bitmap: Bitmap) {
        val state = siteMaskState ?: return
        val rects = PageMask.scaled(state, bitmap.width, bitmap.height)
        if (rects.isEmpty()) return
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        for (rect in rects) {
            val left = rect.x.toFloat().coerceAtLeast(0f)
            val top = rect.y.toFloat().coerceAtLeast(0f)
            val right = (rect.x + rect.w).toFloat().coerceAtMost(bitmap.width.toFloat())
            val bottom = (rect.y + rect.h).toFloat().coerceAtMost(bitmap.height.toFloat())
            if (right > left && bottom > top) canvas.drawRect(left, top, right, bottom, paint)
        }
    }

    // --- screen share (§123, plan slice 3) --------------------------------------------

    /** §63: asks the OS for the screen-capture consent; the service starts after the answer. */
    private fun requestScreenShare(wantRegion: Boolean) {
        if (controller.state().room == null) {
            Toast.makeText(this, "Сначала войдите в комнату", Toast.LENGTH_SHORT).show()
            return
        }
        pendingRegionPick = wantRegion
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_SHARE)
    }

    /** The consent dialog answered: bring the projection up and start the share (or, for a
     *  region, first let the user pick one on the opening frame). */
    private fun onScreenShareConsent(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) return
        if (pendingRegionPick) {
            pickingRegion = true
            ScreenShareService.listener = regionListener
            ScreenShareService.start(this, resultCode, data, outputEnabled = false)
        } else {
            ScreenShareService.start(this, resultCode, data, outputEnabled = true)
            pendingShareAtMs = System.currentTimeMillis()
            controller.startScreenShare("FULL_SCREEN")
        }
        pendingRegionPick = false
    }

    private val regionListener = object : ScreenShareService.Listener {
        override fun onFirstFrame(bitmap: Bitmap) {
            runOnUiThread {
                if (!pickingRegion) return@runOnUiThread
                showRegionPicker(bitmap) { rect ->
                    pickingRegion = false
                    ScreenShareService.listener = null
                    ScreenShareService.applyRegion(rect)
                    pendingShareAtMs = System.currentTimeMillis()
                    controller.startScreenShare(
                        "REGION",
                        "${rect.left},${rect.top},${rect.right},${rect.bottom}",
                    )
                }
            }
        }

        override fun onProjectionError(message: String) {
            runOnUiThread {
                pickingRegion = false
                ScreenShareService.listener = null
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** §64: the user drags the rectangle on the very frame the viewers would receive. */
    private fun showRegionPicker(frame: Bitmap, onPicked: (Rect) -> Unit) {
        val picker = RegionPickerView(this, frame)
        AlertDialog.Builder(this)
            .setTitle("Область показа")
            .setView(picker)
            .setPositiveButton("Показать") { _, _ ->
                val rect = picker.selection
                if (rect.width() < 16 || rect.height() < 16) {
                    // Too small: open again with the same frame instead of silently sharing all.
                    showRegionPicker(frame, onPicked)
                } else {
                    onPicked(rect)
                }
            }
            .setNegativeButton("Отмена") { _, _ -> cancelRegionPick() }
            .setOnCancelListener { cancelRegionPick() }
            .show()
    }

    private fun cancelRegionPick() {
        pickingRegion = false
        ScreenShareService.listener = null
        ScreenShareService.stop(this)
    }

    /** Room-state driven: share row, statuses, the viewer's card, and projection cleanup. */
    private fun renderShareState(state: ClientUiState) {
        val room = state.room
        if (room == null) {
            shareRow.visibility = View.GONE
            soundRow.visibility = View.GONE
            MicCapture.stop()
            VoiceSender.stop()
            ScreenShareService.setSystemAudioWanted(false)
            ScreenShareService.setAppAudioWanted(false, appAudioUid)
            if (ScreenShareService.active) ScreenShareService.stop(this)
            pendingShareAtMs = null
            pickingRegion = false
            ScreenShareService.listener = null
            hideScreenCard()
            return
        }
        shareRow.visibility = View.VISIBLE
        soundRow.visibility = View.VISIBLE
        val share = room.screenShare
        val weAreSharer = share?.sharedByInstallationId == controller.identity.installationId
        shareStartButton.isEnabled = share == null
        shareRegionButton.isEnabled = share == null
        shareAppButton.isEnabled = share == null
        shareStopButton.visibility = if (weAreSharer) View.VISIBLE else View.GONE

        // §66 (slice6а/6б/6в): capture only while the room confirms we are the speaker and a
        // toggle still wants the source; all toggles lock while someone else speaks.
        val weAreSpeaker = room.audioShare?.sharedByInstallationId == controller.identity.installationId
        val someoneSpeaks = room.audioShare != null
        micCheck.isEnabled = weAreSpeaker || !someoneSpeaks
        systemCheck.isEnabled = weAreSpeaker || !someoneSpeaks
        appCheck.isEnabled = weAreSpeaker || !someoneSpeaks
        val wantMic = weAreSpeaker && micWanted
        val wantSystem = weAreSpeaker && systemWanted
        val wantApp = weAreSpeaker && appAudioWanted
        VoiceSender.mixer.setEnabled(AudioMixer.SOURCE_MIC, wantMic)
        VoiceSender.mixer.setEnabled(AudioMixer.SOURCE_SYSTEM, wantSystem && ScreenShareService.systemAudioActive)
        VoiceSender.mixer.setEnabled(AudioMixer.SOURCE_APP, wantApp && ScreenShareService.appAudioActive)
        if (wantMic) MicCapture.start() else MicCapture.stop()
        // Reconcile-safe: an existing projection attaches/detaches the recorders; without
        // one this only records the intent — the consent lives in applyAudioIntent.
        ScreenShareService.setSystemAudioWanted(wantSystem)
        ScreenShareService.setAppAudioWanted(wantApp, appAudioUid)
        if (wantMic || wantSystem || wantApp) VoiceSender.start() else VoiceSender.stop()
        val wantedSources = buildList {
            if (wantMic) add("микрофон")
            if (wantSystem) add("системный звук")
            if (wantApp) add("звук приложения")
        }
        val anyActive = MicCapture.active || ScreenShareService.systemAudioActive || ScreenShareService.appAudioActive
        audioStatusLabel.text = when {
            wantedSources.isNotEmpty() && anyActive -> "Идёт передача: " + wantedSources.joinToString(" + ")
            wantedSources.isNotEmpty() -> "Ждём разрешение…"
            someoneSpeaks -> "Звук: у другого участника"
            else -> " "
        }

        if (weAreSharer) {
            shareStatusLabel.text = shareStatusText(share!!, room)
            if (ScreenShareService.active || pickingRegion) {
                pendingShareAtMs = null
            } else {
                // The room announces our share but no projection is running: either the
                // start is still in flight (a few ms after the consent) or it never came
                // up — the second case must not leave viewers frozen (§123 «корректное
                // завершение», same rule as the desktop's no-surface recovery).
                val pending = pendingShareAtMs
                if (pending == null || System.currentTimeMillis() - pending > 3_000) {
                    pendingShareAtMs = null
                    runCatching { controller.stopScreenShare() }
                }
            }
        } else {
            shareStatusLabel.text = share?.let { shareStatusText(it, room) } ?: " "
            // A refused command or an ended share must not leave the projection running; the
            // wait covers the snapshot round-trip after we sent the share command.
            if (ScreenShareService.active && !pickingRegion) {
                val pending = pendingShareAtMs
                if (pending == null || System.currentTimeMillis() - pending > 3_000) {
                    ScreenShareService.stop(this)
                    pendingShareAtMs = null
                }
            }
            if (!ScreenShareService.active) {
                // The projection is gone (denied, revoked, killed): the picking state with it.
                pendingShareAtMs = null
                pickingRegion = false
                ScreenShareService.listener = null
            }
        }

        val showScreenCard = share != null
        if (showScreenCard) {
            val frame = ensureScreenFrameView()
            applyScreenFrameLayout(frame, weAreSharer)
            frame.visibility = View.VISIBLE
            if (weAreSharer) {
                // Our own preview: a corner thumbnail; the share row already has the status.
                screenStatusView?.visibility = View.GONE
            } else {
                val status = ensureScreenStatus()
                status.text = when (state.activeTransport) {
                    ActiveTransport.INTERNET -> shareStatusText(share!!, room)
                    else -> "Screen share доступен только в интернет-комнате"
                }
                status.visibility = View.VISIBLE
            }
            screenCardShown = true
        } else {
            hideScreenCard()
        }
    }

    /** Viewer: the card fills the video area; sharer: a corner thumbnail of our own output. */
    private fun applyScreenFrameLayout(view: ImageView, weAreSharer: Boolean) {
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        if (weAreSharer) {
            params.width = dp(110)
            params.height = dp(196)
            params.gravity = Gravity.TOP or Gravity.END
            params.setMargins(0, dp(8), dp(8), dp(8))
        } else {
            params.width = FrameLayout.LayoutParams.MATCH_PARENT
            params.height = FrameLayout.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.CENTER
            params.setMargins(0, 0, 0, 0)
        }
        view.layoutParams = params
    }

    private fun hideScreenCard() {
        if (!screenCardShown) return
        screenCardShown = false
        screenFrameView?.let { it.setImageDrawable(null); it.visibility = View.GONE }
        screenStatusView?.visibility = View.GONE
    }

    /** §66: the toggles are the intent — on starts our share (the microphone first needs
     *  its grant, the sound sources their projection consent), off ends ours and the captures. */
    private fun applyAudioIntent() {
        val room = controller.state().room ?: return
        if (micWanted || systemWanted || appAudioWanted) {
            if (micWanted &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MICROPHONE)
                return
            }
            if (room.audioShare == null) runCatching { controller.startAudioShare() }
            if ((systemWanted || appAudioWanted) && !ScreenShareService.active) {
                // Both sound sources ride the same projection as the screen share — one
                // consent covers them; while the screen share already projects, the
                // recorders just attach.
                val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SYSTEM_AUDIO)
            }
        } else {
            ScreenShareService.setSystemAudioWanted(false)
            ScreenShareService.setAppAudioWanted(false, appAudioUid)
            if (room.audioShare?.sharedByInstallationId == controller.identity.installationId) {
                runCatching { controller.stopAudioShare() }
            }
            MicCapture.stop()
            VoiceSender.stop()
        }
    }

    /** §66 slice6в: pick whose sound gets shared — launchable applications, no special
     *  permission; the capture itself filters by the chosen UID. */
    private fun showAppAudioPicker() {
        Thread({
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = packageManager.queryIntentActivities(launcher, 0)
                .filter { it.activityInfo?.applicationInfo != null }
                .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
            runOnUiThread {
                if (resolved.isEmpty()) {
                    suppressAppToggle = true
                    appCheck.isChecked = false
                    suppressAppToggle = false
                    Toast.makeText(this, "Нет запускаемых приложений", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val labels = resolved.map { it.loadLabel(packageManager).toString() }
                AlertDialog.Builder(this)
                    .setTitle("Звук приложения")
                    .setItems(labels.toTypedArray()) { _, which ->
                        appAudioUid = resolved[which].activityInfo.applicationInfo.uid
                        appAudioWanted = true
                        suppressAppToggle = true
                        appCheck.isChecked = true
                        suppressAppToggle = false
                        applyAudioIntent()
                        render(controller.state())
                    }
                    .setNegativeButton("Отмена") { _, _ -> cancelAppAudioPick() }
                    .setOnCancelListener { cancelAppAudioPick() }
                    .show()
            }
        }, "pupu-app-list").apply {
            isDaemon = true
            start()
        }
    }

    private fun cancelAppAudioPick() {
        appAudioWanted = false
        suppressAppToggle = true
        appCheck.isChecked = false
        suppressAppToggle = false
        render(controller.state())
    }

    /** §66 viewer side: decoded PCM into an AudioTrack — created lazily, closed on exit;
     *  the track's own buffer paces the writes, so the pull chain never carries a clock. */
    private fun playSharedVoice(pcm: ShortArray) {
        try {
            val track = synchronized(voiceTrackLock) {
                voiceTrack ?: run {
                    val rate = AudioStreamSpec.SAMPLE_RATE
                    val channel = AudioFormat.CHANNEL_OUT_MONO
                    val encoding = AudioFormat.ENCODING_PCM_16BIT
                    val minBuffer = AudioTrack.getMinBufferSize(rate, channel, encoding)
                    @Suppress("DEPRECATION")
                    val opened = AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        rate,
                        channel,
                        encoding,
                        maxOf(minBuffer, pcm.size * 2 * 5),
                        AudioTrack.MODE_STREAM,
                    )
                    opened.play()
                    voiceTrack = opened
                    opened
                }
            }
            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                bytes[i * 2] = (pcm[i].toInt() and 0xFF).toByte()
                bytes[i * 2 + 1] = (pcm[i].toInt() shr 8).toByte()
            }
            track.write(bytes, 0, bytes.size)
        } catch (_: Throwable) {
            // A device that disappeared must not kill the pull chain; the next frame retries.
        }
    }

    private fun closeVoiceTrack() {
        synchronized(voiceTrackLock) {
            runCatching { voiceTrack?.stop() }
            runCatching { voiceTrack?.release() }
            voiceTrack = null
        }
    }

    private fun shareStatusText(share: app.pupu.watch.core.room.ScreenShareInfo, room: RoomState): String {
        val type = when (share.sourceType) {
            app.pupu.watch.core.source.SourceType.FULL_SCREEN -> "весь экран"
            app.pupu.watch.core.source.SourceType.REGION -> "область"
            app.pupu.watch.core.source.SourceType.APPLICATION -> "приложение"
            else -> share.sourceType.name.lowercase()
        }
        if (share.sharedByInstallationId == controller.identity.installationId) return "Идёт показ: $type"
        val nickname = room.participants.values
            .find { it.installationId == share.sharedByInstallationId }?.nickname ?: "участник"
        return "Показывает $nickname · $type"
    }

    /** Sharer's preview or viewer's card: one frame of the shared screen — decode here,
     *  swap on the UI thread (the card exists for both roles since §123 preview). */
    private fun handleIncomingScreenFrame(jpeg: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        runOnUiThread {
            if (!screenCardShown) return@runOnUiThread
            val frame = ensureScreenFrameView()
            frame.setImageBitmap(bitmap)
            frame.visibility = View.VISIBLE
        }
    }

    private fun ensureScreenFrameView(): ImageView {
        screenFrameView?.let { return it }
        val view = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        playbackVideoContainer?.let { container -> container.addView(view) }
        screenFrameView = view
        return view
    }

    private fun ensureScreenStatus(): TextView {
        screenStatusView?.let { return it }
        val view = TextView(this).apply {
            setTextColor(Color.parseColor(Ui.TEXT))
            textSize = 13f
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(Color.parseColor("#CC101014"))
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        playbackVideoContainer?.let { container ->
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            )
            container.addView(view, params)
        }
        screenStatusView = view
        return view
    }

    /**
     * One capture opportunity (runs on the UI thread — `View.draw` demands it): skip unless a
     * viewer is actually waiting for a frame, draw the site into a bitmap and JPEG it on the
     * background executor. The bitmap is handed over whole, so the UI thread never waits for
     * the encoder and the encoder never touches a view.
     */
    private fun captureSiteFrame() {
        val web = siteWebView ?: return
        if (web.visibility != View.VISIBLE) return
        if (!controller.pageFrameDue()) return
        val width = web.width
        val height = web.height
        if (width <= 0 || height <= 0) return
        val maskOn = controller.playerPreferences().pageMaskInputs
        val capturedAtMs = System.currentTimeMillis()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val drawn = runCatching { web.draw(canvas) }.isSuccess
        if (!drawn) {
            bitmap.recycle()
            return
        }
        pageEncodeExecutor.execute {
            try {
                // §62: a frame captured before the newest mask arrived may show a field that
                // just appeared or moved — drop it; the next tick carries current rectangles.
                if (maskOn && capturedAtMs < siteMaskChangedAtMs) return@execute
                if (maskOn) applySiteMask(bitmap)
                val out = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 70, out)) return@execute
                val bytes = out.toByteArray()
                if (bytes.isEmpty()) return@execute
                if (width != lastCaptureWidth || height != lastCaptureHeight) {
                    lastCaptureWidth = width
                    lastCaptureHeight = height
                    controller.configurePageStream(width, height, controller.pageStreamFps())
                }
                controller.pageFrameReady(bytes)
            } finally {
                bitmap.recycle()
            }
        }
    }

    /**
     * §124 разрез 5: OUR own PAGE-stream browsers — one WebView per stream, living in the
     * visible dock. The carrier must stay VISIBLE and laid out (a GONE WebView stops
     * rendering — the desktop 4б lesson, same reason the desktop dock exists): each cell
     * clips a full capture-sized WebView, so the corner the owner sees is the live
     * self-preview while viewers receive the whole frame.
     *
     * Diff-based: closed streams destroy their browser, new ones load their url, a changed
     * url reloads. Runs on the UI thread (from render), like every other view mutation.
     */
    private fun syncStreamSites(sites: Map<String, String>) {
        for (id in streamSites.keys.filter { it !in sites }.toList()) {
            val web = streamSites.remove(id) ?: continue
            (web.parent as? View)?.let { streamDockRow.removeView(it) }
            streamSiteUrls.remove(id)
            streamSiteSizes.remove(id)
            runCatching { web.stopLoading(); web.destroy() }
        }
        for ((id, url) in sites) {
            val web = streamSites[id] ?: createStreamSiteWebView(id).also { streamSites[id] = it }
            if (streamSiteUrls[id] != url) {
                streamSiteUrls[id] = url
                web.loadUrl(url)
            }
        }
        val visible = sites.isNotEmpty()
        streamDockLabel.visibility = if (visible) View.VISIBLE else View.GONE
        streamDockRow.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** One dock cell: a small box clipping a full capture-sized browser (see [syncStreamSites]). */
    private fun createStreamSiteWebView(sourceId: String): WebView {
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            // A site browser, not the player page: main-frame navigation is the whole point.
            webViewClient = object : WebViewClient() {}
            layoutParams = FrameLayout.LayoutParams(STREAM_CAPTURE_W, STREAM_CAPTURE_H)
        }
        val cell = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(STREAM_CELL_W), dp(STREAM_CELL_H)).apply {
                if (streamDockRow.childCount > 0) leftMargin = dp(4)
            }
            setBackgroundColor(Color.BLACK)
            addView(web)
        }
        streamDockRow.addView(cell)
        return web
    }

    /**
     * §124 разрез 5: one capture opportunity per own PAGE stream — the same due-gate as the
     * desktop engine: viewers drive the pump (`streamFrameDue`), and without viewers the
     * visible self-tile keeps the capture alive. Encode on the background executor; a
     * self-view frame hands the bitmap straight to the tile (no decode round-trip).
     */
    private fun captureStreamSites() {
        if (streamSites.isEmpty()) return
        for ((id, web) in streamSites) {
            if (web.visibility != View.VISIBLE) continue
            val width = web.width
            val height = web.height
            if (width <= 0 || height <= 0) continue
            val rendered = id in (tileBoard?.renderedKeys ?: emptySet())
            val due = if (controller.streamActive(id)) controller.streamFrameDue(id) else rendered
            if (!due) continue
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            if (!runCatching { web.draw(canvas) }.isSuccess) {
                bitmap.recycle()
                continue
            }
            pageEncodeExecutor.execute {
                var handedToTile = false
                var wire: Bitmap = bitmap
                try {
                    // §42 (разрез 7): the owner's class + load decide the WIRE resolution —
                    // scale before the encode and report the size the viewers actually get;
                    // the self-view tile keeps the full bitmap (its cell is small anyway).
                    val encodeStartedAt = System.nanoTime()
                    val scale = controller.streamScale(id).coerceIn(0.1f, 1f)
                    if (scale < 0.999f) {
                        val scaledWidth = (bitmap.width * scale).toInt().coerceAtLeast(1)
                        val scaledHeight = (bitmap.height * scale).toInt().coerceAtLeast(1)
                        wire = Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
                    }
                    val out = ByteArrayOutputStream()
                    if (!wire.compress(Bitmap.CompressFormat.JPEG, 70, out)) return@execute
                    noteFrameWork((System.nanoTime() - encodeStartedAt) / 1_000_000)
                    val bytes = out.toByteArray()
                    if (bytes.isEmpty()) return@execute
                    val size = wire.width to wire.height
                    if (streamSiteSizes[id] != size) {
                        streamSiteSizes[id] = size
                        controller.configureStream(id, wire.width, wire.height, controller.streamFps(id))
                    }
                    controller.streamFrameReady(id, bytes)
                    if (rendered) {
                        // Our own stream: the captured frame IS the self-view of its tile.
                        handedToTile = true
                        runOnUiThread { tileBoard?.frame(id, bitmap) }
                    }
                } finally {
                    if (wire !== bitmap) wire.recycle()
                    if (!handedToTile) bitmap.recycle()
                }
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SUBTITLES) {
            if (resultCode != RESULT_OK || data == null) return
            val subtitleUris = mutableListOf<Uri>()
            data.clipData?.let { clip ->
                for (index in 0 until clip.itemCount) subtitleUris.add(clip.getItemAt(index).uri)
            }
            data.data?.let { uri -> if (uri !in subtitleUris) subtitleUris.add(uri) }
            if (subtitleUris.isNotEmpty()) loadSubtitleUris(subtitleUris)
            return
        }
        if (requestCode == REQUEST_LOCAL_FILE) {
            if (resultCode == RESULT_OK) data?.data?.let(::startLocalFileFrom)
            return
        }
        if (requestCode == REQUEST_SCREEN_SHARE) {
            onScreenShareConsent(resultCode, data)
            return
        }
        if (requestCode == REQUEST_SYSTEM_AUDIO) {
            if (resultCode == RESULT_OK && data != null) {
                ScreenShareService.startForAudio(this, resultCode, data)
            } else {
                systemCheck.isChecked = false
                Toast.makeText(this, "Без разрешения системный звук недоступен", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode != REQUEST_CHAT_IMAGES || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<Uri>()
        data.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) uris.add(clip.getItemAt(index).uri)
        }
        data.data?.let { uri -> if (uri !in uris) uris.add(uri) }
        if (uris.isEmpty()) return
        Thread({
            val encoded = uris.map { uri -> uri to runCatching { encodeChatImageUri(uri) }.getOrNull() }
            runOnUiThread {
                val failed = encoded.count { it.second == null }
                encoded.mapNotNull { it.second }.forEach(controller::sendChatImage)
                if (failed > 0) Toast.makeText(this, "Не удалось подготовить изображений: $failed", Toast.LENGTH_SHORT).show()
            }
        }, "pupu-chat-encode-android").apply { isDaemon = true; start() }
    }

    private fun encodeChatImageUri(uri: Uri): String? {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val mime = contentResolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
        val direct = "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        if (direct.length <= ChatLimits.MAX_IMAGE_DATA_URL_LENGTH) return direct

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2

        repeat(6) {
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            for (quality in intArrayOf(85, 70, 55, 40)) {
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val url = "data:image/jpeg;base64,${Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)}"
                if (url.length <= ChatLimits.MAX_IMAGE_DATA_URL_LENGTH) return url
            }
            sample *= 2
        }
        return null
    }

    private fun chatImageBitmap(imageUrl: String?): Bitmap? {
        if (imageUrl.isNullOrBlank() || !imageUrl.startsWith("data:image/")) return null
        chatBitmapCache[imageUrl]?.let { return it }
        val bitmap = runCatching {
            val comma = imageUrl.indexOf(',')
            if (comma < 0) return null
            val bytes = Base64.decode(imageUrl.substring(comma + 1), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 720) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
        chatBitmapCache[imageUrl] = bitmap
        if (chatBitmapCache.size > 32) {
            val oldest = chatBitmapCache.keys.firstOrNull { it != imageUrl }
            if (oldest != null) chatBitmapCache.remove(oldest)
        }
        return bitmap
    }

    private fun renderPrimaryActions(inRoom: Boolean) {
        primaryActions.removeAllViews()
        if (inRoom) {
            primaryActions.addView(smallButton("Приглашение") { createInvite() })
            primaryActions.addView(smallButton("Ссылка") { copyRoomLink() })
            primaryActions.addView(smallButton("Меню") { showOverflowMenu() })
        } else {
            primaryActions.addView(smallButton("Создать") { showCreateRoomDialog(lan = false) })
            primaryActions.addView(smallButton("Войти") { showJoinDialog(null) })
            primaryActions.addView(smallButton("Меню") { showOverflowMenu() })
        }
    }

    private fun showOverflowMenu() {
        val inRoom = controller.state().room != null
        val items = mutableListOf<Pair<String, () -> Unit>>()
        if (!inRoom) {
            items += "Создать интернет-комнату" to { showCreateRoomDialog(lan = false) }
            items += "Войти по коду или ссылке" to { showJoinDialog(null) }
            items += "Локальная сеть" to { withLanAccess { controller.startLanDiscovery() } }
            items += "Создать локальную комнату" to { withLanAccess { controller.startLanDiscovery(); showCreateRoomDialog(lan = true) } }
        } else {
            items += "Скопировать ссылку комнаты" to ::copyRoomLink
            items += "Создать приглашение" to ::createInvite
            items += "Настройки комнаты" to ::showRoomSettingsDialog
            items += "Права комнаты" to ::showDefaultPermissionDialog
            items += "Блокировки" to ::showBansDialog
            items += "Обновить локальную сеть" to { withLanAccess { controller.startLanDiscovery() } }
            items += "Обновить подключение" to { controller.refreshConnection() }
            items += "Выйти из комнаты" to { controller.leaveCurrent() }
        }
        items += "Профиль" to ::showProfileDialog
        items += "Новые комнаты" to ::showNewRoomTemplateDialog

        AlertDialog.Builder(this)
            .setTitle("Действия")
            .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showParticipantActionsDialog(participant: app.pupu.watch.core.room.Participant) {
        val nickname = participant.nickname
        val items = arrayOf("Права", "Кик", "Бан", "Сделать владельцем")
        AlertDialog.Builder(this)
            .setTitle(nickname)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showIndividualPermissionDialog(participant.installationId, nickname)
                    1 -> controller.kick(participant.id)
                    2 -> controller.ban(participant.id)
                    3 -> controller.transferOwnership(participant.id)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showCreateRoomDialog(lan: Boolean) {
        val template = controller.state().newRoomTemplate
        val name = EditText(this).apply { hint = "Название"; setText(if (lan) "Локальная комната" else "Комната") }
        val password = EditText(this).apply { hint = "Пароль (необязательно)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val hidden = CheckBox(this).apply { text = "Скрытая"; isChecked = template.visibility == RoomVisibility.HIDDEN }
        val closed = CheckBox(this).apply { text = "Закрытая"; isChecked = template.accessMode == RoomAccessMode.CLOSED }
        val approval = CheckBox(this).apply { text = "Подтверждать вход"; isChecked = template.manualApproval }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(password); addView(hidden); addView(closed); addView(approval) }
        AlertDialog.Builder(this).setTitle("Создание комнаты").setView(box)
            .setPositiveButton("Создать") { _, _ ->
                val pass = password.text.toString().takeIf(String::isNotEmpty)
                val settings = RoomSettings(
                    name = name.text.toString().trim().ifEmpty { "Комната" },
                    visibility = if (hidden.isChecked) RoomVisibility.HIDDEN else RoomVisibility.VISIBLE,
                    accessMode = if (closed.isChecked) RoomAccessMode.CLOSED else RoomAccessMode.OPEN,
                    passwordRequired = pass != null,
                    manualApproval = approval.isChecked,
                )
                if (lan) controller.createLanRoom(settings, pass) else controller.createInternetRoom(settings, pass)
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showJoinDialog(initialLocator: String?) {
        val locator = EditText(this).apply {
            hint = "Код (AAAAA-BBBBB) или ссылка"
            if (!initialLocator.isNullOrBlank()) setText(initialLocator)
        }
        val password = EditText(this).apply { hint = "Пароль"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val invite = EditText(this).apply { hint = "Приглашение (если закрытая)" }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(locator); addView(password); addView(invite) }
        AlertDialog.Builder(this).setTitle("Вход в комнату").setView(box)
            .setPositiveButton("Войти") { _, _ ->
                val value = locator.text.toString().trim()
                if (value.isNotEmpty()) controller.joinRoom(
                    value,
                    password.text.toString().takeIf(String::isNotEmpty),
                    invite.text.toString().trim().takeIf(String::isNotEmpty),
                )
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showLanJoinDialog(room: DiscoveredLanRoom) {
        val password = if (room.advertisement.requiresPassword) EditText(this).apply {
            hint = "Пароль"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else null
        val invite = if (room.advertisement.accessMode == RoomAccessMode.CLOSED) EditText(this).apply { hint = "Приглашение" } else null
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; password?.let(::addView); invite?.let(::addView) }
        AlertDialog.Builder(this).setTitle(room.advertisement.name).setView(box)
            .setPositiveButton("Войти") { _, _ -> controller.joinLanRoom(room, password?.text?.toString(), invite?.text?.toString()) }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showProfileDialog() {
        val state = controller.state()
        val nickname = EditText(this).apply { hint = "Ник"; setText(state.profile.nickname) }
        val description = EditText(this).apply { hint = "Описание"; setText(state.profile.description.orEmpty()) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(nickname); addView(description) }
        AlertDialog.Builder(this).setTitle("Профиль").setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                runCatching { controller.updateProfile(nickname.text.toString(), description.text.toString()) }
                    .onFailure { Toast.makeText(this, it.message ?: "Не удалось сохранить профиль", Toast.LENGTH_LONG).show() }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showNewRoomTemplateDialog() {
        val current = controller.state().newRoomTemplate
        val hidden = CheckBox(this).apply { text = "Скрытая"; isChecked = current.visibility == RoomVisibility.HIDDEN }
        val closed = CheckBox(this).apply { text = "Закрытая (по приглашению)"; isChecked = current.accessMode == RoomAccessMode.CLOSED }
        val approval = CheckBox(this).apply { text = "Подтверждать вход"; isChecked = current.manualApproval }
        val permissionChecks = Permission.entries.associateWith { permission ->
            CheckBox(this).apply { text = permissionLabel(permission); isChecked = current.permissions[permission] == true }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(hidden); addView(closed); addView(approval)
            addView(sectionTitle("Права по умолчанию"))
            permissionChecks.values.forEach(::addView)
        }
        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this).setTitle("Новые комнаты").setView(scroll)
            .setPositiveButton("Сохранить") { _, _ ->
                controller.updateNewRoomTemplate(current.copy(
                    visibility = if (hidden.isChecked) RoomVisibility.HIDDEN else RoomVisibility.VISIBLE,
                    accessMode = if (closed.isChecked) RoomAccessMode.CLOSED else RoomAccessMode.OPEN,
                    manualApproval = approval.isChecked,
                    permissions = permissionChecks.mapValues { it.value.isChecked },
                ))
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showRoomSettingsDialog() {
        val current = controller.state().room?.settings ?: return
        val name = EditText(this).apply { hint = "Название"; setText(current.name) }
        val hidden = CheckBox(this).apply { text = "Скрытая"; isChecked = current.visibility == RoomVisibility.HIDDEN }
        val closed = CheckBox(this).apply { text = "Закрытая (по приглашению)"; isChecked = current.accessMode == RoomAccessMode.CLOSED }
        val approval = CheckBox(this).apply { text = "Подтверждать вход"; isChecked = current.manualApproval }
        val passwordMode = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Пароль не менять", "Установить новый пароль", "Отключить пароль"))
        }
        val password = EditText(this).apply { hint = "Новый пароль"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(name); addView(hidden); addView(closed); addView(approval); addView(passwordMode); addView(password) }
        AlertDialog.Builder(this).setTitle("Настройки комнаты").setView(box)
            .setPositiveButton("Сохранить") { _, _ ->
                val normalizedName = name.text.toString().trim().ifEmpty { current.name }
                val visibility = if (hidden.isChecked) RoomVisibility.HIDDEN else RoomVisibility.VISIBLE
                val access = if (closed.isChecked) RoomAccessMode.CLOSED else RoomAccessMode.OPEN
                if (normalizedName != current.name) controller.setRoomName(normalizedName)
                if (visibility != current.visibility) controller.setVisibility(visibility)
                if (access != current.accessMode) controller.setAccessMode(access)
                if (approval.isChecked != current.manualApproval) controller.setManualApproval(approval.isChecked)
                when (passwordMode.selectedItemPosition) {
                    1 -> {
                        val value = password.text.toString()
                        if (value.isNotEmpty()) controller.setRoomPassword(value)
                        else Toast.makeText(this, "Новый пароль не задан", Toast.LENGTH_SHORT).show()
                    }
                    2 -> controller.setRoomPassword(null)
                }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showDefaultPermissionDialog() {
        val room = controller.state().room ?: return
        showPermissionDialog("Права комнаты", room.permissions.defaults) { permission, allowed ->
            controller.setDefaultPermission(permission, allowed)
        }
    }

    private fun showIndividualPermissionDialog(installationId: InstallationId, nickname: String) {
        val room = controller.state().room ?: return
        val effective = Permission.entries.associateWith { room.permissions.isAllowed(installationId, it) }
        showPermissionDialog("Права: $nickname", effective) { permission, allowed ->
            controller.setIndividualPermission(installationId, permission, allowed)
        }
    }

    private fun showPermissionDialog(title: String, current: Map<Permission, Boolean>, apply: (Permission, Boolean) -> Unit) {
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Permission.entries.map(::permissionLabel))
        }
        val allowed = CheckBox(this).apply { text = "Разрешено"; isChecked = current[Permission.entries.first()] == true }
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                allowed.isChecked = current[Permission.entries[position]] == true
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(spinner); addView(allowed) }
        AlertDialog.Builder(this).setTitle(title).setView(box)
            .setPositiveButton("Применить") { _, _ -> apply(Permission.entries[spinner.selectedItemPosition], allowed.isChecked) }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showBansDialog() {
        val room = controller.state().room ?: return
        if (room.bannedInstallations.isEmpty()) {
            Toast.makeText(this, "В комнате нет заблокированных пользователей", Toast.LENGTH_SHORT).show()
            return
        }
        val values = room.bannedInstallations.sortedBy { it.value }
        val labels = values.map { it.value }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Блокировки")
            .setItems(labels) { _, which ->
                val selected = values[which]
                AlertDialog.Builder(this).setMessage("Разблокировать ${selected.value}?")
                    .setPositiveButton("Разблокировать") { _, _ -> controller.unban(selected) }
                    .setNegativeButton("Отмена", null).show()
            }.setNegativeButton("Закрыть", null).show()
    }

    private fun copyRoomLink() {
        val room = controller.state().room ?: return
        copyToClipboard(RoomLocator.link(room.id), "Ссылка комнаты скопирована")
    }

    private fun copyToClipboard(value: String, message: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Pupu Watch", value))
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun createInvite() {
        val room = controller.state().room ?: return
        Thread({
            runCatching { controller.createInvite() }.onSuccess { token ->
                val link = RoomLocator.link(room.id, token)
                runOnUiThread {
                    copyToClipboard(link, "Ссылка приглашения скопирована")
                }
            }
        }, "pupu-create-invite-android").apply { isDaemon = true }.start()
    }

    private fun withLanAccess(action: () -> Unit) {
        lanActionAfterPermission = action
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), REQUEST_LAN)
            return
        }
        enableMulticast()
        lanActionAfterPermission = null
        action()
    }

    /** The media notification (§95) needs the POST_NOTIFICATIONS grant on Android 13+. */
    private fun requestPlaybackNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MICROPHONE) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (micWanted) applyAudioIntent()
            } else {
                micCheck.isChecked = false
                Toast.makeText(this, "Без доступа к микрофону показ звука невозможен", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode != REQUEST_LAN) return
        val action = lanActionAfterPermission
        lanActionAfterPermission = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            enableMulticast()
            action?.invoke()
        } else {
            Toast.makeText(this, "Без доступа к локальной сети LAN-комнаты недоступны", Toast.LENGTH_LONG).show()
        }
    }

    private fun enableMulticast() {
        if (multicastLock?.isHeld == true) return
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("pupu-watch-lan").apply { setReferenceCounted(false); acquire() }
    }

    override fun onDestroy() {
        // The WebView is going away with this activity; the controller must not push into it.
        // §81.2: a real exit takes the bubble with it (rotation keeps it — onCreate adopts).
        if (!isChangingConfigurations) destroyOverlayQuietly()
        controller.p2pPageSink = null
        controller.removeListener(stateListener)
        playbackUiHandler.removeCallbacks(playbackPositionTick)
        playbackUiHandler.removeCallbacks(pageCaptureTick)
        pageEncodeExecutor.shutdownNow()
        // The player is process-scoped (§95): a destroyed activity must not stop the playback
        // the foreground service is keeping alive. It idles without media items and decoder.
        NativePlayer.onError = null
        exoPlayer = null
        playbackWebView?.let { web ->
            runCatching {
                (web.parent as? android.view.ViewGroup)?.removeView(web)
                web.destroy()
            }
        }
        playbackWebView = null
        controller.onPageFrame = null
        controller.onStreamFrame = null
        controller.onReaction = null
        controller.onScreenFrame = null
        controller.onScreenPreview = null
        controller.onAudioPcm = null
        // §124 разрез 5: release tile players and destroy the dock browsers.
        tileBoard?.shutdown()
        tileBoard = null
        for (web in streamSites.values) {
            runCatching { web.stopLoading(); web.destroy() }
        }
        streamSites.clear()
        streamSiteUrls.clear()
        streamSiteSizes.clear()
        if (VoiceSender.controller === controller) VoiceSender.controller = null
        closeVoiceTrack()
        if (!isChangingConfigurations) {
            // The microphone belongs to the room session, not to this activity instance —
            // but a real exit must not keep recording.
            MicCapture.stop()
            VoiceSender.stop()
        }
        if (ScreenShareService.controller === controller) ScreenShareService.controller = null
        ScreenShareService.listener = null
        siteWebView?.let { web ->
            runCatching {
                (web.parent as? android.view.ViewGroup)?.removeView(web)
                web.destroy()
            }
        }
        siteWebView = null
        siteFrameView = null
        siteStatusView = null
        loadedSiteUrl = null
        if (!isChangingConfigurations) {
            controller.close()
            // The projection belongs to this room session: closing the app must not leave a
            // foreground service capturing the screen in the background.
            ScreenShareService.stop(this)
        }
        multicastLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply { this.text = text; setOnClickListener { action() } }
    private fun smallButton(text: String, action: () -> Unit) = Button(this).apply { this.text = text; setOnClickListener { action() } }
    private fun sectionTitle(text: String) = TextView(this).apply { this.text = text; textSize = 18f; setPadding(0, dp(14), 0, dp(6)) }
    private fun localRoomLabel(room: DiscoveredLanRoom): String = buildString {
        append(room.advertisement.name)
        if (room.advertisement.requiresPassword) append(" · пароль")
        if (room.advertisement.requiresApproval) append(" · подтверждение")
        if (room.advertisement.accessMode == RoomAccessMode.CLOSED) append(" · закрытая")
    }
    private fun permissionLabel(permission: Permission): String = when (permission) {
        Permission.CHANGE_ROOM_SETTINGS -> "Изменять настройки комнаты"
        Permission.CHAT -> "Чат"
        Permission.SEND_IMAGES -> "Изображения"
        Permission.SCREEN_SHARE -> "Весь экран"
        Permission.SHARE_APPLICATION -> "Приложение"
        Permission.SHARE_REGION -> "Область экрана"
        Permission.SHARE_LOCAL_FILE -> "Локальный файл"
        Permission.SERVICE_VIDEO -> "Видео-сервис"
        Permission.WEB_SOURCE -> "Веб-источник"
        Permission.SUGGEST_CONTENT -> "Предложения контента"
        Permission.ADD_TO_QUEUE -> "Добавление в очередь"
        Permission.REACTIONS -> "Реакции"
        Permission.SOUNDBOARD -> "Soundboard"
        Permission.MICROPHONE -> "Микрофон"
    }
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** §81.2: one live bubble window — view + layout params + its own video surface. */
    private class OverlayBubble(
        val view: View,
        val params: WindowManager.LayoutParams,
        val video: PlayerView,
    )

    companion object {
        /** §81.2: the bubble belongs to the PROCESS — a rotation adopts it, never duplicates. */
        @Volatile
        private var liveBubble: OverlayBubble? = null

        /** The bubble's size in dp — a readable 16:9 video that stays out of the way. */
        private const val OVERLAY_WIDTH_DP = 320
        private const val OVERLAY_HEIGHT_DP = 200

        private const val REQUEST_LAN = 1001
        private const val REQUEST_CHAT_IMAGES = 1002
        private const val REQUEST_SUBTITLES = 1003
        private const val REQUEST_NOTIFICATIONS = 1004
        private const val REQUEST_LOCAL_FILE = 1005
        private const val REQUEST_SCREEN_SHARE = 1006
        private const val REQUEST_MICROPHONE = 1007
        private const val REQUEST_SYSTEM_AUDIO = 1008

        // §124 разрез 5: the owner's stream dock — a cell small enough to fit several on a
        // phone, clipping a full capture-sized WebView so viewers get a decent frame.
        private const val STREAM_CELL_W = 160
        private const val STREAM_CELL_H = 90
        private const val STREAM_CAPTURE_W = 640
        private const val STREAM_CAPTURE_H = 360

        /** Visible build stamp in the app title — tells the user which APK is actually running. */
        private const val BUILD_STAMP = "22.10.24"

        /**
         * After a local user action (pause/play/seek) the next authoritative playback_state may
         * still be the pre-action one; syncing to it used to rewind the video or toggle playback
         * back. Skip room-sync for this long so the local intent wins the race.
         */
        private const val SYNC_GUARD_MS = 2_000L

        /** [SubtitleTrack.id] prefix for tracks downloaded from the video's own service (§69). */
        private const val SOURCE_TRACK_PREFIX = "source::"
    }
}

/**
 * §64: the user drags a rectangle over the first captured frame; only that rectangle is
 * shared afterwards. The frame itself is drawn here (FIT_CENTER), the area outside the
 * selection is dimmed, and touches are mapped from view coordinates back to bitmap pixels —
 * the rectangle the service receives is in screen coordinates, which is exactly what the
 * crop needs.
 */
private class RegionPickerView(
    context: Context,
    private val bitmap: Bitmap,
) : View(context) {
    /** The chosen rectangle in bitmap (= screen) pixels. */
    val selection = Rect()

    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val borderPaint = Paint().apply {
        color = 0xFF4A9EFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    /** The bitmap drawn with FIT_CENTER inside this view. */
    private fun fitted(): RectF {
        val scale = minOf(width.toFloat() / bitmap.width, height.toFloat() / bitmap.height)
        val w = bitmap.width * scale
        val h = bitmap.height * scale
        return RectF((width - w) / 2f, (height - h) / 2f, (width + w) / 2f, (height + h) / 2f)
    }

    private fun toBitmapPoint(x: Float, y: Float, fit: RectF): Pair<Int, Int> {
        val bx = ((x - fit.left) * bitmap.width / fit.width()).toInt().coerceIn(0, bitmap.width)
        val by = ((y - fit.top) * bitmap.height / fit.height()).toInt().coerceIn(0, bitmap.height)
        return bx to by
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val fit = fitted()
        if (fit.width() <= 0f || fit.height() <= 0f) return
        canvas.drawBitmap(bitmap, null, fit, null)
        if (selection.isEmpty) return
        val left = fit.left + selection.left * fit.width() / bitmap.width
        val top = fit.top + selection.top * fit.height() / bitmap.height
        val right = fit.left + selection.right * fit.width() / bitmap.width
        val bottom = fit.top + selection.bottom * fit.height() / bitmap.height
        // Dim everything inside the picture except the chosen rectangle.
        canvas.drawRect(fit.left, fit.top, fit.right, top, dimPaint)
        canvas.drawRect(fit.left, bottom, fit.right, fit.bottom, dimPaint)
        canvas.drawRect(fit.left, top, left, bottom, dimPaint)
        canvas.drawRect(right, top, fit.right, bottom, dimPaint)
        canvas.drawRect(left, top, right, bottom, borderPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val fit = fitted()
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                downX = event.x
                downY = event.y
                selection.setEmpty()
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val (x1, y1) = toBitmapPoint(downX, downY, fit)
                val (x2, y2) = toBitmapPoint(event.x, event.y, fit)
                selection.set(
                    minOf(x1, x2),
                    minOf(y1, y2),
                    maxOf(x1, x2),
                    maxOf(y1, y2),
                )
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                dragging = false
                if (selection.width() < 16 || selection.height() < 16) selection.setEmpty()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
