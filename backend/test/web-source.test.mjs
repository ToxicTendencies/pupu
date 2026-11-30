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

async function waitForState(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('playback_state', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.playback)) return msg;
  }
  throw new Error('Timed out waiting for matching playback_state');
}

async function createRoom(url, roomId = 'room-web-source') {
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  await authenticate(owner, ownerIdentity, 'owner-web-sess');
  send(owner.ws, 'room_create', { roomId, participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  await authenticate(guest, guestIdentity, 'guest-web-sess');
  send(guest.ws, 'room_join', { roomId, participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');
  return { owner, guest, ownerIdentity, guestIdentity, roomId };
}

test('web-source feature flag is advertised', async () => {
  const { server, port } = await start();
  const client = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    const ack = await authenticate(client, makeIdentity(), 'feature-web-sess');
    assert(ack.payload.features.includes('web-source-v1'));
  } finally {
    client.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('a page source round-trips its render mode, and an absent one means MEDIA', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url));

    send(owner.ws, 'playback_start', {
      roomId: 'room-web-source',
      url: 'https://example.org/article',
      title: 'Сайт',
      render: 'PAGE',
    });
    const page = await waitForState(owner, (p) => p.source?.render === 'PAGE');
    assert.equal(page.payload.playback.source.render, 'PAGE');
    assert.equal(page.payload.playback.source.url, 'https://example.org/article');
    const seenByGuest = await waitForState(guest, (p) => p.source?.render === 'PAGE');
    assert.equal(seenByGuest.payload.playback.source.render, 'PAGE');

    send(owner.ws, 'playback_start', { roomId: 'room-web-source', url: 'https://example.org/other' });
    const plain = await waitForState(owner, (p) => p.source?.url === 'https://example.org/other');
    assert.equal(plain.payload.playback.source.render, 'MEDIA');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('an unknown render mode is refused', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoom(url));
    send(owner.ws, 'playback_start', {
      roomId: 'room-web-source',
      url: 'https://example.org/',
      render: 'CANVAS',
    });
    const refused = await owner.waitFor('error');
    assert.equal(refused.payload.code, 'PLAYBACK_RENDER_INVALID');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('p2p_want resolves a page source by its source id', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoom(url));
    send(owner.ws, 'playback_start', {
      roomId: 'room-web-source',
      url: 'https://example.org/',
      render: 'PAGE',
    });
    const started = await waitForState(owner, (p) => p.source?.render === 'PAGE');
    const sourceId = started.payload.playback.source.id;

    // The page has no localFile descriptor, so the stream id is the source id.
    send(guest.ws, 'p2p_want', { roomId: 'room-web-source', fileId: sourceId });
    const want = await owner.waitFor('p2p_want');
    assert.equal(want.payload.fromInstallationId, guestIdentity.installationId);
    assert.equal(want.payload.fileId, sourceId);

    send(guest.ws, 'p2p_want', { roomId: 'room-web-source', fileId: 'not-a-source' });
    assert.equal((await guest.waitFor('error')).payload.code, 'SOURCE_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
