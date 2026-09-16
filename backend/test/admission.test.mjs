import test from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createBackend } from '../src/main.mjs';
import { authenticate, createClient, makeIdentity, send } from './helpers.mjs';

async function start() {
  const { server } = createBackend();
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return { server, port: server.address().port };
}

test('password, closed-room invite and manual approval compose independently', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  try {
    await authenticate(owner, ownerIdentity, 'owner-admission-session');
    send(owner.ws, 'room_create', {
      roomId: 'secure-room', participantId: 'secure-owner', nickname: 'Owner', password: 'correct horse',
      settings: {
        name: 'Secure room', visibility: 'HIDDEN', accessMode: 'CLOSED', passwordRequired: true, manualApproval: true,
      },
    });
    await owner.waitFor('room_created');
    let snapshot = await owner.waitFor('room_snapshot');
    assert.equal(snapshot.payload.room.settings.visibility, 'HIDDEN');
    assert.equal(snapshot.payload.room.settings.passwordRequired, true);

    await authenticate(guest, guestIdentity, 'guest-admission-session');
    send(guest.ws, 'room_join', {
      roomId: 'secure-room', participantId: 'secure-guest', nickname: 'Guest', password: 'wrong',
    });
    let error = await guest.waitFor('error');
    assert.equal(error.payload.code, 'BAD_PASSWORD');

    send(owner.ws, 'room_invite_create', { roomId: 'secure-room' });
    const invite = await owner.waitFor('room_invite_created');
    assert.equal(typeof invite.payload.inviteToken, 'string');

    send(guest.ws, 'room_join', {
      roomId: 'secure-room', participantId: 'secure-guest', nickname: 'Guest',
      password: 'correct horse', inviteToken: invite.payload.inviteToken,
    });
    const pending = await guest.waitFor('room_join_pending');
    const request = await owner.waitFor('room_join_request');
    assert.equal(request.payload.request.nickname, 'Guest');
    assert.equal(request.payload.request.requestId, pending.payload.requestId);

    send(owner.ws, 'room_admission_decision', {
      roomId: 'secure-room', requestId: pending.payload.requestId, approve: true,
    });
    await owner.waitFor('room_admission_decision_ack');
    await guest.waitFor('room_joined');
    do { snapshot = await guest.waitFor('room_snapshot'); }
    while (!snapshot.payload.room.participants['secure-guest']);
    assert.equal(Object.keys(snapshot.payload.room.participants).length, 2);

    send(owner.ws, 'room_password_set', { roomId: 'secure-room', password: null });
    const passwordAck = await owner.waitFor('room_password_set_ack');
    assert.equal(passwordAck.payload.passwordRequired, false);

    send(owner.ws, 'room_command', {
      roomId: 'secure-room', command: { type: 'set_room_name', name: 'Renamed room' },
    });
    await owner.waitFor('room_command_ack');
    do { snapshot = await guest.waitFor('room_snapshot'); }
    while (snapshot.payload.room.settings.name !== 'Renamed room');
  } finally {
    owner.ws.close();
    guest.ws.close();
    server.close();
    await once(server, 'close');
  }
});
