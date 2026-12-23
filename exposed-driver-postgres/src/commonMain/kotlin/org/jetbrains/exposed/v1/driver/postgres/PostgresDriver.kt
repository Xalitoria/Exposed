package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * Pure Kotlin Multiplatform PostgreSQL Wire Protocol v3.0 [SqlDriver].
 *
 * Implements the text-format wire protocol (SSL/TLS `SSLRequest` negotiation, Cleartext / MD5 / SCRAM-SHA-256
 * authentication state machine, Simple & Extended Query protocol with batched pipelining, `?` -> `$1..$N`
 * placeholder rewriting, OID & array type codecs, transactions, and savepoints) in `commonMain` with zero
 * `libpq` or JDBC dependencies. Underlying TCP/TLS sockets are provided by platform [PgTransport] backends
 * (see [PgSslMode] and [PgTransport] for platform support, including Native's lack of built-in TLS upgrade
 * and WebAssembly's requirement to register a [PgTransportFactory] via [PgTransportRegistry]).
 *
 * ### Notes & limitations
 * - Connections are **not pooled**; wrap this driver in `PooledSqlDriver` to pool connections.
 * - `SqlPreparedStatement.queryTimeoutSeconds` and `fetchSize` hints are currently ignored.
 * - `COPY` streaming, `LISTEN`/`NOTIFY`, binary wire formats, SCRAM channel binding, and SASLprep are not supported.
 */
class PostgresDriver(
    val config: PgConfig,
    private val transportFactory: PgTransportFactory = PgTransportRegistry.factory ?: defaultPgTransportFactory()
) : SqlDriver {

    constructor(url: String, transportFactory: PgTransportFactory = PgTransportRegistry.factory ?: defaultPgTransportFactory()) :
        this(PgConfig.fromUrl(url), transportFactory)

    private val closedFlag = AtomicBoolean(false)
    private val detectedVersionRef = AtomicReference("16.0" to Version.from("16.0"))

    override val url: String = config.url
    override val vendor: String = "postgresql"
    override val dialect: DatabaseDialect = PostgreSQLDialect()
    override val fullVersion: String get() = detectedVersionRef.load().first
    override val version: Version get() = detectedVersionRef.load().second
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.postgres()
    override val supportsAlterTableWithAddColumn: Boolean = true
    override val supportsAlterTableWithDropColumn: Boolean = true
    override val supportsMultipleResultSets: Boolean = false
    override val supportsSelectForUpdate: Boolean = true

    override suspend fun openConnection(): SqlConnection {
        check(!closedFlag.load()) { "PostgresDriver is closed" }
        val options = PgConnectOptions(
            connectTimeoutMs = config.connectTimeoutMs,
            socketTimeoutMs = config.socketTimeoutMs
        )
        val transport = try {
            transportFactory.connect(config.host, config.port, options)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SqlException) {
            throw e
        } catch (e: Exception) {
            throw SqlException(
                e.message ?: "Failed to connect to PostgreSQL at ${config.host}:${config.port}",
                e
            )
        }
        val conn = PgWireConnection(config, transport)
        if (closedFlag.load()) {
            withContext(NonCancellable) {
                runCatching { conn.close() }
            }
            throw IllegalStateException("PostgresDriver is closed")
        }
        try {
            conn.startup()
            conn.serverParams["server_version"]?.let { raw ->
                val current = detectedVersionRef.load()
                if (raw != current.first) {
                    val parsed = runCatching { Version.from(raw) }.getOrElse { current.second }
                    detectedVersionRef.store(raw to parsed)
                }
            }
            return conn
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { conn.close() }
            }
            throw t
        }
    }

    override suspend fun close() {
        closedFlag.store(true)
        // Individual connections are closed by callers or PooledSqlDriver
    }
}

