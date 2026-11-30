package app.pupu.watch.core.storage

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.identity.GuestProfile
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.source.ContentSource
import app.pupu.watch.core.source.SourceState
import app.pupu.watch.core.source.SourceType
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties

/**
 * Small durable stores for the stage-0 model. The caller decides the base directory:
 * normal Windows install can use AppData, portable mode can use a data/ directory next to the executable,
 * Android can use the app-private files directory.
 */
class FileIdentityStore(private val file: File) : IdentityStore {
    override fun load(): LocalIdentity? {
        if (!file.isFile) return null
        val p = Properties().also { FileInputStream(file).use(it::load) }
        if (p.getProperty("format") != IDENTITY_FORMAT) return null
        return LocalIdentity(
            installationId = InstallationId(p.required("installationId")),
            profile = GuestProfile(
                nickname = p.required("nickname"),
                avatarRef = p.optional("avatarRef"),
                description = p.optional("description"),
            ),
            publicKeyBase64Url = p.required("publicKey"),
            privateKeyBase64Url = p.required("privateKey"),
        )
    }

    override fun save(identity: LocalIdentity) {
        val p = Properties().apply {
            setProperty("format", IDENTITY_FORMAT)
            setProperty("installationId", identity.installationId.value)
            setProperty("nickname", identity.profile.nickname)
            identity.profile.avatarRef?.let { setProperty("avatarRef", it) }
            identity.profile.description?.let { setProperty("description", it) }
            setProperty("publicKey", identity.publicKeyBase64Url)
            setProperty("privateKey", identity.privateKeyBase64Url)
        }
        atomicStore(file, p)
    }

    companion object { private const val IDENTITY_FORMAT = "pupu-identity-v1" }
}

class FileRecoveryCapsuleStore(private val directory: File) : RecoveryCapsuleStore {
    override fun load(roomId: RoomId): String? {
        val file = capsuleFile(roomId)
        if (!file.isFile) return null
        val value = file.readText(Charsets.UTF_8).trim()
        return value.takeIf { it.startsWith("prc1.") && it.length <= 512 * 1024 }
    }

