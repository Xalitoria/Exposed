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

private val SQLITE_TRANSIENT: sqlite3_destructor_type? = (-1L).toCPointer()
private val EMPTY_BLOB_SENTINEL = byteArrayOf(0)

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val ioDispatcher: CoroutineDispatcher = config.ioDispatcher ?: PlatformIoDispatcher
    private val mutex = Mutex()
    private var sharedHandle: CPointer<sqlite3>? = null
    private val closed = AtomicBoolean(false)

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String = sqlite3_libversion()?.toKString() ?: "3.0.0"
    override val version: Version = Version.from(fullVersion)
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = config.path != ":memory:"

    private fun openHandle(): CPointer<sqlite3> {
        memScoped {
            val dbPtr = alloc<CPointerVar<sqlite3>>()
            val flags = SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE or SQLITE_OPEN_FULLMUTEX or SQLITE_OPEN_URI
            val rc = sqlite3_open_v2(config.path, dbPtr.ptr, flags, null)
            val db = dbPtr.value
            if (rc != SQLITE_OK || db == null) {
                val msg = db?.let { sqlite3_errmsg(it)?.toKString() } ?: "sqlite3_open_v2 failed with code $rc"
                if (db != null) sqlite3_close_v2(db)
                throw SqlException("Failed to open SQLite database '${config.path}': $msg", errorCode = rc)
            }
            try {
                if (config.busyTimeoutMs > 0) {
                    sqlite3_busy_timeout(db, config.busyTimeoutMs)
                }
                execSingleRaw(db, "PRAGMA foreign_keys = ${if (config.foreignKeys) "ON" else "OFF"}")
                if (config.walMode && config.path != ":memory:") {
                    execSingleRaw(db, "PRAGMA journal_mode = WAL")
                }
                return db
            } catch (t: Throwable) {
                sqlite3_close_v2(db)
                throw t
            }
        }
    }

    override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        val isMemory = config.path == ":memory:"
        return if (isMemory) {
            mutex.lock()
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                val handle = sharedHandle ?: withContext(ioDispatcher) { openHandle() }.also { sharedHandle = it }
                NativeSqliteConnection(
                    db = handle,
                    isMemory = true,
                    ownedByDriver = true,
                    ioDispatcher = ioDispatcher,
                    unlockOnRelease = { mutex.unlock() }
                )
            } catch (t: Throwable) {
                mutex.unlock()
                throw t
            }
        } else {
            val handle = withContext(ioDispatcher) { openHandle() }
            if (closed.load()) {
                withContext(NonCancellable + ioDispatcher) { sqlite3_close_v2(handle) }
                error("SqliteDriver is closed")
            }
            NativeSqliteConnection(
                db = handle,
                isMemory = false,
                ownedByDriver = false,
                ioDispatcher = ioDispatcher,
                unlockOnRelease = null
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

    override suspend fun close() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (!closed.compareAndSet(false, true)) return@withLock
                val h = sharedHandle
                sharedHandle = null
                if (h != null) {
                    withContext(ioDispatcher) {
                        sqlite3_close_v2(h)
                    }
                }
            }
        }
    }
}

/**
 * Splits a multi-statement SQL script cleanly on top-level semicolons (respecting quotes & SQL comments)
 * and executes each statement via [execSingleRaw], returning the total affected row count.
 */
private fun execScript(db: CPointer<sqlite3>, sql: String): Int {
    val beforeTotal = sqlite3_total_changes(db)
    for (part in splitSqliteStatements(sql)) {
        execSingleRaw(db, part)
    }
    return (sqlite3_total_changes(db) - beforeTotal).coerceAtLeast(0)
}

private fun execSingleRaw(db: CPointer<sqlite3>, sql: String) {
    memScoped {
        val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
        val rcPrep = sqlite3_prepare_v2(db, sql, -1, stmtPtr.ptr, null)
        if (rcPrep != SQLITE_OK) {
            val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite prepare error $rcPrep"
            throw SqlException("SQLite error preparing '$sql': $msg", errorCode = rcPrep)
        }
        val stmt = stmtPtr.value ?: return
        try {
            var rc = sqlite3_step(stmt)
            while (rc == SQLITE_ROW) {
                rc = sqlite3_step(stmt)
            }
            if (rc != SQLITE_DONE) {
                val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite step error $rc"
                throw SqlException("SQLite error executing '$sql': $msg", errorCode = rc)
            }
        } finally {
            sqlite3_finalize(stmt)
        }
    }
}

