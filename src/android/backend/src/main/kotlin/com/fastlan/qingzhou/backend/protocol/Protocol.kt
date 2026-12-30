package com.fastlan.qingzhou.backend.protocol

import java.time.Instant
import java.time.OffsetDateTime

/** Wire-level constants shared by every LAN endpoint. Mirrors docs/protocol.md v1. */
object Protocol {
    const val VERSION = 1
    const val DISCOVERY_PORT = 45870
    const val API_PREFIX = "/api/v1"
    const val APP_VERSION = "0.1.7"

    const val PRESENCE_INTERVAL_MILLIS = 3_000L
    const val DEVICE_TIMEOUT_MILLIS = 10_000L
    const val OFFER_TTL_MILLIS = 60_000L
    const val RECOMMENDED_TRANSFER_BUFFER_BYTES = 1024 * 1024

    const val MAX_PRESENCE_BYTES = 1200
    const val MAX_OFFER_BODY_BYTES = 16 * 1024
    const val MAX_ERROR_BODY_BYTES = 8 * 1024
    const val MAX_ID_LENGTH = 128
    const val MAX_DEVICE_NAME_LENGTH = 128
    const val MAX_FILE_NAME_LENGTH = 255
    const val MAX_PENDING_OFFERS = 16
    const val MAX_PENDING_DOWNLOAD_REQUESTS = 16
    const val OFFER_HISTORY_LIMIT = 512
    const val MAX_RESPONSE_NAME_BYTES = 512
    /** Browser uploads are raw binary streams; the name travels percent-encoded in X-File-Name. */
    const val HEADER_FILE_NAME = "X-File-Name"
    const val MAX_UPLOAD_HEADER_CHARS = 1024

    /** Invitation bearer token for non-public file access; 32 random bytes as 64 lowercase hex chars. */
    const val HEADER_INVITE = "X-Qingzhou-Invite"
    const val INVITE_TOKEN_LENGTH = 64

    /** Browser online-source relay (WebSocket) endpoint under API_PREFIX. */
    const val RELAY_PATH = "/browser-source"
    const val RELAY_PROTOCOL_VERSION = 1
    const val RELAY_CHUNK_BYTES = 512 * 1024
    const val RELAY_WINDOW = 4
    const val RELAY_MAX_STREAMS_PER_FILE = 4
    const val RELAY_MAX_STREAMS_PER_SESSION = 8
    const val RELAY_MAX_STREAMS_GLOBAL = 16
    const val RELAY_STREAM_STALL_TIMEOUT_MILLIS = 30_000L
    const val RELAY_MAX_CONTROL_CHARS = 16 * 1024
    const val RELAY_MAX_FILE_NAME_CHARS = 1024

    const val RECEIVE_RELATIVE_PATH = "Download/轻舟"
    const val RECEIVE_LOCATION_LABEL = "下载/轻舟"
    const val PART_PREFIX = ".lanxfer-"
    const val PART_SUFFIX = ".part"

    const val HEADER_JSON = "application/json; charset=utf-8"
    const val MEDIA_JSON = "application/json"
    const val MEDIA_BINARY = "application/octet-stream"
}

