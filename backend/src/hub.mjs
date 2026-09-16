import { envelope, PROTOCOL, validateEnvelope } from './protocol.mjs';
import { RoomRegistry } from './room-registry.mjs';
import { RoomRuleViolation } from './room-engine.mjs';
import { AUTH_CHALLENGE_TTL_MS, createAuthChallenge, validateHelloIdentity, verifyAuthProof } from './auth.mjs';

export class ConnectionHub {
  #connections = new Set();
  #rooms;

  constructor({ now = () => Date.now() } = {}) {
    this.#rooms = new RoomRegistry({
      now,
      onMutation: (mutation) => this.#broadcastRoomMutation(mutation),
    });
  }

  attach(peer) {
    const connection = {
      peer,
      authenticated: false,
      pendingAuth: null,
      installationId: null,
      sessionId: null,
      lastSeenAtMs: Date.now(),
      rooms: new Map(),
    };
    this.#connections.add(connection);

    peer.on('text', (raw) => this.#onText(connection, raw));
    peer.on('pong', () => { connection.lastSeenAtMs = Date.now(); });
    peer.on('close', () => this.#detach(connection));
    peer.on('error', () => this.#detach(connection));
    return connection;
  }

  get connectionCount() { return this.#connections.size; }
  get roomCount() { return this.#rooms.roomCount(); }

  heartbeat(nowMs = Date.now()) {
    for (const connection of this.#connections) {
      if (nowMs - connection.lastSeenAtMs > 45_000) connection.peer.close(1001, 'heartbeat timeout');
      else connection.peer.ping();
    }
  }

  #detach(connection) {
    if (!this.#connections.delete(connection)) return;
    this.#rooms.connectionClosed(connection);
  }

  #onText(connection, raw) {
    connection.lastSeenAtMs = Date.now();
    let message;
    try { message = JSON.parse(raw); }
    catch {
      connection.peer.sendJson(envelope('error', { code: 'BAD_JSON', message: 'Invalid JSON' }));
      return;
    }

    const envelopeError = validateEnvelope(message);
    if (envelopeError) {
      connection.peer.sendJson(envelope('error', { code: 'PROTOCOL_ERROR', message: envelopeError }, message?.messageId));
      if (envelopeError.includes('incompatible protocol')) connection.peer.close(1002, 'incompatible protocol');
      return;
    }

    if (!connection.authenticated) return this.#authenticate(connection, message);

    try {
      switch (message.type) {
        case 'ping':
          connection.peer.sendJson(envelope('pong', { serverTimeMs: Date.now() }, message.messageId));
          break;
        case 'room_create': this.#createRoom(connection, message); break;
        case 'room_join': this.#joinRoom(connection, message); break;
        case 'room_resume': this.#resumeRoom(connection, message); break;
        case 'room_leave': this.#leaveRoom(connection, message); break;
        case 'room_command': this.#roomCommand(connection, message); break;
        case 'room_snapshot_request': this.#snapshot(connection, message); break;
        default:
          connection.peer.sendJson(envelope('error', {
            code: 'UNSUPPORTED_MESSAGE', message: `Unsupported message type: ${message.type}`,
          }, message.messageId));
      }
    } catch (error) {
      this.#sendOperationError(connection, message, error);
    }
  }

  #authenticate(connection, message) {
    if (!connection.pendingAuth) {
      if (message.type !== 'hello') {
        connection.peer.sendJson(envelope('error', { code: 'HELLO_REQUIRED', message: 'hello must be first' }, message.messageId));
        return;
      }
      const payload = message.payload ?? {};
      const checked = validateHelloIdentity(payload);
      if (!checked.ok) {
        connection.peer.sendJson(envelope('error', { code: checked.code, message: checked.message }, message.messageId));
        return;
      }
      const challenge = createAuthChallenge();
      connection.pendingAuth = {
        installationId: payload.installationId,
        sessionId: payload.sessionId,
        publicKeyObject: checked.publicKeyObject,
        nonce: challenge.nonce,
        createdAtMs: challenge.createdAtMs,
      };
      connection.peer.sendJson(envelope('hello_challenge', {
        nonce: challenge.nonce,
        authScheme: 'pupu-watch-auth-v1',
      }, message.messageId));
      return;
    }

    if (message.type !== 'hello_proof') {
      connection.peer.sendJson(envelope('error', { code: 'AUTH_PROOF_REQUIRED', message: 'hello_proof required' }, message.messageId));
      return;
    }
    const pending = connection.pendingAuth;
    if (Date.now() - pending.createdAtMs > AUTH_CHALLENGE_TTL_MS) {
      connection.pendingAuth = null;
      connection.peer.sendJson(envelope('error', { code: 'AUTH_CHALLENGE_EXPIRED', message: 'authentication challenge expired' }, message.messageId));
      return;
    }
    const valid = verifyAuthProof({
      publicKeyObject: pending.publicKeyObject,
      nonce: pending.nonce,
      installationId: pending.installationId,
      sessionId: pending.sessionId,
      signature: message.payload?.signature,
    });
    if (!valid) {
      connection.pendingAuth = null;
      connection.peer.sendJson(envelope('error', { code: 'AUTH_FAILED', message: 'invalid authentication proof' }, message.messageId));
      return;
    }
    connection.authenticated = true;
    connection.installationId = pending.installationId;
    connection.sessionId = pending.sessionId;
    connection.pendingAuth = null;
    connection.peer.sendJson(envelope('hello_ack', {
      protocol: PROTOCOL,
      serverTimeMs: Date.now(),
      features: ['room-core-v1', 'reconnect-v1', 'room-replication-v1', 'installation-proof-v1'],
    }, message.messageId));
  }

  #createRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    requireNickname(payload.nickname);
    const state = this.#rooms.create({
      roomId: payload.roomId,
      owner: participantFromConnection(connection, payload.participantId, payload.nickname),
      connection,
    });
    connection.peer.sendJson(envelope('room_created', { roomId: state.id, revision: state.revision }, message.messageId));
    connection.peer.sendJson(envelope('room_snapshot', { room: state }));
  }

  #joinRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    requireNickname(payload.nickname);
    const result = this.#rooms.join({
      roomId: payload.roomId, participantId: payload.participantId, nickname: payload.nickname, connection,
    });
    connection.peer.sendJson(envelope('room_joined', { roomId: payload.roomId, revision: result.state.revision }, message.messageId));
  }

  #resumeRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    const result = this.#rooms.resume({ roomId: payload.roomId, participantId: payload.participantId, connection });
    connection.peer.sendJson(envelope('room_resumed', { roomId: payload.roomId, revision: result.state.revision }, message.messageId));
  }

  #leaveRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    const result = this.#rooms.leave({ roomId: payload.roomId, participantId: payload.participantId, connection });
    connection.peer.sendJson(envelope('room_left', { roomId: payload.roomId, revision: result.state.revision }, message.messageId));
  }

  #roomCommand(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    const command = payload.command;
    const targetParticipantId = command?.targetParticipantId;
    const removedConnection = (command?.type === 'kick' || command?.type === 'ban') && typeof targetParticipantId === 'string'
      ? this.#rooms.connectionForParticipant(payload.roomId, targetParticipantId)
      : null;
    const result = this.#rooms.command({
      roomId: payload.roomId,
      command,
      connection,
      expectedRevision: Number.isInteger(payload.expectedRevision) ? payload.expectedRevision : null,
    });
    connection.peer.sendJson(envelope('room_command_ack', {
      roomId: payload.roomId, revision: result.state.revision,
    }, message.messageId));
    if (removedConnection && removedConnection !== connection) {
      removedConnection.peer.sendJson(envelope('room_removed', {
        roomId: payload.roomId,
        reason: command.type === 'ban' ? 'BANNED' : 'KICKED',
      }));
    }
  }

  #snapshot(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    if (!connection.rooms.has(payload.roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    connection.peer.sendJson(envelope('room_snapshot', { room: this.#rooms.snapshotFor(payload.roomId) }, message.messageId));
  }

  #broadcastRoomMutation({ roomId, events, state }) {
    let connections;
    try { connections = this.#rooms.connectionsFor(roomId); }
    catch { return; }
    for (const connection of connections) {
      connection.peer.sendJson(envelope('room_events', {
        roomId,
        revision: state.revision,
        events,
      }));
      // Stage 0 safety net: authoritative snapshot follows every mutation.
      // Later this can be reduced to periodic snapshots once event conformance is mature.
      connection.peer.sendJson(envelope('room_snapshot', { room: state }));
    }
  }

  #sendOperationError(connection, request, error) {
    const known = error instanceof RoomRuleViolation;
    connection.peer.sendJson(envelope('error', {
      code: known ? error.code : 'INTERNAL_ERROR',
      message: known ? error.message : 'Internal server error',
      requestType: request.type,
    }, request.messageId));
  }
}

function participantFromConnection(connection, id, nickname) {
  return {
    id,
    installationId: connection.installationId,
    sessionId: connection.sessionId,
    nickname,
    joinedAtMs: Date.now(),
    presence: 'CONNECTED',
  };
}

function isId(value) { return typeof value === 'string' && value.length >= 3 && value.length <= 128; }
function requireId(value, field) { if (!isId(value)) throw new RoomRuleViolation('BAD_REQUEST', `Invalid ${field}`); }
function requireNickname(value) { if (typeof value !== 'string' || value.trim().length < 1 || value.length > 80) throw new RoomRuleViolation('BAD_REQUEST', 'Invalid nickname'); }