internal class PgWireConnection(
    private val config: PgConfig,
    initialTransport: PgTransport
) : SqlConnection {

    private enum class AuthState {
        INITIAL,
        CLEARTEXT_SENT,
        MD5_SENT,
        SCRAM_INITIAL_SENT,
        SCRAM_FINAL_SENT,
        SCRAM_VERIFIED,
        AUTHENTICATED
    }

    private enum class QueryMode {
        SIMPLE,
        EXTENDED_SINGLE,
        EXTENDED_BATCH_PIPELINED
    }

    companion object {
        internal const val MAX_SERVER_PARAMS = 256
        internal const val MAX_SERVER_PARAM_LENGTH = 16_384
        internal const val MAX_STARTUP_MESSAGES = 1024
        internal const val MAX_IGNORED_COPY_DATA_FRAMES = 4096
        internal const val BATCH_CHUNK_SIZE = 500
        internal const val BATCH_CHUNK_MAX_BYTES = 64 * 1024
    }

    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val brokenFlag = AtomicBoolean(false)
    private val transportRef = AtomicReference(initialTransport)
    private val txStatusRef = AtomicInt('I'.code)
    private var isTls: Boolean = false

    internal val serverParams = LinkedHashMap<String, String>()
    internal var processId: Int = 0
    internal var secretKey: Int = 0

    private fun currentTransport(): PgTransport = transportRef.load()

    override val isClosed: Boolean
        get() = closed.load()

    override val isInTransaction: Boolean
        get() {
            val status = txStatusRef.load().toChar()
            return status == 'T' || status == 'E'
        }

    override suspend fun isValid(): Boolean = !isClosed && !isInTransaction && !brokenFlag.load()

    private fun recordServerParam(name: String, value: String) {
        if (name !in serverParams && serverParams.size >= MAX_SERVER_PARAMS) {
            throw PgProtocolException("PostgreSQL server exceeded maximum of $MAX_SERVER_PARAMS ParameterStatus entries")
        }
        if (name.length > MAX_SERVER_PARAM_LENGTH || value.length > MAX_SERVER_PARAM_LENGTH) {
            throw PgProtocolException("PostgreSQL ParameterStatus entry exceeds maximum length of $MAX_SERVER_PARAM_LENGTH")
        }
        serverParams[name] = value
    }

    internal suspend fun startup() = mutex.withLock {
        var scram: ScramSha256Client? = null
        val performStartup: suspend () -> Unit = {
            // Optional SSL/TLS negotiation (PostgreSQL SSLRequest before StartupMessage)
            if (config.sslMode != PgSslMode.DISABLE) {
                val initial = currentTransport()
                initial.write(PgWireCodec.encodeSslRequest())
                initial.flush()
                val sslResponse = initial.readExact(1)[0]
                when ((sslResponse.toInt() and 0xFF).toChar()) {
                    'S' -> {
                        val upgraded = initial.upgradeToTls(config.host, config.sslMode)
                        transportRef.store(upgraded)
                        isTls = true
                    }
                    'N' -> {
                        if (config.sslMode != PgSslMode.PREFER) {
                            throw SqlException(
                                "PostgreSQL server rejected SSL/TLS connection (required by sslMode=${config.sslMode})"
                            )
                        }
                    }
                    else -> {
                        throw PgProtocolException(
                            "Unexpected response to PostgreSQL SSLRequest: 0x${(sslResponse.toInt() and 0xFF).toString(16)}"
                        )
                    }
                }
            }

            // Enable read buffering only after SSLRequest completes to guard against CVE-2021-23222.
            val activeTransport = currentTransport()
            activeTransport.enableReadBuffering()

            val params = LinkedHashMap<String, String>().apply {
                for ((k, v) in config.extraParams) {
                    if (k.lowercase() !in PgConfig.PROTECTED_STARTUP_PARAMS) {
                        put(k, v)
                    }
                }
                put("client_encoding", "UTF8")
                put("DateStyle", "ISO")
                put("bytea_output", "hex")
                put("standard_conforming_strings", "on")
                put("application_name", config.applicationName)
            }
            activeTransport.write(PgWireCodec.encodeStartup(config.user, config.database, params))
            activeTransport.flush()

            var authState = AuthState.INITIAL
            var startupMessages = 0

            while (true) {
                if (++startupMessages > MAX_STARTUP_MESSAGES) {
                    throw PgProtocolException("PostgreSQL startup exceeded maximum of $MAX_STARTUP_MESSAGES messages")
                }
                when (val msg = PgWireCodec.readBackendMessage(activeTransport)) {
                    is PgBackendMessage.AuthenticationOk -> {
                        when (authState) {
                            AuthState.INITIAL,
                            AuthState.CLEARTEXT_SENT,
                            AuthState.MD5_SENT,
                            AuthState.SCRAM_VERIFIED -> authState = AuthState.AUTHENTICATED
                            AuthState.SCRAM_INITIAL_SENT,
                            AuthState.SCRAM_FINAL_SENT -> throw PgProtocolException(
                                "PostgreSQL server sent AuthenticationOk before completing SCRAM-SHA-256 server verification"
                            )
                            AuthState.AUTHENTICATED -> throw PgProtocolException(
                                "Duplicate AuthenticationOk received from PostgreSQL server"
                            )
                        }
                    }
                    is PgBackendMessage.AuthenticationCleartextPassword -> {
                        if (authState != AuthState.INITIAL) {
                            throw PgProtocolException(
                                "Unexpected AuthenticationCleartextPassword in auth state $authState (possible downgrade attack)"
                            )
                        }
                        if (!isTls && !config.allowCleartextAuth) {
                            markBrokenAndCloseTransport()
                            throw SqlException(
                                "Server requested cleartext password authentication over a non-TLS connection. " +
                                    "Enable TLS (sslmode=verify-full) or set allowCleartextAuth=true only for trusted local networks."
                            )
                        }
                        authState = AuthState.CLEARTEXT_SENT
                        activeTransport.write(PgWireCodec.encodePasswordMessage(config.password))
                        activeTransport.flush()
                    }
                    is PgBackendMessage.AuthenticationMD5Password -> {
                        if (authState != AuthState.INITIAL) {
                            throw PgProtocolException(
                                "Unexpected AuthenticationMD5Password in auth state $authState (possible downgrade attack)"
                            )
                        }
                        if (!isTls && !config.allowMd5Auth) {
                            markBrokenAndCloseTransport()
                            throw SqlException(
                                "Server requested MD5 password authentication over a non-TLS connection. " +
                                    "Enable TLS (sslmode=verify-full) or set allowMd5Auth=true only for trusted local networks."
                            )
                        }
                        authState = AuthState.MD5_SENT
                        val response = PgCrypto.pgMd5Password(config.user, config.password, msg.salt)
                        activeTransport.write(PgWireCodec.encodePasswordMessage(response))
                        activeTransport.flush()
                    }
                    is PgBackendMessage.AuthenticationSASL -> {
                        if (authState != AuthState.INITIAL) {
                            throw PgProtocolException("Unexpected AuthenticationSASL in auth state $authState")
                        }
                        if ("SCRAM-SHA-256" !in msg.mechanisms) {
                            throw SqlException("Unsupported PostgreSQL SASL mechanisms: ${msg.mechanisms}")
                        }
                        val client = ScramSha256Client(
                            config.user,
                            config.password,
                            maxIterations = config.maxScramIterations
                        )
                        scram = client
                        authState = AuthState.SCRAM_INITIAL_SENT
                        activeTransport.write(
                            PgWireCodec.encodeSaslInitialResponse("SCRAM-SHA-256", client.clientFirstMessage())
                        )
                        activeTransport.flush()
                    }
                    is PgBackendMessage.AuthenticationSASLContinue -> {
                        if (authState != AuthState.SCRAM_INITIAL_SENT) {
                            throw PgProtocolException("Unexpected AuthenticationSASLContinue in auth state $authState")
                        }
                        val client = scram ?: throw PgProtocolException("Missing SCRAM client state")
                        val clientFinal = client.processServerFirstAndBuildClientFinalSuspending(msg.data)
                        authState = AuthState.SCRAM_FINAL_SENT
                        activeTransport.write(PgWireCodec.encodeSaslResponse(clientFinal))
                        activeTransport.flush()
                    }
                    is PgBackendMessage.AuthenticationSASLFinal -> {
                        if (authState != AuthState.SCRAM_FINAL_SENT) {
                            throw PgProtocolException("Unexpected AuthenticationSASLFinal in auth state $authState")
                        }
                        val client = scram ?: throw PgProtocolException("Missing SCRAM client state")
                        client.verifyServerFinal(msg.data)
                        authState = AuthState.SCRAM_VERIFIED
                    }
                    is PgBackendMessage.AuthenticationUnsupported -> {
                        throw SqlException(
                            "Unsupported PostgreSQL authentication method requested by server (auth code=${msg.code})"
                        )
                    }
                    is PgBackendMessage.ParameterStatus -> {
                        if (authState != AuthState.AUTHENTICATED) {
                            throw PgProtocolException(
                                "PostgreSQL server sent ParameterStatus before completing authentication (state=$authState)"
                            )
                        }
                        recordServerParam(msg.name, msg.value)
                    }
                    is PgBackendMessage.BackendKeyData -> {
                        if (authState != AuthState.AUTHENTICATED) {
                            throw PgProtocolException(
                                "PostgreSQL server sent BackendKeyData before completing authentication (state=$authState)"
                            )
                        }
                        processId = msg.processId
                        secretKey = msg.secretKey
                    }
                    is PgBackendMessage.ReadyForQuery -> {
                        if (authState != AuthState.AUTHENTICATED) {
                            throw PgProtocolException(
                                "PostgreSQL server sent ReadyForQuery before completing authentication (state=$authState)"
                            )
                        }
                        txStatusRef.store(msg.status.code)
                        break
                    }
                    is PgBackendMessage.ErrorResponse -> {
                        throw PgSqlException(msg)
                    }
                    is PgBackendMessage.NoticeResponse -> Unit
                    else -> Unit
                }
            }
        }
        try {
            if (config.connectTimeoutMs > 0L) {
                withTimeout(config.connectTimeoutMs.milliseconds) {
                    performStartup()
                }
            } else {
                performStartup()
            }
        } catch (e: TimeoutCancellationException) {
            markBrokenAndCloseTransport()
            if (!currentCoroutineContext().isActive) throw e
            throw SqlException("PostgreSQL startup/authentication timed out after ${config.connectTimeoutMs}ms", e)
        } catch (e: CancellationException) {
            markBrokenAndCloseTransport()
            throw e
        } catch (e: SqlException) {
            markBrokenAndCloseTransport()
            throw e
        } catch (e: Exception) {
            markBrokenAndCloseTransport()
            throw SqlException(e.message ?: "PostgreSQL startup/authentication failed", e)
        } catch (t: Throwable) {
            markBrokenAndCloseTransport()
            throw t
        } finally {
            scram?.clear()
        }
    }

    internal suspend fun executeSimple(sql: String): PgQueryOutput = executeSimpleInternal(sql).second

    private suspend fun executeSimpleInternal(sql: String): Pair<Boolean, PgQueryOutput> = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        val wasAborted = txStatusRef.load().toChar() == 'E'
        val queryFrame = PgWireCodec.encodeSimpleQuery(sql)
        val out = try {
            val t = currentTransport()
            t.write(queryFrame)
            t.flush()
            readUntilReady(mode = QueryMode.SIMPLE, expectDescribe = true)
        } catch (e: PgSqlException) {
            if (e.isFatal) {
                markBrokenAndCloseTransport()
            }
            throw e
        } catch (e: CancellationException) {
            markBrokenAndCloseTransport()
            throw e
        } catch (e: SqlException) {
            markBrokenAndCloseTransport()
            throw e
        } catch (e: Exception) {
            markBrokenAndCloseTransport()
            throw SqlException(e.message ?: "PostgreSQL query execution failed", e)
        } catch (t: Throwable) {
            markBrokenAndCloseTransport()
            throw t
        }
        if (out.copyOutEncountered) {
            throw SqlException("COPY TO STDOUT is not supported")
        }
        return@withLock wasAborted to out
    }

    internal suspend fun executeExtended(
        sql: String,
        params: List<ByteArray?>,
        describeRows: Boolean = true,
        alreadyRewritten: Boolean = false
    ): PgQueryOutput = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        val pgSql = if (alreadyRewritten) sql else rewriteQuestionMarksToDollarParams(sql)
        val parseFrame = PgWireCodec.encodeParse("", pgSql)
        val bindFrame = PgWireCodec.encodeBind("", "", params)
        val describeFrame = if (describeRows) PgWireCodec.encodeDescribe('P', "") else null
        val executeFrame = PgWireCodec.encodeExecute("", 0)
        val syncFrame = PgWireCodec.encodeSync()
        val out = try {
            val t = currentTransport()
            t.write(parseFrame)
            t.write(bindFrame)
            if (describeFrame != null) {
                t.write(describeFrame)
            }
            t.write(executeFrame)
            t.write(syncFrame)
            t.flush()
            readUntilReady(mode = QueryMode.EXTENDED_SINGLE, expectDescribe = describeRows)
        } catch (e: PgSqlException) {
            if (e.isFatal) {
                markBrokenAndCloseTransport()
            }
            throw e
        } catch (e: CancellationException) {
            markBrokenAndCloseTransport()
            throw e
        } catch (e: SqlException) {
            markBrokenAndCloseTransport()
            throw e
        } catch (e: Exception) {
            markBrokenAndCloseTransport()
            throw SqlException(e.message ?: "PostgreSQL extended query execution failed", e)
        } catch (t: Throwable) {
            markBrokenAndCloseTransport()
            throw t
        }
        if (out.copyOutEncountered) {
            throw SqlException("COPY TO STDOUT is not supported")
        }
        return@withLock out
    }

    internal suspend fun executeExtendedBatch(
        pgSql: String,
        batches: List<List<ByteArray?>>,
        returnKeys: Boolean
    ): Pair<IntArray, List<ListSqlRow>> = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        if (batches.isEmpty()) return@withLock IntArray(0) to emptyList()
        val parseFrame = PgWireCodec.encodeParse("", pgSql)
        val describeFrame = if (returnKeys) PgWireCodec.encodeDescribe('S', "") else null
        val executeFrame = PgWireCodec.encodeExecute("", 0)
        val syncFrame = PgWireCodec.encodeSync()
        val fixedOverhead = parseFrame.size.toLong() + (describeFrame?.size?.toLong() ?: 0L) + syncFrame.size.toLong()
        val wasInTransaction = isInTransaction
        val counts = IntArray(batches.size)
        val accumulatedRows = mutableListOf<ListSqlRow>()
        var pendingBind: ByteArray? = null
        var start = 0

        fun wrapPartialAutocommit(cause: Throwable): Throwable {
            if (cause !is Exception || cause is CancellationException || wasInTransaction || start == 0) return cause
            val sqlState = (cause as? SqlException)?.sqlState.orEmpty()
            return PgBatchUpdateException(
                completedUpdateCounts = counts.copyOf(start),
                message = "PostgreSQL batch execution failed at item ${start + 1} of ${batches.size}; " +
                    "the first $start item(s) already completed and were committed in autocommit mode" +
                    (cause.message?.let { ": $it" } ?: ""),
                cause = cause,
                sqlState = sqlState
            )
        }

        while (start < batches.size) {
            val chunkBinds = try {
                val binds = ArrayList<ByteArray>(minOf(BATCH_CHUNK_SIZE, batches.size - start))
                var chunkBytes = fixedOverhead
                while (binds.size < BATCH_CHUNK_SIZE && start + binds.size < batches.size) {
                    val idx = start + binds.size
                    val queued = pendingBind
                    val bindFrame = if (queued != null) {
                        pendingBind = null
                        queued
                    } else {
                        PgWireCodec.encodeBind("", "", batches[idx])
                    }
                    val itemBytes = bindFrame.size.toLong() + executeFrame.size.toLong()
                    if (binds.isNotEmpty() && chunkBytes + itemBytes > BATCH_CHUNK_MAX_BYTES.toLong()) {
                        pendingBind = bindFrame
                        break
                    }
                    binds.add(bindFrame)
                    chunkBytes += itemBytes
                }
                binds
            } catch (t: Throwable) {
                throw wrapPartialAutocommit(t)
            }

            val chunkLen = chunkBinds.size
            val mode = if (chunkLen > 1) QueryMode.EXTENDED_BATCH_PIPELINED else QueryMode.EXTENDED_SINGLE
            val chunkCounts = ArrayList<Int>(chunkLen)
            val out = try {
                val t = currentTransport()
                t.write(parseFrame)
                if (describeFrame != null) {
                    t.write(describeFrame)
                }
                for (bindFrame in chunkBinds) {
                    t.write(bindFrame)
                    t.write(executeFrame)
                }
                t.write(syncFrame)
                t.flush()
                readUntilReady(mode = mode, expectDescribe = returnKeys, commandCounts = chunkCounts)
            } catch (e: PgSqlException) {
                if (e.isFatal) {
                    markBrokenAndCloseTransport()
                }
                throw wrapPartialAutocommit(e)
            } catch (e: CancellationException) {
                markBrokenAndCloseTransport()
                throw e
            } catch (e: SqlException) {
                markBrokenAndCloseTransport()
                throw wrapPartialAutocommit(e)
            } catch (e: Exception) {
                markBrokenAndCloseTransport()
                throw wrapPartialAutocommit(SqlException(e.message ?: "PostgreSQL batch execution failed", e))
            } catch (t: Throwable) {
                markBrokenAndCloseTransport()
                throw t
            }
            if (out.copyOutEncountered) {
                throw wrapPartialAutocommit(SqlException("COPY TO STDOUT is not supported"))
            }
            for (i in 0 until chunkLen) {
                counts[start + i] = chunkCounts.getOrElse(i) { 0 }
            }
            if (out.rows.isNotEmpty()) {
                accumulatedRows.addAll(out.rows)
            }
            start += chunkLen
        }
        return@withLock counts to accumulatedRows
    }

    private suspend fun markBrokenAndCloseTransport() {
        brokenFlag.store(true)
        closed.store(true)
        withContext(NonCancellable) {
            runCatching { transportRef.load().close() }
        }
    }

    private suspend fun readUntilReady(
        mode: QueryMode,
        expectDescribe: Boolean = true,
        commandCounts: MutableList<Int>? = null
    ): PgQueryOutput {
        var fields: List<PgFieldDescription> = emptyList()
        var colNames: List<String> = emptyList()
        var colIndexMap: Map<String, Int> = emptyMap()
        val rows = mutableListOf<ListSqlRow>()
        var affectedRows = 0
        var lastCommandTag: String? = null
        var firstError: PgBackendMessage.ErrorResponse? = null
        var copyAborted = false
        var inCopyOut = false
        var sawCopyOut = false
        var ignoredCopyDataFrames = 0
        val t = currentTransport()

        while (true) {
            when (val msg = PgWireCodec.readBackendMessage(t)) {
                is PgBackendMessage.RowDescription -> {
                    for (field in msg.fields) {
                        if (field.formatCode != 0.toShort()) {
                            markBrokenAndCloseTransport()
                            throw PgProtocolException(
                                "Unsupported non-text PostgreSQL result format code ${field.formatCode} for column '${field.name}'"
                            )
                        }
                    }
                    fields = msg.fields
                    colNames = fields.map { it.name }
                    colIndexMap = ListSqlRow.buildColumnIndexMap(colNames)
                }
                is PgBackendMessage.NoData -> {
                    fields = emptyList()
                    colNames = emptyList()
                    colIndexMap = emptyMap()
                }
                is PgBackendMessage.DataRow -> {
                    if (!expectDescribe && fields.isEmpty()) {
                        // Caller executed without requesting Describe/rows (e.g., executeUpdate with returnKeys=false)
                        continue
                    }
                    if (msg.columns.size != fields.size) {
                        markBrokenAndCloseTransport()
                        throw PgProtocolException(
                            "DataRow column count (${msg.columns.size}) does not match RowDescription field count (${fields.size})"
                        )
                    }
                    val values = msg.columns.mapIndexed { idx, rawBytes ->
                        PgTypeCodec.decodeColumn(rawBytes, fields[idx].dataTypeOid)
                    }
                    rows.add(ListSqlRow(colNames, values, colIndexMap))
                }
                is PgBackendMessage.CommandComplete -> {
                    lastCommandTag = msg.tag
                    val count = PgTypeCodec.parseAffectedRows(msg.tag)
                    affectedRows = if (count >= Int.MAX_VALUE - affectedRows) Int.MAX_VALUE else affectedRows + count
                    commandCounts?.add(count)
                }
                is PgBackendMessage.EmptyQueryResponse -> {
                    commandCounts?.add(0)
                }
                is PgBackendMessage.ReadyForQuery -> {
                    txStatusRef.store(msg.status.code)
                    firstError?.let { throw PgSqlException(it) }
                    if (inCopyOut) {
                        markBrokenAndCloseTransport()
                        throw PgProtocolException(
                            "PostgreSQL server sent ReadyForQuery without CopyDone during COPY TO STDOUT"
                        )
                    }
                    return PgQueryOutput(
                        rows = rows,
                        affectedRows = affectedRows,
                        lastCommandTag = lastCommandTag,
                        copyOutEncountered = sawCopyOut
                    )
                }
                is PgBackendMessage.ErrorResponse -> {
                    val isFatal = msg.severity.equals("FATAL", ignoreCase = true) ||
                        msg.severity.equals("PANIC", ignoreCase = true)
                    if (isFatal) {
                        markBrokenAndCloseTransport()
                        throw PgSqlException(msg, isFatal = true)
                    }
                    if (firstError == null) {
                        firstError = msg
                    }
                }
                is PgBackendMessage.CopyBothResponse -> {
                    markBrokenAndCloseTransport()
                    throw PgProtocolException("PostgreSQL COPY BOTH is not supported")
                }
                is PgBackendMessage.CopyInResponse -> {
                    if (mode == QueryMode.EXTENDED_BATCH_PIPELINED) {
                        markBrokenAndCloseTransport()
                        throw PgProtocolException("COPY FROM STDIN is not supported in pipelined batch execution")
                    }
                    if (copyAborted) {
                        markBrokenAndCloseTransport()
                        throw PgProtocolException("Repeated PostgreSQL COPY-IN response received within a single query")
                    }
                    copyAborted = true
                    t.write(PgWireCodec.encodeCopyFail("COPY FROM STDIN is not supported"))
                    if (mode == QueryMode.EXTENDED_SINGLE) {
                        // Per PG v3.0 wire protocol, the backend discards Sync received while in copy-in mode,
                        // so a fresh Sync must follow CopyFail to prompt ReadyForQuery after ErrorResponse.
                        t.write(PgWireCodec.encodeSync())
                    }
                    t.flush()
                }
                is PgBackendMessage.CopyOutResponse -> {
                    if (inCopyOut) {
                        markBrokenAndCloseTransport()
                        throw PgProtocolException("Repeated PostgreSQL CopyOutResponse received within a single query")
                    }
                    inCopyOut = true
                    sawCopyOut = true
                }
                is PgBackendMessage.ParameterStatus -> {
                    recordServerParam(msg.name, msg.value)
                }
                is PgBackendMessage.Unknown -> {
                    when (msg.type) {
                        'd' -> {
                            if (++ignoredCopyDataFrames > MAX_IGNORED_COPY_DATA_FRAMES) {
                                markBrokenAndCloseTransport()
                                throw PgProtocolException(
                                    "Exceeded maximum ignored PostgreSQL CopyData frames ($MAX_IGNORED_COPY_DATA_FRAMES) for unsupported COPY TO STDOUT"
                                )
                            }
                        }
                        'c' -> inCopyOut = false
                    }
                }
                is PgBackendMessage.ParseComplete,
                is PgBackendMessage.BindComplete,
                is PgBackendMessage.CloseComplete,
                is PgBackendMessage.ParameterDescription,
                is PgBackendMessage.NoticeResponse -> Unit
                else -> Unit
            }
        }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!isClosed) { "PostgreSQL connection is closed" }
        return PgWirePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        return executeSimple(sql).affectedRows
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        val parts = mutableListOf("BEGIN")
        if (isolation != IsolationLevel.NONE) {
            parts.add("ISOLATION LEVEL ${isolation.sqlName}")
        }
        if (readOnly) {
            parts.add("READ ONLY")
        }
        executeSimple(parts.joinToString(" "))
    }

    override suspend fun commit() {
        val (wasAborted, out) = executeSimpleInternal("COMMIT")
        if (wasAborted || out.lastCommandTag?.trim().equals("ROLLBACK", ignoreCase = true)) {
            throw SqlException(
                "PostgreSQL transaction was aborted and rolled back instead of committed",
                sqlState = if (wasAborted) "25P02" else "40000"
            )
        }
    }

    override suspend fun rollback() {
        executeSimple("ROLLBACK")
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        executeSimple("SAVEPOINT ${quotePgIdentifier(name)}")
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        executeSimple("ROLLBACK TO SAVEPOINT ${quotePgIdentifier(savepoint.name)}")
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        executeSimple("RELEASE SAVEPOINT ${quotePgIdentifier(savepoint.name)}")
    }

    override suspend fun listTables(schema: String?): List<String> {
        val out = if (schema != null) {
            executeExtended(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = ? AND table_type = 'BASE TABLE'",
                listOf(schema.encodeToByteArray())
            )
        } else {
            executeExtended(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = current_schema() AND table_type = 'BASE TABLE'",
                emptyList()
            )
        }
        return out.rows.mapNotNull { it.getString(1) }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val lowerName = tableName.lowercase()
        val hasCaseFallback = tableName != lowerName
        val out = when {
            !hasCaseFallback && schema != null -> executeExtended(
                "SELECT column_name, data_type, udt_name, is_nullable, column_default, " +
                    "character_maximum_length, numeric_precision, numeric_scale, is_identity, table_name " +
                    "FROM information_schema.columns " +
                    "WHERE table_schema = $1 AND table_name = $2 " +
                    "ORDER BY ordinal_position",
                listOf(schema.encodeToByteArray(), tableName.encodeToByteArray()),
                alreadyRewritten = true
            )
            !hasCaseFallback -> executeExtended(
                "SELECT column_name, data_type, udt_name, is_nullable, column_default, " +
                    "character_maximum_length, numeric_precision, numeric_scale, is_identity, table_name " +
                    "FROM information_schema.columns " +
                    "WHERE table_schema = current_schema() AND table_name = $1 " +
                    "ORDER BY ordinal_position",
                listOf(tableName.encodeToByteArray()),
                alreadyRewritten = true
            )
            schema != null -> executeExtended(
                "SELECT column_name, data_type, udt_name, is_nullable, column_default, " +
                    "character_maximum_length, numeric_precision, numeric_scale, is_identity, table_name " +
                    "FROM information_schema.columns " +
                    "WHERE table_schema = $1 AND (table_name = $2 OR table_name = $3) " +
                    "ORDER BY CASE WHEN table_name = $2 THEN 0 ELSE 1 END, ordinal_position",
                listOf(schema.encodeToByteArray(), tableName.encodeToByteArray(), lowerName.encodeToByteArray()),
                alreadyRewritten = true
            )
            else -> executeExtended(
                "SELECT column_name, data_type, udt_name, is_nullable, column_default, " +
                    "character_maximum_length, numeric_precision, numeric_scale, is_identity, table_name " +
                    "FROM information_schema.columns " +
                    "WHERE table_schema = current_schema() AND (table_name = $1 OR table_name = $2) " +
                    "ORDER BY CASE WHEN table_name = $1 THEN 0 ELSE 1 END, ordinal_position",
                listOf(tableName.encodeToByteArray(), lowerName.encodeToByteArray()),
                alreadyRewritten = true
            )
        }

        val matchedTableName = if (hasCaseFallback) out.rows.firstOrNull()?.getString(10) else null
        val matchedRows = if (matchedTableName != null) {
            out.rows.filter { it.getString(10) == matchedTableName }
        } else {
            out.rows
        }

        return matchedRows.map { row ->
            val colName = row.getString(1).orEmpty()
            val dataType = row.getString(2).orEmpty().uppercase()
            val udtName = row.getString(3).orEmpty().lowercase()
            val nullable = row.getString(4).equals("YES", ignoreCase = true)
            val defaultVal = row.getString(5)
            val maxLen = row.getObject(6, Int::class)
            val numPrecision = row.getObject(7, Int::class)
            val scale = row.getObject(8, Int::class)
            val isIdentity = row.getString(9).equals("YES", ignoreCase = true)
            val isSerial = defaultVal?.startsWith("nextval(", ignoreCase = true) == true
            val sqlTypeCode = mapPgUdtToSqlType(udtName, dataType)
            ColumnMetadata(
                name = colName,
                jdbcType = sqlTypeCode,
                sqlType = dataType,
                nullable = nullable,
                size = maxLen ?: numPrecision,
                scale = scale,
                autoIncrement = isSerial || isIdentity,
                defaultDbValue = defaultVal,
                comment = null
            )
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            if (mutex.tryLock()) {
                try {
                    val t = transportRef.load()
                    try {
                        t.write(PgWireCodec.encodeTerminate())
                        t.flush()
                    } catch (_: Throwable) {
                    }
                    try {
                        t.close()
                    } catch (_: Throwable) {
                    }
                } finally {
                    mutex.unlock()
                }
            } else {
                // Connection is actively blocked in I/O; close transport directly to unblock it without deadlocking.
                runCatching { transportRef.load().close() }
            }
        }
    }
}

