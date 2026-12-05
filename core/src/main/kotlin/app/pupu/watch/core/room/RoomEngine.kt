package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.playback.PlaybackLimits
import app.pupu.watch.core.playback.PlaybackRuleViolation
import app.pupu.watch.core.playback.PlaybackRules
import app.pupu.watch.core.rights.Permission
import java.util.UUID

class RoomRuleViolation(message: String) : IllegalStateException(message)

class RoomEngine(
    private val gracePeriodMs: Long = 10 * 60 * 1000L,
) {
    fun create(
        roomId: RoomId,
        owner: Participant,
        atMs: Long,
        settings: RoomSettings = RoomSettings(),
        permissions: app.pupu.watch.core.rights.PermissionPolicy = app.pupu.watch.core.rights.PermissionPolicy(),
    ): RoomState = RoomState(
        id = roomId,
        lifecycle = RoomLifecycle.ACTIVE,
        primaryOwnerInstallationId = owner.installationId,
        participants = mapOf(owner.id to owner),
        settings = settings,
        permissions = permissions,
        createdAtMs = atMs,
        revision = 1,
    )

    fun handle(state: RoomState, command: RoomCommand): RoomState =
        decide(state, command).fold(state) { current, event -> apply(current, event) }

    fun decide(state: RoomState, command: RoomCommand): List<RoomEvent> {
        if (state.lifecycle == RoomLifecycle.DESTROYED && command !is RoomCommand.Tick) {
            throw RoomRuleViolation("Room is destroyed")
        }
        return when (command) {
            is RoomCommand.Join -> decideJoin(state, command)
            is RoomCommand.Leave -> decideLeave(state, command.participantId, command.atMs)
            is RoomCommand.ConnectionLost -> decideConnectionLost(state, command)
            is RoomCommand.ReconnectExpired -> decideReconnectExpired(state, command)
            is RoomCommand.Reconnect -> decideReconnect(state, command)
            is RoomCommand.Kick -> {
                requireAdmin(state, command.actor)
                decideLeave(state, command.target, command.atMs)
            }
            is RoomCommand.Ban -> decideBan(state, command)
            is RoomCommand.Unban -> {
                requireAdmin(state, command.actor)
                listOf(RoomEvent.InstallationUnbanned(command.targetInstallation))
            }
            is RoomCommand.TransferOwnership -> decideTransfer(state, command)
            is RoomCommand.SetRoomName -> {
                requireSettingsPermission(state, command.actor)
                val normalized = command.name.trim()
                if (normalized.isEmpty() || normalized.length > 120) throw RoomRuleViolation("Invalid room name")
                listOf(RoomEvent.RoomNameChanged(normalized))
            }
            is RoomCommand.SetVisibility -> {
                requireSettingsPermission(state, command.actor)
                listOf(RoomEvent.VisibilityChanged(command.visibility))
            }
            is RoomCommand.SetAccessMode -> {
                requireSettingsPermission(state, command.actor)
                listOf(RoomEvent.AccessModeChanged(command.accessMode))
            }
            is RoomCommand.SetManualApproval -> {
                requireSettingsPermission(state, command.actor)
                listOf(RoomEvent.ManualApprovalChanged(command.required))
            }
            is RoomCommand.SetPasswordRequired -> {
                requireSettingsPermission(state, command.actor)
                listOf(RoomEvent.PasswordRequirementChanged(command.required))
            }
            is RoomCommand.SetDefaultPermission -> {
                requireAdmin(state, command.actor)
                listOf(RoomEvent.DefaultPermissionChanged(command.permission, command.allowed))
            }
            is RoomCommand.SetIndividualPermission -> {
                requireAdmin(state, command.actor)
                listOf(RoomEvent.IndividualPermissionChanged(command.target, command.permission, command.allowed))
            }
            is RoomCommand.Tick -> decideTick(state, command.atMs)
            is RoomCommand.ShareScreen -> decideShareScreen(state, command)
            is RoomCommand.StopShareScreen -> decideStopShareScreen(state, command)
            is RoomCommand.ShareAudio -> decideShareAudio(state, command)
            is RoomCommand.StopShareAudio -> decideStopShareAudio(state, command)
            is RoomCommand.PlaybackStreamStart -> decidePlaybackStreamStart(state, command)
            is RoomCommand.PlaybackStreamStop -> decidePlaybackStreamStop(state, command)
            is RoomCommand.CursorPosition -> decideCursor(state, command)
            is RoomCommand.MouseClick -> decideMouseClick(state, command)
            is RoomCommand.KeyboardInput -> decideKeyboardInput(state, command)
        }
    }

    private fun decideShareScreen(state: RoomState, command: RoomCommand.ShareScreen): List<RoomEvent> {
        val participant = state.participants.values.firstOrNull { it.installationId == command.actorInstallationId }
            ?: throw RoomRuleViolation("Participant not found")
        if (command.sourceType !in listOf(
            app.pupu.watch.core.source.SourceType.FULL_SCREEN,
            app.pupu.watch.core.source.SourceType.APPLICATION,
            app.pupu.watch.core.source.SourceType.REGION,
        )) {
            throw RoomRuleViolation("Invalid source type for screen share")
        }
        if (!state.permissions.isAllowed(participant.installationId, app.pupu.watch.core.rights.Permission.SCREEN_SHARE)) {
            throw RoomRuleViolation("Permission denied: SCREEN_SHARE")
        }
        if (state.screenShare != null) {
            throw RoomRuleViolation("Screen share already active")
        }
        return listOf(RoomEvent.ScreenShareStarted(participant.id, command.screenShareId, command.sourceId, command.sourceType))
    }

    private fun decideStopShareScreen(state: RoomState, command: RoomCommand.StopShareScreen): List<RoomEvent> {
        val participant = state.participants.values.firstOrNull { it.installationId == command.actorInstallationId }
            ?: throw RoomRuleViolation("Participant not found")
        if (state.screenShare?.sharedByInstallationId != command.actorInstallationId) {
            throw RoomRuleViolation("Not active screen sharer")
        }
        return listOf(RoomEvent.ScreenShareStopped(participant.id))
    }

    /**
     * §66 audio screen share: the same contract as screen share — the SCREEN_SHARE right
     * (audio is part of showing), one active audio share per room, stop only by its owner.
     * Which sources feed the stream stays the owner's local state.
     */
    private fun decideShareAudio(state: RoomState, command: RoomCommand.ShareAudio): List<RoomEvent> {
        val participant = state.participants.values.firstOrNull { it.installationId == command.actorInstallationId }
            ?: throw RoomRuleViolation("Participant not found")
        if (!state.permissions.isAllowed(participant.installationId, app.pupu.watch.core.rights.Permission.SCREEN_SHARE)) {
            throw RoomRuleViolation("Permission denied: SCREEN_SHARE")
        }
        if (state.audioShare != null) {
            throw RoomRuleViolation("Audio share already active")
        }
        return listOf(RoomEvent.AudioShareStarted(participant.id, command.audioShareId))
    }

    private fun decideStopShareAudio(state: RoomState, command: RoomCommand.StopShareAudio): List<RoomEvent> {
        val participant = state.participants.values.firstOrNull { it.installationId == command.actorInstallationId }
            ?: throw RoomRuleViolation("Participant not found")
        if (state.audioShare?.sharedByInstallationId != command.actorInstallationId) {
            throw RoomRuleViolation("Not active audio sharer")
        }
        return listOf(RoomEvent.AudioShareStopped(participant.id))
    }

    /**
     * §124 multi-view: publish a stream next to the room's primary playback (queue and
     * synced position stay there). The sourceId is minted here — exactly like the backend's
     * `crypto.randomUUID()` — so no client can pick an id that shadows someone else's
     * stream. Violations are [PlaybackRuleViolation] so a LAN client receives the same codes
     * the internet backend sends (a [RoomRuleViolation] would surface on LAN as `ROOM_RULE`).
     */
    private fun decidePlaybackStreamStart(state: RoomState, command: RoomCommand.PlaybackStreamStart): List<RoomEvent> {
        val participant = state.participants.values.firstOrNull { it.installationId == command.actorInstallationId }
            ?: throw PlaybackRuleViolation("PARTICIPANT_NOT_FOUND", "Participant not found")
        PlaybackRules.requirePermission(state, command.actorInstallationId, Permission.SERVICE_VIDEO)
        val url = PlaybackRules.validateUrl(command.url)
        val title = PlaybackRules.validateTitle(command.title)
        val localFile = PlaybackRules.validateLocalFile(command.localFile)
        PlaybackRules.requireLocalFileDescriptor(url, localFile)
        val positionMs = if (command.positionMs != null) PlaybackRules.validatePosition(command.positionMs) else 0L
        if (state.playbackStreams.size >= PlaybackLimits.MAX_PLAYBACK_STREAMS) {
            throw PlaybackRuleViolation(
                "PLAYBACK_STREAMS_FULL",
                "A room may hold at most ${PlaybackLimits.MAX_PLAYBACK_STREAMS} playback streams",
            )
        }
        return listOf(
            RoomEvent.PlaybackStreamStarted(
                sourceId = UUID.randomUUID().toString(),
                participantId = participant.id,
                url = url,
                title = title,
                render = command.render,
                localFile = localFile,
                positionMs = positionMs,
            ),
        )
    }

    /** Only the stream's own owner — or the room owner, who answers for the whole room —
     *  may stop it; an unknown id is `STREAM_REQUIRED` ("gone" vs "not yours"). */
    private fun decidePlaybackStreamStop(state: RoomState, command: RoomCommand.PlaybackStreamStop): List<RoomEvent> {
        if (state.participants.values.none { it.installationId == command.actorInstallationId }) {
            throw PlaybackRuleViolation("PARTICIPANT_NOT_FOUND", "Participant not found")
        }
        val stream = state.playbackStreams[command.sourceId]
            ?: throw PlaybackRuleViolation("STREAM_REQUIRED", "Playback stream not found")
        val isRoomOwner = command.actorInstallationId == state.primaryOwnerInstallationId ||
            command.actorInstallationId == state.temporaryOwnerInstallationId
        if (stream.ownerInstallationId != command.actorInstallationId && !isRoomOwner) {
            throw PlaybackRuleViolation(
                "SOURCE_OWNER_REQUIRED",
                "Only the stream owner or room owner can stop the stream",
            )
        }
        return listOf(RoomEvent.PlaybackStreamStopped(command.sourceId))
    }

    private fun decideCursor(state: RoomState, command: RoomCommand.CursorPosition): List<RoomEvent> {
        val participant = state.participants[command.participantId]
            ?: throw RoomRuleViolation("Participant not found")
        if (state.remoteControlParticipantId != command.participantId) {
            // Allow if participant has CONTROL permission or is the screen sharer
            val isScreenSharer = state.activeScreenShareInstallationId == participant.installationId
            if (!isScreenSharer && !state.permissions.isAllowed(participant.installationId, app.pupu.watch.core.rights.Permission.SCREEN_SHARE)) {
                throw RoomRuleViolation("Permission denied: remote control")
            }
        }
        return listOf(RoomEvent.CursorPositionChanged(command.participantId, command.x, command.y))
    }

    private fun decideMouseClick(state: RoomState, command: RoomCommand.MouseClick): List<RoomEvent> {
        val participant = state.participants[command.participantId]
            ?: throw RoomRuleViolation("Participant not found")
        if (state.remoteControlParticipantId != command.participantId) {
            val isScreenSharer = state.activeScreenShareInstallationId == participant.installationId
            if (!isScreenSharer && !state.permissions.isAllowed(participant.installationId, app.pupu.watch.core.rights.Permission.SCREEN_SHARE)) {
                throw RoomRuleViolation("Permission denied: remote control")
            }
        }
        return listOf(RoomEvent.MouseClickEvent(command.participantId, command.button, command.x, command.y))
    }

    private fun decideKeyboardInput(state: RoomState, command: RoomCommand.KeyboardInput): List<RoomEvent> {
        val participant = state.participants[command.participantId]
            ?: throw RoomRuleViolation("Participant not found")
        if (state.remoteControlParticipantId != command.participantId) {
            val isScreenSharer = state.activeScreenShareInstallationId == participant.installationId
            if (!isScreenSharer && !state.permissions.isAllowed(participant.installationId, app.pupu.watch.core.rights.Permission.SCREEN_SHARE)) {
                throw RoomRuleViolation("Permission denied: remote control")
            }
        }
        return listOf(RoomEvent.KeyboardInputEvent(command.participantId, command.key, command.type, command.modifiers))
    }

    private fun decideJoin(state: RoomState, command: RoomCommand.Join): List<RoomEvent> {
        if (command.installationId in state.bannedInstallations) {
            throw RoomRuleViolation("Installation is banned in this room")
        }
        if (state.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD) {
            val since = state.emptySinceMs ?: error("Missing emptySinceMs")
            if (command.atMs - since >= gracePeriodMs) {
                throw RoomRuleViolation("Room grace period has expired")
            }
        }
        if (state.participants.values.any { it.id == command.participantId }) {
            throw RoomRuleViolation("Participant id is already used")
        }
        if (state.participants.values.any { it.installationId == command.installationId }) {
            throw RoomRuleViolation("Installation already has a participant in this room")
        }
        val participant = Participant(
            id = command.participantId,
            installationId = command.installationId,
            sessionId = command.sessionId,
            nickname = command.nickname,
            joinedAtMs = command.atMs,
        )
        val events = mutableListOf<RoomEvent>()
        events += RoomEvent.ParticipantJoined(participant)
        if (state.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD) {
            events += RoomEvent.LifecycleChanged(RoomLifecycle.ACTIVE, command.atMs)
        }
        val connectedAfter = state.connectedParticipants() + participant
        val primaryConnectedAfter = connectedAfter.any { it.installationId == state.primaryOwnerInstallationId }
        if (primaryConnectedAfter) {
            if (state.temporaryOwnerInstallationId != null) events += RoomEvent.TemporaryOwnerChanged(null)
        } else {
            val temporaryStillConnected = connectedAfter.any { it.installationId == state.temporaryOwnerInstallationId }
            if (!temporaryStillConnected) events += RoomEvent.TemporaryOwnerChanged(selectTemporaryOwner(connectedAfter))
        }
        return events
    }

    private fun decideLeave(state: RoomState, participantId: ParticipantId, atMs: Long): List<RoomEvent> {
        val leaving = state.participants[participantId] ?: throw RoomRuleViolation("Participant not found")
        val remainingParticipants = state.participants.values.filter { it.id != participantId }
        val connectedRemaining = remainingParticipants.filter { it.presence == Presence.CONNECTED }
        val events = mutableListOf<RoomEvent>(RoomEvent.ParticipantLeft(participantId))

        if (leaving.installationId == state.primaryOwnerInstallationId) {
            events += RoomEvent.TemporaryOwnerChanged(selectTemporaryOwner(connectedRemaining))
        } else if (leaving.installationId == state.temporaryOwnerInstallationId) {
            events += RoomEvent.TemporaryOwnerChanged(selectTemporaryOwner(connectedRemaining))
        }

        if (remainingParticipants.isEmpty()) {
            events += RoomEvent.LifecycleChanged(RoomLifecycle.EMPTY_GRACE_PERIOD, atMs)
        }
        return events
    }

    private fun decideConnectionLost(state: RoomState, command: RoomCommand.ConnectionLost): List<RoomEvent> {
        val participant = state.participants[command.participantId] ?: throw RoomRuleViolation("Participant not found")
        if (participant.presence == Presence.RECONNECTING) return emptyList()
        val remaining = state.participants.values.filter {
            it.id != participant.id && it.presence == Presence.CONNECTED
        }
        val events = mutableListOf<RoomEvent>(RoomEvent.ParticipantReconnecting(participant.id))
        if (
            participant.installationId == state.primaryOwnerInstallationId ||
            participant.installationId == state.temporaryOwnerInstallationId
        ) {
            events += RoomEvent.TemporaryOwnerChanged(selectTemporaryOwner(remaining))
        }
        return events
    }

    private fun decideReconnectExpired(state: RoomState, command: RoomCommand.ReconnectExpired): List<RoomEvent> {
        val participant = state.participants[command.participantId] ?: throw RoomRuleViolation("Participant not found")
        if (participant.presence != Presence.RECONNECTING) {
            throw RoomRuleViolation("Participant is not reconnecting")
        }
        return decideLeave(state, command.participantId, command.atMs)
    }

    private fun decideReconnect(state: RoomState, command: RoomCommand.Reconnect): List<RoomEvent> {
        val participant = state.participants[command.participantId] ?: throw RoomRuleViolation("Participant not found")
        if (participant.presence != Presence.RECONNECTING) {
            throw RoomRuleViolation("Participant is not reconnecting")
        }
        val events = mutableListOf<RoomEvent>(
            RoomEvent.ParticipantReconnected(participant.id, command.newSessionId)
        )
        val connectedAfter = state.connectedParticipants() + participant.copy(
            sessionId = command.newSessionId,
            presence = Presence.CONNECTED,
        )
        if (participant.installationId == state.primaryOwnerInstallationId) {
            if (state.temporaryOwnerInstallationId != null) events += RoomEvent.TemporaryOwnerChanged(null)
        } else {
            val primaryConnected = connectedAfter.any { it.installationId == state.primaryOwnerInstallationId }
            val temporaryStillConnected = connectedAfter.any { it.installationId == state.temporaryOwnerInstallationId }
            if (!primaryConnected && !temporaryStillConnected) {
                events += RoomEvent.TemporaryOwnerChanged(selectTemporaryOwner(connectedAfter))
            }
        }
        return events
    }

    private fun decideBan(state: RoomState, command: RoomCommand.Ban): List<RoomEvent> {
        requireAdmin(state, command.actor)
        val target = state.participants[command.target] ?: throw RoomRuleViolation("Participant not found")
        if (target.installationId == state.primaryOwnerInstallationId) {
            throw RoomRuleViolation("Primary owner cannot be banned")
        }
        val remainingParticipants = state.participants.values.filter { it.id != target.id }
        val connectedAfter = remainingParticipants.filter { it.presence == Presence.CONNECTED }
        val events = mutableListOf<RoomEvent>(RoomEvent.ParticipantBanned(target.id, target.installationId))
        if (target.installationId == state.temporaryOwnerInstallationId) {
            events += RoomEvent.TemporaryOwnerChanged(selectTemporaryOwner(connectedAfter))
        }
        if (remainingParticipants.isEmpty()) {
            events += RoomEvent.LifecycleChanged(RoomLifecycle.EMPTY_GRACE_PERIOD, command.atMs)
        }
        return events
    }

    private fun decideTransfer(state: RoomState, command: RoomCommand.TransferOwnership): List<RoomEvent> {
        if (command.actor != state.primaryOwnerInstallationId) {
            throw RoomRuleViolation("Only primary owner can transfer permanent ownership")
        }
        val target = state.participants[command.target] ?: throw RoomRuleViolation("Participant not found")
        val temporary = if (target.presence == Presence.CONNECTED) null else selectTemporaryOwner(state.connectedParticipants())
        return listOf(
            RoomEvent.PrimaryOwnerChanged(target.installationId),
            RoomEvent.TemporaryOwnerChanged(temporary),
        )
    }

    private fun decideTick(state: RoomState, atMs: Long): List<RoomEvent> {
        if (state.lifecycle != RoomLifecycle.EMPTY_GRACE_PERIOD) return emptyList()
        val since = state.emptySinceMs ?: return emptyList()
        return if (atMs - since >= gracePeriodMs) {
            listOf(RoomEvent.LifecycleChanged(RoomLifecycle.DESTROYED, atMs))
        } else emptyList()
    }

    private fun requireAdmin(state: RoomState, actor: InstallationId) {
        val role = state.roleOf(actor)
        if (role != RoomRole.PRIMARY_OWNER && role != RoomRole.TEMPORARY_OWNER) {
            throw RoomRuleViolation("Administrative permission required")
        }
    }

    private fun requireSettingsPermission(state: RoomState, actor: InstallationId) {
        val role = state.roleOf(actor)
        if (role == RoomRole.PRIMARY_OWNER || role == RoomRole.TEMPORARY_OWNER) return
        if (!state.permissions.isAllowed(actor, app.pupu.watch.core.rights.Permission.CHANGE_ROOM_SETTINGS)) {
            throw RoomRuleViolation("Room settings permission required")
        }
    }

    private fun selectTemporaryOwner(connected: List<Participant>): InstallationId? =
        connected.minWithOrNull(
            compareBy<Participant> { it.joinedAtMs }.thenBy { it.installationId.value }
        )?.installationId

    fun apply(state: RoomState, event: RoomEvent): RoomState {
        val next = when (event) {
            is RoomEvent.ParticipantJoined -> state.copy(
                participants = state.participants + (event.participant.id to event.participant),
                emptySinceMs = null,
            )
            is RoomEvent.ParticipantLeft -> {
                val left = state.participants[event.participantId]
                state.copy(
                    participants = state.participants - event.participantId,
                    // A sharer taking their device away ends the share: viewers must not wait
                    // on a stream whose owner is gone (§123 «корректное завершение»). §66:
                    // the same for the audio share.
                    screenShare = if (left != null && state.screenShare?.sharedByInstallationId == left.installationId) {
                        null
                    } else {
                        state.screenShare
                    },
                    audioShare = if (left != null && state.audioShare?.sharedByInstallationId == left.installationId) {
                        null
                    } else {
                        state.audioShare
                    },
                    // §124: streams whose owner is gone go with them — a viewer must not
                    // keep a tile pointed at a source nobody can pump any more.
                    playbackStreams = if (left != null) {
                        state.playbackStreams.filterValues { it.ownerInstallationId != left.installationId }
                    } else {
                        state.playbackStreams
                    },
                )
            }
            is RoomEvent.ParticipantReconnecting -> {
                val participant = state.participants.getValue(event.participantId)
                state.copy(participants = state.participants + (
                    event.participantId to participant.copy(presence = Presence.RECONNECTING)
                ))
            }
            is RoomEvent.ParticipantReconnected -> {
                val participant = state.participants.getValue(event.participantId)
                state.copy(participants = state.participants + (
                    event.participantId to participant.copy(
                        sessionId = event.newSessionId,
                        presence = Presence.CONNECTED,
                    )
                ))
            }
            is RoomEvent.ParticipantBanned -> {
                val banned = state.participants[event.participantId]
                state.copy(
                    participants = state.participants - event.participantId,
                    // Mirror of the backend's participant_banned: a ban takes the sharer's
                    // screen/audio shares and streams with them too.
                    screenShare = if (banned != null && state.screenShare?.sharedByInstallationId == banned.installationId) {
                        null
                    } else {
                        state.screenShare
                    },
                    audioShare = if (banned != null && state.audioShare?.sharedByInstallationId == banned.installationId) {
                        null
                    } else {
                        state.audioShare
                    },
                    playbackStreams = if (banned != null) {
                        state.playbackStreams.filterValues { it.ownerInstallationId != banned.installationId }
                    } else {
                        state.playbackStreams
                    },
                    bannedInstallations = state.bannedInstallations + event.installationId,
                )
            }
            is RoomEvent.InstallationUnbanned -> state.copy(
                bannedInstallations = state.bannedInstallations - event.installationId,
            )
            is RoomEvent.TemporaryOwnerChanged -> state.copy(
                temporaryOwnerInstallationId = event.installationId,
            )
            is RoomEvent.PrimaryOwnerChanged -> state.copy(
                primaryOwnerInstallationId = event.installationId,
            )
            is RoomEvent.RoomNameChanged -> state.copy(settings = state.settings.copy(name = event.name))
            is RoomEvent.VisibilityChanged -> state.copy(settings = state.settings.copy(visibility = event.visibility))
            is RoomEvent.AccessModeChanged -> state.copy(settings = state.settings.copy(accessMode = event.accessMode))
            is RoomEvent.ManualApprovalChanged -> state.copy(settings = state.settings.copy(manualApproval = event.required))
            is RoomEvent.PasswordRequirementChanged -> state.copy(settings = state.settings.copy(passwordRequired = event.required))
            is RoomEvent.DefaultPermissionChanged -> state.copy(
                permissions = state.permissions.withDefault(event.permission, event.allowed),
            )
            is RoomEvent.IndividualPermissionChanged -> state.copy(
                permissions = state.permissions.withOverride(
                    event.installationId,
                    event.permission,
                    event.allowed,
                ),
            )
            is RoomEvent.LifecycleChanged -> state.copy(
                lifecycle = event.lifecycle,
                emptySinceMs = if (event.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD) event.atMs else null,
            )
            is RoomEvent.ScreenShareStarted -> state.copy(
                screenShare = ScreenShareInfo(
                    id = event.screenShareId,
                    sourceType = event.sourceType,
                    sourceId = event.sourceId,
                    sharedByInstallationId = state.participants.getValue(event.participantId).installationId,
                ),
            )
            is RoomEvent.ScreenShareStopped -> state.copy(
                screenShare = null,
                remoteControlParticipantId = null,
            )
            is RoomEvent.AudioShareStarted -> state.copy(
                audioShare = AudioShareInfo(
                    id = event.audioShareId,
                    sharedByInstallationId = state.participants.getValue(event.participantId).installationId,
                ),
            )
            is RoomEvent.AudioShareStopped -> state.copy(
                audioShare = null,
            )
            is RoomEvent.PlaybackStreamStarted -> state.copy(
                playbackStreams = state.playbackStreams + (event.sourceId to PlaybackStreamInfo(
                    source = PlaybackStreamSource(
                        url = event.url,
                        title = event.title,
                        render = event.render,
                        localFile = event.localFile,
                    ),
                    // Slice 1 has no per-stream command: a stream starts playing and its
                    // position is write-once until §124 gains per-stream control.
                    playing = true,
                    positionMs = event.positionMs,
                    ownerInstallationId = state.participants.getValue(event.participantId).installationId,
                )),
            )
            is RoomEvent.PlaybackStreamStopped -> state.copy(
                playbackStreams = state.playbackStreams - event.sourceId,
            )
            is RoomEvent.CursorPositionChanged -> state.copy()
            is RoomEvent.MouseClickEvent -> state.copy()
            is RoomEvent.KeyboardInputEvent -> state.copy()
        }
        return next.copy(revision = state.revision + 1)
    }
}
