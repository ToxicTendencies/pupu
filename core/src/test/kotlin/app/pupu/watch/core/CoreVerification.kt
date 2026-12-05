package app.pupu.watch.core

import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.network.ConnectionState
import app.pupu.watch.core.network.lan.LanDiscoveryCodec
import app.pupu.watch.core.network.lan.LanRoomAdvertisement
import app.pupu.watch.core.network.ConnectionSupervisor
import app.pupu.watch.core.invite.RoomLocator
import app.pupu.watch.core.protocol.ProtocolVersion
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.storage.FileIdentityStore
import app.pupu.watch.core.storage.FileRoomSnapshotStore
import app.pupu.watch.core.room.*
import app.pupu.watch.core.source.ContentSource
import app.pupu.watch.core.source.SourceState
import app.pupu.watch.core.source.SourceType
import java.nio.file.Files

private fun participant(
    id: String,
    installation: String,
    joinedAt: Long,
): Participant = Participant(
    id = ParticipantId(id),
    installationId = InstallationId(installation),
    sessionId = SessionId("session-$id"),
    nickname = id,
    joinedAtMs = joinedAt,
)

private fun expectViolation(block: () -> Unit) {
    try {
        block()
        error("Expected RoomRuleViolation")
    } catch (_: RoomRuleViolation) {
    }
}

/** §124: the multi-view stream rules are [app.pupu.watch.core.playback.PlaybackRuleViolation]
 *  so a LAN client receives the same error codes the internet backend sends. */
private fun expectPlaybackViolation(block: () -> Unit) {
    try {
        block()
        error("Expected PlaybackRuleViolation")
    } catch (_: app.pupu.watch.core.playback.PlaybackRuleViolation) {
    }
}

