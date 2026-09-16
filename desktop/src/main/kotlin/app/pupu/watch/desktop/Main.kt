package app.pupu.watch.desktop

import app.pupu.watch.client.*
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.lan.DiscoveredLanRoom
import app.pupu.watch.core.room.*
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import javax.swing.*
import javax.swing.border.EmptyBorder

fun main(args: Array<String>) {
    SwingUtilities.invokeLater {
        val paths = DesktopPaths.resolve(args)
        val backend = System.getenv("PUPU_BACKEND_URL")?.takeIf { it.isNotBlank() } ?: "ws://127.0.0.1:8080/ws"
        val fallbacks = System.getenv("PUPU_BACKEND_FALLBACKS")
            ?.split(',')?.map(String::trim)?.filter(String::isNotBlank).orEmpty()
        val controller = RoomClientController(paths.dataDirectory, BackendEndpoints(backend, fallbacks))
        PupuWindow(controller, paths).isVisible = true
    }
}

private data class DesktopPaths(val dataDirectory: File, val portable: Boolean) {
    companion object {
        fun resolve(args: Array<String>): DesktopPaths {
            val portable = args.any { it == "--portable" } || System.getenv("PUPU_PORTABLE") == "1"
            val dir = if (portable) {
                File(System.getProperty("user.dir"), "data")
            } else {
                val appData = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
                File(appData ?: File(System.getProperty("user.home"), ".pupu-watch").absolutePath, "PupuWatch")
            }
            dir.mkdirs()
            return DesktopPaths(dir, portable)
        }
    }
}

private class PupuWindow(
    private val controller: RoomClientController,
    private val paths: DesktopPaths,
) : JFrame("Pupu Watch — Stage 1") {
    private val content = JPanel(CardLayout())
    private val status = JLabel("Готово")
    private val roomPanel = RoomPanel(controller)
    private val localPanel = LocalRoomsPanel(controller)
    private val homePanel = HomePanel(controller)
    private val profilePanel = ProfilePanel(controller)
    private val newRoomSettingsPanel = NewRoomSettingsPanel(controller)
    private val profileLabel = JLabel()

    init {
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        minimumSize = Dimension(900, 620)
        size = Dimension(1180, 760)
        setLocationRelativeTo(null)
        layout = BorderLayout()

        val nav = JPanel().apply {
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
        add(status.apply { border = EmptyBorder(7, 12, 7, 12) }, BorderLayout.SOUTH)

        controller.addListener { state ->
            SwingUtilities.invokeLater {
                status.text = state.statusText
                profileLabel.text = state.profile.nickname
                localPanel.render(state)
                roomPanel.render(state)
                profilePanel.render(state)
                newRoomSettingsPanel.render(state)
                if (state.room != null || state.awaitingApproval) show("room")
                if (state.error != null) status.toolTipText = state.error
            }
        }
        controller.startLanDiscovery()
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                controller.close()
                dispose()
            }
        })
        show("home")
    }

    private fun navButton(label: String, action: () -> Unit) = JButton(label).apply {
        maximumSize = Dimension(Int.MAX_VALUE, 40)
        horizontalAlignment = SwingConstants.LEFT
        addActionListener { action() }
    }

    private fun show(card: String) = (content.layout as CardLayout).show(content, card)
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
        box.add(bigButton("Войти по коду или ссылке") { JoinInternetDialog.show(this)?.let { controller.joinRoom(it.locator, it.password, it.inviteToken) } })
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

    init {
        border = EmptyBorder(20, 24, 20, 24)
        add(JLabel("Комнаты в локальной сети").apply { font = font.deriveFont(Font.BOLD, 24f) }, BorderLayout.NORTH)
        add(JScrollPane(list), BorderLayout.CENTER)
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT))
        buttons.add(JButton("Войти").apply { addActionListener { joinSelected() } })
        add(buttons, BorderLayout.SOUTH)
        list.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { if (e.clickCount == 2) joinSelected() }
        })
    }

    fun render(state: ClientUiState) {
        model.clear()
        state.localRooms.forEach(model::addElement)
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

    init {
        border = EmptyBorder(18, 22, 18, 22)
        val top = JPanel(BorderLayout())
        val heading = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS); add(title); add(meta) }
        top.add(heading, BorderLayout.CENTER)
        val actions = JPanel(FlowLayout(FlowLayout.RIGHT))
        actions.add(JButton("Копировать ссылку").apply { addActionListener { copyLink() } })
        actions.add(JButton("Приглашение").apply { addActionListener { createInvite() } })
        actions.add(JButton("Настройки").apply { addActionListener { showSettings() } })
        actions.add(JButton("Выйти").apply { addActionListener { controller.leaveCurrent() } })
        top.add(actions, BorderLayout.EAST)
        add(top, BorderLayout.NORTH)

        val center = JPanel(GridLayout(1, 2, 16, 0))
        val participantsBox = JPanel(BorderLayout()).apply {
            add(JLabel("Участники"), BorderLayout.NORTH)
            add(JScrollPane(participants), BorderLayout.CENTER)
            val admin = JPanel(FlowLayout(FlowLayout.LEFT))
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
        }
        center.add(participantsBox)
        center.add(requestsBox)
        add(center, BorderLayout.CENTER)
    }

    fun render(state: ClientUiState) {
        val room = state.room
        if (room == null) {
            title.text = if (state.awaitingApproval) "Ожидаем подтверждение" else "Нет активной комнаты"
            meta.text = state.statusText
            participantsModel.clear()
        } else {
            title.text = room.settings.name
            meta.text = "Код: ${RoomLocator.displayCode(room.id)} · ${room.settings.visibility.name.lowercase()} · ${room.settings.accessMode.name.lowercase()} · ревизия ${room.revision}"
            participantsModel.clear()
            room.participants.values.sortedBy { it.joinedAtMs }.forEach(participantsModel::addElement)
        }
        requestsPanel.removeAll()
        state.pendingRequests.forEach { request ->
            requestsPanel.add(JPanel(FlowLayout(FlowLayout.LEFT)).apply {
                add(JLabel(request.nickname))
                add(JButton("Принять").apply { addActionListener { controller.approveJoin(request.requestId, true) } })
                add(JButton("Отклонить").apply { addActionListener { controller.approveJoin(request.requestId, false) } })
            })
        }
        requestsPanel.revalidate()
        requestsPanel.repaint()
    }

    private fun copyLink() {
        val room = controller.state().room ?: return
        val link = RoomLocator.link(room.id)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(link), null)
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
    fun show(parent: Component): JoinInternetResult? {
        val locator = JTextField()
        val password = JPasswordField()
        val invite = JTextField()
        val panel = formPanel("Код или ссылка" to locator, "Пароль" to password, "Приглашение (если закрытая)" to invite)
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
