import crypto from 'node:crypto';
import { RoomRuleViolation } from './room-engine.mjs';

const FORMAT = 'pupu-room-recovery-v1';
const PREFIX = 'prc1';
const IV_BYTES = 12;
const TAG_BYTES = 16;
export const RECOVERY_CAPSULE_MAX_AGE_MS = 11 * 60 * 1000;

/**
 * Opaque client-carried persistence for Layero Free's stateless runtime.
 * The payload is encrypted and authenticated by a stable server-side secret,
 * so a client can store it but cannot read or modify room state/admission data.
 */
export class RecoveryCapsuleCodec {
  constructor({ secret, now = () => Date.now(), maxAgeMs = RECOVERY_CAPSULE_MAX_AGE_MS } = {}) {
    if (typeof secret !== 'string' || secret.length < 32) {
      throw new Error('Recovery capsule secret must be at least 32 characters');
    }
    this.key = crypto.createHash('sha256').update(`pupu-watch/recovery/v1\0${secret}`, 'utf8').digest();
    this.now = now;
    this.maxAgeMs = maxAgeMs;
  }

  seal(record) {
    validateRecord(record);
    const payload = Buffer.from(JSON.stringify({
      format: FORMAT,
      issuedAtMs: this.now(),
      room: record,
    }), 'utf8');
    const iv = crypto.randomBytes(IV_BYTES);
    const cipher = crypto.createCipheriv('aes-256-gcm', this.key, iv, { authTagLength: TAG_BYTES });
    cipher.setAAD(Buffer.from(PREFIX, 'utf8'));
    const ciphertext = Buffer.concat([cipher.update(payload), cipher.final()]);
    const tag = cipher.getAuthTag();
    return `${PREFIX}.${iv.toString('base64url')}.${ciphertext.toString('base64url')}.${tag.toString('base64url')}`;
  }

  open(capsule, expectedRoomId = null) {
    try {
      if (typeof capsule !== 'string' || capsule.length < 32 || capsule.length > 512 * 1024) {
        throw new Error('invalid capsule');
      }
      const parts = capsule.split('.');
      if (parts.length !== 4 || parts[0] !== PREFIX) throw new Error('invalid capsule format');
      const iv = Buffer.from(parts[1], 'base64url');
      const ciphertext = Buffer.from(parts[2], 'base64url');
      const tag = Buffer.from(parts[3], 'base64url');
      if (iv.length !== IV_BYTES || tag.length !== TAG_BYTES) throw new Error('invalid capsule crypto fields');
      const decipher = crypto.createDecipheriv('aes-256-gcm', this.key, iv, { authTagLength: TAG_BYTES });
      decipher.setAAD(Buffer.from(PREFIX, 'utf8'));
      decipher.setAuthTag(tag);
      const cleartext = Buffer.concat([decipher.update(ciphertext), decipher.final()]);
      const parsed = JSON.parse(cleartext.toString('utf8'));
      if (parsed?.format !== FORMAT || !Number.isFinite(parsed.issuedAtMs)) throw new Error('invalid capsule payload');
      const age = this.now() - parsed.issuedAtMs;
      if (age < -60_000 || age > this.maxAgeMs) {
        throw new RoomRuleViolation('RECOVERY_CAPSULE_EXPIRED', 'Room recovery data has expired');
      }
      validateRecord(parsed.room);
      if (expectedRoomId != null && parsed.room.state.id !== expectedRoomId) {
        throw new RoomRuleViolation('RECOVERY_ROOM_MISMATCH', 'Recovery data belongs to another room');
      }
      return { record: parsed.room, issuedAtMs: parsed.issuedAtMs };
    } catch (error) {
      if (error instanceof RoomRuleViolation) throw error;
      throw new RoomRuleViolation('INVALID_RECOVERY_CAPSULE', 'Room recovery data is invalid');
    }
  }
}

export function createRecoveryCodecFromEnvironment({ now = () => Date.now(), env = process.env } = {}) {
  const configured = env.PUPU_ROOM_RECOVERY_SECRET;
  if (typeof configured === 'string' && configured.length >= 32) {
    return { codec: new RecoveryCapsuleCodec({ secret: configured, now }), persistentAcrossRestarts: true };
  }
  // Development/test fallback only. A new key on restart intentionally makes old capsules invalid.
  const ephemeral = crypto.randomBytes(32).toString('base64url');
  return { codec: new RecoveryCapsuleCodec({ secret: ephemeral, now }), persistentAcrossRestarts: false };
}

function validateRecord(record) {
  if (!record || typeof record !== 'object' || Array.isArray(record)) throw new Error('invalid recovery record');
  const state = record.state;
  if (!state || typeof state !== 'object' || typeof state.id !== 'string' || !Number.isInteger(state.revision)) {
    throw new Error('invalid recovery room state');
  }
  const admission = record.admission;
  if (!admission || typeof admission !== 'object' || !Array.isArray(admission.inviteTokenHashes)) {
    throw new Error('invalid recovery admission state');
  }
}
