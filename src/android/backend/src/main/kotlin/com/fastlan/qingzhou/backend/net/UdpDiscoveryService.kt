package com.fastlan.qingzhou.backend.net

import com.fastlan.qingzhou.backend.model.DiagnosticSink
import com.fastlan.qingzhou.backend.model.DiscoveredDevice
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.protocol.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException

/** Discovery boundary used by the backend engine. */
interface DeviceDiscoveryService {
    val devices: StateFlow<List<DiscoveredDevice>>
    suspend fun start(httpPort: Int)
    suspend fun stop()
}

data class DiscoveryConfig(
    val port: Int = Protocol.DISCOVERY_PORT,
    /** Destination port for outgoing presence broadcasts. Equal to [port] in production. */
    val sendPort: Int = port,
    val intervalMillis: Long = Protocol.PRESENCE_INTERVAL_MILLIS,
    val deviceTimeoutMillis: Long = Protocol.DEVICE_TIMEOUT_MILLIS,
    val cleanupIntervalMillis: Long = 1_000L,
    val maxPresenceBytes: Int = Protocol.MAX_PRESENCE_BYTES
)

/**
 * IPv4 UDP presence discovery.
 *
 * - Broadcasts `presence` JSON to every active private LAN subnet broadcast address every 3 s.
 * - Accepts datagrams only on port 45870 and only from an address inside one of the active LAN
 *   subnets; the peer address always comes from the datagram source, never from the payload.
 * - De-duplicates by `deviceId`, drops devices after 10 s without a valid presence.
 * - Owns a dedicated socket + IO scope; [stop] closes the socket immediately so Android leaving
 *   the foreground stops both heartbeats and reception at once.
 */
