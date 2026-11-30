#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="${KOTLIN_TEST_JAR:-${TMPDIR:-/tmp}/pupu-kotlin-tests-recovery.jar}"
if [[ -z "${KOTLIN_TEST_JAR:-}" ]]; then
  "$ROOT/scripts/compile-kotlin-tests.sh" "$JAR" >/dev/null
fi
TMP_ROOT="${TMPDIR:-/tmp}"
# The JVM receives DATA_DIR as an argument and cannot resolve Git-bash style paths like /i/...;
# convert the temp root to a Windows-style path (I:/...) so File stores work under any TMPDIR.
TMP_ROOT_WIN="$(cd "$TMP_ROOT" && pwd -W 2>/dev/null || echo "$TMP_ROOT")"
TMP_ROOT_WIN="${TMP_ROOT_WIN//\\//}"
DATA_DIR="$(mktemp -d "$TMP_ROOT_WIN/pupu-recovery-integration.XXXXXX")"
SECRET='integration-recovery-secret-0123456789-abcdefghijklmnopqrstuvwxyz'
SERVER_PID=''
PORT=''

cleanup_server() {
  if [[ -n "${SERVER_PID:-}" ]]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
    SERVER_PID=''
  fi
}
cleanup() {
  cleanup_server
  rm -rf "$DATA_DIR"
}
trap cleanup EXIT

start_server() {
  PORT="$(python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
)"
  local log="${TMPDIR:-/tmp}/pupu-recovery-backend-$PORT.log"
  (
    cd "$ROOT/backend"
    exec env HOST=127.0.0.1 PORT="$PORT" PUPU_ROOM_RECOVERY_SECRET="$SECRET" node src/main.mjs >"$log" 2>&1
  ) &
  SERVER_PID=$!
  python3 - "$PORT" <<'PY'
import sys,time,urllib.request
port=sys.argv[1]
url=f'http://127.0.0.1:{port}/health'
for _ in range(100):
    try:
        with urllib.request.urlopen(url, timeout=.2) as r:
            data=r.read().decode()
            if r.status == 200 and '"roomRecoveryPersistent":true' in data:
                sys.exit(0)
    except Exception:
        pass
    time.sleep(.05)
raise SystemExit('backend did not start with persistent recovery key')
PY
}

start_server
kotlin -classpath "$JAR" app.pupu.watch.core.InternetRecoveryIntegrationKt "ws://127.0.0.1:$PORT/ws" "$DATA_DIR" create-and-leave
cleanup_server

# A fresh Node process with no in-memory room registry simulates Layero cold restart.
start_server
kotlin -classpath "$JAR" app.pupu.watch.core.InternetRecoveryIntegrationKt "ws://127.0.0.1:$PORT/ws" "$DATA_DIR" restore-and-join
cleanup_server
