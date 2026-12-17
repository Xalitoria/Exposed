package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.test.*

class AuditRemediationPostgresTest {

    @Test
    fun testPgConfigUrlHardeningIpv6PercentDecodeAndRedaction() {
        val cfg = PgConfig.fromUrl(
            "postgresql://al%69ce:p%40ss%3Aw%2Frd@[::1]:5433/my%20db?sslmode=verify-full&connect_timeout=5&socket_timeout=15&application_name=minekmp&search_path=world"
        )
        assertEquals("alice", cfg.user)
        assertEquals("p@ss:w/rd", cfg.password)
        assertEquals("::1", cfg.host)
        assertEquals(5433, cfg.port)
        assertEquals("my db", cfg.database)
        assertEquals(PgSslMode.VERIFY_FULL, cfg.sslMode)
        assertEquals(5_000L, cfg.connectTimeoutMs)
        assertEquals(15_000L, cfg.socketTimeoutMs)
        assertEquals("minekmp", cfg.applicationName)
        assertEquals("world", cfg.extraParams["search_path"])
        assertFalse("sslmode" in cfg.extraParams)
        assertFalse("connect_timeout" in cfg.extraParams)
        assertEquals("postgresql://[::1]:5433/my%20db", cfg.url)
        assertFalse(cfg.toString().contains("p@ss:w/rd"))
        assertTrue(cfg.toString().contains("password=***"))

        assertFailsWith<IllegalArgumentException> { PgConfig.fromUrl("postgresql://host:/db") }
        assertFailsWith<IllegalArgumentException> { PgConfig(port = 70000) }
        assertFailsWith<IllegalArgumentException> { PgConfig(user = "bad\u0000user") }
    }

    @Test
    fun testWireFrameLengthValidationBlocksIntMinOverflowAndOversizedFrames() = runTest {
        fun singleFrameTransport(type: Byte, length: Int): PgTransport = object : PgTransport {
            private val buf = Buffer().apply {
                writeByte(type)
                writeInt(length)
            }
            override suspend fun write(bytes: ByteArray) = Unit
            override suspend fun flush() = Unit
            override suspend fun readExact(count: Int): ByteArray = buf.readByteArray(count)
            override suspend fun close() = Unit
        }

        // C12: Int.MIN_VALUE previously overflowed length - 4 to +2 GiB
        assertFailsWith<PgProtocolException> {
            PgWireCodec.readBackendMessage(singleFrameTransport('S'.code.toByte(), Int.MIN_VALUE))
        }
        assertFailsWith<PgProtocolException> {
            PgWireCodec.readBackendMessage(singleFrameTransport('S'.code.toByte(), 3))
        }
        assertFailsWith<PgProtocolException> {
            PgWireCodec.readBackendMessage(singleFrameTransport('S'.code.toByte(), PgWireCodec.MAX_MESSAGE_LENGTH + 1))
        }

        // H26: NUL-byte smuggling rejected in C-strings
        assertFailsWith<IllegalArgumentException> {
            PgWireCodec.encodeSimpleQuery("SELECT 1\u0000DROP TABLE users")
        }
    }

    @Test
    fun testPlaceholderRewriterEdgeCases() {
        // E'...' escape string, nested block comments, CR-only line comments, $ in identifier, $1, JSONB ?| / ?&
        assertEquals(
            "SELECT E'it\\'s ?' FROM t WHERE a = $1",
            rewriteQuestionMarksToDollarParams("SELECT E'it\\'s ?' FROM t WHERE a = ?")
        )
        assertEquals(
            "SELECT /* outer /* inner ? */ still comment ? */ $1",
            rewriteQuestionMarksToDollarParams("SELECT /* outer /* inner ? */ still comment ? */ ?")
        )
        assertEquals(
            "SELECT 1 -- ?\r WHERE a = $1",
            rewriteQuestionMarksToDollarParams("SELECT 1 -- ?\r WHERE a = ?")
        )
        assertEquals(
            "SELECT v\$a\$b FROM t WHERE x = $1",
            rewriteQuestionMarksToDollarParams("SELECT v\$a\$b FROM t WHERE x = ?")
        )
        assertEquals(
            "SELECT data ?| ARRAY['a','b'] AND data ?& $1",
            rewriteQuestionMarksToDollarParams("SELECT data ?| ARRAY['a','b'] AND data ?& ?")
        )
    }

