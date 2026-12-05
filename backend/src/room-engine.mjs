import crypto from 'node:crypto';
import {
  requireLocalFileDescriptor,
  requirePlaybackPermission,
  validateLocalFile,
  validatePlaybackTitle,
  validatePlaybackUrl,
  validatePosition,
  validateRender,
} from './playback.mjs';

const GRACE_PERIOD_MS = 10 * 60 * 1000;

// §124 multi-view: how many concurrent playback streams one room may hold on top of the
// primary source. The cap keeps a weak viewer from drowning in tiles (§43).
const MAX_PLAYBACK_STREAMS = 16;

export class RoomRuleViolation extends Error {
  constructor(code, message) {
    super(message);
    this.name = 'RoomRuleViolation';
    this.code = code;
  }
}

export function createRoomState({ roomId, owner, atMs, settings = defaultRoomSettings(), permissions = defaultPermissions() }) {
  return {
    id: roomId,
    lifecycle: 'ACTIVE',
    primaryOwnerInstallationId: owner.installationId,
    temporaryOwnerInstallationId: null,
    participants: { [owner.id]: owner },
    bannedInstallations: [],
    settings: normalizeRoomSettings(settings),
    permissions: {
      defaults: normalizePermissionDefaults(permissions),
      individual: {},
    },
    sources: {},
    emptySinceMs: null,
    createdAtMs: atMs,
    revision: 1,
    // §123: the active screen share (null = nobody shares); travels in every room snapshot.
    screenShare: null,
    // §66: the active audio share (null = silent room); same snapshot contract.
    audioShare: null,
    // §124 multi-view: secondary playback streams { sourceId → { source, playing,
    // positionMs, ownerInstallationId } }. The primary playback_state stays the shared-view
    // source (queue, synced position), so a client without `multi-view-v1` reads exactly
    // what it reads today.
    playbackStreams: {},
  };
}

export function handleRoomCommand(state, command, { gracePeriodMs = GRACE_PERIOD_MS } = {}) {
  const events = decideRoomCommand(state, command, { gracePeriodMs });
  let next = state;
  for (const event of events) next = applyRoomEvent(next, event);
  return { state: next, events };
}

export function decideRoomCommand(state, command, { gracePeriodMs = GRACE_PERIOD_MS } = {}) {
  if (state.lifecycle === 'DESTROYED' && command.type !== 'tick') {
    throw new RoomRuleViolation('ROOM_DESTROYED', 'Room is destroyed');
  }
  switch (command.type) {
    case 'join': return decideJoin(state, command, gracePeriodMs);
    case 'leave': return decideLeave(state, command.participantId, command.atMs);
    case 'connection_lost': return decideConnectionLost(state, command);
    case 'reconnect_expired': return decideReconnectExpired(state, command);
    case 'reconnect': return decideReconnect(state, command);
    case 'kick':
      requireAdmin(state, command.actorInstallationId);
      return decideLeave(state, command.targetParticipantId, command.atMs);
    case 'ban': return decideBan(state, command);
    case 'unban':
      requireAdmin(state, command.actorInstallationId);
      return [{ type: 'installation_unbanned', installationId: command.targetInstallationId }];
    case 'transfer_ownership': return decideTransfer(state, command);
    case 'set_room_name': {
      requireSettingsPermission(state, command.actorInstallationId);
      const name = normalizeRoomName(command.name);
      return [{ type: 'room_name_changed', name }];
    }
    case 'set_visibility':
      requireSettingsPermission(state, command.actorInstallationId);
      requireEnum(command.visibility, ['VISIBLE', 'HIDDEN'], 'visibility');
      return [{ type: 'visibility_changed', visibility: command.visibility }];
    case 'set_access_mode':
      requireSettingsPermission(state, command.actorInstallationId);
      requireEnum(command.accessMode, ['OPEN', 'CLOSED'], 'accessMode');
      return [{ type: 'access_mode_changed', accessMode: command.accessMode }];
    case 'set_manual_approval':
      requireSettingsPermission(state, command.actorInstallationId);
      return [{ type: 'manual_approval_changed', required: Boolean(command.required) }];
    case 'set_password_required':
      requireSettingsPermission(state, command.actorInstallationId);
      return [{ type: 'password_requirement_changed', required: Boolean(command.required) }];
    case 'set_default_permission':
      requireAdmin(state, command.actorInstallationId);
      requirePermissionName(command.permission);
      return [{ type: 'default_permission_changed', permission: command.permission, allowed: Boolean(command.allowed) }];
    case 'set_individual_permission':
      requireAdmin(state, command.actorInstallationId);
      requirePermissionName(command.permission);
      return [{
        type: 'individual_permission_changed',
        installationId: command.targetInstallationId,
        permission: command.permission,
        allowed: Boolean(command.allowed),
      }];
    case 'share_screen': return decideShareScreen(state, command);
    case 'stop_share_screen': return decideStopShareScreen(state, command);
    case 'share_audio': return decideShareAudio(state, command);
    case 'stop_share_audio': return decideStopShareAudio(state, command);
    case 'playback_stream_start': return decidePlaybackStreamStart(state, command);
    case 'playback_stream_stop': return decidePlaybackStreamStop(state, command);
    case 'tick': return decideTick(state, command.atMs, gracePeriodMs);
    default: throw new RoomRuleViolation('UNSUPPORTED_ROOM_COMMAND', `Unsupported room command: ${command.type}`);
  }
}

