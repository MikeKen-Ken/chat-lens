package com.chatlens.core.archive

import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Binary AES-GCM envelope for archived JSON payloads and JPEG frames.
 * Format: [4B MAGIC = "CLE1"][1B ivLen (12..16)][ivLen B IV][ciphertext + 16B GCM tag].
 */
object ArchiveEncryptionEnvelope {
    const val MAGIC_TEXT = "CLE1"

    private val MAGIC = byteArrayOf(
        'C'.code.toByte(),
        'L'.code.toByte(),
        'E'.code.toByte(),
        '1'.code.toByte(),
    )

    private const val HEADER_SIZE = 5
    private const val MIN_IV_LEN = 12
    private const val MAX_IV_LEN = 16
    private const val GCM_TAG_LEN_BYTES = 16
    private const val GCM_TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun isEncryptedEnvelope(raw: ByteArray): Boolean {
        if (raw.size < MAGIC.size) return false
        for (i in MAGIC.indices) {
            if (raw[i] != MAGIC[i]) return false
        }
        return true
    }

    fun buildArchiveAad(recordId: String, fileName: String): ByteArray =
        "archive:$recordId:$fileName".toByteArray(Charsets.UTF_8)

    fun encryptBytes(plain: ByteArray, key: SecretKey, aad: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Always let the JCE / Android Keystore provider generate a fresh random IV.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv != null && iv.size in MIN_IV_LEN..MAX_IV_LEN) {
            "Unexpected GCM IV length: ${iv?.size}"
        }
        val cipherTextAndTag = cipher.doFinal(plain)
        val out = ByteArray(HEADER_SIZE + iv.size + cipherTextAndTag.size)
        MAGIC.copyInto(out, destinationOffset = 0)
        out[MAGIC.size] = iv.size.toByte()
        iv.copyInto(out, destinationOffset = HEADER_SIZE)
        cipherTextAndTag.copyInto(out, destinationOffset = HEADER_SIZE + iv.size)
        return out
    }

    fun decryptBytesOrNull(raw: ByteArray, key: SecretKey, aad: ByteArray): ByteArray? {
        if (!isEncryptedEnvelope(raw)) return null
        if (raw.size < HEADER_SIZE + MIN_IV_LEN + GCM_TAG_LEN_BYTES) return null
        val ivLen = raw[MAGIC.size].toInt() and 0xFF
        if (ivLen !in MIN_IV_LEN..MAX_IV_LEN) return null
        val cipherOffset = HEADER_SIZE + ivLen
        if (raw.size < cipherOffset + GCM_TAG_LEN_BYTES) return null
        return runCatching {
            val iv = raw.copyOfRange(HEADER_SIZE, cipherOffset)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aad)
            cipher.doFinal(raw, cipherOffset, raw.size - cipherOffset)
        }.getOrNull()
    }
}
