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
import kotlin.concurrent.atomics.AtomicReference

/**
 * Shared [SqliteHostBridge]-backed [SqlDriver] implementation used on WasmJS and WasmWasi targets.
 *
 * Applies configured PRAGMAs (`busy_timeout`, `foreign_keys`, and `journal_mode = WAL` for
 * file-backed databases) immediately after [SqliteHostBridge.open], caches [fullVersion] /
 * [version] per bridge instance identity (`===`), and enforces `readOnly` transactions via
 * `PRAGMA query_only`.
 */
internal class BridgedSqliteDriver(
    private val config: SqliteDriverConfig
) : SqlDriver {
    private class CachedBridgeVersion(
        val bridge: SqliteHostBridge?,
        val fullVersion: String,
        val version: Version
    )

    private val isMemory: Boolean = isSqliteMemoryPath(config.path)
    private val mutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val sharedTainted = AtomicBoolean(false)
    private var sharedHandle: Long? = null
    private val sharedBridge = AtomicReference<SqliteHostBridge?>(null)
    private val cachedVersionRef = AtomicReference<CachedBridgeVersion?>(null)

    private fun requireBridge(): SqliteHostBridge =
        config.bridge ?: SqliteHostRegistry.bridge ?: error(
            "No SqliteHostBridge registered in SqliteDriverConfig.bridge or SqliteHostRegistry.bridge. " +
                "Register a host SQLite bridge before opening connections in WebAssembly."
        )

    private fun resolveVersion(): CachedBridgeVersion {
        val activeBridge = config.bridge ?: sharedBridge.load() ?: SqliteHostRegistry.bridge
            ?: return DEFAULT_CACHED_VERSION
        val cached = cachedVersionRef.load()
        if (cached != null && cached.bridge === activeBridge) {
            return cached
        }
        val verStr = activeBridge.version()
        val entry = CachedBridgeVersion(activeBridge, verStr, Version.from(verStr))
        cachedVersionRef.store(entry)
        return entry
    }

    private fun configureHandle(bridge: SqliteHostBridge, handle: Long) {
        try {
            if (config.busyTimeoutMs > 0) {
                wrapBridgeCall {
                    bridge.execute(handle, "PRAGMA busy_timeout = ${config.busyTimeoutMs}", emptyList())
                }
            }
            wrapBridgeCall {
                bridge.execute(handle, "PRAGMA foreign_keys = ${if (config.foreignKeys) "ON" else "OFF"}", emptyList())
            }
            if (config.walMode && !isMemory) {
                wrapBridgeCall {
                    bridge.execute(handle, "PRAGMA journal_mode = WAL", emptyList())
                }
            }
        } catch (t: Throwable) {
            try {
                bridge.close(handle)
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String get() = resolveVersion().fullVersion
    override val version: Version get() = resolveVersion().version
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean get() = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = !isMemory

    private fun closeSharedLocked() {
        val h = sharedHandle
        val b = sharedBridge.exchange(null)
        sharedHandle = null
        if (h != null && b != null) {
            try {
                b.close(h)
            } catch (_: Throwable) {
            }
        }
    }

    private fun releaseSharedHandle(tainted: Boolean) {
        if (tainted) sharedTainted.store(true)
        try {
            if (closed.load() || sharedTainted.load()) {
                closeSharedLocked()
            }
        } finally {
            mutex.unlock()
        }
        // Re-check against a concurrent close() whose tryLock() raced right before unlock().
        if ((closed.load() || sharedTainted.load()) && mutex.tryLock()) {
            try {
                if (closed.load() || sharedTainted.load()) {
                    closeSharedLocked()
                }
            } finally {
                mutex.unlock()
            }
        }
    }

    override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        return if (isMemory) {
            check(!sharedTainted.load()) { "Shared SQLite in-memory connection is tainted and cannot be reused" }
            mutex.lock()
            var handedOff = false
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                check(!sharedTainted.load()) { "Shared SQLite in-memory connection is tainted and cannot be reused" }
                val existingBridge = sharedBridge.load()
                val existingHandle = sharedHandle
                val (bridge, handle) = if (existingBridge != null && existingHandle != null) {
                    existingBridge to existingHandle
                } else {
                    val b = requireBridge()
                    val h = wrapBridgeCall { b.open(config) }
                    configureHandle(b, h)
                    sharedBridge.store(b)
                    sharedHandle = h
                    check(!closed.load()) { "SqliteDriver is closed" }
                    b to h
                }
                val conn = BridgedSqliteConnection(
                    bridge = bridge,
                    handle = handle,
                    isMemory = true,
                    ownedByDriver = true,
                    onReleaseShared = { tainted -> releaseSharedHandle(tainted) }
                )
                handedOff = true
                conn
            } finally {
                if (!handedOff) {
                    releaseSharedHandle(tainted = false)
                }
            }
        } else {
            val bridge = requireBridge()
            val handle = wrapBridgeCall { bridge.open(config) }
            if (closed.load()) {
                try {
                    bridge.close(handle)
                } catch (_: Throwable) {
                }
                error("SqliteDriver is closed")
            }
            configureHandle(bridge, handle)
            if (closed.load()) {
                try {
                    bridge.close(handle)
                } catch (_: Throwable) {
                }
                error("SqliteDriver is closed")
            }
            BridgedSqliteConnection(
                bridge = bridge,
                handle = handle,
                isMemory = false,
                ownedByDriver = false,
                onReleaseShared = null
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
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            if (mutex.tryLock()) {
                try {
                    closeSharedLocked()
                } finally {
                    mutex.unlock()
                }
            }
        }
    }

    companion object {
        private val DEFAULT_CACHED_VERSION = CachedBridgeVersion(null, "3.45.0", Version.from("3.45.0"))
    }
}

private inline fun <R> wrapBridgeCall(block: () -> R): R = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: SqlException) {
    throw e
} catch (e: Error) {
    throw e
} catch (e: IllegalArgumentException) {
    throw e
} catch (e: IllegalStateException) {
    throw e
} catch (t: Throwable) {
    throw SqlException(t.message, t)
}

private class BridgedSqliteConnection(
    private val bridge: SqliteHostBridge,
    private val handle: Long,
    private val isMemory: Boolean,
    val ownedByDriver: Boolean,
    private val onReleaseShared: (suspend (Boolean) -> Unit)?
) : SqlConnection {
    private val connMutex = Mutex()
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private val inTxFlag = AtomicBoolean(false)
    private val rawTxTouched = AtomicBoolean(false)
    private val readOnlyFlag = AtomicBoolean(false)
    private val taintedFlag = AtomicBoolean(false)

    override val isClosed: Boolean get() = closedFlag.load()
    override val isInTransaction: Boolean get() = !closedFlag.load() && inTxFlag.load()

    private fun isQueryOnly(b: SqliteHostBridge, h: Long): Boolean = try {
        val res = b.query(h, "PRAGMA query_only", emptyList())
        val first = res.rows.firstOrNull()?.firstOrNull() ?: return false
        when (first) {
            is Number -> first.toLong() != 0L
            is Boolean -> first
            else -> first.toString().trim().let { it != "0" && !it.equals("false", ignoreCase = true) }
        }
    } catch (_: Throwable) {
        true
    }

    private fun probeInTransaction(b: SqliteHostBridge, h: Long): Boolean = try {
        b.execute(h, "BEGIN", emptyList())
        try {
            b.execute(h, "ROLLBACK", emptyList())
        } catch (t: Throwable) {
            if (!isNoActiveTransactionError(t.message)) {
                taintedFlag.store(true)
                return true
            }
        }
        false
    } catch (t: Throwable) {
        if (isAlreadyInTransactionError(t.message)) {
            true
        } else {
            taintedFlag.store(true)
            true
        }
    }

    fun syncTxStateIfNeeded(b: SqliteHostBridge, h: Long, sql: String) {
        if (mayAlterSqliteTransaction(sql)) {
            rawTxTouched.store(true)
            inTxFlag.store(probeInTransaction(b, h))
        }
    }

    override suspend fun isValid(): Boolean =
        !(closedFlag.load() || inTxFlag.load() || taintedFlag.load()) && connMutex.withLock {
            if (closedFlag.load() || inTxFlag.load() || taintedFlag.load()) return@withLock false
            if (rawTxTouched.load() && probeInTransaction(bridge, handle)) {
                inTxFlag.store(true)
                return@withLock false
            }
            if (taintedFlag.load()) return@withLock false
            !isQueryOnly(bridge, handle)
        }

    private fun resetReadOnly(b: SqliteHostBridge, h: Long, forceCheck: Boolean = false) {
        if (readOnlyFlag.exchange(false) || (forceCheck && isQueryOnly(b, h))) {
            val ok = runCatching { b.execute(h, "PRAGMA query_only = OFF", emptyList()) }.isSuccess &&
                !isQueryOnly(b, h)
            if (!ok) {
                taintedFlag.store(true)
            }
        }
    }

    suspend fun <R> withBridge(block: (SqliteHostBridge, Long) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        wrapBridgeCall { block(bridge, handle) }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        rejectNulSql(sql)
        return BridgedSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        rejectNulSql(sql)
        return withBridge { b, h ->
            try {
                b.execute(h, sql, emptyList()).changes
            } finally {
                syncTxStateIfNeeded(b, h, sql)
            }
        }
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withBridge { b, h ->
            if (readOnly) {
                b.execute(h, "PRAGMA query_only = ON", emptyList())
                readOnlyFlag.store(true)
            }
            try {
                b.execute(h, sqliteBeginSql(readOnly, isMemory), emptyList())
                inTxFlag.store(true)
            } catch (t: Throwable) {
                if (readOnly) {
                    resetReadOnly(b, h)
                }
                throw t
            }
        }
    }

    override suspend fun commit() {
        withBridge { b, h ->
            b.execute(h, "COMMIT", emptyList())
            inTxFlag.store(false)
            resetReadOnly(b, h)
        }
    }

    override suspend fun rollback() {
        withBridge { b, h ->
            try {
                b.execute(h, "ROLLBACK", emptyList())
                inTxFlag.store(false)
            } catch (t: Throwable) {
                taintedFlag.store(true)
                throw t
            }
            resetReadOnly(b, h)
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
            try {
                connMutex.withLock {
                    closedFlag.store(true)
                    val wasInTx = inTxFlag.exchange(false)
                    val hadRawTx = rawTxTouched.exchange(false)
                    if (wasInTx || hadRawTx) {
                        val rb = runCatching { bridge.execute(handle, "ROLLBACK", emptyList()) }
                        if (rb.isFailure && !isNoActiveTransactionError(rb.exceptionOrNull()?.message)) {
                            taintedFlag.store(true)
                        }
                    }
                    resetReadOnly(bridge, handle, forceCheck = true)
                }
            } catch (t: Throwable) {
                taintedFlag.store(true)
                throw t
            } finally {
                onReleaseShared?.invoke(taintedFlag.load())
            }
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
        requireValidSqliteParamIndex(index)
        params[index] = normalizeSqliteParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        params[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        params[index] = bytes
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        params[index] = encodeSqliteArray(array)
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
            try {
                val res = b.query(h, sql, ordered)
                val indexMap = ListSqlRow.buildColumnIndexMap(res.columns)
                ListSqlResult(res.rows.map { ListSqlRow(res.columns, it, indexMap) })
            } finally {
                conn.syncTxStateIfNeeded(b, h, sql)
            }
        }
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastInsertedIds.clear()
        val ordered = orderedParams(params)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)
        return conn.withBridge { b, h ->
            try {
                val res = b.execute(h, sql, ordered)
                if (captureKey && res.changes > 0) {
                    lastInsertedIds.add(res.lastInsertRowId)
                }
                res.changes
            } finally {
                conn.syncTxStateIfNeeded(b, h, sql)
            }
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
            try {
                val counts = IntArray(items.size)
                for (i in items.indices) {
                    val res = b.execute(h, sql, orderedParams(items[i]))
                    counts[i] = res.changes
                    if (captureKey && res.changes > 0) {
                        lastInsertedIds.add(res.lastInsertRowId)
                    }
                }
                counts
            } finally {
                conn.syncTxStateIfNeeded(b, h, sql)
            }
        }
    }

    override suspend fun generatedKeys(): SqlResult? {
        if (lastInsertedIds.isEmpty()) return null
        val cols = listOf("last_insert_rowid()")
        val indexMap = ListSqlRow.buildColumnIndexMap(cols)
        val rows = lastInsertedIds.map { id -> ListSqlRow(cols, listOf(id), indexMap) }
        return ListSqlResult(rows)
    }

    override suspend fun close() {
        closed.store(true)
        params.clear()
        batch.clear()
        lastInsertedIds.clear()
    }
}
