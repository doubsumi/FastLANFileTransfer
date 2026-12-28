package com.fastlan.qingzhou.backend.transfer

import com.fastlan.qingzhou.backend.protocol.Protocol
import java.util.UUID

/**
 * Pure file-naming rules shared by the receive store, cleanup logic and tests.
 *
 * Display names are never trusted: path separators, control characters and reserved names are
 * stripped so an offered name can never escape the Download/轻舟 directory.
 */
object FileNamePolicy {
    private const val FALLBACK_NAME = "未命名文件"
    private const val MAX_NAME_CHARS = 180

    fun newPartName(): String = Protocol.PART_PREFIX + UUID.randomUUID() + Protocol.PART_SUFFIX

    /** True only for names this app creates for unfinished receive payloads. */
    fun isPartName(name: String): Boolean {
        if (!name.startsWith(Protocol.PART_PREFIX) || !name.endsWith(Protocol.PART_SUFFIX)) return false
        val body = name.substring(Protocol.PART_PREFIX.length, name.length - Protocol.PART_SUFFIX.length)
        if (body.length !in 8..64) return false
        return body.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == '-' }
    }

    fun sanitize(rawName: String): String {
        // Keep only the last path component, for both Unix and Windows separators.
        val lastSegment = rawName.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = buildString(lastSegment.length.coerceAtMost(MAX_NAME_CHARS)) {
            for (ch in lastSegment) {
                when {
                    ch.code < 0x20 || ch.code == 0x7F -> append(' ')
                    ch == ':' || ch == '*' || ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' -> append('_')
                    else -> append(ch)
                }
            }
        }.trim().trimEnd('.', ' ')

        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return FALLBACK_NAME
        if (isPartName(cleaned)) return FALLBACK_NAME
        return limitLength(cleaned, MAX_NAME_CHARS)
    }

    /**
     * Returns [desired] when free, otherwise `stem (1).ext`, `stem (2).ext`, ...
     * [existingNames] should contain names already present in the receive directory; comparison is
     * case-insensitive because Android shared storage and Windows are effectively case-insensitive.
     */
    fun resolveConflict(desired: String, existingNames: Collection<String>): String {
        val name = sanitize(desired)
        val taken = existingNames.mapTo(HashSet()) { it.lowercase() }
        if (name.lowercase() !in taken) return name
        val dot = name.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < name.length - 1
        val stem = if (hasExtension) name.substring(0, dot) else name
        val extension = if (hasExtension) name.substring(dot) else ""
        var index = 1
        while (true) {
            val candidate = "$stem ($index)$extension"
            if (candidate.lowercase() !in taken) return candidate
            index++
        }
    }

    private fun limitLength(name: String, maxChars: Int): String {
        if (name.length <= maxChars) return name
        val dot = name.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < name.length - 1 && name.length - dot <= 16
        val extension = if (hasExtension) name.substring(dot) else ""
        val stemBudget = (maxChars - extension.length).coerceAtLeast(1)
        val stem = if (hasExtension) name.substring(0, dot) else name
        return stem.take(stemBudget).trimEnd('.', ' ') + extension
    }
}
