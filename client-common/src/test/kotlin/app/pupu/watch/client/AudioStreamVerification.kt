package app.pupu.watch.client

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.network.BackendEndpoints
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.playback.AudioEncoder
import app.pupu.watch.core.playback.AudioFrameWire
import app.pupu.watch.core.playback.AudioStreamSpec
import app.pupu.watch.core.room.AudioShareInfo
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.RoomCommand
import app.pupu.watch.core.room.RoomEngine
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomRuleViolation
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.source.SourceType
import java.nio.file.Files
import java.util.Base64
import kotlin.math.sin

/**
 * Audio share transport (master-spec §66): PCM in, Opus on the wire, PCM out — with the
 * two decisions the sound differs from the frame streams from: a clock-paced gate (no
 * per-frame ack) and a jitter buffer that plays slots even when a packet never arrived
 * (packet loss concealment). Plus the snapshot attach rules and the Kotlin engine rules
 * that mirror the backend's audio-share tests.
 */
fun main() {
    gateAndWire()
    endToEnd()
    snapshotDecisions()
    engineRules()

    println("AUDIO_STREAM_OK")
}

/** Owner side: who may produce, how often, and what leaves on the wire. */
private fun gateAndWire() {
    val dir = Files.createTempDirectory("pupu-audio-gate").toFile()
    val owner = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val sent = mutableListOf<Pair<String, String>>() // channel to wire message
    owner.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit
        override fun closeChannel(channel: String) = Unit
        override fun frame(messageB64: String, channel: String) { sent += channel to messageB64 }
        override fun pageSend(json: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) = Unit
    }
    try {
        val pcm = testTone(0)

        // 1. Nobody listens → nothing is produced, whatever the caller asks.
        check(!owner.audioStreamActive()) { "the gate starts closed" }
        check(!owner.audioFrameDue()) { "no viewer, no audio" }
        check(!owner.audioFrameReady(pcm)) { "an unheard frame must not be encoded or sent" }

        // 2. A viewer's page_on (stamped with its peer, §123 multi-peer) opens the gate…
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "page_on", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v1")))
        check(owner.audioStreamActive()) { "page_on on the audio channel must arm the gate" }
        check(owner.audioFrameDue()) { "the first frame may go out immediately" }
        check(owner.audioFrameReady(pcm)) { "the first frame must be encoded and sent" }

        // 3. …and the wire carries one complete audio message: type0x03, seq, Opus packet.
        check(sent.size == 1 && sent[0].first == P2P_CHANNEL_AUDIO) {
            "the frame must leave on the audio channel, was $sent"
        }
        val wire = Base64.getDecoder().decode(sent[0].second)
        check((wire[0].toInt() and 0xFF) == AudioFrameWire.TYPE_AUDIO) { "type byte must be0x03" }
        val chunk = AudioFrameWire.decode(wire) ?: error("the wire message must decode as audio")
        check(chunk.packet.isNotEmpty() && chunk.packet.size <= AudioStreamSpec.MAX_PACKET_BYTES) {
            "the Opus packet must be within the size budget, was ${chunk.packet.size}"
        }

        // 4. The20 ms slot — warmed up: the FIRST encode carries the codec's one-time
        //    setup (easily longer than the slot itself), so the spacing proof runs after
        //    a warm frame, and the frame right after it must be dropped.
        Thread.sleep(AudioStreamSpec.INTERVAL_MS + 10)
        check(owner.audioFrameReady(pcm)) { "the next ripe slot must accept a frame" }
        check(!owner.audioFrameReady(pcm)) { "a frame0 ms after the last must be dropped" }

        // 5. The attach set is idempotent per peer (§123 rules carry over): a repeated
        //    page_on, a page_off after the channel already closed, then a second viewer —
        //    the gate closes only when the last distinct viewer is gone.
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "page_on", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v2")))
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "page_on", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v1")))
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "page_off", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v1")))
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "page_off", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v1")))
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "closed", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v1")))
        check(owner.audioStreamActive()) { "one viewer's teardown must not silence the rest" }
        owner.onP2pPageMessage(Json.stringify(mapOf("t" to "page_off", "ch" to P2P_CHANNEL_AUDIO, "peer" to "i_v2")))
        check(!owner.audioStreamActive()) { "the last viewer leaving must close the gate" }
        Thread.sleep(AudioStreamSpec.INTERVAL_MS + 10)
        check(!owner.audioFrameReady(pcm)) { "a closed gate must refuse frames" }
    } finally {
        runCatching { owner.close() }
        runCatching { dir.deleteRecursively() }
    }
}

