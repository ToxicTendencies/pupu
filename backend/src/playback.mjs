import crypto from 'node:crypto';

const MAX_URL_LENGTH = 2_048;
const MAX_TITLE_LENGTH = 200;
const MAX_QUEUE_ITEMS = 100;
const MAX_SUGGESTIONS = 50;
const MIN_RATE = 0.25;
const MAX_RATE = 4.0;
const MAX_LOCAL_FILE_ID = 200;
const MAX_LOCAL_FILE_MIME = 100;

export class PlaybackValidationError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

export function validatePlaybackUrl(url) {
  const normalized = typeof url === 'string' ? url.trim() : '';
  if (normalized.length < 1 || normalized.length > MAX_URL_LENGTH) {
    throw new PlaybackValidationError('PLAYBACK_URL_INVALID', `Playback URL must be 1..${MAX_URL_LENGTH} characters`);
  }
  if (!/^https?:\/\//i.test(normalized)) {
    throw new PlaybackValidationError('PLAYBACK_URL_INVALID', 'Playback URL must be http(s)');
  }
  return normalized;
}

export function validatePlaybackTitle(title) {
  if (title == null) return null;
  const normalized = typeof title === 'string' ? title.trim() : '';
  if (normalized.length === 0) return null;
  if (normalized.length > MAX_TITLE_LENGTH) {
    throw new PlaybackValidationError('PLAYBACK_TITLE_INVALID', `Title must be at most ${MAX_TITLE_LENGTH} characters`);
  }
  return normalized;
}

/** True for a URL served straight from another participant's device (master-spec §121). */
export function isLocalFileUrl(url) {
  return typeof url === 'string' && /\/\/[^/]+\/pupu-file\//.test(url);
}

/**
 * A local-file URL only exists because some participant is serving their own file. Publishing it
 * without its descriptor would hide the real owner from §57, which closes the source exactly when
 * that owner leaves the room.
 */
export function requireLocalFileDescriptor(url, localFile) {
  if (isLocalFileUrl(url) && localFile == null) {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_REQUIRED', 'Local file URL must carry its descriptor');
  }
  return url;
}

/** Queue items and suggestions cannot carry a descriptor, so they cannot carry such a URL. */
export function rejectLocalFileUrl(url) {
  if (isLocalFileUrl(url)) {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_QUEUE', 'A shared local file cannot be queued or suggested');
  }
  return url;
}

function validatePlayableUrl(url) {
  return rejectLocalFileUrl(validatePlaybackUrl(url));
}

/** How a source is shown: played as media, or rendered as a page (spec §122, protocol 1.8). */
export function validateRender(render) {
  if (render === undefined || render === null || render === '') return 'MEDIA';
  if (typeof render !== 'string') {
    throw new PlaybackValidationError('PLAYBACK_RENDER_INVALID', 'Render mode must be MEDIA or PAGE');
  }
  const normalized = render.trim().toUpperCase();
  if (normalized !== 'MEDIA' && normalized !== 'PAGE') {
    throw new PlaybackValidationError('PLAYBACK_RENDER_INVALID', 'Render mode must be MEDIA or PAGE');
  }
  return normalized;
}