/**
 * §123 screen share: one active sharer per room, gated by the SCREEN_SHARE right and a
 * source type the spec allows (full screen / application / region). Mirrors the Kotlin
 * RoomEngine so both engines decide identically.
 */
function decideShareScreen(state, command) {
  const participant = Object.values(state.participants)
    .find((p) => p.installationId === command.actorInstallationId);
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (!['FULL_SCREEN', 'APPLICATION', 'REGION'].includes(command.sourceType)) {
    throw new RoomRuleViolation('BAD_REQUEST', 'Invalid source type for screen share');
  }
  if (!permissionAllowed(state, participant.installationId, 'SCREEN_SHARE')) {
    throw new RoomRuleViolation('SCREEN_SHARE_REQUIRED', 'Permission denied: SCREEN_SHARE');
  }
  if (state.screenShare) throw new RoomRuleViolation('SCREEN_SHARE_ACTIVE', 'Screen share already active');
  return [{
    type: 'screen_share_started',
    participantId: participant.id,
    screenShareId: command.screenShareId,
    sourceType: command.sourceType,
    sourceId: typeof command.sourceId === 'string' ? command.sourceId : null,
    atMs: command.atMs,
  }];
}

function decideStopShareScreen(state, command) {
  const participant = Object.values(state.participants)
    .find((p) => p.installationId === command.actorInstallationId);
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (state.screenShare?.sharedByInstallationId !== command.actorInstallationId) {
    throw new RoomRuleViolation('NOT_ACTIVE_SCREEN_SHARER', 'Not active screen sharer');
  }
  return [{ type: 'screen_share_stopped', participantId: participant.id, atMs: command.atMs }];
}

/**
 * §66 audio screen share: the same contract as screen share — the SCREEN_SHARE right (audio
 * is part of showing, §66 is titled «Аудио screen share»), one active audio share per room,
 * stop only by its owner. Which sources feed the stream stays the owner's local state.
 */
function decideShareAudio(state, command) {
  const participant = Object.values(state.participants)
    .find((p) => p.installationId === command.actorInstallationId);
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (!permissionAllowed(state, participant.installationId, 'SCREEN_SHARE')) {
    throw new RoomRuleViolation('SCREEN_SHARE_REQUIRED', 'Permission denied: SCREEN_SHARE');
  }
  if (state.audioShare) throw new RoomRuleViolation('AUDIO_SHARE_ACTIVE', 'Audio share already active');
  return [{
    type: 'audio_share_started',
    participantId: participant.id,
    audioShareId: command.audioShareId,
    atMs: command.atMs,
  }];
}

