@file:Suppress("UnsafeCastFromDynamic")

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
import org.khronos.webgl.Uint8Array
import kotlin.concurrent.atomics.AtomicBoolean

private val nodeSqliteModule: dynamic by lazy {
    val mod = js(
        """
        (function() {
            if (typeof process !== 'undefined' && typeof process.getBuiltinModule === 'function') {
                var m = process.getBuiltinModule('node:sqlite');
                if (m) return m;
            }
            if (typeof require === 'function') {
                return require('node:sqlite');
            }
            return null;
        })()
        """
    )
    mod ?: error(
        "Node.js built-in 'node:sqlite' module is not available in this JS runtime " +
            "(requires Node.js >= 22.16 / >= 24.0)."
    )
}

private fun openNodeSqliteDb(path: String): dynamic {
    val ctor = nodeSqliteModule.DatabaseSync
    return js("new ctor(path, { readBigInts: true })")
}

private const val JS_MIN_SAFE_INTEGER = -9007199254740991L
private const val JS_MAX_SAFE_INTEGER = 9007199254740991L

private fun wrapJsSqliteError(t: Throwable): SqlException {
    if (t is SqlException) return t
    val code = (t.asDynamic().errcode as? Int) ?: 0
    return SqlException(t.message, t, errorCode = code)
}

private fun byteArrayToUint8Array(bytes: ByteArray): Uint8Array {
    val arr = Uint8Array(bytes.size)
    if (bytes.isNotEmpty()) {
        val src: dynamic = bytes.asDynamic()
        val view = js("new Uint8Array(src.buffer, src.byteOffset, src.byteLength)") as Uint8Array
        arr.set(view)
    }
    return arr
}

private fun jsBigIntToLong(value: dynamic): Long {
    val isSafe = js("value >= -9007199254740991 && value <= 9007199254740991") as Boolean
    return if (isSafe) {
        (js("Number(value)") as Double).toLong()
    } else {
        value.toString().toLong()
    }
}

private fun jsNumericToLong(value: dynamic): Long {
    if (value == null || value === undefined) return 0L
    val t = js("typeof value") as String
    return when (t) {
        "bigint" -> jsBigIntToLong(value)
        "number" -> (value as Number).toLong()
        else -> value.toString().toLong()
    }
}

private fun jsValueToKotlin(value: dynamic): Any? {
    if (value == null || value === undefined) return null
    val isView = js("ArrayBuffer.isView(value)") as Boolean
    if (isView) {
        val len = value.byteLength as Int
        val result = ByteArray(len)
        if (len > 0) {
            val src: dynamic = js("new Int8Array(value.buffer, value.byteOffset, value.byteLength)")
            result.asDynamic().set(src)
        }
        return result
    }
    val t = js("typeof value") as String
    return when (t) {
        "bigint" -> jsBigIntToLong(value)
        "number" -> (value as Number).toDouble()
        "string" -> value as String
        "boolean" -> value as Boolean
        else -> value.toString()
    }
}

