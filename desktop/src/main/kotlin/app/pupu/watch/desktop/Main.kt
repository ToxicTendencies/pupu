package app.pupu.watch.desktop

import app.pupu.watch.client.*
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.chat.ChatLimits
import app.pupu.watch.core.chat.ChatMessage
import app.pupu.watch.core.chat.ChatMessageKind
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.lan.DiscoveredLanRoom
import app.pupu.watch.core.room.*
import com.formdev.flatlaf.FlatDarkLaf
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseAdapter
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.swing.*
import javax.swing.border.Border
import javax.swing.border.EmptyBorder
import javax.swing.filechooser.FileNameExtensionFilter
import java.awt.Color
import kotlin.math.max

fun main(args: Array<String>) {
    applySystemLookAndFeel()
    if (args.any { it == "--print-data-dir" }) {
        println(DesktopPaths.resolve(args).dataDirectory.absolutePath)
        return
    }
    SwingUtilities.invokeLater {
        val paths = DesktopPaths.resolve(args)
        val backend = System.getenv("PUPU_BACKEND_URL")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("pupu.backend.url")?.takeIf { it.isNotBlank() }
            ?: "ws://127.0.0.1:8080/ws"
        val fallbacks = (System.getenv("PUPU_BACKEND_FALLBACKS")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("pupu.backend.fallbacks")?.takeIf { it.isNotBlank() })
            ?.split(',')?.map(String::trim)?.filter(String::isNotBlank).orEmpty()
        val controller = RoomClientController(paths.dataDirectory, BackendEndpoints(backend, fallbacks))
        val window = PupuWindow(controller, paths)
        window.isVisible = true
        args.firstOrNull { it.startsWith("pupuwatch://", ignoreCase = true) }?.let { locator ->
            SwingUtilities.invokeLater { window.openLocator(locator) }
        }
    }
}

private data class DesktopPaths(val dataDirectory: File, val portable: Boolean) {
    companion object {
        fun resolve(args: Array<String>): DesktopPaths {
            val applicationDirectory = detectApplicationDirectory()
            val portable = args.any { it == "--portable" }
                || System.getenv("PUPU_PORTABLE") == "1"
                || File(applicationDirectory, "pupu-portable.marker").isFile
            val dir = if (portable) {
                val explicitHome = System.getenv("PUPU_PORTABLE_HOME")?.takeIf { it.isNotBlank() }
                    ?: System.getProperty("pupu.portable.home")?.takeIf { it.isNotBlank() }
                File(explicitHome?.let(::File) ?: applicationDirectory, "data")
            } else {
                val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
                File(appData ?: File(System.getProperty("user.home"), ".pupu-watch").absolutePath, "PupuWatch")
            }
            dir.mkdirs()
            return DesktopPaths(dir, portable)
        }

        private fun detectApplicationDirectory(): File {
            val command = runCatching { ProcessHandle.current().info().command().orElse(null) }.getOrNull()
            if (!command.isNullOrBlank()) {
                val executable = File(command)
                val lower = executable.name.lowercase()
                if (lower !in setOf("java", "java.exe", "javaw", "javaw.exe")) {
                    executable.parentFile?.let { return it }
                }
            }

            val codeLocation = runCatching {
                File(PupuWindow::class.java.protectionDomain.codeSource.location.toURI())
            }.getOrNull()
            if (codeLocation != null) {
                val base = if (codeLocation.isFile) codeLocation.parentFile else codeLocation
                if (base != null) {
                    // jpackage stores application jars under <image>/app/.
                    if (base.name.equals("app", ignoreCase = true)) base.parentFile?.let { return it }
                    return base
                }
            }
            return File(System.getProperty("user.dir"))
        }
    }
}

/** §80 (разрез 1а): what the floating window shows — chosen by HIDING, never by moving. */
private enum class FloatingMode { VIDEO, CHAT, VIDEO_CHAT }

/** The normal window insists on its size; the floating one must go small (§80 «компактный»). */
private const val NORMAL_MIN_WIDTH = 900
private const val NORMAL_MIN_HEIGHT = 620
private const val FLOATING_MIN_WIDTH = 320
private const val FLOATING_MIN_HEIGHT = 240
private const val FLOATING_DEFAULT_WIDTH = 520
private const val FLOATING_DEFAULT_HEIGHT = 380