function decideStopShareAudio(state, command) {
  const participant = Object.values(state.participants)
    .find((p) => p.installationId === command.actorInstallationId);
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (state.audioShare?.sharedByInstallationId !== command.actorInstallationId) {
    throw new RoomRuleViolation('NOT_ACTIVE_AUDIO_SHARER', 'Not active audio sharer');
  }
  return [{ type: 'audio_share_stopped', participantId: participant.id, atMs: command.atMs }];
}

/**
 * §124 multi-view: a participant publishes an extra stream next to the room's primary
 * playback, which keeps the queue and the synced position for the shared view. The server
 * mints the sourceId (as `playback_start` does), so a client can never pick an id that
 * shadows someone else's stream. Mirrors the Kotlin RoomEngine decidePlaybackStreamStart.
 */
function decidePlaybackStreamStart(state, command) {
  const participant = Object.values(state.participants)
    .find((p) => p.installationId === command.actorInstallationId);
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  requirePlaybackPermission(state, command.actorInstallationId, 'SERVICE_VIDEO');
  const url = validatePlaybackUrl(command.url);
  const title = validatePlaybackTitle(command.title ?? null);
  const render = validateRender(command.render ?? null);
  const localFile = validateLocalFile(command.localFile ?? null);
  requireLocalFileDescriptor(url, localFile);
  const positionMs = command.positionMs == null ? 0 : validatePosition(command.positionMs);
  if (Object.keys(state.playbackStreams ?? {}).length >= MAX_PLAYBACK_STREAMS) {
    throw new RoomRuleViolation('PLAYBACK_STREAMS_FULL', `A room may hold at most ${MAX_PLAYBACK_STREAMS} playback streams`);
  }
  return [{
    type: 'playback_stream_started',
    sourceId: crypto.randomUUID(),
    participantId: participant.id,
    url,
    title,
    render,
    localFile,
    positionMs,
    atMs: command.atMs,
  }];
}

/**
 * Only the stream's own owner — or the room owner, who answers for the whole room — may
 * stop a stream; an unknown id is `STREAM_REQUIRED` so the caller can tell "gone" from
 * "not yours".
 */
function decidePlaybackStreamStop(state, command) {
  const participant = Object.values(state.participants)
    .find((p) => p.installationId === command.actorInstallationId);
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  const stream = state.playbackStreams?.[command.sourceId];
  if (!stream) throw new RoomRuleViolation('STREAM_REQUIRED', 'Playback stream not found');
  const isRoomOwner = command.actorInstallationId === state.primaryOwnerInstallationId ||
    command.actorInstallationId === state.temporaryOwnerInstallationId;
  if (stream.ownerInstallationId !== command.actorInstallationId && !isRoomOwner) {
    throw new RoomRuleViolation('SOURCE_OWNER_REQUIRED', 'Only the stream owner or room owner can stop the stream');
  }
  return [{ type: 'playback_stream_stopped', sourceId: command.sourceId, atMs: command.atMs }];
}

/** §124: a stream whose owner left must not linger — nobody can pump it any more. */
function withoutStreamsOf(playbackStreams, installationId) {
  return Object.fromEntries(
    Object.entries(playbackStreams ?? {}).filter(([, stream]) => stream.ownerInstallationId !== installationId),
  );
}

function permissionAllowed(state, installationId, permission) {
  const individual = state.permissions.individual?.[installationId];
  if (individual && Object.hasOwn(individual, permission)) return Boolean(individual[permission]);
  return Boolean(state.permissions.defaults?.[permission]);
}

