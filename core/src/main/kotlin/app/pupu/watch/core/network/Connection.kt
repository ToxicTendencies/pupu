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
    private val reconnectFailureAfterMs: Long = 30_000,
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
            if (elapsed >= reconnectFailureAfterMs) ConnectionState.FAILED else ConnectionState.RECONNECTING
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
        val base = 250L shl attempt.coerceAtMost(4)
        return base.coerceAtMost(4_000L)
    }
}
