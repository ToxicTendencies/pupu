#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-${TMPDIR:-/tmp}/pupu-kotlin-tests.jar}"
mapfile -t SOURCES < <(find "$ROOT/core/src/main/kotlin" "$ROOT/client-common/src/main/kotlin" "$ROOT/client-common/src/test/kotlin" "$ROOT/core/src/test/kotlin" -name '*.kt' | sort)
kotlinc "${SOURCES[@]}" -d "$OUT"
echo "$OUT"
