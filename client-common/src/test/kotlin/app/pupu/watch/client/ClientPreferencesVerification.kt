package app.pupu.watch.client

import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.playback.SubtitleAppearance
import app.pupu.watch.core.playback.SubtitlePosition
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import java.nio.file.Files

fun main() {
    val dir = Files.createTempDirectory("pupu-client-preferences").toFile()
    val endpoints = BackendEndpoints("ws://127.0.0.1:1/ws")
    try {
        val installationId = RoomClientController(dir, endpoints).use { controller ->
            val id = controller.identity.installationId.value
            controller.updateProfile("Alice", "Local profile")
            val defaults = controller.state().newRoomTemplate.permissions.toMutableMap()
            defaults[Permission.SERVICE_VIDEO] = true
            defaults[Permission.SCREEN_SHARE] = true
            controller.updateNewRoomTemplate(NewRoomTemplate(
                visibility = RoomVisibility.HIDDEN,
                accessMode = RoomAccessMode.CLOSED,
                manualApproval = true,
                permissions = defaults,
            ))
            controller.createLanRoom(RoomSettings(name = "Template rights test"))
            waitUntilPreferences(5_000) { controller.state().room != null }
            val room = requireNotNull(controller.state().room)
            check(room.permissions.defaults.getValue(Permission.SERVICE_VIDEO))
            check(room.permissions.defaults.getValue(Permission.SCREEN_SHARE))
            id
        }

        RoomClientController(dir, endpoints).use { reopened ->
            check(reopened.identity.installationId.value == installationId)
            check(reopened.state().profile.nickname == "Alice")
            check(reopened.state().profile.description == "Local profile")
            val template = reopened.state().newRoomTemplate
            check(template.visibility == RoomVisibility.HIDDEN)
            check(template.accessMode == RoomAccessMode.CLOSED)
            check(template.manualApproval)
            check(template.permissions.getValue(Permission.SERVICE_VIDEO))
            check(template.permissions.getValue(Permission.SCREEN_SHARE))
        }

        // §119 (проигрыватель): viewer-local player preferences persist across controller restarts.
        RoomClientController(dir, endpoints).use { withPlayerPrefs ->
            check(withPlayerPrefs.playerPreferences().volume == PlayerPreferences().volume)
            withPlayerPrefs.updatePlayerPreferences {
                it.copy(
                    volume = 35,
                    muted = true,
                    subtitlesEnabled = false,
                    youtubeCaptions = true,
                    pageMaskInputs = false,
                    subtitleAppearance = SubtitleAppearance(
                        scale = 1.4,
                        textColor = "#FFEE00",
                        backgroundColor = "#102030",
                        backgroundOpacity = 0.25,
                        outline = false,
                        position = SubtitlePosition.TOP,
                        offsetMs = -750L,
                        offsetYdp = 24,
                    ),
                )
            }
            check(withPlayerPrefs.playerPreferences().volume == 35)
        }
        RoomClientController(dir, endpoints).use { reopenedPlayerPrefs ->
            val prefs = reopenedPlayerPrefs.playerPreferences()
            check(prefs.volume == 35 && prefs.muted && !prefs.subtitlesEnabled && prefs.youtubeCaptions)
            check(!prefs.pageMaskInputs) { "§62 mask option must persist" }
            check(prefs.subtitleAppearance.scale == 1.4)
            check(prefs.subtitleAppearance.textColor == "#FFEE00")
            check(prefs.subtitleAppearance.backgroundColor == "#102030")
            check(prefs.subtitleAppearance.backgroundOpacity == 0.25)
            check(!prefs.subtitleAppearance.outline)
            check(prefs.subtitleAppearance.position == SubtitlePosition.TOP)
            check(prefs.subtitleAppearance.offsetMs == -750L)
            check(prefs.subtitleAppearance.offsetYdp == 24)
        }
        FilePlayerPreferencesStore(dir.resolve("player-direct.properties")).let { store ->
            check(store.load() == PlayerPreferences())
            store.save(PlayerPreferences(volume = 101).let { it.copy(volume = it.normalizedVolume()) })
            check(store.load().volume == 100) { "Volume must be clamped on save" }
        }
    } finally {
        dir.deleteRecursively()
    }
    println("CLIENT_PREFERENCES_OK")
}

private fun waitUntilPreferences(timeoutMs: Long, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(20)
    }
    error("Timed out waiting for client preferences condition")
}