private class PupuWindow(
    private val controller: RoomClientController,
    private val paths: DesktopPaths,
) : JFrame("Pupu Watch — Stage 1 · b22.10.24"), CinemaHost {
    private val content = JPanel(CardLayout())
    /** Switches back to the lobby once after leaving — the emptied room card looked «невышедшим». */
    private var hadRoom = false
    private var normalExtendedState = 0
    private var cinemaActive = false
    /** Card shown before cinema started; restored on exit (cinema always shows the player). */
    private var cardBeforeCinema: String? = null
    private var currentCard = "home"
    private val statusDot = JLabel("\u25CF")
    private val statusText = JLabel("Готово")
    /**
     * Safety net next to the connection indicator: reconnect itself is fully automatic, but a user
     * who sees «чат/видео не обновляются» can force a health check and a resync of the room state
     * without leaving the room.
     */
    private val refreshConnectionButton = JButton("Обновить подключение").apply {
        toolTipText = "Проверить связь с сервером и обновить состояние комнаты, не выходя из неё"
        addActionListener { controller.refreshConnection() }
    }
    /** §80 (разрез 1а): floating mode — the SAME JFrame with another chrome: always on top,
     *  compact, content chosen by hiding. Never a new window: native peers (CEF/JavaFX) die
     *  on reparent (the cinema lesson). */
    private var floatingActive = false
    private var floatingMode = FloatingMode.VIDEO
    private var boundsBeforeFloating: Rectangle? = null
    /** §80 (разрез 1б): native chrome flips — frame hiding and «hold Alt → clicks pass
     *  through» — without ever recreating the window (native video peers would die). */
    private val chrome = FloatingChrome(this)
    private val floatingTitle = JLabel("Плавающее:")
    private val frameCheck = JCheckBox("Без рамки", true).apply {
        toolTipText = "§80: спрятать заголовок окна без его пересоздания (видео-поверхности не двигаются)"
        addActionListener { if (floatingActive) applyFrameless() }
    }
    private val opacitySlider = JSlider(40, 100, 100).apply {
        toolTipText = "§80: прозрачность плавающего окна (зажмите Alt — клики пройдут сквозь него)"
        addChangeListener { if (floatingActive) applyOpacity() }
    }
    private val floatingButton = JButton("Плавающее (F12)").apply {
        toolTipText = "§80: компактное окно поверх остальных — Always on Top, режимы «Видео»/«Чат»/«Видео+чат»"
        addActionListener { setFloatingMode(!floatingActive) }
    }
    /** The only chrome visible while floating (hiding the title bar is разрез 1б). */
    private val floatingBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
        isVisible = false
        add(floatingTitle)
        fun modeButton(label: String, mode: FloatingMode) = JButton(label).apply {
            addActionListener { setFloatingContent(mode) }
        }
        add(modeButton("Видео", FloatingMode.VIDEO))
        add(modeButton("Чат", FloatingMode.CHAT))
        add(modeButton("Видео+чат", FloatingMode.VIDEO_CHAT))
        add(Box.createHorizontalStrut(10))
        add(frameCheck)
        add(JLabel("Прозрачность"))
        add(opacitySlider)
        add(Box.createHorizontalStrut(10))
        add(JButton("В обычное окно").apply { addActionListener { setFloatingMode(false) } })
    }
    private val status = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
        add(statusDot); add(statusText); add(Box.createHorizontalStrut(12)); add(refreshConnectionButton)
    }
    private val roomPanel = RoomPanel(controller)
    private val localPanel = LocalRoomsPanel(controller)
    private val homePanel = HomePanel(controller)
    private val profilePanel = ProfilePanel(controller)
    private val newRoomSettingsPanel = NewRoomSettingsPanel(controller)
    private val profileLabel = JLabel()
    /**
     * Publishes arrive from many sources (chat, playback, LAN discovery every second) and each
     * one re-rendered the whole window on the EDT. Bursts coalesce into one render pass per
     * 60 ms; a lone publish still paints immediately, so control feedback never waits.
     */
    private var pendingRender: ClientUiState? = null
    private var lastRenderAt = 0L
    private val renderCoalescer = Timer(60) {
        val state = pendingRender
        pendingRender = null
        // The event source is the Swing timer itself (ActionEvent is fired by it).
        (it.source as? Timer)?.stop()
        if (state != null) {
            lastRenderAt = System.currentTimeMillis()
            renderState(state)
        }
    }
    /** Left navigation column; hidden in cinema mode so the video card fills the window. */
    private lateinit var nav: JPanel

    init {
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        minimumSize = Dimension(900, 620)
        size = Dimension(1280, 820)
        setLocationRelativeTo(null)
        layout = BorderLayout()

        nav = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(16, 12, 16, 12)
            preferredSize = Dimension(190, 0)
        }
        profileLabel.text = controller.identity.profile.nickname
        profileLabel.font = profileLabel.font.deriveFont(Font.BOLD, 16f)
        nav.add(profileLabel)
        nav.add(Box.createVerticalStrut(18))
        nav.add(navButton("Главная") { show("home") })
        nav.add(navButton("Локальная сеть") { show("local") })
        nav.add(navButton("Комната") { show("room") })
        nav.add(navButtonDisabled("Публичные", "Публичный каталог появится позже"))
        nav.add(navButtonDisabled("Недавние", "История просмотра появится позже"))
        nav.add(navButton("Профиль") { show("profile") })
        nav.add(navButton("Настройки") { show("settings") })
        nav.add(Box.createVerticalGlue())
        nav.add(JLabel(if (paths.portable) "Portable" else "Обычная установка"))

        content.add(homePanel, "home")
        content.add(localPanel, "local")
        content.add(roomPanel, "room")
        content.add(profilePanel, "profile")
        content.add(newRoomSettingsPanel, "settings")
        add(nav, BorderLayout.WEST)
        add(content, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        // §80: the floating bar is the only chrome that survives the mode (no title bar yet).
        add(floatingBar, BorderLayout.NORTH)
        status.add(Box.createHorizontalStrut(12))
        status.add(floatingButton)
        // §80 (разрез 1б): without a caption the bar IS the drag handle.
        makeDraggable(floatingBar)
        makeDraggable(floatingTitle)
        status.border = EmptyBorder(4, 12, 4, 12)

        controller.addListener { state ->
            SwingUtilities.invokeLater {
                val now = System.currentTimeMillis()
                if (now - lastRenderAt < 60) {
                    pendingRender = state
                    if (!renderCoalescer.isRunning) renderCoalescer.start()
                    return@invokeLater
                }
                pendingRender = null
                renderCoalescer.stop()
                lastRenderAt = now
                renderState(state)
            }
        }
        controller.startLanDiscovery()
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                // Swing Timer (таймер позиции плеера) держит EDT активным, из-за чего AWT
                // не завершает JVM автоматически — процесс переживает закрытие окна и
                // блокирует portable-папку. Останавливаем локальные ресурсы и выходим сами.
                runCatching { roomPanel.shutdown() }
                runCatching { renderCoalescer.stop() }
                // §80: quitting while floating must not lose the window's position.
                if (floatingActive) runCatching { persistFloatingBounds() }
                runCatching { controller.close() }
                dispose()
                System.exit(0)
            }
        })
        show("home")
        roomPanel.attachCinemaHost(this)
        installCinemaHotkeys()
    }

    /** One full UI pass for a (possibly coalesced) client state — always on the EDT. */
    private fun renderState(state: ClientUiState) {
        statusText.text = state.statusText
        refreshConnectionButton.isEnabled = state.room != null ||
            state.awaitingApproval ||
            state.activeTransport != ActiveTransport.NONE
        val color = connectionColor(state)
        statusText.foreground = color
        statusDot.foreground = color
        profileLabel.text = state.profile.nickname
        localPanel.render(state)
        roomPanel.render(state)
        profilePanel.render(state)
        newRoomSettingsPanel.render(state)
        if (state.room != null || state.awaitingApproval) {
            show("room")
            hadRoom = true
        } else if (hadRoom) {
            // Leaving must land on the lobby: without this the emptied room card stayed on
            // screen and «Выйти» looked broken (live report 2026-12-02).
            hadRoom = false
            show("home")
        }
        if (state.error != null) statusText.toolTipText = state.error
    }

    /**
     * F11/Esc are bound on the window root pane, not on PlaybackPanel: in cinema mode the panel is
     * removed from the window's component tree, so its own WHEN_IN_FOCUSED_WINDOW bindings are
     * not consulted and neither key could leave «кино».
     */
    private fun installCinemaHotkeys() {
        val map = rootPane.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
        val actions = rootPane.actionMap
        fun bind(key: String, id: String, handler: () -> Unit) {
            map.put(KeyStroke.getKeyStroke(key), id)
            actions.put(id, object : AbstractAction() {
                override fun actionPerformed(e: java.awt.event.ActionEvent?) = handler()
            })
        }
        bind("F11", "pupuCinemaToggle") { roomPanel.toggleCinema() }
        bind("F12", "pupuFloatingToggle") { setFloatingMode(!floatingActive) }
        bind("ESCAPE", "pupuCinemaExit") {
            // Priority: the tile view first (grid ⇄ focus ⇄ main card), then floating, then cinema.
            val tiles = roomPanel.backFromTileFocus()
            when {
                tiles -> Unit
                floatingActive -> setFloatingMode(false)
                cinemaActive -> roomPanel.toggleCinema()
            }
        }
    }

    /**
     * Cinema («кино») mode hides everything around the video — nav, status bar, room header,
     * participant column, chat and the player's own control area — and maximizes the window.
     *
     * The video card itself never moves: it owns native peers (JavaFX JFXPanel, CEF browser
     * window) and reparenting those destroys the surfaces — the screen stayed gray even after
     * leaving cinema. Hiding is layout-safe: BorderLayout and JSplitPane both skip invisible
     * children, so the card simply grows into the freed space.
     */
    override fun setCinemaMode(on: Boolean) {
        if (cinemaActive == on) return
        // §80: cinema supersedes floating — one extra chrome at a time, always from scratch.
        if (on && floatingActive) setFloatingMode(false)
        cinemaActive = on
        if (on) {
            normalExtendedState = extendedState
            cardBeforeCinema = currentCard
            show("room")
            nav.isVisible = false
            status.isVisible = false
            roomPanel.setCinemaMode(true)
            extendedState = extendedState or java.awt.Frame.MAXIMIZED_BOTH
        } else {
            roomPanel.setCinemaMode(false)
            nav.isVisible = true
            status.isVisible = true
            extendedState = normalExtendedState
            cardBeforeCinema?.let { show(it) }
            cardBeforeCinema = null
        }
        revalidate()
        repaint()
    }

    private fun navButton(label: String, action: () -> Unit) = JButton(label).apply {
        maximumSize = Dimension(Int.MAX_VALUE, 40)
        horizontalAlignment = SwingConstants.LEFT
        addActionListener { action() }
    }

    /**
     * §80 (разрез 1а): the floating mode — always on top, compact, chrome-free — runs on the
     * SAME JFrame: native peers (CEF browser, JavaFX video, off-screen site browsers) die on
     * reparent/peer recreation, the lesson cinema mode already paid for. Content is chosen by
     * HIDING (RoomPanel), the bounds persist per install (§80 «сохранение позиции»).
     */
    private fun setFloatingMode(on: Boolean) {
        if (floatingActive == on) return
        if (on) {
            if (cinemaActive) roomPanel.toggleCinema() // one chrome at a time
            opacitySlider.value = controller.playerPreferences().floatingOpacity
            boundsBeforeFloating = bounds
            floatingActive = true
            floatingBar.isVisible = true
            floatingButton.text = "Обычное окно (F12)"
            nav.isVisible = false
            status.isVisible = false
            if (currentCard != "room") show("room")
            isAlwaysOnTop = true
            // The normal minimum (900×620) is the whole point of a compact mode — release it.
            minimumSize = Dimension(FLOATING_MIN_WIDTH, FLOATING_MIN_HEIGHT)
            roomPanel.setFloatingMode(floatingMode)
            restoreFloatingBounds()
            // §80 (разрез 1б): chrome lives on the window itself — frame hiding and opacity…
            applyOpacity()
            applyFrameless()
            // …and «hold Alt → clicks pass through», watched SYSTEM-wide: while another app
            // has the focus our own key bindings would never see Alt going up.
            chrome.startAltWatcher { held ->
                chrome.setClickThrough(held && floatingActive)
            }
        } else {
            floatingActive = false
            floatingBar.isVisible = false
            floatingButton.text = "Плавающее (F12)"
            isAlwaysOnTop = false
            // §80: the normal window must come back intact whatever happened to the chrome.
            chrome.stopAltWatcher()
            chrome.setClickThrough(false)
            chrome.setFrameless(false)
            runCatching { opacity = 1.0f }
            roomPanel.setFloatingMode(null)
            persistFloatingBounds()
            boundsBeforeFloating?.let { bounds = it }
            boundsBeforeFloating = null
            nav.isVisible = true
            status.isVisible = true
            minimumSize = Dimension(NORMAL_MIN_WIDTH, NORMAL_MIN_HEIGHT)
        }
        revalidate()
        repaint()
    }

    /** The floating bar's mode buttons — apply only when the mode is actually on. */
    private fun setFloatingContent(mode: FloatingMode) {
        floatingMode = mode
        if (floatingActive) roomPanel.setFloatingMode(mode)
    }

    /** §80: restore the last floating bounds, or park a compact window in the corner. */
    private fun restoreFloatingBounds() {
        val persisted = controller.playerPreferences().floatingBounds
            ?.split(',')
            ?.takeIf { it.size == 4 }
            ?.map { it.trim().toIntOrNull() }
            ?.takeIf { parts -> parts.all { it != null } }
            ?.let { Rectangle(it[0]!!, it[1]!!, it[2]!!, it[3]!!) }
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds
        val target = if (persisted != null && persisted.width > 0 && persisted.height > 0 &&
            screen.intersects(persisted)
        ) {
            persisted
        } else {
            Rectangle(
                screen.x + screen.width - FLOATING_DEFAULT_WIDTH - 24,
                screen.y + screen.height - FLOATING_DEFAULT_HEIGHT - 24,
                FLOATING_DEFAULT_WIDTH,
                FLOATING_DEFAULT_HEIGHT,
            )
        }
        bounds = target
    }

    private fun persistFloatingBounds() {
        val current = bounds
        runCatching {
            controller.updatePlayerPreferences {
                it.copy(
                    floatingBounds = "${current.x},${current.y},${current.width},${current.height}",
                    floatingOpacity = opacitySlider.value,
                )
            }
        }
    }

    /** §80 (разрез 1б): hide/show the title bar on the live window — user32, never a re-peer. */
    private fun applyFrameless() {
        chrome.setFrameless(frameCheck.isSelected)
    }

    private fun applyOpacity() {
        try {
            opacity = opacitySlider.value / 100f
        } catch (_: UnsupportedOperationException) {
            opacitySlider.isEnabled = false
            opacitySlider.toolTipText = "Система не поддерживает прозрачность окна"
        }
    }

    /**
     * §80 «свободное перемещение»: with the title bar gone there is no native drag handle
     * left — the floating bar (and its label) become it. Gated by [floatingActive], so the
     * normal window keeps using its own caption drag.
     */
    private fun makeDraggable(handle: Component) {
        var offset: Point? = null
        handle.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!floatingActive) return
                val screen = e.locationOnScreen
                offset = Point(screen.x - x, screen.y - y)
            }

            override fun mouseReleased(e: MouseEvent) {
                offset = null
            }
        })
        handle.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseDragged(e: MouseEvent) {
                val current = offset ?: return
                val screen = e.locationOnScreen
                location = Point(screen.x - current.x, screen.y - current.y)
            }
        })
    }

    private fun navButtonDisabled(label: String, reason: String) = JButton(label).apply {
        maximumSize = Dimension(Int.MAX_VALUE, 40)
        horizontalAlignment = SwingConstants.LEFT
        isEnabled = false
        toolTipText = reason
    }

    fun openLocator(locator: String) {
        JoinInternetDialog.show(this, locator)?.let { controller.joinRoom(it.locator, it.password, it.inviteToken) }
    }

    private fun show(card: String) {
        currentCard = card
        (content.layout as CardLayout).show(content, card)
    }
}

