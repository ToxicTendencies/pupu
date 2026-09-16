import crypto from 'node:crypto';
import { RoomRuleViolation } from './room-engine.mjs';

export const PASSWORD_ITERATIONS = 210_000;

export function createPasswordVerifier(password, iterations = PASSWORD_ITERATIONS) {
  if (typeof password !== 'string' || password.length < 1 || password.length > 256) {
    throw new RoomRuleViolation('BAD_PASSWORD_VALUE', 'Invalid room password');
  }
  const salt = crypto.randomBytes(16);
  const hash = crypto.pbkdf2Sync(password, salt, iterations, 32, 'sha256');
  return {
    saltBase64Url: salt.toString('base64url'),
    hashBase64Url: hash.toString('base64url'),
    iterations,
  };
}

export function verifyPassword(password, verifier) {
  if (typeof password !== 'string' || !verifier) return false;
  try {
    const salt = Buffer.from(verifier.saltBase64Url, 'base64url');
    const expected = Buffer.from(verifier.hashBase64Url, 'base64url');
    const actual = crypto.pbkdf2Sync(password, salt, verifier.iterations, expected.length, 'sha256');
    return expected.length === actual.length && crypto.timingSafeEqual(expected, actual);
  } catch { return false; }
}

export function createInviteToken() { return crypto.randomBytes(24).toString('base64url'); }
export function hashInviteToken(token) { return crypto.createHash('sha256').update(String(token)).digest('base64url'); }

export function evaluateAdmission({ state, admission, candidate, password, inviteToken }) {
  if (state.bannedInstallations.includes(candidate.installationId)) {
    throw new RoomRuleViolation('BANNED', 'Installation is banned in this room');
  }
  if (state.settings.passwordRequired) {
    if (typeof password !== 'string' || password.length === 0) {
      throw new RoomRuleViolation('PASSWORD_REQUIRED', 'Room password is required');
    }
    if (!verifyPassword(password, admission.passwordVerifier)) {
      throw new RoomRuleViolation('BAD_PASSWORD', 'Incorrect room password');
    }
  }
  if (state.settings.accessMode === 'CLOSED') {
    if (typeof inviteToken !== 'string' || inviteToken.length === 0) {
      throw new RoomRuleViolation('ROOM_CLOSED', 'Closed room requires an invitation');
    }
    if (!admission.inviteTokenHashes.has(hashInviteToken(inviteToken))) {
      throw new RoomRuleViolation('INVALID_INVITE', 'Invalid room invitation');
    }
  }
  return state.settings.manualApproval ? 'PENDING' : 'ADMIT';
}
