@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.jetbrains.exposed.v1.driver.sqlite

import cnames.structs.sqlite3
import cnames.structs.sqlite3_stmt
import kotlinx.cinterop.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.driver.sqlite.cinterop.*
import org.jetbrains.exposed.v1.exceptions.SqlException

private val SQLITE_TRANSIENT: sqlite3_destructor_type? = (-1L).toCPointer()

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val mutex = Mutex()
    private var sharedHandle: CPointer<sqlite3>? = null
    private var closed = false

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String = sqlite3_libversion()?.toKString() ?: "3.0.0"
    override val version: Version = Version.from(fullVersion)
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false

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
            if (config.busyTimeoutMs > 0) {
                sqlite3_busy_timeout(db, config.busyTimeoutMs)
            }
            if (config.foreignKeys) {
                execRaw(db, "PRAGMA foreign_keys = ON")
            }
            if (config.walMode && config.path != ":memory:") {
                execRaw(db, "PRAGMA journal_mode = WAL")
            }
            return db
        }
    }

    override suspend fun openConnection(): SqlConnection {
        check(!closed) { "SqliteDriver is closed" }
        val isMemory = config.path == ":memory:"
        return if (isMemory) {
            mutex.lock()
            try {
                val handle = sharedHandle ?: openHandle().also { sharedHandle = it }
                NativeSqliteConnection(handle, ownedByDriver = true, unlockOnRelease = { mutex.unlock() })
            } catch (t: Throwable) {
                mutex.unlock()
                throw t
            }
        } else {
            NativeSqliteConnection(openHandle(), ownedByDriver = false, unlockOnRelease = null)
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is NativeSqliteConnection && connection.ownedByDriver) {
            connection.releaseShared()
        } else {
            connection.close()
        }
    }

    override suspend fun close() {
        mutex.withLock {
            if (closed) return
            closed = true
            sharedHandle?.let { sqlite3_close_v2(it) }
            sharedHandle = null
        }
    }
}

private fun execRaw(db: CPointer<sqlite3>, sql: String): Int {
    memScoped {
        val stmtPtr = alloc<CPointerVar<sqlite3_stmt>>()
        val rcPrep = sqlite3_prepare_v2(db, sql, -1, stmtPtr.ptr, null)
        if (rcPrep != SQLITE_OK) {
            val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite prepare error $rcPrep"
            throw SqlException("SQLite error preparing '$sql': $msg", errorCode = rcPrep)
        }
        val stmt = stmtPtr.value ?: return 0
        try {
            var rc = sqlite3_step(stmt)
            while (rc == SQLITE_ROW) {
                rc = sqlite3_step(stmt)
            }
            if (rc != SQLITE_DONE) {
                val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite step error $rc"
                throw SqlException("SQLite error executing '$sql': $msg", errorCode = rc)
            }
            return sqlite3_changes(db)
        } finally {
            sqlite3_finalize(stmt)
        }
    }
}

private class NativeSqliteConnection(
    private val db: CPointer<sqlite3>,
    val ownedByDriver: Boolean,
    private val unlockOnRelease: (() -> Unit)?
) : SqlConnection {

    private var released = false
    override var isClosed: Boolean = false
        private set

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!isClosed) { "Connection is closed" }
        return NativeSqlitePreparedStatement(db, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        check(!isClosed) { "Connection is closed" }
        return execRaw(db, sql)
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        execRaw(db, "BEGIN")
    }

    override suspend fun commit() {
        execRaw(db, "COMMIT")
    }

    override suspend fun rollback() {
        execRaw(db, "ROLLBACK")
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        execRaw(db, "SAVEPOINT \"$name\"")
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        execRaw(db, "ROLLBACK TO SAVEPOINT \"${savepoint.name}\"")
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        execRaw(db, "RELEASE SAVEPOINT \"${savepoint.name}\"")
    }

    override suspend fun listTables(schema: String?): List<String> {
        val stmt = NativeSqlitePreparedStatement(
            db,
            "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
            returnKeys = false
        )
        return try {
            val rows = stmt.queryAllRows()
            rows.mapNotNull { it.getString(1) }
        } finally {
            stmt.close()
        }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val escaped = tableName.replace("\"", "\"\"")
        val stmt = NativeSqlitePreparedStatement(db, "PRAGMA table_info(\"$escaped\")", returnKeys = false)
        return try {
            stmt.queryAllRows().map { row ->
                val name = row.getString(2).orEmpty()
                val typeStr = row.getString(3).orEmpty().uppercase()
                val notNull = (row.getObject(4, Long::class) ?: 0L) != 0L
                val defaultVal = row.getString(5)
                val isPk = (row.getObject(6, Long::class) ?: 0L) != 0L
                val sqlTypeCode = when {
                    typeStr.contains("INT") -> SqlTypes.INTEGER
                    typeStr.contains("CHAR") || typeStr.contains("TEXT") || typeStr.contains("CLOB") -> SqlTypes.VARCHAR
                    typeStr.contains("BLOB") -> SqlTypes.BLOB
                    typeStr.contains("REAL") || typeStr.contains("FLOA") || typeStr.contains("DOUB") -> SqlTypes.DOUBLE
                    else -> SqlTypes.NUMERIC
                }
                ColumnMetadata(
                    name = name,
                    jdbcType = sqlTypeCode,
                    sqlType = typeStr,
                    nullable = !notNull,
                    size = null,
                    scale = null,
                    autoIncrement = isPk && typeStr == "INTEGER",
                    defaultDbValue = defaultVal,
                    comment = null
                )
            }
        } finally {
            stmt.close()
        }
    }

    fun releaseShared() {
        if (!released) {
            released = true
            unlockOnRelease?.invoke()
        }
    }

    override suspend fun close() {
        if (isClosed) return
        isClosed = true
        if (ownedByDriver) {
            releaseShared()
        } else {
            sqlite3_close_v2(db)
        }
    }
}

