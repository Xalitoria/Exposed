package org.jetbrains.exposed.v1.driver.sqlite

import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*

/**
 * Shared [SqliteHostBridge]-backed [SqlDriver] implementation used on WasmJS and WasmWasi targets.
 */
internal class BridgedSqliteDriver(
    private val config: SqliteDriverConfig
) : SqlDriver {
    private fun requireBridge(): SqliteHostBridge =
        SqliteHostRegistry.bridge ?: error(
            "No SqliteHostBridge registered in SqliteHostRegistry.bridge. " +
                "Register a host SQLite bridge before opening connections in WebAssembly."
        )

    private var sharedHandle: Long? = null

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String get() = SqliteHostRegistry.bridge?.version() ?: "3.45.0"
    override val version: Version get() = Version.from(fullVersion)
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsSelectForUpdate: Boolean = false

    override suspend fun openConnection(): SqlConnection {
        val bridge = requireBridge()
        val isMemory = config.path == ":memory:"
        val handle = if (isMemory) {
            sharedHandle ?: bridge.open(config).also { sharedHandle = it }
        } else {
            bridge.open(config)
        }
        return BridgedSqliteConnection(bridge, handle, ownedByDriver = isMemory)
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is BridgedSqliteConnection && connection.ownedByDriver) return
        connection.close()
    }

    override suspend fun close() {
        val h = sharedHandle ?: return
        sharedHandle = null
        SqliteHostRegistry.bridge?.close(h)
    }
}

private class BridgedSqliteConnection(
    private val bridge: SqliteHostBridge,
    private val handle: Long,
    val ownedByDriver: Boolean
) : SqlConnection {
    override var isClosed: Boolean = false
        private set

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement =
        BridgedSqlitePreparedStatement(bridge, handle, sql, returnKeys)

    override suspend fun execute(sql: String): Int = bridge.execute(handle, sql, emptyList()).changes

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        bridge.execute(handle, "BEGIN", emptyList())
    }

    override suspend fun commit() {
        bridge.execute(handle, "COMMIT", emptyList())
    }

    override suspend fun rollback() {
        bridge.execute(handle, "ROLLBACK", emptyList())
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        bridge.execute(handle, "SAVEPOINT \"$name\"", emptyList())
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        bridge.execute(handle, "ROLLBACK TO SAVEPOINT \"${savepoint.name}\"", emptyList())
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        bridge.execute(handle, "RELEASE SAVEPOINT \"${savepoint.name}\"", emptyList())
    }

    override suspend fun listTables(schema: String?): List<String> {
        val res = bridge.query(handle, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", emptyList())
        return res.rows.mapNotNull { it.firstOrNull()?.toString() }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val escaped = tableName.replace("\"", "\"\"")
        val res = bridge.query(handle, "PRAGMA table_info(\"$escaped\")", emptyList())
        return res.rows.map { r ->
            val name = r.getOrNull(1)?.toString().orEmpty()
            val typeStr = r.getOrNull(2)?.toString().orEmpty().uppercase()
            val notNull = (r.getOrNull(3)?.toString()?.toIntOrNull() ?: 0) != 0
            val defaultVal = r.getOrNull(4)?.toString()
            val isPk = (r.getOrNull(5)?.toString()?.toIntOrNull() ?: 0) != 0
            ColumnMetadata(
                name = name,
                jdbcType = SqlTypes.VARCHAR,
                sqlType = typeStr,
                nullable = !notNull,
                size = null,
                scale = null,
                autoIncrement = isPk && typeStr == "INTEGER",
                defaultDbValue = defaultVal,
                comment = null
            )
        }
    }

    override suspend fun close() {
        if (isClosed) return
        isClosed = true
        if (!ownedByDriver) {
            bridge.close(handle)
        }
    }
}

private class BridgedSqlitePreparedStatement(
    private val bridge: SqliteHostBridge,
    private val handle: Long,
    private val sql: String,
    private val returnKeys: Boolean
) : SqlPreparedStatement {
    private val params = LinkedHashMap<Int, Any?>()
    private val batch = mutableListOf<Map<Int, Any?>>()
    private var lastInsertedId: Long? = null

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        params[index] = normalizeSqliteParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        params[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        params[index] = bytes
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        params[index] = array.joinToString(prefix = "[", postfix = "]") { it?.toString() ?: "null" }
    }

    private fun orderedParams(map: Map<Int, Any?>): List<Any?> {
        if (map.isEmpty()) return emptyList()
        val maxIdx = map.keys.max()
        return List(maxIdx) { i -> map[i + 1] }
    }

    override suspend fun executeQuery(): SqlResult {
        val res = bridge.query(handle, sql, orderedParams(params))
        return ListSqlResult(res.rows.map { ListSqlRow(res.columns, it) })
    }

    override suspend fun executeUpdate(): Int {
        val res = bridge.execute(handle, sql, orderedParams(params))
        if (returnKeys && res.changes > 0) {
            lastInsertedId = res.lastInsertRowId
        }
        return res.changes
    }

    override suspend fun addBatch() {
        batch.add(LinkedHashMap(params))
        params.clear()
    }

    override suspend fun executeBatch(): IntArray {
        val counts = IntArray(batch.size)
        for (i in batch.indices) {
            val res = bridge.execute(handle, sql, orderedParams(batch[i]))
            counts[i] = res.changes
            if (returnKeys && res.changes > 0) {
                lastInsertedId = res.lastInsertRowId
            }
        }
        batch.clear()
        return counts
    }

    override suspend fun generatedKeys(): SqlResult? {
        val id = lastInsertedId ?: return null
        return ListSqlResult(listOf(ListSqlRow(listOf("last_insert_rowid()"), listOf(id))))
    }

    override suspend fun close() {
        params.clear()
        batch.clear()
    }
}
