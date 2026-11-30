package app.pupu.watch.core.network

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    STARTING_BACKEND,
    CONNECTED,
    RECONNECTING,
    FAILED,
}

data class BackendEndpoints(
    val primary: String,
    val fallbacks: List<String> = emptyList(),
) {
    init { require(primary.isNotBlank()) }
    fun all(): List<String> = listOf(primary) + fallbacks.filter { it != primary }
}

class ConnectionSupervisor(
    private val backendWakeHintAfterMs: Long = 2_500,
    private val initialFailureAfterMs: Long = 35_000,
    /**
     * A reconnecting session never gives up by default. The previous 30 s window measured wall
     * clock time, so a device that slept for a minute woke up already past the deadline: the very
     * first `update()` returned FAILED, the retry loop exited and the room was unrecoverable
     * until the user recreated it. Recovery now keeps retrying for as long as it takes; pass a
     * finite value only where the old give-up behaviour is explicitly under test.
     */
    private val reconnectFailureAfterMs: Long? = null,
) {
    var state: ConnectionState = ConnectionState.DISCONNECTED
        private set

    private var attemptStartedAtMs: Long? = null
    private var reconnecting: Boolean = false

    fun beginInitialConnect(atMs: Long) {
        reconnecting = false
        attemptStartedAtMs = atMs
        state = ConnectionState.CONNECTING
    }

    fun connected() {
        state = ConnectionState.CONNECTED
        attemptStartedAtMs = null
        reconnecting = false
    }

    fun connectionLost(atMs: Long) {
        reconnecting = true
        attemptStartedAtMs = atMs
        state = ConnectionState.RECONNECTING
    }

    fun update(atMs: Long): ConnectionState {
        val started = attemptStartedAtMs ?: return state
        val elapsed = atMs - started
        state = if (reconnecting) {
            val limit = reconnectFailureAfterMs
            if (limit != null && elapsed >= limit) ConnectionState.FAILED else ConnectionState.RECONNECTING
        } else {
            when {
                elapsed >= initialFailureAfterMs -> ConnectionState.FAILED
                elapsed >= backendWakeHintAfterMs -> ConnectionState.STARTING_BACKEND
                else -> ConnectionState.CONNECTING
            }
        }
        return state
    }

    fun retryDelayMs(attempt: Int): Long {
        require(attempt >= 0)
        if (attempt <= 4) return (250L shl attempt).coerceAtMost(4_000L)
        // Long outages (device asleep, backend restarting, network switched) back off further so a
        // sleeping client does not hammer the backend, while still retrying often enough to notice
        // a recovery quickly.
        return (4_000L shl (attempt - 4).coerceAtMost(2)).coerceAtMost(15_000L)
    }
}
