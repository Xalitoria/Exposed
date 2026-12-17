@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, org.jetbrains.exposed.v1.core.InternalApi::class)

package org.jetbrains.exposed.v1.driver.sqlite

import cnames.structs.sqlite3
import cnames.structs.sqlite3_stmt
import kotlinx.cinterop.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.internal.platform.PlatformIoDispatcher
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.driver.sqlite.cinterop.*
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference

private val SQLITE_TRANSIENT: sqlite3_destructor_type? = (-1L).toCPointer()
private val EMPTY_BLOB_SENTINEL = byteArrayOf(0)

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val isMemory: Boolean = isSqliteMemoryPath(config.path)
    private val ioDispatcher: CoroutineDispatcher = config.ioDispatcher ?: PlatformIoDispatcher
    private val mutex = Mutex()
    private var sharedHandle: CPointer<sqlite3>? = null
    private val closed = AtomicBoolean(false)
    private val sharedTainted = AtomicBoolean(false)

    actual override val url: String = "sqlite:${config.path}"
    actual override val vendor: String = "sqlite"
    actual override val dialect: DatabaseDialect = SQLiteDialect()
    actual override val fullVersion: String = sqlite3_libversion()?.toKString() ?: "3.0.0"
    actual override val version: Version = Version.from(fullVersion)
    actual override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = !isMemory

    private fun openHandle(): CPointer<sqlite3> {
        memScoped {
            val dbPtr = alloc<CPointerVar<sqlite3>>()
            var flags = SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE or SQLITE_OPEN_FULLMUTEX
            if (config.allowUri) {
                flags = flags or SQLITE_OPEN_URI
            }
            val rc = sqlite3_open_v2(config.path, dbPtr.ptr, flags, null)
            val db = dbPtr.value
            if (rc != SQLITE_OK || db == null) {
                val err = if (db != null) sqliteError(db, "sqlite3_open_v2 failed with code", rc) else {
                    SqlException("sqlite3_open_v2 failed with code $rc", errorCode = rc)
                }
                if (db != null) sqlite3_close_v2(db)
                throw err
            }
            try {
                if (config.busyTimeoutMs > 0) {
                    sqlite3_busy_timeout(db, config.busyTimeoutMs)
                }
                execSingleRaw(db, "PRAGMA foreign_keys = ${if (config.foreignKeys) "ON" else "OFF"}")
                if (config.walMode && !isMemory) {
                    execSingleRaw(db, "PRAGMA journal_mode = WAL")
                }
                return db
            } catch (t: Throwable) {
                sqlite3_close_v2(db)
                throw t
            }
        }
    }

    private suspend fun openHandleCancellably(): CPointer<sqlite3> {
        val opened = AtomicReference<CPointer<sqlite3>?>(null)
        return try {
            // Use exchange(null) instead of compareAndSet because CPointer is a Kotlin/Native value class
            // whose boxed instances are not referentially identical (===).
            withContext(ioDispatcher) {
                opened.store(openHandle())
            }
            opened.exchange(null) ?: error("SQLite handle was closed during open")
        } catch (t: Throwable) {
            val leaked = opened.exchange(null)
            if (leaked != null) {
                withContext(NonCancellable + ioDispatcher) {
                    sqlite3_close_v2(leaked)
                }
            }
            throw t
        }
    }

    private suspend fun closeSharedLocked() {
        val h = sharedHandle
        sharedHandle = null
        if (h != null) {
            withContext(NonCancellable + ioDispatcher) {
                sqlite3_close_v2(h)
            }
        }
    }

    private suspend fun releaseSharedHandle(tainted: Boolean) {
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

    actual override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        return if (isMemory) {
            check(!sharedTainted.load()) { "Shared SQLite in-memory connection is tainted and cannot be reused" }
            mutex.lock()
            var handedOff = false
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                check(!sharedTainted.load()) { "Shared SQLite in-memory connection is tainted and cannot be reused" }
                val handle = sharedHandle ?: openHandleCancellably().also { sharedHandle = it }
                check(!closed.load()) { "SqliteDriver is closed" }
                val wrapped = NativeSqliteConnection(
                    db = handle,
                    isMemory = true,
                    ownedByDriver = true,
                    ioDispatcher = ioDispatcher,
                    onReleaseShared = { tainted -> releaseSharedHandle(tainted) }
                )
                handedOff = true
                wrapped
            } finally {
                if (!handedOff) {
                    releaseSharedHandle(tainted = false)
                }
            }
        } else {
            val handle = openHandleCancellably()
            if (closed.load()) {
                withContext(NonCancellable + ioDispatcher) { sqlite3_close_v2(handle) }
                error("SqliteDriver is closed")
            }
            NativeSqliteConnection(
                db = handle,
                isMemory = false,
                ownedByDriver = false,
                ioDispatcher = ioDispatcher,
                onReleaseShared = null
            )
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is NativeSqliteConnection && connection.ownedByDriver) {
            connection.releaseShared()
        } else {
            connection.close()
        }
    }

    override suspend fun discardConnection(connection: SqlConnection) {
        releaseConnection(connection)
    }

    actual override suspend fun close() {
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
}