internal fun splitSqliteStatements(sql: String): List<String> {
    val result = mutableListOf<String>()
    val sb = StringBuilder()
    var i = 0
    var activeQuote: Char? = null
    while (i < sql.length) {
        val c = sql[i]
        if (activeQuote != null) {
            sb.append(c)
            if (c == activeQuote) {
                if (i + 1 < sql.length && sql[i + 1] == activeQuote) {
                    sb.append(activeQuote)
                    i += 2
                    continue
                }
                activeQuote = null
            }
            i++
            continue
        }
        when {
            c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                val nl = sql.indexOf('\n', i + 2)
                if (nl < 0) {
                    sb.append(sql.substring(i))
                    i = sql.length
                } else {
                    sb.append(sql.substring(i, nl + 1))
                    i = nl + 1
                }
            }
            c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                val end = sql.indexOf("*/", i + 2)
                if (end < 0) {
                    sb.append(sql.substring(i))
                    i = sql.length
                } else {
                    sb.append(sql.substring(i, end + 2))
                    i = end + 2
                }
            }
            c == '\'' || c == '"' || c == '`' -> {
                activeQuote = c
                sb.append(c)
                i++
            }
            c == ';' -> {
                val stmt = sb.toString().trim()
                if (stmt.isNotEmpty()) result.add(stmt)
                sb.clear()
                i++
            }
            else -> {
                sb.append(c)
                i++
            }
        }
    }
    val tail = sb.toString().trim()
    if (tail.isNotEmpty()) result.add(tail)
    return result
}

private class NativeSqliteConnection(
    private val db: CPointer<sqlite3>,
    private val isMemory: Boolean,
    val ownedByDriver: Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    private val unlockOnRelease: (() -> Unit)?
) : SqlConnection {

    private val connMutex = Mutex()
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)

    override val isClosed: Boolean get() = closedFlag.load()

    override val isInTransaction: Boolean
        get() = !closedFlag.load() && sqlite3_get_autocommit(db) == 0

    internal suspend fun <R> withDb(block: (CPointer<sqlite3>) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        withContext(ioDispatcher) {
            check(!closedFlag.load()) { "SQLite connection is closed" }
            block(db)
        }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        return NativeSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int = withDb { handle ->
        execScript(handle, sql)
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withDb { handle ->
            execSingleRaw(handle, sqliteBeginSql(readOnly, isMemory))
        }
    }

    override suspend fun commit() {
        withDb { handle ->
            execSingleRaw(handle, "COMMIT")
        }
    }

    override suspend fun rollback() {
        withDb { handle ->
            execSingleRaw(handle, "ROLLBACK")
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
            connMutex.withLock {
                closedFlag.store(true)
                // Roll back any uncommitted transaction before returning shared :memory: handle to next waiter
                withContext(ioDispatcher) {
                    if (sqlite3_get_autocommit(db) == 0) {
                        runCatching { execSingleRaw(db, "ROLLBACK") }
                    }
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
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = normalizeSqliteParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = bytes
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        checkOpen()
        require(index >= 1) { "Parameter index must be >= 1, got $index" }
        currentParams[index] = array.joinToString(prefix = "[", postfix = "]") { it?.toString() ?: "null" }
    }

    override suspend fun executeQuery(): SqlResult = ListSqlResult(queryAllRows())

    internal suspend fun queryAllRows(): List<ListSqlRow> {
        checkOpen()
        val paramsSnapshot = LinkedHashMap(currentParams)
        return conn.withDb { db ->
            withPreparedStmt(db, paramsSnapshot) { stmt ->
                val colCount = sqlite3_column_count(stmt)
                val colNames = List(colCount) { i -> sqlite3_column_name(stmt, i)?.toKString() ?: "col_${i + 1}" }
                val rows = mutableListOf<ListSqlRow>()
                while (true) {
                    val rc = sqlite3_step(stmt)
                    when (rc) {
                        SQLITE_ROW -> {
                            val values = List(colCount) { i -> readColumn(db, stmt, i) }
                            rows.add(ListSqlRow(colNames, values))
                        }
                        SQLITE_DONE -> break
                        else -> {
                            val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite query error $rc"
                            throw SqlException("SQLite query failed ($sql): $msg", errorCode = rc)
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
                    val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite update error $rc"
                    throw SqlException("SQLite update failed ($sql): $msg", errorCode = rc)
                }
                val changes = (sqlite3_total_changes(db) - beforeTotal).coerceAtLeast(0)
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
                    val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite prepare error $rcPrep"
                    throw SqlException("SQLite prepare failed ($sql): $msg", errorCode = rcPrep)
                }
                val stmt = stmtPtr.value ?: throw SqlException("SQLite prepared statement is null for '$sql'")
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
                            val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite batch error $rc"
                            throw SqlException("SQLite batch update failed ($sql): $msg", errorCode = rc)
                        }
                        val changes = (sqlite3_total_changes(db) - beforeTotal).coerceAtLeast(0)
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
        val rows = lastInsertedIds.map { id -> ListSqlRow(listOf("last_insert_rowid()"), listOf(id)) }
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
                val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite prepare error $rcPrep"
                throw SqlException("SQLite prepare failed ($sql): $msg", errorCode = rcPrep)
            }
            val stmt = stmtPtr.value ?: throw SqlException("SQLite prepared statement is null for '$sql'")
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
            val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite bind error $rc"
            throw SqlException("SQLite bind failed at index $index: $msg", errorCode = rc)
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
                    val err = sqlite3_errcode(db)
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
                    val err = sqlite3_errcode(db)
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
