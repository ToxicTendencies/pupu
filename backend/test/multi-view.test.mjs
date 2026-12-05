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

/**
 * Polls snapshots until the stream map matches. `afterRevision` skips snapshots from earlier
 * mutations — a removal predicate ("the guest's stream is gone") would otherwise match the
 * stale snapshot taken before that stream ever existed.
 */
async function waitForStreams(client, predicate, afterRevision = 0, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('room_snapshot', Math.max(50, deadline - Date.now())).catch(() => null);
    const room = msg?.payload?.room;
    if (room && room.revision > afterRevision && predicate(room.playbackStreams ?? {})) return room;
  }
  throw new Error('Timed out waiting for a matching playbackStreams snapshot');
}

async function waitForPlayback(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('playback_state', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.playback)) return msg;
  }
  throw new Error('Timed out waiting for a matching playback_state');
}

function urlOf(stream) {
  return stream.source.url;
}

test('multi-view-v1 is advertised in hello_ack', async () => {
  const { server, port } = await start();
  const client = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    const ack = await authenticate(client, makeIdentity(), 'feature-multiview-session');
    assert.ok(ack.payload.features.includes('multi-view-v1'), 'the backend must announce multi-view');
  } finally {
    client.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('two sources land in the room snapshot with independent positions', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-mv-two'));
    // The room owner bypasses SERVICE_VIDEO, exactly like playback_start.
    await runCommand(owner, 'room-mv-two', {
      type: 'playback_stream_start', url: 'https://example.com/a.mp4', title: 'A', positionMs: 1_000,
    });
    await runCommand(owner, 'room-mv-two', {
      type: 'playback_stream_start', url: 'https://example.com/b.mp4', title: 'B', positionMs: 90_000, render: 'PAGE',
    });

    for (const client of [owner, guest]) {
      const room = await waitForStreams(client, (streams) => Object.keys(streams).length === 2);
      const entries = Object.entries(room.playbackStreams);
      const byUrl = Object.fromEntries(entries.map(([id, stream]) => [urlOf(stream), { id, ...stream }]));
      const first = byUrl['https://example.com/a.mp4'];
      const second = byUrl['https://example.com/b.mp4'];
      assert.ok(first && second, 'both streams must be in the snapshot');
      // Each source keeps its own position — nothing is synced to a single room source.
      assert.equal(first.positionMs, 1_000);
      assert.equal(second.positionMs, 90_000);
      assert.equal(first.playing, true);
      assert.equal(first.source.title, 'A');
      assert.equal(second.source.render, 'PAGE');
      assert.equal(first.ownerInstallationId, room.primaryOwnerInstallationId);
      // The sourceId is minted by the server (the command carries no id).
      assert.equal(typeof first.id, 'string');
      assert.ok(first.id.length > 0);
      assert.notEqual(first.id, second.id);
    }
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('SERVICE_VIDEO gates a non-owner stream; the owner bypasses it', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoom(url, 'room-mv-perms'));
    // SERVICE_VIDEO defaults to false: the guest must be granted it like in the rights UI.
    sendCommand(guest, 'room-mv-perms', {
      type: 'playback_stream_start', url: 'https://example.com/g.mp4',
    });
    await expectError(guest, 'SERVICE_VIDEO_REQUIRED');

    await setDefaultPermission(owner, 'room-mv-perms', 'SERVICE_VIDEO', true);
    await runCommand(guest, 'room-mv-perms', {
      type: 'playback_stream_start', url: 'https://example.com/g.mp4',
    });
    const room = await waitForStreams(guest, (streams) =>
      Object.values(streams).some((stream) => urlOf(stream) === 'https://example.com/g.mp4'));
    const stream = Object.values(room.playbackStreams)
      .find((entry) => urlOf(entry) === 'https://example.com/g.mp4');
    assert.equal(stream.ownerInstallationId, guestIdentity.installationId);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('only the stream owner or the room owner may stop a stream', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-mv-stop'));
    await setDefaultPermission(owner, 'room-mv-stop', 'SERVICE_VIDEO', true);
    await runCommand(owner, 'room-mv-stop', {
      type: 'playback_stream_start', url: 'https://example.com/owner.mp4',
    });
    await runCommand(guest, 'room-mv-stop', {
      type: 'playback_stream_start', url: 'https://example.com/guest.mp4',
    });
    const started = await waitForStreams(owner, (streams) => Object.keys(streams).length === 2);
    const ids = Object.entries(started.playbackStreams);
    const ownerStream = ids.find(([, stream]) => urlOf(stream) === 'https://example.com/owner.mp4')[0];
    const guestStream = ids.find(([, stream]) => urlOf(stream) === 'https://example.com/guest.mp4')[0];

    // The guest is neither the stream's owner nor the room's owner.
    sendCommand(guest, 'room-mv-stop', { type: 'playback_stream_stop', sourceId: ownerStream });
    await expectError(guest, 'SOURCE_OWNER_REQUIRED');
    // An unknown id is "gone", not "not yours".
    sendCommand(guest, 'room-mv-stop', { type: 'playback_stream_stop', sourceId: 'nope' });
    await expectError(guest, 'STREAM_REQUIRED');

    // The room owner answers for every stream.
    await runCommand(owner, 'room-mv-stop', { type: 'playback_stream_stop', sourceId: guestStream });
    const afterGuestStop = await waitForStreams(owner, (streams) => Object.keys(streams).length === 1, started.revision);
    assert.equal(urlOf(afterGuestStop.playbackStreams[ownerStream]), 'https://example.com/owner.mp4');

    // And each owner stops their own.
    await runCommand(owner, 'room-mv-stop', { type: 'playback_stream_stop', sourceId: ownerStream });
    const empty = await waitForStreams(owner, (streams) => Object.keys(streams).length === 0, afterGuestStop.revision);
    assert.deepEqual(empty.playbackStreams, {});
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('a departing stream owner takes only their streams (leave and ban)', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-mv-leave'));
    await setDefaultPermission(owner, 'room-mv-leave', 'SERVICE_VIDEO', true);
    await runCommand(owner, 'room-mv-leave', {
      type: 'playback_stream_start', url: 'https://example.com/stays.mp4',
    });
    await runCommand(guest, 'room-mv-leave', {
      type: 'playback_stream_start', url: 'https://example.com/leaves.mp4',
    });
    let rev = (await waitForStreams(owner, (streams) => Object.keys(streams).length === 2)).revision;

    send(guest.ws, 'room_leave', { roomId: 'room-mv-leave', participantId: 'p-guest' });
    await guest.waitFor('room_left');
    const afterLeave = await waitForStreams(owner, (streams) => Object.keys(streams).length === 1, rev);
    assert.equal(urlOf(Object.values(afterLeave.playbackStreams)[0]), 'https://example.com/stays.mp4');
    rev = afterLeave.revision;

    // The guest comes back and starts another stream; a ban must clean it up the same way.
    send(guest.ws, 'room_join', { roomId: 'room-mv-leave', participantId: 'p-guest2', nickname: 'Guest2' });
    await guest.waitFor('room_joined');
    await runCommand(guest, 'room-mv-leave', {
      type: 'playback_stream_start', url: 'https://example.com/banned.mp4',
    });
    rev = (await waitForStreams(owner, (streams) => Object.keys(streams).length === 2, rev)).revision;

    await runCommand(owner, 'room-mv-leave', { type: 'ban', targetParticipantId: 'p-guest2' });
    const afterBan = await waitForStreams(owner, (streams) => Object.keys(streams).length === 1, rev);
    assert.equal(urlOf(Object.values(afterBan.playbackStreams)[0]), 'https://example.com/stays.mp4',
      'the surviving stream must be the room owner\'s');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('a room refuses more than 16 streams', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-mv-limit'));
    for (let index = 0; index < 16; index += 1) {
      await runCommand(owner, 'room-mv-limit', {
        type: 'playback_stream_start', url: `https://example.com/v${index}.mp4`,
      });
    }
    sendCommand(owner, 'room-mv-limit', {
      type: 'playback_stream_start', url: 'https://example.com/overflow.mp4',
    });
    await expectError(owner, 'PLAYBACK_STREAMS_FULL');
    const room = await waitForStreams(owner, (streams) => Object.keys(streams).length === 16);
    assert.equal(Object.keys(room.playbackStreams).length, 16);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('invalid stream sources are refused before any state changes', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-mv-validation'));
    // One valid stream first: every refusal below must leave it (and only it) in place.
    await runCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start', url: 'https://example.com/valid.mp4',
    });
    const base = await waitForStreams(owner, (streams) => Object.keys(streams).length === 1);

    sendCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start', url: 'not-a-url',
    });
    await expectError(owner, 'PLAYBACK_URL_INVALID');
    sendCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start', url: 'https://example.com/a.mp4', title: 'x'.repeat(201),
    });
    await expectError(owner, 'PLAYBACK_TITLE_INVALID');
    sendCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start', url: 'https://example.com/a.mp4', render: 'HOLOGRAM',
    });
    await expectError(owner, 'PLAYBACK_RENDER_INVALID');
    sendCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start', url: 'https://example.com/a.mp4', positionMs: -5,
    });
    await expectError(owner, 'PLAYBACK_POSITION_INVALID');
    // A local-file URL without its descriptor would hide the real server from §57.
    sendCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start', url: 'http://192.168.1.5:49152/pupu-file/token-1',
    });
    await expectError(owner, 'PLAYBACK_LOCAL_FILE_REQUIRED');
    sendCommand(owner, 'room-mv-validation', {
      type: 'playback_stream_start',
      url: 'http://192.168.1.5:49152/pupu-file/token-1',
      localFile: { fileId: '', name: '', sizeBytes: -1, mime: 'nope' },
    });
    await expectError(owner, 'PLAYBACK_LOCAL_FILE_INVALID');

    // A fresh mutation proves the refusals left no partial stream behind.
    await runCommand(owner, 'room-mv-validation', { type: 'set_room_name', name: 'Multi-view' });
    const room = await waitForStreams(owner, (streams) => Object.keys(streams).length === 1, base.revision);
    const urls = Object.values(room.playbackStreams).map(urlOf);
    assert.deepEqual(urls, ['https://example.com/valid.mp4']);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('p2p_want resolves a stream by sourceId and by its local file id', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoom(url, 'room-mv-want'));
    await runCommand(owner, 'room-mv-want', {
      type: 'playback_stream_start', url: 'https://example.com/page.mp4', render: 'PAGE',
    });
    await runCommand(owner, 'room-mv-want', {
      type: 'playback_stream_start',
      url: 'http://192.168.1.5:49152/pupu-file/token-9',
      localFile: { fileId: 'mv-file-9', name: 'clip.mp4', sizeBytes: 1234, mime: 'video/mp4' },
    });
    const room = await waitForStreams(owner, (streams) => Object.keys(streams).length === 2);
    const pageStreamId = Object.entries(room.playbackStreams)
      .find(([, stream]) => urlOf(stream) === 'https://example.com/page.mp4')[0];

    // The page channel `src:<sourceId>` is addressed to the stream's owner.
    send(guest.ws, 'p2p_want', { roomId: 'room-mv-want', fileId: pageStreamId });
    const bySourceId = await owner.waitFor('p2p_want');
    assert.equal(bySourceId.payload.fileId, pageStreamId);
    assert.equal(bySourceId.payload.fromInstallationId, guestIdentity.installationId);

    // A stream's local file is served by its owner, like the primary source's file.
    send(guest.ws, 'p2p_want', { roomId: 'room-mv-want', fileId: 'mv-file-9' });
    const byFileId = await owner.waitFor('p2p_want');
    assert.equal(byFileId.payload.fileId, 'mv-file-9');
    assert.equal(byFileId.payload.fromInstallationId, guestIdentity.installationId);

    send(guest.ws, 'p2p_want', { roomId: 'room-mv-want', fileId: 'nope' });
    await expectError(guest, 'SOURCE_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('streams leave the primary playback, its queue and the screen share untouched', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url, 'room-mv-primary'));
    // Everything a pre-multi-view client renders: the primary source with its queue …
    send(owner.ws, 'playback_start', { roomId: 'room-mv-primary', url: 'https://example.com/main.mp4', title: 'Main' });
    await waitForPlayback(owner, (playback) => playback.source?.url === 'https://example.com/main.mp4');
    send(owner.ws, 'playback_queue_add', { roomId: 'room-mv-primary', url: 'https://example.com/next.mp4' });
    await waitForPlayback(owner, (playback) => playback.queue?.length === 1);
    // … and the single screen share.
    await setDefaultPermission(owner, 'room-mv-primary', 'SCREEN_SHARE', true);
    await runCommand(owner, 'room-mv-primary', {
      type: 'share_screen', screenShareId: 'ss-1', sourceType: 'FULL_SCREEN', sourceId: null,
    });

    await runCommand(owner, 'room-mv-primary', {
      type: 'playback_stream_start', url: 'https://example.com/tile-1.mp4',
    });
    await runCommand(owner, 'room-mv-primary', {
      type: 'playback_stream_start', url: 'https://example.com/tile-2.mp4',
    });
    const two = await waitForStreams(owner, (streams) => Object.keys(streams).length === 2);
    const [firstTile] = Object.keys(two.playbackStreams);

    // A refusal changes nothing — including the primary playback.
    sendCommand(owner, 'room-mv-primary', { type: 'playback_stream_stop', sourceId: 'missing-id' });
    await expectError(owner, 'STREAM_REQUIRED');
    await runCommand(owner, 'room-mv-primary', { type: 'playback_stream_stop', sourceId: firstTile });

    // Streams come and go; the primary source, its queue and the screen share stay put.
    const snapshot = await waitForStreams(owner, (streams) => Object.keys(streams).length === 1, two.revision);
    assert.equal(snapshot.screenShare?.id, 'ss-1');
    send(owner.ws, 'playback_queue_add', { roomId: 'room-mv-primary', url: 'https://example.com/third.mp4' });
    const playback = await waitForPlayback(owner, (state) => state.queue?.length === 2);
    assert.equal(playback.payload.playback.source.url, 'https://example.com/main.mp4');
    assert.equal(playback.payload.playback.source.title, 'Main');
    assert.deepEqual(playback.payload.playback.queue.map((item) => item.url), [
      'https://example.com/next.mp4',
      'https://example.com/third.mp4',
    ]);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