function decideJoin(state, command, gracePeriodMs) {
  if (state.bannedInstallations.includes(command.installationId)) {
    throw new RoomRuleViolation('BANNED', 'Installation is banned in this room');
  }
  if (state.lifecycle === 'EMPTY_GRACE_PERIOD') {
    if (state.emptySinceMs == null) throw new Error('Missing emptySinceMs');
    if (command.atMs - state.emptySinceMs >= gracePeriodMs) {
      throw new RoomRuleViolation('ROOM_EXPIRED', 'Room grace period has expired');
    }
  }
  if (state.participants[command.participantId]) {
    throw new RoomRuleViolation('PARTICIPANT_ID_USED', 'Participant id is already used');
  }
  if (Object.values(state.participants).some((p) => p.installationId === command.installationId)) {
    throw new RoomRuleViolation('INSTALLATION_ALREADY_JOINED', 'Installation already has a participant in this room');
  }
  const participant = {
    id: command.participantId,
    installationId: command.installationId,
    sessionId: command.sessionId,
    nickname: command.nickname,
    joinedAtMs: command.atMs,
    presence: 'CONNECTED',
  };
  const events = [{ type: 'participant_joined', participant }];
  if (state.lifecycle === 'EMPTY_GRACE_PERIOD') events.push({ type: 'lifecycle_changed', lifecycle: 'ACTIVE', atMs: command.atMs });
  const connectedAfter = [...Object.values(state.participants).filter((p) => p.presence === 'CONNECTED'), participant];
  const primaryConnectedAfter = connectedAfter.some((p) => p.installationId === state.primaryOwnerInstallationId);
  if (primaryConnectedAfter) {
    if (state.temporaryOwnerInstallationId) events.push({ type: 'temporary_owner_changed', installationId: null });
  } else {
    const temporaryStillConnected = connectedAfter.some((p) => p.installationId === state.temporaryOwnerInstallationId);
    if (!temporaryStillConnected) events.push({ type: 'temporary_owner_changed', installationId: selectTemporaryOwner(connectedAfter) });
  }
  return events;
}

function decideLeave(state, participantId, atMs) {
  const leaving = state.participants[participantId];
  if (!leaving) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  const remainingParticipants = Object.values(state.participants).filter((p) => p.id !== participantId);
  const connectedRemaining = remainingParticipants.filter((p) => p.presence === 'CONNECTED');
  const events = [{ type: 'participant_left', participantId }];
  if (leaving.installationId === state.primaryOwnerInstallationId || leaving.installationId === state.temporaryOwnerInstallationId) {
    events.push({ type: 'temporary_owner_changed', installationId: selectTemporaryOwner(connectedRemaining) });
  }
  if (remainingParticipants.length === 0) events.push({ type: 'lifecycle_changed', lifecycle: 'EMPTY_GRACE_PERIOD', atMs });
  return events;
}

function decideConnectionLost(state, command) {
  const participant = state.participants[command.participantId];
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (participant.presence === 'RECONNECTING') return [];
  const remaining = Object.values(state.participants).filter((p) => p.id !== participant.id && p.presence === 'CONNECTED');
  const events = [{ type: 'participant_reconnecting', participantId: participant.id }];
  if (participant.installationId === state.primaryOwnerInstallationId || participant.installationId === state.temporaryOwnerInstallationId) {
    events.push({ type: 'temporary_owner_changed', installationId: selectTemporaryOwner(remaining) });
  }
  return events;
}

function decideReconnectExpired(state, command) {
  const participant = state.participants[command.participantId];
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (participant.presence !== 'RECONNECTING') throw new RoomRuleViolation('NOT_RECONNECTING', 'Participant is not reconnecting');
  return decideLeave(state, command.participantId, command.atMs);
}

function decideReconnect(state, command) {
  const participant = state.participants[command.participantId];
  if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (participant.presence !== 'RECONNECTING') throw new RoomRuleViolation('NOT_RECONNECTING', 'Participant is not reconnecting');
  const events = [{ type: 'participant_reconnected', participantId: participant.id, newSessionId: command.newSessionId }];
  const connectedAfter = [
    ...Object.values(state.participants).filter((p) => p.presence === 'CONNECTED'),
    { ...participant, sessionId: command.newSessionId, presence: 'CONNECTED' },
  ];
  if (participant.installationId === state.primaryOwnerInstallationId) {
    if (state.temporaryOwnerInstallationId) events.push({ type: 'temporary_owner_changed', installationId: null });
  } else {
    const primaryConnected = connectedAfter.some((p) => p.installationId === state.primaryOwnerInstallationId);
    const temporaryStillConnected = connectedAfter.some((p) => p.installationId === state.temporaryOwnerInstallationId);
    if (!primaryConnected && !temporaryStillConnected) {
      events.push({ type: 'temporary_owner_changed', installationId: selectTemporaryOwner(connectedAfter) });
    }
  }
  return events;
}

