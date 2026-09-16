package app.pupu.watch.core.room

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.SessionId
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class PasswordVerifier(
    val saltBase64Url: String,
    val hashBase64Url: String,
    val iterations: Int = DEFAULT_PASSWORD_ITERATIONS,
)

data class RoomAdmissionSecrets(
    val passwordVerifier: PasswordVerifier? = null,
    val inviteTokenHashes: Set<String> = emptySet(),
)

data class AdmissionCandidate(
    val requestId: String,
    val participantId: ParticipantId,
    val installationId: InstallationId,
    val sessionId: SessionId,
    val nickname: String,
    val requestedAtMs: Long,
)

enum class AdmissionRejectionReason {
    BANNED,
    PASSWORD_REQUIRED,
    BAD_PASSWORD,
    CLOSED_ROOM,
    INVALID_INVITE,
}

sealed interface AdmissionDecision {
    data object Admit : AdmissionDecision
    data class Pending(val candidate: AdmissionCandidate) : AdmissionDecision
    data class Reject(val reason: AdmissionRejectionReason) : AdmissionDecision
}

object RoomAdmission {
    fun evaluate(
        state: RoomState,
        secrets: RoomAdmissionSecrets,
        candidate: AdmissionCandidate,
        password: String?,
        inviteToken: String?,
    ): AdmissionDecision {
        if (candidate.installationId in state.bannedInstallations) {
            return AdmissionDecision.Reject(AdmissionRejectionReason.BANNED)
        }

        if (state.settings.passwordRequired) {
            val verifier = secrets.passwordVerifier
                ?: return AdmissionDecision.Reject(AdmissionRejectionReason.PASSWORD_REQUIRED)
            if (password.isNullOrEmpty()) return AdmissionDecision.Reject(AdmissionRejectionReason.PASSWORD_REQUIRED)
            if (password.length > MAX_ROOM_PASSWORD_LENGTH) return AdmissionDecision.Reject(AdmissionRejectionReason.BAD_PASSWORD)
            if (!RoomPassword.verify(password, verifier)) {
                return AdmissionDecision.Reject(AdmissionRejectionReason.BAD_PASSWORD)
            }
        }

        if (state.settings.accessMode == RoomAccessMode.CLOSED) {
            if (inviteToken.isNullOrBlank()) return AdmissionDecision.Reject(AdmissionRejectionReason.CLOSED_ROOM)
            if (RoomInvite.hashToken(inviteToken) !in secrets.inviteTokenHashes) {
                return AdmissionDecision.Reject(AdmissionRejectionReason.INVALID_INVITE)
            }
        }

        return if (state.settings.manualApproval) AdmissionDecision.Pending(candidate) else AdmissionDecision.Admit
    }
}

object RoomPassword {
    private val random = SecureRandom()

    fun create(password: String, iterations: Int = DEFAULT_PASSWORD_ITERATIONS): PasswordVerifier {
        require(password.isNotEmpty()) { "Password must not be empty" }
        require(password.length <= MAX_ROOM_PASSWORD_LENGTH) { "Password is too long" }
        require(iterations >= 100_000) { "Password derivation is too weak" }
        val salt = ByteArray(16).also(random::nextBytes)
        val hash = derive(password, salt, iterations)
        return PasswordVerifier(
            saltBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(salt),
            hashBase64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(hash),
            iterations = iterations,
        )
    }

    fun verify(password: String, verifier: PasswordVerifier): Boolean {
        val decoder = Base64.getUrlDecoder()
        val salt = runCatching { decoder.decode(verifier.saltBase64Url) }.getOrNull() ?: return false
        val expected = runCatching { decoder.decode(verifier.hashBase64Url) }.getOrNull() ?: return false
        val actual = derive(password, salt, verifier.iterations)
        return MessageDigest.isEqual(expected, actual)
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

object RoomInvite {
    private val random = SecureRandom()

    fun createToken(): String = ByteArray(24).also(random::nextBytes).let {
        Base64.getUrlEncoder().withoutPadding().encodeToString(it)
    }

    fun hashToken(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(token.toByteArray(Charsets.UTF_8))
        .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
}

const val DEFAULT_PASSWORD_ITERATIONS: Int = 210_000
const val MAX_ROOM_PASSWORD_LENGTH: Int = 256
