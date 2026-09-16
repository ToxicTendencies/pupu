import { createRoomState, handleRoomCommand, RoomRuleViolation } from './room-engine.mjs';

const RECONNECT_TIMEOUT_MS = 20_000;
const ROOM_GRACE_PERIOD_MS = 10 * 60 * 1000;

export class RoomRegistry {
  #rooms = new Map();
  #reconnectTimers = new Map();
  #destroyTimers = new Map();

  constructor({ now = () => Date.now(), onMutation = () => {} } = {}) {
    this.now = now;
    this.onMutation = onMutation;
  }

  get(roomId) { return this.#rooms.get(roomId)?.state ?? null; }
  has(roomId) { return this.#rooms.has(roomId); }
  roomCount() { return this.#rooms.size; }

  create({ roomId, owner, connection }) {
    if (this.#rooms.has(roomId)) throw new RoomRuleViolation('ROOM_EXISTS', 'Room already exists');
    const atMs = this.now();
    const normalizedOwner = { ...owner, joinedAtMs: atMs, presence: 'CONNECTED' };
    const state = createRoomState({ roomId, owner: normalizedOwner, atMs });
    this.#rooms.set(roomId, { state, connections: new Map([[normalizedOwner.id, connection]]) });
    this.#bindConnection(connection, roomId, normalizedOwner.id);
    return state;
  }

  join({ roomId, participantId, nickname, connection }) {
    const room = this.#requireRoom(roomId);
    const result = handleRoomCommand(room.state, {
      type: 'join', participantId, installationId: connection.installationId, sessionId: connection.sessionId,
      nickname, atMs: this.now(),
    });
    room.state = result.state;
    room.connections.set(participantId, connection);
    this.#bindConnection(connection, roomId, participantId);
    this.#clearDestroyTimer(roomId);
    this.#notify(roomId, result.events, room.state);
    return result;
  }

  resume({ roomId, participantId, connection }) {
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

function normalizeClientCommand(command, actorInstallationId, atMs) {
  if (!command || typeof command !== 'object' || typeof command.type !== 'string') {
    throw new RoomRuleViolation('BAD_COMMAND', 'Invalid room command');
  }
  switch (command.type) {
    case 'kick': return { type: 'kick', actorInstallationId, targetParticipantId: requireString(command.targetParticipantId), atMs };
    case 'ban': return { type: 'ban', actorInstallationId, targetParticipantId: requireString(command.targetParticipantId), atMs };
    case 'unban': return { type: 'unban', actorInstallationId, targetInstallationId: requireString(command.targetInstallationId) };
    case 'transfer_ownership': return { type: 'transfer_ownership', actorInstallationId, targetParticipantId: requireString(command.targetParticipantId) };
    case 'set_default_permission': return { type: 'set_default_permission', actorInstallationId, permission: requireString(command.permission), allowed: Boolean(command.allowed) };
    case 'set_individual_permission': return {
      type: 'set_individual_permission', actorInstallationId, targetInstallationId: requireString(command.targetInstallationId),
      permission: requireString(command.permission), allowed: Boolean(command.allowed),
    };
    default: throw new RoomRuleViolation('UNSUPPORTED_ROOM_COMMAND', `Unsupported room command: ${command.type}`);
  }
}

function requireString(value) {
  if (typeof value !== 'string' || value.length < 1 || value.length > 128) throw new RoomRuleViolation('BAD_COMMAND', 'Invalid command field');
  return value;
}