function decideBan(state, command) {
  requireAdmin(state, command.actorInstallationId);
  const target = state.participants[command.targetParticipantId];
  if (!target) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  if (target.installationId === state.primaryOwnerInstallationId) {
    throw new RoomRuleViolation('CANNOT_BAN_PRIMARY_OWNER', 'Primary owner cannot be banned');
  }
  const remainingParticipants = Object.values(state.participants).filter((p) => p.id !== target.id);
  const connectedRemaining = remainingParticipants.filter((p) => p.presence === 'CONNECTED');
  const events = [{ type: 'participant_banned', participantId: target.id, installationId: target.installationId }];
  if (target.installationId === state.temporaryOwnerInstallationId) {
    events.push({ type: 'temporary_owner_changed', installationId: selectTemporaryOwner(connectedRemaining) });
  }
  if (remainingParticipants.length === 0) events.push({ type: 'lifecycle_changed', lifecycle: 'EMPTY_GRACE_PERIOD', atMs: command.atMs });
  return events;
}

function decideTransfer(state, command) {
  if (command.actorInstallationId !== state.primaryOwnerInstallationId) {
    throw new RoomRuleViolation('PRIMARY_OWNER_REQUIRED', 'Only primary owner can transfer permanent ownership');
  }
  const target = state.participants[command.targetParticipantId];
  if (!target) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
  const temporaryOwnerInstallationId = target.presence === 'CONNECTED'
    ? null
    : selectTemporaryOwner(Object.values(state.participants).filter((p) => p.presence === 'CONNECTED'));
  return [
    { type: 'primary_owner_changed', installationId: target.installationId },
    { type: 'temporary_owner_changed', installationId: temporaryOwnerInstallationId },
  ];
}

function decideTick(state, atMs, gracePeriodMs) {
  if (state.lifecycle !== 'EMPTY_GRACE_PERIOD' || state.emptySinceMs == null) return [];
  return atMs - state.emptySinceMs >= gracePeriodMs
    ? [{ type: 'lifecycle_changed', lifecycle: 'DESTROYED', atMs }]
    : [];
}

function roleOf(state, installationId) {
  if (installationId === state.primaryOwnerInstallationId) return 'PRIMARY_OWNER';
  if (installationId === state.temporaryOwnerInstallationId) return 'TEMPORARY_OWNER';
  return 'PARTICIPANT';
}

function requireAdmin(state, installationId) {
  const role = roleOf(state, installationId);
  if (role !== 'PRIMARY_OWNER' && role !== 'TEMPORARY_OWNER') {
    throw new RoomRuleViolation('ADMIN_REQUIRED', 'Administrative permission required');
  }
}

function requireSettingsPermission(state, installationId) {
  const role = roleOf(state, installationId);
  if (role === 'PRIMARY_OWNER' || role === 'TEMPORARY_OWNER') return;
  const individual = state.permissions.individual[installationId]?.CHANGE_ROOM_SETTINGS;
  const allowed = individual ?? state.permissions.defaults.CHANGE_ROOM_SETTINGS;
  if (!allowed) throw new RoomRuleViolation('ROOM_SETTINGS_PERMISSION_REQUIRED', 'Room settings permission required');
}

function selectTemporaryOwner(participants) {
  const sorted = [...participants].sort((a, b) => a.joinedAtMs - b.joinedAtMs || a.installationId.localeCompare(b.installationId));
  return sorted[0]?.installationId ?? null;
}

