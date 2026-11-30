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

async function waitForSource(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('playback_state', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.playback)) return msg;
  }
  throw new Error('Timed out waiting for matching playback_state');
}

async function createRoomWithLocalFile(url, roomId = 'room-p2p') {
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  await authenticate(owner, ownerIdentity, 'owner-p2p-sess');
  send(owner.ws, 'room_create', { roomId, participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  await authenticate(guest, guestIdentity, 'guest-p2p-sess');
  send(guest.ws, 'room_join', { roomId, participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');

  send(owner.ws, 'playback_start', {
    roomId,
    url: 'http://192.168.1.5:49152/pupu-file/token-1',
    title: 'video.mp4',
    localFile: { fileId: 'file-1', name: 'video.mp4', sizeBytes: 1234, mime: 'video/mp4' },
  });
  await waitForSource(owner, (p) => p.source?.localFile?.fileId === 'file-1');
  await waitForSource(guest, (p) => p.source?.localFile?.fileId === 'file-1');
  return { owner, guest, ownerIdentity, guestIdentity, roomId };
}

test('p2p and local-file feature flags are advertised', async () => {
  const { server, port } = await start();
  const client = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    const ack = await authenticate(client, makeIdentity(), 'feature-p2p-session');
    assert(ack.payload.features.includes('p2p-v1'));
    assert(ack.payload.features.includes('local-file-v1'));
  } finally {
    client.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('p2p_want is resolved against the authoritative local file source', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoomWithLocalFile(url));

    send(guest.ws, 'p2p_want', { roomId: 'room-p2p', fileId: 'file-1' });
    const want = await owner.waitFor('p2p_want');
    assert.equal(want.payload.fromInstallationId, guestIdentity.installationId);
    assert.equal(want.payload.fileId, 'file-1');
    assert.equal(want.payload.roomId, 'room-p2p');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('offer/answer/candidate/closed are relayed between the two peers only', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let ownerIdentity; let guestIdentity;
  try {
    ({ owner, guest, ownerIdentity, guestIdentity } = await createRoomWithLocalFile(url));

    send(guest.ws, 'p2p_offer', {
      roomId: 'room-p2p',
      toInstallationId: ownerIdentity.installationId,
      sdp: 'v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\n',
      evil: 'must not be forwarded',
    });
    const offer = await owner.waitFor('p2p_offer');
    assert.equal(offer.payload.fromInstallationId, guestIdentity.installationId);
    assert.equal(offer.payload.toInstallationId, undefined, 'addressing fields are not echoed back');
    assert.equal(offer.payload.sdp.startsWith('v=0'), true);
    assert.equal(offer.payload.evil, undefined, 'non-whitelisted fields must not pass the relay');

    send(owner.ws, 'p2p_answer', { roomId: 'room-p2p', toInstallationId: guestIdentity.installationId, sdp: 'v=0 answer' });
    const answer = await guest.waitFor('p2p_answer');
    assert.equal(answer.payload.fromInstallationId, ownerIdentity.installationId);
    assert.equal(answer.payload.sdp, 'v=0 answer');

    send(owner.ws, 'p2p_candidate', {
      roomId: 'room-p2p',
      toInstallationId: guestIdentity.installationId,
      candidate: { candidate: 'candidate:1 1 udp 2122252543 192.168.1.5 49152 typ host', sdpMid: '0' },
    });
    const candidate = await guest.waitFor('p2p_candidate');
    assert.equal(candidate.payload.candidate.sdpMid, '0');

    send(guest.ws, 'p2p_closed', { roomId: 'room-p2p', toInstallationId: ownerIdentity.installationId, reason: 'done' });
    const closed = await owner.waitFor('p2p_closed');
    assert.equal(closed.payload.reason, 'done');
    assert.equal(closed.payload.fromInstallationId, guestIdentity.installationId);
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('the relay refuses unknown files, unknown targets and self-signalling', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let guestIdentity;
  try {
    ({ owner, guest, guestIdentity } = await createRoomWithLocalFile(url));

    send(guest.ws, 'p2p_want', { roomId: 'room-p2p', fileId: 'not-the-source' });
    assert.equal((await guest.waitFor('error')).payload.code, 'SOURCE_REQUIRED');

    send(guest.ws, 'p2p_offer', { roomId: 'room-p2p', toInstallationId: 'i_does_not_exist', sdp: 'v=0' });
    assert.equal((await guest.waitFor('error')).payload.code, 'PARTICIPANT_NOT_FOUND');

    send(guest.ws, 'p2p_offer', { roomId: 'room-p2p', toInstallationId: guestIdentity.installationId, sdp: 'v=0' });
    assert.equal((await guest.waitFor('error')).payload.code, 'BAD_REQUEST');

    send(guest.ws, 'p2p_offer', { roomId: 'room-p2p', sdp: 'v=0' });
    assert.equal((await guest.waitFor('error')).payload.code, 'BAD_REQUEST');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('a connection outside the room cannot use the relay', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest; let outsider;
  try {
    ({ owner, guest } = await createRoomWithLocalFile(url));
    outsider = createClient(url);
    await authenticate(outsider, makeIdentity(), 'outsider-p2p-sess');

    send(outsider.ws, 'p2p_want', { roomId: 'room-p2p', fileId: 'file-1' });
    assert.equal((await outsider.waitFor('error')).payload.code, 'NOT_IN_ROOM');

    send(outsider.ws, 'p2p_offer', { roomId: 'room-p2p', toInstallationId: 'i_whatever', sdp: 'v=0' });
    assert.equal((await outsider.waitFor('error')).payload.code, 'NOT_IN_ROOM');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    outsider?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