    @Synchronized
    override fun save(roomId: RoomId, capsule: String) {
        require(capsule.startsWith("prc1.") && capsule.length <= 512 * 1024) { "Invalid recovery capsule" }
        directory.mkdirs()
        val file = capsuleFile(roomId)
        val temp = File(directory, "${file.name}.tmp")
        FileOutputStream(temp).use { stream ->
            stream.write(capsule.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        if (file.exists() && !file.delete()) throw IllegalStateException("Cannot replace ${file.absolutePath}")
        if (!temp.renameTo(file)) throw IllegalStateException("Cannot commit ${file.absolutePath}")
    }

    override fun delete(roomId: RoomId) {
        capsuleFile(roomId).delete()
        File(directory, "${safeName(roomId.value)}.capsule.tmp").delete()
    }

    private fun capsuleFile(roomId: RoomId): File = File(directory, "${safeName(roomId.value)}.capsule")
}

class FileRoomSnapshotStore(private val directory: File) : RoomSnapshotStore {
    override fun load(roomId: RoomId): RoomState? {
        val file = roomFile(roomId)
        if (!file.isFile) return null
        val p = Properties().also { FileInputStream(file).use(it::load) }
        val format = p.getProperty("format")
        if (format != ROOM_FORMAT && format != LEGACY_ROOM_FORMAT) return null
        return decodeRoom(p)
    }

    override fun save(state: RoomState) {
        directory.mkdirs()
        atomicStore(roomFile(state.id), encodeRoom(state))
    }

    override fun delete(roomId: RoomId) {
        roomFile(roomId).delete()
        File(directory, "${safeName(roomId.value)}.properties.tmp").delete()
    }

    private fun roomFile(roomId: RoomId): File = File(directory, "${safeName(roomId.value)}.properties")

    private fun encodeRoom(state: RoomState): Properties = Properties().apply {
        setProperty("format", ROOM_FORMAT)
        setProperty("id", state.id.value)
        setProperty("lifecycle", state.lifecycle.name)
        setProperty("primaryOwner", state.primaryOwnerInstallationId.value)
        state.temporaryOwnerInstallationId?.let { setProperty("temporaryOwner", it.value) }
        state.emptySinceMs?.let { setProperty("emptySinceMs", it.toString()) }
        setProperty("createdAtMs", state.createdAtMs.toString())
        setProperty("revision", state.revision.toString())
        setProperty("settings.name", state.settings.name)
        setProperty("settings.visibility", state.settings.visibility.name)
        setProperty("settings.accessMode", state.settings.accessMode.name)
        setProperty("settings.passwordRequired", state.settings.passwordRequired.toString())
        setProperty("settings.manualApproval", state.settings.manualApproval.toString())

        val participants = state.participants.values.sortedBy { it.id.value }
        setProperty("participants.count", participants.size.toString())
        participants.forEachIndexed { index, value ->
            val k = "participants.$index"
            setProperty("$k.id", value.id.value)
            setProperty("$k.installationId", value.installationId.value)
            setProperty("$k.sessionId", value.sessionId.value)
            setProperty("$k.nickname", value.nickname)
            setProperty("$k.joinedAtMs", value.joinedAtMs.toString())
            setProperty("$k.presence", value.presence.name)
        }

        val bans = state.bannedInstallations.sortedBy { it.value }
        setProperty("bans.count", bans.size.toString())
        bans.forEachIndexed { index, value -> setProperty("bans.$index", value.value) }

        Permission.entries.forEach { permission ->
            setProperty("permissions.default.${permission.name}", state.permissions.defaults.getValue(permission).toString())
        }
        val individualRows = state.permissions.individual.entries
            .flatMap { (installationId, rules) -> rules.entries.map { Triple(installationId, it.key, it.value) } }
            .sortedWith(compareBy({ it.first.value }, { it.second.name }))
        setProperty("permissions.individual.count", individualRows.size.toString())
        individualRows.forEachIndexed { index, row ->
            val k = "permissions.individual.$index"
            setProperty("$k.installationId", row.first.value)
            setProperty("$k.permission", row.second.name)
            setProperty("$k.allowed", row.third.toString())
        }

        val sources = state.sources.values.sortedBy { it.id.value }
        setProperty("sources.count", sources.size.toString())
        sources.forEachIndexed { index, value ->
            val k = "sources.$index"
            setProperty("$k.id", value.id.value)
            setProperty("$k.type", value.type.name)
            value.ownerInstallationId?.let { setProperty("$k.ownerInstallationId", it.value) }
            setProperty("$k.state", value.state.name)
        }
    }

    private fun decodeRoom(p: Properties): RoomState {
        val participants = buildMap {
            repeat(p.int("participants.count")) { index ->
                val k = "participants.$index"
                val value = Participant(
                    id = ParticipantId(p.required("$k.id")),
                    installationId = InstallationId(p.required("$k.installationId")),
                    sessionId = SessionId(p.required("$k.sessionId")),
                    nickname = p.required("$k.nickname"),
                    joinedAtMs = p.long("$k.joinedAtMs"),
                    presence = Presence.valueOf(p.required("$k.presence")),
                )
                put(value.id, value)
            }
        }
        val bans = buildSet {
            repeat(p.int("bans.count")) { add(InstallationId(p.required("bans.$it"))) }
        }
        val defaults = Permission.entries.associateWith { permission ->
            p.required("permissions.default.${permission.name}").toBooleanStrict()
        }
        val individual = mutableMapOf<InstallationId, MutableMap<Permission, Boolean>>()
        repeat(p.int("permissions.individual.count")) { index ->
            val k = "permissions.individual.$index"
            val installationId = InstallationId(p.required("$k.installationId"))
            val permission = Permission.valueOf(p.required("$k.permission"))
            individual.getOrPut(installationId) { mutableMapOf() }[permission] = p.required("$k.allowed").toBooleanStrict()
        }
        val sources = buildMap {
            repeat(p.int("sources.count")) { index ->
                val k = "sources.$index"
                val value = ContentSource(
                    id = SourceId(p.required("$k.id")),
                    type = SourceType.valueOf(p.required("$k.type")),
                    ownerInstallationId = p.optional("$k.ownerInstallationId")?.let(::InstallationId),
                    state = SourceState.valueOf(p.required("$k.state")),
                )
                put(value.id, value)
            }
        }
        return RoomState(
            id = RoomId(p.required("id")),
            lifecycle = RoomLifecycle.valueOf(p.required("lifecycle")),
            primaryOwnerInstallationId = InstallationId(p.required("primaryOwner")),
            temporaryOwnerInstallationId = p.optional("temporaryOwner")?.let(::InstallationId),
            participants = participants,
            bannedInstallations = bans,
            settings = RoomSettings(
                name = p.optional("settings.name") ?: "Комната",
                visibility = p.optional("settings.visibility")?.let(RoomVisibility::valueOf) ?: RoomVisibility.VISIBLE,
                accessMode = p.optional("settings.accessMode")?.let(RoomAccessMode::valueOf) ?: RoomAccessMode.OPEN,
                passwordRequired = p.optional("settings.passwordRequired")?.toBooleanStrict() ?: false,
                manualApproval = p.optional("settings.manualApproval")?.toBooleanStrict() ?: false,
            ),
            permissions = PermissionPolicy(defaults, individual.mapValues { it.value.toMap() }),
            sources = sources,
            emptySinceMs = p.optional("emptySinceMs")?.toLong(),
            createdAtMs = p.long("createdAtMs"),
            revision = p.long("revision"),
        )
    }

    companion object {
        private const val ROOM_FORMAT = "pupu-room-snapshot-v2"
        private const val LEGACY_ROOM_FORMAT = "pupu-room-snapshot-v1"
    }
}

private fun atomicStore(file: File, properties: Properties) {
    file.parentFile?.mkdirs()
    val temp = File(file.parentFile ?: File("."), "${file.name}.tmp")
    FileOutputStream(temp).use { stream ->
        properties.store(stream, null)
        stream.fd.sync()
    }
    if (file.exists() && !file.delete()) throw IllegalStateException("Cannot replace ${file.absolutePath}")
    if (!temp.renameTo(file)) throw IllegalStateException("Cannot commit ${file.absolutePath}")
}

private fun safeName(value: String): String = value.map { c -> if (c.isLetterOrDigit() || c in "-_.") c else '_' }.joinToString("")
private fun Properties.required(key: String): String = getProperty(key) ?: throw IllegalStateException("Missing $key")
private fun Properties.optional(key: String): String? = getProperty(key)
private fun Properties.int(key: String): Int = required(key).toInt()
private fun Properties.long(key: String): Long = required(key).toLong()
