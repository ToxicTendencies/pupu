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

const LOCAL_URL = 'http://192.168.1.5:49152/pupu-file/token-1';
const DESCRIPTOR = { fileId: 'file-1', name: 'video.mp4', sizeBytes: 1234, mime: 'video/mp4' };

async function createRoom(url, roomId = 'room-local-file') {
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  await authenticate(owner, ownerIdentity, 'owner-local-file-sess');
  send(owner.ws, 'room_create', { roomId, participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  await authenticate(guest, guestIdentity, 'guest-local-file-sess');
  send(guest.ws, 'room_join', { roomId, participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');
  return { owner, guest, roomId };
}

/**
 * Both sides receive a playback_state on create/join and again on every broadcast, so plain
 * waitFor() would hand back a stale snapshot and assert against the wrong moment.
 */
async function waitForState(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('playback_state', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.playback)) return msg;
  }
  throw new Error('Timed out waiting for matching playback_state');
}

test('a local-file URL without its descriptor is refused (spec 57 needs the real owner)', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url));
    send(owner.ws, 'playback_start', { roomId: 'room-local-file', url: LOCAL_URL, title: 'video.mp4' });
    const refused = await owner.waitFor('error');
    assert.equal(refused.payload.code, 'PLAYBACK_LOCAL_FILE_REQUIRED');

    send(owner.ws, 'playback_start', { roomId: 'room-local-file', url: LOCAL_URL, title: 'video.mp4', localFile: DESCRIPTOR });
    const started = await waitForState(owner, (p) => p.source?.localFile?.fileId === 'file-1');
    assert.equal(started.payload.playback.source.localFile.fileId, 'file-1');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('a local-file URL cannot enter the queue or suggestions', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url));
    send(owner.ws, 'playback_start', {
      roomId: 'room-local-file',
      url: 'https://example.com/ordinary.mp4',
      title: 'Обычное',
    });
    await waitForState(owner, (p) => p.source?.url === 'https://example.com/ordinary.mp4');
    await waitForState(guest, (p) => p.source?.url === 'https://example.com/ordinary.mp4');

    // queue_next would rebuild the source without a descriptor, so a queued local file would
    // survive its real owner leaving the room - refuse it at the door instead.
    send(owner.ws, 'playback_queue_add', { roomId: 'room-local-file', url: LOCAL_URL, title: 'Чужой файл' });
    assert.equal((await owner.waitFor('error')).payload.code, 'PLAYBACK_LOCAL_FILE_QUEUE');

    send(guest.ws, 'playback_suggest', { roomId: 'room-local-file', url: LOCAL_URL, title: 'Чужой файл' });
    assert.equal((await guest.waitFor('error')).payload.code, 'PLAYBACK_LOCAL_FILE_QUEUE');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('an ordinary URL still queues and suggests normally', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url));
    send(owner.ws, 'playback_start', { roomId: 'room-local-file', url: 'https://example.com/ordinary.mp4' });
    await waitForState(owner, (p) => p.source?.url === 'https://example.com/ordinary.mp4');
    await waitForState(guest, (p) => p.source?.url === 'https://example.com/ordinary.mp4');

    send(owner.ws, 'playback_queue_add', { roomId: 'room-local-file', url: 'https://example.com/next.mp4', title: 'Дальше' });
    const queued = await waitForState(owner, (p) => p.queue.length === 1);
    assert.equal(queued.payload.playback.queue[0].url, 'https://example.com/next.mp4');

    send(guest.ws, 'playback_suggest', { roomId: 'room-local-file', url: 'https://example.com/idea.mp4', title: 'Идея' });
    const suggested = await waitForState(guest, (p) => p.suggestions.length === 1);
    assert.equal(suggested.payload.playback.suggestions[0].url, 'https://example.com/idea.mp4');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
