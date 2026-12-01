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

async function createRoom(url, roomId) {
  const owner = createClient(url);
  const guest = createClient(url);
  await authenticate(owner, makeIdentity(), `${roomId}-owner`);
  send(owner.ws, 'room_create', { roomId, participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  const guestIdentity = makeIdentity();
  await authenticate(guest, guestIdentity, `${roomId}-guest`);
  send(guest.ws, 'room_join', { roomId, participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');
  return { owner, guest, guestIdentity };
}

async function setDefaultPermission(client, roomId, permission, allowed) {
  send(client.ws, 'room_command', {
    roomId,
    command: { type: 'set_default_permission', permission, allowed },
  });
  await client.waitFor('room_command_ack');
  await client.waitFor('room_snapshot');
}

/** Polls snapshots until the audio share matches — mutations the test does not care about
 *  also push snapshots, so a plain waitFor would race an older one. */
async function waitForShare(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('room_snapshot', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.room.audioShare ?? null)) return msg.payload.room;
  }
  throw new Error('Timed out waiting for a matching audioShare snapshot');
}

function sendCommand(client, roomId, commandPayload) {
  send(client.ws, 'room_command', { roomId, command: commandPayload });
}

async function runCommand(client, roomId, commandPayload) {
  sendCommand(client, roomId, commandPayload);
  await client.waitFor('room_command_ack');
}

async function expectError(client, code) {
  const error = await client.waitFor('error');
  assert.equal(error.payload.code, code);
}

test('share_audio lands in the room snapshot for every participant', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-audio-start'));
    await setDefaultPermission(owner, 'room-audio-start', 'SCREEN_SHARE', true);

    await runCommand(owner, 'room-audio-start', { type: 'share_audio', audioShareId: 'as-1' });
    for (const client of [owner, guest]) {
      const room = await waitForShare(client, (share) => share !== null);
      assert.deepEqual(room.audioShare, {
        id: 'as-1',
        sharedByInstallationId: room.primaryOwnerInstallationId,
      });
    }
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('share_audio is refused without the SCREEN_SHARE right', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-audio-permission'));
    // §66 is «Аудио screen share»: the same right gates the picture and its sound.
    sendCommand(owner, 'room-audio-permission', { type: 'share_audio', audioShareId: 'as-1' });
    await expectError(owner, 'SCREEN_SHARE_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('only one audio share at a time, and it does not block a screen share', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-audio-single'));
    await setDefaultPermission(owner, 'room-audio-single', 'SCREEN_SHARE', true);

    await runCommand(owner, 'room-audio-single', { type: 'share_audio', audioShareId: 'as-1' });
    await waitForShare(owner, (share) => share !== null);

    // A second speaker must not take over while one is active.
    sendCommand(guest, 'room-audio-single', { type: 'share_audio', audioShareId: 'as-2' });
    await expectError(guest, 'AUDIO_SHARE_ACTIVE');

    // Picture and sound are independent shares (§66): the screen share still starts.
    await runCommand(owner, 'room-audio-single', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'FULL_SCREEN', sourceId: null,
    });
    const room = await waitForShare(owner, (share) => share?.id === 'as-1');
    assert.equal(room.screenShare?.id, 'ss-1', 'audio and screen shares must coexist');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('stop_share_audio clears the share and only the sharer may stop it', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-audio-stop'));
    await setDefaultPermission(owner, 'room-audio-stop', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-audio-stop', { type: 'share_audio', audioShareId: 'as-1' });
    await waitForShare(owner, (share) => share !== null);

    // The guest is not the sharer: their stop must bounce.
    sendCommand(guest, 'room-audio-stop', { type: 'stop_share_audio' });
    await expectError(guest, 'NOT_ACTIVE_AUDIO_SHARER');

    await runCommand(owner, 'room-audio-stop', { type: 'stop_share_audio' });
    const room = await waitForShare(owner, (share) => share === null);
    assert.equal(room.audioShare, null);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('p2p_want resolves an audioShareId to the sharer', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoom(url, 'room-audio-want'));
    await setDefaultPermission(owner, 'room-audio-want', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-audio-want', { type: 'share_audio', audioShareId: 'as-42' });
    await waitForShare(owner, (share) => share?.id === 'as-42');

    send(guest.ws, 'p2p_want', { roomId: 'room-audio-want', fileId: 'as-42' });
    const want = await owner.waitFor('p2p_want');
    assert.equal(want.payload.fileId, 'as-42');
    assert.equal(want.payload.fromInstallationId, guestIdentity.installationId);

    // An id that is neither a source nor the active audio share stays refused.
    send(guest.ws, 'p2p_want', { roomId: 'room-audio-want', fileId: 'nope' });
    await expectError(guest, 'SOURCE_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('the audio share ends when the sharer leaves the room', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-audio-leave'));
    await setDefaultPermission(owner, 'room-audio-leave', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-audio-leave', { type: 'share_audio', audioShareId: 'as-1' });
    await waitForShare(owner, (share) => share !== null);
    await waitForShare(guest, (share) => share !== null);

    send(owner.ws, 'room_leave', { roomId: 'room-audio-leave', participantId: 'p-owner' });
    await owner.waitFor('room_left');
    const room = await waitForShare(guest, (share) => share === null);
    assert.equal(room.audioShare, null, 'a departed speaker must not leave a ghost share');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