private fun sqliteError(db: CPointer<sqlite3>, fallbackPrefix: String, rc: Int): SqlException {
    val extRc = sqlite3_extended_errcode(db).takeIf { it != SQLITE_OK } ?: rc
    val msg = sqlite3_errmsg(db)?.toKString() ?: "$fallbackPrefix $extRc"
    return SqlException(msg, errorCode = extRc)
}

/**
 * Executes a (possibly multi-statement) SQL script using SQLite's own `sqlite3_prepare_v2`
 * `pzTail` parser loop so `CREATE TRIGGER ... BEGIN ...; END;` blocks and `[bracket;quoted]`
 * identifiers are handled accurately. Returns the cumulative affected row count delta.
 */
private fun execScript(db: CPointer<sqlite3>, sql: String): Int {
    rejectNulSql(sql)
    if (sql.isEmpty()) return 0
    val beforeTotal = sqlite3_total_changes(db)
    memScoped {
        val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
        val tailPtr = alloc<CPointerVar<ByteVar>>()
        val cSql = sql.cstr
        var remaining = cSql.size - 1
        var cursor: CPointer<ByteVar> = cSql.ptr
        while (remaining > 0) {
            stmtPtr.value = null
            tailPtr.value = null
            val rcPrep = sqlite3_prepare_v2(db, cursor, remaining + 1, stmtPtr.ptr, tailPtr.ptr)
            if (rcPrep != SQLITE_OK) {
                throw sqliteError(db, "SQLite prepare error", rcPrep)
            }
            val stmt = stmtPtr.value
            if (stmt != null) {
                try {
                    var rc = sqlite3_step(stmt)
                    while (rc == SQLITE_ROW) {
                        rc = sqlite3_step(stmt)
                    }
                    if (rc != SQLITE_DONE) {
                        throw sqliteError(db, "SQLite step error", rc)
                    }
                } finally {
                    sqlite3_finalize(stmt)
                }
            }
            val next = tailPtr.value ?: break
            val consumed = (next.toLong() - cursor.toLong()).toInt()
            if (consumed <= 0) break
            remaining -= consumed
            cursor = next
        }
    }
    return (sqlite3_total_changes(db) - beforeTotal).coerceAtLeast(0)
}

private fun execSingleRaw(db: CPointer<sqlite3>, sql: String) {
    rejectNulSql(sql)
    memScoped {
        val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
        val rcPrep = sqlite3_prepare_v2(db, sql, -1, stmtPtr.ptr, null)
        if (rcPrep != SQLITE_OK) {
            throw sqliteError(db, "SQLite prepare error", rcPrep)
        }
        val stmt = stmtPtr.value ?: return
        try {
            var rc = sqlite3_step(stmt)
            while (rc == SQLITE_ROW) {
                rc = sqlite3_step(stmt)
            }
            if (rc != SQLITE_DONE) {
                throw sqliteError(db, "SQLite step error", rc)
            }
        } finally {
            sqlite3_finalize(stmt)
        }
    }
}

