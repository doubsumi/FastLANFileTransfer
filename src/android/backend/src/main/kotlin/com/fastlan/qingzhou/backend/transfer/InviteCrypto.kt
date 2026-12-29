package com.fastlan.qingzhou.backend.transfer

import com.fastlan.qingzhou.backend.model.ContentStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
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
        val encrypted = CipherInputStream(inner.input, cipher)
        return object : ContentStream {
            override val input: InputStream = encrypted
            override val lengthBytes: Long? = inner.lengthBytes
            override fun close() {
                // CipherInputStream.close() closes the underlying stream as well.
                runCatching { encrypted.close() }
            }
        }
    }

    private const val HEX = "0123456789abcdef"
}
