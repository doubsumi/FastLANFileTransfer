package com.fastlan.qingzhou.backend.transfer

import com.fastlan.qingzhou.backend.model.ContentStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Simple stream encryption for files delivered through a receive invitation.
 *
 * The 32-byte invitation token (64 lowercase hex characters) travels in the offer request and is
 * echoed by the invited device in the `X-Qingzhou-Invite` header. The AES-256-CTR key and IV are
 * derived deterministically from the build-time derivation prefix (root InviteKey file), the
 * token and the canonical (lowercase) fileId, so ciphertext length equals plaintext length and
 * the transfer can stay fully streaming. This protects non-public payloads from other devices on
 * the LAN; it does not authenticate the sender.
 */
object InviteCrypto {
    const val TOKEN_HEX_LENGTH = 64

    private val random = SecureRandom()

    fun newToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val out = StringBuilder(TOKEN_HEX_LENGTH)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    fun isValidToken(token: String?): Boolean =
        token != null && token.length == TOKEN_HEX_LENGTH &&
            token.all { it in '0'..'9' || it in 'a'..'f' }

    fun cipherFor(token: String, fileId: String, mode: Int): Cipher {
        val canonical = fileId.lowercase()
        val prefix = BuildInviteKey.DERIVATION_PREFIX
        val key = MessageDigest.getInstance("SHA-256")
            .digest("$prefix|$token|$canonical|key".toByteArray(Charsets.UTF_8))
        val iv = MessageDigest.getInstance("SHA-256")
            .digest("$prefix|$token|$canonical|iv".toByteArray(Charsets.UTF_8))
            .copyOf(16)
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
    }

    /** Wraps [inner] so reads yield AES-CTR ciphertext of identical length. */
    fun encryptingStream(inner: ContentStream, token: String, fileId: String): ContentStream {
        val cipher = cipherFor(token, fileId, Cipher.ENCRYPT_MODE)
        val source = inner.input
        // Avoid CipherInputStream: it reads its source through a small internal buffer, which
        // caps throughput for large files. Read directly into the caller's batch buffer and
        // transform with AES-CTR in one pass instead.
        val encrypted = object : InputStream() {
            private var scratch: ByteArray? = null

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val buffer = scratch?.takeIf { it.size >= len } ?: ByteArray(len).also { scratch = it }
                val read = source.read(buffer, 0, len)
                if (read < 0) return -1
                if (read == 0) return 0
                val produced = cipher.update(buffer, 0, read, b, off)
                if (produced != read) {
                    throw java.io.IOException("AES-CTR produced $produced of $read bytes")
                }
                return produced
            }

            override fun close() {
                runCatching { source.close() }
            }
        }
        return object : ContentStream {
            override val input: InputStream = encrypted
            override val lengthBytes: Long? = inner.lengthBytes
            override fun close() {
                runCatching { encrypted.close() }
            }
        }
    }

    private const val HEX = "0123456789abcdef"
}
