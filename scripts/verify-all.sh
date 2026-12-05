#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
KOTLIN_TEST_JAR="${TMPDIR:-/tmp}/pupu-kotlin-tests-all.jar"
"$ROOT/scripts/compile-kotlin-tests.sh" "$KOTLIN_TEST_JAR" >/dev/null

kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.CoreVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.ConformanceVerificationKt "$ROOT/conformance/room-core-v1.json"
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.LanNetworkIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.LanAdmissionIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.ChatLanIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.PlaybackLanIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.LocalFileLanIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.RemoteMediaVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientControllerIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientPreferencesVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.P2pPageRoutingVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.PageFrameStreamVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.MultiStreamPumpVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.TileSpecVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.SourceSoundVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.TilePolicyVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.ScreenShareStreamVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.AudioStreamVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.youtube.YouTubeUrlVerificationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.client.ClientAdmissionIntegrationKt
kotlin -classpath "$KOTLIN_TEST_JAR" app.pupu.watch.core.LanHostMigrationIntegrationKt

# The player page's P2P module runs as real JS (extracted from PupuPlayerPage.kt).
node "$ROOT/scripts/page-p2p.test.mjs"

(cd "$ROOT/backend" && npm test)

KOTLIN_TEST_JAR="$KOTLIN_TEST_JAR" "$ROOT/scripts/verify-network-integration.sh"

KOTLIN_TEST_JAR="$KOTLIN_TEST_JAR" "$ROOT/scripts/verify-recovery-integration.sh"
