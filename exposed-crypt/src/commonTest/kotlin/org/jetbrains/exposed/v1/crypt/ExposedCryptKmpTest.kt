package org.jetbrains.exposed.v1.crypt

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.*

private val testEncryptor = Algorithms.CHACHA20_HMAC_SHA256("super-secret-key", "static-salt-1234", iterations = 10_000)
private val testHasher = Pbkdf2Hasher(iterations = 10_000)

class ExposedCryptKmpTest {
    private val encryptor = testEncryptor
    private val hasher = testHasher

    object Secrets : IntIdTable("secrets") {
        val token = encryptedVarchar("token", 256, testEncryptor)
        val payload = encryptedBinary("payload", 256, testEncryptor)
        val password = text("password").hashed(testHasher)
    }

    @Test
    fun testEncryptorAndHasherStandalone() {
        val c1 = encryptor.encrypt("hello-kmp")
        val c2 = encryptor.encrypt("hello-kmp")
        assertNotEquals(c1, c2) // random nonce per encryption
        assertEquals("hello-kmp", encryptor.decrypt(c1))
        assertEquals("hello-kmp", encryptor.decrypt(c2))

        // Tamper detection via HMAC-SHA256
        val tampered = c1.dropLast(2) + if (c1.endsWith("00")) "ff" else "00"
        assertFailsWith<IllegalArgumentException> {
            encryptor.decrypt(tampered)
        }

        val hashed = hasher.hash("hunter2")
        assertTrue(hashed.matches("hunter2"))
        assertFalse(hashed.matches("wrong"))
    }

    @Test
    fun testEncryptedAndHashedColumnsEndToEnd() = runTest {
        if (SqliteDriver(":memory:").fullVersion == "3.45.0" && org.jetbrains.exposed.v1.driver.sqlite.SqliteHostRegistry.bridge == null) {
            return@runTest
        }
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Secrets)
                Secrets.insert {
                    it[token] = "api-key-999"
                    it[payload] = "binary-secret".encodeToByteArray()
                    it[password] = Secrets.password.hash("my-password")
                }
            }
            suspendTransaction(db) {
                val row = Secrets.selectAll().single()
                assertEquals("api-key-999", row[Secrets.token])
                assertEquals("binary-secret", row[Secrets.payload].decodeToString())
                assertTrue(row[Secrets.password].matches("my-password"))
                assertFalse(row[Secrets.password].matches("nope"))
            }
        } finally {
            db.close()
        }
    }
}