fun main() {
    val engine = RoomEngine()
    var room = engine.create(RoomId("room-1"), participant("p1", "owner", 0), 0)
    check(room.lifecycle == RoomLifecycle.ACTIVE)

    room = engine.handle(room, RoomCommand.Join(ParticipantId("p2"), InstallationId("u2"), SessionId("s2"), "B", 10))
    room = engine.handle(room, RoomCommand.Join(ParticipantId("p3"), InstallationId("u3"), SessionId("s3"), "C", 20))

    room = engine.handle(room, RoomCommand.ConnectionLost(ParticipantId("p1"), 30))
    check(room.temporaryOwnerInstallationId == InstallationId("u2")) { "Oldest connected participant must become temporary owner" }

    room = engine.handle(room, RoomCommand.Reconnect(ParticipantId("p1"), SessionId("owner-new"), 40))
    check(room.temporaryOwnerInstallationId == null) { "Primary owner must automatically regain authority" }

    room = engine.handle(room, RoomCommand.SetDefaultPermission(InstallationId("owner"), Permission.SCREEN_SHARE, true))
    room = engine.handle(room, RoomCommand.SetIndividualPermission(InstallationId("owner"), InstallationId("u2"), Permission.SCREEN_SHARE, false))
    check(room.permissions.isAllowed(InstallationId("u3"), Permission.SCREEN_SHARE))
    check(!room.permissions.isAllowed(InstallationId("u2"), Permission.SCREEN_SHARE))

    room = engine.handle(room, RoomCommand.Ban(InstallationId("owner"), ParticipantId("p3"), 50))
    check(InstallationId("u3") in room.bannedInstallations)
    expectViolation {
        engine.handle(room, RoomCommand.Join(ParticipantId("p4"), InstallationId("u3"), SessionId("s4"), "C2", 60))
    }

    room = engine.handle(room, RoomCommand.Unban(InstallationId("owner"), InstallationId("u3")))
    check(InstallationId("u3") !in room.bannedInstallations)

    room = engine.handle(room, RoomCommand.TransferOwnership(InstallationId("owner"), ParticipantId("p2")))
    check(room.primaryOwnerInstallationId == InstallationId("u2"))
    expectViolation {
        engine.handle(room, RoomCommand.TransferOwnership(InstallationId("owner"), ParticipantId("p1")))
    }

    room = engine.handle(room, RoomCommand.Leave(ParticipantId("p1"), 100))
    room = engine.handle(room, RoomCommand.Leave(ParticipantId("p2"), 110))
    check(room.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD)
    room = engine.handle(room, RoomCommand.Tick(110 + 9 * 60 * 1000L))
    check(room.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD)
    room = engine.handle(room, RoomCommand.Tick(110 + 10 * 60 * 1000L))
    check(room.lifecycle == RoomLifecycle.DESTROYED)

    check(ProtocolVersion(1, 2).isCompatibleWith(ProtocolVersion(1, 9)))
    check(!ProtocolVersion(1, 2).isCompatibleWith(ProtocolVersion(2, 0)))

    val connection = ConnectionSupervisor()
    connection.beginInitialConnect(0)
    check(connection.update(1_000) == ConnectionState.CONNECTING)
    check(connection.update(3_000) == ConnectionState.STARTING_BACKEND)
    connection.connected()
    check(connection.state == ConnectionState.CONNECTED)
    connection.connectionLost(10_000)
    check(connection.state == ConnectionState.RECONNECTING)
    connection.connected()
    check(connection.state == ConnectionState.CONNECTED)

    // Recovery must never age out. The old 30 s window was measured in wall-clock time, so a
    // device that slept for a minute woke up already past the deadline and was told FAILED with
    // no way back into the room short of recreating it.
    connection.connectionLost(10_000)
    check(connection.update(10_000 + 30_000) == ConnectionState.RECONNECTING)
    check(connection.update(10_000 + 60 * 60_000L) == ConnectionState.RECONNECTING) {
        "A reconnecting session must keep retrying instead of failing after a fixed window"
    }
    val impatient = ConnectionSupervisor(reconnectFailureAfterMs = 30_000)
    impatient.connectionLost(0)
    check(impatient.update(30_000) == ConnectionState.FAILED) { "The finite window stays available for tests" }

    // Long outages back off instead of hammering the backend, but keep retrying.
    check(connection.retryDelayMs(0) == 250L)
    check(connection.retryDelayMs(4) == 4_000L)
    check(connection.retryDelayMs(6) == 15_000L) { "A sleeping client must back off between attempts" }
    check(connection.retryDelayMs(50) == 15_000L)

    var solo = engine.create(RoomId("solo"), participant("solo-p", "solo-owner", 0), 0)
    solo = engine.handle(solo, RoomCommand.ConnectionLost(ParticipantId("solo-p"), 1_000))
    check(solo.lifecycle == RoomLifecycle.ACTIVE) { "Short network loss must not empty the room immediately" }
    solo = engine.handle(solo, RoomCommand.ReconnectExpired(ParticipantId("solo-p"), 20_000))
    check(solo.lifecycle == RoomLifecycle.EMPTY_GRACE_PERIOD)


    var tempTest = engine.create(RoomId("temp-room"), participant("tp1", "temp-owner", 0), 0)
    tempTest = engine.handle(tempTest, RoomCommand.Join(ParticipantId("tp2"), InstallationId("temp-u2"), SessionId("temp-s2"), "B", 10))
    tempTest = engine.handle(tempTest, RoomCommand.Join(ParticipantId("tp3"), InstallationId("temp-u3"), SessionId("temp-s3"), "C", 20))
    tempTest = engine.handle(tempTest, RoomCommand.ConnectionLost(ParticipantId("tp1"), 30))
    check(tempTest.temporaryOwnerInstallationId == InstallationId("temp-u2"))
    tempTest = engine.handle(tempTest, RoomCommand.ConnectionLost(ParticipantId("tp2"), 31))
    check(tempTest.temporaryOwnerInstallationId == InstallationId("temp-u3")) { "Disconnected temporary owner must be replaced" }

    var reconnectGroup = engine.create(RoomId("reconnect-group"), participant("rg1", "rg-owner", 0), 0)
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.Join(ParticipantId("rg2"), InstallationId("rg-u2"), SessionId("rg-s2"), "B", 10))
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.ConnectionLost(ParticipantId("rg1"), 20))
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.ConnectionLost(ParticipantId("rg2"), 21))
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.ReconnectExpired(ParticipantId("rg1"), 40_000))
    check(reconnectGroup.lifecycle == RoomLifecycle.ACTIVE) { "A reconnecting participant still counts as present" }
    reconnectGroup = engine.handle(reconnectGroup, RoomCommand.Reconnect(ParticipantId("rg2"), SessionId("rg-s2-new"), 40_001))
    check(reconnectGroup.temporaryOwnerInstallationId == InstallationId("rg-u2")) { "Returning participant must regain temporary ownership when primary is absent" }


    val protectedSettings = RoomSettings(
        name = "Protected",
        visibility = RoomVisibility.HIDDEN,
        accessMode = RoomAccessMode.CLOSED,
        passwordRequired = true,
        manualApproval = true,
    )
    var protectedRoom = engine.create(RoomId("protected"), participant("protected-owner", "protected-install", 0), 0, protectedSettings)
    val verifier = RoomPassword.create("password")
    val invite = RoomInvite.createToken()
    val candidate = AdmissionCandidate(
        "request-1", ParticipantId("protected-guest"), InstallationId("protected-guest-install"),
        SessionId("protected-session"), "Guest", 1,
    )
    check(RoomAdmission.evaluate(protectedRoom, RoomAdmissionSecrets(verifier), candidate, "password", null) ==
        AdmissionDecision.Reject(AdmissionRejectionReason.CLOSED_ROOM))
    val pendingDecision = RoomAdmission.evaluate(
        protectedRoom, RoomAdmissionSecrets(verifier, setOf(RoomInvite.hashToken(invite))), candidate, "password", invite
    )
    check(pendingDecision is AdmissionDecision.Pending)
    protectedRoom = engine.handle(protectedRoom, RoomCommand.SetRoomName(InstallationId("protected-install"), "Renamed"))
    check(protectedRoom.settings.name == "Renamed")

    val generatedRoomId = RoomLocator.newRoomId()
    val parsedLocator = RoomLocator.parse(RoomLocator.link(generatedRoomId, "invite-token"))
    check(parsedLocator.roomId == generatedRoomId && parsedLocator.inviteToken == "invite-token")

    val identityService = IdentityService()
    val localIdentity = identityService.createInstallation(GuestProfile("Tester", "avatar.png", "description"))
    val authSession = identityService.createSessionId()
    val nonce = "challenge-nonce"
    val signature = identityService.signAuthenticationChallenge(localIdentity, authSession, nonce)
    check(identityService.verifyAuthenticationProof(
        localIdentity.publicKeyBase64Url,
        localIdentity.installationId,
        authSession,
        nonce,
        signature,
    ))
    check(!identityService.verifyAuthenticationProof(
        localIdentity.publicKeyBase64Url,
        localIdentity.installationId,
        authSession,
        "different-nonce",
        signature,
    ))

    val tempDir = Files.createTempDirectory("pupu-core-verification").toFile()
    try {
        val identityStore = FileIdentityStore(tempDir.resolve("identity.properties"))
        identityStore.save(localIdentity)
        check(identityStore.load() == localIdentity) { "Durable identity round-trip failed" }

        val source = ContentSource(
            id = SourceId("source-1"),
            type = SourceType.SERVICE_VIDEO,
            ownerInstallationId = InstallationId("solo-owner"),
            state = SourceState.ACTIVE,
        )
        val storedRoom = solo.copy(
            sources = mapOf(source.id to source),
            permissions = solo.permissions.withDefault(Permission.SERVICE_VIDEO, true),
        )
        val roomStore = FileRoomSnapshotStore(tempDir.resolve("rooms"))
        roomStore.save(storedRoom)
        check(roomStore.load(storedRoom.id) == storedRoom) { "Durable room snapshot round-trip failed" }
        roomStore.delete(storedRoom.id)
        check(roomStore.load(storedRoom.id) == null)
    } finally {
        tempDir.deleteRecursively()
    }


    val lanAd = LanRoomAdvertisement(
        roomId = RoomId("lan-room"),
        name = "Living room",
        tcpPort = 45123,
        hostInstallationId = InstallationId("lan-host"),
        requiresPassword = true,
        requiresApproval = false,
    )
    check(LanDiscoveryCodec.decode(LanDiscoveryCodec.encode(lanAd)) == lanAd)

    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://www.youtube.com/watch?v=jNQXAC9IVRw") == app.pupu.watch.core.playback.PlaybackProvider.YOUTUBE)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://youtu.be/jNQXAC9IVRw") == app.pupu.watch.core.playback.PlaybackProvider.YOUTUBE)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://m.youtube.com/shorts/abc") == app.pupu.watch.core.playback.PlaybackProvider.YOUTUBE)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://rutube.ru/video/abc/") == app.pupu.watch.core.playback.PlaybackProvider.RUTUBE)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://vk.com/video-1_2") == app.pupu.watch.core.playback.PlaybackProvider.VK)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://vkvideo.ru/@user/video1") == app.pupu.watch.core.playback.PlaybackProvider.VK)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://cdn.example.com/movie.mp4") == app.pupu.watch.core.playback.PlaybackProvider.DIRECT)
    check(app.pupu.watch.core.playback.PlaybackProviders.detect(null) == app.pupu.watch.core.playback.PlaybackProvider.DIRECT)

    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://www.youtube.com/watch?v=jNQXAC9IVRw")?.id == "jNQXAC9IVRw")
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://youtu.be/jNQXAC9IVRw")?.id == "jNQXAC9IVRw")
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://m.youtube.com/shorts/abc123")?.id == "abc123")
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://rutube.ru/video/4f4b0f8f0f7a4f0f/")?.id == "4f4b0f8f0f7a4f0f")
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://rutube.ru/play/embed/4f4b0f8f0f7a4f0f")?.id == "4f4b0f8f0f7a4f0f")
    // RuTube private and short-play links must yield the real id, not a route word ("private"/"play").
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://rutube.ru/video/private/9a8b7c6d5e4f3a2b1c0d/")?.id == "9a8b7c6d5e4f3a2b1c0d")
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://rutube.ru/play/9a8b7c6d5e4f3a2b1c0d/")?.id == "9a8b7c6d5e4f3a2b1c0d")
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://rutube.ru/video/private/") == null)
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://vk.com/video-21886133_4562390")?.let { it.id to it.ownerId } == ("4562390" to "-21886133"))
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://vkvideo.ru/@user/video-1_12345")?.let { it.id to it.ownerId } == ("12345" to "-1"))
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://vk.com/video_ext.php?oid=-12345&id=4567890")?.let { it.id to it.ownerId } == ("4567890" to "-12345"))
    check(app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://cdn.example.com/movie.mp4") == null)
    check(app.pupu.watch.core.playback.PlaybackProviders.embedUrl("https://rutube.ru/video/abc123/") == "https://rutube.ru/play/embed/abc123")
    check(app.pupu.watch.core.playback.PlaybackProviders.embedUrl("https://vk.com/video-21886133_4562390") == "https://vk.com/video_ext.php?oid=-21886133&id=4562390")
    check(app.pupu.watch.core.playback.PlaybackProviders.embedUrl("https://www.youtube.com/watch?v=jNQXAC9IVRw") == null)
    check(app.pupu.watch.core.playback.PlaybackProviders.embedUrl("https://cdn.example.com/movie.mp4") == null)
    // Stage 6: unified player — Google Drive share links resolve to a direct stream for the native player.
    // confirm=t skips the virus-scan interstitial HTML that Drive returns for files >100MB.
    check(app.pupu.watch.core.playback.PlaybackProviders.detect("https://drive.google.com/file/d/1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS/view?usp=sharing") == app.pupu.watch.core.playback.PlaybackProvider.DIRECT)
    check(app.pupu.watch.core.playback.PlaybackProviders.directUrl("https://drive.google.com/file/d/1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS/view?usp=sharing") == "https://drive.usercontent.google.com/download?id=1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS&export=download&confirm=t")
    check(app.pupu.watch.core.playback.PlaybackProviders.directUrl("https://drive.google.com/open?id=1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS") == "https://drive.usercontent.google.com/download?id=1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS&export=download&confirm=t")
    check(app.pupu.watch.core.playback.PlaybackProviders.directUrl("https://drive.usercontent.google.com/download?id=1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS&export=download") == "https://drive.usercontent.google.com/download?id=1UEujz9tGH1teLW6OhbLEl8eUBIRzcBPS&export=download&confirm=t")
    check(app.pupu.watch.core.playback.PlaybackProviders.directUrl("https://cdn.example.com/movie.mp4") == "https://cdn.example.com/movie.mp4")
    check(app.pupu.watch.core.playback.PlaybackProviders.directUrl(null) == null)
    // Stage 6: shared player page exposes one uniform API for all web providers.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("window.PupuPlayer"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("player:setCurrentTime"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("js_api=1"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("youtube.com/iframe_api"))
    // Stage 6 fixes: preloaded YouTube IFrame API + live-player reuse via loadVideoById.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("loadVideoById"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("onYouTubeIframeAPIReady"))
    // §119: viewer-local sound and YouTube service captions on the shared page.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("volume: function"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("player:setVolume"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("cc_load_policy"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("captions: function"))
    // Uniform chrome: the YouTube embed is chromeless (controls:0) — the app transport bar is
    // the single control surface for every provider.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("controls: 0"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("modestbranding"))
    // Honest player errors: YouTube 150/101 (embedding disallowed) and RuTube unavailability hint.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("владелец запретил встраивание"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("заблокировано в вашем регионе"))
    // VK and RuTube errors must name a cause instead of dumping a bare provider code.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function vkErrorMessage"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function rutubeErrorMessage"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("видео приватное"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("временно недоступно"))

    // Direct HLS: the host resolves a stream URL and the page plays it in <video> (native pipeline
    // on Android) or through hls.js (desktop, where the page is same-origin with the local proxy).
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("spec.provider === 'hls'"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function loadHls"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function bootHlsJs"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("hlsEngine.destroy"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("adapter === 'hls'"))
    // Quality selector: level list in the S-state push, &levels=1 for the transcode path,
    // and one uniform command for hls.js (engine.currentLevel) and transcode (proxy restart).
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("quality: function"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function setQuality"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function fetchQualityList"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("&levels=1"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("q: S.q, levels: S.levels"))

    // Direct channel (protocol 1.7 / p2p-v1): the room socket relays only SDP/ICE, the bytes of
    // a shared local file go over a DataChannel with a 4-byte big-endian offset prefix.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("window.PupuP2P"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("new RTCPeerConnection"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("createDataChannel('pupu'"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("pc.createOffer"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("pc.createAnswer"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("binaryType = 'arraybuffer'"))
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("(off >>> 24) & 255")) { "offset framing must survive" }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("p2pEmit('deliver'")) { "viewer must hand windows to the host" }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("p2pEmit('need'")) { "owner must ask the host for file bytes" }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("kind === 'P' ? 'P:'")) { "P2P messages need their own channel prefix" }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("onP2pJson")) { "Android bridge must expose the P2P channel" }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("supported: function")) { "WebRTC availability must be queryable" }

    // Web source (§122, plan slice 2): the page stays a dumb pipe — it parses incoming binary
    // according to a mode the host sets, forwards peer control strings untouched, queues what
    // was written before the channel opened, and hands framed messages to the host as-is.
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("pageMode: function")) {
        "the host must be able to switch the binary parser"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("pageSend: function")) {
        "control strings need a host entry point"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("frame: function")) {
        "framed messages need a host entry point"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("st.mode === 'page'")) {
        "the page must know which binary format it parses"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("p2pEmit('page_frame'")) {
        "frames must reach the host untouched"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("p2pEmit(m.t")) {
        "peer control messages (page_on/off/ack/meta/state) must be forwarded as-is"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("p2pFlush")) {
        "messages queued before the channel opens must be flushed on open"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("outbox = []")) {
        "a reconnect must start with an empty outbox"
    }
    // §123: the page keeps two independent channels, and since multi-peer each of them is a
    // MAP of peers — one connection per remote installationId, broadcasts to all of them,
    // point-to-point replies (put) routed by peer id, and `peer` stamped on every message
    // the host acts on (need/open/closed/page_on/off/ack).
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("screen: { mode: 'page', peers: {}")) {
        "the page must keep a separate screen channel with its own peer map"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("audio: { mode: 'page', peers: {}")) {
        "the page must keep the audio channel (§66) with its own peer map"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("function peerOf(name, id)")) {
        "peers must be addressed by the other side's installationId"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("m.peer = id")) {
        "control messages must be stamped with their sender"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("peer: id })")) {
        "need/open/closed must carry the peer they belong to"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("put: function (off, b64, peer)")) {
        "window answers must be routable to the viewer that asked"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("eachPeer(name, function (id, c)")) {
        "frames must fan out to every peer of the channel"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("ch: name")) {
        "signalling must name its channel so the far side routes it to the right peer"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("p2pEmit('page_frame', { b64: p2pB64(u8), ch:")) {
        "frames must be tagged with their channel"
    }

    // Spec §122 / protocol 1.8: the render mode round-trips, and a source published without the
    // field (a client older than web-source-v1) still plays as media.
    val pageSource = app.pupu.watch.core.playback.PlaybackSource(
        id = SourceId("src-web"),
        url = "https://example.org/",
        title = "Сайт",
        ownerInstallationId = InstallationId("i_owner"),
        ownerNickname = "Owner",
        state = app.pupu.watch.core.source.SourceState.ACTIVE,
        playing = true,
        positionMs = 0L,
        anchorAtMs = 0L,
        rate = 1.0,
        startedAtMs = 0L,
        render = app.pupu.watch.core.playback.PlaybackRender.PAGE,
    )
    val pageWire = app.pupu.watch.core.playback.PlaybackWireCodec.encode(
        app.pupu.watch.core.playback.PlaybackState(pageSource, emptyList(), emptyList(), 1L),
    )
    check(
        app.pupu.watch.core.playback.PlaybackWireCodec.decode(mapOf("playback" to pageWire))
            .source?.render == app.pupu.watch.core.playback.PlaybackRender.PAGE,
    ) { "PAGE must survive the wire" }
    @Suppress("UNCHECKED_CAST")
    val sourceWire = pageWire["source"] as MutableMap<String, Any?>
    sourceWire.remove("render")
    val legacyWire = mapOf(
        "playback" to mapOf(
            "source" to sourceWire,
            "queue" to emptyList<Any?>(),
            "suggestions" to emptyList<Any?>(),
            "serverTimeMs" to 1L,
        ),
    )
    check(
        app.pupu.watch.core.playback.PlaybackWireCodec.decode(legacyWire).source?.render ==
            app.pupu.watch.core.playback.PlaybackRender.MEDIA,
    ) { "an absent render must mean MEDIA" }
    check(app.pupu.watch.core.playback.PlaybackRules.validateRender(null) == app.pupu.watch.core.playback.PlaybackRender.MEDIA)
    val badRender = runCatching { app.pupu.watch.core.playback.PlaybackRules.validateRender("CANVAS") }.exceptionOrNull()
    check(
        badRender is app.pupu.watch.core.playback.PlaybackRuleViolation &&
            badRender.code == "PLAYBACK_RENDER_INVALID",
    ) { "an unknown render mode must be refused, was $badRender" }

    // Spec §62 (plan slice 5 of §122): the mask script is injected into the site browser and
    // its geometry can be scaled onto a frame of any size without a browser in the loop.
    val maskScript = app.pupu.watch.core.playback.PageMask.SCRIPT
    check(maskScript.contains("__pupuMaskInstalled")) { "the script must be idempotent" }
    check(maskScript.contains("'password'")) { "password inputs must be masked" }
    check(maskScript.contains("'cc-'")) { "payment inputs must be masked" }
    check(maskScript.contains("'M:'")) { "desktop must receive pushes over the message router" }
    check(maskScript.contains("PupuMask")) { "Android must receive pushes over its bridge" }
    check(maskScript.contains("__pupuMaskPush")) { "an on-demand refresh must be available" }
    val maskState = requireNotNull(
        app.pupu.watch.core.playback.PageMask.parse("""{"rects":[[10,20,30,40],[1,2,3,4,5]],"vw":100,"vh":50}"""),
    ) { "a well-formed mask payload must parse" }
    check(
        maskState.rects.size == 2 &&
            maskState.rects[0] == app.pupu.watch.core.playback.PageMaskRect(10.0, 20.0, 30.0, 40.0),
    ) { "rectangles must parse in order, was ${maskState.rects}" }
    val scaledMask = app.pupu.watch.core.playback.PageMask.scaled(maskState, 200, 100)
    check(scaledMask[0] == app.pupu.watch.core.playback.PageMaskRect(20.0, 40.0, 60.0, 80.0)) {
        "the mask must scale with the frame, was ${scaledMask[0]}"
    }
    check(app.pupu.watch.core.playback.PageMask.parse("not json") == null) { "junk must be ignored" }
    check(app.pupu.watch.core.playback.PageMask.parse("""{"rects":"x","vw":1,"vh":1}""") == null) {
        "a malformed payload must be ignored"
    }

    // Provider payloads are JSON; escapes (\u0026 inside query strings) must survive parsing.
    val streamRoot = app.pupu.watch.core.playback.MiniJson.parse(
        """{"video_balancer":{"default":"https://bl.rutube.ru/route/x.m3u8?sign=a\u0026expire=9"}}""",
    )
    check(
        app.pupu.watch.core.playback.MiniJson.str(streamRoot, "video_balancer", "default") ==
            "https://bl.rutube.ru/route/x.m3u8?sign=a&expire=9",
    ) { "Unicode escapes in JSON strings must be decoded" }
    val nested = app.pupu.watch.core.playback.MiniJson.parse("""{"a":[1,2,{"b":true}],"n":null,"s":"x"}""")
    check(nested is Map<*, *>)
    check(app.pupu.watch.core.playback.MiniJson.str(nested, "s") == "x")
    check(app.pupu.watch.core.playback.MiniJson.str(nested, "missing", "deep") == null)
    check(app.pupu.watch.core.playback.MiniJson.parse("not json at all") == null)
    check(app.pupu.watch.core.playback.MiniJson.parse("") == null)

    // Manifest rewrite keeps tag lines intact and routes every referenced URI through the proxy.
    val proxyPrefix = "http://127.0.0.1:9000/hls?u="
    val playlist = "#EXTM3U\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\n" +
        "variant/low.m3u8\n" +
        "#EXTINF:4.0,\n" +
        "#EXT-X-MAP:URI=\"init.mp4\"\n" +
        "seg1.ts\n" +
        "#EXT-X-ENDLIST\n"
    val rewritten = app.pupu.watch.core.playback.HlsPlaylist.rewrite(
        playlist,
        "https://bl.rutube.ru/route/master.m3u8?sign=x",
        proxyPrefix,
    )
    fun proxied(url: String) = proxyPrefix + java.net.URLEncoder.encode(url, "UTF-8")
    check(rewritten.contains(proxied("https://bl.rutube.ru/route/variant/low.m3u8"))) { "Relative playlist reference" }
    check(rewritten.contains(proxied("https://bl.rutube.ru/route/seg1.ts"))) { "Relative segment reference" }
    check(rewritten.contains(proxied("https://bl.rutube.ru/route/init.mp4"))) { "URI attribute inside a tag" }
    check(rewritten.contains("#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720")) { "Tag lines stay untouched" }
    check(rewritten.contains("#EXT-X-ENDLIST"))
    check(app.pupu.watch.core.playback.HlsPlaylist.rewrite("garbage", "not a url", proxyPrefix) == "garbage")

    // The relay only ever talks to known provider hosts.
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("bl.rutube.ru"))
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("river-1.rutube.ru"))
    // RuTube hands out variant playlists on its CDN, which lives outside the rutube.ru zone.
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("river-ntv-rtk-d408.rtbcdn.ru"))
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("VK.COM"))
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("usercontent.rutube.ru"))
    check(!app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("evil.example.com"))
    check(!app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("rutube.ru.evil.example.com"))
    check(!app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost(null))
    check(app.pupu.watch.core.playback.StreamResolver.httpGet("https://evil.example.com/manifest.m3u8") == null)
    check(app.pupu.watch.core.playback.StreamResolver.resolve(
        app.pupu.watch.core.playback.PlaybackVideoRef(app.pupu.watch.core.playback.PlaybackProvider.YOUTUBE, "x"),
    ) == null) { "Only providers with a public stream endpoint get a direct URL" }

    // VK: без токена доступен только анонимный embed-страница, в которой лежит готовый CDN-манифест;
    // payload — HTML, поэтому значение читается по ключу с разэйпом косой скобки.
    val vkPage = "<script>var o={\"hls\":\"https:\\/\\/vkvd463.okcdn.ru\\/video.m3u8?a=1&b=2\"," +
        "\"hls_fmp4\":\"https:\\/\\/vkvd463.okcdn.ru\\/f.m3u8\"};</script>"
    check(app.pupu.watch.core.playback.StreamResolver.jsonStringValue(vkPage, "\"hls\":\"") ==
        "https://vkvd463.okcdn.ru/video.m3u8?a=1&b=2") { "VK HLS manifest must be unescaped" }
    check(app.pupu.watch.core.playback.StreamResolver.jsonStringValue(vkPage, "\"hls_fmp4\":\"") ==
        "https://vkvd463.okcdn.ru/f.m3u8") { "fMP4 fallback" }
    val vkUnicode = "{\"hls\":\"a\\u0026b\"}"
    check(app.pupu.watch.core.playback.StreamResolver.jsonStringValue(vkUnicode, "\"hls\":\"") == "a&b") {
        "Unicode escapes must be decoded"
    }
    check(app.pupu.watch.core.playback.StreamResolver.jsonStringValue("{\"hls\":null}", "\"hls\":\"") == null) {
        "A null value is not a quoted string"
    }
    check(app.pupu.watch.core.playback.StreamResolver.jsonStringValue("no payload", "\"hls\":\"") == null)
    check(app.pupu.watch.core.playback.StreamResolver.jsonStringValue("", "") == null)

    val vkRef = app.pupu.watch.core.playback.PlaybackProviders.videoRef("https://vkvideo.ru/video-86858691_456239157")
    check(vkRef?.ownerId == "-86858691" && vkRef.id == "456239157") { "VK owner id keeps its sign" }

    // VK CDN живёт в зоне okcdn.ru и ждёт Referer от vk.com, а не от rutube.ru.
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("vkvd463.okcdn.ru"))
    check(!app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("okcdn.ru.evil.example.com"))
    // YouTube CDN: HLS manifests/segments of the native YouTube path (desktop HLS fallback).
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("manifest.googlevideo.com"))
    check(app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("rr2---sn-gvnuxaxjvh-axqd.googlevideo.com"))
    check(!app.pupu.watch.core.playback.StreamResolver.isAllowedMediaHost("googlevideo.com.evil.example.com"))
    check(app.pupu.watch.core.playback.StreamResolver.refererFor("https://vkvd463.okcdn.ru/video.m3u8") == "https://vk.com/")
    check(app.pupu.watch.core.playback.StreamResolver.refererFor("https://bl.rutube.ru/route/x.m3u8") == "https://rutube.ru/")
    check(app.pupu.watch.core.playback.StreamResolver.refererFor("https://evil.example.com/x.m3u8") == null)
    check(app.pupu.watch.core.playback.StreamResolver.refererFor("https://rr2---sn-gvnuxaxjvh-axqd.googlevideo.com/videoplayback?x=1") == null)

    // Общий релей (desktop-сервер и Android-перехват одного и того же кода).
    val relay = app.pupu.watch.core.playback.HlsRelay
    check(relay.prefix("https://app.pupu.local/") == "https://app.pupu.local/hls?u=") { "App origin prefix" }
    check(relay.prefix("http://127.0.0.1:8080") == "http://127.0.0.1:8080/hls?u=") { "Loopback prefix" }
    check(relay.param("u=https%3A%2F%2Fbl.rutube.ru%2Fa.m3u8&fmt=webm&pos=42", "u") == "https://bl.rutube.ru/a.m3u8")
    check(relay.param("u=x&fmt=webm&pos=42", "fmt") == "webm" && relay.param("u=x&fmt=webm&pos=42", "pos") == "42")
    check(relay.param("fmt=webm", "u") == null) { "Only the declared parameter is read" }
    check(relay.param("u=x&levels=1", "levels") == "1") { "Quality list request" }
    check(relay.param("u=x&fmt=webm&q=2", "q") == "2") { "Transcode quality pick" }

    // Master playlist → variant list: the transcode quality selector (§ «нет настройки качества»).
    val master = "#EXTM3U\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=426x240\n" +
        "low/index.m3u8\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720\n" +
        "https://hi.example.com/hi.m3u8\n"
    val variants = app.pupu.watch.core.playback.HlsPlaylist.parseVariants(
        master,
        "https://bl.rutube.ru/route/master.m3u8",
    )
    check(variants.size == 2) { "Both EXT-X-STREAM-INF entries" }
    check(variants[0].bandwidth == 400000 && variants[0].height == 240 && variants[0].width == 426)
    check(variants[0].url == "https://bl.rutube.ru/route/low/index.m3u8") { "Relative variant URIs resolve against the master" }
    check(variants[1].url == "https://hi.example.com/hi.m3u8") { "Absolute variant URIs stay intact" }
    check(app.pupu.watch.core.playback.HlsPlaylist.pickVariant(variants, -1)?.bandwidth == 2500000) {
        "Default transcode quality is the highest bitrate, not ffmpeg's arbitrary pick"
    }
    check(app.pupu.watch.core.playback.HlsPlaylist.pickVariant(variants, 0)?.height == 240)
    check(app.pupu.watch.core.playback.HlsPlaylist.pickVariant(variants, 9)?.bandwidth == 2500000) {
        "Out-of-range index falls back to the best variant (keeps the transcode playing)"
    }
    check(
        app.pupu.watch.core.playback.HlsPlaylist.parseVariants("#EXTM3U\n#EXTINF:4.0,\nseg.ts\n", "https://x/y.m3u8").isEmpty(),
    ) { "Media playlists carry no variants" }

    // Демуксированный мастер (YouTube): варианты — видео без звука, аудио живёт в #EXT-X-MEDIA
    // со своим GROUP-ID, на вариант ссылается атрибут AUDIO. Без этого парсинга транскодер
    // получал бы видео-only URL → WebM без opus → CHUNK_DEMUXER_ERROR_APPEND_FAILED.
    val demuxed = "#EXTM3U\n" +
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"233\",DEFAULT=YES,URI=\"audio/233.m3u8\"\n" +
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"234\",URI=\"audio/234.m3u8\"\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=311763,RESOLUTION=640x360,AUDIO=\"233\"\n" +
        "video/18.m3u8\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=150000,RESOLUTION=256x144\n" +
        "video/92.m3u8\n"
    val demuxedVariants = app.pupu.watch.core.playback.HlsPlaylist.parseVariants(
        demuxed,
        "https://manifest.googlevideo.com/api/manifest/hls_variant/master.m3u8",
    )
    check(demuxedVariants.size == 2) { "Both demuxed variants" }
    check(
        demuxedVariants[0].audioUrl ==
            "https://manifest.googlevideo.com/api/manifest/hls_variant/audio/233.m3u8",
    ) { "AUDIO group URI resolves against the master" }
    check(demuxedVariants[1].audioUrl == null) { "Variant without AUDIO stays muxed (single input)" }
    val levelsJson = relay.levelsJson(variants)
    check(levelsJson == """[{"i":0,"h":240,"bw":400000},{"i":1,"h":720,"bw":2500000}]""") {
        "Level list JSON in the exact key order the page/clients parse"
    }
    check(relay.param(null, "u") == null && relay.param("", "u") == null)
    check(relay.serve(null, null, "x").status == 400) { "Missing stream is rejected offline" }
    check(relay.serve("u=", null, "x").status == 400)
    check(relay.serve("u=" + java.net.URLEncoder.encode("https://evil.example.com/a.m3u8", "UTF-8"), null, "x").status == 403) {
        "Foreign host is rejected before any upstream I/O"
    }
    check(relay.script().isNotEmpty()) { "hls.min.js ships with core" }

    // Длительность VOD-плейлиста — сумма #EXTINF; мастер-плейлист и мусор не дают длительности.
    val mediaPlaylist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:10.5,\nseg1.ts\n#EXTINF:4.25,\nseg2.ts\n#EXT-X-ENDLIST\n"
    check(relay.playlistDurationSeconds(mediaPlaylist) == 14.75) { "EXTINF sum" }
    check(relay.playlistDurationSeconds("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nv.m3u8\n") == 0.0) { "Master has no duration" }
    check(relay.playlistDurationSeconds("not a playlist") == 0.0)
    check(relay.playlistDurationSeconds("#EXTM3U\n#EXTINF:not-a-number,\nx.ts\n") == 0.0)

    // Транскодер: ffmpeg не ищем в тестах, но состав аргументов фиксируем.
    val transcodeArgs = app.pupu.watch.core.playback.WebmTranscoder.arguments(
        "ffmpeg",
        "https://bl.rutube.ru/master.m3u8",
        12.5,
    )
    check(transcodeArgs.take(2) == listOf("ffmpeg", "-nostdin")) { "Non-interactive ffmpeg" }
    check(transcodeArgs[transcodeArgs.indexOf("-ss") + 1] == "12.500") { "Input seek is fractional-safe" }
    check(transcodeArgs.indexOf("-i") < transcodeArgs.indexOf("-vf")) { "Seek precedes the input" }
    check(transcodeArgs[transcodeArgs.indexOf("-c:v") + 1] == "libvpx") { "VP8 for MSE" }
    check(transcodeArgs[transcodeArgs.indexOf("-c:a") + 1] == "libopus") { "Opus for WebM" }
    check(transcodeArgs[transcodeArgs.indexOf("-f") + 1] == "webm" && transcodeArgs.last() == "pipe:1")
    check(transcodeArgs[transcodeArgs.indexOf("-user_agent") + 1] == app.pupu.watch.core.playback.StreamResolver.USER_AGENT) {
        "Provider identity is forwarded"
    }
    check(app.pupu.watch.core.playback.WebmTranscoder.CODECS == "vp8,opus") { "Codecs string matches the page default" }

    // ffmpeg едет В ПАКЕТЕ: копия рядом с лаунчером/джаром ищется первой — без неё на чужой
    // машине (нет ffmpeg в PATH) транскод отвечает 501 и RuTube/VK/YouTube не играют.
    run {
        val saved = System.getProperty("jpackage.app-path")
        val launcher = java.io.File("C:/pupu-app/PupuWatch.exe")
        System.setProperty("jpackage.app-path", launcher.absolutePath)
        try {
            val dirs = app.pupu.watch.core.playback.WebmTranscoder.bundledDirs()
            check(dirs.firstOrNull() == launcher.parentFile.absoluteFile) {
                "Bundled ffmpeg must be looked up next to the launcher first, was $dirs"
            }
        } finally {
            if (saved == null) System.clearProperty("jpackage.app-path")
            else System.setProperty("jpackage.app-path", saved)
        }
    }

    // Демуксированный поток: ffmpeg получает два входа (видео + аудио-плейлист), аудио берётся
    // из карты 1:a:0; входные опции повторяются, потому что -ss/-user_agent действуют только на
    // следующий -i.
    val splitArgs = app.pupu.watch.core.playback.WebmTranscoder.arguments(
        "ffmpeg",
        "https://manifest.googlevideo.com/v/18.m3u8",
        12.5,
        "https://manifest.googlevideo.com/a/233.m3u8",
    )
    check(splitArgs.count { it == "-i" } == 2) { "Separate audio playlist is a second ffmpeg input" }
    check(splitArgs[splitArgs.indexOf("-i") + 1] == "https://manifest.googlevideo.com/v/18.m3u8")
    check(splitArgs[splitArgs.lastIndexOf("-i") + 1] == "https://manifest.googlevideo.com/a/233.m3u8")
    check(splitArgs.count { it == "-ss" } == 2 && splitArgs[splitArgs.indexOf("-ss") + 1] == "12.500") {
        "Both inputs seek to the same position"
    }
    check(splitArgs.count { it == "-user_agent" } == 2) { "Input options repeat per input" }
    check(splitArgs[splitArgs.indexOf("-map") + 1] == "0:v:0")
    check(splitArgs[splitArgs.lastIndexOf("-map") + 1] == "1:a:0") { "Audio comes from the second input" }
    check("0:a:0?" !in splitArgs) { "No muxed-audio map when audio rides a separate input" }
    check(transcodeArgs.count { it == "-i" } == 1 && "0:a:0?" in transcodeArgs) {
        "Muxed playlists keep the single-input shape (RuTube/VK unchanged)"
    }
    check(transcodeArgs[transcodeArgs.indexOf("-g") + 1] == "60" && splitArgs[splitArgs.indexOf("-g") + 1] == "60") {
        "Pinned 2s GOP on both paths: a desynced decoder otherwise waits out the build-dependent " +
            "keyframe interval while audio keeps playing over a frozen picture"
    }

    // Транскодер: ffmpeg пишет Cluster Timecode беззнаковой минимальной шириной (0xB5 = 181 мс),
    // а Chromium читает EBML-поля как знаковые → «Got a block with a timecode before the previous
    // block». Фиксер расширяет только Timecode, остальной поток должен пройти байт-в-байт.
    val fixer = app.pupu.watch.core.playback.WebmTimecodeFixer
    fun fixtureOf(clusterBody: ByteArray): ByteArray =
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x81.toByte(), 0x00) +
            byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67, 0x01, -1, -1, -1, -1, -1, -1, -1) +
            byteArrayOf(0x1F, 0x43, 0xB6.toByte(), 0x75) +
            app.pupu.watch.core.playback.WebmTimecodeFixer.sizeVint(clusterBody.size.toLong()) + clusterBody

    fun fixture(timecode: ByteArray): ByteArray {
        // Размер элемента — EBML vint (0x81 = 1), а не сырое число.
        val body = byteArrayOf(0xE7.toByte(), (0x80 or timecode.size).toByte()) + timecode +
            byteArrayOf(0xA3.toByte(), 0x84.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
        return fixtureOf(body)
    }

    fun fixedTimecode(webm: ByteArray): Pair<Long, Int> {
        var p = 4 + 1 + 1 // EBML: id + 1-byte size + body
        p += 4 + 8 // Segment: id + unknown-size vint
        check(webm[p] == 0x1F.toByte() && webm[p + 1] == 0x43.toByte()) { "Cluster id" }
        p += 4
        var m = 0x80
        while (webm[p].toInt() and m == 0) { m = m ushr 1; p++ }
        p++ // cluster size vint
        check(webm[p] == 0xE7.toByte()) { "Timecode must stay the first cluster child" }
        p++
        val width = webm[p].toInt() and 0x7F // single-byte vint (width 1..4 < 127)
        p++
        var value = 0L
        for (k in 0 until width) value = (value shl 8) or (webm[p + k].toLong() and 0xFFL)
        return value to width
    }

    fun fixed(bytes: ByteArray): ByteArray = fixer.wrap(bytes.inputStream()).readBytes()

    val tiny = fixture(byteArrayOf(0x64)) // 100 мс — уже знаково-безопасно
    check(fixed(tiny).contentEquals(tiny)) { "Safe timecodes must pass through untouched" }

    val oneByte = fixture(byteArrayOf(0xB5.toByte())) // 181 мс: 1 байт знаковый читается как -75
    check(fixedTimecode(fixed(oneByte)) == 181L to 2) { "One-byte timecode must widen to two" }
    check(fixed(oneByte).size == oneByte.size + 1) { "Only the timecode grows" }

    val twoByte = fixture(byteArrayOf(0x80.toByte(), 0xE5.toByte())) // 32997 мс: знаковый читается как -32539
    val gotTwo = fixedTimecode(fixed(twoByte))
    check(gotTwo == 32997L to 3) { "Two-byte timecode must widen to a signed-safe width (got $gotTwo)" }
    check(fixed(twoByte).size == twoByte.size + 1)

    check(fixer.wrap(java.io.ByteArrayInputStream(ByteArray(0))).readBytes().isEmpty()) {
        "An empty stream must stay empty"
    }

    // Chromium (webm_cluster_parser.cc: OnBlock) держит один last_block_timecode_ на обе
    // дорожки и сравнивает *относительные* таймкоды блоков в порядке файла внутри кластера:
    // ffmpeg пишет audio(101) до video(100) → фиксер обязан стабильно отсортировать блоки.
    fun simpleBlock(track: Int, rel: Int, payload: Int): ByteArray {
        val block = byteArrayOf(
            (0x80 or track).toByte(), (rel shr 8).toByte(), (rel and 0xFF).toByte(),
            0x80.toByte(), payload.toByte(),
        )
        return byteArrayOf(0xA3.toByte(), (0x80 or block.size).toByte()) + block
    }
    val tcZero = byteArrayOf(0xE7.toByte(), 0x81.toByte(), 0x00)
    val ffmpegOrder = fixtureOf(tcZero + simpleBlock(2, 101, 0x11) + simpleBlock(1, 100, 0x22))
    val fileOrder = fixtureOf(tcZero + simpleBlock(1, 100, 0x22) + simpleBlock(2, 101, 0x11))
    check(fixed(ffmpegOrder).contentEquals(fileOrder)) {
        "SimpleBlocks must arrive in non-decreasing relative timecode order"
    }

    // §119 (проигрыватель): внешние субтитры — парсинг SRT/VTT, дорожки, тайминги, временной сдвиг.
    val srtSample = "\uFEFF1\r\n00:00:01,000 --> 00:00:03,500\r\nHello <i>world</i>\r\nsecond line\r\n\r\n" +
        "2\r\n00:00:05,000 --> 00:00:07,000\r\n{\\an8}Second cue\r\n\r\n"
    val srtTrack = app.pupu.watch.core.playback.Subtitles.parse("movie.en.srt", srtSample)
        ?: error("SRT parsing must produce a track")
    check(srtTrack.label == "movie.en" && srtTrack.language == "en")
    check(app.pupu.watch.core.playback.Subtitles.parse("movie_ru.srt", srtSample)?.language == "ru") { "Underscore language suffix" }
    check(srtTrack.cues.size == 2) { "Both SRT cues must be parsed" }
    check(srtTrack.cues[0].text == "Hello world\nsecond line") { "Tags must be stripped, lines joined" }
    check(srtTrack.cues[0].startMs == 1_000L && srtTrack.cues[0].endMs == 3_500L)
    check(srtTrack.cues[1].text == "Second cue") { "SRT positioning override must be stripped" }

    check(srtTrack.cueAt(999) == null)
    check(srtTrack.cueAt(1_000)?.text?.startsWith("Hello") == true) { "Cue start is inclusive" }
    check(srtTrack.cueAt(3_499)?.text?.startsWith("Hello") == true)
    check(srtTrack.cueAt(3_500) == null) { "Cue end is exclusive" }
    check(srtTrack.cueAt(5_000)?.text == "Second cue")
    check(srtTrack.cueAt(6_999)?.text == "Second cue")
    check(srtTrack.cueAt(7_000) == null)
    // §70: viewer-local time shift moves the probe inside the first cue.
    check(srtTrack.cueAt(4_500, delayMs = 2_000)?.text?.startsWith("Hello") == true)
    check(srtTrack.cueAt(1_500, delayMs = 500)?.text == "Hello world\nsecond line")
    check(srtTrack.cueAt(3_000, delayMs = -2_000)?.text == "Second cue")

    val vttSample = "WEBVTT\n\nNOTE a comment block without timing\nstill a comment\n\nintro\n00:01.000 --> 00:04.000 align:start\n<b>Hi</b>\n"
    val vttTrack = app.pupu.watch.core.playback.Subtitles.parse("subs.vtt", vttSample) ?: error("VTT parsing must produce a track")
    check(vttTrack.language == null && vttTrack.label == "subs")
    check(vttTrack.cues.size == 1 && vttTrack.cues[0].text == "Hi")
    check(vttTrack.cues[0].startMs == 1_000L && vttTrack.cues[0].endMs == 4_000L)
    check(app.pupu.watch.core.playback.Subtitles.parse("notes.txt", "just plain text") == null)
    check(app.pupu.watch.core.playback.Subtitles.parse("broken.srt", "1\n00:00:09,000 --> 00:00:05,000\nbad") == null)

    val appearance = app.pupu.watch.core.playback.SubtitleAppearance()
    check(appearance.position == app.pupu.watch.core.playback.SubtitlePosition.BOTTOM)
    check(appearance.backgroundRgba() == "rgba(0,0,0,0.65)")
    check(appearance.backgroundArgb() == "#A5000000")
    check(app.pupu.watch.core.playback.SubtitleAppearance().withScale(9.0).scale == 2.5)
    check(app.pupu.watch.core.playback.SubtitleAppearance().withOffsetMs(999_999).offsetMs == 30_000L)
    check(app.pupu.watch.core.playback.SubtitleAppearance().withColors("#ff0000", "zzz").let { it.textColor to it.backgroundColor } ==
        ("#FF0000" to "#000000"))

    // §124 (multi-view): the room keeps a map of independently controlled playback streams
    // next to the primary playback_state. The engine mints the sourceId, gates start with
    // SERVICE_VIDEO (owner bypass), caps the map, restricts stop to the stream's owner or
    // the room owner and cleans the map when the owner leaves — the same decisions the
    // backend's decidePlaybackStream* makes, raised as PlaybackRuleViolation so a LAN client
    // sees the same codes the internet backend sends.
    check(app.pupu.watch.core.protocol.Protocol.FEATURE_MULTI_VIEW == "multi-view-v1") {
        "multi-view must stay a flag-only extension, like screen-share-v1"
    }
    // §124 (разрез 2): the page's dynamic channels and the protocol constant agree — a
    // stream is keyed `src:<sourceId>`, created on demand, and an unknown name is refused
    // instead of quietly landing in 'media'.
    check(app.pupu.watch.core.protocol.Protocol.P2P_CHANNEL_STREAM_PREFIX == "src:") {
        "stream channels must be keyed src:<sourceId>"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("name.indexOf('src:') === 0")) {
        "the page must create dynamic src: channels get-or-create"
    }
    check(app.pupu.watch.core.playback.PupuPlayerPage.HTML.contains("return CH[name] ? name : null")) {
        "an unknown channel must be refused instead of falling back to media"
    }
    val mvEngine = RoomEngine()
    var mvRoom = mvEngine.create(RoomId("mv-room"), participant("p1", "mv-owner", 0), 0)
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.Join(ParticipantId("p2"), InstallationId("mv-guest"), SessionId("s2"), "Guest", 10))

    // SERVICE_VIDEO defaults to false: a plain participant is refused before any state changes.
    expectPlaybackViolation {
        mvEngine.handle(
            mvRoom,
            RoomCommand.PlaybackStreamStart(
                InstallationId("mv-guest"),
                "https://example.com/nope.mp4",
                null,
                null,
                app.pupu.watch.core.playback.PlaybackRender.MEDIA,
                null,
                20,
            ),
        )
    }
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.SetDefaultPermission(InstallationId("mv-owner"), Permission.SERVICE_VIDEO, true))
    mvRoom = mvEngine.handle(
        mvRoom,
        RoomCommand.PlaybackStreamStart(
            InstallationId("mv-owner"), "https://example.com/a.mp4", "A", null,
            app.pupu.watch.core.playback.PlaybackRender.MEDIA, 1_000L, 30,
        ),
    )
    mvRoom = mvEngine.handle(
        mvRoom,
        RoomCommand.PlaybackStreamStart(
            InstallationId("mv-guest"), "https://example.com/b.mp4", "B", null,
            app.pupu.watch.core.playback.PlaybackRender.PAGE, 90_000L, 40,
        ),
    )
    check(mvRoom.playbackStreams.size == 2) { "two sources must coexist in the room snapshot" }
    val mvA = mvRoom.playbackStreams.entries.first { it.value.source.url == "https://example.com/a.mp4" }
    val mvB = mvRoom.playbackStreams.entries.first { it.value.source.url == "https://example.com/b.mp4" }
    check(mvA.value.positionMs == 1_000L && mvB.value.positionMs == 90_000L) {
        "stream positions must stay independent"
    }
    check(mvA.value.playing && mvB.value.source.render == app.pupu.watch.core.playback.PlaybackRender.PAGE)
    check(mvA.value.ownerInstallationId == InstallationId("mv-owner"))
    check(mvB.value.ownerInstallationId == InstallationId("mv-guest"))

    // Stop rules: the stream's owner or the room owner; an unknown id is "gone", not "not yours".
    expectPlaybackViolation {
        mvEngine.handle(mvRoom, RoomCommand.PlaybackStreamStop(InstallationId("mv-guest"), mvA.key, 50))
    }
    expectPlaybackViolation {
        mvEngine.handle(mvRoom, RoomCommand.PlaybackStreamStop(InstallationId("mv-owner"), "missing", 50))
    }
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.PlaybackStreamStop(InstallationId("mv-owner"), mvB.key, 50))
    check(mvRoom.playbackStreams.keys == setOf(mvA.key)) { "only the addressed stream may stop" }

    // The primary playback (queue + synced position) lives outside RoomState: stream
    // commands must leave it byte-for-byte alone — that is what an old client keeps rendering.
    val mvPlayback = app.pupu.watch.core.playback.PlaybackRoom()
    mvPlayback.start(mvRoom, InstallationId("mv-owner"), "Owner", "https://example.com/main.mp4", "Main")
    mvPlayback.queueAdd(mvRoom, InstallationId("mv-owner"), "https://example.com/next.mp4", null)
    val mvPrimaryBefore = mvPlayback.snapshot()
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.PlaybackStreamStop(InstallationId("mv-owner"), mvA.key, 60))
    check(mvRoom.playbackStreams.isEmpty())
    val mvPrimaryAfter = mvPlayback.snapshot()
    check(mvPrimaryAfter.source?.id == mvPrimaryBefore.source?.id && mvPrimaryAfter.queue == mvPrimaryBefore.queue) {
        "stream commands must not touch the primary source or its queue"
    }

    // A departing owner takes only their streams (leave, then ban); the room keeps the rest.
    mvRoom = mvEngine.handle(
        mvRoom,
        RoomCommand.PlaybackStreamStart(
            InstallationId("mv-owner"), "https://example.com/own.mp4", null, null,
            app.pupu.watch.core.playback.PlaybackRender.MEDIA, null, 70,
        ),
    )
    mvRoom = mvEngine.handle(
        mvRoom,
        RoomCommand.PlaybackStreamStart(
            InstallationId("mv-guest"), "https://example.com/guest.mp4", null, null,
            app.pupu.watch.core.playback.PlaybackRender.MEDIA, null, 71,
        ),
    )
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.Leave(ParticipantId("p2"), 80))
    check(mvRoom.playbackStreams.values.all { it.ownerInstallationId == InstallationId("mv-owner") }) {
        "a departed stream owner must not leave a ghost stream"
    }
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.Join(ParticipantId("p2"), InstallationId("mv-guest"), SessionId("s3"), "Guest", 90))
    mvRoom = mvEngine.handle(
        mvRoom,
        RoomCommand.PlaybackStreamStart(
            InstallationId("mv-guest"), "https://example.com/guest-2.mp4", null, null,
            app.pupu.watch.core.playback.PlaybackRender.MEDIA, null, 91,
        ),
    )
    // A ban takes the sharer's screen share too — the backend's participant_banned always
    // did; the Kotlin mirror now agrees.
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.SetDefaultPermission(InstallationId("mv-owner"), Permission.SCREEN_SHARE, true))
    mvRoom = mvEngine.handle(
        mvRoom,
        RoomCommand.ShareScreen(InstallationId("mv-guest"), "ss-mv", null, app.pupu.watch.core.source.SourceType.FULL_SCREEN, 92),
    )
    check(mvRoom.screenShare != null)
    mvRoom = mvEngine.handle(mvRoom, RoomCommand.Ban(InstallationId("mv-owner"), ParticipantId("p2"), 93))
    check(mvRoom.screenShare == null) { "a ban must end the banned sharer's screen share" }
    check(mvRoom.playbackStreams.values.all { it.ownerInstallationId == InstallationId("mv-owner") }) {
        "a banned stream owner must not leave a ghost stream"
    }

    // The room caps concurrent streams.
    var mvCapped = mvEngine.create(RoomId("mv-cap"), participant("p9", "mv-cap-owner", 0), 0)
    repeat(app.pupu.watch.core.playback.PlaybackLimits.MAX_PLAYBACK_STREAMS) { index ->
        mvCapped = mvEngine.handle(
            mvCapped,
            RoomCommand.PlaybackStreamStart(
                InstallationId("mv-cap-owner"), "https://example.com/v$index.mp4", null, null,
                app.pupu.watch.core.playback.PlaybackRender.MEDIA, null, index.toLong(),
            ),
        )
    }
    check(mvCapped.playbackStreams.size == app.pupu.watch.core.playback.PlaybackLimits.MAX_PLAYBACK_STREAMS)
    expectPlaybackViolation {
        mvEngine.handle(
            mvCapped,
            RoomCommand.PlaybackStreamStart(
                InstallationId("mv-cap-owner"), "https://example.com/overflow.mp4", null, null,
                app.pupu.watch.core.playback.PlaybackRender.MEDIA, null, 99,
            ),
        )
    }

    // The snapshot wire keeps the map; a snapshot from a pre-multi-view backend (no key)
    // decodes as "no streams" — what a client without the flag sees anyway.
    val mvEncoded = app.pupu.watch.core.network.RoomWireCodec.encodeRoom(mvRoom)
    check("playbackStreams" in mvEncoded)
    val mvDecoded = app.pupu.watch.core.network.RoomWireCodec.decodeRoom(mvEncoded)
    check(mvDecoded.playbackStreams == mvRoom.playbackStreams) {
        "the stream map must round-trip through the snapshot codec"
    }
    check(app.pupu.watch.core.network.RoomWireCodec.decodeRoom(mvEncoded - "playbackStreams").playbackStreams.isEmpty()) {
        "a snapshot from an older backend must read as no streams"
    }

    // The LAN path decodes the same command maps the internet backend normalizes.
    val mvLanStart = app.pupu.watch.core.network.RoomCommandWireCodec.decode(
        mapOf(
            "type" to "playback_stream_start",
            "url" to "https://example.com/lan.mp4",
            "title" to "LAN",
            "render" to "PAGE",
            "positionMs" to 42L,
        ),
        InstallationId("mv-lan-owner"),
        99L,
    ) as RoomCommand.PlaybackStreamStart
    check(mvLanStart.render == app.pupu.watch.core.playback.PlaybackRender.PAGE && mvLanStart.positionMs == 42L)
    var mvLanRoom = mvEngine.create(RoomId("mv-lan"), participant("p8", "mv-lan-owner", 0), 0)
    mvLanRoom = mvEngine.handle(mvLanRoom, mvLanStart)
    check(mvLanRoom.playbackStreams.values.single().positionMs == 42L)
    val mvLanStop = app.pupu.watch.core.network.RoomCommandWireCodec.decode(
        mapOf("type" to "playback_stream_stop", "sourceId" to mvLanRoom.playbackStreams.keys.single()),
        InstallationId("mv-lan-owner"),
        100L,
    ) as RoomCommand.PlaybackStreamStop
    check(mvEngine.handle(mvLanRoom, mvLanStop).playbackStreams.isEmpty())

    println("CORE_VERIFICATION_OK")
}