/** Error codes defined in protocol section 5. Do not extend without updating docs/protocol.md. */
enum class ErrorCode(val wire: String, val httpStatus: Int, val userMessage: String) {
    INVALID_REQUEST("INVALID_REQUEST", 400, "请求内容无效"),
    UNSUPPORTED_PROTOCOL("UNSUPPORTED_PROTOCOL", 400, "协议版本不受支持"),
    LAN_ACCESS_DENIED("LAN_ACCESS_DENIED", 403, "仅允许同一局域网设备访问"),
    INVITE_INVALID("INVITE_INVALID", 403, "邀请无效或已过期"),
    RATE_LIMITED("RATE_LIMITED", 429, "请求过于频繁，请稍后重试"),
    DEVICE_NOT_FOUND("DEVICE_NOT_FOUND", 404, "设备信息不可用"),
    FILE_NOT_FOUND("FILE_NOT_FOUND", 404, "文件不可用，请确认原文件仍存在"),
    DUPLICATE_OFFER("DUPLICATE_OFFER", 409, "该接收通知已处理"),
    DUPLICATE_REQUEST("DUPLICATE_REQUEST", 409, "该下载申请已处理"),
    REQUEST_NOT_FOUND("REQUEST_NOT_FOUND", 404, "下载申请不存在或已失效"),
    OFFER_EXPIRED("OFFER_EXPIRED", 409, "邀请已过期"),
    DEVICE_OFFLINE("DEVICE_OFFLINE", 409, "对方设备已离线"),
    TRANSFER_IN_PROGRESS("TRANSFER_IN_PROGRESS", 409, "已有文件正在传输"),
    FILE_CHANGED("FILE_CHANGED", 409, "文件内容已变化，无法继续传输"),
    BROWSER_UPLOAD_DEPRECATED("BROWSER_UPLOAD_DEPRECATED", 410, "该方式已停用，请刷新页面后使用浏览器在线共享"),
    FILE_TOO_LARGE("FILE_TOO_LARGE", 413, "文件过大，无法接收"),
    UNSUPPORTED_MEDIA("UNSUPPORTED_MEDIA", 415, "不支持的请求格式"),
    SOURCE_UNREADABLE("SOURCE_UNREADABLE", 500, "文件不可用，请确认原文件仍存在"),
    SOURCE_READ_FAILED("SOURCE_READ_FAILED", 502, "文件源读取失败，请确认上传者页面仍保持打开"),
    SOURCE_BUSY("SOURCE_BUSY", 503, "文件源正忙，请稍后重试"),
    DESTINATION_UNAVAILABLE("DESTINATION_UNAVAILABLE", 507, "无法保存文件，请检查存储空间"),
    SERVICE_UNAVAILABLE("SERVICE_UNAVAILABLE", 503, "服务暂不可用，请稍后重试"),
    INTERNAL_ERROR("INTERNAL_ERROR", 500, "传输失败，请稍后重试");

    companion object {
        private val byWire = entries.associateBy { it.wire }
        fun fromWire(wire: String?): ErrorCode? = wire?.let(byWire::get)
    }
}

/**
 * Transport-level failure with a protocol error code and a short, path-free Chinese message that
 * is safe to show in the UI. [debugDetail] is for console diagnostics only and never sent on wire.
 */
class ApiException(
    val errorCode: ErrorCode,
    val userMessage: String = errorCode.userMessage,
    val debugDetail: String? = null,
    cause: Throwable? = null
) : Exception(debugDetail ?: errorCode.wire, cause)

/** Additional user-facing messages that are not tied to a single error code. */
object UserMessages {
    const val CONNECT_FAILED = "无法连接到对方设备，请确认设备仍在线"
    const val CONNECTION_INTERRUPTED = "连接中断，未完成文件已清理"
    const val UPLOAD_INTERRUPTED = "连接中断，传输未完成"
    const val TRANSFER_FAILED = "传输失败，未完成文件已清理"
    const val TRANSFER_CANCELLED = "传输已取消"
    const val TRANSFER_IN_PROGRESS = "已有文件正在传输，请稍后再试"
    const val PEER_OFFLINE = "对方已离线"
    const val OFFER_EXPIRED = "邀请已过期"
    const val OFFER_SEND_FAILED = "通知发送失败，对方可能已经离线"
    const val DOWNLOAD_REQUEST_SEND_FAILED = "下载申请发送失败，对方可能已经离线"
    const val DOWNLOAD_REQUEST_REJECTED = "对方拒绝了下载申请"
    const val DOWNLOAD_REQUEST_EXPIRED = "对方未响应，下载申请已过期"
    const val DOWNLOAD_REQUEST_WAITING = "已发送下载申请，等待对方同意"
    const val SELF_OFFLINE = "当前不在线，请返回应用后重试"
    const val NO_LAN_NETWORK = "网络不可用，请确认已连接 Wi-Fi 或以太网"
    const val SERVICE_START_FAILED = "无法启动局域网服务，请稍后重试"
    const val DISCOVERY_START_FAILED = "无法启动设备发现，请确认局域网权限"
    const val DESTINATION_UNAVAILABLE = "无法保存文件，请检查存储空间"
    const val SOURCE_UNAVAILABLE = "文件不可用，请确认原文件仍存在"
    const val SAVED_PREFIX = "已保存到"
}

/** ISO-8601 UTC helpers. Accepts both `Z` and explicit offsets because Windows emits offsets. */
object IsoTime {
    fun format(epochMillis: Long): String = Instant.ofEpochMilli(epochMillis).toString()

    fun parseToMillis(text: String): Long? {
        val value = text.trim()
        if (value.isEmpty()) return null
        val instant = runCatching { OffsetDateTime.parse(value).toInstant() }.getOrNull()
            ?: runCatching { Instant.parse(value) }.getOrNull()
            ?: return null
        return instant.toEpochMilli()
    }
}