export function applyRoomEvent(state, event) {
  let next;
  switch (event.type) {
    case 'participant_joined':
      next = { ...state, participants: { ...state.participants, [event.participant.id]: event.participant }, emptySinceMs: null };
      break;
    case 'participant_left': {
      const participants = { ...state.participants };
      const left = participants[event.participantId];
      delete participants[event.participantId];
      // §123: a sharer taking their device away ends the share — viewers must not wait on a
      // stream whose owner is gone. §66: the same for the audio share.
      const screenShare = left && state.screenShare?.sharedByInstallationId === left.installationId
        ? null
        : state.screenShare;
      const audioShare = left && state.audioShare?.sharedByInstallationId === left.installationId
        ? null
        : state.audioShare;
      // §124: streams whose owner is gone go with them — a viewer must not keep a tile
      // pointed at a source nobody can pump any more.
      const playbackStreams = left
        ? withoutStreamsOf(state.playbackStreams, left.installationId)
        : (state.playbackStreams ?? {});
      next = { ...state, participants, screenShare, audioShare, playbackStreams };
      break;
    }
    case 'participant_reconnecting': {
      const p = state.participants[event.participantId];
      next = { ...state, participants: { ...state.participants, [p.id]: { ...p, presence: 'RECONNECTING' } } };
      break;
    }
    case 'participant_reconnected': {
      const p = state.participants[event.participantId];
      next = { ...state, participants: { ...state.participants, [p.id]: { ...p, sessionId: event.newSessionId, presence: 'CONNECTED' } } };
      break;
    }
    case 'participant_banned': {
      const participants = { ...state.participants };
      const banned = participants[event.participantId];
      delete participants[event.participantId];
      const screenShare = banned && state.screenShare?.sharedByInstallationId === banned.installationId
        ? null
        : state.screenShare;
      const audioShare = banned && state.audioShare?.sharedByInstallationId === banned.installationId
        ? null
        : state.audioShare;
      const playbackStreams = banned
        ? withoutStreamsOf(state.playbackStreams, banned.installationId)
        : (state.playbackStreams ?? {});
      next = { ...state, participants, screenShare, audioShare, playbackStreams, bannedInstallations: [...new Set([...state.bannedInstallations, event.installationId])] };
      break;
    }
    case 'installation_unbanned':
      next = { ...state, bannedInstallations: state.bannedInstallations.filter((id) => id !== event.installationId) };
      break;
    case 'temporary_owner_changed': next = { ...state, temporaryOwnerInstallationId: event.installationId }; break;
    case 'primary_owner_changed': next = { ...state, primaryOwnerInstallationId: event.installationId }; break;
    case 'room_name_changed': next = { ...state, settings: { ...state.settings, name: event.name } }; break;
    case 'visibility_changed': next = { ...state, settings: { ...state.settings, visibility: event.visibility } }; break;
    case 'access_mode_changed': next = { ...state, settings: { ...state.settings, accessMode: event.accessMode } }; break;
    case 'manual_approval_changed': next = { ...state, settings: { ...state.settings, manualApproval: event.required } }; break;
    case 'password_requirement_changed': next = { ...state, settings: { ...state.settings, passwordRequired: event.required } }; break;
    case 'default_permission_changed':
      next = { ...state, permissions: { ...state.permissions, defaults: { ...state.permissions.defaults, [event.permission]: event.allowed } } };
      break;
    case 'individual_permission_changed':
      next = {
        ...state,
        permissions: {
          ...state.permissions,
          individual: {
            ...state.permissions.individual,
            [event.installationId]: {
              ...(state.permissions.individual[event.installationId] ?? {}),
              [event.permission]: event.allowed,
            },
          },
        },
      };
      break;
    case 'lifecycle_changed':
      next = { ...state, lifecycle: event.lifecycle, emptySinceMs: event.lifecycle === 'EMPTY_GRACE_PERIOD' ? event.atMs : null };
      break;
    case 'screen_share_started': {
      const participant = state.participants[event.participantId];
      next = {
        ...state,
        screenShare: {
          id: event.screenShareId,
          sourceType: event.sourceType,
          sourceId: event.sourceId ?? null,
          sharedByInstallationId: participant?.installationId ?? null,
        },
      };
      break;
    }
    case 'screen_share_stopped':
      next = { ...state, screenShare: null };
      break;
    case 'audio_share_started': {
      const participant = state.participants[event.participantId];
      next = {
        ...state,
        audioShare: {
          id: event.audioShareId,
          sharedByInstallationId: participant?.installationId ?? null,
        },
      };
      break;
    }
    case 'audio_share_stopped':
      next = { ...state, audioShare: null };
      break;
    case 'playback_stream_started': {
      const participant = state.participants[event.participantId];
      next = {
        ...state,
        playbackStreams: {
          ...(state.playbackStreams ?? {}),
          [event.sourceId]: {
            source: {
              url: event.url,
              title: event.title ?? null,
              render: event.render ?? 'MEDIA',
              localFile: event.localFile ?? null,
            },
            // Slice 1 has no per-stream command yet: a stream starts playing and its
            // position is write-once until §124 gains per-stream control.
            playing: true,
            positionMs: event.positionMs,
            ownerInstallationId: participant?.installationId ?? null,
          },
        },
      };
      break;
    }
    case 'playback_stream_stopped': {
      const playbackStreams = { ...(state.playbackStreams ?? {}) };
      delete playbackStreams[event.sourceId];
      next = { ...state, playbackStreams };
      break;
    }
    default: throw new Error(`Unknown room event: ${event.type}`);
  }
  return { ...next, revision: state.revision + 1 };
}

