@file:Suppress("UnsafeCastFromDynamic")

package org.jetbrains.exposed.v1.driver.sqlite

import org.khronos.webgl.Int8Array
import org.khronos.webgl.Uint8Array
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.exceptions.SqlException

private fun loadNodeSqlite(): dynamic {
    return js("eval(\"require('node:sqlite')\")")
}

private fun openNodeSqliteDb(path: String): dynamic {
    val mod = loadNodeSqlite()
    val ctor = mod.DatabaseSync
    return js("new ctor(path)")
}

private fun byteArrayToUint8Array(bytes: ByteArray): Uint8Array {
    val arr = Uint8Array(bytes.size)
    val dyn: dynamic = arr
    for (i in bytes.indices) {
        dyn[i] = bytes[i].toInt() and 0xFF
    }
    return arr
}

private fun jsValueToKotlin(value: dynamic): Any? {
    if (value == null || value === undefined) return null
    val isUint8 = js("value instanceof Uint8Array") as Boolean
    if (isUint8) {
        val len = value.length as Int
        return ByteArray(len) { i -> (value[i] as Int).toByte() }
    }
    val t = js("typeof value") as String
    return when (t) {
        "number" -> {
            val d = (value as Number).toDouble()
            if (d % 1.0 == 0.0 && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) {
                d.toLong()
            } else {
                d
            }
        }
        "bigint" -> value.toString().toLong()
        "string" -> value as String
        "boolean" -> value as Boolean
        else -> value.toString()
    }
}

private fun kotlinToJsParam(value: Any?): dynamic = when (value) {
    null -> null
    is ByteArray -> byteArrayToUint8Array(value)
    is Long -> value.toDouble()
    else -> value
}

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private var sharedDb: dynamic = null
    private var closed = false

    override val url: String = "sqlite:${config.path}"
    override val vendor: String = "sqlite"
    override val dialect: DatabaseDialect = SQLiteDialect()
    override val fullVersion: String by lazy { detectVersion() }
    override val version: Version by lazy { Version.from(fullVersion) }
    override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean get() = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false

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
        val db = openNodeSqliteDb(config.path)
        if (config.busyTimeoutMs > 0) {
            db.exec("PRAGMA busy_timeout = ${config.busyTimeoutMs}")
        }
        if (config.foreignKeys) {
            db.exec("PRAGMA foreign_keys = ON")
        }
        if (config.walMode && config.path != ":memory:") {
            db.exec("PRAGMA journal_mode = WAL")
        }
        return db
    }

    override suspend fun openConnection(): SqlConnection {
        check(!closed) { "SqliteDriver is closed" }
        val isMemory = config.path == ":memory:"
        return if (isMemory) {
            if (sharedDb == null) {
                sharedDb = createNodeDb()
            }
            JsSqliteConnection(sharedDb, ownedByDriver = true)
        } else {
            JsSqliteConnection(createNodeDb(), ownedByDriver = false)
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is JsSqliteConnection && connection.ownedByDriver) {
            return
        }
        connection.close()
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        if (sharedDb != null) {
            sharedDb.close()
            sharedDb = null
        }
    }
}

private class JsSqliteConnection(
    private val db: dynamic,
    val ownedByDriver: Boolean
) : SqlConnection {

    override var isClosed: Boolean = false
        private set

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!isClosed) { "Connection is closed" }
        return JsSqlitePreparedStatement(db, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        check(!isClosed) { "Connection is closed" }
        return try {
            db.exec(sql)
            0
        } catch (t: Throwable) {
            throw SqlException(t.message, t)
        }
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        execute("BEGIN")
    }

    override suspend fun commit() {
        execute("COMMIT")
    }

    override suspend fun rollback() {
        execute("ROLLBACK")
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        execute("SAVEPOINT \"$name\"")
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        execute("ROLLBACK TO SAVEPOINT \"${savepoint.name}\"")
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        execute("RELEASE SAVEPOINT \"${savepoint.name}\"")
    }

    override suspend fun listTables(schema: String?): List<String> {
        val stmt = db.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")
        val rows = stmt.all()
        val len = rows.length as Int
        return List(len) { i -> rows[i].name as String }
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val escaped = tableName.replace("\"", "\"\"")
        val stmt = db.prepare("PRAGMA table_info(\"$escaped\")")
        val rows = stmt.all()
        val len = rows.length as Int
        return List(len) { i ->
            val r = rows[i]
            val name = (r.name as? String).orEmpty()
            val typeStr = (r.type as? String).orEmpty().uppercase()
            val notNull = ((r.notnull as? Number)?.toInt() ?: 0) != 0
            val defaultVal = r.dflt_value as? String
            val isPk = ((r.pk as? Number)?.toInt() ?: 0) != 0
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
    }

    override suspend fun close() {
        if (isClosed) return
        isClosed = true
        if (!ownedByDriver) {
            db.close()
        }
    }
}

private class JsSqlitePreparedStatement(
    private val db: dynamic,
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
        return try {
            val stmt = db.prepare(sql)
            val colsDyn = stmt.columns()
            val colCount = colsDyn.length as Int
            val colNames = List(colCount) { i -> colsDyn[i].name as String }
            val jsArgs = orderedJsParams(currentParams)
            val rowsDyn = stmt.all.apply(stmt, jsArgs)
            val rowCount = rowsDyn.length as Int
            val rows = List(rowCount) { rIdx ->
                val rowObj = rowsDyn[rIdx]
                val values = List(colCount) { cIdx -> jsValueToKotlin(rowObj[colNames[cIdx]]) }
                ListSqlRow(colNames, values)
            }
            ListSqlResult(rows)
        } catch (t: Throwable) {
            throw SqlException(t.message, t)
        }
    }

    override suspend fun executeUpdate(): Int = executeSingleUpdate(currentParams)

    private fun executeSingleUpdate(params: Map<Int, Any?>): Int {
        return try {
            val stmt = db.prepare(sql)
            val jsArgs = orderedJsParams(params)
            val info = stmt.run.apply(stmt, jsArgs)
            val changes = (info.changes as Number).toInt()
            if (returnKeys && changes > 0) {
                lastInsertedId = (info.lastInsertRowid as Number).toLong()
            }
            changes
        } catch (t: Throwable) {
            throw SqlException(t.message, t)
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
}
