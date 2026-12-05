package app.pupu.watch.core.network

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.ParticipantId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.SessionId
import app.pupu.watch.core.SourceId
import app.pupu.watch.core.rights.Permission
import app.pupu.watch.core.rights.PermissionPolicy
import app.pupu.watch.core.room.Participant
import app.pupu.watch.core.room.Presence
import app.pupu.watch.core.room.RoomLifecycle
import app.pupu.watch.core.room.RoomSettings
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.room.RoomAccessMode
import app.pupu.watch.core.room.RoomState
import app.pupu.watch.core.room.AudioShareInfo
import app.pupu.watch.core.room.PlaybackStreamInfo
import app.pupu.watch.core.room.PlaybackStreamSource
import app.pupu.watch.core.room.ScreenShareInfo
import app.pupu.watch.core.playback.LocalFileShare
import app.pupu.watch.core.playback.PlaybackRules
import app.pupu.watch.core.source.ContentSource
import app.pupu.watch.core.source.SourceState
import app.pupu.watch.core.source.SourceType

object RoomWireCodec {
    fun encodeRoom(value: RoomState): Map<String, Any?> = linkedMapOf(
        "id" to value.id.value,
        "lifecycle" to value.lifecycle.name,
        "primaryOwnerInstallationId" to value.primaryOwnerInstallationId.value,
        "temporaryOwnerInstallationId" to value.temporaryOwnerInstallationId?.value,
        "participants" to value.participants.mapKeys { it.key.value }.mapValues { (_, p) ->
            linkedMapOf(
                "id" to p.id.value,
                "installationId" to p.installationId.value,
                "sessionId" to p.sessionId.value,
                "nickname" to p.nickname,
                "joinedAtMs" to p.joinedAtMs,
                "presence" to p.presence.name,
            )
        },
        "bannedInstallations" to value.bannedInstallations.map { it.value }.sorted(),
        "settings" to linkedMapOf(
            "name" to value.settings.name,
            "visibility" to value.settings.visibility.name,
            "accessMode" to value.settings.accessMode.name,
            "passwordRequired" to value.settings.passwordRequired,
            "manualApproval" to value.settings.manualApproval,
        ),
        "permissions" to linkedMapOf(
            "defaults" to value.permissions.defaults.mapKeys { it.key.name },
            "individual" to value.permissions.individual.mapKeys { it.key.value }.mapValues { (_, rules) ->
                rules.mapKeys { it.key.name }
            },
        ),
        "sources" to value.sources.mapKeys { it.key.value }.mapValues { (_, source) ->
            linkedMapOf(
                "id" to source.id.value,
                "type" to source.type.name,
                "ownerInstallationId" to source.ownerInstallationId?.value,
                "state" to source.state.name,
            )
        },
        "emptySinceMs" to value.emptySinceMs,
        "createdAtMs" to value.createdAtMs,
        "revision" to value.revision,
        // §123: who is sharing right now; null (or absent, for older peers) means nobody.
        "screenShare" to value.screenShare?.let { share ->
            linkedMapOf(
                "id" to share.id,
                "sourceType" to share.sourceType.name,
                "sourceId" to share.sourceId?.value,
                "sharedByInstallationId" to share.sharedByInstallationId.value,
            )
        },
        // §66: who is speaking right now; null (or absent, for older peers) means silent.
        "audioShare" to value.audioShare?.let { share ->
            linkedMapOf(
                "id" to share.id,
                "sharedByInstallationId" to share.sharedByInstallationId.value,
            )
        },
        // §124 multi-view: secondary playback streams; absent (older peers) means none.
        "playbackStreams" to value.playbackStreams.mapValues { (_, stream) ->
            linkedMapOf(
                "source" to linkedMapOf(
                    "url" to stream.source.url,
                    "title" to stream.source.title,
                    "render" to stream.source.render.name,
                    "localFile" to stream.source.localFile?.let { share ->
                        linkedMapOf<String, Any?>(
                            "fileId" to share.fileId,
                            "name" to share.name,
                            "sizeBytes" to share.sizeBytes,
                            "mime" to share.mime,
                        )
                    },
                ),
                "playing" to stream.playing,
                "positionMs" to stream.positionMs,
                "ownerInstallationId" to stream.ownerInstallationId.value,
            )
        },
    )

    fun encodeSnapshot(value: RoomState): Map<String, Any?> = mapOf("room" to encodeRoom(value))

    fun decodeSnapshot(payload: Map<String, Any?>): RoomState = decodeRoom(payload.obj("room"))

