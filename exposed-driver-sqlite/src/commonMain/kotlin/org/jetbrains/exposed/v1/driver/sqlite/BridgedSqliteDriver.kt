package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * Shared [SqliteHostBridge]-backed [SqlDriver] implementation used on WasmJS and WasmWasi targets.
 */
internal class BridgedSqliteDriver(
    private val config: SqliteDriverConfig
) : SqlDriver {
    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private var sharedHandle: Long? = null
    private var sharedBridge: SqliteHostBridge? = null

    private fun requireBridge(): SqliteHostBridge =
        config.bridge ?: SqliteHostRegistry.bridge ?: error(
            "No SqliteHostBridge registered in SqliteDriverConfig.bridge or SqliteHostRegistry.bridge. " +
                "Register a host SQLite bridge before opening connections in WebAssembly."
        )

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String get() = (config.bridge ?: sharedBridge ?: SqliteHostRegistry.bridge)?.version() ?: "3.45.0"
    override val version: Version get() = Version.from(fullVersion)
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean get() = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = config.path != ":memory:"

    override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        val isMemory = config.path == ":memory:"
        return if (isMemory) {
            mutex.lock()
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                val existingBridge = sharedBridge
                val existingHandle = sharedHandle
                val (bridge, handle) = if (existingBridge != null && existingHandle != null) {
                    existingBridge to existingHandle
                } else {
                    val b = requireBridge()
                    val h = wrapBridgeCall { b.open(config) }
                    sharedBridge = b
                    sharedHandle = h
                    b to h
                }
                BridgedSqliteConnection(
                    bridge = bridge,
                    handle = handle,
                    isMemory = true,
                    ownedByDriver = true,
                    unlockOnRelease = { mutex.unlock() }
                )
            } catch (t: Throwable) {
                mutex.unlock()
                throw t
            }
        } else {
            val bridge = requireBridge()
            val handle = wrapBridgeCall { bridge.open(config) }
            if (closed.load()) {
                runCatching { bridge.close(handle) }
                error("SqliteDriver is closed")
            }
            BridgedSqliteConnection(
                bridge = bridge,
                handle = handle,
                isMemory = false,
                ownedByDriver = false,
                unlockOnRelease = null
            )
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is BridgedSqliteConnection && connection.ownedByDriver) {
            connection.releaseShared()
        } else {
            connection.close()
        }
    }

    override suspend fun discardConnection(connection: SqlConnection) {
        releaseConnection(connection)
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (!closed.compareAndSet(false, true)) return@withLock
                val h = sharedHandle
                val b = sharedBridge
                sharedHandle = null
                sharedBridge = null
                if (h != null && b != null) {
                    runCatching { b.close(h) }
                }
            }
        }
    }
}

private inline fun <R> wrapBridgeCall(block: () -> R): R = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: SqlException) {
    throw e
} catch (t: Throwable) {
    throw SqlException(t.message, t)
}

