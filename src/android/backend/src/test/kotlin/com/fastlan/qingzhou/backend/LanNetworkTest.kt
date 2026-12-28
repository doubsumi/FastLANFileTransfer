package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.net.LanAddresses
import com.fastlan.qingzhou.backend.net.LanInterface
import com.fastlan.qingzhou.backend.net.LanSubnetAccessPolicy
import com.fastlan.qingzhou.backend.net.PresenceCodec
import com.fastlan.qingzhou.backend.net.SystemNetworkEnvironment
import com.fastlan.qingzhou.backend.protocol.ProtocolJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class LanNetworkTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val fakeLoopbackInterface = LanInterface("wlan0", loopback, 8, loopback)

    @Test
    fun ipv4LiteralParsingNeverResolvesHostnames() {
        assertNotNull(LanAddresses.parseIpv4("192.168.1.20"))
        assertNull(LanAddresses.parseIpv4("192.168.1.256"))
        assertNull(LanAddresses.parseIpv4("192.168.01.2"))
        assertNull(LanAddresses.parseIpv4("192.168.1"))
        assertNull(LanAddresses.parseLiteral("localhost"))
        assertNull(LanAddresses.parseLiteral("example.com"))
        assertNull(LanAddresses.parseLiteral(""))
        assertNotNull(LanAddresses.parseLiteral("fe80::1%wlan0"))
        assertNotNull(LanAddresses.parseLiteral("::ffff:192.168.1.5"))
    }

    @Test
    fun onlyRfc1918AndLinkLocalCountAsPrivateLan() {
        assertTrue(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("10.0.0.5")!!))
        assertTrue(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("172.16.0.1")!!))
        assertTrue(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("172.31.255.254")!!))
        assertTrue(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("192.168.0.1")!!))
        assertTrue(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("169.254.10.2")!!))
        assertFalse(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("172.32.0.1")!!))
        assertFalse(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("8.8.8.8")!!))
        assertFalse(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("100.64.0.1")!!))
        assertFalse(LanAddresses.isPrivateLanAddress(loopback))
        assertFalse(LanAddresses.isPrivateLanAddress(LanAddresses.parseIpv4("224.0.0.251")!!))
    }

    @Test
    fun interfaceComputesBroadcastAndSubnetMembership() {
        val wifi = LanInterface("wlan0", LanAddresses.parseIpv4("192.168.1.23")!!, 24)
        assertEquals("192.168.1.255", wifi.broadcastAddress().hostAddress)
        assertTrue(wifi.contains(LanAddresses.parseIpv4("192.168.1.1")!!))
        assertTrue(wifi.contains(LanAddresses.parseIpv4("192.168.1.254")!!))
        assertFalse(wifi.contains(LanAddresses.parseIpv4("192.168.2.1")!!))

        val slash20 = LanInterface("wlan0", LanAddresses.parseIpv4("10.1.15.9")!!, 20)
        assertEquals("10.1.15.255", slash20.broadcastAddress().hostAddress)

        val slash16 = LanInterface("eth0", LanAddresses.parseIpv4("172.16.5.4")!!, 16)
        assertEquals("172.16.255.255", slash16.broadcastAddress().hostAddress)
    }

    @Test
    fun subnetPolicyAllowsOnlySameSubnet() {
        val networks = listOf(
            LanInterface("wlan0", LanAddresses.parseIpv4("192.168.1.23")!!, 24),
            LanInterface("eth0", LanAddresses.parseIpv4("10.20.30.40")!!, 16)
        )
        val policy = LanSubnetAccessPolicy(networks)
        assertTrue(policy.isAllowed(LanAddresses.parseLiteral("192.168.1.99")))
        assertTrue(policy.isAllowed(LanAddresses.parseLiteral("10.20.200.1")))
        assertTrue(policy.isAllowed(LanAddresses.parseLiteral("::ffff:192.168.1.99")))
        assertFalse(policy.isAllowed(LanAddresses.parseLiteral("192.168.2.99")))
        assertFalse(policy.isAllowed(LanAddresses.parseLiteral("8.8.8.8")))
        assertFalse(policy.isAllowed(LanAddresses.parseLiteral("127.0.0.1")))
        assertFalse(policy.isAllowed(null))
        assertFalse(policy.isAllowed(LanAddresses.parseLiteral("fe80::1")))
    }

    @Test
    fun loopbackTestEnvironmentIsAllowedByItsOwnSubnet() {
        val policy = LanSubnetAccessPolicy(listOf(fakeLoopbackInterface))
        assertTrue(policy.isAllowed(loopback))
    }

    @Test
    fun systemEnvironmentExcludesLoopbackAndVirtualAdapters() {
        val interfaces = SystemNetworkEnvironment().activeLanInterfaces()
        for (iface in interfaces) {
            assertFalse(iface.address.isLoopbackAddress)
            assertTrue(LanAddresses.isPrivateLanAddress(iface.address))
            assertTrue("unexpected virtual adapter " + iface.interfaceName, iface.interfaceName.isNotBlank())
            val lower = iface.interfaceName.lowercase()
            assertFalse(lower.startsWith("tun") || lower.startsWith("rmnet") || lower.startsWith("vethernet"))
        }
    }
}

