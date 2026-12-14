package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import kotlin.concurrent.atomics.AtomicReference

/**
 * Pure Kotlin Multiplatform PostgreSQL Wire Protocol v3.0 [SqlDriver].
 *
 * Implements SSL/TLS negotiation (`SSLRequest`), strict Cleartext / MD5 / SCRAM-SHA-256
 * authentication state machine, Simple & Extended Query protocol
 * (`Parse`/`Bind`/`Describe`/`Execute`/`Sync`), `?` -> `$1..$N` placeholder rewriting,
 * OID & array type codecs, transactions, and savepoints completely in `commonMain`
 * with zero libpq or JDBC dependencies.
 */
class PostgresDriver(
    val config: PgConfig,
    private val transportFactory: PgTransportFactory = PgTransportRegistry.factory ?: defaultPgTransportFactory()
) : SqlDriver {

    constructor(url: String, transportFactory: PgTransportFactory = PgTransportRegistry.factory ?: defaultPgTransportFactory()) :
        this(PgConfig.fromUrl(url), transportFactory)

    private val detectedServerVersionRef = AtomicReference("16.0")

    override val url: String = config.url
    override val vendor: String = "postgresql"
    override val dialect: DatabaseDialect = PostgreSQLDialect()
    override val fullVersion: String get() = detectedServerVersionRef.load()
    override val version: Version get() = Version.from(detectedServerVersionRef.load())
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.postgres()
    override val supportsAlterTableWithAddColumn: Boolean = true
    override val supportsAlterTableWithDropColumn: Boolean = true
    override val supportsMultipleResultSets: Boolean = false
    override val supportsSelectForUpdate: Boolean = true

    override suspend fun openConnection(): SqlConnection {
        val options = PgConnectOptions(
            connectTimeoutMs = config.connectTimeoutMs,
            socketTimeoutMs = config.socketTimeoutMs
        )
        val transport = transportFactory.connect(config.host, config.port, options)
        val conn = PgWireConnection(config, transport)
        try {
            conn.startup()
            conn.serverParams["server_version"]?.let { detectedServerVersionRef.store(it) }
            return conn
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { conn.close() }
            }
            throw t
        }
    }

    override suspend fun close() {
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

    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private var transport: PgTransport = initialTransport

    internal val serverParams = LinkedHashMap<String, String>()
    internal var processId: Int = 0
    internal var secretKey: Int = 0
    internal var txStatus: Char = 'I' // I = idle, T = in tx, E = failed tx

    override val isClosed: Boolean
        get() = closed.load()

    override val isInTransaction: Boolean
        get() = txStatus == 'T' || txStatus == 'E'

    override suspend fun isValid(): Boolean = !isClosed && txStatus != 'E'

    internal suspend fun startup() = mutex.withLock {
        try {
            // Optional SSL/TLS negotiation (PostgreSQL SSLRequest before StartupMessage)
            if (config.sslMode != PgSslMode.DISABLE) {
                transport.write(PgWireCodec.encodeSslRequest())
                transport.flush()
                val sslResponse = transport.readExact(1)[0]
                when ((sslResponse.toInt() and 0xFF).toChar()) {
                    'S' -> {
                        transport = transport.upgradeToTls(config.host, config.sslMode)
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

            val params = LinkedHashMap<String, String>().apply {
                put("client_encoding", "UTF8")
                put("DateStyle", "ISO")
                put("bytea_output", "hex")
                put("application_name", config.applicationName)
                for ((k, v) in config.extraParams) {
                    if (k != "user" && k != "database") {
                        put(k, v)
                    }
                }
            }
            transport.write(PgWireCodec.encodeStartup(config.user, config.database, params))
            transport.flush()

            var authState = AuthState.INITIAL
            var scram: ScramSha256Client? = null

            while (true) {
                when (val msg = PgWireCodec.readBackendMessage(transport)) {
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
                        authState = AuthState.CLEARTEXT_SENT
                        transport.write(PgWireCodec.encodePasswordMessage(config.password))
                        transport.flush()
                    }
                    is PgBackendMessage.AuthenticationMD5Password -> {
                        if (authState != AuthState.INITIAL) {
                            throw PgProtocolException(
                                "Unexpected AuthenticationMD5Password in auth state $authState (possible downgrade attack)"
                            )
                        }
                        authState = AuthState.MD5_SENT
                        val response = PgCrypto.pgMd5Password(config.user, config.password, msg.salt)
                        transport.write(PgWireCodec.encodePasswordMessage(response))
                        transport.flush()
                    }
                    is PgBackendMessage.AuthenticationSASL -> {
                        if (authState != AuthState.INITIAL) {
                            throw PgProtocolException("Unexpected AuthenticationSASL in auth state $authState")
                        }
                        require("SCRAM-SHA-256" in msg.mechanisms) {
                            "Unsupported PostgreSQL SASL mechanisms: ${msg.mechanisms}"
                        }
                        val client = ScramSha256Client(config.user, config.password)
                        scram = client
                        authState = AuthState.SCRAM_INITIAL_SENT
                        transport.write(
                            PgWireCodec.encodeSaslInitialResponse("SCRAM-SHA-256", client.clientFirstMessage())
                        )
                        transport.flush()
                    }
                    is PgBackendMessage.AuthenticationSASLContinue -> {
                        if (authState != AuthState.SCRAM_INITIAL_SENT) {
                            throw PgProtocolException("Unexpected AuthenticationSASLContinue in auth state $authState")
                        }
                        val client = scram ?: throw PgProtocolException("Missing SCRAM client state")
                        val clientFinal = client.processServerFirstAndBuildClientFinal(msg.data)
                        authState = AuthState.SCRAM_FINAL_SENT
                        transport.write(PgWireCodec.encodeSaslResponse(clientFinal))
                        transport.flush()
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
                        serverParams[msg.name] = msg.value
                    }
                    is PgBackendMessage.BackendKeyData -> {
                        processId = msg.processId
                        secretKey = msg.secretKey
                    }
                    is PgBackendMessage.ReadyForQuery -> {
                        if (authState != AuthState.AUTHENTICATED) {
                            throw PgProtocolException(
                                "PostgreSQL server sent ReadyForQuery before completing authentication (state=$authState)"
                            )
                        }
                        txStatus = msg.status
                        return@withLock
                    }
                    is PgBackendMessage.ErrorResponse -> {
                        throw PgSqlException(msg)
                    }
                    is PgBackendMessage.NoticeResponse -> Unit
                    else -> Unit
                }
            }
        } catch (t: Throwable) {
            markBrokenAndCloseTransport()
            throw t
        }
    }

    internal suspend fun executeSimple(sql: String): PgQueryOutput = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        try {
            transport.write(PgWireCodec.encodeSimpleQuery(sql))
            transport.flush()
            return@withLock readUntilReady()
        } catch (e: PgSqlException) {
            if (e.isFatal) {
                markBrokenAndCloseTransport()
            }
            throw e
        } catch (t: Throwable) {
            markBrokenAndCloseTransport()
            throw t
        }
    }

    internal suspend fun executeExtended(sql: String, params: List<ByteArray?>): PgQueryOutput = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        val pgSql = rewriteQuestionMarksToDollarParams(sql)
        try {
            transport.write(PgWireCodec.encodeParse("", pgSql))
            transport.write(PgWireCodec.encodeBind("", "", params))
            transport.write(PgWireCodec.encodeDescribe('P', ""))
            transport.write(PgWireCodec.encodeExecute("", 0))
            transport.write(PgWireCodec.encodeSync())
            transport.flush()
            return@withLock readUntilReady()
        } catch (e: PgSqlException) {
            if (e.isFatal) {
                markBrokenAndCloseTransport()
            }
            throw e
        } catch (t: Throwable) {
            markBrokenAndCloseTransport()
            throw t
        }
    }

    private suspend fun markBrokenAndCloseTransport() {
        closed.store(true)
        withContext(NonCancellable) {
            runCatching { transport.close() }
        }
    }

    private suspend fun readUntilReady(): PgQueryOutput {
        var fields: List<PgFieldDescription> = emptyList()
        var colNames: List<String> = emptyList()
        val rows = mutableListOf<ListSqlRow>()
        var affectedRows = 0
        var firstError: PgBackendMessage.ErrorResponse? = null

        while (true) {
            when (val msg = PgWireCodec.readBackendMessage(transport)) {
                is PgBackendMessage.RowDescription -> {
                    fields = msg.fields
                    colNames = fields.map { it.name }
                }
                is PgBackendMessage.DataRow -> {
                    val values = msg.columns.mapIndexed { idx, rawBytes ->
                        val oid = fields.getOrNull(idx)?.dataTypeOid ?: PgTypeCodec.OID_TEXT
                        PgTypeCodec.decodeColumn(rawBytes, oid)
                    }
                    rows.add(ListSqlRow(colNames, values))
                }
                is PgBackendMessage.CommandComplete -> {
                    affectedRows = PgTypeCodec.parseAffectedRows(msg.tag)
                }
                is PgBackendMessage.ReadyForQuery -> {
                    txStatus = msg.status
                    firstError?.let { throw PgSqlException(it) }
                    return PgQueryOutput(rows, affectedRows)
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
                is PgBackendMessage.CopyInResponse,
                is PgBackendMessage.CopyBothResponse -> {
                    // Abort unsupported COPY FROM STDIN cleanly instead of hanging forever
                    transport.write(PgWireCodec.encodeCopyFail("COPY FROM STDIN is not supported"))
                    transport.write(PgWireCodec.encodeSync())
                    transport.flush()
                }
                is PgBackendMessage.ParameterStatus -> {
                    serverParams[msg.name] = msg.value
                }
                is PgBackendMessage.ParseComplete,
                is PgBackendMessage.BindComplete,
                is PgBackendMessage.CloseComplete,
                is PgBackendMessage.NoData,
                is PgBackendMessage.CopyOutResponse,
                is PgBackendMessage.ParameterDescription,
                is PgBackendMessage.EmptyQueryResponse,
                is PgBackendMessage.NoticeResponse -> Unit
                else -> Unit
            }
        }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!isClosed) { "PostgreSQL connection is closed" }
        return PgWirePreparedStatement(this, sql)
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
        executeSimple("COMMIT")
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
        suspend fun queryColumns(nameToMatch: String): PgQueryOutput {
            return if (schema != null) {
                executeExtended(
                    "SELECT column_name, data_type, udt_name, is_nullable, column_default, " +
                        "character_maximum_length, numeric_precision, numeric_scale, is_identity " +
                        "FROM information_schema.columns " +
                        "WHERE table_schema = ? AND table_name = ? " +
                        "ORDER BY ordinal_position",
                    listOf(schema.encodeToByteArray(), nameToMatch.encodeToByteArray())
                )
            } else {
                executeExtended(
                    "SELECT column_name, data_type, udt_name, is_nullable, column_default, " +
                        "character_maximum_length, numeric_precision, numeric_scale, is_identity " +
                        "FROM information_schema.columns " +
                        "WHERE table_schema = current_schema() AND table_name = ? " +
                        "ORDER BY ordinal_position",
                    listOf(nameToMatch.encodeToByteArray())
                )
            }
        }

        var out = queryColumns(tableName)
        if (out.rows.isEmpty() && tableName != tableName.lowercase()) {
            out = queryColumns(tableName.lowercase())
        }

        return out.rows.map { row ->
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
                    runCatching {
                        transport.write(PgWireCodec.encodeTerminate())
                        transport.flush()
                    }
                    runCatching { transport.close() }
                } finally {
                    mutex.unlock()
                }
            } else {
                // Connection is actively blocked in I/O; close transport directly to unblock it without deadlocking.
                runCatching { transport.close() }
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
    val affectedRows: Int
)

private class PgWirePreparedStatement(
    private val conn: PgWireConnection,
    private val sql: String
) : SqlPreparedStatement {

    private val closed = AtomicBoolean(false)
    private val currentParams = LinkedHashMap<Int, ByteArray?>()
    private val batchParams = mutableListOf<List<ByteArray?>>()
    private var lastReturnedRows: List<ListSqlRow>? = null

    private fun checkOpen() {
        check(!closed.load()) { "PostgreSQL PreparedStatement is closed" }
        check(!conn.isClosed) { "PostgreSQL connection is closed" }
    }

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = PgTypeCodec.encodeParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = PgTypeCodec.encodeParam(bytes)
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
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
        val out = conn.executeExtended(sql, orderedParams())
        return ListSqlResult(out.rows)
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastReturnedRows = null
        val out = conn.executeExtended(sql, orderedParams())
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
        val counts = IntArray(batchParams.size)
        val accumulatedRows = mutableListOf<ListSqlRow>()
        try {
            for (i in batchParams.indices) {
                val out = conn.executeExtended(sql, batchParams[i])
                counts[i] = out.affectedRows
                if (out.rows.isNotEmpty()) {
                    accumulatedRows.addAll(out.rows)
                }
            }
            if (accumulatedRows.isNotEmpty()) {
                lastReturnedRows = accumulatedRows
            }
            return counts
        } finally {
            batchParams.clear()
        }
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
