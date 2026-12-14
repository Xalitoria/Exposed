package org.jetbrains.exposed.v1.crypt

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.*

class AuditRemediationCryptTest {

    @Test
    fun testNistSp80038dAes256GcmVectors() {
        // Test Case 13: empty PT, empty AAD
        val k13 = KmpCrypto.fromHex("0000000000000000000000000000000000000000000000000000000000000000")
        val iv13 = KmpCrypto.fromHex("000000000000000000000000")
        val out13 = KmpCrypto.aes256GcmEncrypt(k13, iv13, ByteArray(0), ByteArray(0))
        assertEquals("530f8afbc74536b9a963b4f1c4cb738b", KmpCrypto.toHex(out13))
        assertContentEquals(ByteArray(0), KmpCrypto.aes256GcmDecrypt(k13, iv13, out13, ByteArray(0)))

        // Test Case 14: 16-byte all-zero PT, empty AAD
        val p14 = KmpCrypto.fromHex("00000000000000000000000000000000")
        val out14 = KmpCrypto.aes256GcmEncrypt(k13, iv13, p14, ByteArray(0))
        assertEquals(
            "cea7403d4d606b6e074ec5d3baf39d18d0d1c8a799996bf0265b98b5d48ab919",
            KmpCrypto.toHex(out14)
        )
        assertContentEquals(p14, KmpCrypto.aes256GcmDecrypt(k13, iv13, out14, ByteArray(0)))

        // Test Case 15: 64-byte PT, empty AAD
        val k15 = KmpCrypto.fromHex("feffe9928665731c6d6a8f9467308308feffe9928665731c6d6a8f9467308308")
        val iv15 = KmpCrypto.fromHex("cafebabefacedbaddecaf888")
        val p15 = KmpCrypto.fromHex(
            "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a72" +
                "1c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b391aafd255"
        )
        val out15 = KmpCrypto.aes256GcmEncrypt(k15, iv15, p15, ByteArray(0))
        assertEquals(
            "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa" +
                "8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662898015ad" +
                "b094dac5d93471bdec1a502270e3cc6c",
            KmpCrypto.toHex(out15)
        )
        assertContentEquals(p15, KmpCrypto.aes256GcmDecrypt(k15, iv15, out15, ByteArray(0)))

        // Test Case 16: 60-byte PT, 20-byte AAD
        val p16 = KmpCrypto.fromHex(
            "d9313225f88406e5a55909c5aff5269a86a7a9531534f7da2e4c303d8a318a72" +
                "1c3c0c95956809532fcf0e2449a6b525b16aedf5aa0de657ba637b39"
        )
        val aad16 = KmpCrypto.fromHex("feedfacedeadbeeffeedfacedeadbeefabaddad2")
        val out16 = KmpCrypto.aes256GcmEncrypt(k15, iv15, p16, aad16)
        assertEquals(
            "522dc1f099567d07f47f37a32a84427d643a8cdcbfe5c0c97598a2bd2555d1aa" +
                "8cb08e48590dbb3da7b08b1056828838c5f61e6393ba7a0abcc9f662" +
                "76fc6ece0f4e1768cddf8853bb2d551b",
            KmpCrypto.toHex(out16)
        )
        assertContentEquals(p16, KmpCrypto.aes256GcmDecrypt(k15, iv15, out16, aad16))

        // Tampered AAD or tag must fail authentication
        val badAad = aad16.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFailsWith<IllegalArgumentException> {
            KmpCrypto.aes256GcmDecrypt(k15, iv15, out16, badAad)
        }
    }

    @Test
    fun testPbkdf2HasherRejectsBypassAndInvalidBounds() {
        val hasher = Pbkdf2Hasher(iterations = 10_000)

        // C8: Empty digest auth bypass must return false
        assertFalse(hasher.matches("anything", "pbkdf2_sha256\$10000\$AAAAAAAAAAAAAAAAAAAAAA==\$"))
        // Low / zero / negative / excessive iterations must return false
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$1\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$0\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$99999999\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        // Too-short salt or digest must return false
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$AAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$AAAAAAAAAAAAAAAAAAAAAA==\$AAAA"))

        // Constructor bounds validation
        assertFailsWith<IllegalArgumentException> { Pbkdf2Hasher(iterations = 100) }
        assertFailsWith<IllegalArgumentException> { Pbkdf2Hasher(saltBytes = 4) }
        assertFailsWith<IllegalArgumentException> { Pbkdf2Hasher(hashBytes = 8) }
    }

    @Test
    fun testAes256GcmRawBinaryRoundTripWithInvalidUtf8Bytes() = runTest {
        val gcmEncryptor = Algorithms.AES_256_PBE_GCM("master-pass", "salt-value", iterations = 10_000)

        // Text + tamper check
        val c1 = gcmEncryptor.encrypt("classified")
        val c2 = gcmEncryptor.encrypt("classified")
        assertNotEquals(c1, c2)
        assertTrue(c1.startsWith("02")) // AES-256-GCM version byte
        assertEquals("classified", gcmEncryptor.decrypt(c1))
        val tampered = c1.dropLast(2) + if (c1.endsWith("00")) "ff" else "00"
        assertFailsWith<IllegalArgumentException> { gcmEncryptor.decrypt(tampered) }

        // H30: Arbitrary non-UTF-8 raw binary bytes must round-trip losslessly!
        val rawBinary = byteArrayOf(
            0x00, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte(),
            0xC0.toByte(), 0xAF.toByte(), 0xED.toByte(), 0xA0.toByte(), 0x80.toByte(), 0x7F
        )

        val tbl = object : IntIdTable("aes_binary_vault") {
            val payload = encryptedBinary("payload", gcmEncryptor.maxByteLength(64), gcmEncryptor)
        }

        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(tbl)
                tbl.insert { it[payload] = rawBinary }
            }
            suspendTransaction(db) {
                val readBack = tbl.selectAll().single()[tbl.payload]
                assertContentEquals(rawBinary, readBack)
            }
        } finally {
            db.close()
        }
    }
}
