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

async function waitForChatMessage(client, predicate, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const msg = await client.waitFor('chat_message', Math.max(50, deadline - Date.now())).catch(() => null);
    if (msg && predicate(msg.payload.message)) return msg;
  }
  throw new Error('Timed out waiting for matching chat_message');
}

async function createRoomWithGuest(url) {
  const ownerIdentity = makeIdentity();
  const guestIdentity = makeIdentity();
  const owner = createClient(url);
  const guest = createClient(url);
  await authenticate(owner, ownerIdentity, 'reaction-owner-sess');
  send(owner.ws, 'room_create', { roomId: 'room-reactions', participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  await authenticate(guest, guestIdentity, 'reaction-guest-sess');
  send(guest.ws, 'room_join', { roomId: 'room-reactions', participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');
  return { owner, guest };
}

test('reactions broadcast, stay out of history, and honour permission + rate (§126/§77)', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url));

    // 1. Round trip: everyone in the room gets it, stamped by the SERVER (nickname/id).
    send(owner.ws, 'reaction', { roomId: 'room-reactions', emoji: '🔥' });
    const mine = await owner.waitFor('reaction');
    const theirs = await guest.waitFor('reaction');
    assert.equal(mine.payload.emoji, '🔥');
    assert.equal(mine.payload.nickname, 'Owner');
    assert.equal(theirs.payload.emoji, '🔥');
    assert.equal(typeof theirs.payload.installationId, 'string');
    assert.equal(theirs.payload.roomId, 'room-reactions');

    // 2. §77 «ограничить частоту» (v1: one per second per connection) — the second inside
    //    the window is refused with a human code.
    send(owner.ws, 'reaction', { roomId: 'room-reactions', emoji: '👍' });
    const rate = await owner.waitFor('error');
    assert.equal(rate.payload.code, 'REACTIONS_RATE');

    // 3. Garbage never goes anywhere (validation runs BEFORE the rate window is spent).
    send(guest.ws, 'reaction', { roomId: 'room-reactions', emoji: '   ' });
    const invalid = await guest.waitFor('error');
    assert.equal(invalid.payload.code, 'REACTIONS_INVALID');

    // 4. After the window passes the same sender works again — the limit is a rate, not a ban.
    await new Promise((resolve) => setTimeout(resolve, 1_100));
    send(owner.ws, 'reaction', { roomId: 'room-reactions', emoji: '🙂' });
    const second = await owner.waitFor('reaction');
    assert.equal(second.payload.emoji, '🙂');

    // 5. Ephemerality: a reaction must NEVER reach the chat history (unlike chat_send).
    send(owner.ws, 'chat_send', { roomId: 'room-reactions', kind: 'text', text: 'после реакции' });
    const chatMsg = await waitForChatMessage(owner, (m) => m.text === 'после реакции');
    send(owner.ws, 'chat_history_request', { roomId: 'room-reactions' });
    const history = await owner.waitFor('chat_history');
    const messages = history.payload.messages ?? [];
    assert(
      messages.some((m) => m.text === 'после реакции'),
      'the chat line must be in history',
    );
    assert(
      !messages.some((m) => (m.text ?? '').includes('🔥') || (m.text ?? '').includes('🙂')),
      'reactions must not be stored in history, got ' + JSON.stringify(messages.map((m) => m.text)),
    );

    // 6. §77 «отключить полностью»: the existing REACTIONS right gates the sender (§77
    //    «запретить отдельному участнику» rides the individual permission — same code path).
    send(owner.ws, 'room_command', {
      roomId: 'room-reactions',
      command: { type: 'set_default_permission', permission: 'REACTIONS', allowed: false },
    });
    await owner.waitFor('room_command_ack');
    for (let i = 0; i < 10; i++) {
      const snap = await guest.waitFor('room_snapshot').catch(() => null);
      if (snap && snap.payload.room.permissions.defaults.REACTIONS === false) break;
    }
    send(guest.ws, 'reaction', { roomId: 'room-reactions', emoji: '🔥' });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'REACTIONS_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
