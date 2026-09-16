package app.pupu.watch.core.source

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.SourceId

enum class SourceType {
    SERVICE_VIDEO,
    WEB,
    LOCAL_FILE,
    FULL_SCREEN,
    APPLICATION,
    REGION,
}

enum class SourceState {
    STARTING,
    ACTIVE,
    DEGRADED,
    RECONNECTING,
    ORPHANED,
    STOPPING,
    CLOSED,
}

data class ContentSource(
    val id: SourceId,
    val type: SourceType,
    val ownerInstallationId: InstallationId?,
    val state: SourceState,
) {
    fun canSurviveOwnerDeparture(): Boolean = type == SourceType.SERVICE_VIDEO
}
