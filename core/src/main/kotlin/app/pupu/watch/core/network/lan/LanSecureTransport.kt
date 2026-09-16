package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.protocol.Protocol
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val HANDSHAKE_KIND = "pupu-lan-secure-v1"
private const val MAX_FRAME_BYTES = 256 * 1024
private val random = SecureRandom()

data class LanAuthenticatedPeer(
    val installationId: InstallationId,
    val sessionId: SessionId,
    val publicKeyBase64Url: String,
)

class LanSecureChannel private constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: DataOutputStream,
    val peer: LanAuthenticatedPeer,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    private val sendNoncePrefix: ByteArray,
    private val receiveNoncePrefix: ByteArray,
) : AutoCloseable {
    private var sendSequence = 0L
    private var receiveSequence = 0L
    private val sendLock = Any()

    fun send(message: Map<String, Any?>) {
        val plain = Json.stringify(message).toByteArray(Charsets.UTF_8)
        require(plain.size <= MAX_FRAME_BYTES) { "LAN message too large" }
        val seq = synchronized(sendLock) { sendSequence++ }
        val seqBytes = ByteBuffer.allocate(8).putLong(seq).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sendKey, "AES"), GCMParameterSpec(128, nonce(sendNoncePrefix, seq)))
        cipher.updateAAD(seqBytes)
        val ciphertext = cipher.doFinal(plain)
        val frame = seqBytes + ciphertext
        synchronized(sendLock) { writeFrame(output, frame) }
    }

    fun receive(): Map<String, Any?> {
        val frame = readFrame(input, MAX_FRAME_BYTES + 64)
        require(frame.size >= 8 + 16) { "Encrypted LAN frame too short" }
        val seq = ByteBuffer.wrap(frame, 0, 8).long
        require(seq == receiveSequence) { "Unexpected LAN frame sequence: $seq" }
        receiveSequence++
        val seqBytes = frame.copyOfRange(0, 8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(receiveKey, "AES"), GCMParameterSpec(128, nonce(receiveNoncePrefix, seq)))
        cipher.updateAAD(seqBytes)
        val plain = cipher.doFinal(frame.copyOfRange(8, frame.size))
        require(plain.size <= MAX_FRAME_BYTES) { "LAN plaintext too large" }
        return Json.parseObject(plain.toString(Charsets.UTF_8))
    }

    override fun close() = socket.close()

    companion object {
        fun connect(
            socket: Socket,
            identity: LocalIdentity,
            sessionId: SessionId,
            expectedHostInstallationId: InstallationId,
            identityService: IdentityService = IdentityService(),
        ): LanSecureChannel {
            socket.tcpNoDelay = true
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val ephemeral = ephemeralKeyPair()
            val clientNonce = randomBytes(32)
            val clientHello = linkedMapOf<String, Any?>(
                "kind" to HANDSHAKE_KIND,
                "protocol" to mapOf("major" to Protocol.CURRENT.major, "minor" to Protocol.CURRENT.minor),
                "installationId" to identity.installationId.value,
                "sessionId" to sessionId.value,
                "identityPublicKey" to identity.publicKeyBase64Url,
                "ephemeralPublicKey" to b64(ephemeral.public.encoded),
                "nonce" to b64(clientNonce),
            )
            writePlainJson(output, clientHello)
            val serverHello = readPlainJson(input)
            validateHandshakeHeader(serverHello)
            val hostId = InstallationId(serverHello.stringValue("installationId"))
            require(hostId == expectedHostInstallationId) { "LAN host identity does not match discovery advertisement" }
            val hostSession = SessionId(serverHello.stringValue("sessionId"))
            val hostIdentityPublicKey = serverHello.stringValue("identityPublicKey")
            val hostEphemeralPublicKey = serverHello.stringValue("ephemeralPublicKey")
            b64decode(serverHello.stringValue("nonce")) // validate encoding
            val transcript = transcript(clientHello, serverHello.without("signature"))
            require(identityService.verify(
                hostIdentityPublicKey,
                hostId,
                transcript,
                serverHello.stringValue("signature"),
            )) { "LAN host signature verification failed" }
            writePlainJson(output, mapOf(
                "kind" to HANDSHAKE_KIND,
                "type" to "client_proof",
                "signature" to identityService.sign(identity, transcript),
            ))
            val keys = deriveKeys(ephemeral, hostEphemeralPublicKey, transcript)
            val channel = LanSecureChannel(
                socket, input, output,
                LanAuthenticatedPeer(hostId, hostSession, hostIdentityPublicKey),
                keys.clientToServerKey, keys.serverToClientKey,
                keys.clientToServerNoncePrefix, keys.serverToClientNoncePrefix,
            )
            val ack = channel.receive()
            require(ack["type"] == "secure_ack") { "Missing secure LAN acknowledgement" }
            return channel
        }

        fun accept(
            socket: Socket,
            identity: LocalIdentity,
            sessionId: SessionId,
            identityService: IdentityService = IdentityService(),
        ): LanSecureChannel {
            socket.tcpNoDelay = true
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val clientHello = readPlainJson(input)
            validateHandshakeHeader(clientHello)
            val clientId = InstallationId(clientHello.stringValue("installationId"))
            val clientSession = SessionId(clientHello.stringValue("sessionId"))
            val clientIdentityPublicKey = clientHello.stringValue("identityPublicKey")
            // Validates that installationId is the hash of the supplied public key before any trust is granted.
            require(IdentityService.installationIdFor(b64decode(clientIdentityPublicKey)) == clientId.value) {
                "Invalid LAN client installation identity"
            }
            val clientEphemeralPublicKey = clientHello.stringValue("ephemeralPublicKey")
            b64decode(clientHello.stringValue("nonce")) // validate encoding
            val ephemeral = ephemeralKeyPair()
            val serverHelloUnsigned = linkedMapOf<String, Any?>(
                "kind" to HANDSHAKE_KIND,
                "protocol" to mapOf("major" to Protocol.CURRENT.major, "minor" to Protocol.CURRENT.minor),
                "installationId" to identity.installationId.value,
                "sessionId" to sessionId.value,
                "identityPublicKey" to identity.publicKeyBase64Url,
                "ephemeralPublicKey" to b64(ephemeral.public.encoded),
                "nonce" to b64(randomBytes(32)),
            )
            val transcript = transcript(clientHello, serverHelloUnsigned)
            writePlainJson(output, serverHelloUnsigned + ("signature" to identityService.sign(identity, transcript)))
            val proof = readPlainJson(input)
            require(proof["kind"] == HANDSHAKE_KIND && proof["type"] == "client_proof") { "Missing LAN client proof" }
            require(identityService.verify(
                clientIdentityPublicKey,
                clientId,
                transcript,
                proof.stringValue("signature"),
            )) { "LAN client signature verification failed" }
            val keys = deriveKeys(ephemeral, clientEphemeralPublicKey, transcript)
            val channel = LanSecureChannel(
                socket, input, output,
                LanAuthenticatedPeer(clientId, clientSession, clientIdentityPublicKey),
                keys.serverToClientKey, keys.clientToServerKey,
                keys.serverToClientNoncePrefix, keys.clientToServerNoncePrefix,
            )
            channel.send(mapOf("type" to "secure_ack", "protocolMajor" to Protocol.CURRENT.major))
            return channel
        }
    }
}

