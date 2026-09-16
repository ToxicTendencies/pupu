#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
exec java -jar "$ROOT/dist/pupu-watch-desktop-dev.jar" "$@"