export const PERMISSIONS = Object.freeze([
  'CHANGE_ROOM_SETTINGS', 'CHAT', 'SEND_IMAGES', 'SCREEN_SHARE', 'SHARE_APPLICATION', 'SHARE_REGION',
  'SHARE_LOCAL_FILE', 'SERVICE_VIDEO', 'WEB_SOURCE', 'SUGGEST_CONTENT', 'ADD_TO_QUEUE', 'REACTIONS', 'SOUNDBOARD', 'MICROPHONE',
]);

function defaultPermissions() {
  const result = Object.fromEntries(PERMISSIONS.map((p) => [p, false]));
  for (const p of ['CHAT', 'SEND_IMAGES', 'SUGGEST_CONTENT', 'REACTIONS']) result[p] = true;
  return result;
}


export function normalizePermissionDefaults(value = {}) {
  const defaults = defaultPermissions();
  if (!value || typeof value !== 'object' || Array.isArray(value)) return defaults;
  for (const permission of PERMISSIONS) {
    if (Object.hasOwn(value, permission)) defaults[permission] = Boolean(value[permission]);
  }
  return defaults;
}

function requirePermissionName(permission) {
  if (!PERMISSIONS.includes(permission)) throw new RoomRuleViolation('BAD_PERMISSION', 'Unknown permission');
}


export function defaultRoomSettings() {
  return { name: 'Комната', visibility: 'VISIBLE', accessMode: 'OPEN', passwordRequired: false, manualApproval: false };
}

export function normalizeRoomSettings(value = {}) {
  const name = normalizeRoomName(value.name ?? 'Комната');
  const visibility = value.visibility ?? 'VISIBLE';
  const accessMode = value.accessMode ?? 'OPEN';
  requireEnum(visibility, ['VISIBLE', 'HIDDEN'], 'visibility');
  requireEnum(accessMode, ['OPEN', 'CLOSED'], 'accessMode');
  return {
    name, visibility, accessMode,
    passwordRequired: Boolean(value.passwordRequired),
    manualApproval: Boolean(value.manualApproval),
  };
}

function normalizeRoomName(value) {
  if (typeof value !== 'string') throw new RoomRuleViolation('BAD_ROOM_NAME', 'Invalid room name');
  const name = value.trim();
  if (name.length < 1 || name.length > 120) throw new RoomRuleViolation('BAD_ROOM_NAME', 'Invalid room name');
  return name;
}

function requireEnum(value, allowed, field) {
  if (!allowed.includes(value)) throw new RoomRuleViolation('BAD_ROOM_SETTING', `Invalid ${field}`);
}