/**
 * The whole path between two controllers through fake pages: encoded PCM → Opus → wire →
 * jitter → decoded PCM, compared with the source (Opus has an algorithmic delay, so the
 * comparison finds the best alignment instead of assuming sample zero). One packet is
 * deliberately never fed — the concealment must keep the timeline alive.
 */
private fun endToEnd() {
    val dir = Files.createTempDirectory("pupu-audio-e2e").toFile()
    val owner = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val viewer = RoomClientController(dir.resolve("viewer"), BackendEndpoints("ws://127.0.0.1:1/ws"))

    val outputs = mutableListOf<ShortArray>()
    viewer.onAudioPcm = { outputs += it }

    owner.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit
        override fun closeChannel(channel: String) = Unit
        override fun pageSend(json: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) = Unit
        override fun frame(messageB64: String, channel: String) {
            viewer.onP2pPageMessage(
                Json.stringify(mapOf("t" to "page_frame", "b64" to messageB64, "ch" to P2P_CHANNEL_AUDIO)),
            )
        }
    }
    viewer.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) = Unit
        override fun closeChannel(channel: String) = Unit
        override fun frame(messageB64: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) = Unit
        override fun pageSend(json: String, channel: String) {
            // page_on/off must reach the owner — that is what opens the audio gate.
            val tagged = Json.parseObject(json).toMutableMap()
            tagged["ch"] = channel
            owner.onP2pPageMessage(Json.stringify(tagged))
        }
    }

    try {
        val share = AudioShareInfo(id = "as-1", sharedByInstallationId = InstallationId("i_speaker"))
        viewer.startAudioViewer(share)
        check(viewer.state().error == null) {
            "attaching without an internet session must not raise a transport error, was ${viewer.state().error}"
        }

        // Feed30 frames on an absolute20 ms timeline (the mic's real tempo): per-iteration
        // sleeps would drift slower than the playout clock and drain the buffer into
        // concealment. One packet (#15) is deliberately never fed — the concealment must
        // bridge the hole.
        val frameCount = 30
        val source = ShortArray(frameCount * AudioStreamSpec.FRAME_SAMPLES)
        val feedStart = System.nanoTime()
        var sentCount = 0
        for (frame in 0 until frameCount) {
            val deadline = feedStart + (frame + 1) * AudioStreamSpec.INTERVAL_MS * 1_000_000
            // Round the wake-up UP: sleeping to the raw deadline can fire a hair early,
            // and the gate (rightly) refuses a slot that is not20 ms old yet.
            val waitMs = (deadline - System.nanoTime()) / 1_000_000 + 1
            if (waitMs > 0) Thread.sleep(waitMs)
            val pcm = testTone(frame)
            pcm.copyInto(source, frame * AudioStreamSpec.FRAME_SAMPLES)
            if (frame != 15) {
                if (!owner.audioFrameReady(pcm)) {
                    Thread.sleep(AudioStreamSpec.INTERVAL_MS)
                    check(owner.audioFrameReady(pcm)) { "frame $frame must be sent" }
                }
                sentCount++
            }
        }
        check(sentCount == frameCount - 1) { "all but the dropped frame must leave" }

        waitUntil(timeoutMs = 8_000) { outputs.size >= frameCount }
        check(outputs.all { it.size == AudioStreamSpec.FRAME_SAMPLES }) {
            "every slot must produce exactly one frame of samples"
        }

        // Two properties, chosen because a slow tone is ambiguous under a fixed shift
        // (neighbouring frames of a sweep look alike):
        //  1. SHAPE — every output slot is the source frame it stands for, up to the
        //     codec's internal delay (per-slot best-shift correlation);
        //  2. ORDER — the per-frame amplitude ramp (unique per frame) must arrive in
        //     sequence, with the deliberately dropped #15 concealed, not duplicated.
        val decoded = ShortArray(frameCount * AudioStreamSpec.FRAME_SAMPLES)
        for (frame in 0 until frameCount) outputs[frame].copyInto(decoded, frame * AudioStreamSpec.FRAME_SAMPLES)

        val shape = (0 until frameCount).filter { it != 15 }.minOf { k ->
            val src = source.copyOfRange(k * AudioStreamSpec.FRAME_SAMPLES, (k + 1) * AudioStreamSpec.FRAME_SAMPLES)
            (0..959).maxOfOrNull { s -> correlation(src, outputs[k], s) } ?: 0.0
        }
        check(shape >= 0.9) {
            "every slot must contain its own frame (worst per-slot correlation=$shape)"
        }

        val expectedLoudness = (0 until frameCount).filter { it != 15 }.map { k ->
            windowRms(source, k * AudioStreamSpec.FRAME_SAMPLES)
        }
        val observedLoudness = (0 until frameCount).filter { it != 15 }.map { k ->
            windowRms(decoded, k * AudioStreamSpec.FRAME_SAMPLES)
        }
        val order = pearson(expectedLoudness, observedLoudness)
        check(order >= 0.9) {
            "the frames must arrive in order with their loudness intact (order corr=$order)"
        }
        val loudness = observedLoudness.average() / expectedLoudness.average()
        check(loudness in 0.4..2.5) {
            "the codec must keep the overall loudness (ratio=$loudness)"
        }

        // 2. Teardown stops the timeline and clears the buffer for the next stream.
        viewer.onRoomAudioShareChanged(
            RoomState(
                id = RoomId("r-audio"),
                lifecycle = RoomLifecycle.ACTIVE,
                primaryOwnerInstallationId = InstallationId("i_owner"),
                createdAtMs = 0L,
            ),
        )
        val afterTeardown = outputs.size
        Thread.sleep(100)
        check(outputs.size <= afterTeardown + 2) { "the pull chain must stop after teardown" }
        check(viewer.state().audioShareActive.not()) { "the snapshot must clear the active flag" }
    } finally {
        runCatching { viewer.close() }
        runCatching { owner.close() }
        runCatching { dir.deleteRecursively() }
    }
}

