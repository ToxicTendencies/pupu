package app.pupu.watch.core.network.lan

import app.pupu.watch.core.InstallationId
import app.pupu.watch.core.RoomId
import app.pupu.watch.core.network.json.Json
import app.pupu.watch.core.network.long
import app.pupu.watch.core.network.optionalString
import app.pupu.watch.core.network.string
import app.pupu.watch.core.protocol.Protocol
import app.pupu.watch.core.room.RoomVisibility
import app.pupu.watch.core.room.RoomAccessMode
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class LanRoomAdvertisement(
    val roomId: RoomId,
    val name: String,
    val tcpPort: Int,
    val hostInstallationId: InstallationId,
    val requiresPassword: Boolean,
    val requiresApproval: Boolean,
    val visibility: RoomVisibility = RoomVisibility.VISIBLE,
    val accessMode: RoomAccessMode = RoomAccessMode.OPEN,
)

data class DiscoveredLanRoom(
    val advertisement: LanRoomAdvertisement,
    val hostAddress: InetAddress,
    val lastSeenAtMs: Long,
)

object LanDiscoveryCodec {
    fun encode(value: LanRoomAdvertisement): ByteArray = Json.stringify(mapOf(
        "kind" to "pupu-room-v1",
        "protocol" to mapOf("major" to Protocol.CURRENT.major, "minor" to Protocol.CURRENT.minor),
        "roomId" to value.roomId.value,
        "name" to value.name,
        "tcpPort" to value.tcpPort,
        "hostInstallationId" to value.hostInstallationId.value,
        "requiresPassword" to value.requiresPassword,
        "requiresApproval" to value.requiresApproval,
        "visibility" to value.visibility.name,
        "accessMode" to value.accessMode.name,
    )).toByteArray(Charsets.UTF_8)

    fun decode(bytes: ByteArray): LanRoomAdvertisement {
        require(bytes.size <= MAX_BEACON_BYTES) { "LAN discovery beacon is too large" }
        val value = Json.parseObject(bytes.toString(Charsets.UTF_8))
        require(value.string("kind") == "pupu-room-v1") { "Unknown LAN discovery packet" }
        val protocol = value["protocol"] as? Map<*, *> ?: error("Missing protocol")
        val major = (protocol["major"] as? Number)?.toInt() ?: error("Missing protocol major")
        require(major == Protocol.CURRENT.major) { "Incompatible LAN protocol" }
        val name = value.string("name")
        require(name.isNotBlank() && name.length <= 120) { "Invalid room name" }
        val port = value.long("tcpPort").toInt()
        require(port in 1..65535) { "Invalid room port" }
        return LanRoomAdvertisement(
            roomId = RoomId(value.string("roomId")),
            name = name,
            tcpPort = port,
            hostInstallationId = InstallationId(value.string("hostInstallationId")),
            requiresPassword = value["requiresPassword"] as? Boolean ?: false,
            requiresApproval = value["requiresApproval"] as? Boolean ?: false,
            visibility = value.optionalString("visibility")?.let(RoomVisibility::valueOf) ?: RoomVisibility.VISIBLE,
            accessMode = value.optionalString("accessMode")?.let(RoomAccessMode::valueOf) ?: RoomAccessMode.OPEN,
        )
    }

    const val MAX_BEACON_BYTES = 4 * 1024
}

/**
 * UDP multicast discovery for visible LAN rooms. Android callers must acquire WifiManager.MulticastLock
 * while browsing/advertising; that platform permission wrapper intentionally lives outside core.
 */
class LanRoomAdvertiser(
    private val advertisement: () -> LanRoomAdvertisement,
    private val intervalMs: Long = 1_000,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private var socket: MulticastSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val s = MulticastSocket().also { it.timeToLive = 1 }
        socket = s
        thread(name = "pupu-lan-advertiser", isDaemon = true) {
            val target = InetSocketAddress(GROUP, PORT)
            try {
                while (running.get()) {
                    val data = LanDiscoveryCodec.encode(advertisement())
                    s.send(DatagramPacket(data, data.size, target))
                    Thread.sleep(intervalMs)
                }
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                if (running.get()) throw e
            } finally {
                s.close()
            }
        }
    }

    override fun close() {
        running.set(false)
        socket?.close()
        socket = null
    }
}

class LanRoomBrowser(
    private val onRoom: (DiscoveredLanRoom) -> Unit,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private var socket: MulticastSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val group = InetAddress.getByName(GROUP)
        val s = MulticastSocket(null).also {
            // Must be configured before bind so multiple room browsers/migration waiters can
            // coexist on Windows/Android on the same multicast discovery port.
            it.reuseAddress = true
            it.bind(InetSocketAddress(PORT))
            @Suppress("DEPRECATION")
            it.joinGroup(group)
        }
        socket = s
        thread(name = "pupu-lan-browser", isDaemon = true) {
            val buffer = ByteArray(LanDiscoveryCodec.MAX_BEACON_BYTES)
            try {
                while (running.get()) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    s.receive(packet)
                    runCatching {
                        val payload = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                        val ad = LanDiscoveryCodec.decode(payload)
                        onRoom(DiscoveredLanRoom(ad, packet.address, System.currentTimeMillis()))
                    }
                }
            } catch (e: Throwable) {
                if (running.get()) throw e
            } finally {
                runCatching {
                    @Suppress("DEPRECATION")
                    s.leaveGroup(group)
                }
                s.close()
            }
        }
    }

    override fun close() {
        running.set(false)
        socket?.close()
        socket = null
    }
}

const val LAN_ROOM_TTL_MS: Long = 3_500
private const val GROUP = "239.255.77.77"
private const val PORT = 47_777
