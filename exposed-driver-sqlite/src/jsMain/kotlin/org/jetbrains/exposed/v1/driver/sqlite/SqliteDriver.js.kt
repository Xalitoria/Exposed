@file:Suppress("UnsafeCastFromDynamic")

package org.jetbrains.exposed.v1.driver.sqlite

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
    mod ?: error("Node.js built-in 'node:sqlite' module is not available in this JS runtime (requires Node.js >= 22.5).")
}

private fun openNodeSqliteDb(path: String): dynamic {
    val ctor = nodeSqliteModule.DatabaseSync
    return js("new ctor(path, { readBigInts: true })")
}

private fun byteArrayToUint8Array(bytes: ByteArray): Uint8Array {
    val arr = Uint8Array(bytes.size)
    val dyn: dynamic = arr
    for (i in bytes.indices) {
        dyn[i] = bytes[i].toInt() and 0xFF
    }
    return arr
}

private fun jsNumericToLong(value: dynamic): Long {
    if (value == null || value === undefined) return 0L
    val t = js("typeof value") as String
    return when (t) {
        "bigint" -> value.toString().toLong()
        "number" -> (value as Number).toLong()
        else -> value.toString().toLong()
    }
}

private fun jsValueToKotlin(value: dynamic): Any? {
    if (value == null || value === undefined) return null
    val isView = js("ArrayBuffer.isView(value)") as Boolean
    if (isView) {
        val bytes = js("new Uint8Array(value.buffer, value.byteOffset, value.byteLength)")
        val len = bytes.length as Int
        return ByteArray(len) { i -> (bytes[i] as Int).toByte() }
    }
    val t = js("typeof value") as String
    return when (t) {
        "bigint" -> value.toString().toLong()
        "number" -> (value as Number).toDouble()
        "string" -> value as String
        "boolean" -> value as Boolean
        else -> value.toString()
    }
}

private fun kotlinToJsParam(value: Any?): dynamic = when (value) {
    null -> null
    is ByteArray -> byteArrayToUint8Array(value)
    is Long -> {
        val s = value.toString()
        js("BigInt(s)")
    }
    else -> value
}

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val mutex = Mutex()
    private var sharedDb: dynamic = null
    private val closed = AtomicBoolean(false)

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String by lazy { detectVersion() }
    override val version: Version by lazy { Version.from(fullVersion) }
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean get() = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = config.path != ":memory:"

    private fun detectVersion(): String {
        val db = openNodeSqliteDb(":memory:")
        return try {
            val stmt = db.prepare("SELECT sqlite_version() AS v")
            val row = stmt.get()
            (row?.v as? String) ?: "3.45.0"
        } finally {
            db.close()
        }
    }

    private fun createNodeDb(): dynamic {
        val db = try {
            openNodeSqliteDb(config.path)
        } catch (t: Throwable) {
            throw SqlException("Failed to open SQLite database '${config.path}': ${t.message}", t)
        }
        try {
            if (config.busyTimeoutMs > 0) {
                db.exec("PRAGMA busy_timeout = ${config.busyTimeoutMs}")
            }
            db.exec("PRAGMA foreign_keys = ${if (config.foreignKeys) "ON" else "OFF"}")
            if (config.walMode && config.path != ":memory:") {
                db.exec("PRAGMA journal_mode = WAL")
            }
            return db
        } catch (t: Throwable) {
            runCatching { db.close() }
            throw SqlException("Failed to initialize SQLite database '${config.path}': ${t.message}", t)
        }
    }

    override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        val isMemory = config.path == ":memory:"
        return if (isMemory) {
            mutex.lock()
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                if (sharedDb == null) {
                    sharedDb = createNodeDb()
                }
                JsSqliteConnection(
                    db = sharedDb,
                    isMemory = true,
                    ownedByDriver = true,
                    unlockOnRelease = { mutex.unlock() }
                )
            } catch (t: Throwable) {
                mutex.unlock()
                throw t
            }
        } else {
            val db = createNodeDb()
            if (closed.load()) {
                runCatching { db.close() }
                error("SqliteDriver is closed")
            }
            JsSqliteConnection(
                db = db,
                isMemory = false,
                ownedByDriver = false,
                unlockOnRelease = null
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

    override suspend fun close() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (!closed.compareAndSet(false, true)) return@withLock
                val db = sharedDb
                sharedDb = null
                if (db != null) {
                    runCatching { db.close() }
                }
            }
        }
    }
}

private class JsSqliteConnection(
    private val db: dynamic,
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

    internal suspend fun <R> withDb(block: (dynamic) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        try {
            block(db)
        } catch (e: SqlException) {
            throw e
        } catch (t: Throwable) {
            throw SqlException(t.message, t)
        }
    }

    private fun totalChanges(handle: dynamic): Long {
        val stmt = handle.prepare("SELECT total_changes() AS c")
        val row = stmt.get()
        return jsNumericToLong(row?.c)
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        return JsSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int = withDb { handle ->
        val before = totalChanges(handle)
        handle.exec(sql)
        (totalChanges(handle) - before).toInt().coerceAtLeast(0)
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withDb { handle ->
            handle.exec(sqliteBeginSql(readOnly, isMemory))
            inTxFlag.store(true)
        }
    }

    override suspend fun commit() {
        withDb { handle ->
            handle.exec("COMMIT")
            inTxFlag.store(false)
        }
    }

    override suspend fun rollback() {
        withDb { handle ->
            try {
                handle.exec("ROLLBACK")
            } finally {
                inTxFlag.store(false)
            }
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
            connMutex.withLock {
                closedFlag.store(true)
                if (inTxFlag.exchange(false)) {
                    runCatching { db.exec("ROLLBACK") }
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
            stmt.setReturnArrays(true)
            val colsDyn = stmt.columns()
            val colCount = colsDyn.length as Int
            val colNames = List(colCount) { i -> colsDyn[i].name as String }
            val jsArgs = orderedJsParams(paramsSnapshot)
            val rowsDyn = stmt.all.apply(stmt, jsArgs)
            val rowCount = rowsDyn.length as Int
            val rows = List(rowCount) { rIdx ->
                val rowArr = rowsDyn[rIdx]
                val values = List(colCount) { cIdx -> jsValueToKotlin(rowArr[cIdx]) }
                ListSqlRow(colNames, values)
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
            val info = stmt.run.apply(stmt, jsArgs)
            val changes = jsNumericToLong(info.changes).toInt()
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
                val info = stmt.run.apply(stmt, jsArgs)
                val changes = jsNumericToLong(info.changes).toInt()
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
        val rows = lastInsertedIds.map { id -> ListSqlRow(listOf("last_insert_rowid()"), listOf(id)) }
        return ListSqlResult(rows)
    }

    override suspend fun close() {
        closed.store(true)
        currentParams.clear()
        batchParams.clear()
        lastInsertedIds.clear()
    }
}
