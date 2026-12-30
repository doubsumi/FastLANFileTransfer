package com.fastlan.qingzhou.backend.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

@Serializable
data class DeviceInfoDto(
    val protocolVersion: Int,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val appVersion: String
)

@Serializable
data class PublishedFileDto(
    val fileId: String,
    val name: String,
    val size: Long? = null,
    val modifiedAt: String? = null,
    val visibility: String? = null
)

@Serializable
data class FileListDto(val files: List<PublishedFileDto>)

@Serializable
data class WebPublicFileDto(
    val fileId: String,
    val name: String,
    val size: Long? = null,
    val modifiedAt: String? = null,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val local: Boolean,
    val downloadUrl: String,
    val onlineSource: Boolean = false
)

@Serializable
data class WebPublicFileListDto(val files: List<WebPublicFileDto>)

@Serializable
data class WebDeviceDto(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val local: Boolean,
    val baseUrl: String
)

@Serializable
data class WebDeviceListDto(val devices: List<WebDeviceDto>)

@Serializable
data class DownloadRequestDto(
    val requestId: String,
    val requesterDeviceId: String,
    val requesterDeviceName: String,
    val fileId: String
)

@Serializable
data class DownloadRequestCreatedDto(
    val requestId: String,
    val status: String,
    val expiresAt: String
)

@Serializable
data class DownloadRequestStatusDto(
    val requestId: String,
    val status: String,
    val expiresAt: String,
    val inviteToken: String? = null,
    val tokenExpiresAt: String? = null
)

@Serializable
data class PublishedFileEnvelopeDto(val file: PublishedFileDto)

@Serializable
data class OfferRequestDto(
    val offerId: String,
    val sourceDeviceId: String,
    val sourceDeviceName: String,
    val fileId: String,
    val fileName: String,
    val fileSize: Long? = null,
    val expiresAt: String,
    val sourceHttpPort: Int? = null,
    val inviteToken: String = ""
)

@Serializable
data class OfferAcceptedDto(val offerId: String, val status: String)

@Serializable
data class ErrorDto(val code: String, val message: String)

@Serializable
data class ErrorEnvelopeDto(val error: ErrorDto)

@Serializable
data class PresenceDto(
    val messageType: String = MESSAGE_TYPE,
    val protocolVersion: Int = Protocol.VERSION,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val httpPort: Int,
    val appVersion: String
) {
    companion object {
        const val MESSAGE_TYPE = "presence"
    }
}

/** JSON configuration used for every endpoint. Unknown fields are ignored for forward compatibility. */
object ProtocolJson {
    val json: Json = Json {
        encodeDefaults = true
        explicitNulls = true
        ignoreUnknownKeys = true
        isLenient = false
    }

    fun encodeDeviceInfo(localDeviceId: String, deviceName: String, platform: String, appVersion: String): String =
        json.encodeToString(
            DeviceInfoDto.serializer(),
            DeviceInfoDto(Protocol.VERSION, localDeviceId, deviceName, platform, appVersion)
        )

    fun encodeError(errorCode: ErrorCode, userMessage: String = errorCode.userMessage): String =
        json.encodeToString(
            ErrorEnvelopeDto.serializer(),
            ErrorEnvelopeDto(ErrorDto(errorCode.wire, userMessage))
        )

    fun encodePresence(dto: PresenceDto): String = json.encodeToString(PresenceDto.serializer(), dto)

    /**
     * Strictly decodes an offer object. Returns null when the JSON is malformed or a field has the
     * wrong JSON type (for example `"fileSize": "1024"` or a numeric `offerId`), because the
     * protocol requires exact field types.
     */
    fun decodeOfferRequest(text: String): OfferRequestDto? {
        val obj = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return null

        fun requiredString(key: String): String? {
            val primitive = obj[key] as? JsonPrimitive ?: return null
            return if (primitive.isString) primitive.content else null
        }

        fun optionalInteger(key: String): Pair<Boolean, Long?> {
            val element = obj[key]
            if (element == null || element is JsonNull) return true to null
            if (element !is JsonPrimitive || element.isString) return false to null
            if (element.content.isEmpty() || element.content.length > 20) return false to null
            if (!element.content.all { it in '0'..'9' || it == '-' } || element.content.count { it == '-' } > 1) return false to null
            if (element.content.startsWith("-") && element.content.drop(1).isEmpty()) return false to null
            val value = element.content.toLongOrNull() ?: return false to null
            return true to value
        }

        val offerId = requiredString("offerId") ?: return null
        val sourceDeviceId = requiredString("sourceDeviceId") ?: return null
        val sourceDeviceName = requiredString("sourceDeviceName") ?: return null
        val fileId = requiredString("fileId") ?: return null
        val fileName = requiredString("fileName") ?: return null
        val expiresAt = requiredString("expiresAt") ?: return null
        val inviteToken = requiredString("inviteToken") ?: return null
        val (fileSizeOk, fileSize) = optionalInteger("fileSize")
        if (!fileSizeOk) return null
        val (portOk, portValue) = optionalInteger("sourceHttpPort")
        if (!portOk) return null
        if (portValue != null && portValue !in Int.MIN_VALUE..Int.MAX_VALUE) return null
        return OfferRequestDto(
            offerId = offerId,
            sourceDeviceId = sourceDeviceId,
            sourceDeviceName = sourceDeviceName,
            fileId = fileId,
            fileName = fileName,
            fileSize = fileSize,
            expiresAt = expiresAt,
            sourceHttpPort = portValue?.toInt(),
            inviteToken = inviteToken
        )
    }

    /**
     * Best-effort read of an optional top-level `protocolVersion` field that some senders may add
     * to an offer. Returns null when the field is absent or not an integer.
     */
    fun readOptionalProtocolVersion(text: String): Int? {
        val element: JsonElement = try {
            json.parseToJsonElement(text)
        } catch (_: Exception) {
            return null
        }
        val obj = element as? JsonObject ?: return null
        val primitive = obj["protocolVersion"] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.contentOrNull?.toIntOrNull()
    }

    fun decodeErrorEnvelope(text: String): ErrorDto? {
        return try {
            json.decodeFromString(ErrorEnvelopeDto.serializer(), text).error
        } catch (_: Exception) {
            null
        }
    }
}
