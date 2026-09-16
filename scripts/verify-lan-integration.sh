#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${TMPDIR:-/tmp}/pupu-lan-network-integration.jar"
mapfile -t SOURCES < <(find "$ROOT/core/src/main/kotlin" -name '*.kt' | sort)
kotlinc "${SOURCES[@]}" "$ROOT/core/src/test/kotlin/app/pupu/watch/core/LanNetworkIntegration.kt" -include-runtime -d "$OUT"
java -jar "$OUT"
