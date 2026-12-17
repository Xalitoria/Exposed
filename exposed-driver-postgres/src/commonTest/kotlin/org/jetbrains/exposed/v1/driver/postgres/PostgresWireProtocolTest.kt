package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.*
import kotlin.uuid.Uuid

class PostgresWireProtocolTest {

    @Test
    fun testPgConfigUrlParsing() {
        val cfg = PgConfig.fromUrl("postgresql://alice:s3cr3t@db.example.com:5433/mydb?sslmode=disable&search_path=app")
        assertEquals("db.example.com", cfg.host)
        assertEquals(5433, cfg.port)
        assertEquals("mydb", cfg.database)
        assertEquals("alice", cfg.user)
        assertEquals("s3cr3t", cfg.password)
        assertEquals(PgSslMode.DISABLE, cfg.sslMode)
        assertFalse("sslmode" in cfg.extraParams)
        assertEquals("app", cfg.extraParams["search_path"])
        assertFalse(cfg.toString().contains("s3cr3t"))
    }

    @Test
    fun testCryptoVectors() {
        // RFC 1321 MD5("abc") = 900150983cd24fb0d6963f7d28e17f72
        assertEquals("900150983cd24fb0d6963f7d28e17f72", PgCrypto.md5Hex("abc".encodeToByteArray()))
        // FIPS 180-4 SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            PgCrypto.toHex(PgCrypto.sha256("abc".encodeToByteArray()))
        )
        // PostgreSQL MD5 password format
        val md5Resp = PgCrypto.pgMd5Password("postgres", "secret", byteArrayOf(0x01, 0x02, 0x03, 0x04))
        assertTrue(md5Resp.startsWith("md5") && md5Resp.length == 35)
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testScramSha256Handshake() {
        val client = ScramSha256Client("user", "pencil", nonceOverride = "rOprNGfwEbeRWgbNEkqO")
        val clientFirst = client.clientFirstMessage()
        assertEquals("n,,n=user,r=rOprNGfwEbeRWgbNEkqO", clientFirst)

        val salt = Base64.decode("W22ZaJ0SNY7soEsUEjb6gQ==")
        val iterations = 4096
        val serverNonce = "rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF\$k0"
        val serverFirst = "r=$serverNonce,s=${Base64.encode(salt)},i=$iterations"

        val clientFinal = client.processServerFirstAndBuildClientFinal(serverFirst)
        assertTrue(clientFinal.contains("c=biws,r=$serverNonce,p="))

        // Compute server signature independently and verify
        val salted = PgCrypto.pbkdf2HmacSha256("pencil".encodeToByteArray(), salt, iterations)
        val serverKey = PgCrypto.hmacSha256(salted, "Server Key".encodeToByteArray())
        val authMsg = "n=user,r=rOprNGfwEbeRWgbNEkqO,$serverFirst,c=biws,r=$serverNonce"
        val serverSig = PgCrypto.hmacSha256(serverKey, authMsg.encodeToByteArray())
        client.verifyServerFinal("v=${Base64.encode(serverSig)}")
    }

    @Test
    fun testQuestionMarkPlaceholderRewriting() {
        assertEquals(
            "SELECT * FROM users WHERE name = $1 AND age > $2",
            rewriteQuestionMarksToDollarParams("SELECT * FROM users WHERE name = ? AND age > ?")
        )
        assertEquals(
            "SELECT 'what?' AS q, \"col?\" FROM t WHERE a = $1 AND b = \$tag\$hello?world\$tag\$ -- ?\n AND c = $2 /* ? */ AND d ? $3",
            rewriteQuestionMarksToDollarParams(
                "SELECT 'what?' AS q, \"col?\" FROM t WHERE a = ? AND b = \$tag\$hello?world\$tag\$ -- ?\n AND c = ? /* ? */ AND d ?? ?"
            )
        )
    }

    object PgUsers : IntIdTable("pg_users") {
        val name = varchar("name", 64)
        val uid = uuid("uid")
        val balance = decimal("balance", 10, 2)
        val active = bool("active")
        val raw = binary("raw")
    }

    @Test
    fun testFullWireProtocolEndToEndWithMockPgServer() = runTest {
        val sampleUuid = Uuid.parse("550e8400-e29b-41d4-a716-446655440000")
        val sampleBytes = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        val receivedQueries = mutableListOf<String>()

        val mockServerFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport {
                return MockPgServerTransport(sampleUuid, sampleBytes, receivedQueries)
            }
        }

        val driver = PostgresDriver(
            config = PgConfig(
                host = "127.0.0.1",
                port = 5432,
                database = "testdb",
                user = "alice",
                password = "pw",
                allowMd5Auth = true
            ),
            transportFactory = mockServerFactory
        )
        val db = KmpDatabase.connect(driver)

