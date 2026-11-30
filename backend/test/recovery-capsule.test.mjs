import test from 'node:test';
import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createBackend } from '../src/main.mjs';
import { RecoveryCapsuleCodec } from '../src/recovery-capsule.mjs';
import { authenticate, createClient, makeIdentity, send } from './helpers.mjs';

const SECRET = 'test-recovery-secret-0123456789-abcdefghijklmnopqrstuvwxyz';

async function start(secret = SECRET) {
  const { server } = createBackend({ recoverySecret: secret });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return { server, port: server.address().port };
}

async function stop(server) {
  server.close();
  await once(server, 'close');
}

test('recovery capsule is opaque, authenticated and bound to room id', () => {
  let now = 1_000_000;
  const codec = new RecoveryCapsuleCodec({ secret: SECRET, now: () => now });
  const record = {
    state: { id: 'room-a', revision: 3 },
    admission: { passwordVerifier: null, inviteTokenHashes: [] },
  };
  const capsule = codec.seal(record);
  assert.match(capsule, /^prc1\./);
  assert(!capsule.includes('room-a'));
  assert.equal(codec.open(capsule, 'room-a').record.state.revision, 3);
  const parts = capsule.split('.');
  const changed = parts[3][0] === 'A' ? 'B' : 'A';
  const tampered = [parts[0], parts[1], parts[2], changed + parts[3].slice(1)].join('.');
  assert.throws(() => codec.open(tampered, 'room-a'), /invalid/i);
  assert.throws(() => codec.open(capsule, 'room-b'), /another room/i);
  now += 12 * 60 * 1000;
  assert.throws(() => codec.open(capsule, 'room-a'), /expired/i);
});

test('empty room can be restored after backend restart from client-carried capsule', async () => {
  const identity = makeIdentity();
  const first = await start();
  const firstClient = createClient(`ws://127.0.0.1:${first.port}/ws`);
  let capsule;
  try {
    await authenticate(firstClient, identity, 'session-one');
    send(firstClient.ws, 'room_create', {
      roomId: 'recover-empty-room', participantId: 'owner-one', nickname: 'Owner',
      settings: { name: 'Recover me', visibility: 'HIDDEN', accessMode: 'OPEN', passwordRequired: true, manualApproval: false },
      password: 'secret-password',
      permissions: { CHAT: true, SCREEN_SHARE: true },
    });
    await firstClient.waitFor('room_created');
    const initial = await firstClient.waitFor('room_snapshot');
    assert.equal(typeof initial.payload.recoveryCapsule, 'string');

    send(firstClient.ws, 'room_leave', { roomId: 'recover-empty-room', participantId: 'owner-one' });
    const left = await firstClient.waitFor('room_left');
    capsule = left.payload.recoveryCapsule;
    assert.equal(typeof capsule, 'string');
  } finally {
    firstClient.ws.close();
    await stop(first.server);
  }

  const second = await start();
  const returning = createClient(`ws://127.0.0.1:${second.port}/ws`);
  try {
    await authenticate(returning, identity, 'session-two');
    send(returning.ws, 'room_join', {
      roomId: 'recover-empty-room', participantId: 'owner-two', nickname: 'Owner',
      password: 'secret-password', recoveryCapsule: capsule,
    });
    await returning.waitFor('room_joined');
    const snapshot = await returning.waitFor('room_snapshot');
    assert.equal(snapshot.payload.room.settings.name, 'Recover me');
    assert.equal(snapshot.payload.room.lifecycle, 'ACTIVE');
    assert.equal(snapshot.payload.room.primaryOwnerInstallationId, identity.installationId);
    assert.equal(snapshot.payload.room.permissions.defaults.SCREEN_SHARE, true);
    assert.equal(snapshot.payload.room.participants['owner-two'].installationId, identity.installationId);
  } finally {
    returning.ws.close();
    await stop(second.server);
  }
});

test('connected participant can resume after backend process restart using capsule', async () => {
  const identity = makeIdentity();
  const first = await start();
  const c1 = createClient(`ws://127.0.0.1:${first.port}/ws`);
  let capsule;
  try {
    await authenticate(c1, identity, 'resume-session-one');
    send(c1.ws, 'room_create', { roomId: 'recover-active-room', participantId: 'owner', nickname: 'Owner' });
    await c1.waitFor('room_created');
    const snapshot = await c1.waitFor('room_snapshot');
    capsule = snapshot.payload.recoveryCapsule;
  } finally {
    c1.ws.close();
    await stop(first.server);
  }

  const second = await start();
  const c2 = createClient(`ws://127.0.0.1:${second.port}/ws`);
  try {
    await authenticate(c2, identity, 'resume-session-two');
    send(c2.ws, 'room_resume', {
      roomId: 'recover-active-room', participantId: 'owner', recoveryCapsule: capsule,
    });
    await c2.waitFor('room_resumed');
    const snapshot = await c2.waitFor('room_snapshot');
    assert.equal(snapshot.payload.room.participants.owner.presence, 'CONNECTED');
    assert.equal(snapshot.payload.room.participants.owner.sessionId, 'resume-session-two');
  } finally {
    c2.ws.close();
    await stop(second.server);
  }
});
