package app.pupu.watch.client

import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

data class NewRoomTemplate(
    val visibility: RoomVisibility = RoomVisibility.VISIBLE,
    val accessMode: RoomAccessMode = RoomAccessMode.OPEN,
    val manualApproval: Boolean = false,
    val permissions: Map<Permission, Boolean> = PermissionPolicy().defaults,
) {
    fun settings(name: String, passwordRequired: Boolean = false) = RoomSettings(
        name = name,
        visibility = visibility,
        accessMode = accessMode,
        passwordRequired = passwordRequired,
        manualApproval = manualApproval,
    )

    fun permissionPolicy() = PermissionPolicy(
        defaults = Permission.entries.associateWith { permissions[it] ?: PermissionPolicy().defaults.getValue(it) },
    )
}

class FileClientPreferencesStore(private val file: File) {
    fun load(): NewRoomTemplate {
        if (!file.isFile) return NewRoomTemplate()
        return runCatching {
            val p = Properties().also { FileInputStream(file).use(it::load) }
            if (p.getProperty("format") != FORMAT) return NewRoomTemplate()
            val defaults = PermissionPolicy().defaults
            NewRoomTemplate(
                visibility = p.getProperty("newRoom.visibility")?.let(RoomVisibility::valueOf) ?: RoomVisibility.VISIBLE,
                accessMode = p.getProperty("newRoom.accessMode")?.let(RoomAccessMode::valueOf) ?: RoomAccessMode.OPEN,
                manualApproval = p.getProperty("newRoom.manualApproval")?.toBooleanStrictOrNull() ?: false,
                permissions = Permission.entries.associateWith { permission ->
                    p.getProperty("newRoom.permission.${permission.name}")?.toBooleanStrictOrNull()
                        ?: defaults.getValue(permission)
                },
            )
        }.getOrDefault(NewRoomTemplate())
    }

    fun save(template: NewRoomTemplate) {
        val p = Properties().apply {
            setProperty("format", FORMAT)
            setProperty("newRoom.visibility", template.visibility.name)
            setProperty("newRoom.accessMode", template.accessMode.name)
            setProperty("newRoom.manualApproval", template.manualApproval.toString())
            Permission.entries.forEach { permission ->
                setProperty("newRoom.permission.${permission.name}", (template.permissions[permission] ?: false).toString())
            }
        }
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile ?: File("."), "${file.name}.tmp")
        FileOutputStream(temp).use { stream -> p.store(stream, null); stream.fd.sync() }
        if (file.exists() && !file.delete()) error("Cannot replace ${file.absolutePath}")
        if (!temp.renameTo(file)) error("Cannot commit ${file.absolutePath}")
    }

    companion object { private const val FORMAT = "pupu-client-preferences-v1" }
}
