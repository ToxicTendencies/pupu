#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BACKEND="$ROOT/backend"
PORT="${PUPU_SMOKE_PORT:-18080}"
LOG="${TMPDIR:-/tmp}/pupu-layero-smoke.log"
PID=""
cleanup() {
  if [[ -n "$PID" ]]; then kill "$PID" 2>/dev/null || true; wait "$PID" 2>/dev/null || true; fi
}
trap cleanup EXIT

cd "$BACKEND"
PORT="$PORT" HOST=127.0.0.1 PUPU_ROOM_RECOVERY_SECRET="smoke-recovery-secret-0123456789-abcdefghijklmnopqrstuvwxyz" node src/main.mjs >"$LOG" 2>&1 &
PID=$!

for _ in $(seq 1 60); do
  if python3 - "$PORT" <<'PY' >/tmp/pupu-health.out 2>/dev/null
import json, sys, urllib.request
port=sys.argv[1]
with urllib.request.urlopen(f'http://127.0.0.1:{port}/health', timeout=.5) as r:
    data=json.load(r)
assert data['ok'] is True
assert data['service'] == 'pupu-watch-backend'
assert isinstance(data['protocol'], dict)
assert data['roomRecoveryPersistent'] is True
print(json.dumps(data, ensure_ascii=False))
PY
  then
    echo "LAYERO_BACKEND_SMOKE_OK $(cat /tmp/pupu-health.out)"
    exit 0
  fi
  if ! kill -0 "$PID" 2>/dev/null; then
    cat "$LOG" >&2
    exit 1
  fi
  sleep .1
done
cat "$LOG" >&2
exit 1
