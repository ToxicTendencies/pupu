import { createRoomState, handleRoomCommand, RoomRuleViolation } from './room-engine.mjs';
import { createInviteToken, createPasswordVerifier, evaluateAdmission, hashInviteToken } from './admission.mjs';
import crypto from 'node:crypto';

// The backend keeps a disconnected participant inside the room for this long before it counts as
// a real leave. It used to be 35 s, which was tuned to the client's old 30 s recovery window and
// meant that any device sleep longer than half a minute threw the user out of the room (and, for
// the last participant, started the empty-room grace countdown). It now matches the room grace
// period so a phone that sleeps and wakes simply resumes its membership.
const RECONNECT_TIMEOUT_MS = 10 * 60 * 1000;
const ROOM_GRACE_PERIOD_MS = 10 * 60 * 1000;

export class RoomRegistry {
  #rooms = new Map();
  #reconnectTimers = new Map();
  #destroyTimers = new Map();

  constructor({ now = () => Date.now(), onMutation = () => {}, recoveryCodec = null } = {}) {
    this.now = now;
    this.onMutation = onMutation;
    this.recoveryCodec = recoveryCodec;
  }

  get(roomId) { return this.#rooms.get(roomId)?.state ?? null; }
  has(roomId) { return this.#rooms.has(roomId); }
  roomCount() { return this.#rooms.size; }

  recoveryCapsuleFor(roomId) {
    if (!this.recoveryCodec) return null;
    const room = this.#requireRoom(roomId);
    return this.recoveryCodec.seal({
      state: structuredClone(room.state),
      admission: {
        passwordVerifier: room.admission.passwordVerifier ? structuredClone(room.admission.passwordVerifier) : null,
        inviteTokenHashes: [...room.admission.inviteTokenHashes],
      },
    });
  }

  recoverFromCapsule({ roomId, capsule }) {
    if (this.#rooms.has(roomId)) return this.#rooms.get(roomId).state;
    if (!this.recoveryCodec || typeof capsule !== 'string' || capsule.length === 0) {
      throw new RoomRuleViolation('ROOM_NOT_FOUND', 'Room not found');
    }
    const { record, issuedAtMs } = this.recoveryCodec.open(capsule, roomId);
    let state = structuredClone(record.state);
    if (state.lifecycle === 'DESTROYED') throw new RoomRuleViolation('ROOM_EXPIRED', 'Room grace period has expired');

    // A fresh backend process has no live sockets from the old process. Any participant that
    // was CONNECTED in the signed snapshot must therefore be treated as reconnecting.
    const participants = Object.fromEntries(Object.entries(state.participants ?? {}).map(([id, participant]) => [
      id, { ...participant, presence: participant.presence === 'CONNECTED' ? 'RECONNECTING' : participant.presence },
    ]));
    state = { ...state, participants, temporaryOwnerInstallationId: null };

    // §124: capsules sealed before multi-view carry no stream map; normalize it so the
    // engine and every snapshot always see a plain object.
    if (!state.playbackStreams || typeof state.playbackStreams !== 'object' || Array.isArray(state.playbackStreams)) {
      state = { ...state, playbackStreams: {} };
    }

    // If the capsule represents an empty room, preserve its exact grace-period timestamp.
    // For a process crash while participants existed, keep ACTIVE and let resume restore sockets.
    if (state.lifecycle === 'EMPTY_GRACE_PERIOD' && state.emptySinceMs != null) {
      if (this.now() - state.emptySinceMs >= ROOM_GRACE_PERIOD_MS) {
        throw new RoomRuleViolation('ROOM_EXPIRED', 'Room grace period has expired');
      }
    } else if (Object.keys(participants).length === 0) {
      // Defensive fallback for an older/partial capsule. Its signed issue time is the earliest
      // trustworthy point from which we can count the empty-room grace period.
      state = { ...state, lifecycle: 'EMPTY_GRACE_PERIOD', emptySinceMs: issuedAtMs };
    }

    this.#rooms.set(roomId, {
      state,
      connections: new Map(),
      admission: {
        passwordVerifier: record.admission.passwordVerifier ? structuredClone(record.admission.passwordVerifier) : null,
        inviteTokenHashes: new Set(record.admission.inviteTokenHashes),
        pending: new Map(),
      },
    });

    if (state.lifecycle === 'EMPTY_GRACE_PERIOD') this.#scheduleDestroy(roomId, state.emptySinceMs);
    else {
      for (const participant of Object.values(participants)) {
        if (participant.presence === 'RECONNECTING') this.#scheduleReconnectExpiry(roomId, participant.id);
      }
    }
    return state;
  }

  create({ roomId, owner, connection, settings, password = null, permissions = null }) {
    if (this.#rooms.has(roomId)) throw new RoomRuleViolation('ROOM_EXISTS', 'Room already exists');
    const atMs = this.now();
    const normalizedOwner = { ...owner, joinedAtMs: atMs, presence: 'CONNECTED' };
    const state = createRoomState({ roomId, owner: normalizedOwner, atMs, settings, permissions: permissions ?? undefined });
    const passwordVerifier = state.settings.passwordRequired ? createPasswordVerifier(password) : null;
    this.#rooms.set(roomId, {
      state,
      connections: new Map([[normalizedOwner.id, connection]]),
      admission: { passwordVerifier, inviteTokenHashes: new Set(), pending: new Map() },
    });
    this.#bindConnection(connection, roomId, normalizedOwner.id);
    return state;
  }

  join({ roomId, participantId, nickname, password = null, inviteToken = null, recoveryCapsule = null, connection }) {
    if (!this.#rooms.has(roomId) && recoveryCapsule) this.recoverFromCapsule({ roomId, capsule: recoveryCapsule });
    const room = this.#requireRoom(roomId);
    const own = Object.values(room.state.participants).find((p) => p.installationId === connection.installationId);
    if (own && own.presence === 'RECONNECTING') {
      // The same installation is re-entering while its previous membership is still inside the
      // reconnect window (device slept, app restarted, network blipped). Take the slot over
      // instead of refusing: otherwise a longer window would lock the user out of their own room.
      const takeover = handleRoomCommand(room.state, {
        type: 'reconnect', participantId: own.id, newSessionId: connection.sessionId, atMs: this.now(),
      });
      room.state = takeover.state;
      room.connections.set(own.id, connection);
      this.#bindConnection(connection, roomId, own.id);
      this.#clearReconnectTimer(roomId, own.id);
      this.#notify(roomId, takeover.events, room.state);
      return { status: 'JOINED', state: room.state, participantId: own.id };
    }
    if (Object.values(room.state.participants).some((p) => p.installationId === connection.installationId)) {
      throw new RoomRuleViolation('INSTALLATION_ALREADY_JOINED', 'Installation already has a participant in this room');
    }
    for (const pending of room.admission.pending.values()) {
      if (pending.installationId === connection.installationId) {
        throw new RoomRuleViolation('ADMISSION_ALREADY_PENDING', 'Join request is already pending');
      }
    }
    const candidate = {
      requestId: crypto.randomUUID(),
      participantId,
      installationId: connection.installationId,
      sessionId: connection.sessionId,
      nickname,
      requestedAtMs: this.now(),
      connection,
    };
    const disposition = evaluateAdmission({ state: room.state, admission: room.admission, candidate, password, inviteToken });
    if (disposition === 'PENDING') {
      room.admission.pending.set(candidate.requestId, candidate);
      return { status: 'PENDING', request: publicAdmissionRequest(candidate), state: room.state };
    }
    return { status: 'JOINED', ...this.#commitJoin(roomId, room, candidate) };
  }

  decideAdmission({ roomId, requestId, approve, connection }) {
    const room = this.#requireRoom(roomId);
    this.#requireAdminConnection(room, connection);
    const request = room.admission.pending.get(requestId);
    if (!request) throw new RoomRuleViolation('ADMISSION_NOT_FOUND', 'Join request not found');
    room.admission.pending.delete(requestId);
    if (!approve) {
      return { status: 'REJECTED', request: publicAdmissionRequest(request), applicantConnection: request.connection, state: room.state };
    }
    if (!request.connection?.authenticated) {
      throw new RoomRuleViolation('APPLICANT_DISCONNECTED', 'Applicant is no longer connected');
    }
    const result = this.#commitJoin(roomId, room, request);
    return { status: 'APPROVED', request: publicAdmissionRequest(request), applicantConnection: request.connection, ...result };
  }

  pendingAdmissions({ roomId, connection }) {
    const room = this.#requireRoom(roomId);
    this.#requireAdminConnection(room, connection);
    return [...room.admission.pending.values()].map(publicAdmissionRequest);
  }

  createInvite({ roomId, connection }) {
    const room = this.#requireRoom(roomId);
    this.#requireAdminConnection(room, connection);
    const token = createInviteToken();
    room.admission.inviteTokenHashes.add(hashInviteToken(token));
    return token;
  }

  setPassword({ roomId, password, connection }) {
    const room = this.#requireRoom(roomId);
    const participantId = connection.rooms?.get(roomId);
    if (!participantId || !room.state.participants[participantId]) {
      throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not a participant of this room');
    }
    const required = typeof password === 'string' && password.length > 0;
    const nextVerifier = required ? createPasswordVerifier(password) : null;
    const result = handleRoomCommand(room.state, {
      type: 'set_password_required', actorInstallationId: connection.installationId, required,
    });
    room.state = result.state;
    room.admission.passwordVerifier = nextVerifier;
    this.#afterMutation(roomId, result);
    return result;
  }

  resume({ roomId, participantId, recoveryCapsule = null, connection }) {
    if (!this.#rooms.has(roomId) && recoveryCapsule) this.recoverFromCapsule({ roomId, capsule: recoveryCapsule });
    const room = this.#requireRoom(roomId);
    const participant = room.state.participants[participantId];
    if (!participant) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Participant not found');
    if (participant.installationId !== connection.installationId) {
      throw new RoomRuleViolation('IDENTITY_MISMATCH', 'Participant belongs to another installation');
    }
    const result = handleRoomCommand(room.state, {
      type: 'reconnect', participantId, newSessionId: connection.sessionId, atMs: this.now(),
    });
    room.state = result.state;
    room.connections.set(participantId, connection);
    this.#bindConnection(connection, roomId, participantId);
    this.#clearReconnectTimer(roomId, participantId);
    this.#notify(roomId, result.events, room.state);
    return result;
  }

  leave({ roomId, participantId, connection }) {
    const room = this.#requireRoom(roomId);
    this.#requireBoundParticipant(connection, roomId, participantId);
    const result = handleRoomCommand(room.state, { type: 'leave', participantId, atMs: this.now() });
    room.state = result.state;
    room.connections.delete(participantId);
    connection.rooms?.delete(roomId);
    this.#clearReconnectTimer(roomId, participantId);
    this.#afterMutation(roomId, result);
    return result;
  }

  command({ roomId, command, connection, expectedRevision = null }) {
    const room = this.#requireRoom(roomId);
    const participantId = connection.rooms?.get(roomId);
    if (!participantId || !room.state.participants[participantId]) {
      throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not a participant of this room');
    }
    if (expectedRevision != null && expectedRevision !== room.state.revision) {
      throw new RoomRuleViolation('REVISION_CONFLICT', `Expected revision ${expectedRevision}, current ${room.state.revision}`);
    }
    const normalized = normalizeClientCommand(command, connection.installationId, this.now());
    const result = handleRoomCommand(room.state, normalized);
    room.state = result.state;
    if (normalized.type === 'kick' || normalized.type === 'ban') {
      const targetId = normalized.targetParticipantId;
      const targetConnection = room.connections.get(targetId);
      if (targetConnection) {
        targetConnection.rooms?.delete(roomId);
        room.connections.delete(targetId);
      }
      this.#clearReconnectTimer(roomId, targetId);
    }
    this.#afterMutation(roomId, result);
    return result;
  }

  connectionClosed(connection) {
    for (const room of this.#rooms.values()) {
      for (const [requestId, request] of room.admission.pending.entries()) {
        if (request.connection === connection) room.admission.pending.delete(requestId);
      }
    }
    const memberships = [...(connection.rooms?.entries() ?? [])];
    connection.rooms?.clear();
    for (const [roomId, participantId] of memberships) {
      const room = this.#rooms.get(roomId);
      if (!room || !room.state.participants[participantId]) continue;
      if (room.connections.get(participantId) !== connection) continue;
      room.connections.delete(participantId);
      const participant = room.state.participants[participantId];
      if (participant.presence === 'RECONNECTING') continue;
      const result = handleRoomCommand(room.state, { type: 'connection_lost', participantId, atMs: this.now() });
      room.state = result.state;
      this.#notify(roomId, result.events, room.state);
      this.#scheduleReconnectExpiry(roomId, participantId);
    }
  }

  snapshotFor(roomId) { return structuredClone(this.#requireRoom(roomId).state); }
  connectionsFor(roomId) { return [...this.#requireRoom(roomId).connections.values()]; }
  connectionForParticipant(roomId, participantId) { return this.#requireRoom(roomId).connections.get(participantId) ?? null; }
  adminConnectionsFor(roomId) {
    const room = this.#requireRoom(roomId);
    return [...room.connections.entries()]
      .filter(([participantId]) => {
        const p = room.state.participants[participantId];
        return p && (p.installationId === room.state.primaryOwnerInstallationId || p.installationId === room.state.temporaryOwnerInstallationId);
      })
      .map(([, connection]) => connection);
  }

  #commitJoin(roomId, room, candidate) {
    const result = handleRoomCommand(room.state, {
      type: 'join', participantId: candidate.participantId, installationId: candidate.installationId,
      sessionId: candidate.sessionId, nickname: candidate.nickname, atMs: this.now(),
    });
    room.state = result.state;
    room.connections.set(candidate.participantId, candidate.connection);
    this.#bindConnection(candidate.connection, roomId, candidate.participantId);
    this.#clearDestroyTimer(roomId);
    this.#notify(roomId, result.events, room.state);
    return result;
  }

  #afterMutation(roomId, result) {
    this.#notify(roomId, result.events, result.state);
    if (result.state.lifecycle === 'EMPTY_GRACE_PERIOD') this.#scheduleDestroy(roomId, result.state.emptySinceMs);
    if (result.state.lifecycle === 'DESTROYED') this.#deleteRoom(roomId);
  }

  #notify(roomId, events, state) { this.onMutation({ roomId, events, state }); }

  #bindConnection(connection, roomId, participantId) {
    connection.rooms ??= new Map();
    connection.rooms.set(roomId, participantId);
  }

  #requireRoom(roomId) {
    const room = this.#rooms.get(roomId);
    if (!room) throw new RoomRuleViolation('ROOM_NOT_FOUND', 'Room not found');
    return room;
  }

  #requireBoundParticipant(connection, roomId, participantId) {
    if (connection.rooms?.get(roomId) !== participantId) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not bound to participant');
  }

  #requireAdminConnection(room, connection) {
    const participantId = connection.rooms?.get(room.state.id);
    const participant = participantId ? room.state.participants[participantId] : null;
    if (!participant) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    const installationId = participant.installationId;
    if (installationId !== room.state.primaryOwnerInstallationId && installationId !== room.state.temporaryOwnerInstallationId) {
      throw new RoomRuleViolation('ADMIN_REQUIRED', 'Administrative permission required');
    }
  }

  #scheduleReconnectExpiry(roomId, participantId) {
    this.#clearReconnectTimer(roomId, participantId);
    const key = `${roomId}\u0000${participantId}`;
    const timer = setTimeout(() => {
      this.#reconnectTimers.delete(key);
      const room = this.#rooms.get(roomId);
      const participant = room?.state.participants[participantId];
      if (!room || !participant || participant.presence !== 'RECONNECTING') return;
      try {
        const result = handleRoomCommand(room.state, { type: 'reconnect_expired', participantId, atMs: this.now() });
        room.state = result.state;
        this.#afterMutation(roomId, result);
      } catch {}
    }, RECONNECT_TIMEOUT_MS);
    timer.unref?.();
    this.#reconnectTimers.set(key, timer);
  }

  #clearReconnectTimer(roomId, participantId) {
    const key = `${roomId}\u0000${participantId}`;
    const timer = this.#reconnectTimers.get(key);
    if (timer) clearTimeout(timer);
    this.#reconnectTimers.delete(key);
  }

  #scheduleDestroy(roomId, emptySinceMs) {
    this.#clearDestroyTimer(roomId);
    const delay = Math.max(0, emptySinceMs + ROOM_GRACE_PERIOD_MS - this.now());
    const timer = setTimeout(() => {
      this.#destroyTimers.delete(roomId);
      const room = this.#rooms.get(roomId);
      if (!room || room.state.lifecycle !== 'EMPTY_GRACE_PERIOD') return;
      const result = handleRoomCommand(room.state, { type: 'tick', atMs: this.now() });
      room.state = result.state;
      this.#afterMutation(roomId, result);
    }, delay);
    timer.unref?.();
    this.#destroyTimers.set(roomId, timer);
  }

