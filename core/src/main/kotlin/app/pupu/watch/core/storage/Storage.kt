package app.pupu.watch.core.storage

import app.pupu.watch.core.RoomId
import app.pupu.watch.core.identity.LocalIdentity
import app.pupu.watch.core.room.RoomState

interface IdentityStore {
    fun load(): LocalIdentity?
    fun save(identity: LocalIdentity)
}

interface RoomSnapshotStore {
    fun load(roomId: RoomId): RoomState?
    fun save(state: RoomState)
    fun delete(roomId: RoomId)
}

class InMemoryIdentityStore : IdentityStore {
    private var identity: LocalIdentity? = null
    override fun load(): LocalIdentity? = identity
    override fun save(identity: LocalIdentity) { this.identity = identity }
}

class InMemoryRoomSnapshotStore : RoomSnapshotStore {
    private val states = mutableMapOf<RoomId, RoomState>()
    override fun load(roomId: RoomId): RoomState? = states[roomId]
    override fun save(state: RoomState) { states[state.id] = state }
    override fun delete(roomId: RoomId) { states.remove(roomId) }
}
