#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-debug}"
case "$MODE" in debug|release) ;; *) echo "Usage: $0 [debug|release]" >&2; exit 2;; esac

if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" ]]; then
  echo "Android SDK not found: set ANDROID_HOME." >&2
  exit 3
fi
SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
# Platform dir may be "android-37" or a patch variant like "android-37.0" — accept any.
if ! ls "$SDK"/platforms/android-37*/android.jar >/dev/null 2>&1; then
  echo "Android SDK Platform 37 not installed in $SDK."
  exit 3
fi

if [[ "$MODE" == release ]]; then
  : "${PUPU_BACKEND_URL:?PUPU_BACKEND_URL is required for release build}"
  [[ "$PUPU_BACKEND_URL" == wss://* ]] || { echo "Release backend must use wss://" >&2; exit 4; }
fi

GRADLE="${GRADLE_BIN:-}"
if [[ -z "$GRADLE" ]]; then
  if [[ -x "$ROOT/gradlew" ]]; then GRADLE="$ROOT/gradlew"
  elif command -v gradle >/dev/null 2>&1; then GRADLE="$(command -v gradle)"
  else echo "Gradle 9.6+ not found. Install Gradle or provide GRADLE_BIN." >&2; exit 3
  fi
fi

ARGS=("-p" "$ROOT")
if [[ -n "${PUPU_BACKEND_URL:-}" ]]; then ARGS+=("-PPUPU_BACKEND_URL=$PUPU_BACKEND_URL"); fi
if [[ "$MODE" == debug ]]; then TASK=":android-app:assembleDebug"; else TASK=":android-app:assembleRelease"; fi
"$GRADLE" "${ARGS[@]}" "$TASK"
echo "ANDROID_BUILD_OK $MODE"