private class NativeSqliteConnection(
    private val db: CPointer<sqlite3>,
    private val isMemory: Boolean,
    val ownedByDriver: Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    private val onReleaseShared: (suspend (Boolean) -> Unit)?
) : SqlConnection {

    private val connMutex = Mutex()
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private val inTxFlag = AtomicBoolean(false)
    private val readOnlyFlag = AtomicBoolean(false)
    private val taintedFlag = AtomicBoolean(false)

    override val isClosed: Boolean get() = closedFlag.load()

    override val isInTransaction: Boolean
        get() = !closedFlag.load() && inTxFlag.load()

    private fun isQueryOnly(handle: CPointer<sqlite3>): Boolean = memScoped {
        val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
        val rcPrep = sqlite3_prepare_v2(handle, "PRAGMA query_only", -1, stmtPtr.ptr, null)
        if (rcPrep != SQLITE_OK) return true
        val stmt = stmtPtr.value ?: return false
        try {
            sqlite3_step(stmt) == SQLITE_ROW && sqlite3_column_int(stmt, 0) != 0
        } finally {
            sqlite3_finalize(stmt)
        }
    }

    override suspend fun isValid(): Boolean {
        if (closedFlag.load() || inTxFlag.load() || taintedFlag.load()) return false
        return connMutex.withLock {
            if (closedFlag.load() || inTxFlag.load() || taintedFlag.load()) return@withLock false
            withContext(ioDispatcher) {
                if (closedFlag.load()) return@withContext false
                val inTx = sqlite3_get_autocommit(db) == 0
                inTxFlag.store(inTx)
                if (inTx || taintedFlag.load()) return@withContext false
                !isQueryOnly(db)
            }
        }
    }

    private fun resetReadOnly(handle: CPointer<sqlite3>, forceCheck: Boolean = false) {
        if (readOnlyFlag.exchange(false) || (forceCheck && isQueryOnly(handle))) {
            val ok = runCatching { execSingleRaw(handle, "PRAGMA query_only = OFF") }.isSuccess &&
                !isQueryOnly(handle)
            if (!ok) {
                taintedFlag.store(true)
            }
        }
    }

    internal suspend fun <R> withDb(block: (CPointer<sqlite3>) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        withContext(ioDispatcher) {
            check(!closedFlag.load()) { "SQLite connection is closed" }
            try {
                block(db)
            } finally {
                // Keep inTxFlag synchronized while db is guaranteed open under connMutex (avoids UAF on close()).
                inTxFlag.store(sqlite3_get_autocommit(db) == 0)
            }
        }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        rejectNulSql(sql)
        return NativeSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        rejectNulSql(sql)
        return withDb { handle -> execScript(handle, sql) }
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withDb { handle ->
            if (readOnly) {
                execSingleRaw(handle, "PRAGMA query_only = ON")
                readOnlyFlag.store(true)
            }
            try {
                execSingleRaw(handle, sqliteBeginSql(readOnly, isMemory))
            } catch (t: Throwable) {
                if (readOnly) {
                    resetReadOnly(handle)
                }
                throw t
            }
        }
    }

    override suspend fun commit() {
        withDb { handle ->
            try {
                execSingleRaw(handle, "COMMIT")
            } finally {
                if (sqlite3_get_autocommit(handle) != 0) {
                    resetReadOnly(handle)
                }
            }
        }
    }

    override suspend fun rollback() {
        withDb { handle ->
            try {
                execSingleRaw(handle, "ROLLBACK")
            } catch (t: Throwable) {
                if (sqlite3_get_autocommit(handle) == 0) {
                    taintedFlag.store(true)
                }
                throw t
            } finally {
                if (sqlite3_get_autocommit(handle) != 0) {
                    resetReadOnly(handle)
                }
            }
        }
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        val quoted = quoteSqliteIdentifier(name)
        withDb { handle -> execSingleRaw(handle, "SAVEPOINT $quoted") }
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withDb { handle -> execSingleRaw(handle, "ROLLBACK TO SAVEPOINT $quoted") }
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withDb { handle -> execSingleRaw(handle, "RELEASE SAVEPOINT $quoted") }
    }

    override suspend fun listTables(schema: String?): List<String> {
        val masterTable = if (schema != null) "${quoteSqliteIdentifier(schema)}.sqlite_master" else "sqlite_master"
        val stmt = NativeSqlitePreparedStatement(
            this,
            "SELECT name FROM $masterTable WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
            returnKeys = false
        )
        return try {
            stmt.queryAllRows().mapNotNull { it.getString(1) }
        } finally {
            stmt.close()
        }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val prefix = if (schema != null) "${quoteSqliteIdentifier(schema)}." else ""
        val quotedTable = quoteSqliteIdentifier(tableName)
        val stmt = NativeSqlitePreparedStatement(this, "PRAGMA ${prefix}table_info($quotedTable)", returnKeys = false)
        return try {
            val rows = stmt.queryAllRows()
            val pkCount = rows.count { (it.getObject(6, Long::class) ?: 0L) > 0L }
            rows.map { row ->
                val name = row.getString(2).orEmpty()
                val typeStr = row.getString(3).orEmpty().uppercase()
                val notNull = (row.getObject(4, Long::class) ?: 0L) != 0L
                val defaultVal = row.getString(5)
                val isPk = (row.getObject(6, Long::class) ?: 0L) > 0L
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
        } finally {
            stmt.close()
        }
    }

    suspend fun releaseShared() {
        withContext(NonCancellable) {
            if (!releasedFlag.compareAndSet(false, true)) return@withContext
            try {
                connMutex.withLock {
                    closedFlag.store(true)
                    // Roll back any uncommitted transaction before returning shared :memory: handle to next waiter
                    withContext(ioDispatcher) {
                        if (sqlite3_get_autocommit(db) == 0) {
                            val rb = runCatching { execSingleRaw(db, "ROLLBACK") }
                            if (rb.isFailure || sqlite3_get_autocommit(db) == 0) {
                                taintedFlag.store(true)
                            }
                        }
                        resetReadOnly(db, forceCheck = true)
                        inTxFlag.store(false)
                    }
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
                readOnlyFlag.store(false)
                withContext(ioDispatcher) {
                    sqlite3_close_v2(db)
                }
            }
        }
    }
}

private class NativeSqlitePreparedStatement(
    private val conn: NativeSqliteConnection,
    private val sql: String,
    private val returnKeys: Boolean
) : SqlPreparedStatement {

    private val closed = AtomicBoolean(false)
    private val currentParams = LinkedHashMap<Int, Any?>()
    private val batchParams = mutableListOf<Map<Int, Any?>>()
    private val lastInsertedIds = mutableListOf<Long>()

    private fun checkOpen() {
        check(!closed.load()) { "Prepared statement is closed" }
        check(!conn.isClosed) { "SQLite connection is closed" }
    }

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        currentParams[index] = normalizeSqliteParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        currentParams[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        currentParams[index] = bytes
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        checkOpen()
        requireValidSqliteParamIndex(index)
        currentParams[index] = encodeSqliteArray(array)
    }

    override suspend fun executeQuery(): SqlResult = ListSqlResult(queryAllRows())

    internal suspend fun queryAllRows(): List<ListSqlRow> {
        checkOpen()
        val paramsSnapshot = LinkedHashMap(currentParams)
        return conn.withDb { db ->
            withPreparedStmt(db, paramsSnapshot) { stmt ->
                val colCount = sqlite3_column_count(stmt)
                val colNames = List(colCount) { i -> sqlite3_column_name(stmt, i)?.toKString() ?: "col_${i + 1}" }
                val indexMap = ListSqlRow.buildColumnIndexMap(colNames)
                val rows = mutableListOf<ListSqlRow>()
                while (true) {
                    val rc = sqlite3_step(stmt)
                    when (rc) {
                        SQLITE_ROW -> {
                            val values = List(colCount) { i -> readColumn(db, stmt, i) }
                            rows.add(ListSqlRow(colNames, values, indexMap))
                        }
                        SQLITE_DONE -> break
                        else -> {
                            throw sqliteError(db, "SQLite query error", rc)
                        }
                    }
                }
                rows
            }
        }
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastInsertedIds.clear()
        val paramsSnapshot = LinkedHashMap(currentParams)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)
        return conn.withDb { db ->
            withPreparedStmt(db, paramsSnapshot) { stmt ->
                val beforeTotal = sqlite3_total_changes(db)
                var rc = sqlite3_step(stmt)
                while (rc == SQLITE_ROW) {
                    rc = sqlite3_step(stmt)
                }
                if (rc != SQLITE_DONE) {
                    throw sqliteError(db, "SQLite update error", rc)
                }
                val changes = if (sqlite3_total_changes(db) == beforeTotal) {
                    0
                } else {
                    sqlite3_changes(db).coerceAtLeast(0)
                }
                if (captureKey && changes > 0) {
                    lastInsertedIds.add(sqlite3_last_insert_rowid(db))
                }
                changes
            }
        }
    }

    override suspend fun addBatch() {
        checkOpen()
        batchParams.add(LinkedHashMap(currentParams))
        currentParams.clear()
    }

    override suspend fun executeBatch(): IntArray {
        checkOpen()
        lastInsertedIds.clear()
        val items = batchParams.toList()
        batchParams.clear()
        if (items.isEmpty()) return IntArray(0)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)

        return conn.withDb { db ->
            memScoped {
                val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
                val rcPrep = sqlite3_prepare_v2(db, sql, -1, stmtPtr.ptr, null)
                if (rcPrep != SQLITE_OK) {
                    throw sqliteError(db, "SQLite prepare error", rcPrep)
                }
                val stmt = stmtPtr.value ?: throw SqlException("SQLite prepared statement is empty")
                try {
                    val counts = IntArray(items.size)
                    for (i in items.indices) {
                        sqlite3_reset(stmt)
                        sqlite3_clear_bindings(stmt)
                        for ((idx, value) in items[i]) {
                            bindParam(db, stmt, idx, value)
                        }
                        val beforeTotal = sqlite3_total_changes(db)
                        var rc = sqlite3_step(stmt)
                        while (rc == SQLITE_ROW) {
                            rc = sqlite3_step(stmt)
                        }
                        if (rc != SQLITE_DONE) {
                            throw sqliteError(db, "SQLite batch error", rc)
                        }
                        val changes = if (sqlite3_total_changes(db) == beforeTotal) {
                            0
                        } else {
                            sqlite3_changes(db).coerceAtLeast(0)
                        }
                        counts[i] = changes
                        if (captureKey && changes > 0) {
                            lastInsertedIds.add(sqlite3_last_insert_rowid(db))
                        }
                    }
                    counts
                } finally {
                    sqlite3_finalize(stmt)
                }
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
        currentParams.clear()
        batchParams.clear()
        lastInsertedIds.clear()
    }

    private inline fun <R> withPreparedStmt(
        db: CPointer<sqlite3>,
        params: Map<Int, Any?>,
        block: (CPointer<sqlite3_stmt>) -> R
    ): R {
        memScoped {
            val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
            val rcPrep = sqlite3_prepare_v2(db, sql, -1, stmtPtr.ptr, null)
            if (rcPrep != SQLITE_OK) {
                throw sqliteError(db, "SQLite prepare error", rcPrep)
            }
            val stmt = stmtPtr.value ?: throw SqlException("SQLite prepared statement is empty")
            try {
                for ((idx, value) in params) {
                    bindParam(db, stmt, idx, value)
                }
                return block(stmt)
            } finally {
                sqlite3_finalize(stmt)
            }
        }
    }

    private fun bindParam(db: CPointer<sqlite3>, stmt: CPointer<sqlite3_stmt>, index: Int, value: Any?) {
        val rc = when (value) {
            null -> sqlite3_bind_null(stmt, index)
            is Long -> sqlite3_bind_int64(stmt, index, value)
            is Int -> sqlite3_bind_int(stmt, index, value)
            is Double -> sqlite3_bind_double(stmt, index, value)
            is Float -> sqlite3_bind_double(stmt, index, value.toDouble())
            is ByteArray -> {
                if (value.isEmpty()) {
                    // SQLite treats a NULL pointer in sqlite3_bind_blob as SQL NULL; pass a non-null sentinel with len=0.
                    EMPTY_BLOB_SENTINEL.usePinned { pinned ->
                        sqlite3_bind_blob(stmt, index, pinned.addressOf(0), 0, SQLITE_TRANSIENT)
                    }
                } else {
                    value.usePinned { pinned ->
                        sqlite3_bind_blob(stmt, index, pinned.addressOf(0), value.size, SQLITE_TRANSIENT)
                    }
                }
            }
            else -> {
                val bytes = value.toString().encodeToByteArray()
                if (bytes.isEmpty()) {
                    sqlite3_bind_text(stmt, index, "", 0, SQLITE_TRANSIENT)
                } else {
                    bytes.usePinned { pinned ->
                        sqlite3_bind_text(stmt, index, pinned.addressOf(0).reinterpret(), bytes.size, SQLITE_TRANSIENT)
                    }
                }
            }
        }
        if (rc != SQLITE_OK) {
            val extRc = sqlite3_extended_errcode(db).takeIf { it != SQLITE_OK } ?: rc
            val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite bind error $extRc"
            throw SqlException("SQLite bind failed at index $index: $msg", errorCode = extRc)
        }
    }

    private fun readColumn(db: CPointer<sqlite3>, stmt: CPointer<sqlite3_stmt>, colIndex: Int): Any? {
        return when (sqlite3_column_type(stmt, colIndex)) {
            SQLITE_NULL -> null
            SQLITE_INTEGER -> sqlite3_column_int64(stmt, colIndex)
            SQLITE_FLOAT -> sqlite3_column_double(stmt, colIndex)
            SQLITE_TEXT -> {
                val ptr = sqlite3_column_text(stmt, colIndex)
                val len = sqlite3_column_bytes(stmt, colIndex)
                if (ptr == null) {
                    val err = sqlite3_extended_errcode(db)
                    if (err != SQLITE_OK && err != SQLITE_ROW && err != SQLITE_DONE) {
                        throw SqlException(sqlite3_errmsg(db)?.toKString() ?: "SQLite text read error $err", errorCode = err)
                    }
                    ""
                } else if (len == 0) {
                    ""
                } else {
                    ptr.readBytes(len).decodeToString()
                }
            }
            SQLITE_BLOB -> {
                val ptr = sqlite3_column_blob(stmt, colIndex)
                val len = sqlite3_column_bytes(stmt, colIndex)
                if (ptr == null) {
                    val err = sqlite3_extended_errcode(db)
                    if (err != SQLITE_OK && err != SQLITE_ROW && err != SQLITE_DONE) {
                        throw SqlException(sqlite3_errmsg(db)?.toKString() ?: "SQLite blob read error $err", errorCode = err)
                    }
                    ByteArray(0)
                } else if (len == 0) {
                    ByteArray(0)
                } else {
                    ptr.readBytes(len)
                }
            }
            else -> null
        }
    }
}
