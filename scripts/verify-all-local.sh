#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ -d "/c/Program Files/Java/jdk-17" ]; then
  export JAVA_HOME="/c/Program Files/Java/jdk-17"
  export PATH="/c/Program Files/Java/jdk-17/bin:$PATH"
fi
export PATH="$ROOT/build/shims:/c/Program Files/nodejs:/c/Program Files/Git/cmd:/c/Program Files/Git/usr/bin:$PATH"
export TMPDIR="${TMPDIR:-$ROOT/build/tmp}"
export ANDROID_HOME="${ANDROID_HOME:-/f/Android/Sdk}"
cd "$ROOT"

# Reuse the Gradle-built test fat JAR instead of kotlinc (kotlinc is not installed).
KOTLIN_TEST_JAR="$ROOT/desktop-build/build/libs/pupu-kotlin-tests-all-0.1.0-all.jar"
export KOTLIN_TEST_JAR

# Run the same verification mains as verify-all.sh, but skip the kotlinc compile step.
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.CoreVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.ConformanceVerificationKt "$ROOT/conformance/room-core-v1.json"
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.LanNetworkIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.LanAdmissionIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.ChatLanIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.PlaybackLanIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.LocalFileLanIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.RemoteMediaVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientControllerIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientPreferencesVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.P2pPageRoutingVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.PageFrameStreamVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.MultiStreamPumpVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.TileSpecVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.SourceSoundVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.TilePolicyVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.ScreenShareStreamVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.AudioStreamVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.youtube.YouTubeUrlVerificationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientAdmissionIntegrationKt
java -cp "$KOTLIN_TEST_JAR" app.pupu.watch.core.LanHostMigrationIntegrationKt

# The player page's P2P module runs as real JS (extracted from PupuPlayerPage.kt).
node "$ROOT/scripts/page-p2p.test.mjs"

(cd backend && npm test)

KOTLIN_TEST_JAR="$KOTLIN_TEST_JAR" ./scripts/verify-network-integration.sh
KOTLIN_TEST_JAR="$KOTLIN_TEST_JAR" ./scripts/verify-recovery-integration.sh