private fun kotlinToJsParam(value: Any?): dynamic = when (value) {
    null -> null
    is ByteArray -> byteArrayToUint8Array(value)
    is Long -> if (value in JS_MIN_SAFE_INTEGER..JS_MAX_SAFE_INTEGER) {
        // Construct BigInt directly from an exact JS Number (no decimal string allocation)
        // while keeping SQLITE_INTEGER binding semantics in node:sqlite.
        val n = value.toDouble()
        js("BigInt(n)")
    } else {
        val s = value.toString()
        js("BigInt(s)")
    }
    else -> value
}

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val isMemory: Boolean = isSqliteMemoryPath(config.path)
    private val mutex = Mutex()
    private var sharedDb: dynamic = null
    private val closed = AtomicBoolean(false)
    private val sharedTainted = AtomicBoolean(false)

    actual override val url: String = "sqlite:${config.path}"
    actual override val vendor: String = "sqlite"
    actual override val dialect: DatabaseDialect = SQLiteDialect()
    actual override val fullVersion: String get() = cachedVersion
    actual override val version: Version get() = cachedParsedVersion
    actual override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean get() = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = !isMemory

    private fun createNodeDb(): dynamic {
        val db = try {
            openNodeSqliteDb(config.path)
        } catch (t: Throwable) {
            throw wrapJsSqliteError(t)
        }
        try {
            if (config.busyTimeoutMs > 0) {
                db.exec("PRAGMA busy_timeout = ${config.busyTimeoutMs}")
            }
            db.exec("PRAGMA foreign_keys = ${if (config.foreignKeys) "ON" else "OFF"}")
            if (config.walMode && !isMemory) {
                db.exec("PRAGMA journal_mode = WAL")
            }
            return db
        } catch (t: Throwable) {
            try {
                db.close()
            } catch (_: Throwable) {
            }
            throw wrapJsSqliteError(t)
        }
    }

    private fun closeSharedLocked() {
        val db = sharedDb
        sharedDb = null
        if (db != null) {
            try {
                db.close()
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

    actual override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        return if (isMemory) {
            check(!sharedTainted.load()) { "Shared SQLite in-memory connection is tainted and cannot be reused" }
            mutex.lock()
            var handedOff = false
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                check(!sharedTainted.load()) { "Shared SQLite in-memory connection is tainted and cannot be reused" }
                if (sharedDb == null) {
                    sharedDb = createNodeDb()
                }
                check(!closed.load()) { "SqliteDriver is closed" }
                val wrapped = JsSqliteConnection(
                    db = sharedDb,
                    isMemory = true,
                    ownedByDriver = true,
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
            val db = createNodeDb()
            if (closed.load()) {
                try {
                    db.close()
                } catch (_: Throwable) {
                }
                error("SqliteDriver is closed")
            }
            JsSqliteConnection(
                db = db,
                isMemory = false,
                ownedByDriver = false,
                onReleaseShared = null
            )
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is JsSqliteConnection && connection.ownedByDriver) {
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

    companion object {
        private val cachedVersion: String by lazy {
            val db = openNodeSqliteDb(":memory:")
            try {
                val stmt = db.prepare("SELECT sqlite_version() AS v")
                val row = stmt.get()
                (row?.v as? String) ?: "3.45.0"
            } finally {
                db.close()
            }
        }
        private val cachedParsedVersion: Version by lazy { Version.from(cachedVersion) }
    }
}

private class JsSqliteConnection(
    private val db: dynamic,
    private val isMemory: Boolean,
    val ownedByDriver: Boolean,
    private val onReleaseShared: (suspend (Boolean) -> Unit)?
) : SqlConnection {

    private val connMutex = Mutex()
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private val inTxFlag = AtomicBoolean(false)
    private val readOnlyFlag = AtomicBoolean(false)
    private val taintedFlag = AtomicBoolean(false)

    override val isClosed: Boolean get() = closedFlag.load()
    override val isInTransaction: Boolean get() = !closedFlag.load() && inTxFlag.load()

    private fun readIsTransactionOrNull(handle: dynamic): Boolean? = try {
        val prop: dynamic = handle.isTransaction
        if (js("typeof prop === 'boolean'") as Boolean) prop as Boolean else null
    } catch (_: Throwable) {
        null
    }

    private fun checkIsInTransaction(handle: dynamic): Boolean {
        readIsTransactionOrNull(handle)?.let { return it }
        return try {
            handle.exec("BEGIN")
            try {
                handle.exec("ROLLBACK")
            } catch (rb: Throwable) {
                if (!isNoActiveTransactionError(rb.message)) {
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
    }

    private fun isQueryOnly(handle: dynamic): Boolean = try {
        val stmt = handle.prepare("PRAGMA query_only")
        val row = stmt.get()
        jsNumericToLong(row?.query_only) != 0L
    } catch (_: Throwable) {
        true
    }

    override suspend fun isValid(): Boolean =
        !(closedFlag.load() || inTxFlag.load() || taintedFlag.load()) && connMutex.withLock {
            if (closedFlag.load() || inTxFlag.load() || taintedFlag.load()) return@withLock false
            val inTx = checkIsInTransaction(db)
            inTxFlag.store(inTx)
            if (inTx || taintedFlag.load()) return@withLock false
            !isQueryOnly(db)
        }

    private fun resetReadOnly(handle: dynamic, forceCheck: Boolean = false) {
        if (readOnlyFlag.exchange(false) || (forceCheck && isQueryOnly(handle))) {
            val ok = runCatching { handle.exec("PRAGMA query_only = OFF") }.isSuccess &&
                !isQueryOnly(handle)
            if (!ok) {
                taintedFlag.store(true)
            }
        }
    }

    suspend fun <R> withDb(block: (dynamic) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        try {
            block(db)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SqlException) {
            throw e
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (t: Throwable) {
            throw wrapJsSqliteError(t)
        } finally {
            readIsTransactionOrNull(db)?.let { inTxFlag.store(it) }
        }
    }

    fun totalChanges(handle: dynamic): Long {
        val stmt = handle.prepare("SELECT total_changes() AS c")
        val row = stmt.get()
        return jsNumericToLong(row?.c)
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        rejectNulSql(sql)
        return JsSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        rejectNulSql(sql)
        return withDb { handle ->
            val before = totalChanges(handle)
            try {
                handle.exec(sql)
            } finally {
                if (readIsTransactionOrNull(handle) == null && mayAlterSqliteTransaction(sql)) {
                    inTxFlag.store(checkIsInTransaction(handle))
                }
            }
            (totalChanges(handle) - before).toInt().coerceAtLeast(0)
        }
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withDb { handle ->
            if (readOnly) {
                handle.exec("PRAGMA query_only = ON")
                readOnlyFlag.store(true)
            }
            try {
                handle.exec(sqliteBeginSql(readOnly, isMemory))
                inTxFlag.store(true)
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
            handle.exec("COMMIT")
            inTxFlag.store(false)
            resetReadOnly(handle)
        }
    }

    override suspend fun rollback() {
        withDb { handle ->
            try {
                handle.exec("ROLLBACK")
                inTxFlag.store(false)
            } catch (t: Throwable) {
                taintedFlag.store(true)
                throw t
            }
            resetReadOnly(handle)
        }
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        val quoted = quoteSqliteIdentifier(name)
        withDb { handle -> handle.exec("SAVEPOINT $quoted") }
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withDb { handle -> handle.exec("ROLLBACK TO SAVEPOINT $quoted") }
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withDb { handle -> handle.exec("RELEASE SAVEPOINT $quoted") }
    }

    override suspend fun listTables(schema: String?): List<String> = withDb { handle ->
        val masterTable = if (schema != null) "${quoteSqliteIdentifier(schema)}.sqlite_master" else "sqlite_master"
        val stmt = handle.prepare("SELECT name FROM $masterTable WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")
        val rows = stmt.all()
        val len = rows.length as Int
        List(len) { i -> rows[i].name as String }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> = withDb { handle ->
        val prefix = if (schema != null) "${quoteSqliteIdentifier(schema)}." else ""
        val quotedTable = quoteSqliteIdentifier(tableName)
        val stmt = handle.prepare("PRAGMA ${prefix}table_info($quotedTable)")
        val rows = stmt.all()
        val len = rows.length as Int
        var pkCount = 0
        for (i in 0 until len) {
            if (jsNumericToLong(rows[i].pk) > 0L) pkCount++
        }
        List(len) { i ->
            val r = rows[i]
            val name = (r.name as? String).orEmpty()
            val typeStr = (r.type as? String).orEmpty().uppercase()
            val notNull = jsNumericToLong(r.notnull) != 0L
            val defaultVal = r.dflt_value as? String
            val isPk = jsNumericToLong(r.pk) > 0L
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
                    if (wasInTx || checkIsInTransaction(db)) {
                        val rb = runCatching { db.exec("ROLLBACK") }
                        if (rb.isFailure && !isNoActiveTransactionError(rb.exceptionOrNull()?.message)) {
                            taintedFlag.store(true)
                        } else if (!taintedFlag.load() && checkIsInTransaction(db)) {
                            taintedFlag.store(true)
                        }
                    }
                    resetReadOnly(db, forceCheck = true)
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
                runCatching { db.close() }
            }
        }
    }
}

private class JsSqlitePreparedStatement(
    private val conn: JsSqliteConnection,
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

    private fun orderedJsParams(params: Map<Int, Any?>): dynamic {
        val arr = js("[]")
        if (params.isEmpty()) return arr
        val maxIdx = params.keys.max()
        for (i in 1..maxIdx) {
            arr.push(kotlinToJsParam(params[i]))
        }
        return arr
    }

    override suspend fun executeQuery(): SqlResult {
        checkOpen()
        val paramsSnapshot = LinkedHashMap(currentParams)
        return conn.withDb { db ->
            val stmt = db.prepare(sql)
            // Return rows as positional arrays so JOINs with duplicate column names (e.g. `id`) never overwrite earlier columns.
            // Requires Node.js >= 22.16 / >= 24.0 for setReturnArrays(true) and columns().
            stmt.setReturnArrays(true)
            val colsDyn = stmt.columns()
            val colCount = colsDyn.length as Int
            val colNames = List(colCount) { i -> colsDyn[i].name as String }
            val indexMap = ListSqlRow.buildColumnIndexMap(colNames)
            val jsArgs = orderedJsParams(paramsSnapshot)
            val rowsDyn = stmt.all.apply(stmt, jsArgs)
            val rowCount = rowsDyn.length as Int
            val rows = List(rowCount) { rIdx ->
                val rowArr = rowsDyn[rIdx]
                val values = List(colCount) { cIdx -> jsValueToKotlin(rowArr[cIdx]) }
                ListSqlRow(colNames, values, indexMap)
            }
            ListSqlResult(rows)
        }
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastInsertedIds.clear()
        val paramsSnapshot = LinkedHashMap(currentParams)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)
        return conn.withDb { db ->
            val stmt = db.prepare(sql)
            val jsArgs = orderedJsParams(paramsSnapshot)
            val beforeTotal = conn.totalChanges(db)
            val info = stmt.run.apply(stmt, jsArgs)
            val rawChanges = jsNumericToLong(info.changes).toInt().coerceAtLeast(0)
            val changes = if (rawChanges > 0 && conn.totalChanges(db) == beforeTotal) 0 else rawChanges
            if (captureKey && changes > 0) {
                lastInsertedIds.add(jsNumericToLong(info.lastInsertRowid))
            }
            changes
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
            val stmt = db.prepare(sql)
            val counts = IntArray(items.size)
            for (i in items.indices) {
                val jsArgs = orderedJsParams(items[i])
                val beforeTotal = conn.totalChanges(db)
                val info = stmt.run.apply(stmt, jsArgs)
                val rawChanges = jsNumericToLong(info.changes).toInt().coerceAtLeast(0)
                val changes = if (rawChanges > 0 && conn.totalChanges(db) == beforeTotal) 0 else rawChanges
                counts[i] = changes
                if (captureKey && changes > 0) {
                    lastInsertedIds.add(jsNumericToLong(info.lastInsertRowid))
                }
            }
            counts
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
}
