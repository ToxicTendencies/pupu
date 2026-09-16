package app.pupu.watch.core.rights

import app.pupu.watch.core.InstallationId

enum class Permission {
    CHANGE_ROOM_SETTINGS,
    CHAT,
    SEND_IMAGES,
    SCREEN_SHARE,
    SHARE_APPLICATION,
    SHARE_REGION,
    SHARE_LOCAL_FILE,
    SERVICE_VIDEO,
    WEB_SOURCE,
    SUGGEST_CONTENT,
    ADD_TO_QUEUE,
    REACTIONS,
    SOUNDBOARD,
    MICROPHONE,
}

data class PermissionPolicy(
    val defaults: Map<Permission, Boolean> = Permission.entries.associateWith { permission ->
        when (permission) {
            Permission.CHAT,
            Permission.SEND_IMAGES,
            Permission.SUGGEST_CONTENT,
            Permission.REACTIONS -> true
            else -> false
        }
    },
    val individual: Map<InstallationId, Map<Permission, Boolean>> = emptyMap(),
) {
    fun isAllowed(installationId: InstallationId, permission: Permission): Boolean =
        individual[installationId]?.get(permission) ?: defaults.getValue(permission)

    fun withDefault(permission: Permission, allowed: Boolean): PermissionPolicy =
        copy(defaults = defaults + (permission to allowed))

    fun withOverride(
        installationId: InstallationId,
        permission: Permission,
        allowed: Boolean,
    ): PermissionPolicy {
        val current = individual[installationId].orEmpty()
        return copy(individual = individual + (installationId to (current + (permission to allowed))))
    }
}
