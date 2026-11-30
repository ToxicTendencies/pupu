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

async function waitForPlayback(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('playback_state', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.playback)) return msg;
  }
  throw new Error('Timed out waiting for matching playback_state');
}

async function createRoomWithGuest(url, roomId = 'room-playback') {
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  await authenticate(owner, ownerIdentity, 'owner-playback-sess');
  send(owner.ws, 'room_create', { roomId, participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  await authenticate(guest, guestIdentity, 'guest-playback-sess');
  send(guest.ws, 'room_join', { roomId, participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');
  return { owner, guest, ownerIdentity, guestIdentity, roomId };
}

test('playback feature flag is advertised', async () => {
  const { server, port } = await start();
  const client = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    const ack = await authenticate(client, makeIdentity(), 'feature-playback-session');
    assert(ack.payload.features.includes('playback-v1'));
  } finally {
    client.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('owner starts source, any member can control playback, broadcast shape is valid', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url));

    send(owner.ws, 'playback_start', { roomId: 'room-playback', url: 'https://example.com/video.mp4', title: 'Demo' });
    const started = await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/video.mp4');
    assert.equal(started.payload.playback.source.ownerNickname, 'Owner');
    assert.equal(started.payload.playback.source.playing, true);
    assert.equal(started.payload.playback.source.state, 'ACTIVE');
    assert.equal(typeof started.payload.playback.serverTimeMs, 'number');
    assert.deepEqual(started.payload.playback.queue, []);
    assert.deepEqual(started.payload.playback.suggestions, []);

    const guestMsg = await waitForPlayback(guest, (p) => p.source?.url === 'https://example.com/video.mp4');
    assert.equal(guestMsg.payload.playback.source.ownerNickname, 'Owner');

    // Any room member can control playback: the guest pauses and seeks, everyone sees it.
    send(guest.ws, 'playback_command', { roomId: 'room-playback', action: 'pause' });
    const guestPaused = await waitForPlayback(guest, (p) => p.source?.playing === false);
    assert.equal(guestPaused.payload.playback.source.playing, false);
    const ownerSeesGuestPause = await waitForPlayback(owner, (p) => p.source?.playing === false);
    assert.equal(ownerSeesGuestPause.payload.playback.source.playing, false);

    send(guest.ws, 'playback_command', { roomId: 'room-playback', action: 'seek', positionMs: 7_777 });
    const ownerSeesGuestSeek = await waitForPlayback(owner, (p) => p.source?.positionMs === 7_777);
    assert.equal(ownerSeesGuestSeek.payload.playback.source.positionMs, 7_777);

    send(owner.ws, 'playback_command', { roomId: 'room-playback', action: 'pause' });
    const paused = await waitForPlayback(owner, (p) => p.source?.playing === false);
    assert.equal(paused.payload.playback.source.playing, false);

    send(owner.ws, 'playback_command', { roomId: 'room-playback', action: 'seek', positionMs: 12_345 });
    const seeked = await waitForPlayback(owner, (p) => p.source?.positionMs === 12_345);
    assert.equal(seeked.payload.playback.source.positionMs, 12_345);

    send(owner.ws, 'playback_command', { roomId: 'room-playback', action: 'rate', rate: 1.5 });
    const rated = await waitForPlayback(owner, (p) => p.source?.rate === 1.5);
    assert.equal(rated.payload.playback.source.rate, 1.5);

    send(guest.ws, 'playback_request', { roomId: 'room-playback' });
    const requested = await waitForPlayback(guest, (p) => p.source?.rate === 1.5);
    assert.equal(requested.payload.playback.source.positionMs, 12_345);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('pause and play adopt the owner client position when provided', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-clientpos'));

    send(owner.ws, 'playback_start', { roomId: 'room-playback-clientpos', url: 'https://example.com/video.mp4' });
    await waitForPlayback(owner, (p) => p.source?.playing === true);

    send(owner.ws, 'playback_command', { roomId: 'room-playback-clientpos', action: 'seek', positionMs: 60_000 });
    await waitForPlayback(owner, (p) => p.source?.positionMs === 60_000);

    // The owner's player really stood at 61_234 when the user pressed pause: the room state
    // must adopt that position instead of server-side extrapolation (which drifts).
    send(owner.ws, 'playback_command', {
      roomId: 'room-playback-clientpos', action: 'pause', positionMs: 61_234,
    });
    const paused = await waitForPlayback(owner, (p) => p.source?.playing === false);
    assert.equal(paused.payload.playback.source.positionMs, 61_234);

    send(owner.ws, 'playback_command', {
      roomId: 'room-playback-clientpos', action: 'play', positionMs: 62_500,
    });
    const played = await waitForPlayback(owner, (p) => p.source?.playing === true);
    assert.equal(played.payload.playback.source.positionMs, 62_500);

    const guestMsg = await waitForPlayback(guest, (p) => p.source?.playing === true && p.source?.positionMs === 62_500);
    assert.equal(guestMsg.payload.playback.source.positionMs, 62_500);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('invalid url, rate and action are rejected', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-validation'));

    send(owner.ws, 'playback_start', { roomId: 'room-playback-validation', url: 'not-a-url' });
    const badUrl = await owner.waitFor('error');
    assert.equal(badUrl.payload.code, 'PLAYBACK_URL_INVALID');

    send(owner.ws, 'playback_start', { roomId: 'room-playback-validation', url: 'https://example.com/a.mp4' });
    await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/a.mp4');

    send(owner.ws, 'playback_command', { roomId: 'room-playback-validation', action: 'rate', rate: 99 });
    const badRate = await owner.waitFor('error');
    assert.equal(badRate.payload.code, 'PLAYBACK_RATE_INVALID');

    send(owner.ws, 'playback_command', { roomId: 'room-playback-validation', action: 'explode' });
    const badAction = await owner.waitFor('error');
    assert.equal(badAction.payload.code, 'PLAYBACK_ACTION_INVALID');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('queue add requires source owner or ADD_TO_QUEUE; queue next swaps source', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-queue'));

    send(guest.ws, 'playback_queue_add', { roomId: 'room-playback-queue', url: 'https://example.com/b.mp4' });
    const noSource = await guest.waitFor('error');
    assert.equal(noSource.payload.code, 'SOURCE_REQUIRED');

    send(owner.ws, 'playback_start', { roomId: 'room-playback-queue', url: 'https://example.com/a.mp4' });
    await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/a.mp4');

    send(guest.ws, 'playback_queue_add', { roomId: 'room-playback-queue', url: 'https://example.com/b.mp4' });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'ADD_TO_QUEUE_REQUIRED');

    send(owner.ws, 'playback_queue_add', { roomId: 'room-playback-queue', url: 'https://example.com/b.mp4', title: 'Second' });
    const queued = await waitForPlayback(owner, (p) => p.queue?.length === 1);
    const queueItemId = queued.payload.playback.queue[0].id;
    assert.equal(queued.payload.playback.queue[0].title, 'Second');

    send(owner.ws, 'playback_command', { roomId: 'room-playback-queue', action: 'pause' });
    await waitForPlayback(owner, (p) => p.source?.playing === false);

    send(owner.ws, 'playback_queue_next', { roomId: 'room-playback-queue' });
    const next = await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/b.mp4');
    assert.equal(next.payload.playback.source.playing, true);
    assert.equal(next.payload.playback.source.positionMs, 0);
    assert.deepEqual(next.payload.playback.queue, []);

    send(owner.ws, 'playback_queue_next', { roomId: 'room-playback-queue' });
    const empty = await owner.waitFor('error');
    assert.equal(empty.payload.code, 'PLAYBACK_QUEUE_EMPTY');
    assert.ok(queueItemId);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('suggestions are permission-gated and actions are source-owner-only', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-suggest'));

    send(owner.ws, 'playback_start', { roomId: 'room-playback-suggest', url: 'https://example.com/a.mp4' });
    await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/a.mp4');

    send(guest.ws, 'playback_suggest', { roomId: 'room-playback-suggest', url: 'https://example.com/s.mp4', title: 'Suggestion' });
    const suggested = await waitForPlayback(owner, (p) => p.suggestions?.length === 1);
    const suggestionId = suggested.payload.playback.suggestions[0].id;
    assert.equal(suggested.payload.playback.suggestions[0].authorNickname, 'Guest');

    send(guest.ws, 'playback_suggestion_action', { roomId: 'room-playback-suggest', suggestionId, action: 'reject' });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'SOURCE_OWNER_REQUIRED');

    send(owner.ws, 'playback_suggestion_action', { roomId: 'room-playback-suggest', suggestionId, action: 'play_next' });
    const playNext = await waitForPlayback(owner, (p) => p.queue?.length === 1 && p.suggestions?.length === 0);
    assert.equal(playNext.payload.playback.queue[0].url, 'https://example.com/s.mp4');

    send(owner.ws, 'playback_start', { roomId: 'room-playback-suggest', url: 'https://example.com/c.mp4' });
    await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/c.mp4');
    send(owner.ws, 'playback_queue_next', { roomId: 'room-playback-suggest' });
    const swapped = await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/s.mp4');
    assert.equal(swapped.payload.playback.source.title, 'Suggestion');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('orphaned source can be claimed after owner leaves; owner cannot be dethroned while active', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-orphan'));

    send(owner.ws, 'playback_start', { roomId: 'room-playback-orphan', url: 'https://example.com/a.mp4' });
    await waitForPlayback(owner, (p) => p.source?.state === 'ACTIVE');

    send(guest.ws, 'playback_claim', { roomId: 'room-playback-orphan' });
    const busy = await guest.waitFor('error');
    assert.equal(busy.payload.code, 'SOURCE_BUSY');

    send(owner.ws, 'room_leave', { roomId: 'room-playback-orphan', participantId: 'p-owner' });
    await owner.waitFor('room_left');
    const orphaned = await waitForPlayback(guest, (p) => p.source?.state === 'ORPHANED');
    assert.equal(orphaned.payload.playback.source.playing, true);

    send(guest.ws, 'playback_claim', { roomId: 'room-playback-orphan' });
    const claimed = await waitForPlayback(guest, (p) => p.source?.state === 'ACTIVE' && p.source?.ownerNickname === 'Guest');
    assert.equal(claimed.payload.playback.source.ownerNickname, 'Guest');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('SERVICE_VIDEO default permission gates playback_start', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-perms'));

    send(owner.ws, 'room_command', {
      roomId: 'room-playback-perms',
      command: { type: 'set_default_permission', permission: 'SERVICE_VIDEO', allowed: false },
    });
    await owner.waitFor('room_command_ack');
    for (let i = 0; i < 10; i++) {
      const snap = await guest.waitFor('room_snapshot').catch(() => null);
      if (snap && snap.payload.room.permissions.defaults.SERVICE_VIDEO === false) break;
    }

    send(guest.ws, 'playback_start', { roomId: 'room-playback-perms', url: 'https://example.com/g.mp4' });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'SERVICE_VIDEO_REQUIRED');

    send(owner.ws, 'playback_start', { roomId: 'room-playback-perms', url: 'https://example.com/o.mp4' });
    const ownerOk = await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/o.mp4');
    assert.equal(ownerOk.payload.playback.source.ownerNickname, 'Owner');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('playback_stop clears the source; room owner can stop a foreign source', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url, 'room-playback-stop'));

    send(guest.ws, 'playback_stop', { roomId: 'room-playback-stop' });
    const noSource = await guest.waitFor('error');
    assert.equal(noSource.payload.code, 'SOURCE_REQUIRED');

    send(owner.ws, 'playback_start', { roomId: 'room-playback-stop', url: 'https://example.com/a.mp4' });
    await waitForPlayback(owner, (p) => p.source?.url === 'https://example.com/a.mp4');

    send(guest.ws, 'playback_stop', { roomId: 'room-playback-stop' });
    const guestDenied = await guest.waitFor('error');
    assert.equal(guestDenied.payload.code, 'SOURCE_OWNER_REQUIRED');

    send(owner.ws, 'playback_stop', { roomId: 'room-playback-stop' });
    const stopped = await waitForPlayback(owner, (p) => p.source === null);
    assert.equal(stopped.payload.playback.source, null);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
