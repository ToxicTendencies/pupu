import test from 'node:test';
import assert from 'node:assert/strict';
import { createRoomState, handleRoomCommand, RoomRuleViolation } from '../src/room-engine.mjs';

function participant(id, installationId, joinedAtMs) {
  return { id, installationId, sessionId: `session-${id}`, nickname: id, joinedAtMs, presence: 'CONNECTED' };
}

function apply(state, command) { return handleRoomCommand(state, command).state; }

test('room ownership, permissions, ban and grace period conform to core rules', () => {
  let state = createRoomState({ roomId: 'room-1', owner: participant('p1', 'owner-install', 0), atMs: 0 });
  state = apply(state, { type: 'join', participantId: 'p2', installationId: 'user-two', sessionId: 'session-two', nickname: 'B', atMs: 10 });
  state = apply(state, { type: 'join', participantId: 'p3', installationId: 'user-three', sessionId: 'session-three', nickname: 'C', atMs: 20 });
  state = apply(state, { type: 'connection_lost', participantId: 'p1', atMs: 30 });
  assert.equal(state.temporaryOwnerInstallationId, 'user-two');
  state = apply(state, { type: 'reconnect', participantId: 'p1', newSessionId: 'owner-new', atMs: 40 });
  assert.equal(state.temporaryOwnerInstallationId, null);
  state = apply(state, { type: 'set_default_permission', actorInstallationId: 'owner-install', permission: 'SCREEN_SHARE', allowed: true });
  state = apply(state, { type: 'set_individual_permission', actorInstallationId: 'owner-install', targetInstallationId: 'user-two', permission: 'SCREEN_SHARE', allowed: false });
  assert.equal(state.permissions.defaults.SCREEN_SHARE, true);
  assert.equal(state.permissions.individual['user-two'].SCREEN_SHARE, false);
  state = apply(state, { type: 'ban', actorInstallationId: 'owner-install', targetParticipantId: 'p3', atMs: 50 });
  assert(state.bannedInstallations.includes('user-three'));
  assert.throws(() => apply(state, { type: 'join', participantId: 'p4', installationId: 'user-three', sessionId: 's4', nickname: 'C2', atMs: 60 }), RoomRuleViolation);
  state = apply(state, { type: 'unban', actorInstallationId: 'owner-install', targetInstallationId: 'user-three' });
  state = apply(state, { type: 'transfer_ownership', actorInstallationId: 'owner-install', targetParticipantId: 'p2' });
  assert.equal(state.primaryOwnerInstallationId, 'user-two');
  state = apply(state, { type: 'leave', participantId: 'p1', atMs: 100 });
  state = apply(state, { type: 'leave', participantId: 'p2', atMs: 110 });
  assert.equal(state.lifecycle, 'EMPTY_GRACE_PERIOD');
  state = apply(state, { type: 'tick', atMs: 110 + 10 * 60 * 1000 });
  assert.equal(state.lifecycle, 'DESTROYED');
});

test('temporary owner is reselected if current temporary owner loses connection', () => {
  let state = createRoomState({ roomId: 'room-x', owner: participant('p1', 'owner-install', 0), atMs: 0 });
  state = apply(state, { type: 'join', participantId: 'p2', installationId: 'user-two', sessionId: 's2', nickname: 'B', atMs: 10 });
  state = apply(state, { type: 'join', participantId: 'p3', installationId: 'user-three', sessionId: 's3', nickname: 'C', atMs: 20 });
  state = apply(state, { type: 'connection_lost', participantId: 'p1', atMs: 30 });
  assert.equal(state.temporaryOwnerInstallationId, 'user-two');
  state = apply(state, { type: 'connection_lost', participantId: 'p2', atMs: 31 });
  assert.equal(state.temporaryOwnerInstallationId, 'user-three');
});


test('reconnecting participants prevent premature empty lifecycle and can regain temporary ownership', () => {
  let state = createRoomState({ roomId: 'room-r', owner: participant('p1', 'owner-install', 0), atMs: 0 });
  state = apply(state, { type: 'join', participantId: 'p2', installationId: 'user-two', sessionId: 's2', nickname: 'B', atMs: 10 });
  state = apply(state, { type: 'connection_lost', participantId: 'p1', atMs: 20 });
  state = apply(state, { type: 'connection_lost', participantId: 'p2', atMs: 21 });
  state = apply(state, { type: 'reconnect_expired', participantId: 'p1', atMs: 40_000 });
  assert.equal(state.lifecycle, 'ACTIVE');
  state = apply(state, { type: 'reconnect', participantId: 'p2', newSessionId: 's2-new', atMs: 40_001 });
  assert.equal(state.temporaryOwnerInstallationId, 'user-two');
});