export function validateLocalFile(share) {
  if (share == null) return null;
  if (typeof share !== 'object') {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_INVALID', 'Local file descriptor must be an object');
  }
  const fileId = typeof share.fileId === 'string' ? share.fileId.trim() : '';
  const name = typeof share.name === 'string' ? share.name.trim() : '';
  const mime = typeof share.mime === 'string' ? share.mime.trim().toLowerCase() : '';
  if (fileId.length < 1 || fileId.length > MAX_LOCAL_FILE_ID) {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_INVALID', `Local file id must be 1..${MAX_LOCAL_FILE_ID} characters`);
  }
  if (name.length < 1 || name.length > MAX_TITLE_LENGTH) {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_INVALID', `Local file name must be 1..${MAX_TITLE_LENGTH} characters`);
  }
  if (!Number.isInteger(share.sizeBytes) || share.sizeBytes < 0) {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_INVALID', 'Local file size must be an integer >= 0');
  }
  if (mime.length < 3 || mime.length > MAX_LOCAL_FILE_MIME || !/^[a-z0-9][a-z0-9!#$&^_.+-]*\/[a-z0-9][a-z0-9!#$&^_.+-]*$/.test(mime)) {
    throw new PlaybackValidationError('PLAYBACK_LOCAL_FILE_INVALID', 'Local file mime must be a type/subtype pair');
  }
  return { fileId, name, sizeBytes: share.sizeBytes, mime };
}

export function validateRate(rate) {
  if (typeof rate !== 'number' || !Number.isFinite(rate) || rate < MIN_RATE || rate > MAX_RATE) {
    throw new PlaybackValidationError('PLAYBACK_RATE_INVALID', `Rate must be ${MIN_RATE}..${MAX_RATE}`);
  }
  return rate;
}

export function validatePosition(positionMs) {
  if (!Number.isInteger(positionMs) || positionMs < 0) {
    throw new PlaybackValidationError('PLAYBACK_POSITION_INVALID', 'Position must be an integer >= 0');
  }
  return positionMs;
}

export function currentPositionMs(source, serverNowMs) {
  if (!source.playing) return source.positionMs;
  const elapsed = Math.floor((serverNowMs - source.anchorAtMs) * source.rate);
  return Math.max(0, source.positionMs + elapsed);
}

export function requirePlaybackPermission(state, installationId, permission) {
  const role = installationId === state.primaryOwnerInstallationId || installationId === state.temporaryOwnerInstallationId
    ? 'OWNER' : 'PARTICIPANT';
  if (role === 'OWNER') return;
  const allowed = state.permissions.individual[installationId]?.[permission] ?? state.permissions.defaults[permission];
  if (!allowed) throw new PlaybackValidationError(`${permission}_REQUIRED`, `${permission} permission required`);
}

/** Authoritative per-room playback state machine. Mirrors core PlaybackRoom. */
export class PlaybackRoom {
  #source = null;
  #queue = [];
  #suggestions = [];
  #now;

  constructor({ now = () => Date.now() } = {}) {
    this.#now = now;
  }

  snapshot() {
    return {
      source: this.#source ? { ...this.#source } : null,
      queue: this.#queue.map((item) => ({ ...item })),
      suggestions: this.#suggestions.map((item) => ({ ...item })),
      serverTimeMs: this.#now(),
    };
  }

  clear() {
    this.#source = null;
    this.#queue = [];
    this.#suggestions = [];
  }

  start(state, installationId, nickname, url, title, atMs = this.#now(), localFile = null, render = 'MEDIA') {
    requirePlaybackPermission(state, installationId, 'SERVICE_VIDEO');
    // A local-file URL is legal here, but only together with its descriptor (§57).
    const normalizedUrl = requireLocalFileDescriptor(validatePlaybackUrl(url), localFile);
    this.#source = {
      id: crypto.randomUUID(),
      url: normalizedUrl,
      title: validatePlaybackTitle(title),
      ownerInstallationId: installationId,
      ownerNickname: nickname,
      state: 'ACTIVE',
      playing: true,
      positionMs: 0,
      anchorAtMs: atMs,
      rate: 1.0,
      startedAtMs: atMs,
      localFile: validateLocalFile(localFile),
      render: validateRender(render),
    };
    return this.snapshot();
  }

  command(state, installationId, action, { positionMs = null, rate = null, atMs = this.#now() } = {}) {
    const current = this.#requireSource();
    // play/pause/seek/rate are open to every room participant: watch-together means any viewer
    // can pause or seek and everyone follows (stop/queue/transfer stay owner-gated below).
    this.#source = { ...current };
    switch (action) {
      // play/pause carry the owner's real player position when provided: the owner's player is
      // the ground truth at the moment of the press, while server-side extrapolation can be off
      // by buffering/drift and used to make every pause seek other viewers backwards. Absent
      // positionMs keeps the old extrapolation.
      case 'play':
        this.#source.playing = true;
        this.#source.positionMs = positionMs == null
          ? currentPositionMs(current, atMs)
          : validatePosition(positionMs);
        this.#source.anchorAtMs = atMs;
        if (this.#source.state === 'ORPHANED') this.#source.state = 'ACTIVE';
        break;
      case 'pause':
        this.#source.playing = false;
        this.#source.positionMs = positionMs == null
          ? currentPositionMs(current, atMs)
          : validatePosition(positionMs);
        break;
      case 'seek':
        this.#source.positionMs = validatePosition(positionMs);
        this.#source.anchorAtMs = atMs;
        break;
      case 'rate':
        this.#source.rate = validateRate(rate);
        this.#source.positionMs = currentPositionMs(current, atMs);
        this.#source.anchorAtMs = atMs;
        break;
      default:
        throw new PlaybackValidationError('PLAYBACK_ACTION_INVALID', `Unknown playback action: ${action}`);
    }
    return this.snapshot();
  }

  stop(state, installationId, atMs = this.#now()) {
    const current = this.#requireSource();
    const isSourceOwner = installationId === current.ownerInstallationId;
    const isRoomOwner = installationId === state.primaryOwnerInstallationId || installationId === state.temporaryOwnerInstallationId;
    if (!isSourceOwner && !isRoomOwner) {
      throw new PlaybackValidationError('SOURCE_OWNER_REQUIRED', 'Only the source owner or room owner can stop the source');
    }
    this.#source = null;
    return this.snapshot();
  }

  claim(installationId, nickname, atMs = this.#now()) {
    const current = this.#requireSource();
    if (installationId === current.ownerInstallationId && current.state !== 'ORPHANED') return this.snapshot();
    if (current.state !== 'ORPHANED') {
      throw new PlaybackValidationError('SOURCE_BUSY', 'The source already has an owner');
    }
    this.#source = {
      ...current,
      ownerInstallationId: installationId,
      ownerNickname: nickname,
      state: 'ACTIVE',
      positionMs: currentPositionMs(current, atMs),
      anchorAtMs: atMs,
    };
    return this.snapshot();
  }

  transfer(installationId, targetInstallationId, targetNickname) {
    const current = this.#requireSource();
    if (installationId !== current.ownerInstallationId) {
      throw new PlaybackValidationError('SOURCE_OWNER_REQUIRED', 'Only the source owner can transfer control');
    }
    if (targetInstallationId === current.ownerInstallationId) return this.snapshot();
    this.#source = { ...current, ownerInstallationId: targetInstallationId, ownerNickname: targetNickname };
    return this.snapshot();
  }

  queueAdd(state, installationId, url, title, atMs = this.#now()) {
    const current = this.#requireSource();
    if (installationId !== current.ownerInstallationId) {
      requirePlaybackPermission(state, installationId, 'ADD_TO_QUEUE');
    }
    if (this.#queue.length >= MAX_QUEUE_ITEMS) {
      throw new PlaybackValidationError('PLAYBACK_QUEUE_FULL', 'Queue is full');
    }
    this.#queue.push({
      id: crypto.randomUUID(),
      url: validatePlayableUrl(url),
      title: validatePlaybackTitle(title),
      addedByInstallationId: installationId,
      addedAtMs: atMs,
    });
    return this.snapshot();
  }

  queueRemove(installationId, queueItemId) {
    this.#requireSource();
    this.#requireControl(installationId);
    const index = this.#queue.findIndex((item) => item.id === queueItemId);
    if (index < 0) throw new PlaybackValidationError('QUEUE_ITEM_REQUIRED', 'Queue item not found');
    this.#queue.splice(index, 1);
    return this.snapshot();
  }

  queueMove(installationId, queueItemId, toIndex) {
    this.#requireSource();
    this.#requireControl(installationId);
    if (!Number.isInteger(toIndex) || toIndex < 0 || toIndex >= this.#queue.length) {
      throw new PlaybackValidationError('QUEUE_ITEM_REQUIRED', 'Queue index is out of range');
    }
    const index = this.#queue.findIndex((item) => item.id === queueItemId);
    if (index < 0) throw new PlaybackValidationError('QUEUE_ITEM_REQUIRED', 'Queue item not found');
    const [item] = this.#queue.splice(index, 1);
    this.#queue.splice(Math.min(toIndex, this.#queue.length), 0, item);
    return this.snapshot();
  }

  queueNext(installationId, nickname, atMs = this.#now()) {
    const current = this.#requireSource();
    this.#requireControl(installationId);
    if (this.#queue.length === 0) throw new PlaybackValidationError('PLAYBACK_QUEUE_EMPTY', 'Queue is empty');
    const next = this.#queue.shift();
    this.#source = {
      id: crypto.randomUUID(),
      url: next.url,
      title: next.title,
      ownerInstallationId: current.ownerInstallationId,
      ownerNickname: nickname,
      state: 'ACTIVE',
      playing: true,
      positionMs: 0,
      anchorAtMs: atMs,
      rate: 1.0,
      startedAtMs: atMs,
    };
    return this.snapshot();
  }

  suggest(state, installationId, nickname, url, title, atMs = this.#now()) {
    requirePlaybackPermission(state, installationId, 'SUGGEST_CONTENT');
    if (this.#suggestions.length >= MAX_SUGGESTIONS) {
      throw new PlaybackValidationError('PLAYBACK_SUGGESTIONS_FULL', 'Too many pending suggestions');
    }
    this.#suggestions.push({
      id: crypto.randomUUID(),
      url: validatePlayableUrl(url),
      title: validatePlaybackTitle(title),
      authorInstallationId: installationId,
      authorNickname: nickname,
      atMs,
    });
    return this.snapshot();
  }

  suggestionAction(installationId, nickname, suggestionId, action, atMs = this.#now()) {
    const current = this.#requireSource();
    this.#requireControl(installationId);
    const index = this.#suggestions.findIndex((item) => item.id === suggestionId);
    if (index < 0) throw new PlaybackValidationError('SUGGESTION_REQUIRED', 'Suggestion not found');
    const [suggestion] = this.#suggestions.splice(index, 1);
    switch (action) {
      case 'play_now':
        this.#source = {
          ...current,
          id: crypto.randomUUID(),
          url: suggestion.url,
          title: suggestion.title,
          ownerNickname: nickname,
          state: 'ACTIVE',
          playing: true,
          positionMs: 0,
          anchorAtMs: atMs,
          rate: 1.0,
          startedAtMs: atMs,
        };
        break;
      case 'play_next':
        this.#queue.unshift({
          id: crypto.randomUUID(),
          url: suggestion.url,
          title: suggestion.title,
          addedByInstallationId: installationId,
          addedAtMs: atMs,
        });
        break;
      case 'enqueue':
        this.#queue.push({
          id: crypto.randomUUID(),
          url: suggestion.url,
          title: suggestion.title,
          addedByInstallationId: installationId,
          addedAtMs: atMs,
        });
        break;
      case 'reject':
        break;
      default:
        throw new PlaybackValidationError('SUGGESTION_ACTION_INVALID', `Unknown suggestion action: ${action}`);
    }
    return this.snapshot();
  }

  ownerLeft(installationId, atMs = this.#now()) {
    const current = this.#source;
    if (!current || current.ownerInstallationId !== installationId) return this.snapshot();
    // master-spec §57: a shared local file lives on the owner's device — once the owner is gone
    // the bytes are unreachable, so the source closes instead of lingering as ORPHANED.
    if (current.localFile) {
      this.#source = null;
      return this.snapshot();
    }
    this.#source = {
      ...current,
      state: 'ORPHANED',
      positionMs: currentPositionMs(current, atMs),
      anchorAtMs: atMs,
    };
    return this.snapshot();
  }

  ownerReturned(installationId, atMs = this.#now()) {
    const current = this.#source;
    if (!current || current.localFile) return this.snapshot();
    if (current.ownerInstallationId !== installationId || current.state !== 'ORPHANED') return this.snapshot();
    this.#source = {
      ...current,
      state: 'ACTIVE',
      positionMs: currentPositionMs(current, atMs),
      anchorAtMs: atMs,
    };
    return this.snapshot();
  }

  #requireSource() {
    if (!this.#source) throw new PlaybackValidationError('SOURCE_REQUIRED', 'No active source in this room');
    return this.#source;
  }

  #requireControl(installationId) {
    const current = this.#requireSource();
    if (installationId !== current.ownerInstallationId) {
      throw new PlaybackValidationError('SOURCE_OWNER_REQUIRED', 'Only the source owner can do this');
    }
  }
}
