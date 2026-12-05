import { envelope, PROTOCOL, validateEnvelope } from './protocol.mjs';
import { RoomRegistry } from './room-registry.mjs';
import { normalizeRoomSettings, RoomRuleViolation } from './room-engine.mjs';
import { AUTH_CHALLENGE_TTL_MS, createAuthChallenge, validateHelloIdentity, verifyAuthProof } from './auth.mjs';
import { ChatStore, ChatValidationError, requireChatPermission } from './chat.mjs';
import { PlaybackRoom, PlaybackValidationError } from './playback.mjs';

export class ConnectionHub {
  #connections = new Set();
  #rooms;
  #chat;
  #playback;

  constructor({ now = () => Date.now(), recoveryCodec = null } = {}) {
    this.#chat = new ChatStore();
    this.#playback = new Map();
    this.#rooms = new RoomRegistry({
      now,
      recoveryCodec,
      onMutation: (mutation) => this.#broadcastRoomMutation(mutation),
    });
  }

  #playbackFor(roomId) {
    let room = this.#playback.get(roomId);
    if (!room) {
      room = new PlaybackRoom();
      this.#playback.set(roomId, room);
    }
    return room;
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
      if (nowMs - connection.lastSeenAtMs > 45_000) {
        connection.peer.close(1001, 'heartbeat timeout');
        continue;
      }
      for (const roomId of connection.rooms.keys()) {
        const recoveryCapsule = this.#recoveryCapsule(roomId);
        if (recoveryCapsule) connection.peer.sendJson(envelope('room_recovery_capsule', { roomId, recoveryCapsule }));
      }
      connection.peer.ping();
    }
  }

  #detach(connection) {
    if (!this.#connections.delete(connection)) return;
    const roomIds = [...connection.rooms.keys()];
    this.#rooms.connectionClosed(connection);
    if (connection.installationId) {
      for (const roomId of roomIds) {
        const playback = this.#playback.get(roomId);
        if (!playback) continue;
        const before = JSON.stringify(playback.snapshot().source);
        playback.ownerLeft(connection.installationId);
        if (JSON.stringify(playback.snapshot().source) !== before) this.#broadcastPlaybackState(roomId);
      }
    }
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
        case 'room_admission_decision': this.#admissionDecision(connection, message); break;
        case 'room_pending_requests': this.#pendingRequests(connection, message); break;
        case 'room_invite_create': this.#createInvite(connection, message); break;
        case 'room_password_set': this.#setPassword(connection, message); break;
        case 'room_resume': this.#resumeRoom(connection, message); break;
        case 'room_leave': this.#leaveRoom(connection, message); break;
        case 'room_command': this.#roomCommand(connection, message); break;
        case 'room_snapshot_request': this.#snapshot(connection, message); break;
        case 'chat_send': this.#chatSend(connection, message); break;
        // §126 (разрез 1): ephemeral reactions — validated, echoed, never stored.
        case 'reaction': this.#reactionSend(connection, message); break;
        case 'chat_history_request': this.#chatHistoryRequest(connection, message); break;
        case 'playback_start': this.#playbackStart(connection, message); break;
        case 'playback_stop': this.#playbackStop(connection, message); break;
        case 'playback_command': this.#playbackCommand(connection, message); break;
        case 'playback_claim': this.#playbackClaim(connection, message); break;
        case 'playback_transfer': this.#playbackTransfer(connection, message); break;
        case 'playback_queue_add': this.#playbackQueueAdd(connection, message); break;
        case 'playback_queue_remove': this.#playbackQueueRemove(connection, message); break;
        case 'playback_queue_move': this.#playbackQueueMove(connection, message); break;
        case 'playback_queue_next': this.#playbackQueueNext(connection, message); break;
        case 'playback_suggest': this.#playbackSuggest(connection, message); break;
        case 'playback_suggestion_action': this.#playbackSuggestionAction(connection, message); break;
        case 'playback_request': this.#playbackRequest(connection, message); break;
        case 'p2p_want':
        case 'p2p_offer':
        case 'p2p_answer':
        case 'p2p_candidate':
        case 'p2p_closed':
          this.#p2pRelay(connection, message); break;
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
      features: [
        'room-core-v1', 'reconnect-v1', 'room-replication-v1', 'installation-proof-v1',
        'room-privacy-v1', 'room-admission-v1', 'room-invite-v1', 'room-template-permissions-v1',
        'client-carried-room-recovery-v1', 'chat-v1', 'playback-v1', 'screen-share-v1', 'local-file-v1', 'p2p-v1', 'web-source-v1',
        'multi-view-v1',
      ],
    }, message.messageId));
  }

  #createRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    requireNickname(payload.nickname);
    const settings = normalizeRoomSettings(payload.settings ?? {});
    if (settings.passwordRequired && (typeof payload.password !== 'string' || payload.password.length === 0)) {
      throw new RoomRuleViolation('PASSWORD_REQUIRED', 'Password must be supplied when room password protection is enabled');
    }
    const state = this.#rooms.create({
      roomId: payload.roomId,
      owner: participantFromConnection(connection, payload.participantId, payload.nickname),
      connection,
      settings,
      password: payload.password ?? null,
      permissions: payload.permissions ?? null,
    });
    connection.peer.sendJson(envelope('room_created', { roomId: state.id, revision: state.revision }, message.messageId));
    connection.peer.sendJson(envelope('room_snapshot', this.#snapshotPayload(state.id, state)));
    this.#sendChatHistory(connection, state.id);
    this.#sendPlaybackState(connection, state.id);
    this.#appendAndBroadcastSystemMessage(state.id, `${payload.nickname} создал(а) комнату`);
  }

  #joinRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    requireNickname(payload.nickname);
    const result = this.#rooms.join({
      roomId: payload.roomId,
      participantId: payload.participantId,
      nickname: payload.nickname,
      password: typeof payload.password === 'string' ? payload.password : null,
      inviteToken: typeof payload.inviteToken === 'string' ? payload.inviteToken : null,
      recoveryCapsule: typeof payload.recoveryCapsule === 'string' ? payload.recoveryCapsule : null,
      connection,
    });
    if (result.status === 'PENDING') {
      connection.peer.sendJson(envelope('room_join_pending', {
        roomId: payload.roomId,
        requestId: result.request.requestId,
      }, message.messageId));
      for (const admin of this.#rooms.adminConnectionsFor(payload.roomId)) {
        admin.peer.sendJson(envelope('room_join_request', { roomId: payload.roomId, request: result.request }));
      }
      return;
    }
    connection.peer.sendJson(envelope('room_joined', { roomId: payload.roomId, revision: result.state.revision }, message.messageId));
    connection.peer.sendJson(envelope('room_snapshot', this.#snapshotPayload(payload.roomId, result.state)));
    this.#sendChatHistory(connection, payload.roomId);
    this.#sendPlaybackState(connection, payload.roomId);
    this.#playbackFor(payload.roomId).ownerReturned(connection.installationId);
    this.#broadcastPlaybackState(payload.roomId);
    this.#appendAndBroadcastSystemMessage(payload.roomId, `${payload.nickname} вошёл(ла) в комнату`);
  }

  #admissionDecision(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.requestId, 'requestId');
    if (typeof payload.approve !== 'boolean') throw new RoomRuleViolation('BAD_REQUEST', 'approve must be boolean');
    const result = this.#rooms.decideAdmission({
      roomId: payload.roomId,
      requestId: payload.requestId,
      approve: payload.approve,
      connection,
    });
    connection.peer.sendJson(envelope('room_admission_decision_ack', {
      roomId: payload.roomId,
      requestId: payload.requestId,
      approved: result.status === 'APPROVED',
      revision: result.state.revision,
    }, message.messageId));
    if (result.status === 'APPROVED') {
      result.applicantConnection.peer.sendJson(envelope('room_joined', {
        roomId: payload.roomId,
        revision: result.state.revision,
        requestId: payload.requestId,
      }));
      result.applicantConnection.peer.sendJson(envelope('room_snapshot', this.#snapshotPayload(payload.roomId, result.state)));
      this.#sendChatHistory(result.applicantConnection, payload.roomId);
      this.#sendPlaybackState(result.applicantConnection, payload.roomId);
      this.#playbackFor(payload.roomId).ownerReturned(result.applicantConnection.installationId);
      this.#broadcastPlaybackState(payload.roomId);
      this.#appendAndBroadcastSystemMessage(payload.roomId, `${result.request.nickname} вошёл(ла) в комнату`);
    } else {
      result.applicantConnection.peer.sendJson(envelope('room_join_rejected', {
        roomId: payload.roomId,
        requestId: payload.requestId,
        reason: 'REJECTED_BY_OWNER',
      }));
    }
  }

  #pendingRequests(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    const requests = this.#rooms.pendingAdmissions({ roomId: payload.roomId, connection });
    connection.peer.sendJson(envelope('room_pending_requests', { roomId: payload.roomId, requests }, message.messageId));
  }

  #createInvite(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    const token = this.#rooms.createInvite({ roomId: payload.roomId, connection });
    const recoveryCapsule = this.#recoveryCapsule(payload.roomId);
    connection.peer.sendJson(envelope('room_invite_created', {
      roomId: payload.roomId,
      inviteToken: token,
      recoveryCapsule,
    }, message.messageId));
    this.#broadcastRecoveryCapsule(payload.roomId, recoveryCapsule);
  }

  #setPassword(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    if (payload.password != null && typeof payload.password !== 'string') {
      throw new RoomRuleViolation('BAD_REQUEST', 'password must be string or null');
    }
    const result = this.#rooms.setPassword({ roomId: payload.roomId, password: payload.password ?? null, connection });
    connection.peer.sendJson(envelope('room_password_set_ack', {
      roomId: payload.roomId,
      passwordRequired: result.state.settings.passwordRequired,
      revision: result.state.revision,
    }, message.messageId));
  }

  #resumeRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    const result = this.#rooms.resume({
      roomId: payload.roomId, participantId: payload.participantId,
      recoveryCapsule: typeof payload.recoveryCapsule === 'string' ? payload.recoveryCapsule : null,
      connection,
    });
    connection.peer.sendJson(envelope('room_resumed', { roomId: payload.roomId, revision: result.state.revision }, message.messageId));
    this.#sendChatHistory(connection, payload.roomId);
    this.#sendPlaybackState(connection, payload.roomId);
    this.#playbackFor(payload.roomId).ownerReturned(connection.installationId);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #leaveRoom(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    requireId(payload.participantId, 'participantId');
    const nickname = this.#rooms.get(payload.roomId)?.participants?.[payload.participantId]?.nickname;
    const result = this.#rooms.leave({ roomId: payload.roomId, participantId: payload.participantId, connection });
    connection.peer.sendJson(envelope('room_left', {
      roomId: payload.roomId, revision: result.state.revision, recoveryCapsule: this.#recoveryCapsule(payload.roomId),
    }, message.messageId));
    if (connection.installationId) {
      const playback = this.#playbackFor(payload.roomId);
      const before = JSON.stringify(playback.snapshot().source);
      playback.ownerLeft(connection.installationId);
      if (JSON.stringify(playback.snapshot().source) !== before) this.#broadcastPlaybackState(payload.roomId);
    }
    if (nickname) this.#appendAndBroadcastSystemMessage(payload.roomId, `${nickname} покинул(а) комнату`);
  }

  #roomCommand(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    const command = payload.command;
    const targetParticipantId = command?.targetParticipantId;
    const removedConnection = (command?.type === 'kick' || command?.type === 'ban') && typeof targetParticipantId === 'string'
      ? this.#rooms.connectionForParticipant(payload.roomId, targetParticipantId)
      : null;
    const targetNickname = (command?.type === 'kick' || command?.type === 'ban') && typeof targetParticipantId === 'string'
      ? this.#rooms.get(payload.roomId)?.participants?.[targetParticipantId]?.nickname
      : null;
    const targetInstallationId = (command?.type === 'kick' || command?.type === 'ban') && typeof targetParticipantId === 'string'
      ? this.#rooms.get(payload.roomId)?.participants?.[targetParticipantId]?.installationId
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
    if (targetNickname) {
      const verb = command.type === 'ban' ? 'заблокирован(а)' : 'исключён(а)';
      this.#appendAndBroadcastSystemMessage(payload.roomId, `${targetNickname} ${verb}`);
    }
    if (targetInstallationId) {
      const playback = this.#playbackFor(payload.roomId);
      const before = JSON.stringify(playback.snapshot().source);
      playback.ownerLeft(targetInstallationId);
      if (JSON.stringify(playback.snapshot().source) !== before) this.#broadcastPlaybackState(payload.roomId);
    }
  }

  #chatSend(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    if (!connection.rooms.has(payload.roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    const state = this.#rooms.snapshotFor(payload.roomId);
    const kind = payload.kind === 'image' ? 'image' : 'text';
    const permission = kind === 'image' ? 'SEND_IMAGES' : 'CHAT';
    requireChatPermission(state, connection.installationId, permission);
    const nickname = state.participants[connection.rooms.get(payload.roomId)]?.nickname ?? 'Участник';
    const chatMessage = kind === 'image'
      ? this.#chat.createImage({
        roomId: payload.roomId, installationId: connection.installationId, nickname,
        imageUrl: payload.imageUrl, width: payload.width, height: payload.height,
      })
      : this.#chat.createText({
        roomId: payload.roomId, installationId: connection.installationId, nickname, text: payload.text,
      });
    this.#chat.append(payload.roomId, chatMessage);
    this.#broadcastChatMessage(payload.roomId, chatMessage);
  }

  #chatHistoryRequest(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    if (!connection.rooms.has(payload.roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    this.#sendChatHistory(connection, payload.roomId);
  }

  /**
   * §126 (разрез 1): a reaction is EPHEMERAL — validated like a chat message but never
   * appended to the history, just echoed to everyone in the room (nickname is stamped by
   * the server; the position of an emoji is chosen by each client locally). §77 «ограничить
   * частоту» starts here: one reaction per second per connection — the owner-facing knob
   * can narrow it later without touching the wire.
   */
  #reactionSend(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    if (!connection.rooms.has(payload.roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    const state = this.#rooms.snapshotFor(payload.roomId);
    requireChatPermission(state, connection.installationId, 'REACTIONS');
    const emoji = typeof payload.emoji === 'string' ? payload.emoji.trim() : '';
    if (!emoji || emoji.length > 16) {
      throw new RoomRuleViolation('REACTIONS_INVALID', 'Reaction emoji is invalid');
    }
    const now = Date.now();
    if (now - (connection.reactionAtMs ?? 0) < 1_000) {
      throw new RoomRuleViolation('REACTIONS_RATE', 'Too many reactions — one per second');
    }
    connection.reactionAtMs = now;
    const nickname = state.participants[connection.rooms.get(payload.roomId)]?.nickname ?? 'Участник';
    let connections;
    try { connections = this.#rooms.connectionsFor(payload.roomId); } catch { return; }
    for (const target of connections) {
      target.peer.sendJson(envelope('reaction', {
        roomId: payload.roomId, emoji, nickname, installationId: connection.installationId,
      }));
    }
  }

  #sendChatHistory(connection, roomId) {
    connection.peer.sendJson(envelope('chat_history', {
      roomId,
      messages: this.#chat.history(roomId),
    }));
  }

  #broadcastChatMessage(roomId, chatMessage) {
    let connections;
    try { connections = this.#rooms.connectionsFor(roomId); }
    catch { return; }
    for (const connection of connections) {
      connection.peer.sendJson(envelope('chat_message', { roomId, message: chatMessage }));
    }
  }

  #appendAndBroadcastSystemMessage(roomId, text) {
    try {
      const message = this.#chat.createSystem({ roomId, text });
      this.#chat.append(roomId, message);
      this.#broadcastChatMessage(roomId, message);
    } catch {}
  }

  #playbackContext(connection, payload) {
    requireId(payload.roomId, 'roomId');
    if (!connection.rooms.has(payload.roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    const state = this.#rooms.snapshotFor(payload.roomId);
    const participantId = connection.rooms.get(payload.roomId);
    const nickname = state.participants[participantId]?.nickname ?? 'Участник';
    return { state, nickname };
  }

  #playbackStart(connection, message) {
    const payload = message.payload ?? {};
    const { state, nickname } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).start(
      state, connection.installationId, nickname, payload.url, payload.title, undefined, payload.localFile ?? null,
      payload.render,
    );
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackStop(connection, message) {
    const payload = message.payload ?? {};
    const { state } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).stop(state, connection.installationId);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackCommand(connection, message) {
    const payload = message.payload ?? {};
    const { state } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).command(state, connection.installationId, payload.action, {
      positionMs: Number.isInteger(payload.positionMs) ? payload.positionMs : null,
      rate: typeof payload.rate === 'number' ? payload.rate : null,
    });
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackClaim(connection, message) {
    const payload = message.payload ?? {};
    const { nickname } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).claim(connection.installationId, nickname);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackTransfer(connection, message) {
    const payload = message.payload ?? {};
    const { state } = this.#playbackContext(connection, payload);
    const target = payload.targetInstallationId;
    if (typeof target !== 'string' || target.length < 1) throw new RoomRuleViolation('BAD_REQUEST', 'targetInstallationId is required');
    const foundTarget = Object.values(state.participants).find((p) => p.installationId === target);
    if (!foundTarget) throw new RoomRuleViolation('BAD_REQUEST', 'Target participant not found');
    this.#playbackFor(payload.roomId).transfer(connection.installationId, target, foundTarget.nickname);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackQueueAdd(connection, message) {
    const payload = message.payload ?? {};
    const { state } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).queueAdd(state, connection.installationId, payload.url, payload.title);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackQueueRemove(connection, message) {
    const payload = message.payload ?? {};
    this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).queueRemove(connection.installationId, payload.queueItemId);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackQueueMove(connection, message) {
    const payload = message.payload ?? {};
    this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).queueMove(connection.installationId, payload.queueItemId, payload.toIndex);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackQueueNext(connection, message) {
    const payload = message.payload ?? {};
    const { nickname } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).queueNext(connection.installationId, nickname);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackSuggest(connection, message) {
    const payload = message.payload ?? {};
    const { state, nickname } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).suggest(state, connection.installationId, nickname, payload.url, payload.title);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackSuggestionAction(connection, message) {
    const payload = message.payload ?? {};
    const { nickname } = this.#playbackContext(connection, payload);
    this.#playbackFor(payload.roomId).suggestionAction(connection.installationId, nickname, payload.suggestionId, payload.action);
    this.#broadcastPlaybackState(payload.roomId);
  }

  #playbackRequest(connection, message) {
    const payload = message.payload ?? {};
    this.#playbackContext(connection, payload);
    this.#sendPlaybackState(connection, payload.roomId);
  }

  /**
   * Relays WebRTC signalling between two room participants (master-spec §14, §121;
   * docs/ARCHITECTURE.md §11). The server only binds the peers: it addresses the SDP/ICE
   * payload to the right installation, never stores it and never sees a media byte. `p2p_want`
   * is resolved against the authoritative playback state, so a viewer cannot ask for a file
   * that is not the room's current local source.
   */
  #p2pRelay(connection, message) {
    const payload = message.payload ?? {};
    const roomId = payload.roomId;
    requireId(roomId, 'roomId');
    if (!connection.rooms.has(roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    const state = this.#rooms.snapshotFor(roomId);

    let targetInstallationId;
    if (message.type === 'p2p_want') {
      const fileId = typeof payload.fileId === 'string' ? payload.fileId.trim() : '';
      if (!fileId) throw new RoomRuleViolation('BAD_REQUEST', 'fileId is required');
      const source = this.#playbackFor(roomId).snapshot().source;
      // A local file streams under its descriptor id, a page source under its source id
      // (master-spec §122), a screen share under its screenShareId (§123), an audio share
      // under its audioShareId (§66) and a multi-view stream under its sourceId or its
      // local file's descriptor id (§124) — all are served directly by the owner, never
      // by the server.
      const playbackMatch = source !== null && (
        (source.localFile !== null && source.localFile !== undefined && source.localFile.fileId === fileId) ||
        source.id === fileId
      );
      // §124: a multi-view stream resolves by sourceId (the page channel `src:<sourceId>`
      // opens on it) or by the descriptor of the local file it plays.
      const streamEntry = Object.entries(state.playbackStreams ?? {}).find(([streamId, stream]) =>
        streamId === fileId ||
        (stream.source?.localFile != null && stream.source.localFile.fileId === fileId),
      );
      const streamMatch = streamEntry !== undefined;
      const screenShare = state.screenShare;
      const screenMatch = Boolean(screenShare?.id) && screenShare.id === fileId &&
        Boolean(screenShare.sharedByInstallationId);
      const audioShare = state.audioShare;
      const audioMatch = Boolean(audioShare?.id) && audioShare.id === fileId &&
        Boolean(audioShare.sharedByInstallationId);
      if (!playbackMatch && !streamMatch && !screenMatch && !audioMatch) {
        throw new RoomRuleViolation('SOURCE_REQUIRED', 'No such local file source in this room');
      }
      targetInstallationId = playbackMatch
        ? source.ownerInstallationId
        : (streamMatch
          ? streamEntry[1].ownerInstallationId
          : (screenMatch ? screenShare.sharedByInstallationId : audioShare.sharedByInstallationId));
    } else {
      targetInstallationId = typeof payload.toInstallationId === 'string' ? payload.toInstallationId.trim() : '';
      if (!targetInstallationId) throw new RoomRuleViolation('BAD_REQUEST', 'toInstallationId is required');
      if (targetInstallationId === connection.installationId) {
        throw new RoomRuleViolation('BAD_REQUEST', 'Cannot signal yourself');
      }
      if (!Object.values(state.participants).some((p) => p.installationId === targetInstallationId)) {
        throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Target is not a participant of this room');
      }
    }

    let connections;
    try { connections = this.#rooms.connectionsFor(roomId); } catch { return; }
    const target = connections.find((c) => c.installationId === targetInstallationId);
    if (!target) throw new RoomRuleViolation('PARTICIPANT_NOT_FOUND', 'Target is not connected');

    // Whitelist the fields we pass through: the relay must not become an arbitrary
    // message-forger between participants. `ch` names the sender's channel (media/screen)
    // so the receiving page applies the signal to the right peer (§123).
    const forwarded = { roomId, fromInstallationId: connection.installationId };
    for (const field of ['fileId', 'sdp', 'candidate', 'reason', 'ch']) {
      if (payload[field] !== undefined) forwarded[field] = payload[field];
    }
    target.peer.sendJson(envelope(message.type, forwarded));
  }

  #sendPlaybackState(connection, roomId) {
    connection.peer.sendJson(envelope('playback_state', {
      roomId,
      playback: this.#playbackFor(roomId).snapshot(),
    }));
  }

  #broadcastPlaybackState(roomId) {
    let connections;
    try { connections = this.#rooms.connectionsFor(roomId); }
    catch { return; }
    const encoded = envelope('playback_state', {
      roomId,
      playback: this.#playbackFor(roomId).snapshot(),
    });
    for (const connection of connections) {
      connection.peer.sendJson(encoded);
    }
  }

  #snapshot(connection, message) {
    const payload = message.payload ?? {};
    requireId(payload.roomId, 'roomId');
    if (!connection.rooms.has(payload.roomId)) throw new RoomRuleViolation('NOT_IN_ROOM', 'Connection is not in room');
    const state = this.#rooms.snapshotFor(payload.roomId);
    connection.peer.sendJson(envelope('room_snapshot', this.#snapshotPayload(payload.roomId, state), message.messageId));
  }

  #broadcastRoomMutation({ roomId, events, state }) {
    if (state.lifecycle === 'DESTROYED') {
      this.#chat.clear(roomId);
      this.#playback.get(roomId)?.clear();
      this.#playback.delete(roomId);
    }
    let connections;
    try { connections = this.#rooms.connectionsFor(roomId); }
    catch { return; }
    for (const connection of connections) {
      connection.peer.sendJson(envelope('room_events', {
        roomId,
        revision: state.revision,
        events,
      }));
      connection.peer.sendJson(envelope('room_snapshot', this.#snapshotPayload(roomId, state)));
    }
  }

  #recoveryCapsule(roomId) {
    try { return this.#rooms.recoveryCapsuleFor(roomId); }
    catch { return null; }
  }

  #broadcastRecoveryCapsule(roomId, capsule = this.#recoveryCapsule(roomId)) {
    if (!capsule) return;
    let connections;
    try { connections = this.#rooms.connectionsFor(roomId); }
    catch { return; }
    for (const connection of connections) {
      connection.peer.sendJson(envelope('room_recovery_capsule', { roomId, recoveryCapsule: capsule }));
    }
  }

  #snapshotPayload(roomId, state) {
    const payload = { room: state };
    const recoveryCapsule = this.#recoveryCapsule(roomId);
    if (recoveryCapsule) payload.recoveryCapsule = recoveryCapsule;
    return payload;
  }

  #sendOperationError(connection, request, error) {
    const known = error instanceof RoomRuleViolation || error instanceof ChatValidationError || error instanceof PlaybackValidationError;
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