private class NativeSqlitePreparedStatement(
    private val db: CPointer<sqlite3>,
    private val sql: String,
    private val returnKeys: Boolean
) : SqlPreparedStatement {

    private val currentParams = LinkedHashMap<Int, Any?>()
    private val batchParams = mutableListOf<Map<Int, Any?>>()
    private var lastInsertedId: Long? = null

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
        currentParams[index] = normalizeSqliteParam(value)
    }

    override fun setNull(index: Int, columnType: IColumnType<*>) {
        currentParams[index] = null
    }

    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
        currentParams[index] = bytes
    }

    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
        currentParams[index] = array.joinToString(prefix = "[", postfix = "]") { it?.toString() ?: "null" }
    }

    override suspend fun executeQuery(): SqlResult {
        return ListSqlResult(queryAllRows())
    }

    internal fun queryAllRows(): List<ListSqlRow> {
        return withPreparedStmt(currentParams) { stmt ->
            val colCount = sqlite3_column_count(stmt)
            val colNames = List(colCount) { i -> sqlite3_column_name(stmt, i)?.toKString() ?: "col_${i + 1}" }
            val rows = mutableListOf<ListSqlRow>()
            while (true) {
                val rc = sqlite3_step(stmt)
                when (rc) {
                    SQLITE_ROW -> {
                        val values = List(colCount) { i -> readColumn(stmt, i) }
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

    override suspend fun executeUpdate(): Int {
        return executeSingleUpdate(currentParams)
    }

    private fun executeSingleUpdate(params: Map<Int, Any?>): Int {
        return withPreparedStmt(params) { stmt ->
            var rc = sqlite3_step(stmt)
            while (rc == SQLITE_ROW) {
                rc = sqlite3_step(stmt)
            }
            if (rc != SQLITE_DONE) {
                val msg = sqlite3_errmsg(db)?.toKString() ?: "SQLite update error $rc"
                throw SqlException("SQLite update failed ($sql): $msg", errorCode = rc)
            }
            val changes = sqlite3_changes(db)
            if (returnKeys && changes > 0) {
                lastInsertedId = sqlite3_last_insert_rowid(db)
            }
            changes
        }
    }

    override suspend fun addBatch() {
        batchParams.add(LinkedHashMap(currentParams))
        currentParams.clear()
    }

    override suspend fun executeBatch(): IntArray {
        val counts = IntArray(batchParams.size)
        for (i in batchParams.indices) {
            counts[i] = executeSingleUpdate(batchParams[i])
        }
        batchParams.clear()
        return counts
    }

    override suspend fun generatedKeys(): SqlResult? {
        val id = lastInsertedId ?: return null
        return ListSqlResult(listOf(ListSqlRow(listOf("last_insert_rowid()"), listOf(id))))
    }

    override suspend fun close() {
        currentParams.clear()
        batchParams.clear()
    }

    private inline fun <R> withPreparedStmt(params: Map<Int, Any?>, block: (CPointer<sqlite3_stmt>) -> R): R {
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
                    bindParam(stmt, idx, value)
                }
                return block(stmt)
            } finally {
                sqlite3_finalize(stmt)
            }
        }
    }

    private fun bindParam(stmt: CPointer<sqlite3_stmt>, index: Int, value: Any?) {
        val rc = when (value) {
            null -> sqlite3_bind_null(stmt, index)
            is Long -> sqlite3_bind_int64(stmt, index, value)
            is Int -> sqlite3_bind_int(stmt, index, value)
            is Double -> sqlite3_bind_double(stmt, index, value)
            is Float -> sqlite3_bind_double(stmt, index, value.toDouble())
            is ByteArray -> {
                if (value.isEmpty()) {
                    sqlite3_bind_blob(stmt, index, null, 0, SQLITE_TRANSIENT)
                } else {
                    value.usePinned { pinned ->
                        sqlite3_bind_blob(stmt, index, pinned.addressOf(0), value.size, SQLITE_TRANSIENT)
                    }
                }
            }
            else -> {
                val s = value.toString()
                val bytes = s.encodeToByteArray()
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

    private fun readColumn(stmt: CPointer<sqlite3_stmt>, colIndex: Int): Any? {
        return when (sqlite3_column_type(stmt, colIndex)) {
            SQLITE_NULL -> null
            SQLITE_INTEGER -> sqlite3_column_int64(stmt, colIndex)
            SQLITE_FLOAT -> sqlite3_column_double(stmt, colIndex)
            SQLITE_TEXT -> {
                val ptr = sqlite3_column_text(stmt, colIndex)
                val len = sqlite3_column_bytes(stmt, colIndex)
                if (ptr == null || len == 0) "" else ptr.readBytes(len).decodeToString()
            }
            SQLITE_BLOB -> {
                val ptr = sqlite3_column_blob(stmt, colIndex)
                val len = sqlite3_column_bytes(stmt, colIndex)
                if (ptr == null || len == 0) ByteArray(0) else ptr.readBytes(len)
            }
            else -> null
        }
    }
}