        try {
            suspendTransaction(db) {
                val rows = PgUsers.selectAll()
                    .where { PgUsers.active eq true }
                    .toList()
                assertEquals(1, rows.size)
                val row = rows.single()
                assertEquals(7, row[PgUsers.id].value)
                assertEquals("Alice", row[PgUsers.name])
                assertEquals(sampleUuid, row[PgUsers.uid])
                assertEquals(BigDecimal("99.95"), row[PgUsers.balance])
                assertTrue(row[PgUsers.active])
                assertContentEquals(sampleBytes, row[PgUsers.raw])
            }
            assertEquals(Version.from("16.4"), db.version)
            assertTrue(receivedQueries.any { it.contains("$1") && it.contains("pg_users") })

            // Verify PostgreSQL ErrorResponse propagation with SQLSTATE
            val ex = assertFailsWith<ExposedSQLException> {
                suspendTransaction(db) {
                    exec("TRIGGER_UNIQUE_ERROR")
                }
            }
            assertEquals("23505", ex.sqlState)
        } finally {
            db.close()
        }
    }

    /**
     * Minimal in-memory PostgreSQL v3.0 wire protocol server implementing MD5 auth,
     * Simple Query, Extended Query, RowDescription/DataRow encoding, and ErrorResponse.
     */
    private class MockPgServerTransport(
        private val sampleUuid: Uuid,
        private val sampleBytes: ByteArray,
        private val receivedQueries: MutableList<String>
    ) : PgTransport {
        private val incoming = Buffer()
        private val outgoing = Buffer()
        private var startupDone = false
        private val salt = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        private var lastParsedSql = ""

        override suspend fun write(bytes: ByteArray) {
            incoming.write(bytes)
        }

        override suspend fun flush() {
            processIncoming()
        }

        override suspend fun readExact(count: Int): ByteArray {
            if (outgoing.size < count) {
                processIncoming()
            }
            return outgoing.readByteArray(count)
        }

        override suspend fun close() {}

        private fun processIncoming() {
            while (incoming.size > 0) {
                if (!startupDone) {
                    val len = incoming.readInt()
                    incoming.readByteArray(len - 4) // consume StartupMessage payload
                    startupDone = true
                    // Challenge with MD5 authentication
                    writeFrame('R') {
                        writeInt(5)
                        write(salt)
                    }
                    return
                }
                val msgType = incoming.readByte().toInt().toChar()
                val len = incoming.readInt()
                val payload = if (len > 4) incoming.readByteArray(len - 4) else ByteArray(0)
                when (msgType) {
                    'p' -> {
                        val expected = PgCrypto.pgMd5Password("alice", "pw", salt)
                        val got = payload.decodeToString(0, payload.size - 1)
                        check(got == expected) { "MD5 mismatch: got=$got expected=$expected" }
                        writeFrame('R') { writeInt(0) } // AuthOk
                        writeFrame('S') {
                            writeCString("server_version")
                            writeCString("16.4")
                        }
                        writeFrame('K') {
                            writeInt(1234)
                            writeInt(5678)
                        }
                        writeFrame('Z') { writeByte('I'.code.toByte()) }
                    }
                    'Q' -> {
                        val sql = payload.decodeToString(0, payload.size - 1)
                        receivedQueries.add(sql)
                        if (sql == "TRIGGER_UNIQUE_ERROR") {
                            writeFrame('E') {
                                writeByte('S'.code.toByte()); writeCString("ERROR")
                                writeByte('C'.code.toByte()); writeCString("23505")
                                writeByte('M'.code.toByte()); writeCString("duplicate key value violates unique constraint")
                                writeByte(0)
                            }
                            writeFrame('Z') { writeByte('E'.code.toByte()) }
                        } else {
                            val tag = sql.trim().substringBefore(' ').uppercase()
                            writeFrame('C') { writeCString(tag) }
                            val status = when (tag) {
                                "BEGIN" -> 'T'
                                "COMMIT", "ROLLBACK" -> 'I'
                                else -> 'T'
                            }
                            writeFrame('Z') { writeByte(status.code.toByte()) }
                        }
                    }
                    'P' -> {
                        val nul1 = payload.indexOf(0.toByte())
                        val nul2 = payload.indexOfFrom(0.toByte(), nul1 + 1)
                        lastParsedSql = payload.decodeToString(nul1 + 1, nul2)
                        receivedQueries.add(lastParsedSql)
                        writeFrame('1') {} // ParseComplete
                    }
                    'B' -> writeFrame('2') {} // BindComplete
                    'D' -> {
                        // RowDescription for PgUsers (id, name, uid, balance, active, raw)
                        writeFrame('T') {
                            writeShort(6)
                            writeField("id", PgTypeCodec.OID_INT4)
                            writeField("name", PgTypeCodec.OID_VARCHAR)
                            writeField("uid", PgTypeCodec.OID_UUID)
                            writeField("balance", PgTypeCodec.OID_NUMERIC)
                            writeField("active", PgTypeCodec.OID_BOOL)
                            writeField("raw", PgTypeCodec.OID_BYTEA)
                        }
                    }
                    'E' -> {
                        writeFrame('D') {
                            writeShort(6)
                            writeCol("7")
                            writeCol("Alice")
                            writeCol(sampleUuid.toString())
                            writeCol("99.95")
                            writeCol("t")
                            writeCol("\\x" + PgCrypto.toHex(sampleBytes))
                        }
                        writeFrame('C') { writeCString("SELECT 1") }
                    }
                    'S' -> writeFrame('Z') { writeByte('T'.code.toByte()) }
                    'X' -> return
                }
            }
        }

        private fun ByteArray.indexOfFrom(target: Byte, start: Int): Int {
            for (i in start until size) {
                if (this[i] == target) return i
            }
            return size
        }

        private inline fun writeFrame(type: Char, body: Buffer.() -> Unit) {
            val b = Buffer().apply(body)
            val bytes = b.readByteArray()
            outgoing.writeByte(type.code.toByte())
            outgoing.writeInt(bytes.size + 4)
            outgoing.write(bytes)
        }

        private fun Buffer.writeCString(s: String) {
            writeString(s)
            writeByte(0)
        }

        private fun Buffer.writeField(name: String, oid: Int) {
            writeCString(name)
            writeInt(0) // tableOid
            writeShort(0) // attrNum
            writeInt(oid)
            writeShort(-1)
            writeInt(-1)
            writeShort(0) // text format
        }

        private fun Buffer.writeCol(value: String?) {
            if (value == null) {
                writeInt(-1)
            } else {
                val b = value.encodeToByteArray()
                writeInt(b.size)
                write(b)
            }
        }
    }
}
