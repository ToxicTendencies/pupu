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

/** Polls snapshots until the screen share matches — mutations the test does not care about
 *  also push snapshots, so a plain waitFor would race an older one. */
async function waitForShare(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('room_snapshot', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.room.screenShare ?? null)) return msg.payload.room;
  }
  throw new Error('Timed out waiting for a matching screenShare snapshot');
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

test('share_screen lands in the room snapshot for every participant', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-ss-start'));
    await setDefaultPermission(owner, 'room-ss-start', 'SCREEN_SHARE', true);

    await runCommand(owner, 'room-ss-start', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'FULL_SCREEN', sourceId: null,
    });
    for (const client of [owner, guest]) {
      const room = await waitForShare(client, (share) => share !== null);
      assert.deepEqual(room.screenShare, {
        id: 'ss-1',
        sourceType: 'FULL_SCREEN',
        sourceId: null,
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

test('share_screen is refused without the SCREEN_SHARE right', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-ss-permission'));
    // SCREEN_SHARE defaults to false — nobody may share until the room allows it (§24
    // «по правилам»); the owner enables it through the rights UI like any admin.
    sendCommand(owner, 'room-ss-permission', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'FULL_SCREEN', sourceId: null,
    });
    await expectError(owner, 'SCREEN_SHARE_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('only one share at a time and only the allowed source types', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-ss-single'));
    await setDefaultPermission(owner, 'room-ss-single', 'SCREEN_SHARE', true);

    await runCommand(owner, 'room-ss-single', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'FULL_SCREEN', sourceId: null,
    });
    await waitForShare(owner, (share) => share !== null);

    // A second sharer must not take over while one is active.
    sendCommand(guest, 'room-ss-single', {
      type: 'share_screen', screenShareId: 'ss-2', sourceType: 'REGION', sourceId: null,
    });
    await expectError(guest, 'SCREEN_SHARE_ACTIVE');

    // Unknown source types are refused before any state changes.
    sendCommand(owner, 'room-ss-single', {
      type: 'share_screen', screenShareId: 'ss-3', sourceType: 'WEBCAM', sourceId: null,
    });
    await expectError(owner, 'BAD_REQUEST');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('stop_share_screen clears the share and only the sharer may stop it', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-ss-stop'));
    await setDefaultPermission(owner, 'room-ss-stop', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-ss-stop', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'APPLICATION', sourceId: 'hwnd-7',
    });
    await waitForShare(owner, (share) => share !== null);

    // The guest is not the sharer: their stop must bounce.
    sendCommand(guest, 'room-ss-stop', { type: 'stop_share_screen' });
    await expectError(guest, 'NOT_ACTIVE_SCREEN_SHARER');

    await runCommand(owner, 'room-ss-stop', { type: 'stop_share_screen' });
    const room = await waitForShare(owner, (share) => share === null);
    assert.equal(room.screenShare, null);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('p2p_want resolves a screenShareId to the sharer', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoom(url, 'room-ss-want'));
    await setDefaultPermission(owner, 'room-ss-want', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-ss-want', {
      type: 'share_screen', screenShareId: 'ss-42', sourceType: 'FULL_SCREEN', sourceId: null,
    });
    await waitForShare(owner, (share) => share?.id === 'ss-42');

    send(guest.ws, 'p2p_want', { roomId: 'room-ss-want', fileId: 'ss-42' });
    const want = await owner.waitFor('p2p_want');
    assert.equal(want.payload.fileId, 'ss-42');
    assert.equal(want.payload.fromInstallationId, guestIdentity.installationId);

    // An id that is neither a source nor the active share stays refused.
    send(guest.ws, 'p2p_want', { roomId: 'room-ss-want', fileId: 'nope' });
    await expectError(guest, 'SOURCE_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('the share ends when the sharer leaves the room', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-ss-leave'));
    await setDefaultPermission(owner, 'room-ss-leave', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-ss-leave', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'FULL_SCREEN', sourceId: null,
    });
    await waitForShare(owner, (share) => share !== null);
    await waitForShare(guest, (share) => share !== null);

    send(owner.ws, 'room_leave', { roomId: 'room-ss-leave', participantId: 'p-owner' });
    await owner.waitFor('room_left');
    const room = await waitForShare(guest, (share) => share === null);
    assert.equal(room.screenShare, null, 'a departed sharer must not leave a ghost share');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
