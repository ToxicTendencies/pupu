package app.pupu.watch.core.network.lan

import app.pupu.watch.core.network.asObject
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.room.PasswordVerifier
import app.pupu.watch.core.room.RoomAdmissionSecrets

object LanAdmissionWireCodec {
    fun encode(secrets: RoomAdmissionSecrets): Map<String, Any?> = linkedMapOf(
        "passwordVerifier" to secrets.passwordVerifier?.let {
            linkedMapOf(
                "saltBase64Url" to it.saltBase64Url,
                "hashBase64Url" to it.hashBase64Url,
                "iterations" to it.iterations,
            )
        },
        "inviteTokenHashes" to secrets.inviteTokenHashes.sorted(),
    )

    fun decode(value: Map<String, Any?>): RoomAdmissionSecrets {
        val verifierRaw = value["passwordVerifier"]
        val verifier = if (verifierRaw == null) null else verifierRaw.asObject("passwordVerifier").let {
            PasswordVerifier(
                saltBase64Url = it.string("saltBase64Url"),
                hashBase64Url = it.string("hashBase64Url"),
                iterations = it.long("iterations").toInt(),
            )
        }
        val hashes = (value["inviteTokenHashes"] as? List<*>)
            ?.map { it as? String ?: error("Invalid invite hash") }
            ?.toSet()
            ?: emptySet()
        return RoomAdmissionSecrets(verifier, hashes)
    }
}
