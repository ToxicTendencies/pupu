#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

command -v jpackage >/dev/null || { echo "jpackage is required" >&2; exit 1; }

JAR="$TMP/pupu-watch.jar"
"$ROOT/scripts/build-desktop-dev.sh" "$JAR" >/dev/null
mkdir -p "$TMP/input" "$TMP/output"
cp "$JAR" "$TMP/input/pupu-watch.jar"

jpackage \
  --type app-image \
  --name PupuWatch \
  --dest "$TMP/output" \
  --input "$TMP/input" \
  --main-jar pupu-watch.jar \
  --main-class app.pupu.watch.desktop.MainKt \
  --app-version 0.1.0 \
  --vendor "Pupu Watch" \
  --arguments --portable >/dev/null

LAUNCHER="$TMP/output/PupuWatch/bin/PupuWatch"
[[ -x "$LAUNCHER" ]] || { echo "jpackage launcher missing" >&2; exit 1; }
touch "$TMP/output/PupuWatch/bin/pupu-portable.marker"
DATA_DIR="$(cd / && "$LAUNCHER" --print-data-dir | tail -n 1)"
EXPECTED="$TMP/output/PupuWatch/bin/data"
# Linux app-image launcher lives under bin/. On Windows it lives at image root;
# DesktopPaths intentionally follows the native launcher location on each OS.
[[ "$DATA_DIR" == "$EXPECTED" ]] || {
  echo "portable data dir mismatch: got '$DATA_DIR', expected '$EXPECTED'" >&2
  exit 1
}
[[ -d "$DATA_DIR" ]] || { echo "portable data dir was not created" >&2; exit 1; }

grep -q 'Software\\Classes\\pupuwatch' "$ROOT/packaging/windows/PupuWatch.iss"
grep -q -- '--arguments "--portable"' "$ROOT/scripts/package-windows.ps1"
grep -q 'Release Windows packages require a wss://' "$ROOT/scripts/package-windows.ps1"
# JOGL renders the §122 site browser off-screen; without this export the page never paints.
grep -q 'add-exports=java.desktop/sun.awt' "$ROOT/scripts/package-windows.ps1"
grep -q 'add-exports=java.desktop/sun.awt' "$ROOT/scripts/run-desktop-dev.sh"
grep -q 'workflow_dispatch' "$ROOT/.github/workflows/package-windows.yml"

echo "DESKTOP_PACKAGING_PREFLIGHT_OK"