    @Test
    fun testTypeCodecByteaEscapeArraysAndUdtMapping() {
        // H27: bytea hex + escape format
        assertContentEquals(byteArrayOf(0xDE.toByte(), 0xAD.toByte()), PgTypeCodec.decodeBytea("\\xdead"))
        assertContentEquals(byteArrayOf(0x00, '\\'.code.toByte(), 0xFF.toByte(), 'A'.code.toByte()), PgTypeCodec.decodeBytea("\\000\\\\\\377A"))
        assertFailsWith<PgProtocolException> { PgTypeCodec.decodeBytea("\\xabc") }

        // H27: PostgreSQL array decoding & encoding
        assertEquals(
            listOf(1, 2, null, 4),
            PgTypeCodec.decodeColumn("{1,2,NULL,4}".encodeToByteArray(), PgTypeCodec.OID_INT4_ARRAY)
        )
        assertEquals(
            listOf("a,b", "NULL", null, "quote\"slash\\"),
            PgTypeCodec.decodeColumn("{\"a,b\",\"NULL\",NULL,\"quote\\\"slash\\\\\"}".encodeToByteArray(), PgTypeCodec.OID_TEXT_ARRAY)
        )
        assertEquals(
            listOf(listOf(1, 2), listOf(3, 4)),
            PgTypeCodec.decodeColumn("{{1,2},{3,4}}".encodeToByteArray(), PgTypeCodec.OID_INT4_ARRAY)
        )
        assertEquals(
            "{\"hello, world\",\"a\\\"b\",NULL,{1,2}}",
            PgTypeCodec.encodeArrayLiteral(listOf("hello, world", "a\"b", null, arrayOf(1, 2)))
        )

        // M: interval/point must NOT map to SqlTypes.INTEGER
        assertEquals(SqlTypes.OTHER, mapPgUdtToSqlType("interval", "INTERVAL"))
        assertEquals(SqlTypes.OTHER, mapPgUdtToSqlType("point", "USER-DEFINED"))
        assertEquals(SqlTypes.BIGINT, mapPgUdtToSqlType("int8", "BIGINT"))

        // C11: Savepoint quoting escapes quotes & rejects NUL
        assertEquals("\"sp\"\"evil\"", quotePgIdentifier("sp\"evil"))
        assertFailsWith<IllegalArgumentException> { quotePgIdentifier("bad\u0000sp") }
    }

    @Test
    fun testScramHardeningAndAuthStateMachineBlocksMitmBypass() = runTest {
        // H25: SCRAM iteration bounds, server nonce suffix, mandatory extension m=
        val scram = ScramSha256Client("u", "p", nonceOverride = "clientNonce")
        assertFailsWith<IllegalArgumentException> {
            scram.processServerFirstAndBuildClientFinal("r=clientNonce,s=AAAA,i=4096") // no server suffix
        }
        assertFailsWith<IllegalArgumentException> {
            scram.processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=AAAA,i=1") // too low
        }
        assertFailsWith<IllegalArgumentException> {
            scram.processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=AAAA,i=5000000") // too high
        }
        assertFailsWith<IllegalStateException> {
            scram.processServerFirstAndBuildClientFinal("m=ext,r=clientNonceXYZ,s=AAAA,i=4096")
        }

        // C9: MITM server sending AuthenticationOk directly after AuthenticationSASL (skipping SCRAM server verify)
        val mitmSkipScramFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer()
                private var step = 0
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() {
                    if (step == 0) {
                        step = 1
                        // Send AuthenticationSASL(["SCRAM-SHA-256"])
                        val body = Buffer().apply {
                            writeInt(10)
                            writeString("SCRAM-SHA-256"); writeByte(0); writeByte(0)
                        }.readByteArray()
                        out.writeByte('R'.code.toByte()); out.writeInt(body.size + 4); out.write(body)
                    } else if (step == 1) {
                        step = 2
                        // MITM skips SASLContinue & SASLFinal and sends AuthenticationOk + ReadyForQuery!
                        out.writeByte('R'.code.toByte()); out.writeInt(8); out.writeInt(0)
                        out.writeByte('Z'.code.toByte()); out.writeInt(5); out.writeByte('I'.code.toByte())
                    }
                }
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        val driver = PostgresDriver(PgConfig(user = "alice", password = "pw"), mitmSkipScramFactory)
        assertFailsWith<PgProtocolException> {
            driver.openConnection()
        }

        // C9: Server sending ReadyForQuery without AuthenticationOk
        val skipAuthFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer().apply {
                    writeByte('Z'.code.toByte()); writeInt(5); writeByte('I'.code.toByte())
                }
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        assertFailsWith<PgProtocolException> {
            PostgresDriver(PgConfig(), skipAuthFactory).openConnection()
        }
    }

    @Test
    fun testSslRequestNegotiationUpgradeAndRequireRejection() = runTest {
        var tlsUpgraded = false
        val sslAcceptFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer()
                private var sawSslReq = false
                override suspend fun write(bytes: ByteArray) {
                    if (!sawSslReq && bytes.contentEquals(PgWireCodec.encodeSslRequest())) {
                        sawSslReq = true
                        out.writeByte('S'.code.toByte())
                    }
                }
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
                override suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport {
                    tlsUpgraded = true
                    return object : PgTransport {
                        private val tlsOut = Buffer().apply {
                            writeByte('R'.code.toByte()); writeInt(8); writeInt(0)
                            writeByte('Z'.code.toByte()); writeInt(5); writeByte('I'.code.toByte())
                        }
                        override suspend fun write(bytes: ByteArray) = Unit
                        override suspend fun flush() = Unit
                        override suspend fun readExact(count: Int): ByteArray = tlsOut.readByteArray(count)
                        override suspend fun close() = Unit
                    }
                }
            }
        }

        val conn = PostgresDriver(PgConfig(sslMode = PgSslMode.REQUIRE), sslAcceptFactory).openConnection()
        assertTrue(tlsUpgraded)
        conn.close()

        // Server rejects SSL ('N') -> REQUIRE throws SqlException
        val sslRejectFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer().apply { writeByte('N'.code.toByte()) }
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        assertFailsWith<SqlException> {
            PostgresDriver(PgConfig(sslMode = PgSslMode.REQUIRE), sslRejectFactory).openConnection()
        }
    }
}