/** The snapshot is the single source of truth: attach only for a foreign share, in internet rooms. */
private fun snapshotDecisions() {
    val dir = Files.createTempDirectory("pupu-audio-snapshot").toFile()
    val controller = RoomClientController(dir, BackendEndpoints("ws://127.0.0.1:1/ws"))
    val opened = mutableListOf<String>()
    controller.p2pPageSink = object : P2pPageSink {
        override fun signal(type: String, payloadJson: String) = Unit
        override fun put(off: Long, b64: String, peer: String?) = Unit
        override fun want(off: Long, len: Int) = Unit
        override fun connect(toInstallationId: String, fileId: String, channel: String) {
            opened += "$toInstallationId/$fileId@$channel"
        }

        override fun closeChannel(channel: String) = Unit
        override fun frame(messageB64: String, channel: String) = Unit
        override fun pageSend(json: String, channel: String) = Unit
        override fun pageMode(on: Boolean, channel: String) = Unit
    }
    try {
        val base = RoomState(
            id = RoomId("r-audio-snap"),
            lifecycle = RoomLifecycle.ACTIVE,
            primaryOwnerInstallationId = InstallationId("i_owner"),
            createdAtMs = 0L,
        )
        // No room connection yet: even a foreign share must not open a channel.
        controller.onRoomAudioShareChanged(
            base.copy(audioShare = AudioShareInfo("as-9", InstallationId("i_other"))),
        )
        check(opened.isEmpty()) { "without an internet session no channel may open, was $opened" }

        // Speaking ourselves never makes us a listener of our own stream.
        controller.onRoomAudioShareChanged(
            base.copy(
                audioShare = AudioShareInfo(
                    "as-9",
                    InstallationId(controller.identity.installationId.value),
                ),
            ),
        )
        check(opened.isEmpty()) { "the speaker must not attach as a viewer, was $opened" }
        check(controller.state().audioShareActive) { "the room snapshot must surface the share" }
    } finally {
        runCatching { controller.close() }
        runCatching { dir.deleteRecursively() }
    }
}

/** The Kotlin engine (LAN path) decides exactly like the backend's audio-share tests. */
private fun engineRules() {
    val engine = RoomEngine()
    val owner = Participant(
        id = ParticipantId("p1"),
        installationId = InstallationId("i1"),
        sessionId = SessionId("s1"),
        nickname = "Owner",
        joinedAtMs = 0L,
    )
    val guest = Participant(
        id = ParticipantId("p2"),
        installationId = InstallationId("i2"),
        sessionId = SessionId("s2"),
        nickname = "Guest",
        joinedAtMs = 0L,
    )
    val rights = PermissionPolicy().withDefault(Permission.SCREEN_SHARE, true)

    // 1. Without the right no audio (§66 is «Аудио screen share» — same right as picture).
    val silent = engine.create(RoomId("r-engine-audio"), owner, 0L)
    expectViolation { engine.handle(silent, RoomCommand.ShareAudio(InstallationId("i1"), "as-1", 0L)) }

    var state = engine.create(RoomId("r-engine-audio"), owner, 0L, permissions = rights)
    state = engine.handle(state, RoomCommand.ShareAudio(InstallationId("i1"), "as-1", 0L))
    check(state.audioShare?.id == "as-1") { "the share must land in the state" }

    // 2. One speaker at a time; the screen share stays independent (§66 sources are
    //    separate toggles, and picture+sound is the normal case).
    expectViolation { engine.handle(state, RoomCommand.ShareAudio(InstallationId("i1"), "as-2", 1L)) }
    state = engine.handle(
        state,
        RoomCommand.ShareScreen(InstallationId("i1"), "ss-1", null, SourceType.FULL_SCREEN, 1L),
    )
    check(state.screenShare?.id == "ss-1" && state.audioShare?.id == "as-1") {
        "audio and screen shares must coexist"
    }

    // 3. Only the speaker stops their own stream; a stranger's stop bounces.
    expectViolation { engine.handle(state, RoomCommand.StopShareAudio(InstallationId("i2"), 2L)) }
    state = engine.handle(state, RoomCommand.StopShareAudio(InstallationId("i1"), 2L))
    check(state.audioShare == null) { "the stop must clear the share" }

    // 4. The speaker leaving the room must not leave a ghost share behind.
    state = engine.handle(state, RoomCommand.ShareAudio(InstallationId("i1"), "as-3", 3L))
    state = engine.handle(state, RoomCommand.Leave(ParticipantId("p1"), 4L))
    check(state.audioShare == null) { "a departed speaker must not leave a ghost share" }

    // Guest participates in the permission checks too.
    val withGuest = engine.handle(
        engine.create(RoomId("r-engine-audio-2"), owner, 0L, permissions = rights),
        RoomCommand.Join(
            participantId = guest.id,
            installationId = guest.installationId,
            sessionId = guest.sessionId,
            nickname = guest.nickname,
            atMs = 0L,
        ),
    )
    check(withGuest.participants.size == 2) { "the guest must join" }
}