private data class LanKeys(
    val clientToServerKey: ByteArray,
    val serverToClientKey: ByteArray,
    val clientToServerNoncePrefix: ByteArray,
    val serverToClientNoncePrefix: ByteArray,
)

private fun deriveKeys(localEphemeral: KeyPair, remoteEphemeralPublicKey: String, transcript: ByteArray): LanKeys {
    val agreement = KeyAgreement.getInstance("ECDH")
    agreement.init(localEphemeral.private)
    val remote = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(b64decode(remoteEphemeralPublicKey)))
    agreement.doPhase(remote, true)
    val sharedSecret = agreement.generateSecret()
    val salt = MessageDigest.getInstance("SHA-256").digest(transcript)
    val material = hkdfSha256(sharedSecret, salt, "pupu-watch-lan-transport-v1".toByteArray(), 72)
    return LanKeys(
        clientToServerKey = material.copyOfRange(0, 32),
        serverToClientKey = material.copyOfRange(32, 64),
        clientToServerNoncePrefix = material.copyOfRange(64, 68),
        serverToClientNoncePrefix = material.copyOfRange(68, 72),
    )
}

private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(salt, "HmacSHA256"))
    val prk = mac.doFinal(ikm)
    val out = ByteArray(length)
    var previous = ByteArray(0)
    var written = 0
    var counter = 1
    while (written < length) {
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(previous)
        mac.update(info)
        mac.update(counter.toByte())
        previous = mac.doFinal()
        val count = minOf(previous.size, length - written)
        previous.copyInto(out, written, 0, count)
        written += count
        counter++
    }
    return out
}

private fun ephemeralKeyPair(): KeyPair = KeyPairGenerator.getInstance("EC").run {
    initialize(ECGenParameterSpec("secp256r1"))
    generateKeyPair()
}

private fun transcript(clientHello: Map<String, Any?>, serverHelloUnsigned: Map<String, Any?>): ByteArray =
    ("pupu-watch-lan-handshake-v1\n" + Json.stringify(clientHello) + "\n" + Json.stringify(serverHelloUnsigned))
        .toByteArray(Charsets.UTF_8)

private fun validateHandshakeHeader(value: Map<String, Any?>) {
    require(value["kind"] == HANDSHAKE_KIND) { "Unknown LAN secure handshake" }
    val protocol = value["protocol"] as? Map<*, *> ?: error("Missing LAN protocol")
    val major = (protocol["major"] as? Number)?.toInt() ?: error("Missing LAN protocol major")
    require(major == Protocol.CURRENT.major) { "Incompatible LAN protocol" }
}

private fun Map<String, Any?>.without(key: String): Map<String, Any?> = linkedMapOf<String, Any?>().also { out ->
    for ((k, v) in this) if (k != key) out[k] = v
}

private fun Map<String, Any?>.stringValue(key: String): String = this[key] as? String ?: error("Missing $key")

private fun writePlainJson(output: DataOutputStream, value: Map<String, Any?>) =
    writeFrame(output, Json.stringify(value).toByteArray(Charsets.UTF_8))

private fun readPlainJson(input: DataInputStream): Map<String, Any?> =
    Json.parseObject(readFrame(input, 64 * 1024).toString(Charsets.UTF_8))

private fun writeFrame(output: DataOutputStream, bytes: ByteArray) {
    require(bytes.size <= MAX_FRAME_BYTES + 64) { "LAN frame too large" }
    output.writeInt(bytes.size)
    output.write(bytes)
    output.flush()
}

private fun readFrame(input: DataInputStream, max: Int): ByteArray {
    val size = input.readInt()
    require(size in 1..max) { "Invalid LAN frame length" }
    return ByteArray(size).also { input.readFully(it) }
}

private fun nonce(prefix: ByteArray, sequence: Long): ByteArray =
    prefix + ByteBuffer.allocate(8).putLong(sequence).array()

private fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)
private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun b64decode(value: String): ByteArray = Base64.getUrlDecoder().decode(value)