private class HomePanel(private val controller: RoomClientController) : JPanel(GridBagLayout()) {
    init {
        border = EmptyBorder(40, 40, 40, 40)
        val box = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            preferredSize = Dimension(460, 380)
        }
        box.add(JLabel("Совместный просмотр").apply { font = font.deriveFont(Font.BOLD, 28f) })
        box.add(Box.createVerticalStrut(8))
        box.add(JLabel("Этап 1: комнаты и права. Видео будет добавлено на следующих этапах."))
        box.add(Box.createVerticalStrut(28))
        box.add(bigButton("Создать интернет-комнату") { CreateRoomDialog.show(this, false, controller.state().newRoomTemplate)?.let { controller.createInternetRoom(it.settings, it.password) } })
        box.add(Box.createVerticalStrut(10))
        box.add(bigButton("Войти по коду или ссылке") { JoinInternetDialog.show(this, null)?.let { controller.joinRoom(it.locator, it.password, it.inviteToken) } })
        box.add(Box.createVerticalStrut(10))
        box.add(bigButton("Создать локальную комнату") { CreateRoomDialog.show(this, true, controller.state().newRoomTemplate)?.let { controller.createLanRoom(it.settings, it.password) } })
        add(box)
    }

    private fun bigButton(text: String, action: () -> Unit) = JButton(text).apply {
        alignmentX = LEFT_ALIGNMENT
        maximumSize = Dimension(Int.MAX_VALUE, 46)
        addActionListener { action() }
    }
}