private fun expectViolation(block: () -> Unit) {
    val failure = runCatching(block).exceptionOrNull()
    check(failure is RoomRuleViolation) { "expected a rule violation, got $failure" }
}

/**
 * One20 ms frame of a deterministic frequency sweep (300 →2000 Hz over a second) with a
 * UNIQUE loudness per frame: the sweep alone is too self-similar for fixed-shift
 * comparisons (neighbouring frames align almost as well), while the amplitude ramp lets
 * the test assert the ORDER of the stream directly.
 */
private fun testTone(frame: Int): ShortArray {
    val pcm = ShortArray(AudioStreamSpec.FRAME_SAMPLES)
    val amplitude = 3_000.0 + frame * 180.0
    for (i in pcm.indices) {
        val sample = (frame * AudioStreamSpec.FRAME_SAMPLES + i).toLong()
        // Phase of f(t) =300 +1700·t/T integrated analytically, so it carries across frames.
        val turns = (300.0 * sample + 1700.0 * sample * sample / (2.0 * AudioStreamSpec.SAMPLE_RATE)) /
            AudioStreamSpec.SAMPLE_RATE
        pcm[i] = (sin(2.0 * Math.PI * turns) * amplitude).toInt().toShort()
    }
    return pcm
}

/** Pearson correlation of [source] against [decoded] delayed by [shift] samples. */
private fun correlation(source: ShortArray, decoded: ShortArray, shift: Int): Double {
    var sumProduct = 0.0
    var sumSource = 0.0
    var sumDecoded = 0.0
    var count = 0
    var i = 0
    while (i < source.size && i + shift < decoded.size) {
        val s = source[i].toDouble()
        val d = decoded[i + shift].toDouble()
        sumProduct += s * d
        sumSource += s * s
        sumDecoded += d * d
        count++
        i++
    }
    if (count == 0) return 0.0
    val denominator = kotlin.math.sqrt(sumSource * sumDecoded)
    return if (denominator == 0.0) 0.0 else sumProduct / denominator
}

/** Root-mean-square level of one frame window starting at [offset]. */
private fun windowRms(samples: ShortArray, offset: Int): Double {
    var sum = 0.0
    val end = minOf(offset + AudioStreamSpec.FRAME_SAMPLES, samples.size)
    for (i in offset until end) {
        val value = samples[i].toDouble()
        sum += value * value
    }
    return kotlin.math.sqrt(sum / AudioStreamSpec.FRAME_SAMPLES)
}

/** Pearson correlation of two short sequences (the per-frame loudness ramps). */
private fun pearson(xs: List<Double>, ys: List<Double>): Double {
    val n = minOf(xs.size, ys.size)
    if (n < 2) return 0.0
    var product = 0.0
    var sumX = 0.0
    var sumY = 0.0
    for (i in 0 until n) {
        product += xs[i] * ys[i]
        sumX += xs[i] * xs[i]
        sumY += ys[i] * ys[i]
    }
    val denominator = kotlin.math.sqrt(sumX * sumY)
    return if (denominator == 0.0) 0.0 else product / denominator
}

private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (runCatching(condition).getOrDefault(false)) return
        Thread.sleep(25)
    }
    error("Timed out waiting for condition")
}
