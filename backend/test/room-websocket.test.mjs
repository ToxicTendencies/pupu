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

test('room state replicates, server enforces admin rights, owner can resume', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  try {
    let ack = await authenticate(owner, ownerIdentity, 'owner-session-1');
    assert(ack.payload.features.includes('room-replication-v1'));
    send(owner.ws, 'room_create', { roomId: 'room-test', participantId: 'participant-owner', nickname: 'Owner' });
    await owner.waitFor('room_created');
    let snapshot = await owner.waitFor('room_snapshot');
    assert.equal(snapshot.payload.room.primaryOwnerInstallationId, ownerIdentity.installationId);

    await authenticate(guest, guestIdentity, 'guest-session-1');
    send(guest.ws, 'room_join', { roomId: 'room-test', participantId: 'participant-guest', nickname: 'Guest' });
    await guest.waitFor('room_joined');
    snapshot = await guest.waitFor('room_snapshot');
    assert.equal(Object.keys(snapshot.payload.room.participants).length, 2);

    send(guest.ws, 'room_command', { roomId: 'room-test', command: { type: 'set_default_permission', permission: 'SCREEN_SHARE', allowed: true } });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'ADMIN_REQUIRED');

    send(owner.ws, 'room_command', { roomId: 'room-test', command: { type: 'set_default_permission', permission: 'SCREEN_SHARE', allowed: true } });
    await owner.waitFor('room_command_ack');
    do { snapshot = await guest.waitFor('room_snapshot'); } while (snapshot.payload.room.permissions.defaults.SCREEN_SHARE !== true);

    owner.ws.close();
    do { snapshot = await guest.waitFor('room_snapshot'); } while (snapshot.payload.room.temporaryOwnerInstallationId !== guestIdentity.installationId);

    const resumed = createClient(url);
    await authenticate(resumed, ownerIdentity, 'owner-session-2');
    send(resumed.ws, 'room_resume', { roomId: 'room-test', participantId: 'participant-owner' });
    await resumed.waitFor('room_resumed');
    do { snapshot = await resumed.waitFor('room_snapshot'); } while (snapshot.payload.room.temporaryOwnerInstallationId !== null);
    assert.equal(snapshot.payload.room.participants['participant-owner'].sessionId, 'owner-session-2');

    send(resumed.ws, 'room_command', { roomId: 'room-test', command: { type: 'ban', targetParticipantId: 'participant-guest' } });
    await resumed.waitFor('room_command_ack');
    const removed = await guest.waitFor('room_removed');
    assert.equal(removed.payload.reason, 'BANNED');
    resumed.ws.close();
  } finally {
    guest.ws.close();
    server.close();
    await once(server, 'close');
  }
});