class UdpDiscoveryService(
    private val localDevice: LocalDevice,
    private val networkEnvironment: NetworkEnvironment,
    private val config: DiscoveryConfig = DiscoveryConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val diagnostics: DiagnosticSink = DiagnosticSink.NONE
) : DeviceDiscoveryService {

    private class Seen(val device: DiscoveredDevice, val lastSeenMillis: Long)

    private val seenLock = Any()
    private val seen = HashMap<String, Seen>()

    private val _devices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    override val devices: StateFlow<List<DiscoveredDevice>> = _devices.asStateFlow()

    private var scope: CoroutineScope? = null
    private var socket: DatagramSocket? = null
    private var jobs: List<Job> = emptyList()
    private var started = false

    override suspend fun start(httpPort: Int) {
        if (started) return
        val payload = PresenceCodec.encode(localDevice, httpPort)
        val allowedNetworks = networkEnvironment.activeLanInterfaces()
        val policy = LanSubnetAccessPolicy(allowedNetworks)

        val sock = DatagramSocket(null)
        try {
            sock.reuseAddress = true
            sock.broadcast = true
            // Bind explicitly to the IPv4 wildcard. Binding the generic wildcard may create a
            // dual-stack IPv6 socket on Android, which can miss IPv4 broadcast/multicast frames.
            val ipv4Wildcard = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
            sock.bind(InetSocketAddress(ipv4Wildcard, config.port))
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
        socket = sock
        diagnostics.log(
            "discovery listening on 0.0.0.0:${config.port} (sendPort=${config.sendPort}); subnets=" +
                allowedNetworks.joinToString { "${it.interfaceName}:${it.hostAddress}/${it.prefixLength}" }
        )
        started = true
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope

        jobs = listOf(
            newScope.launch { broadcastLoop(sock, payload) },
            newScope.launch { receiveLoop(sock, policy) },
            newScope.launch { cleanupLoop() }
        )
    }

    override suspend fun stop() {
        if (!started) return
        started = false
        val sock = socket
        socket = null
        // Close first: this unblocks DatagramSocket.receive() immediately.
        try {
            sock?.close()
        } catch (_: Exception) {
        }
        val currentScope = scope
        scope = null
        currentScope?.cancel()
        withTimeoutOrNull(1_500) {
            jobs.forEach { it.cancelAndJoin() }
        }
        jobs = emptyList()
        synchronized(seenLock) {
            seen.clear()
            _devices.value = emptyList()
        }
    }

    private suspend fun broadcastLoop(sock: DatagramSocket, payload: ByteArray) {
        while (currentCoroutineContext().isActive && !sock.isClosed) {
            val targets = runCatching { networkEnvironment.activeLanInterfaces() }
                .getOrDefault(emptyList())
                .map { InetSocketAddress(it.broadcastAddress(), config.sendPort) }
                .distinct()
            for (target in targets) {
                try {
                    sock.send(DatagramPacket(payload, payload.size, target))
                } catch (e: IOException) {
                    if (!sock.isClosed) diagnostics.log("presence broadcast failed: ${e.javaClass.simpleName}")
                }
            }
            delay(config.intervalMillis)
        }
    }

    private suspend fun receiveLoop(sock: DatagramSocket, policy: RemoteAccessPolicy) {
        val buffer = ByteArray(1500)
        while (currentCoroutineContext().isActive && !sock.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                sock.receive(packet)
            } catch (e: SocketException) {
                if (sock.isClosed) return
                diagnostics.log("presence receive failed: ${e.javaClass.simpleName}")
                continue
            } catch (e: IOException) {
                if (sock.isClosed) return
                diagnostics.log("presence receive failed: ${e.javaClass.simpleName}")
                continue
            }
            val source = LanAddresses.toInet4(packet.address)
            if (source == null) {
                diagnostics.log("presence ignored from ${packet.address?.hostAddress}: not IPv4")
                continue
            }
            if (!policy.isAllowed(source)) {
                diagnostics.log("presence ignored from ${source.hostAddress}: outside allowed LAN subnets")
                continue
            }
            if (packet.length <= 0 || packet.length > config.maxPresenceBytes) {
                diagnostics.log("presence ignored from ${source.hostAddress}: invalid datagram size ${packet.length}")
                continue
            }
            val copy = packet.data.copyOfRange(0, packet.length)
            val message = PresenceCodec.decode(copy, config.maxPresenceBytes)
            if (message == null) {
                diagnostics.log("presence ignored from ${source.hostAddress}: invalid payload")
                continue
            }
            if (message.deviceId == localDevice.deviceId) continue
            onPresence(message, source)
        }
    }

    private fun onPresence(message: com.fastlan.qingzhou.backend.net.PresenceMessage, source: Inet4Address) {
        val now = clock()
        val hostAddress = source.hostAddress ?: return
        val device = DiscoveredDevice(
            deviceId = message.deviceId,
            deviceName = message.deviceName,
            platform = message.platform,
            hostAddress = hostAddress,
            httpPort = message.httpPort,
            lastSeenEpochMillis = now,
            appVersion = message.appVersion
        )
        val changed: Boolean
        synchronized(seenLock) {
            val previous = seen[device.deviceId]
            seen[device.deviceId] = Seen(device, now)
            changed = previous == null || previous.device.metadataDiffers(device)
            if (previous == null) {
                diagnostics.log("device seen: ${device.deviceName} (${device.platform.wire}) at ${device.hostAddress}:${device.httpPort}")
            }
            if (changed) _devices.value = snapshotLocked()
        }
    }

    private suspend fun cleanupLoop() {
        while (currentCoroutineContext().isActive) {
            delay(config.cleanupIntervalMillis)
            val now = clock()
            val changed: Boolean
            synchronized(seenLock) {
                val iterator = seen.entries.iterator()
                var removed = false
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (now - entry.value.lastSeenMillis > config.deviceTimeoutMillis) {
                        diagnostics.log("device offline: ${entry.value.device.deviceName} at ${entry.value.device.hostAddress}")
                        iterator.remove()
                        removed = true
                    }
                }
                changed = removed
                if (changed) _devices.value = snapshotLocked()
            }
        }
    }

    private fun snapshotLocked(): List<DiscoveredDevice> =
        seen.values.map { it.device }.sortedWith(compareBy({ it.deviceName.lowercase() }, { it.deviceId }))

    private fun DiscoveredDevice.metadataDiffers(other: DiscoveredDevice): Boolean =
        deviceName != other.deviceName || platform != other.platform || hostAddress != other.hostAddress ||
            httpPort != other.httpPort || appVersion != other.appVersion
}
