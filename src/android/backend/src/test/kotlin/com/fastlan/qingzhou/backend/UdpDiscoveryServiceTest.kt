package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.net.DiscoveryConfig
import com.fastlan.qingzhou.backend.net.LanInterface
import com.fastlan.qingzhou.backend.net.NetworkEnvironment
import com.fastlan.qingzhou.backend.net.PresenceCodec
import com.fastlan.qingzhou.backend.net.UdpDiscoveryService
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

class UdpDiscoveryServiceTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val environment = NetworkEnvironment {
        listOf(LanInterface("wlan0", loopback, 8, loopback))
    }

    private fun freeUdpPort(): Int = DatagramSocket(0, loopback).use { it.localPort }

    @Test
    fun broadcastsPresenceListensValidatesAndExpiresPeers() = runBlocking {
        val listenPort = freeUdpPort()
        val peer = DatagramSocket(InetSocketAddress(loopback, 0))
        peer.soTimeout = 2_000
        try {
            val local = LocalDevice("android-self-id", "Pixel 9", DevicePlatform.ANDROID, "0.1.1")
            val service = UdpDiscoveryService(
                localDevice = local,
                networkEnvironment = environment,
                config = DiscoveryConfig(
                    port = listenPort,
                    sendPort = peer.localPort,
                    intervalMillis = 120,
                    deviceTimeoutMillis = 400,
                    cleanupIntervalMillis = 40
                )
            )
            service.start(45678)
            try {
                // 1. First broadcast arrives promptly with the protocol fields.
                val packet = DatagramPacket(ByteArray(1500), 1500)
                peer.receive(packet)
                val first = PresenceCodec.decode(packet.data.copyOfRange(0, packet.length))
                assertNotNull("service must broadcast readable presence", first)
                assertEquals(local.deviceId, first!!.deviceId)
                assertEquals("Pixel 9", first.deviceName)
                assertEquals(DevicePlatform.ANDROID, first.platform)
                assertEquals(45678, first.httpPort)
                assertEquals(1, first.protocolVersion)

                // 2. Heartbeat continues every ~interval.
                var received = 1
                val deadline = System.currentTimeMillis() + 700
                while (System.currentTimeMillis() < deadline) {
                    try {
                        peer.receive(DatagramPacket(ByteArray(1500), 1500))
                        received++
                    } catch (_: SocketTimeoutException) {
                    }
                }
                assertTrue("expected several heartbeats, got $received", received >= 3)

                // 3. A valid Windows presence from the peer is tracked using the datagram source IP.
                val windows = LocalDevice("22222222-3333-4444-5555-666666666666", "DESKTOP-TEST", DevicePlatform.WINDOWS, "0.1.1")
                val windowsBytes = PresenceCodec.encode(windows, 45871)
                fun sendPeer(bytes: ByteArray) {
                    peer.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(loopback, listenPort)))
                }
                sendPeer(windowsBytes)
                waitUntil(description = "peer device appears") {
                    service.devices.value.any { it.deviceId == windows.deviceId }
                }
                val seen = service.devices.value.single()
                assertEquals("DESKTOP-TEST", seen.deviceName)
                assertEquals(DevicePlatform.WINDOWS, seen.platform)
                assertEquals("127.0.0.1", seen.hostAddress)
                assertEquals(45871, seen.httpPort)

                // 4. Own presence echo and malformed packets are ignored.
                sendPeer(PresenceCodec.encode(local, 45678))
                sendPeer("garbage".toByteArray())
                sendPeer(windowsBytes.copyOf(windowsBytes.size - 3))
                delay(150)
                assertEquals(1, service.devices.value.size)

                // 5. Missing heartbeats for longer than the timeout remove the device.
                waitUntil(2_500, "peer expires") { service.devices.value.isEmpty() }

                // 6. Repeated presence refreshes the timestamp without changing the list size.
                sendPeer(windowsBytes)
                waitUntil(description = "peer re-appears") { service.devices.value.isNotEmpty() }
                sendPeer(windowsBytes)
                delay(80)
                assertEquals(1, service.devices.value.size)
            } finally {
                service.stop()
                service.stop() // idempotent
            }
            assertTrue("stop must clear devices", service.devices.value.isEmpty())

            // 7. After stop no more broadcasts are emitted.
            delay(80)
            while (true) {
                try {
                    peer.receive(DatagramPacket(ByteArray(1500), 1500))
                } catch (_: SocketTimeoutException) {
                    break
                }
            }
        } finally {
            peer.close()
        }
    }

    @Test
    fun twoServicesDiscoverEachOtherAndDetectShutdown() = runBlocking {
        val portA = freeUdpPort()
        val portB = freeUdpPort()
        val configA = DiscoveryConfig(port = portA, sendPort = portB, intervalMillis = 100, deviceTimeoutMillis = 350, cleanupIntervalMillis = 40)
        val configB = DiscoveryConfig(port = portB, sendPort = portA, intervalMillis = 100, deviceTimeoutMillis = 350, cleanupIntervalMillis = 40)
        val deviceA = LocalDevice("aaaaaaaa-1111-4111-8111-aaaaaaaaaaaa", "Android Phone", DevicePlatform.ANDROID, "0.1.1")
        val deviceB = LocalDevice("bbbbbbbb-2222-4222-8222-bbbbbbbbbbbb", "Windows PC", DevicePlatform.WINDOWS, "0.1.1")
        val serviceA = UdpDiscoveryService(deviceA, environment, configA)
        val serviceB = UdpDiscoveryService(deviceB, environment, configB)
        try {
            serviceA.start(41001)
            serviceB.start(41002)
            waitUntil(3_000, "A sees B") { serviceA.devices.value.any { it.deviceId == deviceB.deviceId && it.httpPort == 41002 } }
            waitUntil(3_000, "B sees A") { serviceB.devices.value.any { it.deviceId == deviceA.deviceId && it.httpPort == 41001 } }

            // Stopping A stops its heartbeat, so B drops it after the timeout.
            serviceA.stop()
            waitUntil(3_000, "B drops stopped A") { serviceB.devices.value.none { it.deviceId == deviceA.deviceId } }
            assertTrue(serviceA.devices.value.isEmpty())
        } finally {
            serviceA.stop()
            serviceB.stop()
        }
    }
}