private class LocalRoomsPanel(private val controller: RoomClientController) : JPanel(BorderLayout()) {
    private val model = DefaultListModel<DiscoveredLanRoom>()
    private val list = JList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                val room = value as? DiscoveredLanRoom
                if (room != null) {
                    val flags = buildList {
                        if (room.advertisement.requiresPassword) add("пароль")
                        if (room.advertisement.requiresApproval) add("подтверждение")
                        if (room.advertisement.accessMode == RoomAccessMode.CLOSED) add("закрытая")
                    }.joinToString(" · ")
                    c.text = room.advertisement.name + if (flags.isBlank()) "" else "   [$flags]"
                    c.border = EmptyBorder(10, 10, 10, 10)
                }
                return c
            }
        }
    }

    private val emptyHint = JLabel("Нет видимых комнат в локальной сети. Создайте комнату или попросите кого-то в той же сети создать её.").apply {
        border = EmptyBorder(24, 24, 24, 24)
        foreground = Ui.hint
        isVisible = true
    }

    init {
        border = EmptyBorder(20, 24, 20, 24)
        add(JLabel("Комнаты в локальной сети").apply { font = font.deriveFont(Font.BOLD, 24f) }, BorderLayout.NORTH)
        val center = JPanel(BorderLayout())
        center.add(JScrollPane(list), BorderLayout.CENTER)
        center.add(emptyHint, BorderLayout.NORTH)
        add(center, BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT))
        buttons.add(JButton("Войти").apply { addActionListener { joinSelected() } })
        buttons.add(JButton("Обновить").apply { addActionListener { controller.startLanDiscovery() } })
        add(buttons, BorderLayout.SOUTH)
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2) joinSelected() }
        })
    }

    fun render(state: ClientUiState) {
        model.clear()
        state.localRooms.forEach(model::addElement)
        emptyHint.isVisible = state.localRooms.isEmpty()
    }

    private fun joinSelected() {
        val room = list.selectedValue ?: return
        val password = if (room.advertisement.requiresPassword) JOptionPane.showInputDialog(this, "Пароль комнаты:") else null
        if (room.advertisement.requiresPassword && password == null) return
        val invite = if (room.advertisement.accessMode == RoomAccessMode.CLOSED) JOptionPane.showInputDialog(this, "Токен приглашения:") else null
        if (room.advertisement.accessMode == RoomAccessMode.CLOSED && invite == null) return
        controller.joinLanRoom(room, password, invite)
    }
}

private class ProfilePanel(private val controller: RoomClientController) : JPanel(BorderLayout()) {
    private val nickname = JTextField()
    private val description = JTextArea(6, 30).apply { lineWrap = true; wrapStyleWord = true }
    private var renderedNickname: String? = null
    private var renderedDescription: String? = null

    init {
        border = EmptyBorder(28, 34, 28, 34)
        add(JLabel("Локальный гостевой профиль").apply { font = font.deriveFont(Font.BOLD, 24f) }, BorderLayout.NORTH)
        val form = JPanel(GridBagLayout())
        val c = GridBagConstraints().apply { insets = Insets(7, 7, 7, 7); fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.NORTHWEST }
        c.gridx = 0; c.gridy = 0; c.weightx = 0.0; form.add(JLabel("Ник"), c)
        c.gridx = 1; c.weightx = 1.0; form.add(nickname, c)
        c.gridx = 0; c.gridy = 1; c.weightx = 0.0; form.add(JLabel("Описание"), c)
        c.gridx = 1; c.weightx = 1.0; c.weighty = 1.0; c.fill = GridBagConstraints.BOTH; form.add(JScrollPane(description), c)
        add(form, BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(JButton("Сохранить профиль").apply { addActionListener {
                runCatching { controller.updateProfile(nickname.text, description.text) }
                    .onFailure { JOptionPane.showMessageDialog(this@ProfilePanel, it.message, "Профиль", JOptionPane.WARNING_MESSAGE) }
            } })
        }, BorderLayout.SOUTH)
    }

    fun render(state: ClientUiState) {
        if (state.profile.nickname != renderedNickname) {
            nickname.text = state.profile.nickname
            renderedNickname = state.profile.nickname
        }
        val nextDescription = state.profile.description.orEmpty()
        if (nextDescription != renderedDescription) {
            description.text = nextDescription
            renderedDescription = nextDescription
        }
    }
}

private class NewRoomSettingsPanel(private val controller: RoomClientController) : JPanel(BorderLayout()) {
    private val hidden = JCheckBox("Скрытая по умолчанию")
    private val closed = JCheckBox("Закрытая по умолчанию")
    private val approval = JCheckBox("Требовать ручное подтверждение входа")
    private val permissionChecks = Permission.entries.associateWith { JCheckBox(it.name) }
    private var rendered: NewRoomTemplate? = null

    init {
        border = EmptyBorder(28, 34, 28, 34)
        add(JLabel("Новые комнаты").apply { font = font.deriveFont(Font.BOLD, 24f) }, BorderLayout.NORTH)
        val body = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
        body.add(JLabel("Параметры по умолчанию"))
        body.add(hidden); body.add(closed); body.add(approval)
        body.add(Box.createVerticalStrut(16))
        body.add(JLabel("Права участников по умолчанию"))
        permissionChecks.values.forEach(body::add)
        add(JScrollPane(body), BorderLayout.CENTER)
        add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
            add(JButton("Сохранить шаблон").apply { addActionListener {
                controller.updateNewRoomTemplate(NewRoomTemplate(
                    visibility = if (hidden.isSelected) RoomVisibility.HIDDEN else RoomVisibility.VISIBLE,
                    accessMode = if (closed.isSelected) RoomAccessMode.CLOSED else RoomAccessMode.OPEN,
                    manualApproval = approval.isSelected,
                    permissions = permissionChecks.mapValues { it.value.isSelected },
                ))
            } })
        }, BorderLayout.SOUTH)
    }

    fun render(state: ClientUiState) {
        val template = state.newRoomTemplate
        if (template == rendered) return
        hidden.isSelected = template.visibility == RoomVisibility.HIDDEN
        closed.isSelected = template.accessMode == RoomAccessMode.CLOSED
        approval.isSelected = template.manualApproval
        permissionChecks.forEach { (permission, checkbox) -> checkbox.isSelected = template.permissions[permission] == true }
        rendered = template
    }
}

