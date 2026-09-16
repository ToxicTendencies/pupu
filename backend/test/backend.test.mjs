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

test('health endpoint and cryptographic protocol handshake work', async () => {
  const { server, port } = await start();
  const c = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    const health = await fetch(`http://127.0.0.1:${port}/health`).then((r) => r.json());
    assert.equal(health.ok, true);
    assert.equal(health.protocol.major, 1);
    const ack = await authenticate(c, makeIdentity(), 'session-0001');
    assert.equal(ack.type, 'hello_ack');
    assert(ack.payload.features.includes('installation-proof-v1'));

    send(c.ws, 'ping', {});
    const pong = await c.waitFor('pong');
    assert.equal(pong.type, 'pong');
  } finally {
    c.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('incompatible protocol is rejected before authentication', async () => {
  const { server, port } = await start();
  const c = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    await c.opened;
    c.ws.send(JSON.stringify({
      protocol: { major: 2, minor: 0 }, messageId: 'hello-bad', sentAtMs: Date.now(), type: 'hello', payload: {},
    }));
    const error = await c.waitFor('error');
    assert.equal(error.payload.code, 'PROTOCOL_ERROR');
  } finally {
    c.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('installation id cannot be claimed without its private key', async () => {
  const { server, port } = await start();
  const real = makeIdentity();
  const attacker = makeIdentity();
  const c = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    await c.opened;
    send(c.ws, 'hello', {
      installationId: real.installationId,
      sessionId: 'attacker-session',
      publicKey: attacker.publicKey,
    });
    const error = await c.waitFor('error');
    assert.equal(error.payload.code, 'IDENTITY_ID_MISMATCH');
  } finally {
    c.ws.close();
    server.close();
    await once(server, 'close');
  }
});