    fun decodeRoom(value: Map<String, Any?>): RoomState {
        val participantMap = value.obj("participants").map { (id, raw) ->
            val p = raw.asObject("participant")
            val participant = Participant(
                id = ParticipantId(p.string("id")),
                installationId = InstallationId(p.string("installationId")),
                sessionId = SessionId(p.string("sessionId")),
                nickname = p.string("nickname"),
                joinedAtMs = p.long("joinedAtMs"),
                presence = Presence.valueOf(p.string("presence")),
            )
            ParticipantId(id) to participant
        }.toMap()

        val permissionRaw = value.obj("permissions")
        val defaultsRaw = permissionRaw.obj("defaults")
        val defaults = Permission.entries.associateWith { permission ->
            defaultsRaw.boolean(permission.name)
        }
        val individual = permissionRaw.obj("individual").map { (installationId, rawRules) ->
            val rules = rawRules.asObject("individual permission rules")
            InstallationId(installationId) to rules.map { (permissionName, rawAllowed) ->
                Permission.valueOf(permissionName) to (rawAllowed as? Boolean
                    ?: throw WireFormatException("Permission value must be boolean"))
            }.toMap()
        }.toMap()

        val sources = value.obj("sources").map { (id, raw) ->
            val source = raw.asObject("source")
            val decoded = ContentSource(
                id = SourceId(source.string("id")),
                type = SourceType.valueOf(source.string("type")),
                ownerInstallationId = source.optionalString("ownerInstallationId")?.let(::InstallationId),
                state = SourceState.valueOf(source.string("state")),
            )
            SourceId(id) to decoded
        }.toMap()

        return RoomState(
            id = RoomId(value.string("id")),
            lifecycle = RoomLifecycle.valueOf(value.string("lifecycle")),
            primaryOwnerInstallationId = InstallationId(value.string("primaryOwnerInstallationId")),
            temporaryOwnerInstallationId = value.optionalString("temporaryOwnerInstallationId")?.let(::InstallationId),
            participants = participantMap,
            bannedInstallations = value.array("bannedInstallations").map {
                InstallationId(it as? String ?: throw WireFormatException("Ban id must be string"))
            }.toSet(),
            settings = value["settings"]?.asObject("settings")?.let { settings ->
                RoomSettings(
                    name = settings.string("name"),
                    visibility = RoomVisibility.valueOf(settings.string("visibility")),
                    accessMode = RoomAccessMode.valueOf(settings.string("accessMode")),
                    passwordRequired = settings.boolean("passwordRequired"),
                    manualApproval = settings.boolean("manualApproval"),
                )
            } ?: RoomSettings(),
            permissions = PermissionPolicy(defaults, individual),
            sources = sources,
            emptySinceMs = value.optionalLong("emptySinceMs"),
            createdAtMs = value.long("createdAtMs"),
            revision = value.long("revision"),
            screenShare = value["screenShare"]?.let { raw ->
                val share = raw.asObject("screenShare")
                ScreenShareInfo(
                    id = share.string("id"),
                    sourceType = SourceType.valueOf(share.string("sourceType")),
                    sourceId = share.optionalString("sourceId")?.let(::SourceId),
                    sharedByInstallationId = InstallationId(share.string("sharedByInstallationId")),
                )
            },
            audioShare = value["audioShare"]?.let { raw ->
                val share = raw.asObject("audioShare")
                AudioShareInfo(
                    id = share.string("id"),
                    sharedByInstallationId = InstallationId(share.string("sharedByInstallationId")),
                )
            },
            // §124: absent key (older backend) reads as an empty map — no streams.
            playbackStreams = value["playbackStreams"]?.let { raw ->
                raw.asObject("playbackStreams").map { (sourceId, rawStream) ->
                    val stream = rawStream.asObject("playback stream")
                    val source = stream.obj("source")
                    sourceId to PlaybackStreamInfo(
                        source = PlaybackStreamSource(
                            url = source.string("url"),
                            title = source.optionalString("title"),
                            render = PlaybackRules.validateRender(source["render"]),
                            localFile = source["localFile"]?.let { rawFile ->
                                val file = rawFile.asObject("localFile")
                                LocalFileShare(
                                    fileId = file.string("fileId"),
                                    name = file.string("name"),
                                    sizeBytes = file.long("sizeBytes"),
                                    mime = file.string("mime"),
                                )
                            },
                        ),
                        playing = stream.boolean("playing"),
                        positionMs = stream.long("positionMs"),
                        ownerInstallationId = InstallationId(stream.string("ownerInstallationId")),
                    )
                }.toMap()
            } ?: emptyMap(),
        )
    }
}

@Suppress("UNCHECKED_CAST")
fun Any?.asObject(label: String): Map<String, Any?> =
    this as? Map<String, Any?> ?: throw WireFormatException("Expected $label object")

fun Map<String, Any?>.obj(key: String): Map<String, Any?> = this[key].asObject(key)
fun Map<String, Any?>.array(key: String): List<Any?> = this[key] as? List<Any?> ?: throw WireFormatException("Expected $key array")
fun Map<String, Any?>.string(key: String): String = this[key] as? String ?: throw WireFormatException("Expected $key string")
fun Map<String, Any?>.optionalString(key: String): String? = when (val value = this[key]) {
    null -> null
    is String -> value
    else -> throw WireFormatException("Expected $key string or null")
}
fun Map<String, Any?>.boolean(key: String): Boolean = this[key] as? Boolean ?: throw WireFormatException("Expected $key boolean")
fun Map<String, Any?>.long(key: String): Long = when (val value = this[key]) {
    is Long -> value
    is Int -> value.toLong()
    is Double -> if (value % 1.0 == 0.0) value.toLong() else throw WireFormatException("Expected integer $key")
    else -> throw WireFormatException("Expected $key integer")
}
fun Map<String, Any?>.optionalLong(key: String): Long? = if (this[key] == null) null else long(key)

class WireFormatException(message: String) : IllegalArgumentException(message)
