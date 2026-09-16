import { createHash, generateKeyPairSync, sign } from 'node:crypto';
import { once } from 'node:events';

export function makeIdentity() {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const publicDer = publicKey.export({ type: 'spki', format: 'der' });
  const installationId = `i_${createHash('sha256').update(publicDer).digest('base64url')}`;
  return {
    installationId,
    publicKey: publicDer.toString('base64url'),
    privateKey,
  };
}

export function authMaterial(nonce, installationId, sessionId) {
  return Buffer.from(`pupu-watch-auth-v1\n${nonce}\n${installationId}\n${sessionId}`, 'utf8');
}

export function createClient(url) {
  const ws = new WebSocket(url);
  const opened = once(ws, 'open');
  const queue = [];
  const waiters = [];
  ws.addEventListener('message', (event) => {
    const msg = JSON.parse(event.data);
    const index = waiters.findIndex((w) => w.predicate(msg));
    if (index >= 0) waiters.splice(index, 1)[0].resolve(msg);
    else queue.push(msg);
  });
  const waitFor = (type, timeoutMs = 3000) => {
    const predicate = (msg) => msg.type === type;
    const found = queue.findIndex(predicate);
    if (found >= 0) return Promise.resolve(queue.splice(found, 1)[0]);
    return new Promise((resolve, reject) => {
      const waiter = { predicate, resolve: (v) => { clearTimeout(timer); resolve(v); } };
      const timer = setTimeout(() => {
        const i = waiters.indexOf(waiter);
        if (i >= 0) waiters.splice(i, 1);
        reject(new Error(`Timed out waiting for ${type}; queued=${queue.map((m) => m.type).join(',')}`));
      }, timeoutMs);
      waiters.push(waiter);
    });
  };
  return { ws, opened, waitFor };
}

export function send(ws, type, payload, messageId = crypto.randomUUID()) {
  ws.send(JSON.stringify({ protocol: { major: 1, minor: 0 }, messageId, sentAtMs: Date.now(), type, payload }));
  return messageId;
}

export async function authenticate(client, identity, sessionId) {
  await client.opened;
  send(client.ws, 'hello', {
    installationId: identity.installationId,
    sessionId,
    publicKey: identity.publicKey,
  });
  const challenge = await client.waitFor('hello_challenge');
  const signature = sign('sha256', authMaterial(challenge.payload.nonce, identity.installationId, sessionId), identity.privateKey).toString('base64url');
  send(client.ws, 'hello_proof', { signature });
  return client.waitFor('hello_ack');
}
