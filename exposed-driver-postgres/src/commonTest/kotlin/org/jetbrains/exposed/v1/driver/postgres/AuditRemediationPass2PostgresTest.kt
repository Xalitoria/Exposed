package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.*

class AuditRemediationPass2PostgresTest {

    private object SampleTable : Table("sample") {
        val x = integer("x")
    }

    private fun Buffer.writeCString(value: String) {
        writeString(value)
        writeByte(0)
    }

    private inline fun Buffer.writeBackendFrame(type: Char, body: Buffer.() -> Unit = {}) {
        val payload = Buffer().apply(body)
        val size = payload.size.toInt()
        writeByte(type.code.toByte())
        writeInt(size + 4)
        transferFrom(payload)
    }

    private fun Buffer.writeAuthOkAndReady(status: Char = 'I') {
        writeBackendFrame('R') { writeInt(0) }
        writeBackendFrame('Z') { writeByte(status.code.toByte()) }
    }

    private fun newIdleMockTransport(
        onFrontendFrame: (type: Char, payload: ByteArray, out: Buffer) -> Unit
    ): Pair<PgTransportFactory, MutableList<Char>> {
        val sentTypes = mutableListOf<Char>()
        val factory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val incoming = Buffer()
                private val outgoing = Buffer()
                private var startupDone = false

                override suspend fun write(bytes: ByteArray) {
                    incoming.write(bytes)
                }

                override suspend fun flush() {
                    process()
                }

                override suspend fun readExact(count: Int): ByteArray {
                    if (outgoing.size < count) process()
                    return outgoing.readByteArray(count)
                }

                override suspend fun close() = Unit

                private fun process() {
                    while (incoming.size > 0) {
                        if (!startupDone) {
                            val len = incoming.readInt()
                            incoming.readByteArray(len - 4)
                            startupDone = true
                            outgoing.writeAuthOkAndReady()
                            continue
                        }
                        val type = incoming.readByte().toInt().toChar()
                        val len = incoming.readInt()
                        val payload = if (len > 4) incoming.readByteArray(len - 4) else ByteArray(0)
                        sentTypes.add(type)
                        if (type != 'X') {
                            onFrontendFrame(type, payload, outgoing)
                        }
                    }
                }
            }
        }
        return factory to sentTypes
    }

    @Test
    fun testCopyInResponseSendsCopyFailWithoutExtraSyncAndRejectsRepeatedCopyIn() = runTest {
        val (factory, sentTypes) = newIdleMockTransport { type, _, out ->
            when (type) {
                'Q' -> out.writeBackendFrame('G') {
                    writeByte(0) // text format
                    writeShort(0) // 0 columns
                }
                'f' -> {
                    out.writeBackendFrame('E') {
                        writeByte('S'.code.toByte()); writeCString("ERROR")
                        writeByte('C'.code.toByte()); writeCString("57014")
                        writeByte('M'.code.toByte()); writeCString("COPY aborted")
                        writeByte(0)
                    }
                    out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                }
            }
        }

        val conn = PostgresDriver(PgConfig(), factory).openConnection()
        val ex = assertFailsWith<PgSqlException> {
            conn.execute("COPY t FROM STDIN")
        }
        assertEquals("57014", ex.sqlState)
        // Must send only CopyFail ('f'), never an extra Sync ('S') that would desync the wire stream.
        assertEquals(listOf('Q', 'f'), sentTypes)
        assertFalse(conn.isClosed)
        assertTrue(conn.isValid())
        conn.close()

        // Repeated CopyInResponse within a single query must fail with PgProtocolException and close connection.
        val (repeatFactory, _) = newIdleMockTransport { type, _, out ->
            if (type == 'Q' || type == 'f') {
                out.writeBackendFrame('G') {
                    writeByte(0)
                    writeShort(0)
                }
            }
        }
        val repeatConn = PostgresDriver(PgConfig(), repeatFactory).openConnection()
        assertFailsWith<PgProtocolException> {
            repeatConn.execute("COPY t FROM STDIN")
        }
        assertTrue(repeatConn.isClosed)
        assertFalse(repeatConn.isValid())

        // Excessive CopyData frames after CopyOutResponse must be bounded and tear down connection.
        val (copyOutFactory, _) = newIdleMockTransport { type, _, out ->
            if (type == 'Q') {
                out.writeBackendFrame('H') {
                    writeByte(0)
                    writeShort(0)
                }
                repeat(PgWireConnection.MAX_IGNORED_COPY_DATA_FRAMES + 1) {
                    out.writeBackendFrame('d') { writeByte('x'.code.toByte()) }
                }
            }
        }
        val copyOutConn = PostgresDriver(PgConfig(), copyOutFactory).openConnection()
        assertFailsWith<PgProtocolException> {
            copyOutConn.execute("COPY t TO STDOUT")
        }
        assertTrue(copyOutConn.isClosed)
    }

    @Test
    fun testPgConfigUrlRedactionIpv6FragmentOverflowAndFailClosedSecurity() {
        val secret = "TopSecretPass99"

        val badScheme = assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("mysql://alice:$secret@localhost/db")
        }
        assertFalse(badScheme.message.orEmpty().contains(secret))
        assertFalse(badScheme.message.orEmpty().contains("alice"))

        val missingScheme = assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("alice:$secret@localhost/db")
        }
        assertFalse(missingScheme.message.orEmpty().contains(secret))

        val badHex = assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://alice:$secret%ZZ@localhost/db")
        }
        assertFalse(badHex.message.orEmpty().contains(secret))

        val truncatedHex = assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://alice:$secret%2@localhost/db")
        }
        assertFalse(truncatedHex.message.orEmpty().contains(secret))

        // Invalid UTF-8 in percent-encoding is rejected strictly
        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?search_path=%FF")
        }

        // Mixed non-ASCII and percent-encoding
        assertEquals("café", PgConfig.fromUrl("postgresql://localhost/db?search_path=caf%C3%A9").extraParams["search_path"])
        assertEquals("café app", PgConfig.fromUrl("postgresql://localhost/db?search_path=café%20app").extraParams["search_path"])

        // IPv6 ?port= and RFC 6874 zone ID
        val ipv6QueryPort = PgConfig.fromUrl("postgresql://[::1]/db?port=5433")
        assertEquals("::1", ipv6QueryPort.host)
        assertEquals(5433, ipv6QueryPort.port)
        assertEquals(5434, PgConfig.fromUrl("postgresql://[::1]:5434/db?port=5433").port)
        assertEquals("fe80::1%eth0", PgConfig.fromUrl("postgresql://[fe80::1%25eth0]:5432/db").host)

        // #fragment stripped before path/query
        assertEquals("mydb", PgConfig.fromUrl("postgresql://localhost/mydb#frag").database)
        assertEquals("app", PgConfig.fromUrl("postgresql://localhost/mydb?search_path=app#frag").extraParams["search_path"])

        // Timeout overflow rejected
        val overflowSec = Long.MAX_VALUE / 1000L + 1L
        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?connect_timeout=$overflowSec")
        }
        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?socket_timeout=$overflowSec")
        }

        // Unsupported security libpq params fail closed (and never echo sslpassword)
        for (param in listOf("sslrootcert=/ca.pem", "sslcert=/c.pem", "sslkey=/k.pem", "sslcrl=/r.pem")) {
            assertFailsWith<IllegalArgumentException> {
                PgConfig.fromUrl("postgresql://localhost/db?$param")
            }
        }
        val sslPwEx = assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?sslpassword=$secret")
        }
        assertFalse(sslPwEx.message.orEmpty().contains(secret))

        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?channel_binding=require")
        }
        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?gssencmode=require")
        }
        // disable and prefer remain accepted and stripped
        val cbOk = PgConfig.fromUrl("postgresql://localhost/db?channel_binding=prefer&gssencmode=disable")
        assertFalse("channel_binding" in cbOk.extraParams)
        assertFalse("gssencmode" in cbOk.extraParams)

        // ssl=true never downgrades a stricter sslmode
        assertEquals(PgSslMode.VERIFY_FULL, PgConfig.fromUrl("postgresql://localhost/db?sslmode=verify-full&ssl=true").sslMode)
        assertEquals(PgSslMode.VERIFY_CA, PgConfig.fromUrl("postgresql://localhost/db?sslmode=verify-ca&ssl=true").sslMode)
        assertEquals(PgSslMode.REQUIRE, PgConfig.fromUrl("postgresql://localhost/db?sslmode=prefer&ssl=true").sslMode)
        assertEquals(PgSslMode.REQUIRE, PgConfig.fromUrl("postgresql://localhost/db?sslmode=disable&ssl=true").sslMode)
        assertEquals(PgSslMode.VERIFY_FULL, PgConfig.fromUrl("postgresql://localhost/db?sslmode=verify-full&ssl=false").sslMode)

        // allow_cleartext_auth stripped from extraParams
        val clearCfg = PgConfig.fromUrl("postgresql://localhost/db?allow_cleartext_auth=true")
        assertTrue(clearCfg.allowCleartextAuth)
        assertFalse("allow_cleartext_auth" in clearCfg.extraParams)
        assertFalse(PgConfig().allowCleartextAuth)

        // init validations
        assertFailsWith<IllegalArgumentException> { PgConfig(host = "   ") }
        assertFailsWith<IllegalArgumentException> { PgConfig(host = "bad\u0000host") }
        assertFailsWith<IllegalArgumentException> { PgConfig(host = "bad\nhost") }
        assertFailsWith<IllegalArgumentException> { PgConfig(host = "bad\rhost") }
        assertFailsWith<IllegalArgumentException> { PgConfig(password = "bad\u0000pw") }
        assertFailsWith<IllegalArgumentException> { PgConfig(extraParams = mapOf(" " to "v")) }
    }

    @Test
    fun testCleartextAuthRejectedWithoutTlsUnlessAllowed() = runTest {
        var sentPasswordFrame = false
        var closedTransport = false

        fun cleartextFactory(): PgTransportFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val incoming = Buffer()
                private val outgoing = Buffer()
                private var startupDone = false

                override suspend fun write(bytes: ByteArray) {
                    incoming.write(bytes)
                }

                override suspend fun flush() {
                    while (incoming.size > 0) {
                        if (!startupDone) {
                            val len = incoming.readInt()
                            incoming.readByteArray(len - 4)
                            startupDone = true
                            outgoing.writeBackendFrame('R') { writeInt(3) } // AuthenticationCleartextPassword
                        } else {
                            val type = incoming.readByte().toInt().toChar()
                            val len = incoming.readInt()
                            val payload = if (len > 4) incoming.readByteArray(len - 4) else ByteArray(0)
                            if (type == 'p') {
                                sentPasswordFrame = true
                                assertEquals("pw", payload.decodeToString(0, payload.size - 1))
                                outgoing.writeAuthOkAndReady()
                            }
                        }
                    }
                }

                override suspend fun readExact(count: Int): ByteArray = outgoing.readByteArray(count)
                override suspend fun close() {
                    closedTransport = true
                }
            }
        }

        // Rejected by default over non-TLS
        assertFailsWith<SqlException> {
            PostgresDriver(PgConfig(user = "alice", password = "pw"), cleartextFactory()).openConnection()
        }
        assertFalse(sentPasswordFrame)
        assertTrue(closedTransport)

        // Allowed when explicitly opted in
        sentPasswordFrame = false
        closedTransport = false
        val conn = PostgresDriver(
            PgConfig(user = "alice", password = "pw", allowCleartextAuth = true),
            cleartextFactory()
        ).openConnection()
        assertTrue(sentPasswordFrame)
        conn.close()
        assertTrue(closedTransport)
    }

    @Test
    fun testDecodePgArrayDepthCapAndTrailingGarbage() {
        assertFailsWith<PgProtocolException> {
            PgTypeCodec.decodePgArray("{".repeat(1000), PgTypeCodec.OID_INT4)
        }
        assertFailsWith<PgProtocolException> {
            PgTypeCodec.decodePgArray(
                "{".repeat(PgTypeCodec.MAX_ARRAY_DEPTH + 1) + "}".repeat(PgTypeCodec.MAX_ARRAY_DEPTH + 1),
                PgTypeCodec.OID_INT4
            )
        }
        val atLimit = PgTypeCodec.decodePgArray(
            "{".repeat(PgTypeCodec.MAX_ARRAY_DEPTH) + "}".repeat(PgTypeCodec.MAX_ARRAY_DEPTH),
            PgTypeCodec.OID_INT4
        )
        assertNotNull(atLimit)

        assertFailsWith<PgProtocolException> {
            PgTypeCodec.decodePgArray("{1,2}garbage", PgTypeCodec.OID_INT4)
        }
        assertFailsWith<PgProtocolException> {
            PgTypeCodec.decodePgArray("{1,2} ", PgTypeCodec.OID_INT4)
        }

        // encodeArrayLiteral also caps nesting depth
        var nested: List<Any?> = emptyList()
        repeat(PgTypeCodec.MAX_ARRAY_DEPTH) {
            nested = listOf(nested)
        }
        assertFailsWith<IllegalArgumentException> {
            PgTypeCodec.encodeArrayLiteral(nested)
        }
    }

    @Test
    fun testDecodeByteaEscapeAndEncodePrimitiveArrays() {
        assertContentEquals(
            byteArrayOf(0x00, 'h'.code.toByte(), 'i'.code.toByte(), '\\'.code.toByte(), 0xFF.toByte()),
            PgTypeCodec.decodeBytea("\\000hi\\\\\\377")
        )
        assertContentEquals(
            "café".encodeToByteArray() + byteArrayOf(0x01),
            PgTypeCodec.decodeBytea("café\\001")
        )
        assertFailsWith<PgProtocolException> { PgTypeCodec.decodeBytea("\\") }
        assertFailsWith<PgProtocolException> { PgTypeCodec.decodeBytea("\\999") }

        assertEquals(
            "{{1,2},{3,4},{5,6},{true,false},\"\\\\x0a0b\"}",
            PgTypeCodec.encodeArrayLiteral(
                listOf(
                    intArrayOf(1, 2),
                    longArrayOf(3L, 4L),
                    shortArrayOf(5, 6),
                    booleanArrayOf(true, false),
                    byteArrayOf(0x0A, 0x0B)
                )
            )
        )
        val floats = PgTypeCodec.encodeArrayLiteral(listOf(floatArrayOf(1.5f), doubleArrayOf(2.5)))
        assertEquals("{{1.5},{2.5}}", floats)
    }

    @Test
    fun testBackendMessageInflatedCountsAndInvalidReadyStatus() {
        val inflatedCount = byteArrayOf(0xFF.toByte(), 0xFF.toByte()) // 65535 with 0 remaining bytes
        assertFailsWith<PgProtocolException> { PgWireCodec.decodeBackendMessage('T', inflatedCount) }
        assertFailsWith<PgProtocolException> { PgWireCodec.decodeBackendMessage('D', inflatedCount) }
        assertFailsWith<PgProtocolException> { PgWireCodec.decodeBackendMessage('t', inflatedCount) }

        assertFailsWith<PgProtocolException> { PgWireCodec.decodeBackendMessage('Z', byteArrayOf('X'.code.toByte())) }
        assertFailsWith<PgProtocolException> { PgWireCodec.decodeBackendMessage('Z', byteArrayOf(0)) }
        assertEquals(PgBackendMessage.ReadyForQuery('I'), PgWireCodec.decodeBackendMessage('Z', byteArrayOf('I'.code.toByte())))
        assertEquals(PgBackendMessage.ReadyForQuery('T'), PgWireCodec.decodeBackendMessage('Z', byteArrayOf('T'.code.toByte())))
        assertEquals(PgBackendMessage.ReadyForQuery('E'), PgWireCodec.decodeBackendMessage('Z', byteArrayOf('E'.code.toByte())))
    }

    @Test
    fun testPlaceholderRewriterAdjacentDollarQuotesAndJsonbOperators() {
        assertEquals("SELECT 1", rewriteQuestionMarksToDollarParams("SELECT 1"))
        assertEquals("SELECT \$\$a\$\$\$\$b?\$\$", rewriteQuestionMarksToDollarParams("SELECT \$\$a\$\$\$\$b?\$\$"))
        assertEquals("SELECT \$\$a\$\$\$\$b?\$\$, $1", rewriteQuestionMarksToDollarParams("SELECT \$\$a\$\$\$\$b?\$\$, ?"))
        assertEquals("SELECT data->'k'?|ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT data->'k'?|ARRAY['a']"))
        assertEquals("SELECT \"data\"?|ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT \"data\"?|ARRAY['a']"))
        assertEquals("SELECT arr[1]?|ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT arr[1]?|ARRAY['a']"))
        assertEquals("SELECT data ?|$1", rewriteQuestionMarksToDollarParams("SELECT data ?|?"))
        assertEquals("SELECT data ?|\"keys\"", rewriteQuestionMarksToDollarParams("SELECT data ?|\"keys\""))
        assertEquals(
            "SELECT data?&ARRAY['a'] AND x = $1",
            rewriteQuestionMarksToDollarParams("SELECT data?&ARRAY['a'] AND x = ?")
        )
    }

    @Test
    fun testStartupGucProtection() {
        for (key in listOf("standard_conforming_strings", "DATABASE", "USER", "client_encoding", "DateStyle", "BYTEA_OUTPUT")) {
            assertFailsWith<IllegalArgumentException> {
                PgConfig(extraParams = mapOf(key to "evil"))
            }
        }
        val fromUrlDb = PgConfig.fromUrl("postgresql://localhost/mydb?DATABASE=evil")
        assertEquals("mydb", fromUrlDb.database)
        assertFalse("DATABASE" in fromUrlDb.extraParams)
        assertFalse("database" in fromUrlDb.extraParams)

        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/mydb?client_encoding=SQL_ASCII")
        }

        // Defense-in-depth inside PgWireCodec.encodeStartup
        val startupFrame = PgWireCodec.encodeStartup(
            user = "alice",
            database = "mydb",
            params = mapOf("USER" to "root", "DATABASE" to "evil", "search_path" to "app")
        )
        val decoded = startupFrame.decodeToString(8, startupFrame.size)
        assertTrue(decoded.contains("search_path"))
        assertFalse(decoded.contains("root"))
        assertFalse(decoded.contains("evil"))
    }

    @Test
    fun testPreparedStatementParamIndexBoundsAndClosedDriver() = runTest {
        val (factory, _) = newIdleMockTransport { _, _, _ -> }
        val driver = PostgresDriver(PgConfig(), factory)
        val conn = driver.openConnection()
        val stmt = conn.prepareStatement("SELECT ?")
        val colType = SampleTable.x.columnType

        assertFailsWith<IllegalArgumentException> { stmt.set(0, 1, colType) }
        assertFailsWith<IllegalArgumentException> { stmt.set(65536, 1, colType) }
        assertFailsWith<IllegalArgumentException> { stmt.setNull(65536, colType) }
        assertFailsWith<IllegalArgumentException> { stmt.setBlob(65536, byteArrayOf(1), false) }
        stmt.set(65535, 1, colType)
        stmt.close()
        conn.close()

        driver.close()
        assertFailsWith<IllegalStateException> {
            driver.openConnection()
        }
    }

    @Test
    fun testPipelinedBatchAffectedRowsDataRowMismatchAndIsValid() = runTest {
        var batchExecIdx = 0
        var flushCountDuringBatch = 0
        var countingWrites = false
        val batchTypes = mutableListOf<Char>()
        val factory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val incoming = Buffer()
                private val outgoing = Buffer()
                private var startupDone = false

                override suspend fun write(bytes: ByteArray) {
                    incoming.write(bytes)
                }

                override suspend fun flush() {
                    if (countingWrites) flushCountDuringBatch++
                    while (incoming.size > 0) {
                        if (!startupDone) {
                            val len = incoming.readInt()
                            incoming.readByteArray(len - 4)
                            startupDone = true
                            outgoing.writeAuthOkAndReady()
                            continue
                        }
                        val type = incoming.readByte().toInt().toChar()
                        val len = incoming.readInt()
                        val payload = if (len > 4) incoming.readByteArray(len - 4) else ByteArray(0)
                        if (countingWrites) batchTypes.add(type)
                        when (type) {
                            'P' -> outgoing.writeBackendFrame('1')
                            'B' -> outgoing.writeBackendFrame('2')
                            'E' -> {
                                val n = ++batchExecIdx
                                outgoing.writeBackendFrame('C') { writeCString("INSERT 0 $n") }
                            }
                            'S' -> outgoing.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                            'Q' -> {
                                val sql = payload.decodeToString(0, payload.size - 1)
                                when {
                                    sql == "MULTI" -> {
                                        outgoing.writeBackendFrame('C') { writeCString("INSERT 0 2") }
                                        outgoing.writeBackendFrame('C') { writeCString("INSERT 0 3") }
                                        outgoing.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                                    }
                                    sql.startsWith("BEGIN") -> {
                                        outgoing.writeBackendFrame('C') { writeCString("BEGIN") }
                                        outgoing.writeBackendFrame('Z') { writeByte('T'.code.toByte()) }
                                    }
                                    sql == "COMMIT" -> {
                                        outgoing.writeBackendFrame('C') { writeCString("COMMIT") }
                                        outgoing.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                                    }
                                    sql == "MISMATCH" -> {
                                        outgoing.writeBackendFrame('T') {
                                            writeShort(1)
                                            writeCString("a"); writeInt(0); writeShort(0)
                                            writeInt(PgTypeCodec.OID_INT4); writeShort(4); writeInt(-1); writeShort(0)
                                        }
                                        outgoing.writeBackendFrame('D') {
                                            writeShort(2)
                                            writeInt(1); writeByte('1'.code.toByte())
                                            writeInt(1); writeByte('2'.code.toByte())
                                        }
                                        outgoing.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                                    }
                                }
                            }
                        }
                    }
                }

                override suspend fun readExact(count: Int): ByteArray = outgoing.readByteArray(count)
                override suspend fun close() = Unit
            }
        }

        val conn = PostgresDriver(PgConfig(), factory).openConnection()
        assertTrue(conn.isValid())

        // Pipelined batch: 1 Parse + 3 x (Bind + Execute) + 1 Sync in a single flushed round-trip
        val stmt = conn.prepareStatement("INSERT INTO sample VALUES (?)", returnKeys = false)
        repeat(3) { i ->
            stmt.set(1, i, SampleTable.x.columnType)
            stmt.addBatch()
        }
        countingWrites = true
        val counts = stmt.executeBatch()
        countingWrites = false
        assertContentEquals(intArrayOf(1, 2, 3), counts)
        assertEquals(1, flushCountDuringBatch)
        assertEquals(listOf('P', 'B', 'E', 'B', 'E', 'B', 'E', 'S'), batchTypes)
        stmt.close()

        // Accumulated affectedRows across multiple CommandComplete messages
        assertEquals(5, conn.execute("MULTI"))

        // isValid() is false while inside an active transaction
        conn.beginTransaction()
        assertTrue(conn.isInTransaction)
        assertFalse(conn.isValid())
        conn.commit()
        assertFalse(conn.isInTransaction)
        assertTrue(conn.isValid())

        // DataRow column count mismatch throws PgProtocolException and closes connection
        assertFailsWith<PgProtocolException> {
            conn.execute("MISMATCH")
        }
        assertTrue(conn.isClosed)
    }

    @Test
    fun testStartupMessageCapAndServerParamsCap() = runTest {
        val tooManyParamsFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer().apply {
                    writeBackendFrame('R') { writeInt(0) }
                    repeat(PgWireConnection.MAX_SERVER_PARAMS + 1) { i ->
                        writeBackendFrame('S') {
                            writeCString("p$i")
                            writeCString("v")
                        }
                    }
                    writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                }
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        assertFailsWith<PgProtocolException> {
            PostgresDriver(PgConfig(), tooManyParamsFactory).openConnection()
        }

        val tooManyNoticesFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer().apply {
                    repeat(PgWireConnection.MAX_STARTUP_MESSAGES + 1) {
                        writeBackendFrame('N') { writeByte(0) }
                    }
                }
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        assertFailsWith<PgProtocolException> {
            PostgresDriver(PgConfig(), tooManyNoticesFactory).openConnection()
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun testPbkdf2MidstateVectorsAndScramServerNonceValidation() {
        val pw = "password".encodeToByteArray()
        val salt = "salt".encodeToByteArray()
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            PgCrypto.toHex(PgCrypto.pbkdf2HmacSha256(pw, salt, 1))
        )
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            PgCrypto.toHex(PgCrypto.pbkdf2HmacSha256(pw, salt, 2))
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            PgCrypto.toHex(PgCrypto.pbkdf2HmacSha256(pw, salt, 4096))
        )

        // RFC 7677 Section 3 SaltedPassword vector
        val rfc7677Salt = Base64.decode("W22ZaJ0SNY7soEsUEjb6gQ==")
        assertEquals(
            "c4a49510323ab4f952cac1fa99441939e78ea74d6be81ddf7096e87513dc615d",
            PgCrypto.toHex(PgCrypto.pbkdf2HmacSha256("pencil".encodeToByteArray(), rfc7677Salt, 4096))
        )

        // Cross-check edge-case password/salt block boundaries against reference HMAC loop
        fun refPbkdf2(password: ByteArray, s: ByteArray, iterations: Int): ByteArray {
            val sb = ByteArray(s.size + 4)
            s.copyInto(sb)
            sb[s.size + 3] = 1
            var u = PgCrypto.hmacSha256(password, sb)
            val acc = u.copyOf()
            for (i in 1 until iterations) {
                u = PgCrypto.hmacSha256(password, u)
                for (j in acc.indices) acc[j] = (acc[j].toInt() xor u[j].toInt()).toByte()
            }
            return acc
        }
        for (pwLen in listOf(0, 64, 65, 100)) {
            val p = ByteArray(pwLen) { (it * 31 + 7).toByte() }
            for (sLen in listOf(0, 51, 52, 64, 100)) {
                val s = ByteArray(sLen) { (it * 17 + 3).toByte() }
                assertContentEquals(refPbkdf2(p, s, 3), PgCrypto.pbkdf2HmacSha256(p, s, 3))
            }
        }

        // SCRAM server nonce must be RFC 5802 printable ASCII (0x21..0x7E, excluding ',')
        val scram = ScramSha256Client("u", "p", nonceOverride = "clientNonce")
        for (badSuffix in listOf("\u0001", " ", "\u007F", "\n", "é")) {
            assertFailsWith<IllegalArgumentException> {
                scram.processServerFirstAndBuildClientFinal("r=clientNonce$badSuffix,s=AAAA,i=4096")
            }
        }

        // clear() discards cached expected server signature
        val scram2 = ScramSha256Client("u", "p", nonceOverride = "clientNonce")
        scram2.processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=AAAA,i=4096")
        scram2.clear()
        assertFailsWith<IllegalStateException> {
            scram2.verifyServerFinal("v=AAAA")
        }
    }
}
