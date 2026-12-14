package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/**
 * Pure Kotlin Multiplatform PostgreSQL Wire Protocol v3.0 [SqlDriver].
 *
 * Implements startup negotiation, Cleartext / MD5 / SCRAM-SHA-256 authentication,
 * Simple & Extended Query protocol (`Parse`/`Bind`/`Describe`/`Execute`/`Sync`),
 * `?` -> `$1..$N` placeholder rewriting, OID type codecs, transactions, and savepoints
 * completely in `commonMain` with zero JVM or libpq dependencies.
 */
class PostgresDriver(
    val config: PgConfig,
    private val transportFactory: PgTransportFactory = PgTransportRegistry.factory ?: defaultPgTransportFactory()
) : SqlDriver {

    constructor(url: String, transportFactory: PgTransportFactory = PgTransportRegistry.factory ?: defaultPgTransportFactory()) :
        this(PgConfig.fromUrl(url), transportFactory)

    private var detectedServerVersion: String = "16.0"

    override val url: String = config.url
    override val vendor: String = "postgresql"
    override val dialect: DatabaseDialect = PostgreSQLDialect()
    override val fullVersion: String get() = detectedServerVersion
    override val version: Version get() = Version.from(detectedServerVersion)
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.postgres()
    override val supportsAlterTableWithAddColumn: Boolean = true
    override val supportsAlterTableWithDropColumn: Boolean = true
    override val supportsMultipleResultSets: Boolean = false
    override val supportsSelectForUpdate: Boolean = true

    override suspend fun openConnection(): SqlConnection {
        val transport = transportFactory.connect(config.host, config.port)
        val conn = PgWireConnection(config, transport)
        try {
            conn.startup()
            conn.serverParams["server_version"]?.let { detectedServerVersion = it }
            return conn
        } catch (t: Throwable) {
            runCatching { transport.close() }
            throw t
        }
    }

    override suspend fun close() {
        // Individual connections are closed by callers or PooledSqlDriver
    }
}

