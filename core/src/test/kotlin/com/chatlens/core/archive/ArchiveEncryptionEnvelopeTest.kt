package com.chatlens.core.archive

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class ArchiveEncryptionEnvelopeTest {

    private fun generateAesKey(): SecretKey {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        return generator.generateKey()
    }

    @Test
    fun roundTripsJsonAndJpegPayloads() {
        val key = generateAesKey()

        val jsonPlain = """{"id":"rec_01","summary":"测试归档"}""".toByteArray(Charsets.UTF_8)
        val jsonAad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_01", "record.json")
        val jsonEnc = ArchiveEncryptionEnvelope.encryptBytes(jsonPlain, key, jsonAad)
        assertTrue(ArchiveEncryptionEnvelope.isEncryptedEnvelope(jsonEnc))
        assertEquals(ArchiveEncryptionEnvelope.MAGIC_TEXT, String(jsonEnc, 0, 4, Charsets.US_ASCII))
        val jsonDec = ArchiveEncryptionEnvelope.decryptBytesOrNull(jsonEnc, key, jsonAad)
        assertNotNull(jsonDec)
        assertArrayEquals(jsonPlain, jsonDec)

        val jpegPlain = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte())
        val jpegAad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_01", "frame_01.jpg")
        val jpegEnc = ArchiveEncryptionEnvelope.encryptBytes(jpegPlain, key, jpegAad)
        assertTrue(ArchiveEncryptionEnvelope.isEncryptedEnvelope(jpegEnc))
        assertArrayEquals(jpegPlain, ArchiveEncryptionEnvelope.decryptBytesOrNull(jpegEnc, key, jpegAad))
    }

    @Test
    fun generatesUniqueRandomIvPerEncryption() {
        val key = generateAesKey()
        val plain = "same plaintext content".toByteArray(Charsets.UTF_8)
        val aad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_dup", "record.json")

        val enc1 = ArchiveEncryptionEnvelope.encryptBytes(plain, key, aad)
        val enc2 = ArchiveEncryptionEnvelope.encryptBytes(plain, key, aad)

        val ivLen1 = enc1[4].toInt() and 0xFF
        val ivLen2 = enc2[4].toInt() and 0xFF
        assertTrue(ivLen1 in 12..16)
        assertTrue(ivLen2 in 12..16)
        val iv1 = enc1.copyOfRange(5, 5 + ivLen1)
        val iv2 = enc2.copyOfRange(5, 5 + ivLen2)
        assertFalse(iv1.contentEquals(iv2))
        assertFalse(enc1.contentEquals(enc2))
    }

    @Test
    fun distinguishesEncryptedEnvelopeFromJsonJpegAndShortArrays() {
        val key = generateAesKey()
        val aad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_02", "record.json")
        val enc = ArchiveEncryptionEnvelope.encryptBytes("{}".toByteArray(Charsets.UTF_8), key, aad)

        assertTrue(ArchiveEncryptionEnvelope.isEncryptedEnvelope(enc))
        assertTrue(ArchiveEncryptionEnvelope.isEncryptedEnvelope("CLE1".toByteArray(Charsets.US_ASCII)))
        assertFalse(ArchiveEncryptionEnvelope.isEncryptedEnvelope("""{"id":"1"}""".toByteArray(Charsets.UTF_8)))
        assertFalse(ArchiveEncryptionEnvelope.isEncryptedEnvelope(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertFalse(ArchiveEncryptionEnvelope.isEncryptedEnvelope("CLE".toByteArray(Charsets.US_ASCII)))
        assertFalse(ArchiveEncryptionEnvelope.isEncryptedEnvelope(ByteArray(0)))
    }

    @Test
    fun returnsNullOnAadMismatchOrWrongKey() {
        val key1 = generateAesKey()
        val key2 = generateAesKey()
        val plain = "sensitive".toByteArray(Charsets.UTF_8)
        val aad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_03", "frame_01.jpg")
        val enc = ArchiveEncryptionEnvelope.encryptBytes(plain, key1, aad)

        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(enc, key1, ArchiveEncryptionEnvelope.buildArchiveAad("rec_03", "frame_02.jpg")))
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(enc, key1, ArchiveEncryptionEnvelope.buildArchiveAad("rec_other", "frame_01.jpg")))
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(enc, key2, aad))
    }

    @Test
    fun returnsNullOnCiphertextOrTagTampering() {
        val key = generateAesKey()
        val plain = "payload-for-tamper-test".toByteArray(Charsets.UTF_8)
        val aad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_04", "record.json")
        val enc = ArchiveEncryptionEnvelope.encryptBytes(plain, key, aad)
        val ivLen = enc[4].toInt() and 0xFF

        val tamperedCipher = enc.copyOf()
        tamperedCipher[5 + ivLen] = (tamperedCipher[5 + ivLen].toInt() xor 0x01).toByte()
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(tamperedCipher, key, aad))

        val tamperedTag = enc.copyOf()
        tamperedTag[tamperedTag.lastIndex] = (tamperedTag[tamperedTag.lastIndex].toInt() xor 0x80).toByte()
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(tamperedTag, key, aad))

        val tamperedIv = enc.copyOf()
        tamperedIv[5] = (tamperedIv[5].toInt() xor 0x04).toByte()
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(tamperedIv, key, aad))
    }

    @Test
    fun returnsNullOnTruncatedOrInvalidIvLenEnvelope() {
        val key = generateAesKey()
        val plain = "truncate-test".toByteArray(Charsets.UTF_8)
        val aad = ArchiveEncryptionEnvelope.buildArchiveAad("rec_05", "record.json")
        val enc = ArchiveEncryptionEnvelope.encryptBytes(plain, key, aad)

        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(enc.copyOf(enc.size - 1), key, aad))
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull("CLE1".toByteArray(Charsets.US_ASCII), key, aad))
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(ByteArray(4 + 1 + 12 + 15).also { "CLE1".toByteArray(Charsets.US_ASCII).copyInto(it); it[4] = 12 }, key, aad))

        val tooShortIv = enc.copyOf()
        tooShortIv[4] = 11
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(tooShortIv, key, aad))

        val tooLongIv = enc.copyOf()
        tooLongIv[4] = 17
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(tooLongIv, key, aad))

        val validIvLenButShortTotal = ByteArray(4 + 1 + 16 + 15)
        "CLE1".toByteArray(Charsets.US_ASCII).copyInto(validIvLenButShortTotal)
        validIvLenButShortTotal[4] = 16
        assertNull(ArchiveEncryptionEnvelope.decryptBytesOrNull(validIvLenButShortTotal, key, aad))
    }
}