  #clearDestroyTimer(roomId) {
    const timer = this.#destroyTimers.get(roomId);
    if (timer) clearTimeout(timer);
    this.#destroyTimers.delete(roomId);
  }

  #deleteRoom(roomId) {
    this.#clearDestroyTimer(roomId);
    for (const key of [...this.#reconnectTimers.keys()]) {
      if (key.startsWith(`${roomId}\u0000`)) {
        clearTimeout(this.#reconnectTimers.get(key));
        this.#reconnectTimers.delete(key);
      }
    }
    this.#rooms.delete(roomId);
  }
}

function publicAdmissionRequest(request) {
  return {
    requestId: request.requestId,
    participantId: request.participantId,
    installationId: request.installationId,
    nickname: request.nickname,
    requestedAtMs: request.requestedAtMs,
  };
}

function normalizeClientCommand(command, actorInstallationId, atMs) {
  if (!command || typeof command !== 'object' || typeof command.type !== 'string') {
    throw new RoomRuleViolation('BAD_COMMAND', 'Invalid room command');
  }
  switch (command.type) {
    case 'kick': return { type: 'kick', actorInstallationId, targetParticipantId: requireString(command.targetParticipantId), atMs };
    case 'ban': return { type: 'ban', actorInstallationId, targetParticipantId: requireString(command.targetParticipantId), atMs };
    case 'unban': return { type: 'unban', actorInstallationId, targetInstallationId: requireString(command.targetInstallationId) };
    case 'transfer_ownership': return { type: 'transfer_ownership', actorInstallationId, targetParticipantId: requireString(command.targetParticipantId) };
    case 'set_room_name': return { type: 'set_room_name', actorInstallationId, name: requireString(command.name, 120) };
    case 'set_visibility': return { type: 'set_visibility', actorInstallationId, visibility: requireString(command.visibility) };
    case 'set_access_mode': return { type: 'set_access_mode', actorInstallationId, accessMode: requireString(command.accessMode) };
    case 'set_manual_approval': return { type: 'set_manual_approval', actorInstallationId, required: Boolean(command.required) };
    case 'set_default_permission': return { type: 'set_default_permission', actorInstallationId, permission: requireString(command.permission), allowed: Boolean(command.allowed) };
    case 'set_individual_permission': return {
      type: 'set_individual_permission', actorInstallationId, targetInstallationId: requireString(command.targetInstallationId),
      permission: requireString(command.permission), allowed: Boolean(command.allowed),
    };
    // §123: the actor comes from the connection (never from the payload), like every command.
    case 'share_screen': return {
      type: 'share_screen',
      actorInstallationId,
      screenShareId: requireString(command.screenShareId),
      sourceType: requireString(command.sourceType),
      sourceId: typeof command.sourceId === 'string' ? requireString(command.sourceId) : null,
      atMs,
    };
    case 'stop_share_screen': return { type: 'stop_share_screen', actorInstallationId, atMs };
    // §66: audio screen share — same shape as screen share, no source type: which sources
    // are live (microphone / system / application) is the owner's local concern.
    case 'share_audio': return {
      type: 'share_audio',
      actorInstallationId,
      audioShareId: requireString(command.audioShareId),
      atMs,
    };
    case 'stop_share_audio': return { type: 'stop_share_audio', actorInstallationId, atMs };
    // §124 multi-view: the wire carries the source description only — the engine mints the
    // sourceId (like `playback_start`) and runs the full validation in decide, so both
    // engines reject the same inputs with the same codes.
    case 'playback_stream_start': return {
      type: 'playback_stream_start',
      actorInstallationId,
      url: typeof command.url === 'string' ? command.url : requireString(command.url),
      title: typeof command.title === 'string' ? command.title : null,
      render: command.render ?? null,
      localFile: command.localFile ?? null,
      positionMs: command.positionMs ?? null,
      atMs,
    };
    case 'playback_stream_stop': return {
      type: 'playback_stream_stop',
      actorInstallationId,
      sourceId: requireString(command.sourceId),
      atMs,
    };
    default: throw new RoomRuleViolation('UNSUPPORTED_ROOM_COMMAND', `Unsupported room command: ${command.type}`);
  }
}

function requireString(value, max = 128) {
  if (typeof value !== 'string' || value.length < 1 || value.length > max) throw new RoomRuleViolation('BAD_COMMAND', 'Invalid command field');
  return value;
}
