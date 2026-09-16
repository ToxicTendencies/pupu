import { createHash, createPublicKey, randomBytes, verify } from 'node:crypto';

export const AUTH_SCHEME = 'pupu-watch-auth-v1';
export const AUTH_CHALLENGE_TTL_MS = 15_000;

export function createAuthChallenge(nowMs = Date.now()) {
  return {
    nonce: randomBytes(32).toString('base64url'),
    createdAtMs: nowMs,
  };
}

export function installationIdForPublicKey(publicKeyDer) {
  return `i_${createHash('sha256').update(publicKeyDer).digest('base64url')}`;
}

export function authenticationMaterial(nonce, installationId, sessionId) {
  return Buffer.from(`${AUTH_SCHEME}\n${nonce}\n${installationId}\n${sessionId}`, 'utf8');
}

export function validateHelloIdentity({ installationId, sessionId, publicKey }) {
  if (!isId(installationId) || !isId(sessionId) || typeof publicKey !== 'string' || publicKey.length < 20 || publicKey.length > 1024) {
    return { ok: false, code: 'BAD_IDENTITY', message: 'invalid installation identity' };
  }
  try {
    const publicKeyDer = Buffer.from(publicKey, 'base64url');
    const key = createPublicKey({ key: publicKeyDer, format: 'der', type: 'spki' });
    if (key.asymmetricKeyType !== 'ec') return { ok: false, code: 'BAD_IDENTITY_KEY', message: 'unsupported identity key' };
    const details = key.asymmetricKeyDetails ?? {};
    if (details.namedCurve && !['prime256v1', 'P-256'].includes(details.namedCurve)) {
      return { ok: false, code: 'BAD_IDENTITY_KEY', message: 'unsupported identity curve' };
    }
    if (installationIdForPublicKey(publicKeyDer) !== installationId) {
      return { ok: false, code: 'IDENTITY_ID_MISMATCH', message: 'installationId does not match public key' };
    }
    return { ok: true, publicKeyObject: key };
  } catch {
    return { ok: false, code: 'BAD_IDENTITY_KEY', message: 'invalid public key' };
  }
}

export function verifyAuthProof({ publicKeyObject, nonce, installationId, sessionId, signature }) {
  try {
    if (typeof signature !== 'string' || signature.length < 20 || signature.length > 512) return false;
    return verify(
      'sha256',
      authenticationMaterial(nonce, installationId, sessionId),
      publicKeyObject,
      Buffer.from(signature, 'base64url'),
    );
  } catch {
    return false;
  }
}

function isId(value) {
  return typeof value === 'string' && value.length >= 8 && value.length <= 128;
}
