package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import app.pupu.watch.core.room.RoomState

sealed interface LanMigrationDecision {
    data class BecomeHost(val installationId: InstallationId) : LanMigrationDecision
    data class WaitForHost(val installationId: InstallationId) : LanMigrationDecision
    data object NoCandidate : LanMigrationDecision
}

object LanHostMigration {
    fun decide(
        state: RoomState,
        localInstallationId: InstallationId,
        excludedInstallations: Set<InstallationId>,
    ): LanMigrationDecision {
        val preferred = LanHostElection.preferredHost(state, excludedInstallations) ?: return LanMigrationDecision.NoCandidate
        return if (preferred == localInstallationId) {
            LanMigrationDecision.BecomeHost(preferred)
        } else {
            LanMigrationDecision.WaitForHost(preferred)
        }
    }

    /**
     * Rebuilds transport presence after the previous LAN host disappears. The last authoritative
     * room snapshot remains the product state; only connection presence/session ids are adjusted.
     */
    fun prepareNewHostState(
        state: RoomState,
        localParticipantId: ParticipantId,
        localInstallationId: InstallationId,
        newSessionId: SessionId,
        atMs: Long,
        engine: RoomEngine = RoomEngine(),
    ): RoomState {
        val local = state.participants[localParticipantId] ?: error("Local participant not found")
        require(local.installationId == localInstallationId) { "Local participant belongs to another installation" }
        var migrated = state
        // Every socket to the previous transport host disappeared at once. Mark all connected
        // memberships reconnecting first; the elected host then immediately resumes its own one.
        for (participant in state.participants.values.sortedBy { it.id.value }) {
            if (participant.presence == Presence.CONNECTED) {
                migrated = engine.handle(migrated, RoomCommand.ConnectionLost(participant.id, atMs))
            }
        }
        migrated = engine.handle(migrated, RoomCommand.Reconnect(localParticipantId, newSessionId, atMs))
        return migrated
    }
}