private class BridgedSqliteConnection(
    private val bridge: SqliteHostBridge,
    private val handle: Long,
    private val isMemory: Boolean,
    val ownedByDriver: Boolean,
    private val unlockOnRelease: (() -> Unit)?
) : SqlConnection {
    private val connMutex = Mutex()
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private val inTxFlag = AtomicBoolean(false)

    override val isClosed: Boolean get() = closedFlag.load()
    override val isInTransaction: Boolean get() = !closedFlag.load() && inTxFlag.load()

    internal suspend fun <R> withBridge(block: (SqliteHostBridge, Long) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        wrapBridgeCall { block(bridge, handle) }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        return BridgedSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int = withBridge { b, h ->
        b.execute(h, sql, emptyList()).changes
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withBridge { b, h ->
            b.execute(h, sqliteBeginSql(readOnly, isMemory), emptyList())
            inTxFlag.store(true)
        }
    }

    override suspend fun commit() {
        withBridge { b, h ->
            b.execute(h, "COMMIT", emptyList())
            inTxFlag.store(false)
        }
    }

    override suspend fun rollback() {
        withBridge { b, h ->
            try {
                b.execute(h, "ROLLBACK", emptyList())
            } finally {
                inTxFlag.store(false)
            }
        }
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        val quoted = quoteSqliteIdentifier(name)
        withBridge { b, h -> b.execute(h, "SAVEPOINT $quoted", emptyList()) }
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withBridge { b, h -> b.execute(h, "ROLLBACK TO SAVEPOINT $quoted", emptyList()) }
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withBridge { b, h -> b.execute(h, "RELEASE SAVEPOINT $quoted", emptyList()) }
    }

    override suspend fun listTables(schema: String?): List<String> = withBridge { b, h ->
        val masterTable = if (schema != null) "${quoteSqliteIdentifier(schema)}.sqlite_master" else "sqlite_master"
        val res = b.query(h, "SELECT name FROM $masterTable WHERE type = 'table' AND name NOT LIKE 'sqlite_%'", emptyList())
        res.rows.mapNotNull { it.firstOrNull()?.toString() }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> = withBridge { b, h ->
        val prefix = if (schema != null) "${quoteSqliteIdentifier(schema)}." else ""
        val quotedTable = quoteSqliteIdentifier(tableName)
        val res = b.query(h, "PRAGMA ${prefix}table_info($quotedTable)", emptyList())
        val pkCount = res.rows.count { (it.getOrNull(5)?.toString()?.toIntOrNull() ?: 0) > 0 }
        res.rows.map { r ->
            val name = r.getOrNull(1)?.toString().orEmpty()
            val typeStr = r.getOrNull(2)?.toString().orEmpty().uppercase()
            val notNull = (r.getOrNull(3)?.toString()?.toIntOrNull() ?: 0) != 0
            val defaultVal = r.getOrNull(4)?.toString()
            val isPk = (r.getOrNull(5)?.toString()?.toIntOrNull() ?: 0) > 0
            ColumnMetadata(
                name = name,
                jdbcType = inferSqliteSqlType(typeStr),
                sqlType = typeStr,
                nullable = !notNull,
                size = null,
                scale = null,
                autoIncrement = pkCount == 1 && isPk && typeStr == "INTEGER",
                defaultDbValue = defaultVal,
                comment = null
            )
        }
    }

    suspend fun releaseShared() {
        withContext(NonCancellable) {
            if (!releasedFlag.compareAndSet(false, true)) return@withContext
            connMutex.withLock {
                closedFlag.store(true)
                if (inTxFlag.exchange(false)) {
                    runCatching { bridge.execute(handle, "ROLLBACK", emptyList()) }
                }
            }
            unlockOnRelease?.invoke()
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            if (ownedByDriver) {
                releaseShared()
                return@withContext
            }
            if (!closedFlag.compareAndSet(false, true)) return@withContext
            connMutex.withLock {
                inTxFlag.store(false)
                runCatching { bridge.close(handle) }
            }
        }
    }
}

private class BridgedSqlitePreparedStatement(
    private val conn: BridgedSqliteConnection,
    private val sql: String,
    private val returnKeys: Boolean
) : SqlPreparedStatement {
    private val closed = AtomicBoolean(false)
    private val params = LinkedHashMap<Int, Any?>()
    private val batch = mutableListOf<Map<Int, Any?>>()
    private val lastInsertedIds = mutableListOf<Long>()

    private fun checkOpen() {
        check(!closed.load()) { "Prepared statement is closed" }
        check(!conn.isClosed) { "SQLite connection is closed" }
    }

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        params[index] = normalizeSqliteParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        params[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        params[index] = bytes
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        params[index] = array.joinToString(prefix = "[", postfix = "]") { it?.toString() ?: "null" }
    }

    private fun orderedParams(map: Map<Int, Any?>): List<Any?> {
        if (map.isEmpty()) return emptyList()
        val maxIdx = map.keys.max()
        return List(maxIdx) { i -> map[i + 1] }
    }

    override suspend fun executeQuery(): SqlResult {
        checkOpen()
        val ordered = orderedParams(params)
        return conn.withBridge { b, h ->
            val res = b.query(h, sql, ordered)
            ListSqlResult(res.rows.map { ListSqlRow(res.columns, it) })
        }
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastInsertedIds.clear()
        val ordered = orderedParams(params)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)
        return conn.withBridge { b, h ->
            val res = b.execute(h, sql, ordered)
            if (captureKey && res.changes > 0) {
                lastInsertedIds.add(res.lastInsertRowId)
            }
            res.changes
        }
    }

    override suspend fun addBatch() {
        checkOpen()
        batch.add(LinkedHashMap(params))
        params.clear()
    }

    override suspend fun executeBatch(): IntArray {
        checkOpen()
        lastInsertedIds.clear()
        val items = batch.toList()
        batch.clear()
        if (items.isEmpty()) return IntArray(0)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)

        return conn.withBridge { b, h ->
            val counts = IntArray(items.size)
            for (i in items.indices) {
                val res = b.execute(h, sql, orderedParams(items[i]))
                counts[i] = res.changes
                if (captureKey && res.changes > 0) {
                    lastInsertedIds.add(res.lastInsertRowId)
                }
            }
            counts
        }
    }

    override suspend fun generatedKeys(): SqlResult? {
        if (lastInsertedIds.isEmpty()) return null
        val rows = lastInsertedIds.map { id -> ListSqlRow(listOf("last_insert_rowid()"), listOf(id)) }
        return ListSqlResult(rows)
    }

    override suspend fun close() {
        closed.store(true)
        params.clear()
        batch.clear()
        lastInsertedIds.clear()
    }
}
