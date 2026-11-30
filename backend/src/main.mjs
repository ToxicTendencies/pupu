import { createServer } from 'node:http';
import { pathToFileURL } from 'node:url';
import { ConnectionHub } from './hub.mjs';
import { PROTOCOL } from './protocol.mjs';
import { upgradeToWebSocket } from './websocket.mjs';
import { createRecoveryCodecFromEnvironment } from './recovery-capsule.mjs';

export function createBackend({ recoverySecret = process.env.PUPU_ROOM_RECOVERY_SECRET, now = () => Date.now() } = {}) {
  const recovery = createRecoveryCodecFromEnvironment({ now, env: { ...process.env, PUPU_ROOM_RECOVERY_SECRET: recoverySecret } });
  const hub = new ConnectionHub({ now, recoveryCodec: recovery.codec });
  const server = createServer((request, response) => {
    if (request.method === 'GET' && request.url === '/health') {
      response.writeHead(200, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
      response.end(JSON.stringify({
        ok: true,
        service: 'pupu-watch-backend',
        protocol: PROTOCOL,
        connections: hub.connectionCount,
        rooms: hub.roomCount,
        roomRecoveryPersistent: recovery.persistentAcrossRestarts,
      }));
      return;
    }
    if (request.method === 'GET' && request.url === '/') {
      response.writeHead(200, { 'content-type': 'application/json; charset=utf-8' });
      response.end(JSON.stringify({ service: 'pupu-watch-backend', status: 'running' }));
      return;
    }
    response.writeHead(404, { 'content-type': 'application/json; charset=utf-8' });
    response.end(JSON.stringify({ error: 'not_found' }));
  });

  server.on('upgrade', (request, socket, head) => {
    const path = new URL(request.url ?? '/', 'http://localhost').pathname;
    if (path !== '/ws') {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const peer = upgradeToWebSocket(request, socket, head);
    if (peer) hub.attach(peer);
  });

  const heartbeatTimer = setInterval(() => hub.heartbeat(), 15_000);
  heartbeatTimer.unref();
  server.on('close', () => clearInterval(heartbeatTimer));

  return { server, hub, recoveryPersistent: recovery.persistentAcrossRestarts };
}

if (isMainEntrypoint(import.meta.url, process.argv[1])) {
  const port = Number(process.env.PORT ?? 8080);
  const host = process.env.HOST ?? '0.0.0.0';
  const { server, recoveryPersistent } = createBackend();
  if (!recoveryPersistent) {
    console.warn(JSON.stringify({ level: 'warn', event: 'ephemeral_room_recovery_key', message: 'Set PUPU_ROOM_RECOVERY_SECRET for restart-safe room recovery' }));
  }
  server.listen(port, host, () => {
    console.log(JSON.stringify({ level: 'info', event: 'listening', host, port }));
  });
}

function isMainEntrypoint(metaUrl, argv1) {
  if (!argv1) return false;
  try {
    const meta = new URL(metaUrl);
    const argv = pathToFileURL(argv1);
    return meta.pathname === argv.pathname || metaUrl === argv.href;
  } catch {
    return false;
  }
}
