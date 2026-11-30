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
  await authenticate(owner, ownerIdentity, 'owner-sess');
  send(owner.ws, 'room_create', { roomId: 'room-chat', participantId: 'p-owner', nickname: 'Owner' });
  await owner.waitFor('room_created');
  await owner.waitFor('room_snapshot');
  await owner.waitFor('chat_history');
  await authenticate(guest, guestIdentity, 'guest-sess');
  send(guest.ws, 'room_join', { roomId: 'room-chat', participantId: 'p-guest', nickname: 'Guest' });
  await guest.waitFor('room_joined');
  await guest.waitFor('room_snapshot');
  await guest.waitFor('chat_history');
  return { owner, guest, ownerIdentity, guestIdentity };
}

test('chat feature flag is advertised', async () => {
  const { server, port } = await start();
  const client = createClient(`ws://127.0.0.1:${port}/ws`);
  try {
    const identity = makeIdentity();
    const ack = await authenticate(client, identity, 'feature-session-1');
    assert(ack.payload.features.includes('chat-v1'));
  } finally {
    client.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('text chat broadcasts to all room participants and is permission-gated', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url));

    send(owner.ws, 'chat_send', { roomId: 'room-chat', kind: 'text', text: 'Привет из чата!' });
    const ownerMsg = await waitForChatMessage(owner, (m) => m.kind === 'text' && m.text === 'Привет из чата!');
    const guestMsg = await waitForChatMessage(guest, (m) => m.id === ownerMsg.payload.message.id);
    assert.equal(ownerMsg.payload.message.authorNickname, 'Owner');

    send(owner.ws, 'room_command', { roomId: 'room-chat', command: { type: 'set_default_permission', permission: 'CHAT', allowed: false } });
    await owner.waitFor('room_command_ack');
    for (let i = 0; i < 10; i++) {
      const snap = await guest.waitFor('room_snapshot').catch(() => null);
      if (snap && snap.payload.room.permissions.defaults.CHAT === false) break;
    }

    send(guest.ws, 'chat_send', { roomId: 'room-chat', kind: 'text', text: 'не должно пройти' });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'CHAT_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('image chat requires SEND_IMAGES and validates payload', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url));

    send(owner.ws, 'chat_send', { roomId: 'room-chat', kind: 'image', imageUrl: 'https://example.com/pic.png', width: 800, height: 600 });
    const imgMsg = await waitForChatMessage(owner, (m) => m.kind === 'image');
    assert.equal(imgMsg.payload.message.imageUrl, 'https://example.com/pic.png');
    assert.equal(imgMsg.payload.message.width, 800);

    send(owner.ws, 'chat_send', { roomId: 'room-chat', kind: 'image', imageUrl: 'ftp://bad.example/x.png' });
    const bad = await owner.waitFor('error');
    assert.equal(bad.payload.code, 'CHAT_IMAGE_INVALID');

    send(owner.ws, 'room_command', { roomId: 'room-chat', command: { type: 'set_default_permission', permission: 'SEND_IMAGES', allowed: false } });
    await owner.waitFor('room_command_ack');
    for (let i = 0; i < 10; i++) {
      const snap = await guest.waitFor('room_snapshot').catch(() => null);
      if (snap && snap.payload.room.permissions.defaults.SEND_IMAGES === false) break;
    }
    send(guest.ws, 'chat_send', { roomId: 'room-chat', kind: 'image', imageUrl: 'https://example.com/no.png' });
    const denied = await guest.waitFor('error');
    assert.equal(denied.payload.code, 'SEND_IMAGES_REQUIRED');
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('chat history is delivered on join and resume', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    const ownerIdentity = makeIdentity();
    const guestIdentity = makeIdentity();
    owner = createClient(url);
    guest = createClient(url);
    await authenticate(owner, ownerIdentity, 'owner-sess');
    send(owner.ws, 'room_create', { roomId: 'room-chat', participantId: 'p-owner', nickname: 'Owner' });
    await owner.waitFor('room_created');
    await owner.waitFor('room_snapshot');
    await authenticate(guest, guestIdentity, 'guest-sess');
    send(guest.ws, 'room_join', { roomId: 'room-chat', participantId: 'p-guest', nickname: 'Guest' });
    await guest.waitFor('room_joined');
    await guest.waitFor('room_snapshot');

    send(owner.ws, 'chat_send', { roomId: 'room-chat', kind: 'text', text: 'сообщение до переподключения' });
    await waitForChatMessage(owner, (m) => m.kind === 'text' && m.text === 'сообщение до переподключения');
    await waitForChatMessage(guest, (m) => m.kind === 'text' && m.text === 'сообщение до переподключения');

    guest.ws.close();
    await new Promise((r) => setTimeout(r, 200));

    const rejoined = createClient(url);
    await authenticate(rejoined, guestIdentity, 'guest-sess-2');
    send(rejoined.ws, 'room_resume', { roomId: 'room-chat', participantId: 'p-guest' });
    await rejoined.waitFor('room_resumed');
    const history = await rejoined.waitFor('chat_history');
    assert(history.payload.messages.some((m) => m.kind === 'text' && m.text === 'сообщение до переподключения'));
    assert(history.payload.messages.some((m) => m.kind === 'system'));
    rejoined.ws.close();
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('chat_history_request returns current history to a member', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url));
    send(owner.ws, 'chat_send', { roomId: 'room-chat', kind: 'text', text: 'одно' });
    await waitForChatMessage(owner, (m) => m.kind === 'text' && m.text === 'одно');
    send(guest.ws, 'chat_send', { roomId: 'room-chat', kind: 'text', text: 'два' });
    await waitForChatMessage(guest, (m) => m.kind === 'text' && m.text === 'два');

    send(guest.ws, 'chat_history_request', { roomId: 'room-chat' });
    const history = await guest.waitFor('chat_history');
    const texts = history.payload.messages.filter((m) => m.kind === 'text').map((m) => m.text);
    assert(texts.includes('одно'));
    assert(texts.includes('два'));
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});

test('system messages are generated for join and kick', async () => {
  const { server, port } = await start();
  const url = `ws://127.0.0.1:${port}/ws`;
  let owner; let guest;
  try {
    ({ owner, guest } = await createRoomWithGuest(url));

    const joinedSystem = await waitForChatMessage(owner, (m) => m.kind === 'system' && m.text.includes('Guest'));
    assert(joinedSystem.payload.message.text.includes('Guest'));

    send(owner.ws, 'room_command', { roomId: 'room-chat', command: { type: 'kick', targetParticipantId: 'p-guest' } });
    await owner.waitFor('room_command_ack');
    const kickSystem = await waitForChatMessage(owner, (m) => m.kind === 'system' && m.text.includes('исключён'));
    assert(kickSystem.payload.message.text.includes('Guest'));
  } finally {
    owner?.ws.close();
    guest?.ws.close();
    server.close();
    await once(server, 'close');
  }
});