internal fun quotePgIdentifier(name: String): String {
    require(name.isNotEmpty()) { "PostgreSQL identifier must not be empty" }
    require('\u0000' !in name) { "PostgreSQL identifier must not contain NUL byte" }
    return "\"${name.replace("\"", "\"\"")}\""
}

internal fun mapPgUdtToSqlType(udtName: String, dataTypeUpper: String): Int = when (udtName) {
    "int2" -> SqlTypes.SMALLINT
    "int4" -> SqlTypes.INTEGER
    "int8" -> SqlTypes.BIGINT
    "float4" -> SqlTypes.REAL
    "float8" -> SqlTypes.DOUBLE
    "numeric" -> SqlTypes.DECIMAL
    "bool" -> SqlTypes.BOOLEAN
    "bytea" -> SqlTypes.BLOB
    "bpchar" -> SqlTypes.CHAR
    "varchar", "text", "citext" -> SqlTypes.VARCHAR
    "date" -> SqlTypes.DATE
    "time", "timetz" -> SqlTypes.TIME
    "timestamp" -> SqlTypes.TIMESTAMP
    "timestamptz" -> SqlTypes.TIMESTAMP_WITH_TIMEZONE
    else -> when {
        udtName.startsWith("_") || dataTypeUpper == "ARRAY" -> SqlTypes.ARRAY
        dataTypeUpper == "SMALLINT" -> SqlTypes.SMALLINT
        dataTypeUpper == "INTEGER" -> SqlTypes.INTEGER
        dataTypeUpper == "BIGINT" -> SqlTypes.BIGINT
        dataTypeUpper == "BOOLEAN" -> SqlTypes.BOOLEAN
        dataTypeUpper == "BYTEA" -> SqlTypes.BLOB
        dataTypeUpper == "NUMERIC" || dataTypeUpper == "DECIMAL" -> SqlTypes.DECIMAL
        dataTypeUpper == "DOUBLE PRECISION" -> SqlTypes.DOUBLE
        dataTypeUpper == "REAL" -> SqlTypes.REAL
        dataTypeUpper.startsWith("CHARACTER VARYING") || dataTypeUpper == "TEXT" -> SqlTypes.VARCHAR
        dataTypeUpper == "CHARACTER" -> SqlTypes.CHAR
        else -> SqlTypes.OTHER
    }
}