private class RoomPanel(private val controller: RoomClientController) : JPanel(BorderLayout()) {
    private val title = JLabel("Нет активной комнаты").apply { font = font.deriveFont(Font.BOLD, 25f) }
    private val meta = JLabel(" ")
    private val codeLabel = JLabel(" ").apply {
        font = font.deriveFont(Font.BOLD, 17f)
        foreground = Ui.accent
        toolTipText = "Код для входа в комнату — нажмите, чтобы скопировать"
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent?) = copyRoomCode()
        })
    }
    private val participantsModel = DefaultListModel<Participant>()
    private val participants = JList(participantsModel).apply {
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
                val label = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                val p = value as? Participant
                if (p != null) {
                    val room = controller.state().room
                    val role = when (p.installationId) {
                        room?.primaryOwnerInstallationId -> "владелец"
                        room?.temporaryOwnerInstallationId -> "временный владелец"
                        else -> "участник"
                    }
                    label.text = "${p.nickname} · $role · ${p.presence.name.lowercase()}"
                    label.border = EmptyBorder(8, 8, 8, 8)
                }
                return label
            }
        }
    }
    private val requestsPanel = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val noParticipantsHint = JLabel("В комнате пока нет других участников.").apply {
        border = EmptyBorder(12, 12, 12, 12)
        foreground = Ui.hint
        isVisible = false
    }
    private val noRequestsHint = JLabel("Нет ожидающих заявок на вход.").apply {
        border = EmptyBorder(12, 12, 12, 12)
        foreground = Ui.hint
        isVisible = false
    }
    private val chatModel = DefaultListModel<ChatMessage>()
    private val chatImageIcons = mutableMapOf<String, Icon?>()
    private val chatList = JList(chatModel).apply {
        visibleRowCount = 8
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean): Component {
                val c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                val message = value as? ChatMessage ?: return c
                c.border = EmptyBorder(4, 6, 4, 6)
                c.horizontalAlignment = JLabel.LEFT
                c.verticalAlignment = JLabel.TOP
                c.verticalTextPosition = JLabel.TOP
                c.horizontalTextPosition = JLabel.RIGHT
                when (message.kind) {
                    ChatMessageKind.SYSTEM -> {
                        c.icon = null
                        c.text = "— ${message.text.orEmpty()}"
                    }
                    ChatMessageKind.TEXT -> {
                        c.icon = null
                        c.text = "${message.authorNickname ?: "Участник"}: ${message.text.orEmpty()}"
                    }
                    ChatMessageKind.IMAGE -> {
                        val icon = chatImageIcon(message)
                        c.icon = icon
                        val reference = message.imageUrl.orEmpty()
                        val shown = when {
                            icon != null -> ""
                            reference.startsWith("data:image/") -> "изображение"
                            reference.isBlank() -> "изображение"
                            else -> reference.take(120)
                        }
                        c.text = "${message.authorNickname ?: "Участник"}: $shown".trimEnd()
                    }
                }
                return c
            }
        }
    }
    private val chatInput = JTextField()
    private var renderedChatIds: List<String> = emptyList()
    private val playbackPanel = PlaybackPanel(controller) { showDefaultPermission() }

    // Cinema mode hides the room chrome around the player instead of moving the player:
    // reparenting the video subtree would destroy the native JavaFX/CEF peers (gray screen).
    private lateinit var top: JPanel
    private lateinit var right: JPanel
    private lateinit var chatBox: JPanel
    private lateinit var split: JSplitPane
    private var cinemaMode = false
    /** §80 (разрез 1а): null = the normal room screen; otherwise the floating content mode. */
    private var floatingMode: FloatingMode? = null
    private var savedDividerSize = 10
    private var savedBorder: Border? = null

    init {
        border = EmptyBorder(18, 22, 18, 22)
        top = JPanel(BorderLayout())
        val heading = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); add(title); add(codeLabel); add(meta) }
        top.add(heading, BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.RIGHT))
        actions.add(JButton("Копировать ссылку").apply { addActionListener { copyLink() } })
        actions.add(JButton("Приглашение").apply { addActionListener { createInvite() } })
        actions.add(JButton("Настройки").apply { addActionListener { showSettings() } })
        actions.add(JButton("Выйти").apply { addActionListener { controller.leaveCurrent() } })
        top.add(actions, BorderLayout.EAST)
        add(top, BorderLayout.NORTH)

        val participantsBox = JPanel(BorderLayout()).apply {
            add(JLabel("Участники"), BorderLayout.NORTH)
            add(JScrollPane(participants), BorderLayout.CENTER)
            add(noParticipantsHint, BorderLayout.SOUTH)
            // GridLayout, not FlowLayout: while the window is still sizing, a wrapped
            // FlowLayout reports a ONE-row preferred height — lines 2–3 of the row
            // («Общие права», «Блокировки», «Передать владение») were clipped out of the
            // fixed-height box, so the buttons existed but nobody could see them (live
            // report 2026-12-02). A grid's preferred height is rows × cell, any width.
            val admin = JPanel(java.awt.GridLayout(0, 2, 4, 4))
            admin.add(JButton("Кик").apply { addActionListener { participants.selectedValue?.let { controller.kick(it.id) } } })
            admin.add(JButton("Бан").apply { addActionListener { participants.selectedValue?.let { controller.ban(it.id) } } })
            admin.add(JButton("Права участника").apply { addActionListener { showIndividualPermission() } })
            admin.add(JButton("Общие права").apply { addActionListener { showDefaultPermission() } })
            admin.add(JButton("Блокировки").apply { addActionListener { showBans() } })
            admin.add(JButton("Передать владение").apply { addActionListener { participants.selectedValue?.let { controller.transferOwnership(it.id) } } })
            add(admin, BorderLayout.SOUTH)
        }
        val requestsBox = JPanel(BorderLayout()).apply {
            add(JLabel("Запросы на вход"), BorderLayout.NORTH)
            add(JScrollPane(requestsPanel), BorderLayout.CENTER)
            add(noRequestsHint, BorderLayout.SOUTH)
        }
        chatBox = JPanel(BorderLayout()).apply {
            add(JLabel("Чат"), BorderLayout.NORTH)
            add(JScrollPane(chatList), BorderLayout.CENTER)
            val inputRow = JPanel(BorderLayout(6, 0))
            inputRow.add(chatInput, BorderLayout.CENTER)
            val chatButtons = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0))
            chatButtons.add(JButton("Картинка…").apply { addActionListener { pickChatImages() } })
            chatButtons.add(JButton("Ссылка…").apply { addActionListener { sendChatImageByUrl() } })
            chatButtons.add(JButton("Отправить").apply { addActionListener { sendChatText() } })
            inputRow.add(chatButtons, BorderLayout.EAST)
            add(inputRow, BorderLayout.SOUTH)
        }
        participantsBox.preferredSize = Dimension(320, 280)
        participantsBox.maximumSize = Dimension(360, Int.MAX_VALUE)
        requestsBox.preferredSize = Dimension(320, 200)
        requestsBox.maximumSize = Dimension(360, Int.MAX_VALUE)
        right = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = Component.LEFT_ALIGNMENT
            add(participantsBox.apply { alignmentX = Component.LEFT_ALIGNMENT })
            add(Box.createVerticalStrut(10))
            add(requestsBox.apply { alignmentX = Component.LEFT_ALIGNMENT })
        }
        chatBox.preferredSize = Dimension(0, 240)
        // Without a minimum the divider can be dragged to zero and the input row disappears
        // with no visible way back; 160px keeps «Чат», the list and the field on screen.
        chatBox.minimumSize = Dimension(0, 160)
        split = JSplitPane(JSplitPane.VERTICAL_SPLIT, playbackPanel, chatBox).apply {
            // Extra window height must go to the video: BasicSplitPaneUI.distributeSpace gives the
            // whole delta to one side by weight (0.0 → the chat, 1.0 → the player). With 0.0 the
            // player never grew back after a shrink — enlarging the window only stretched the chat.
            // 1.0 keeps the chat at its ~240px and lets the video take every extra pixel (the chat
            // only shrinks when the video hits its minimum).
            resizeWeight = 1.0
            border = null
        }
        add(split, BorderLayout.CENTER)
        add(right, BorderLayout.EAST)
        // The room card starts hidden in the window's CardLayout, so a one-shot resize call would
        // run against a zero-height pane and be ignored. Apply the chat height on first layout.
        split.addComponentListener(object : java.awt.event.ComponentAdapter() {
            private var applied = false
            override fun componentResized(e: java.awt.event.ComponentEvent?) {
                if (applied || split.height <= 0) return
                applied = true
                split.setDividerLocation((split.height - 240).coerceAtLeast(0))
            }
        })

        chatInput.addActionListener { sendChatText() }
        chatInput.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_V, InputEvent.CTRL_DOWN_MASK), "pupuPasteChat")
        chatInput.actionMap.put("pupuPasteChat", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) = pasteChatClipboard()
        })
    }

    fun render(state: ClientUiState) {
        val room = state.room
        if (room == null) {
            title.text = if (state.awaitingApproval) "Ожидаем подтверждение" else "Нет активной комнаты"
            codeLabel.text = " "
            meta.text = state.statusText
            participantsModel.clear()
            noParticipantsHint.isVisible = false
            noParticipantsHint.text = if (state.awaitingApproval) "Вы ожидаете подтверждения владельцем." else "Создайте или войдите в комнату, чтобы увидеть участников."
        } else {
            title.text = room.settings.name
            codeLabel.text = "Код: ${RoomLocator.displayCode(room.id)}"
            meta.text = "${room.settings.visibility.name.lowercase()} · ${room.settings.accessMode.name.lowercase()} · ревизия ${room.revision}"
            participantsModel.clear()
            room.participants.values.sortedBy { it.joinedAtMs }.forEach(participantsModel::addElement)
            noParticipantsHint.isVisible = room.participants.size <= 1
            noParticipantsHint.text = "В комнате пока нет других участников. Поделитесь кодом или ссылкой."
        }
        requestsPanel.removeAll()
        state.pendingRequests.forEach { request ->
            requestsPanel.add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
                add(JLabel(request.nickname))
                add(JButton("Принять").apply { addActionListener { controller.approveJoin(request.requestId, true) } })
                add(JButton("Отклонить").apply { addActionListener { controller.approveJoin(request.requestId, false) } })
            })
        }
        noRequestsHint.isVisible = state.pendingRequests.isEmpty()
        requestsPanel.revalidate()
        requestsPanel.repaint()
        renderChat(state)
        playbackPanel.render(state)
    }

    fun shutdown() {
        playbackPanel.shutdown()
    }

    /** Wires the room's player into the window's cinema (F11) mode. */
    fun attachCinemaHost(host: CinemaHost) {
        playbackPanel.cinemaHost = host
    }

    /**
     * F11/Esc live on the window root pane so they fire no matter which component has focus;
     * the panel itself never leaves the component tree in cinema mode (see [setCinemaMode]).
     */
    fun toggleCinema() = playbackPanel.toggleCinema()

    /** §124: Esc leaves the tile view first (grid ⇄ focus ⇄ main card); true = consumed. */
    fun backFromTileFocus(): Boolean = playbackPanel.backFromTileFocus()

    /**
     * Cinema mode hides everything around the player (header, participant column, chat) instead of
     * moving the player itself: the video card holds native peers (JavaFX JFXPanel, CEF browser
     * window) and reparenting them destroys those surfaces — the screen stays gray even after
     * leaving cinema. Hiding is safe: both BorderLayout and JSplitPane skip invisible children, so
     * the player simply grows into the freed space.
     */
    fun setCinemaMode(on: Boolean) {
        if (cinemaMode == on) return
        cinemaMode = on
        refreshChrome()
        if (on) {
            savedBorder = border
            border = EmptyBorder(0, 0, 0, 0)
            savedDividerSize = split.dividerSize
            split.dividerSize = 0
            chatBox.isVisible = false
            // The split pane skips the invisible chat, but the divider must be parked at the
            // bottom edge, otherwise the player keeps only its pre-cinema share of the height.
            split.setDividerLocation(split.height)
        } else {
            savedBorder?.let { border = it }
            chatBox.isVisible = true
            split.dividerSize = savedDividerSize
            split.setDividerLocation((split.height - 240).coerceAtLeast(0))
        }
        playbackPanel.setCinemaMode(on)
        revalidate()
        repaint()
    }

    /** Cinema and floating both take the room chrome away — one place decides. */
    private fun refreshChrome() {
        val chrome = !cinemaMode && floatingMode == null
        top.isVisible = chrome
        right.isVisible = chrome
    }

    /**
     * §80 (разрез 1а): content of the floating window — `Видео` / `Чат` / `Видео + чат`,
     * picked by HIDING (same rule as cinema: native peers are never moved). Leaving restores
     * the normal room screen; chrome itself is decided by [refreshChrome].
     */
    fun setFloatingMode(mode: FloatingMode?) {
        floatingMode = mode
        refreshChrome()
        if (mode == null) {
            playbackPanel.isVisible = true
            chatBox.isVisible = true
            savedBorder?.let { border = it }
            split.dividerSize = savedDividerSize
            split.setDividerLocation((split.height - 240).coerceAtLeast(0))
        } else {
            savedBorder = savedBorder ?: border
            border = EmptyBorder(0, 0, 0, 0)
            savedDividerSize = split.dividerSize
            split.dividerSize = 0
            playbackPanel.isVisible = true
            chatBox.isVisible = mode != FloatingMode.VIDEO
            when (mode) {
                FloatingMode.VIDEO -> split.setDividerLocation(split.height)
                FloatingMode.CHAT -> {
                    // Чат-only: the player keeps playing (sound over the chat) but is hidden.
                    playbackPanel.isVisible = false
                    split.setDividerLocation(0)
                }
                FloatingMode.VIDEO_CHAT -> split.setDividerLocation((split.height - 240).coerceAtLeast(0))
            }
        }
        revalidate()
        repaint()
    }

    private fun renderChat(state: ClientUiState) {
        val ids = state.chatMessages.map { it.id }
        if (ids == renderedChatIds) return
        renderedChatIds = ids
        chatModel.clear()
        state.chatMessages.forEach { message ->
            chatModel.addElement(message)
        }
        if (chatModel.size() > 0) chatList.ensureIndexIsVisible(chatModel.size() - 1)
    }

    private fun sendChatText() {
        val text = chatInput.text
        if (text.isBlank()) return
        controller.sendChatText(text)
        chatInput.text = ""
    }

    private fun pickChatImages() {
        val chooser = JFileChooser().apply {
            fileSelectionMode = JFileChooser.FILES_ONLY
            isMultiSelectionEnabled = true
            isAcceptAllFileFilterUsed = false
            fileFilter = FileNameExtensionFilter("Изображения (png, jpg, gif, webp, bmp)", "png", "jpg", "jpeg", "gif", "webp", "bmp")
        }
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        chooser.selectedFiles.orEmpty().forEach { file ->
            val dataUrl = encodeChatImageFile(file)
            if (dataUrl != null) {
                controller.sendChatImage(dataUrl)
            } else {
                JOptionPane.showMessageDialog(this, "Не удалось подготовить изображение: ${file.name}", "Изображение в чат", JOptionPane.WARNING_MESSAGE)
            }
        }
    }

    private fun sendChatImageByUrl() {
        val url = JOptionPane.showInputDialog(this, "Ссылка на изображение (http/https):", "Изображение в чат", JOptionPane.PLAIN_MESSAGE)
            ?: return
        if (url.isBlank()) return
        controller.sendChatImage(url.trim())
    }

    private fun pasteChatClipboard() {
        val image = runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.imageFlavor) as? Image
        }.getOrNull()
        if (image != null) {
            val dataUrl = encodeChatImage(image)
            if (dataUrl != null) {
                controller.sendChatImage(dataUrl)
                return
            }
        }
        chatInput.paste()
    }

    private fun encodeChatImageFile(file: File): String? {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val mime = when (file.extension.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            else -> "image/png"
        }
        val direct = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
        if (direct.length <= ChatLimits.MAX_IMAGE_DATA_URL_LENGTH) return direct
        if (mime == "image/gif") return null
        val decoded = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull() ?: return null
        return fitChatImageToDataUrl(decoded)
    }

    private fun encodeChatImage(image: Image): String? {
        val buffered = when (image) {
            is BufferedImage -> image
            else -> {
                val width = image.getWidth(null).takeIf { it > 0 } ?: return null
                val height = image.getHeight(null).takeIf { it > 0 } ?: return null
                BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { target ->
                    val g = target.createGraphics()
                    g.drawImage(image, 0, 0, null)
                    g.dispose()
                }
            }
        }
        return fitChatImageToDataUrl(buffered)
    }

    private fun fitChatImageToDataUrl(source: BufferedImage): String? {
        var scale = 1.0
        repeat(10) {
            val image = if (scale >= 1.0) source else scaleChatImage(source, scale)
            for (format in listOf("png", "jpg")) {
                val bytes = encodeChatImageBytes(image, format) ?: continue
                val mime = if (format == "png") "image/png" else "image/jpeg"
                val url = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"
                if (url.length <= ChatLimits.MAX_IMAGE_DATA_URL_LENGTH) return url
            }
            scale *= 0.72
        }
        return null
    }

    private fun scaleChatImage(source: BufferedImage, scale: Double): BufferedImage {
        val width = max(1, (source.width * scale).toInt())
        val height = max(1, (source.height * scale).toInt())
        val target = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val g = target.createGraphics()
        g.drawImage(source, 0, 0, width, height, null)
        g.dispose()
        return target
    }

    private fun encodeChatImageBytes(image: BufferedImage, format: String): ByteArray? {
        val writers = ImageIO.getImageWritersByFormatName(format)
        if (!writers.hasNext()) return null
        val writer = writers.next()
        val source = if (format == "jpg") flattenToRgb(image) else image
        return runCatching {
            val out = ByteArrayOutputStream()
            ImageIO.createImageOutputStream(out).use { stream ->
                writer.output = stream
                val params = writer.defaultWriteParam
                if (format == "jpg") {
                    params.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    params.compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(source, null, null), params)
            }
            out.toByteArray()
        }.getOrNull().also {
            writer.dispose()
        }
    }

    private fun flattenToRgb(image: BufferedImage): BufferedImage {
        if (image.type == BufferedImage.TYPE_INT_RGB) return image
        val target = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = target.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, image.width, image.height)
        g.drawImage(image, 0, 0, null)
        g.dispose()
        return target
    }

    private fun chatImageIcon(message: ChatMessage): Icon? {
        val reference = message.imageUrl ?: return null
        if (chatImageIcons.containsKey(reference)) return chatImageIcons[reference]
        if (reference.startsWith("data:image/")) {
            val icon = runCatching { decodeChatDataUrl(reference) }.getOrNull()?.let(::scaleChatIcon)
            chatImageIcons[reference] = icon
            return icon
        }
        chatImageIcons[reference] = null
        Thread({
            val loaded = runCatching { ImageIO.read(java.net.URL(reference)) }.getOrNull()
            SwingUtilities.invokeLater {
                chatImageIcons[reference] = loaded?.let(::scaleChatIcon)
                chatList.revalidate()
                chatList.repaint()
            }
        }, "pupu-chat-image").apply { isDaemon = true; start() }
        return null
    }

    private fun decodeChatDataUrl(reference: String): BufferedImage? {
        val comma = reference.indexOf(',')
        if (comma < 0) return null
        val bytes = Base64.getDecoder().decode(reference.substring(comma + 1))
        return ImageIO.read(ByteArrayInputStream(bytes))
    }

    private fun scaleChatIcon(image: BufferedImage): Icon {
        val maxWidth = 320
        val maxHeight = 240
        val scale = minOf(maxWidth.toDouble() / image.width, maxHeight.toDouble() / image.height, 1.0)
        if (scale >= 1.0) return ImageIcon(image)
        return ImageIcon(scaleChatImage(image, scale))
    }

    private fun copyLink() {
        val room = controller.state().room ?: return
        val link = RoomLocator.link(room.id)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(link), null)
    }

    private fun copyRoomCode() {
        val room = controller.state().room ?: return
        val code = RoomLocator.displayCode(room.id)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(code), null)
        codeLabel.toolTipText = "Код скопирован: $code — вставьте его в поле «Войти» на другом устройстве"
    }


    private fun createInvite() {
        val room = controller.state().room ?: return
        Thread({
            val result = runCatching { controller.createInvite() }
            SwingUtilities.invokeLater {
                result.onSuccess { token ->
                    val link = RoomLocator.link(room.id, token)
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(link), null)
                    JOptionPane.showMessageDialog(this, "Ссылка приглашения скопирована в буфер обмена.\n\n$link", "Приглашение", JOptionPane.INFORMATION_MESSAGE)
                }.onFailure { error ->
                    JOptionPane.showMessageDialog(this, error.message ?: "Не удалось создать приглашение", "Ошибка", JOptionPane.ERROR_MESSAGE)
                }
            }
        }, "pupu-create-invite-ui").apply { isDaemon = true }.start()
    }

    private fun showDefaultPermission() {
        val room = controller.state().room ?: return
        val choice = PermissionDialog.show(this, null, room.permissions.defaults) ?: return
        controller.setDefaultPermission(choice.permission, choice.allowed)
    }

    private fun showIndividualPermission() {
        val participant = participants.selectedValue ?: run {
            JOptionPane.showMessageDialog(this, "Сначала выберите участника.")
            return
        }
        val room = controller.state().room ?: return
        val current = Permission.entries.associateWith { room.permissions.isAllowed(participant.installationId, it) }
        val choice = PermissionDialog.show(this, participant.nickname, current) ?: return
        controller.setIndividualPermission(participant.installationId, choice.permission, choice.allowed)
    }

    private fun showBans() {
        val room = controller.state().room ?: return
        if (room.bannedInstallations.isEmpty()) {
            JOptionPane.showMessageDialog(this, "В этой комнате нет заблокированных пользователей.")
            return
        }
        val values = room.bannedInstallations.sortedBy { it.value }.toTypedArray()
        val selected = JOptionPane.showInputDialog(
            this, "Выберите пользователя для разблокировки:", "Блокировки",
            JOptionPane.PLAIN_MESSAGE, null, values, values.first(),
        ) as? app.pupu.watch.core.InstallationId ?: return
        if (JOptionPane.showConfirmDialog(this, "Разблокировать ${selected.value}?", "Разблокировка", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
            controller.unban(selected)
        }
    }

    private fun showSettings() {
        val room = controller.state().room ?: return
        val result = RoomSettingsDialog.show(this, room.settings) ?: return
        if (result.name != room.settings.name) controller.setRoomName(result.name)
        if (result.visibility != room.settings.visibility) controller.setVisibility(result.visibility)
        if (result.accessMode != room.settings.accessMode) controller.setAccessMode(result.accessMode)
        if (result.manualApproval != room.settings.manualApproval) controller.setManualApproval(result.manualApproval)
        if (result.passwordAction != PasswordAction.KEEP) {
            controller.setRoomPassword(if (result.passwordAction == PasswordAction.DISABLE) null else result.password)
        }
    }
}

