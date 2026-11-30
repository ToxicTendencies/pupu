#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PORT="$(python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
)"
UNAVAILABLE_PORT="$(python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
)"
LOG="${TMPDIR:-/tmp}/pupu-backend-integration.log"
(
  cd "$ROOT/backend"
  exec env HOST=127.0.0.1 PORT="$PORT" PUPU_ROOM_RECOVERY_SECRET="network-integration-secret-0123456789-abcdefghijklmnopqrstuvwxyz" node src/main.mjs >"$LOG" 2>&1
) &
SERVER_PID=$!
cleanup() {
  kill "$SERVER_PID" 2>/dev/null || true
  wait "$SERVER_PID" 2>/dev/null || true
}
trap cleanup EXIT

python3 - "$PORT" <<'PY'
import sys,time,urllib.request
port=sys.argv[1]
url=f'http://127.0.0.1:{port}/health'
for _ in range(100):
    try:
        with urllib.request.urlopen(url, timeout=.2) as r:
            if r.status == 200: sys.exit(0)
    except Exception: pass
    time.sleep(.05)
raise SystemExit('backend did not start')
PY

if [[ -n "${KOTLIN_TEST_JAR:-}" ]]; then
  kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.NetworkIntegrationKt "ws://127.0.0.1:$PORT/ws" "ws://127.0.0.1:$UNAVAILABLE_PORT/ws"
  kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.ChatInternetIntegrationKt "ws://127.0.0.1:$PORT/ws"
  kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.PlaybackInternetIntegrationKt "ws://127.0.0.1:$PORT/ws"
  kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.P2pSignalIntegrationKt "ws://127.0.0.1:$PORT/ws"
  kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientInternetLocalFileIntegrationKt "ws://127.0.0.1:$PORT/ws"
  kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientInternetPlatformMatrixIntegrationKt "ws://127.0.0.1:$PORT/ws"
else
  OUT="${TMPDIR:-/tmp}/pupu-network-integration.jar"
  mapfile -t SOURCES < <(find "$ROOT/core/src/main/kotlin" -name '*.kt' | sort)
  kotlinc "${SOURCES[@]}" "$ROOT/core/src/test/kotlin/app/pupu/watch/core/NetworkIntegration.kt" "$ROOT/core/src/test/kotlin/app/pupu/watch/core/ChatInternetIntegration.kt" "$ROOT/core/src/test/kotlin/app/pupu/watch/core/PlaybackInternetIntegration.kt" -include-runtime -d "$OUT"
  java -jar "$OUT" "ws://127.0.0.1:$PORT/ws" "ws://127.0.0.1:$UNAVAILABLE_PORT/ws"
fi
