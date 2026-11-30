export const PROTOCOL = Object.freeze({ major: 1, minor: 8 });
export const MAX_MESSAGE_BYTES = 256 * 1024;

export function isProtocolCompatible(version) {
  return Boolean(version) && Number.isInteger(version.major) && version.major === PROTOCOL.major;
}

export function envelope(type, payload, messageId = crypto.randomUUID()) {
  return {
    protocol: PROTOCOL,
    messageId,
    sentAtMs: Date.now(),
    type,
    payload,
  };
}

export function validateEnvelope(value) {
  if (!value || typeof value !== 'object') return 'message must be an object';
  if (!isProtocolCompatible(value.protocol)) return 'incompatible protocol major version';
  if (typeof value.messageId !== 'string' || value.messageId.length < 1 || value.messageId.length > 128) return 'invalid messageId';
  if (!Number.isFinite(value.sentAtMs)) return 'invalid sentAtMs';
  if (typeof value.type !== 'string' || value.type.length < 1 || value.type.length > 64) return 'invalid type';
  return null;
}
