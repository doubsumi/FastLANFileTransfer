package com.fastlan.qingzhou.backend.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

/**
 * One active private IPv4 address of a physical LAN adapter. Virtual adapters (VPN, cellular
 * PDP, container bridges, loopback) are filtered out by [SystemNetworkEnvironment]. Tests may
 * construct these directly with loopback addresses.
 */
data class LanInterface(
    val interfaceName: String,
    val address: Inet4Address,
    val prefixLength: Int,
    private val broadcastOverride: Inet4Address? = null
) {
    init {
        require(prefixLength in 0..32) { "prefixLength out of range: $prefixLength" }
    }

    private val addressInt: Int = ipv4ToInt(address)
    private val maskInt: Int = if (prefixLength == 0) 0 else (-1 shl (32 - prefixLength))

    val networkAddress: Inet4Address get() = intToIpv4(addressInt and maskInt)

    fun contains(candidate: Inet4Address): Boolean = (ipv4ToInt(candidate) and maskInt) == (addressInt and maskInt)

    fun broadcastAddress(): Inet4Address =
        broadcastOverride ?: intToIpv4(addressInt or maskInt.inv())

    val hostAddress: String get() = address.hostAddress ?: ""

    companion object {
        fun ipv4ToInt(address: Inet4Address): Int {
            val bytes = address.address
            return ((bytes[0].toInt() and 0xFF) shl 24) or
                ((bytes[1].toInt() and 0xFF) shl 16) or
                ((bytes[2].toInt() and 0xFF) shl 8) or
                (bytes[3].toInt() and 0xFF)
        }

        fun intToIpv4(value: Int): Inet4Address {
            val bytes = byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte()
            )
            return InetAddress.getByAddress(bytes) as Inet4Address
        }

        fun prefixFor(address: Inet4Address, netmask: Inet4Address): Int {
            val mask = ipv4ToInt(netmask)
            var count = 0
            var bit = 0x80000000.toInt()
            while (bit != 0 && (mask and bit) != 0) {
                count++
                bit = bit ushr 1
            }
            return count
        }
    }
}

/**
 * IPv4 subnets that count as a private LAN. Loopback, CGNAT/carrier ranges, multicast and public
 * addresses are deliberately rejected; only RFC 1918 and IPv4 link-local are accepted.
 */
object LanAddresses {
    fun isPrivateLanAddress(address: Inet4Address): Boolean {
        val bytes = address.address
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return when {
            b0 == 10 -> true
            b0 == 172 && b1 in 16..31 -> true
            b0 == 192 && b1 == 168 -> true
            b0 == 169 && b1 == 254 -> true
            else -> false
        }
    }

    /**
     * Parses a numeric IPv4/IPv6 literal without ever triggering a DNS lookup. Returns null for
     * anything that is not a syntactically valid IP literal.
     */
    fun parseLiteral(text: String): InetAddress? {
        val value = text.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        val ipv4 = parseIpv4(value)
        if (ipv4 != null) return ipv4
        if (value.isEmpty() || !value.contains(':')) return null
        if (!value.all { it.isDigit() || it == ':' || it == '.' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return try {
            InetAddress.getByName(value)
        } catch (_: Exception) {
            null
        }
    }

    fun parseIpv4(text: String): Inet4Address? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            if (part.length > 1 && part[0] == '0') return null
            bytes[i] = value.toByte()
        }
        return InetAddress.getByAddress(bytes) as Inet4Address
    }

    /** Converts IPv4-mapped IPv6 (::ffff:a.b.c.d) to IPv4; returns null for other IPv6/unknown. */
    fun toInet4(address: InetAddress?): Inet4Address? {
        return when (address) {
            is Inet4Address -> address
            is Inet6Address -> {
                val bytes = address.address
                val mapped = bytes.take(10).all { it.toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF
                if (mapped) Inet4Address.getByAddress(bytes.copyOfRange(12, 16)) as Inet4Address else null
            }
            else -> null
        }
    }

    fun toInet4(text: String): Inet4Address? = toInet4(parseLiteral(text))
}

/** Supplies the LAN interfaces the app may advertise and accept traffic on. */
fun interface NetworkEnvironment {
    fun activeLanInterfaces(): List<LanInterface>
}

/**
 * Default environment: up, non-loopback interfaces with a private RFC 1918 / link-local IPv4.
 * Names that are known virtual/tunnel/cellular PDP interfaces are ignored so HTTP never binds to
 * a VPN, container bridge or carrier network address.
 */
class SystemNetworkEnvironment : NetworkEnvironment {
    override fun activeLanInterfaces(): List<LanInterface> {
        val result = ArrayList<LanInterface>()
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: SocketException) {
            null
        } ?: return emptyList()

        while (interfaces.hasMoreElements()) {
            val nif = interfaces.nextElement()
            val name = nif.name ?: continue
            if (!isPhysicalLanInterfaceName(name)) continue
            val up = try {
                nif.isUp
            } catch (_: SocketException) {
                false
            }
            if (!up || nif.isLoopback) continue
            for (interfaceAddress in nif.interfaceAddresses) {
                val address = interfaceAddress.address as? Inet4Address ?: continue
                if (address.isLoopbackAddress || address.isLinkLocalAddress && !LanAddresses.isPrivateLanAddress(address)) continue
                if (!LanAddresses.isPrivateLanAddress(address)) continue
                val prefix = interfaceAddress.networkPrefixLength.toInt().takeIf { it in 1..32 } ?: continue
                val broadcast = interfaceAddress.broadcast as? Inet4Address
                result += LanInterface(name, address, prefix, broadcast)
            }
        }
        result.sortWith(
            compareBy<LanInterface>(
                { preference(it.interfaceName) },
                { it.interfaceName.lowercase() },
                { LanInterface.ipv4ToInt(it.address) }
            )
        )
        return result
    }

    private fun isPhysicalLanInterfaceName(name: String): Boolean {
        val lower = name.lowercase()
        if (EXCLUDED_PREFIXES.any { lower.startsWith(it) }) return false
        if (EXCLUDED_TOKENS.any { lower.contains(it) }) return false
        return true
    }

    private fun preference(name: String): Int {
        val lower = name.lowercase()
        return when {
            lower.startsWith("wlan") || lower.startsWith("wifi") || lower.startsWith("swlan") -> 0
            lower.startsWith("eth") || lower.startsWith("en") -> 1
            else -> 2
        }
    }

    private companion object {
        val EXCLUDED_PREFIXES = listOf(
            "lo", "tun", "tap", "ppp", "rmnet", "ccmni", "pdp", "wg", "ipsec", "dummy", "sit",
            "v4-", "docker", "veth", "br-", "virbr", "zt", "tailscale", "utun", "awdl", "llw"
        )
        val EXCLUDED_TOKENS = listOf(
            "vethernet", "vmnet", "vmware", "virtualbox", "hyper-v", "wsl", "loopback", "bluetooth", "bt-pan"
        )
    }
}

/** True when [remote] is inside one of the allowed LAN subnets. */
fun interface RemoteAccessPolicy {
    fun isAllowed(remote: InetAddress?): Boolean
}

class LanSubnetAccessPolicy(private val networks: List<LanInterface>) : RemoteAccessPolicy {
    override fun isAllowed(remote: InetAddress?): Boolean {
        val v4 = LanAddresses.toInet4(remote) ?: return false
        return networks.any { it.contains(v4) }
    }
}

class AllowAllAccessPolicy : RemoteAccessPolicy {
    override fun isAllowed(remote: InetAddress?): Boolean = true
}
