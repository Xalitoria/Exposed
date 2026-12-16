package org.jetbrains.exposed.v1.crypt

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.*

@OptIn(ExperimentalEncodingApi::class)
class AuditRemediationPass2CryptTest {

    private fun naiveHmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val k = if (key.size > 64) KmpCrypto.sha256(key) else key
        val iPad = ByteArray(64) { i -> ((if (i < k.size) k[i].toInt() else 0) xor 0x36).toByte() }
        val oPad = ByteArray(64) { i -> ((if (i < k.size) k[i].toInt() else 0) xor 0x5c).toByte() }
        val inner = KmpCrypto.sha256(iPad + data)
        return KmpCrypto.sha256(oPad + inner)
    }

    private fun naivePbkdf2(pw: ByteArray, salt: ByteArray, iterations: Int, keyLen: Int): ByteArray {
        val blocks = (keyLen + 31) / 32
        val out = ByteArray(blocks * 32)
        for (b in 1..blocks) {
            val sb = salt + byteArrayOf(
                ((b ushr 24) and 0xFF).toByte(),
                ((b ushr 16) and 0xFF).toByte(),
                ((b ushr 8) and 0xFF).toByte(),
                (b and 0xFF).toByte()
            )
            var u = naiveHmacSha256(pw, sb)
            val acc = u.copyOf()
            for (i in 1 until iterations) {
                u = naiveHmacSha256(pw, u)
                for (j in 0 until 32) acc[j] = (acc[j].toInt() xor u[j].toInt()).toByte()
            }
            acc.copyInto(out, (b - 1) * 32)
        }
        return out.copyOf(keyLen)
    }

    @Test
    fun testSha256HmacAndPbkdf2MatchReference() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            KmpCrypto.toHex(KmpCrypto.sha256(ByteArray(0)))
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            KmpCrypto.toHex(KmpCrypto.sha256("abc".encodeToByteArray()))
        )

        for (keyLen in intArrayOf(0, 16, 64, 65, 131)) {
            val key = ByteArray(keyLen) { (it * 31 + 7).toByte() }
            for (msgLen in intArrayOf(0, 32, 55, 56, 63, 64, 128)) {
                val msg = ByteArray(msgLen) { (it * 17 + 3).toByte() }
                assertContentEquals(naiveHmacSha256(key, msg), KmpCrypto.hmacSha256(key, msg))
            }
        }

        for (pwLen in intArrayOf(0, 8, 64, 100)) {
            val pw = ByteArray(pwLen) { (it + 1).toByte() }
            for (saltLen in intArrayOf(0, 8, 52, 60, 70)) {
                val salt = ByteArray(saltLen) { (it + 100).toByte() }
                for (iter in intArrayOf(1, 2, 5)) {
                    for (dkLen in intArrayOf(16, 20, 32, 40, 64)) {
                        assertContentEquals(
                            naivePbkdf2(pw, salt, iter, dkLen),
                            KmpCrypto.pbkdf2HmacSha256(pw, salt, iter, dkLen),
                            "Mismatch for pwLen=$pwLen saltLen=$saltLen iter=$iter dkLen=$dkLen"
                        )
                    }
                }
            }
        }
    }

    @Test
    fun testColumnTypeCloneEqualityAndLengthValidation() {
        val enc = Algorithms.AES_256_PBE_GCM("pass-1234", "salt-1234", iterations = 10_000)
        val vc = EncryptedVarCharColumnType(enc, enc.maxColLength(16))
        assertEquals(vc, vc.clone())
        assertEquals(vc.hashCode(), vc.clone().hashCode())
        vc.nullable = true
        assertEquals(vc, vc.clone())

        val bin = EncryptedBinaryColumnType(enc, enc.maxByteLength(16))
        assertEquals(bin, bin.clone())
        assertEquals(bin.hashCode(), bin.clone().hashCode())

        val hasher = Pbkdf2Hasher(iterations = 10_000)
        val otherHasher = Pbkdf2Hasher(iterations = 10_000)
        assertEquals(HashingTransformer(hasher), HashingTransformer(hasher))
        assertEquals(HashingTransformer(hasher).hashCode(), HashingTransformer(hasher).hashCode())
        assertNotEquals(HashingTransformer(hasher), HashingTransformer(otherHasher))
        assertEquals(NullableHashingTransformer(hasher), NullableHashingTransformer(hasher))
        assertNotEquals(NullableHashingTransformer(hasher), NullableHashingTransformer(otherHasher))

        // Column constructors reject lengths smaller than encryption overhead
        assertFailsWith<IllegalArgumentException> { EncryptedVarCharColumnType(enc, enc.maxColLength(0) - 1) }
        assertFailsWith<IllegalArgumentException> { EncryptedBinaryColumnType(enc, enc.maxByteLength(0) - 1) }

        // maxColLength / maxByteLength reject negative and Int overflow
        assertFailsWith<IllegalArgumentException> { enc.maxColLength(-1) }
        assertFailsWith<IllegalArgumentException> { enc.maxByteLength(-1) }
        assertFailsWith<IllegalArgumentException> { enc.maxColLength(Int.MAX_VALUE) }
        assertFailsWith<IllegalArgumentException> { enc.maxByteLength(Int.MAX_VALUE) }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testParameterMarkerAndValidationSkipEncrypt() {
        var encryptCalls = 0
        var encryptBytesCalls = 0
        val counting = Encryptor(
            encryptFn = { encryptCalls++; "E:$it" },
            decryptFn = { it.removePrefix("E:") },
            maxColLengthFn = { 2 + it },
            encryptBytesFn = { encryptBytesCalls++; it },
            decryptBytesFn = { it },
            maxByteLengthFn = { 4 + it }
        )

        withDialect(SQLiteDialect()) {
            val vc = EncryptedVarCharColumnType(counting, 10) // fits up to 8 UTF-8 bytes
            assertEquals("?", vc.parameterMarker("secret"))
            vc.validateValueBeforeUpdate("12345678")
            vc.validateValueBeforeUpdate(null)
            // Multi-byte UTF-8: 3 * 3 bytes = 9 > 8
            assertFailsWith<IllegalArgumentException> { vc.validateValueBeforeUpdate("€€€") }
            assertEquals(0, encryptCalls)

            val bin = EncryptedBinaryColumnType(counting, 10) // fits up to 6 bytes
            assertEquals("?", bin.parameterMarker(byteArrayOf(1, 2, 3)))
            bin.validateValueBeforeUpdate(ByteArray(6))
            bin.validateValueBeforeUpdate(null)
            assertFailsWith<IllegalArgumentException> { bin.validateValueBeforeUpdate(ByteArray(7)) }
            assertEquals(0, encryptBytesCalls)
        }
    }

    @Test
    fun testPbkdf2HasherDefaultsAndUpperBounds() {
        assertEquals(600_000, Pbkdf2Hasher.DEFAULT_ITERATIONS)
        assertEquals(128, Pbkdf2Hasher.MAX_SALT_BYTES)
        assertEquals(64, Pbkdf2Hasher.MAX_HASH_BYTES)

        assertFailsWith<IllegalArgumentException> { Pbkdf2Hasher(iterations = 10_000, saltBytes = 129) }
        assertFailsWith<IllegalArgumentException> { Pbkdf2Hasher(iterations = 10_000, hashBytes = 65) }

        val hasher = Pbkdf2Hasher(iterations = 10_000)
        val okSalt = Base64.encode(ByteArray(16))
        val okHash = Base64.encode(ByteArray(32))
        val hugeSalt = Base64.encode(ByteArray(129))
        val hugeHash = Base64.encode(ByteArray(65))
        val dosHash = Base64.encode(ByteArray(32_768))

        // Must reject immediately without running 2,000,000 * 1024 iterations
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$2000000\$$okSalt\$$dosHash"))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$$okSalt\$$hugeHash"))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$$hugeSalt\$$okHash"))

        // Unicode / surrogate pair round-trip
        val hashed = hasher.hash("päss🔑")
        assertTrue(hashed.matches("päss🔑"))
        assertFalse(hashed.matches("pass"))
    }

    @Test
    fun testNormalizedDecryptionErrorsAndInputChecks() {
        val expectedMsg = "Decryption failed: invalid or tampered ciphertext"
        val gcm = Algorithms.AES_256_PBE_GCM("secret-pw", "secret-salt", iterations = 10_000)
        val chacha = Algorithms.CHACHA20_HMAC_SHA256("secret-pw", "secret-salt", iterations = 10_000)

        for (enc in listOf(gcm, chacha)) {
            val valid = enc.encrypt("hello")
            val wrongVersion = (if (valid.startsWith("02")) "01" else "02") + valid.drop(2)
            val tampered = valid.dropLast(2) + if (valid.endsWith("00")) "ff" else "00"
            for (bad in listOf("", "0", "zzzz", "0200", wrongVersion, tampered)) {
                val ex = assertFailsWith<IllegalArgumentException>("Expected failure for '$bad'") {
                    enc.decrypt(bad)
                }
                assertEquals(expectedMsg, ex.message)
            }
        }

        assertFailsWith<IllegalArgumentException> { Algorithms.AES_256_PBE_GCM("", "salt", iterations = 10_000) }
        assertFailsWith<IllegalArgumentException> { Algorithms.AES_256_PBE_GCM("pw", "", iterations = 10_000) }
        assertFailsWith<IllegalArgumentException> { Algorithms.AES_256_PBE_GCM("pw", "salt", iterations = 9_999) }
        assertFailsWith<IllegalArgumentException> { Algorithms.CHACHA20_HMAC_SHA256("", "salt", iterations = 10_000) }
        assertFailsWith<IllegalArgumentException> { Algorithms.CHACHA20_HMAC_SHA256("pw", "", iterations = 10_000) }
        assertFailsWith<IllegalArgumentException> { Algorithms.CHACHA20_HMAC_SHA256("pw", "salt", iterations = 100) }

        // CharSequence (StringBuilder) matches String encoding, including surrogate pairs
        val pwSb = StringBuilder("päss🔑")
        val saltSb = StringBuilder("sält-€")
        val fromSb = Algorithms.AES_256_PBE_GCM(pwSb, saltSb, iterations = 10_000)
        val fromStr = Algorithms.AES_256_PBE_GCM("päss🔑", "sält-€", iterations = 10_000)
        assertEquals("payload", fromStr.decrypt(fromSb.encrypt("payload")))
    }

    @Test
    fun testUnusedTableDeclarationCompilesWithDefaultHasherColumn() {
        val tbl = object : Table("tmp_hash_check") {
            val col = varchar("pw", 128).hashed(Pbkdf2Hasher(iterations = 10_000))
        }
        assertNotNull(tbl.col)
    }
}