internal class PgWireConnection(
    private val config: PgConfig,
    private val transport: PgTransport
) : SqlConnection {

    private val mutex = Mutex()
    internal val serverParams = LinkedHashMap<String, String>()
    internal var processId: Int = 0
    internal var secretKey: Int = 0
    internal var txStatus: Char = 'I' // I = idle, T = in tx, E = failed tx

    override var isClosed: Boolean = false
        private set

    internal suspend fun startup() = mutex.withLock {
        val params = LinkedHashMap<String, String>().apply {
            put("client_encoding", "UTF8")
            put("application_name", config.applicationName)
            putAll(config.extraParams)
        }
        transport.write(PgWireCodec.encodeStartup(config.user, config.database, params))
        transport.flush()

        var scram: ScramSha256Client? = null

        while (true) {
            when (val msg = PgWireCodec.readBackendMessage(transport)) {
                is PgBackendMessage.AuthenticationOk -> Unit
                is PgBackendMessage.AuthenticationCleartextPassword -> {
                    transport.write(PgWireCodec.encodePasswordMessage(config.password))
                    transport.flush()
                }
                is PgBackendMessage.AuthenticationMD5Password -> {
                    val response = PgCrypto.pgMd5Password(config.user, config.password, msg.salt)
                    transport.write(PgWireCodec.encodePasswordMessage(response))
                    transport.flush()
                }
                is PgBackendMessage.AuthenticationSASL -> {
                    require("SCRAM-SHA-256" in msg.mechanisms) {
                        "Unsupported PostgreSQL SASL mechanisms: ${msg.mechanisms}"
                    }
                    val client = ScramSha256Client(config.user, config.password)
                    scram = client
                    transport.write(PgWireCodec.encodeSaslInitialResponse("SCRAM-SHA-256", client.clientFirstMessage()))
                    transport.flush()
                }
                is PgBackendMessage.AuthenticationSASLContinue -> {
                    val client = scram ?: error("Unexpected SASLContinue without active SCRAM handshake")
                    val clientFinal = client.processServerFirstAndBuildClientFinal(msg.data)
                    transport.write(PgWireCodec.encodeSaslResponse(clientFinal))
                    transport.flush()
                }
                is PgBackendMessage.AuthenticationSASLFinal -> {
                    val client = scram ?: error("Unexpected SASLFinal without active SCRAM handshake")
                    client.verifyServerFinal(msg.data)
                }
                is PgBackendMessage.ParameterStatus -> {
                    serverParams[msg.name] = msg.value
                }
                is PgBackendMessage.BackendKeyData -> {
                    processId = msg.processId
                    secretKey = msg.secretKey
                }
                is PgBackendMessage.ReadyForQuery -> {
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
    }

    internal suspend fun executeSimple(sql: String): PgQueryOutput = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        transport.write(PgWireCodec.encodeSimpleQuery(sql))
        transport.flush()
        return@withLock readUntilReady()
    }

    internal suspend fun executeExtended(sql: String, params: List<ByteArray?>): PgQueryOutput = mutex.withLock {
        check(!isClosed) { "PostgreSQL connection is closed" }
        val pgSql = rewriteQuestionMarksToDollarParams(sql)
        transport.write(PgWireCodec.encodeParse("", pgSql))
        transport.write(PgWireCodec.encodeBind("", "", params))
        transport.write(PgWireCodec.encodeDescribe('P', ""))
        transport.write(PgWireCodec.encodeExecute("", 0))
        transport.write(PgWireCodec.encodeSync())
        transport.flush()
        return@withLock readUntilReady()
    }

    private suspend fun readUntilReady(): PgQueryOutput {
        var fields: List<PgFieldDescription> = emptyList()
        val rows = mutableListOf<ListSqlRow>()
        var affectedRows = 0
        var error: PgBackendMessage.ErrorResponse? = null

        while (true) {
            when (val msg = PgWireCodec.readBackendMessage(transport)) {
                is PgBackendMessage.RowDescription -> {
                    fields = msg.fields
                }
                is PgBackendMessage.DataRow -> {
                    val colNames = fields.map { it.name }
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
                    error?.let { throw PgSqlException(it) }
                    return PgQueryOutput(rows, affectedRows)
                }
                is PgBackendMessage.ErrorResponse -> {
                    error = msg
                }
                is PgBackendMessage.ParameterStatus -> {
                    serverParams[msg.name] = msg.value
                }
                is PgBackendMessage.ParseComplete,
                is PgBackendMessage.BindComplete,
                is PgBackendMessage.CloseComplete,
                is PgBackendMessage.NoData,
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
        executeSimple("SAVEPOINT \"$name\"")
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        executeSimple("ROLLBACK TO SAVEPOINT \"${savepoint.name}\"")
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        executeSimple("RELEASE SAVEPOINT \"${savepoint.name}\"")
    }

    override suspend fun listTables(schema: String?): List<String> {
        val targetSchema = schema ?: "public"
        val out = executeExtended(
            "SELECT table_name FROM information_schema.tables WHERE table_schema = ? AND table_type = 'BASE TABLE'",
            listOf(targetSchema.encodeToByteArray())
        )
        return out.rows.mapNotNull { it.getString(1) }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val targetSchema = schema ?: "public"
        val out = executeExtended(
            "SELECT column_name, data_type, is_nullable, column_default, character_maximum_length, numeric_scale " +
                "FROM information_schema.columns WHERE table_schema = ? AND lower(table_name) = lower(?) " +
                "ORDER BY ordinal_position",
            listOf(targetSchema.encodeToByteArray(), tableName.encodeToByteArray())
        )
        return out.rows.map { row ->
            val colName = row.getString(1).orEmpty()
            val dataType = row.getString(2).orEmpty().uppercase()
            val nullable = row.getString(3).equals("YES", ignoreCase = true)
            val defaultVal = row.getString(4)
            val maxLen = row.getObject(5, Int::class)
            val scale = row.getObject(6, Int::class)
            val isSerial = defaultVal?.startsWith("nextval(", ignoreCase = true) == true
            val sqlTypeCode = when {
                dataType.contains("INT") -> SqlTypes.INTEGER
                dataType.contains("CHAR") || dataType.contains("TEXT") -> SqlTypes.VARCHAR
                dataType.contains("BOOL") -> SqlTypes.BOOLEAN
                dataType.contains("BYTEA") -> SqlTypes.BLOB
                dataType.contains("NUMERIC") || dataType.contains("DECIMAL") -> SqlTypes.DECIMAL
                dataType.contains("DOUBLE") || dataType.contains("REAL") -> SqlTypes.DOUBLE
                else -> SqlTypes.OTHER
            }
            ColumnMetadata(
                name = colName,
                jdbcType = sqlTypeCode,
                sqlType = dataType,
                nullable = nullable,
                size = maxLen,
                scale = scale,
                autoIncrement = isSerial,
                defaultDbValue = defaultVal,
                comment = null
            )
        }
    }

    override suspend fun close() {
        mutex.withLock {
            if (isClosed) return
            isClosed = true
            runCatching {
                transport.write(PgWireCodec.encodeTerminate())
                transport.flush()
            }
            runCatching { transport.close() }
        }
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

    private val currentParams = LinkedHashMap<Int, ByteArray?>()
    private val batchParams = mutableListOf<List<ByteArray?>>()
    private var lastReturnedRows: List<ListSqlRow>? = null

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        currentParams[index] = PgTypeCodec.encodeParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        currentParams[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        currentParams[index] = PgTypeCodec.encodeParam(bytes)
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        val pgArrayLiteral = array.joinToString(prefix = "{", postfix = "}") { elem ->
            when (elem) {
                null -> "NULL"
                is String -> "\"${elem.replace("\\", "\\\\").replace("\"", "\\\"")}\""
                else -> elem.toString()
            }
        }
        currentParams[index] = pgArrayLiteral.encodeToByteArray()
    }

    private fun orderedParams(): List<ByteArray?> {
        if (currentParams.isEmpty()) return emptyList()
        val maxIdx = currentParams.keys.max()
        return List(maxIdx) { i -> currentParams[i + 1] }
    }

    override suspend fun executeQuery(): SqlResult {
        val out = conn.executeExtended(sql, orderedParams())
        return ListSqlResult(out.rows)
    }

    override suspend fun executeUpdate(): Int {
        val out = conn.executeExtended(sql, orderedParams())
        if (out.rows.isNotEmpty()) {
            lastReturnedRows = out.rows
        }
        return out.affectedRows
    }

    override suspend fun addBatch() {
        batchParams.add(orderedParams())
        currentParams.clear()
    }

    override suspend fun executeBatch(): IntArray {
        val counts = IntArray(batchParams.size)
        for (i in batchParams.indices) {
            counts[i] = conn.executeExtended(sql, batchParams[i]).affectedRows
        }
        batchParams.clear()
        return counts
    }

    override suspend fun generatedKeys(): SqlResult? {
        val rows = lastReturnedRows ?: return null
        return ListSqlResult(rows)
    }

    override suspend fun close() {
        currentParams.clear()
        batchParams.clear()
        lastReturnedRows = null
    }
}

/**
 * Exception raised when a PostgreSQL server returns an `ErrorResponse` (`'E'`) wire message.
 */
class PgSqlException internal constructor(
    error: PgBackendMessage.ErrorResponse
) : SqlException(
    message = buildString {
        append(error.severity).append(": ").append(error.message)
        if (error.sqlState.isNotEmpty()) append(" [SQLSTATE=").append(error.sqlState).append(']')
        error.detail?.let { append(" (Detail: ").append(it).append(')') }
        error.hint?.let { append(" (Hint: ").append(it).append(')') }
    },
    sqlState = error.sqlState
)
