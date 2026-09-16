#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/dist/pupu-watch-desktop-dev.jar}"
mkdir -p "$(dirname "$OUT")"
mapfile -t SOURCES < <(find "$ROOT/core/src/main/kotlin" "$ROOT/client-common/src/main/kotlin" "$ROOT/desktop/src/main/kotlin" -name '*.kt' | sort)
kotlinc "${SOURCES[@]}" -include-runtime -d "$OUT"
echo "$OUT"
