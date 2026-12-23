package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.UtcOffset
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class AuditRemediationPass3PostgresTest {

    private object SampleTable : Table("sample") {
        val x = integer("x")
        val body = text("body")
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

    private fun Buffer.writeError(sqlState: String, message: String, severity: String = "ERROR") {
        writeBackendFrame('E') {
            writeByte('S'.code.toByte()); writeCString(severity)
            writeByte('C'.code.toByte()); writeCString(sqlState)
            writeByte('M'.code.toByte()); writeCString(message)
            writeByte(0)
        }
    }

    private fun Buffer.writeField(name: String, oid: Int, formatCode: Short = 0) {
        writeCString(name)
        writeInt(0)
        writeShort(0)
        writeInt(oid)
        writeShort(-1)
        writeInt(-1)
        writeShort(formatCode)
    }

    private fun newMockFactory(
        onFrontendFrame: (type: Char, payload: ByteArray, out: Buffer) -> Unit
    ): Triple<PgTransportFactory, MutableList<Pair<Char, ByteArray>>, () -> Boolean> {
        val sentFrames = mutableListOf<Pair<Char, ByteArray>>()
        var transportClosed = false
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

                override suspend fun close() {
                    transportClosed = true
                }

                private fun process() {
                    while (incoming.size > 0) {
                        if (!startupDone) {
                            val len = incoming.readInt()
                            incoming.skip((len - 4).toLong())
                            startupDone = true
                            outgoing.writeAuthOkAndReady()
                            continue
                        }
                        val type = incoming.readByte().toInt().toChar()
                        val len = incoming.readInt()
                        val payload = if (len > 4) incoming.readByteArray(len - 4) else ByteArray(0)
                        sentFrames.add(type to payload)
                        if (type != 'X') {
                            onFrontendFrame(type, payload, outgoing)
                        }
                    }
                }
            }
        }
        return Triple(factory, sentFrames) { transportClosed }
    }

    // --- P3-H26 ---

    @Test
    fun testCopyInHandlingAcrossSimpleExtendedSingleAndPipelinedBatchAndCopyBoth() = runTest {
        // Simple query: CopyFail only, no Sync
        val (simpleFactory, simpleFrames, _) = newMockFactory { type, _, out ->
            when (type) {
                'Q' -> out.writeBackendFrame('G') { writeByte(0); writeShort(0) }
                'f' -> {
                    out.writeError("57014", "COPY aborted")
                    out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                }
            }
        }
        val simpleConn = PostgresDriver(PgConfig(), simpleFactory).openConnection()
        val simpleEx = assertFailsWith<PgSqlException> { simpleConn.execute("COPY t FROM STDIN") }
        assertEquals("57014", simpleEx.sqlState)
        assertEquals(listOf('Q', 'f'), simpleFrames.map { it.first })
        assertTrue(simpleConn.isValid())
        simpleConn.close()

        // Extended single query: backend discards Sync while in copy-in mode, expects CopyFail + fresh Sync
        var inCopyIn = false
        val (extFactory, extFrames, _) = newMockFactory { type, _, out ->
            when (type) {
                'P' -> out.writeBackendFrame('1')
                'B' -> out.writeBackendFrame('2')
                'E' -> {
                    inCopyIn = true
                    out.writeBackendFrame('G') { writeByte(0); writeShort(0) }
                }
                'S' -> {
                    if (!inCopyIn) {
                        out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                    }
                    // else: discarded per PG v3.0 wire protocol
                }
                'f' -> {
                    inCopyIn = false
                    out.writeError("57014", "COPY aborted")
                }
            }
        }
        val extConn = PostgresDriver(PgConfig(), extFactory).openConnection()
        val extStmt = extConn.prepareStatement("COPY t FROM STDIN")
        val extEx = assertFailsWith<PgSqlException> { extStmt.executeUpdate() }
        assertEquals("57014", extEx.sqlState)
        assertEquals(listOf('P', 'B', 'E', 'S', 'f', 'S'), extFrames.map { it.first })
        assertFalse(extConn.isClosed)
        assertTrue(extConn.isValid())
        extStmt.close()
        extConn.close()

        // Single-item batch (chunkLen == 1) also aborts cleanly with CopyFail + Sync
        var batch1CopyIn = false
        val (batch1Factory, batch1Frames, _) = newMockFactory { type, _, out ->
            when (type) {
                'P' -> out.writeBackendFrame('1')
                'B' -> out.writeBackendFrame('2')
                'E' -> {
                    batch1CopyIn = true
                    out.writeBackendFrame('G') { writeByte(0); writeShort(0) }
                }
                'S' -> if (!batch1CopyIn) out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                'f' -> {
                    batch1CopyIn = false
                    out.writeError("57014", "COPY aborted")
                }
            }
        }
        val batch1Conn = PostgresDriver(PgConfig(), batch1Factory).openConnection()
        val batch1Stmt = batch1Conn.prepareStatement("COPY t FROM STDIN")
        batch1Stmt.addBatch()
        assertFailsWith<PgSqlException> { batch1Stmt.executeBatch() }
        assertEquals(listOf('P', 'B', 'E', 'S', 'f', 'S'), batch1Frames.map { it.first })
        assertTrue(batch1Conn.isValid())
        batch1Conn.close()

        // Pipelined batch (chunkLen > 1): closes transport and throws PgProtocolException
        val (batch2Factory, batch2Frames, isBatch2Closed) = newMockFactory { type, _, out ->
            when (type) {
                'P' -> out.writeBackendFrame('1')
                'B' -> out.writeBackendFrame('2')
                'E' -> out.writeBackendFrame('G') { writeByte(0); writeShort(0) }
            }
        }
        val batch2Conn = PostgresDriver(PgConfig(), batch2Factory).openConnection()
        val batch2Stmt = batch2Conn.prepareStatement("COPY t FROM STDIN")
        batch2Stmt.addBatch()
        batch2Stmt.addBatch()
        assertFailsWith<PgProtocolException> { batch2Stmt.executeBatch() }
        assertFalse('f' in batch2Frames.map { it.first })
        assertTrue(batch2Conn.isClosed)
        assertTrue(isBatch2Closed())

        // CopyBothResponse ('W'): closes transport and throws PgProtocolException
        val (bothFactory, _, isBothClosed) = newMockFactory { type, _, out ->
            if (type == 'Q') {
                out.writeBackendFrame('W') { writeByte(0); writeShort(0) }
            }
        }
        val bothConn = PostgresDriver(PgConfig(), bothFactory).openConnection()
        assertFailsWith<PgProtocolException> { bothConn.execute("START_REPLICATION") }
        assertTrue(bothConn.isClosed)
        assertTrue(isBothClosed())
    }

    // --- P3-H27 & P3-L30 ---

    @Test
    fun testBatchByteBudgetChunkingSingleDescribeStatementAndNoGiantConcat() = runTest {
        val sentFrames = mutableListOf<Pair<Char, ByteArray>>()
        val writeSizes = mutableListOf<Int>()
        var flushCount = 0
        var recording = false
        var rowId = 0

        val factory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val incoming = Buffer()
                private val outgoing = Buffer()
                private var startupDone = false

                override suspend fun write(bytes: ByteArray) {
                    if (recording) writeSizes.add(bytes.size)
                    incoming.write(bytes)
                }

                override suspend fun flush() {
                    if (recording) flushCount++
                    while (incoming.size > 0) {
                        if (!startupDone) {
                            val len = incoming.readInt()
                            incoming.skip((len - 4).toLong())
                            startupDone = true
                            outgoing.writeAuthOkAndReady()
                            continue
                        }
                        val type = incoming.readByte().toInt().toChar()
                        val len = incoming.readInt()
                        val payload = if (len > 4) incoming.readByteArray(len - 4) else ByteArray(0)
                        if (recording) sentFrames.add(type to payload)
                        when (type) {
                            'P' -> outgoing.writeBackendFrame('1')
                            'D' -> {
                                // Describe('S', "") responds with ParameterDescription + RowDescription
                                outgoing.writeBackendFrame('t') { writeShort(0) }
                                outgoing.writeBackendFrame('T') {
                                    writeShort(1)
                                    writeField("Id", PgTypeCodec.OID_INT4)
                                }
                            }
                            'B' -> outgoing.writeBackendFrame('2')
                            'E' -> {
                                val nextId = (++rowId).toString().encodeToByteArray()
                                outgoing.writeBackendFrame('D') {
                                    writeShort(1)
                                    writeInt(nextId.size)
                                    write(nextId)
                                }
                                outgoing.writeBackendFrame('C') { writeCString("INSERT 0 1") }
                            }
                            'S' -> outgoing.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                        }
                    }
                }

                override suspend fun readExact(count: Int): ByteArray = outgoing.readByteArray(count)
                override suspend fun close() = Unit
            }
        }

        val conn = PostgresDriver(PgConfig(), factory).openConnection()
        val stmt = conn.prepareStatement("INSERT INTO sample(body) VALUES (?) RETURNING id", returnKeys = true)
        val chunkPayload = "a".repeat(30 * 1024)
        repeat(3) {
            stmt.set(1, chunkPayload, SampleTable.body.columnType)
            stmt.addBatch()
        }

        recording = true
        val counts = stmt.executeBatch()
        recording = false

        assertContentEquals(intArrayOf(1, 1, 1), counts)
        // 3 x 30 KiB exceeds 64 KiB budget -> 2 chunks (2 items, then 1 item)
        assertEquals(2, flushCount)
        assertEquals(
            listOf('P', 'D', 'B', 'E', 'B', 'E', 'S', 'P', 'D', 'B', 'E', 'S'),
            sentFrames.map { it.first }
        )
        // Every Describe frame must target 'S' (statement) rather than 'P' (portal)
        val describes = sentFrames.filter { it.first == 'D' }
        assertEquals(2, describes.size)
        for ((_, payload) in describes) {
            assertEquals('S'.code.toByte(), payload[0])
        }
        // Individual frames written without coalescing both 30 KiB Bind frames into one > 60 KiB ByteArray
        assertTrue(writeSizes.max() < 32 * 1024)

        // Returned keys support case-insensitive lookup via shared column index map (P3-L30)
        val keys = assertNotNull(stmt.generatedKeys())
        val ids = keys.use { res ->
            res.mapRows { row ->
                val id = row.getObject("id", Int::class)
                assertEquals(id, row.getObject("ID", Int::class))
                id
            }.toList()
        }
        assertEquals(listOf<Int?>(1, 2, 3), ids)

        // Single oversized item (> 64 KiB) still succeeds as a 1-item chunk
        sentFrames.clear()
        flushCount = 0
        stmt.set(1, "b".repeat(80 * 1024), SampleTable.body.columnType)
        stmt.addBatch()
        recording = true
        val bigCounts = stmt.executeBatch()
        recording = false
        assertContentEquals(intArrayOf(1), bigCounts)
        assertEquals(1, flushCount)
        assertEquals(listOf('P', 'D', 'B', 'E', 'S'), sentFrames.map { it.first })

        stmt.close()
        conn.close()
    }

    // --- P3-M55 ---

    @Test
    fun testConnectTimeoutCoversSslRequestAndStartupReads() = runTest {
        var sslTransportClosed = false
        val stalledSslFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray {
                    delay(60.seconds)
                    return ByteArray(count)
                }
                override suspend fun close() {
                    sslTransportClosed = true
                }
            }
        }
        assertFailsWith<SqlException> {
            PostgresDriver(PgConfig(sslMode = PgSslMode.REQUIRE, connectTimeoutMs = 100L), stalledSslFactory).openConnection()
        }
        assertTrue(sslTransportClosed)

        var startupTransportClosed = false
        val stalledStartupFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray {
                    delay(60.seconds)
                    return ByteArray(count)
                }
                override suspend fun close() {
                    startupTransportClosed = true
                }
            }
        }
        assertFailsWith<SqlException> {
            PostgresDriver(PgConfig(connectTimeoutMs = 100L), stalledStartupFactory).openConnection()
        }
        assertTrue(startupTransportClosed)

        // Outer cancellation timeout is rethrown as TimeoutCancellationException and closes transport
        var outerClosed = false
        val outerFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray {
                    delay(60.seconds)
                    return ByteArray(count)
                }
                override suspend fun close() {
                    outerClosed = true
                }
            }
        }
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(50.milliseconds) {
                PostgresDriver(PgConfig(connectTimeoutMs = 5_000L), outerFactory).openConnection()
            }
        }
        assertTrue(outerClosed)
    }

    // --- P3-M56 ---

    @Test
    fun testStandardConformingStringsSentAndOptionsBypassRejected() = runTest {
        var startupPayload = ""
        val factory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val incoming = Buffer()
                private val outgoing = Buffer()
                private var startupDone = false
                override suspend fun write(bytes: ByteArray) { incoming.write(bytes) }
                override suspend fun flush() {
                    if (!startupDone && incoming.size > 0) {
                        val len = incoming.readInt()
                        val bytes = incoming.readByteArray(len - 4)
                        startupPayload = bytes.decodeToString(4, bytes.size)
                        startupDone = true
                        outgoing.writeAuthOkAndReady()
                    }
                }
                override suspend fun readExact(count: Int): ByteArray = outgoing.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        val conn = PostgresDriver(PgConfig(), factory).openConnection()
        assertTrue(startupPayload.contains("standard_conforming_strings\u0000on\u0000"))
        conn.close()

        val forbiddenOptions = listOf(
            "-c standard_conforming_strings=off",
            "-cstandard_conforming_strings=off",
            "--standard_conforming_strings=off",
            "-c client_encoding=SQL_ASCII",
            "-c\\ standard_conforming_strings=off",
            "-nc bytea_output=escape",
            "-c standard\\_conforming\\_strings=off",
            "-c search_path=app -c DateStyle=SQL",
            "--USER=root"
        )
        for (opt in forbiddenOptions) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for options='$opt'") {
                PgConfig(extraParams = mapOf("options" to opt))
            }
            assertFailsWith<IllegalArgumentException>("Expected rejection for OPTIONS='$opt'") {
                PgConfig(extraParams = mapOf("OPTIONS" to opt))
            }
        }
        assertFailsWith<IllegalArgumentException> {
            PgConfig.fromUrl("postgresql://localhost/db?options=-c%20standard_conforming_strings=off")
        }

        val safe = PgConfig(extraParams = mapOf("options" to "-c search_path=app --work_mem=4MB -S 1024 -D /tmp/c/client_encoding=x"))
        assertEquals("-c search_path=app --work_mem=4MB -S 1024 -D /tmp/c/client_encoding=x", safe.extraParams["options"])
    }

    // --- P3-M57 ---

    @Test
    fun testSslAndSslModeReconciliationIsOrderIndependent() {
        val pairs = listOf(
            "ssl=true&sslmode=disable" to "sslmode=disable&ssl=true" to PgSslMode.REQUIRE,
            "ssl=true&sslmode=prefer" to "sslmode=prefer&ssl=true" to PgSslMode.REQUIRE,
            "ssl=true&sslmode=require" to "sslmode=require&ssl=true" to PgSslMode.REQUIRE,
            "ssl=true&sslmode=verify-ca" to "sslmode=verify-ca&ssl=true" to PgSslMode.VERIFY_CA,
            "ssl=true&sslmode=verify-full" to "sslmode=verify-full&ssl=true" to PgSslMode.VERIFY_FULL,
            "ssl=false&sslmode=disable" to "sslmode=disable&ssl=false" to PgSslMode.DISABLE,
            "ssl=false&sslmode=prefer" to "sslmode=prefer&ssl=false" to PgSslMode.PREFER,
            "ssl=false&sslmode=require" to "sslmode=require&ssl=false" to PgSslMode.REQUIRE,
            "ssl=false&sslmode=verify-full" to "sslmode=verify-full&ssl=false" to PgSslMode.VERIFY_FULL
        )
        for ((orders, expected) in pairs) {
            val (first, second) = orders
            assertEquals(expected, PgConfig.fromUrl("postgresql://localhost/db?$first").sslMode, first)
            assertEquals(expected, PgConfig.fromUrl("postgresql://localhost/db?$second").sslMode, second)
        }
        assertEquals(PgSslMode.REQUIRE, PgConfig.fromUrl("postgresql://localhost/db?ssl=true").sslMode)
        assertEquals(PgSslMode.DISABLE, PgConfig.fromUrl("postgresql://localhost/db?ssl=false").sslMode)
    }

    // --- P3-M58 ---

    @Test
    fun testUnsupportedSecurityAndRoutingLibpqParamsFailClosedWithoutEchoingValues() {
        val secret = "SensitiveMarker12345"
        val unsupported = listOf(
            "hostaddr",
            "sslnegotiation",
            "target_session_attrs",
            "service",
            "passfile",
            "krbsrvname",
            "sslcompression",
            "sslcrldir",
            "require_auth",
            "requirepeer",
            "sslminprotocolversion",
            "sslmaxprotocolversion",
            "sslkeylogfile"
        )
        for (param in unsupported) {
            val ex = assertFailsWith<IllegalArgumentException>("Expected rejection for $param") {
                PgConfig.fromUrl("postgresql://localhost/db?$param=$secret")
            }
            assertFalse(ex.message.orEmpty().contains(secret), "Error for $param echoed value")
        }
    }

    // --- P3-M59 ---

    @Test
    fun testPlaceholderRewriterOperandVsOperatorPosition() {
        assertEquals("SELECT $1||'x'", rewriteQuestionMarksToDollarParams("SELECT ?||'x'"))
        assertEquals("SELECT $1||$2", rewriteQuestionMarksToDollarParams("SELECT ?||?"))
        assertEquals("SELECT $1&$2", rewriteQuestionMarksToDollarParams("SELECT ?&?"))
        assertEquals("SELECT $1|$2", rewriteQuestionMarksToDollarParams("SELECT ?|?"))
        assertEquals("SELECT a || $1||'x'", rewriteQuestionMarksToDollarParams("SELECT a || ?||'x'"))
        assertEquals("SELECT ($1||'x')", rewriteQuestionMarksToDollarParams("SELECT (?||'x')"))
        assertEquals("WHERE x = $1||'x'", rewriteQuestionMarksToDollarParams("WHERE x = ?||'x'"))
        assertEquals(
            "SELECT CASE WHEN a THEN $1||'x' ELSE $2||'y' END",
            rewriteQuestionMarksToDollarParams("SELECT CASE WHEN a THEN ?||'x' ELSE ?||'y' END")
        )
        assertEquals("SELECT /* c */ $1||'x'", rewriteQuestionMarksToDollarParams("SELECT /* c */ ?||'x'"))
        assertEquals("$1||'x'", rewriteQuestionMarksToDollarParams("?||'x'"))
        assertEquals("SELECT DISTINCT $1||'x'", rewriteQuestionMarksToDollarParams("SELECT DISTINCT ?||'x'"))
        assertEquals("SELECT f(a, $1||'x')", rewriteQuestionMarksToDollarParams("SELECT f(a, ?||'x')"))

        // Operator position preserved
        assertEquals("SELECT data ?| ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT data ?| ARRAY['a']"))
        assertEquals("SELECT data ?& $1", rewriteQuestionMarksToDollarParams("SELECT data ?& ?"))
        assertEquals("SELECT $1 ?| ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT ? ?| ARRAY['a']"))
        assertEquals("SELECT (a || b)?|ARRAY['x']", rewriteQuestionMarksToDollarParams("SELECT (a || b)?|ARRAY['x']"))
        assertEquals("SELECT data /* c */ ?| ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT data /* c */ ?| ARRAY['a']"))
        assertEquals("SELECT $1?|ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT $1?|ARRAY['a']"))
        assertEquals("SELECT data->'k'?|ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT data->'k'?|ARRAY['a']"))
        assertEquals("SELECT \$tag\$foo\$tag\$?|ARRAY['a']", rewriteQuestionMarksToDollarParams("SELECT \$tag\$foo\$tag\$?|ARRAY['a']"))
    }

    // --- P3-M60 & P3-L37 (Crypto) ---

    @Test
    fun testScramSaltCapIterationBoundsSyntaxAndSuspendingPbkdf2() = runTest {
        val maxSalt = Base64.encode(ByteArray(ScramSha256Client.MAX_SALT_BYTES) { 1 })
        val okClient = ScramSha256Client("u", "p", nonceOverride = "clientNonce")
        assertTrue(okClient.processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=$maxSalt,i=4096").contains(",p="))

        val tooLongSalt = Base64.encode(ByteArray(ScramSha256Client.MAX_SALT_BYTES + 1) { 1 })
        assertFailsWith<IllegalArgumentException> {
            ScramSha256Client("u", "p", nonceOverride = "clientNonce")
                .processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=$tooLongSalt,i=4096")
        }
        val hugeSalt = "A".repeat(10_000)
        assertFailsWith<IllegalArgumentException> {
            ScramSha256Client("u", "p", nonceOverride = "clientNonce")
                .processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=$hugeSalt,i=4096")
        }

        // Default maxIterations is 100_000; configurable up to 1_000_000
        assertEquals(100_000, PgConfig().maxScramIterations)
        assertFailsWith<IllegalArgumentException> {
            ScramSha256Client("u", "p", nonceOverride = "clientNonce")
                .processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=AAAA,i=100001")
        }
        assertFailsWith<IllegalArgumentException> {
            ScramSha256Client("u", "p", nonceOverride = "clientNonce", maxIterations = 8192)
                .processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=AAAA,i=8193")
        }
        assertFailsWith<IllegalArgumentException> { PgConfig(maxScramIterations = 1000) }
        assertFailsWith<IllegalArgumentException> { PgConfig(maxScramIterations = 1_000_001) }
        val cfgIter = PgConfig.fromUrl("postgresql://localhost/db?max_scram_iterations=50000")
        assertEquals(50_000, cfgIter.maxScramIterations)
        assertFalse("max_scram_iterations" in cfgIter.extraParams)

        // Reject signed/leading-zero iteration counts and non-ASCII-ALPHA attribute keys
        for (badIter in listOf("+4096", "004096", "0", "-4096", "4096 ")) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for i=$badIter") {
                ScramSha256Client("u", "p", nonceOverride = "clientNonce")
                    .processServerFirstAndBuildClientFinal("r=clientNonceXYZ,s=AAAA,i=$badIter")
            }
        }
        for (badKey in listOf("1=foo", "_=foo", "\$=foo", "é=foo")) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for attr $badKey") {
                ScramSha256Client("u", "p", nonceOverride = "clientNonce")
                    .processServerFirstAndBuildClientFinal("$badKey,r=clientNonceXYZ,s=AAAA,i=4096")
            }
        }

        // Suspending PBKDF2 matches sync output and respects cancellation
        val syncOut = PgCrypto.pbkdf2HmacSha256("password".encodeToByteArray(), "salt".encodeToByteArray(), 4096)
        val suspOut = PgCrypto.pbkdf2HmacSha256Suspending("password".encodeToByteArray(), "salt".encodeToByteArray(), 4096)
        assertContentEquals(syncOut, suspOut)

        var started = false
        var completed = false
        var cancelled = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            started = true
            try {
                PgCrypto.pbkdf2HmacSha256Suspending("password".encodeToByteArray(), "salt".encodeToByteArray(), 100_000)
                completed = true
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        assertTrue(started)
        assertFalse(completed)
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertFalse(completed)
    }

    // --- P3-L29 ---

    @Test
    fun testPgConfigUrlParsingAndRoundTripEdgeCases() {
        // Multi-host rejected
        for (url in listOf(
            "postgresql://host1,host2/db",
            "postgresql://host1:5432,host2:5433/db",
            "postgresql://[::1],[::2]/db",
            "postgresql:///db?host=host1,host2"
        )) {
            assertFailsWith<IllegalArgumentException>("Expected multi-host rejection for $url") {
                PgConfig.fromUrl(url)
            }
        }

        // Empty userinfo & port-only authority fall back to query params
        assertEquals("alice", PgConfig.fromUrl("postgresql://@localhost/db?user=alice").user)
        val pwOnly = PgConfig.fromUrl("postgresql://:pw@localhost/db?user=alice")
        assertEquals("alice", pwOnly.user)
        assertEquals("pw", pwOnly.password)
        val portOnly = PgConfig.fromUrl("postgresql://:5433/db?host=db.local")
        assertEquals("db.local", portOnly.host)
        assertEquals(5433, portOnly.port)

        // ?host=[::1] strips brackets
        assertEquals("::1", PgConfig.fromUrl("postgresql:///db?host=[::1]").host)
        assertFailsWith<IllegalArgumentException> { PgConfig.fromUrl("postgresql:///db?host=[::1") }
        assertFailsWith<IllegalArgumentException> { PgConfig.fromUrl("postgresql:///db?host=[]") }

        // Uppercase / mixed-case scheme accepted
        assertEquals("db.local", PgConfig.fromUrl("POSTGRESQL://db.local/mydb").host)
        assertEquals("mydb", PgConfig.fromUrl("Postgres://db.local/mydb").database)

        // Round-trip of IPv6 zone ID and reserved DB characters
        val original = PgConfig(host = "fe80::1%eth0", port = 5433, database = "a?b#c/d%e f")
        assertEquals("postgresql://[fe80::1%25eth0]:5433/a%3Fb%23c%2Fd%25e%20f", original.url)
        val reparsed = PgConfig.fromUrl(original.url)
        assertEquals("fe80::1%eth0", reparsed.host)
        assertEquals(5433, reparsed.port)
        assertEquals("a?b#c/d%e f", reparsed.database)
    }

    // --- P3-L31 ---

    @Test
    fun testCopyToStdoutThrowsUnsupportedWithoutSilentlyDiscarding() = runTest {
        val (factory, _, isClosed) = newMockFactory { type, _, out ->
            if (type == 'Q') {
                out.writeBackendFrame('H') { writeByte(0); writeShort(0) }
                out.writeBackendFrame('d') { writeString("row1\n") }
                out.writeBackendFrame('c')
                out.writeBackendFrame('C') { writeCString("COPY 1") }
                out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
            }
        }
        val conn = PostgresDriver(PgConfig(), factory).openConnection()
        val ex = assertFailsWith<SqlException> {
            conn.execute("COPY t TO STDOUT")
        }
        assertTrue(ex.message.orEmpty().contains("COPY TO STDOUT", ignoreCase = true))
        assertFalse(conn.isClosed)
        assertFalse(isClosed())
        conn.close()
    }

    // --- P3-L32 ---

    @Test
    fun testEncodingErrorsKeepConnectionHealthyAndAutocommitBatchSignalsPartialSuccess() = runTest {
        var chunkExecutions = 0
        val (factory, _, isClosed) = newMockFactory { type, _, out ->
            when (type) {
                'P' -> out.writeBackendFrame('1')
                'B' -> out.writeBackendFrame('2')
                'E' -> {
                    chunkExecutions++
                    if (chunkExecutions <= 2) {
                        out.writeBackendFrame('C') { writeCString("INSERT 0 1") }
                    } else {
                        out.writeError("23505", "duplicate key")
                    }
                }
                'S' -> out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
            }
        }
        val conn = PostgresDriver(PgConfig(), factory).openConnection()

        // NUL in SQL fails client-side without tearing down healthy connection
        assertFailsWith<IllegalArgumentException> { conn.execute("SELECT 'a\u0000b'") }
        assertFalse(conn.isClosed)
        assertFalse(isClosed())
        assertTrue(conn.isValid())

        val badStmt = conn.prepareStatement("SELECT 1\u0000")
        assertFailsWith<IllegalArgumentException> { badStmt.executeUpdate() }
        assertFalse(conn.isClosed)
        badStmt.addBatch()
        assertFailsWith<IllegalArgumentException> { badStmt.executeBatch() }
        assertFalse(conn.isClosed)
        badStmt.close()

        // Multi-chunk batch in autocommit failing on chunk 2 throws PgBatchUpdateException
        val batchStmt = conn.prepareStatement("INSERT INTO sample(body) VALUES (?)")
        val payload = "x".repeat(30 * 1024)
        repeat(3) {
            batchStmt.set(1, payload, SampleTable.body.columnType)
            batchStmt.addBatch()
        }
        val batchEx = assertFailsWith<PgBatchUpdateException> {
            batchStmt.executeBatch()
        }
        assertContentEquals(intArrayOf(1, 1), batchEx.completedUpdateCounts)
        assertEquals("23505", batchEx.sqlState)
        assertFalse(conn.isClosed)
        batchStmt.close()
        conn.close()
    }

    // --- P3-L33 ---

    @Test
    fun testDecodePgArrayRejectsMalformedDimensionsEmptyUnquotedAndSpecialChars() {
        assertEquals(listOf("a", "b"), PgTypeCodec.decodePgArray("[1:2]={a,b}", PgTypeCodec.OID_TEXT))
        assertEquals(listOf(listOf(1), listOf(2)), PgTypeCodec.decodePgArray("[-1:0][1:1]={{1},{2}}", PgTypeCodec.OID_INT4))
        assertEquals(listOf(""), PgTypeCodec.decodePgArray("{\"\"}", PgTypeCodec.OID_TEXT))
        assertEquals(emptyList(), PgTypeCodec.decodePgArray("{}", PgTypeCodec.OID_TEXT))

        for (bad in listOf(
            "{1,}",
            "{,1}",
            "{1,,2}",
            "[garbage={1}",
            "[garbage]={1}",
            "[1:2]{1}",
            "[a:b]={1}",
            "[1:2:3]={1}",
            "[]={1}",
            "{a{b}",
            "{a\"b}",
            "{a\\b}"
        )) {
            assertFailsWith<PgProtocolException>("Expected rejection for array '$bad'") {
                PgTypeCodec.decodePgArray(bad, PgTypeCodec.OID_TEXT)
            }
        }
    }

    // --- P3-L34 ---

    @Test
    fun testMd5AuthRejectedOverNonTlsUnlessOptedInOrOverTls() = runTest {
        val salt = byteArrayOf(1, 2, 3, 4)

        fun md5Factory(allowSsl: Boolean = false): Pair<PgTransportFactory, () -> Pair<Boolean, Boolean>> {
            var sentPassword = false
            var closed = false
            val factory = object : PgTransportFactory {
                override suspend fun connect(host: String, port: Int): PgTransport {
                    return object : PgTransport {
                        private val incoming = Buffer()
                        private val outgoing = Buffer()
                        private var startupDone = false
                        override suspend fun write(bytes: ByteArray) {
                            if (allowSsl && bytes.contentEquals(PgWireCodec.encodeSslRequest())) {
                                outgoing.writeByte('S'.code.toByte())
                            } else {
                                incoming.write(bytes)
                            }
                        }
                        override suspend fun flush() {
                            while (incoming.size > 0) {
                                if (!startupDone) {
                                    val len = incoming.readInt()
                                    incoming.skip((len - 4).toLong())
                                    startupDone = true
                                    outgoing.writeBackendFrame('R') { writeInt(5); write(salt) }
                                } else {
                                    val type = incoming.readByte().toInt().toChar()
                                    val len = incoming.readInt()
                                    if (len > 4) incoming.skip((len - 4).toLong())
                                    if (type == 'p') {
                                        sentPassword = true
                                        outgoing.writeAuthOkAndReady()
                                    }
                                }
                            }
                        }
                        override suspend fun readExact(count: Int): ByteArray = outgoing.readByteArray(count)
                        override suspend fun close() { closed = true }
                        override suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport = this
                    }
                }
            }
            return factory to { sentPassword to closed }
        }

        val (defaultFactory, defaultState) = md5Factory()
        assertFailsWith<SqlException> {
            PostgresDriver(PgConfig(user = "alice", password = "pw"), defaultFactory).openConnection()
        }
        assertFalse(defaultState().first)
        assertTrue(defaultState().second)

        val (optInFactory, optInState) = md5Factory()
        val optInConn = PostgresDriver(PgConfig(user = "alice", password = "pw", allowMd5Auth = true), optInFactory).openConnection()
        assertTrue(optInState().first)
        optInConn.close()

        val urlCfg = PgConfig.fromUrl("postgresql://localhost/db?allow_md5_auth=true")
        assertTrue(urlCfg.allowMd5Auth)
        assertFalse("allow_md5_auth" in urlCfg.extraParams)

        val (tlsFactory, tlsState) = md5Factory(allowSsl = true)
        val tlsConn = PostgresDriver(
            PgConfig(user = "alice", password = "pw", sslMode = PgSslMode.REQUIRE, allowMd5Auth = false),
            tlsFactory
        ).openConnection()
        assertTrue(tlsState().first)
        tlsConn.close()
    }

    // --- P3-L35 ---

    @Test
    fun testPreAuthMessagesNonZeroFormatCodeAndAbortedCommit() = runTest {
        // ParameterStatus before AuthenticationOk
        val preAuthParamFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer().apply {
                    writeBackendFrame('S') { writeCString("server_version"); writeCString("16.0") }
                }
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        assertFailsWith<PgProtocolException> {
            PostgresDriver(PgConfig(), preAuthParamFactory).openConnection()
        }

        // BackendKeyData before AuthenticationOk
        val preAuthKeyFactory = object : PgTransportFactory {
            override suspend fun connect(host: String, port: Int): PgTransport = object : PgTransport {
                private val out = Buffer().apply {
                    writeBackendFrame('K') { writeInt(1); writeInt(2) }
                }
                override suspend fun write(bytes: ByteArray) = Unit
                override suspend fun flush() = Unit
                override suspend fun readExact(count: Int): ByteArray = out.readByteArray(count)
                override suspend fun close() = Unit
            }
        }
        assertFailsWith<PgProtocolException> {
            PostgresDriver(PgConfig(), preAuthKeyFactory).openConnection()
        }

        // Non-zero formatCode in RowDescription
        val (binFactory, _, isBinClosed) = newMockFactory { type, _, out ->
            if (type == 'Q') {
                out.writeBackendFrame('T') {
                    writeShort(1)
                    writeField("x", PgTypeCodec.OID_INT4, formatCode = 1)
                }
                out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
            }
        }
        val binConn = PostgresDriver(PgConfig(), binFactory).openConnection()
        assertFailsWith<PgProtocolException> { binConn.execute("SELECT 1") }
        assertTrue(binConn.isClosed)
        assertTrue(isBinClosed())

        // commit() throws SqlException when server rolls back an aborted transaction
        val (txFactory, _, _) = newMockFactory { type, payload, out ->
            if (type == 'Q') {
                val sql = payload.decodeToString(0, payload.size - 1)
                when {
                    sql.startsWith("BEGIN") -> {
                        out.writeBackendFrame('C') { writeCString("BEGIN") }
                        out.writeBackendFrame('Z') { writeByte('T'.code.toByte()) }
                    }
                    sql == "FAIL" -> {
                        out.writeError("22012", "division by zero")
                        out.writeBackendFrame('Z') { writeByte('E'.code.toByte()) }
                    }
                    sql == "COMMIT" -> {
                        out.writeBackendFrame('C') { writeCString("ROLLBACK") }
                        out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
                    }
                }
            }
        }
        val txConn = PostgresDriver(PgConfig(), txFactory).openConnection()
        txConn.beginTransaction()
        assertFailsWith<PgSqlException> { txConn.execute("FAIL") }
        assertFailsWith<SqlException> { txConn.commit() }
        assertFalse(txConn.isInTransaction)
        assertFalse(txConn.isClosed)

        // commit() also throws when txStatus was 'T' (not 'E') but backend replied ROLLBACK
        txConn.beginTransaction()
        assertFailsWith<SqlException> { txConn.commit() }
        assertFalse(txConn.isInTransaction)
        assertFalse(txConn.isClosed)
        txConn.close()
    }

    // --- P3-L36 ---

    @Test
    fun testBigDecimalScientificNotationSpecialTemporalsAndAffectedRowsSaturation() = runTest {
        assertEquals("1E+200000", PgTypeCodec.encodeScalarText(BigDecimal("1E+200000")))
        assertEquals("1E-200000", PgTypeCodec.encodeScalarText(BigDecimal("1E-200000")))

        assertEquals("24:00:00", PgTypeCodec.decodeColumnText("24:00:00", PgTypeCodec.OID_TIME))
        assertEquals("24:00:00.000000", PgTypeCodec.decodeColumnText("24:00:00.000000", PgTypeCodec.OID_TIME))
        assertEquals(LocalDate(10000, 1, 1), PgTypeCodec.decodeColumnText("10000-01-01", PgTypeCodec.OID_DATE))
        assertEquals(
            LocalDateTime(10000, 1, 1, 12, 30, 45),
            PgTypeCodec.decodeColumnText("10000-01-01 12:30:45", PgTypeCodec.OID_TIMESTAMP)
        )
        assertEquals(
            OffsetDateTime(LocalDateTime(10000, 1, 1, 12, 30, 45), UtcOffset(hours = 2)),
            PgTypeCodec.decodeColumnText("10000-01-01 12:30:45+02", PgTypeCodec.OID_TIMESTAMPTZ)
        )

        assertEquals(Int.MAX_VALUE, PgTypeCodec.parseAffectedRows("UPDATE 3000000000"))
        assertEquals(Int.MAX_VALUE, PgTypeCodec.parseAffectedRows("UPDATE 99999999999999999999999"))
        assertEquals(0, PgTypeCodec.parseAffectedRows("BEGIN"))

        // Saturating sum across multiple CommandComplete frames
        val (factory, _, _) = newMockFactory { type, _, out ->
            if (type == 'Q') {
                out.writeBackendFrame('C') { writeCString("UPDATE 2000000000") }
                out.writeBackendFrame('C') { writeCString("UPDATE 2000000000") }
                out.writeBackendFrame('Z') { writeByte('I'.code.toByte()) }
            }
        }
        val conn = PostgresDriver(PgConfig(), factory).openConnection()
        assertEquals(Int.MAX_VALUE, conn.execute("MULTI_HUGE"))
        conn.close()
    }
}
