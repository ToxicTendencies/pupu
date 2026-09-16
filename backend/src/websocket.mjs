import { createHash } from 'node:crypto';
import { EventEmitter } from 'node:events';
import { MAX_MESSAGE_BYTES } from './protocol.mjs';

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

export function upgradeToWebSocket(request, socket, head = Buffer.alloc(0)) {
  const key = request.headers['sec-websocket-key'];
  const version = request.headers['sec-websocket-version'];
  if (request.method !== 'GET' || typeof key !== 'string' || version !== '13') {
    socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
    socket.destroy();
    return null;
  }

  const accept = createHash('sha1').update(key + WS_GUID).digest('base64');
  socket.write([
    'HTTP/1.1 101 Switching Protocols',
    'Upgrade: websocket',
    'Connection: Upgrade',
    `Sec-WebSocket-Accept: ${accept}`,
    '\r\n',
  ].join('\r\n'));

  const peer = new WebSocketPeer(socket);
  if (head.length) peer.feed(head);
  return peer;
}

export class WebSocketPeer extends EventEmitter {
  #socket;
  #buffer = Buffer.alloc(0);
  #closed = false;

  constructor(socket) {
    super();
    this.#socket = socket;
    socket.on('data', (chunk) => this.feed(chunk));
    socket.on('close', () => this.#finish());
    socket.on('end', () => this.#finish());
    socket.on('error', (error) => {
      this.emit('error', error);
      this.#finish();
    });
  }

  feed(chunk) {
    if (this.#closed || !chunk?.length) return;
    this.#buffer = Buffer.concat([this.#buffer, chunk]);
    while (this.#parseOneFrame()) {}
  }

  #parseOneFrame() {
    if (this.#buffer.length < 2) return false;
    const b0 = this.#buffer[0];
    const b1 = this.#buffer[1];
    const fin = (b0 & 0x80) !== 0;
    const opcode = b0 & 0x0f;
    const masked = (b1 & 0x80) !== 0;
    let length = b1 & 0x7f;
    let offset = 2;

    if (!fin && opcode !== 0x0) {
      this.close(1003, 'fragmented messages unsupported');
      return false;
    }
    if (!masked) {
      this.close(1002, 'client frames must be masked');
      return false;
    }

    if (length === 126) {
      if (this.#buffer.length < 4) return false;
      length = this.#buffer.readUInt16BE(2);
      offset = 4;
    } else if (length === 127) {
      if (this.#buffer.length < 10) return false;
      const length64 = this.#buffer.readBigUInt64BE(2);
      if (length64 > BigInt(MAX_MESSAGE_BYTES)) {
        this.close(1009, 'message too large');
        return false;
      }
      length = Number(length64);
      offset = 10;
    }

    if (length > MAX_MESSAGE_BYTES) {
      this.close(1009, 'message too large');
      return false;
    }
    if (this.#buffer.length < offset + 4 + length) return false;

    const mask = this.#buffer.subarray(offset, offset + 4);
    offset += 4;
    const payload = Buffer.from(this.#buffer.subarray(offset, offset + length));
    this.#buffer = this.#buffer.subarray(offset + length);
    for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];

    switch (opcode) {
      case 0x1:
        this.emit('text', payload.toString('utf8'));
        break;
      case 0x8:
        this.close(1000, 'bye');
        break;
      case 0x9:
        this.#sendFrame(0xA, payload);
        break;
      case 0xA:
        this.emit('pong');
        break;
      default:
        this.close(1003, 'unsupported frame type');
        return false;
    }
    return this.#buffer.length >= 2;
  }

  sendJson(value) {
    this.sendText(JSON.stringify(value));
  }

  sendText(text) {
    if (this.#closed) return;
    this.#sendFrame(0x1, Buffer.from(text, 'utf8'));
  }

  ping() {
    if (!this.#closed) this.#sendFrame(0x9, Buffer.alloc(0));
  }

  close(code = 1000, reason = '') {
    if (this.#closed) return;
    const reasonBytes = Buffer.from(reason, 'utf8').subarray(0, 123);
    const payload = Buffer.alloc(2 + reasonBytes.length);
    payload.writeUInt16BE(code, 0);
    reasonBytes.copy(payload, 2);
    this.#sendFrame(0x8, payload);
    this.#closed = true;
    this.#socket.end();
    this.emit('close');
  }

  #sendFrame(opcode, payload) {
    const length = payload.length;
    let header;
    if (length < 126) {
      header = Buffer.from([0x80 | opcode, length]);
    } else if (length <= 0xffff) {
      header = Buffer.alloc(4);
      header[0] = 0x80 | opcode;
      header[1] = 126;
      header.writeUInt16BE(length, 2);
    } else {
      header = Buffer.alloc(10);
      header[0] = 0x80 | opcode;
      header[1] = 127;
      header.writeBigUInt64BE(BigInt(length), 2);
    }
    this.#socket.write(Buffer.concat([header, payload]));
  }

  #finish() {
    if (this.#closed) return;
    this.#closed = true;
    this.emit('close');
  }
}
