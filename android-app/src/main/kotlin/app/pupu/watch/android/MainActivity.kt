package app.pupu.watch.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import app.pupu.watch.client.*
import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.lan.DiscoveredLanRoom
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility

/** Stage-1 Android shell. Media, screen capture and background service arrive in later stages. */
class MainActivity : Activity() {
    private lateinit var controller: RoomClientController
    private lateinit var status: TextView
    private lateinit var roomInfo: TextView
    private lateinit var localRooms: LinearLayout
    private lateinit var participants: LinearLayout
    private lateinit var requests: LinearLayout
    private var multicastLock: WifiManager.MulticastLock? = null
    private var lanActionAfterPermission: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        controller = RoomClientController(filesDir, BackendEndpoints(BuildConfig.PUPU_BACKEND_URL))
        setContentView(buildUi())
        controller.addListener { state -> runOnUiThread { render(state) } }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        root.addView(TextView(this).apply { text = "Pupu Watch"; textSize = 26f })
        status = TextView(this).also(root::addView)
        roomInfo = TextView(this).apply { setPadding(0, dp(8), 0, dp(8)) }.also(root::addView)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        actions.addView(button("Создать интернет-комнату") { showCreateRoomDialog(lan = false) })
        actions.addView(button("Войти по коду или ссылке") { showJoinDialog() })
        actions.addView(button("Локальная сеть") { withLanAccess { controller.startLanDiscovery() } })
        actions.addView(button("Создать локальную комнату") { withLanAccess { controller.startLanDiscovery(); showCreateRoomDialog(lan = true) } })
        actions.addView(button("Скопировать ссылку комнаты") { copyRoomLink() })
        actions.addView(button("Создать приглашение") { createInvite() })
        actions.addView(button("Настройки комнаты") { showRoomSettingsDialog() })
        actions.addView(button("Права комнаты") { showDefaultPermissionDialog() })
        actions.addView(button("Блокировки") { showBansDialog() })
        actions.addView(button("Профиль") { showProfileDialog() })
        actions.addView(button("Новые комнаты") { showNewRoomTemplateDialog() })
        actions.addView(button("Выйти из комнаты") { controller.leaveCurrent() })
        root.addView(actions)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(sectionTitle("Комнаты в локальной сети"))
        localRooms = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        body.addView(sectionTitle("Участники"))
        participants = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        body.addView(sectionTitle("Запросы на вход"))
        requests = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(body::addView)
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun render(state: ClientUiState) {
        status.text = state.statusText
        val room = state.room
        roomInfo.text = if (room == null) {
            if (state.awaitingApproval) "Ожидаем подтверждение владельца" else "Нет активной комнаты"
        } else {
            "${room.settings.name}\nКод: ${RoomLocator.displayCode(room.id)} · ${room.settings.visibility.name.lowercase()} · ${room.settings.accessMode.name.lowercase()}"
        }

        localRooms.removeAllViews()
        state.localRooms.forEach { found ->
            localRooms.addView(button(localRoomLabel(found)) { showLanJoinDialog(found) })
        }

        participants.removeAllViews()
        room?.participants?.values?.sortedBy { it.joinedAtMs }?.forEach { participant ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply {
                val role = when (participant.installationId) {
                    room.primaryOwnerInstallationId -> "владелец"
                    room.temporaryOwnerInstallationId -> "временный владелец"
                    else -> "участник"
                }
                text = "${participant.nickname} · $role"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (participant.installationId != controller.identity.installationId) {
                row.addView(smallButton("Права") { showIndividualPermissionDialog(participant.installationId, participant.nickname) })
                row.addView(smallButton("Кик") { controller.kick(participant.id) })
                row.addView(smallButton("Бан") { controller.ban(participant.id) })
                row.addView(smallButton("Владелец") { controller.transferOwnership(participant.id) })
            }
            participants.addView(row)
        }

        requests.removeAllViews()
        state.pendingRequests.forEach { request ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply { text = request.nickname; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
            row.addView(smallButton("Принять") { controller.approveJoin(request.requestId, true) })
            row.addView(smallButton("Отклонить") { controller.approveJoin(request.requestId, false) })
            requests.addView(row)
        }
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

    private fun showJoinDialog() {
        val locator = EditText(this).apply { hint = "Код или ссылка" }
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

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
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
        controller.close()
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

    companion object { private const val REQUEST_LAN = 1001 }
}
