import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRoomState, handleRoomCommand } from '../src/room-engine.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const fixture = JSON.parse(fs.readFileSync(path.resolve(here, '../../conformance/room-core-v1.json'), 'utf8'));

test('shared room-core conformance fixture', () => {
  assert.equal(fixture.version, 1);
  const o = fixture.owner;
  let state = createRoomState({
    roomId: fixture.roomId,
    owner: { id: o.participantId, installationId: o.installationId, sessionId: o.sessionId, nickname: o.nickname, joinedAtMs: o.joinedAtMs, presence: 'CONNECTED' },
    atMs: o.joinedAtMs,
  });
  fixture.steps.forEach((step, index) => {
    state = handleRoomCommand(state, step.command).state;
    assertExpected(state, step.expect, index);
  });
});

function assertExpected(state, expected, index) {
  const prefix = `step ${index}`;
  if ('lifecycle' in expected) assert.equal(state.lifecycle, expected.lifecycle, `${prefix} lifecycle`);
  if ('primaryOwnerInstallationId' in expected) assert.equal(state.primaryOwnerInstallationId, expected.primaryOwnerInstallationId, `${prefix} primary owner`);
  if ('temporaryOwnerInstallationId' in expected) assert.equal(state.temporaryOwnerInstallationId, expected.temporaryOwnerInstallationId, `${prefix} temporary owner`);
  if ('participantCount' in expected) assert.equal(Object.keys(state.participants).length, expected.participantCount, `${prefix} participant count`);
  if ('emptySinceMs' in expected) assert.equal(state.emptySinceMs, expected.emptySinceMs, `${prefix} emptySinceMs`);
  if ('bannedContains' in expected) assert.ok(state.bannedInstallations.includes(expected.bannedContains), `${prefix} bannedContains`);
  if ('bannedNotContains' in expected) assert.ok(!state.bannedInstallations.includes(expected.bannedNotContains), `${prefix} bannedNotContains`);
  for (const [key, value] of Object.entries(expected.settings ?? {})) assert.equal(state.settings[key], value, `${prefix} setting ${key}`);
  for (const [id, presence] of Object.entries(expected.presence ?? {})) assert.equal(state.participants[id]?.presence, presence, `${prefix} presence ${id}`);
  for (const [permission, allowed] of Object.entries(expected.defaultPermission ?? {})) assert.equal(state.permissions.defaults[permission], allowed, `${prefix} permission ${permission}`);
}
