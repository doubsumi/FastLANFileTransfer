package com.fastlan.qingzhou.backend.net

import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.protocol.PresenceDto
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.protocol.ProtocolJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Validated UDP presence payload. */
data class PresenceMessage(
    val protocolVersion: Int,
    val deviceId: String,
    val deviceName: String,
    val platform: DevicePlatform,
    val httpPort: Int,
    val appVersion: String
)

/** Encodes and validates UDP presence datagrams per protocol section 2. */
object PresenceCodec {
    fun encode(localDevice: LocalDevice, httpPort: Int): ByteArray {
        require(httpPort in 1..65535) { "httpPort must be 1..65535" }
        require(isValidId(localDevice.deviceId)) { "invalid local deviceId" }
        val dto = PresenceDto(
            deviceId = localDevice.deviceId,
            deviceName = localDevice.deviceName.take(Protocol.MAX_DEVICE_NAME_LENGTH),
            platform = localDevice.platform.wire,
            httpPort = httpPort,
            appVersion = localDevice.appVersion
        )
        return ProtocolJson.encodePresence(dto).toByteArray(Charsets.UTF_8)
    }

    /** Returns null for malformed JSON, wrong version, illegal port, empty IDs or unknown platform. */
    fun decode(payload: ByteArray, maxBytes: Int = Protocol.MAX_PRESENCE_BYTES): PresenceMessage? {
        if (payload.isEmpty() || payload.size > maxBytes) return null
        val element = try {
            ProtocolJson.json.parseToJsonElement(payload.decodeToString(throwOnInvalidSequence = true))
        } catch (_: Exception) {
            return null
        }
        val obj = element as? JsonObject ?: return null

        val messageType = obj.string("messageType") ?: return null
        if (messageType != PresenceDto.MESSAGE_TYPE) return null

        val protocolVersion = obj.int("protocolVersion") ?: return null
        if (protocolVersion != Protocol.VERSION) return null

        val deviceId = obj.string("deviceId")?.takeIf(::isValidId) ?: return null
        val deviceName = obj.string("deviceName")?.trim()?.takeIf { it.isNotEmpty() && it.length <= Protocol.MAX_DEVICE_NAME_LENGTH }
            ?: return null
        val platform = obj.string("platform")?.let(DevicePlatform::fromWire) ?: return null
        val httpPort = obj.int("httpPort")?.takeIf { it in 1..65535 } ?: return null
        val appVersion = obj.string("appVersion")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 32 } ?: return null

        return PresenceMessage(protocolVersion, deviceId, deviceName, platform, httpPort, appVersion)
    }

    fun isValidId(value: String): Boolean =
        value.isNotBlank() && value.length <= Protocol.MAX_ID_LENGTH &&
            value.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }

    private fun JsonObject.string(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.contentOrNull
    }

    private fun JsonObject.int(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.intOrNull
    }
}
