import crypto from 'node:crypto';

const MAX_MESSAGES = 200;
const MAX_TEXT_LENGTH = 2_000;
const MAX_IMAGE_DATA_URL_LENGTH = 180_000;
const MAX_IMAGE_URL_LENGTH = 2_048;

export class ChatStore {
  #rooms = new Map();

  history(roomId) {
    return [...(this.#rooms.get(roomId) ?? [])];
  }

  append(roomId, message) {
    let list = this.#rooms.get(roomId);
    if (!list) {
      list = [];
      this.#rooms.set(roomId, list);
    }
    list.push(message);
    if (list.length > MAX_MESSAGES) list.splice(0, list.length - MAX_MESSAGES);
    return message;
  }

  clear(roomId) {
    this.#rooms.delete(roomId);
  }

  createText({ roomId, installationId, nickname, text, atMs = Date.now() }) {
    const normalized = typeof text === 'string' ? text.trim() : '';
    if (normalized.length < 1 || normalized.length > MAX_TEXT_LENGTH) {
      throw new ChatValidationError('CHAT_TEXT_INVALID', 'Chat text must be 1..2000 characters');
    }
    return {
      id: crypto.randomUUID(),
      roomId,
      kind: 'text',
      authorInstallationId: installationId,
      authorNickname: nickname,
      atMs,
      text: normalized,
    };
  }

  createImage({ roomId, installationId, nickname, imageUrl, width = null, height = null, atMs = Date.now() }) {
    if (typeof imageUrl !== 'string' || imageUrl.length < 1) {
      throw new ChatValidationError('CHAT_IMAGE_INVALID', 'Image reference is required');
    }
    const isData = imageUrl.startsWith('data:image/');
    const isHttp = /^https?:\/\//i.test(imageUrl);
    if (isData) {
      if (imageUrl.length > MAX_IMAGE_DATA_URL_LENGTH) {
        throw new ChatValidationError('CHAT_IMAGE_TOO_LARGE', 'Inline image exceeds 180 KB limit');
      }
    } else if (isHttp) {
      if (imageUrl.length > MAX_IMAGE_URL_LENGTH) {
        throw new ChatValidationError('CHAT_IMAGE_INVALID', 'Image URL is too long');
      }
    } else {
      throw new ChatValidationError('CHAT_IMAGE_INVALID', 'Image must be http(s) URL or data:image URI');
    }
    return {
      id: crypto.randomUUID(),
      roomId,
      kind: 'image',
      authorInstallationId: installationId,
      authorNickname: nickname,
      atMs,
      imageUrl,
      width: normalizeDimension(width),
      height: normalizeDimension(height),
    };
  }

  createSystem({ roomId, text, atMs = Date.now() }) {
    const normalized = typeof text === 'string' ? text.trim() : '';
    if (normalized.length < 1 || normalized.length > MAX_TEXT_LENGTH) {
      throw new ChatValidationError('CHAT_TEXT_INVALID', 'System message text is invalid');
    }
    return {
      id: crypto.randomUUID(),
      roomId,
      kind: 'system',
      authorInstallationId: null,
      authorNickname: null,
      atMs,
      text: normalized,
    };
  }
}

export class ChatValidationError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

function normalizeDimension(value) {
  if (!Number.isInteger(value) || value < 1 || value > 10_000) return null;
  return value;
}

export function requireChatPermission(state, installationId, permission) {
  const role = installationId === state.primaryOwnerInstallationId || installationId === state.temporaryOwnerInstallationId
    ? 'OWNER' : 'PARTICIPANT';
  if (role === 'OWNER') return;
  const allowed = state.permissions.individual[installationId]?.[permission] ?? state.permissions.defaults[permission];
  if (!allowed) throw new ChatValidationError(`${permission}_REQUIRED`, `${permission} permission required`);
}