class PresenceCodecTest {
    private val local = LocalDevice(deviceId = "3f1d2c8e-6a1d-4f4e-9e3b-1a2b3c4d5e6f", deviceName = "Pixel 9", platform = DevicePlatform.ANDROID)

    @Test
    fun roundTripKeepsAllProtocolFields() {
        val bytes = PresenceCodec.encode(local, 54321)
        assertTrue("presence must fit in common MTU", bytes.size < 1200)
        val decoded = PresenceCodec.decode(bytes)
        assertNotNull(decoded)
        assertEquals(1, decoded!!.protocolVersion)
        assertEquals(local.deviceId, decoded.deviceId)
        assertEquals("Pixel 9", decoded.deviceName)
        assertEquals(DevicePlatform.ANDROID, decoded.platform)
        assertEquals(54321, decoded.httpPort)
        assertEquals(local.appVersion, decoded.appVersion)
        val json = bytes.toString(Charsets.UTF_8)
        assertTrue(json.contains("\"messageType\":\"presence\""))
    }

    @Test
    fun acceptsWindowsGuidPresenceAndUnknownFutureFields() {
        val json = """{"messageType":"presence","protocolVersion":1,"deviceId":"b3b0e7a5-2a4e-4f6e-9a77-0123456789ab","deviceName":"DESKTOP-ABC","platform":"windows","httpPort":45871,"appVersion":"0.1.1","futureField":true}"""
        val decoded = PresenceCodec.decode(json.toByteArray())
        assertNotNull(decoded)
        assertEquals(DevicePlatform.WINDOWS, decoded!!.platform)
        assertEquals(45871, decoded.httpPort)
    }

    @Test
    fun rejectsEveryMalformedOrUnsupportedVariant() {
        val valid = PresenceCodec.encode(local, 50000).toString(Charsets.UTF_8)
        val invalid = listOf(
            "",
            "not json",
            "[]",
            valid.replace("\"presence\"", "\"hello\""),
            valid.replace("\"protocolVersion\":1", "\"protocolVersion\":2"),
            valid.replace("\"protocolVersion\":1", "\"protocolVersion\":\"1\""),
            valid.replace("\"httpPort\":50000", "\"httpPort\":0"),
            valid.replace("\"httpPort\":50000", "\"httpPort\":70000"),
            valid.replace("\"httpPort\":50000", "\"httpPort\":\"50000\""),
            valid.replace("\"platform\":\"android\"", "\"platform\":\"linux\""),
            valid.replace(local.deviceId, ""),
            valid.replace("\"deviceName\":\"Pixel 9\"", "\"deviceName\":\"   \""),
            valid.replace("\"appVersion\":\"${com.fastlan.qingzhou.backend.protocol.Protocol.APP_VERSION}\"", "\"appVersion\":\"\""),
            valid.replace("\"messageType\"", "\"type\""),
            valid.substring(0, valid.length - 1)
        )
        for (payload in invalid) {
            assertNull("should reject: $payload", PresenceCodec.decode(payload.toByteArray()))
        }
        assertNull(PresenceCodec.decode(ByteArray(1300) { ' '.code.toByte() }))
    }

    @Test
    fun protocolJsonEncodesExpectedCamelCaseNames() {
        val bytes = PresenceCodec.encode(local, 50000).toString(Charsets.UTF_8)
        for (field in listOf("messageType", "protocolVersion", "deviceId", "deviceName", "platform", "httpPort", "appVersion")) {
            assertTrue("missing $field in $bytes", bytes.contains("\"$field\""))
        }
        assertNotNull(ProtocolJson.json)
    }
}