private data class CreateResult(val settings: RoomSettings, val password: String?)

private object CreateRoomDialog {
    fun show(parent: Component, lan: Boolean, template: NewRoomTemplate): CreateResult? {
        val name = JTextField(if (lan) "Локальная комната" else "Комната")
        val hidden = JCheckBox("Скрытая", template.visibility == RoomVisibility.HIDDEN)
        val closed = JCheckBox("Закрытая (только по приглашению)", template.accessMode == RoomAccessMode.CLOSED)
        val approval = JCheckBox("Подтверждать вход вручную", template.manualApproval)
        val password = JPasswordField()
        val panel = formPanel(
            "Название" to name,
            "" to hidden,
            "" to closed,
            "" to approval,
            "Пароль (необязательно)" to password,
        )
        if (JOptionPane.showConfirmDialog(parent, panel, "Создание комнаты", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return null
        val pass = String(password.password).takeIf { it.isNotEmpty() }
        return CreateResult(RoomSettings(
            name = name.text.trim().ifBlank { "Комната" },
            visibility = if (hidden.isSelected) RoomVisibility.HIDDEN else RoomVisibility.VISIBLE,
            accessMode = if (closed.isSelected) RoomAccessMode.CLOSED else RoomAccessMode.OPEN,
            passwordRequired = pass != null,
            manualApproval = approval.isSelected,
        ), pass)
    }
}

private data class JoinInternetResult(val locator: String, val password: String?, val inviteToken: String?)

private object JoinInternetDialog {
    fun show(parent: Component, initialLocator: String?): JoinInternetResult? {
        val locator = JTextField(initialLocator.orEmpty())
        val password = JPasswordField()
        val invite = JTextField()
        val panel = formPanel("Код (AAAAA-BBBBB) или ссылка" to locator, "Пароль" to password, "Приглашение (если закрытая)" to invite)
        if (JOptionPane.showConfirmDialog(parent, panel, "Вход в комнату", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return null
        if (locator.text.isBlank()) return null
        return JoinInternetResult(locator.text.trim(), String(password.password).takeIf { it.isNotEmpty() }, invite.text.trim().takeIf { it.isNotEmpty() })
    }
}

private enum class PasswordAction { KEEP, SET, DISABLE }

private data class RoomSettingsResult(
    val settings: RoomSettings,
    val passwordAction: PasswordAction,
    val password: String?,
) {
    val name get() = settings.name
    val visibility get() = settings.visibility
    val accessMode get() = settings.accessMode
    val manualApproval get() = settings.manualApproval
}

private object RoomSettingsDialog {
    fun show(parent: Component, current: RoomSettings): RoomSettingsResult? {
        val name = JTextField(current.name)
        val hidden = JCheckBox("Скрытая", current.visibility == RoomVisibility.HIDDEN)
        val closed = JCheckBox("Закрытая (только по приглашению)", current.accessMode == RoomAccessMode.CLOSED)
        val approval = JCheckBox("Подтверждать вход", current.manualApproval)
        val passwordMode = JComboBox(arrayOf("Не менять пароль", "Установить новый пароль", "Отключить пароль"))
        val password = JPasswordField()
        val panel = formPanel(
            "Название" to name,
            "" to hidden,
            "" to closed,
            "" to approval,
            "Пароль" to passwordMode,
            "Новый пароль" to password,
        )
        if (JOptionPane.showConfirmDialog(parent, panel, "Настройки комнаты", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return null
        val action = when (passwordMode.selectedIndex) {
            1 -> PasswordAction.SET
            2 -> PasswordAction.DISABLE
            else -> PasswordAction.KEEP
        }
        val newPassword = String(password.password).takeIf { it.isNotEmpty() }
        if (action == PasswordAction.SET && newPassword == null) {
            JOptionPane.showMessageDialog(parent, "Введите новый пароль.", "Пароль", JOptionPane.WARNING_MESSAGE)
            return null
        }
        return RoomSettingsResult(
            settings = current.copy(
                name = name.text.trim().ifBlank { current.name },
                visibility = if (hidden.isSelected) RoomVisibility.HIDDEN else RoomVisibility.VISIBLE,
                accessMode = if (closed.isSelected) RoomAccessMode.CLOSED else RoomAccessMode.OPEN,
                manualApproval = approval.isSelected,
            ),
            passwordAction = action,
            password = newPassword,
        )
    }
}

private data class PermissionChoice(val permission: Permission, val allowed: Boolean)

private object PermissionDialog {
    fun show(parent: Component, participantName: String?, current: Map<Permission, Boolean>): PermissionChoice? {
        val permission = JComboBox(Permission.entries.toTypedArray())
        val allowed = JCheckBox("Разрешено")
        fun sync() { allowed.isSelected = current[permission.selectedItem as Permission] ?: false }
        permission.addActionListener { sync() }
        sync()
        val panel = formPanel("Право" to permission, "" to allowed)
        val title = participantName?.let { "Права: $it" } ?: "Общие права комнаты"
        if (JOptionPane.showConfirmDialog(parent, panel, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return null
        return PermissionChoice(permission.selectedItem as Permission, allowed.isSelected)
    }
}

private fun formPanel(vararg rows: Pair<String, JComponent>) = JPanel(GridBagLayout()).apply {
    val c = GridBagConstraints().apply { insets = Insets(5, 5, 5, 5); fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 }
    rows.forEachIndexed { index, (label, component) ->
        c.gridy = index
        c.gridx = 0
        c.weightx = 0.0
        add(JLabel(label), c)
        c.gridx = 1
        c.weightx = 1.0
        add(component, c)
    }
}

/**
 * Dark theme is the default (master-spec §83): FlatLaf Dark is installed before any Swing
 * component exists (this runs as the first statement of `main()`), so every panel, dialog,
 * combo, list, checkbox and text field picks up dark defaults with no per-component styling.
 * Falls back to the native Windows L&F when FlatLaf is absent from the classpath (the
 * dependency-less dev-jar build), keeping the app usable there.
 */
private fun applySystemLookAndFeel() {
    SwingUtilities.invokeAndWait {
        val applied = runCatching {
            UIManager.setLookAndFeel(FlatDarkLaf())
            true
        }.getOrDefault(false)
        if (applied) return@invokeAndWait
        runCatching {
            for (info in UIManager.getInstalledLookAndFeels()) {
                if (info.name == "Windows") {
                    UIManager.setLookAndFeel(info.className)
                    return@invokeAndWait
                }
            }
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        }
    }
}

private fun connectionColor(state: ClientUiState): Color = when (state.connectionState) {
    ConnectionState.CONNECTED -> Ui.connected
    ConnectionState.STARTING_BACKEND -> Ui.busy
    ConnectionState.RECONNECTING -> Ui.busy
    else -> if (state.error != null) Ui.connectionError else Ui.hint
}

