#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MANIFEST="$ROOT/android-app/src/main/AndroidManifest.xml"
DEBUG_MANIFEST="$ROOT/android-app/src/debug/AndroidManifest.xml"
BUILD="$ROOT/android-app/build.gradle.kts"
MAIN="$ROOT/android-app/src/main/kotlin/app/pupu/watch/android/MainActivity.kt"

grep -q 'compileSdk = 37' "$BUILD"
grep -q 'targetSdk = 37' "$BUILD"
grep -q 'minSdk = 26' "$BUILD"
grep -q 'android.permission.ACCESS_LOCAL_NETWORK' "$MANIFEST"
grep -q 'android:allowBackup="false"' "$MANIFEST"
grep -q 'android:usesCleartextTraffic="false"' "$MANIFEST"
grep -q 'android:usesCleartextTraffic="true"' "$DEBUG_MANIFEST"
grep -q 'Build.VERSION.SDK_INT >= 37' "$MAIN"
grep -q 'requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK)' "$MAIN"
grep -q 'createMulticastLock' "$MAIN"
grep -q 'onRetainNonConfigurationInstance' "$MAIN"
grep -q 'android:scheme="pupuwatch"' "$MANIFEST"
echo ANDROID_PREFLIGHT_OK
