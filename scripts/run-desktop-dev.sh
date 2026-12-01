#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
exec java --add-exports=java.desktop/sun.awt=ALL-UNNAMED -jar "$ROOT/dist/pupu-watch-desktop-dev.jar" "$@"
