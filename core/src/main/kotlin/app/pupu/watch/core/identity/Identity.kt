package app.pupu.watch.core.identity

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.SessionId
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID

fun interface IdGenerator {
    fun next(): String
}

object UuidGenerator : IdGenerator {
    override fun next(): String = UUID.randomUUID().toString()
}

data class GuestProfile(
    val nickname: String,
    val avatarRef: String? = null,
    val description: String? = null,
)

data class LocalIdentity(
    val installationId: InstallationId,
    val profile: GuestProfile,
    /** X.509 SubjectPublicKeyInfo, Base64 URL without padding. */
    val publicKeyBase64Url: String,
    /** PKCS#8 private key, Base64 URL without padding. Never sent over the network. */
    val privateKeyBase64Url: String,
)

class IdentityService(private val ids: IdGenerator = UuidGenerator) {
    fun createInstallation(profile: GuestProfile): LocalIdentity {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val publicEncoded = pair.public.encoded
        return LocalIdentity(
            installationId = InstallationId(installationIdFor(publicEncoded)),
            profile = profile,
            publicKeyBase64Url = base64Url(publicEncoded),
            privateKeyBase64Url = base64Url(pair.private.encoded),
        )
    }

    fun createSessionId(): SessionId = SessionId(ids.next())

    fun signAuthenticationChallenge(
        identity: LocalIdentity,
        sessionId: SessionId,
        nonce: String,
    ): String = sign(identity, authenticationMaterial(nonce, identity.installationId, sessionId))

    fun sign(identity: LocalIdentity, material: ByteArray): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(decodePrivateKey(identity.privateKeyBase64Url))
        signer.update(material)
        return base64Url(signer.sign())
    }

    fun verify(
        publicKeyBase64Url: String,
        installationId: InstallationId,
        material: ByteArray,
        signatureBase64Url: String,
    ): Boolean = runCatching {
        val publicBytes = decodeBase64Url(publicKeyBase64Url)
        if (installationIdFor(publicBytes) != installationId.value) return false
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(decodePublicKey(publicKeyBase64Url))
        verifier.update(material)
        verifier.verify(decodeBase64Url(signatureBase64Url))
    }.getOrDefault(false)

    fun verifyAuthenticationProof(
        publicKeyBase64Url: String,
        installationId: InstallationId,
        sessionId: SessionId,
        nonce: String,
        signatureBase64Url: String,
    ): Boolean = verify(
        publicKeyBase64Url,
        installationId,
        authenticationMaterial(nonce, installationId, sessionId),
        signatureBase64Url,
    )

    private fun decodePrivateKey(value: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(decodeBase64Url(value)))

    private fun decodePublicKey(value: String): PublicKey =
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decodeBase64Url(value)))

    companion object {
        fun installationIdFor(publicKeyEncoded: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyEncoded)
            return "i_${base64Url(digest)}"
        }

        fun authenticationMaterial(
            nonce: String,
            installationId: InstallationId,
            sessionId: SessionId,
        ): ByteArray = "pupu-watch-auth-v1\n$nonce\n${installationId.value}\n${sessionId.value}"
            .toByteArray(Charsets.UTF_8)

        private fun base64Url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        private fun decodeBase64Url(value: String): ByteArray = Base64.getUrlDecoder().decode(value)
    }
}