internal data class PgQueryOutput(
    val rows: List<ListSqlRow>,
    val affectedRows: Int,
    val lastCommandTag: String? = null,
    val copyOutEncountered: Boolean = false
)

private class PgWirePreparedStatement(
    private val conn: PgWireConnection,
    sql: String,
    private val returnKeys: Boolean
) : SqlPreparedStatement {

    private val pgSql: String = rewriteQuestionMarksToDollarParams(sql)
    private val closed = AtomicBoolean(false)
    private val currentParams = LinkedHashMap<Int, ByteArray?>()
    private val batchParams = mutableListOf<List<ByteArray?>>()
    private var lastReturnedRows: List<ListSqlRow>? = null

    private fun checkOpen() {
        check(!closed.load()) { "PostgreSQL PreparedStatement is closed" }
        check(!conn.isClosed) { "PostgreSQL connection is closed" }
    }

    private fun validateParamIndex(index: Int) {
        require(index in 1..MAX_PARAM_INDEX) {
            "Parameter index must be in 1..$MAX_PARAM_INDEX, got $index"
        }
    }

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        checkOpen()
        validateParamIndex(index)
        currentParams[index] = PgTypeCodec.encodeParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        checkOpen()
        validateParamIndex(index)
        currentParams[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        checkOpen()
        validateParamIndex(index)
        currentParams[index] = PgTypeCodec.encodeParam(bytes)
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        checkOpen()
        validateParamIndex(index)
        val pgArrayLiteral = PgTypeCodec.encodeArrayLiteral(array.asList())
        currentParams[index] = pgArrayLiteral.encodeToByteArray()
    }

    private fun orderedParams(): List<ByteArray?> {
        if (currentParams.isEmpty()) return emptyList()
        val maxIdx = currentParams.keys.max()
        return List(maxIdx) { i -> currentParams[i + 1] }
    }

    override suspend fun executeQuery(): SqlResult {
        checkOpen()
        val out = conn.executeExtended(pgSql, orderedParams(), describeRows = true, alreadyRewritten = true)
        return ListSqlResult(out.rows)
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastReturnedRows = null
        val out = conn.executeExtended(pgSql, orderedParams(), describeRows = returnKeys, alreadyRewritten = true)
        if (out.rows.isNotEmpty()) {
            lastReturnedRows = out.rows
        }
        return out.affectedRows
    }

    override suspend fun addBatch() {
        checkOpen()
        batchParams.add(orderedParams())
        currentParams.clear()
    }

    override suspend fun executeBatch(): IntArray {
        checkOpen()
        lastReturnedRows = null
        val snapshot = batchParams.toList()
        batchParams.clear()
        val (counts, rows) = conn.executeExtendedBatch(pgSql, snapshot, returnKeys)
        if (rows.isNotEmpty()) {
            lastReturnedRows = rows
        }
        return counts
    }

    private companion object {
        const val MAX_PARAM_INDEX = 65535
    }

    override suspend fun generatedKeys(): SqlResult? {
        checkOpen()
        val rows = lastReturnedRows ?: return null
        return ListSqlResult(rows)
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        currentParams.clear()
        batchParams.clear()
        lastReturnedRows = null
    }
}

/**
 * Exception raised when a multi-chunk PostgreSQL batch fails after earlier chunks have already
 * completed and been committed in autocommit mode.
 */
class PgBatchUpdateException(
    val completedUpdateCounts: IntArray,
    message: String,
    cause: Throwable? = null,
    sqlState: String = (cause as? SqlException)?.sqlState.orEmpty()
) : SqlException(message = message, cause = cause, sqlState = sqlState)

/**
 * Exception raised when a PostgreSQL server returns an `ErrorResponse` (`'E'`) wire message.
 */
class PgSqlException internal constructor(
    error: PgBackendMessage.ErrorResponse,
    val isFatal: Boolean = error.severity.equals("FATAL", ignoreCase = true) ||
        error.severity.equals("PANIC", ignoreCase = true)
) : SqlException(
    message = buildString {
        append(error.severity).append(": ").append(error.message)
        if (error.sqlState.isNotEmpty()) append(" [SQLSTATE=").append(error.sqlState).append(']')
        error.detail?.let { append(" (Detail: ").append(it).append(')') }
        error.hint?.let { append(" (Hint: ").append(it).append(')') }
    },
    sqlState = error.sqlState
)
