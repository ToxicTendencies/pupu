package app.pupu.watch.core.network

import app.pupu.watch.core.SessionId
import app.pupu.watch.core.identity.IdentityService
import app.pupu.watch.core.identity.LocalIdentity

data class ConnectedInternetRoomClient(
    val endpoint: String,
    val sessionId: SessionId,
    val client: InternetRoomClient,
) : AutoCloseable {
    override fun close() = client.close()
}

class BackendConnectionException(
    val attempts: List<EndpointAttemptFailure>,
) : IllegalStateException(
    buildString {
        append("Unable to connect to any backend endpoint")
        attempts.forEach { append("\n- ").append(it.endpoint).append(": ").append(it.cause.message ?: it.cause::class.simpleName) }
    },
    attempts.lastOrNull()?.cause,
)

data class EndpointAttemptFailure(val endpoint: String, val cause: Throwable)

/**
 * Tries the primary backend first, then configured fallbacks. A fresh session identity is created
 * for every actual connection attempt, so failed sockets never share a live session identity.
 */
class InternetRoomConnector(
    private val identityService: IdentityService = IdentityService(),
) {
    fun connect(
        endpoints: BackendEndpoints,
        identity: LocalIdentity,
        timeoutPerEndpointMs: Long = 8_000,
        listener: RoomWireListener = RoomWireListener {},
        stateListener: ConnectionStateListener = ConnectionStateListener {},
    ): ConnectedInternetRoomClient {
        val failures = mutableListOf<EndpointAttemptFailure>()
        for (endpoint in endpoints.all()) {
            val sessionId = identityService.createSessionId()
            val client = InternetRoomClient(endpoint, identity, sessionId, identityService, listener, stateListener)
            try {
                client.connectAndAuthenticate(timeoutPerEndpointMs)
                return ConnectedInternetRoomClient(endpoint, sessionId, client)
            } catch (error: Throwable) {
                failures += EndpointAttemptFailure(endpoint, error)
                runCatching { client.close() }
            }
        }
        throw BackendConnectionException(failures)
    }
}
