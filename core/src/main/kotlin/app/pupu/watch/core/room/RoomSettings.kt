package app.pupu.watch.core.room

enum class RoomVisibility { VISIBLE, HIDDEN }
enum class RoomAccessMode { OPEN, CLOSED }

data class RoomSettings(
    val name: String = "Комната",
    val visibility: RoomVisibility = RoomVisibility.VISIBLE,
    val accessMode: RoomAccessMode = RoomAccessMode.OPEN,
    val passwordRequired: Boolean = false,
    val manualApproval: Boolean = false,
) {
    init {
        require(name.isNotBlank()) { "Room name must not be blank" }
        require(name.length <= 120) { "Room name is too long" }
    }
}
