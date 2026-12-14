package org.jetbrains.exposed.v1.driver.sqlite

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
import org.jetbrains.exposed.v1.exceptions.SqlException
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Types

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val mutex = Mutex()
    private var sharedConn: Connection? = null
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
        val conn = openJdbcConnection()
        return try {
            conn.metaData.databaseProductVersion ?: "3.54.0"
        } finally {
            conn.close()
        }
    }

    private fun openJdbcConnection(): Connection {
        val jdbcUrl = "jdbc:sqlite:${config.path}"
        val conn = DriverManager.getConnection(jdbcUrl)
        conn.createStatement().use { st ->
            if (config.busyTimeoutMs > 0) {
                st.execute("PRAGMA busy_timeout = ${config.busyTimeoutMs}")
            }
            if (config.foreignKeys) {
                st.execute("PRAGMA foreign_keys = ON")
            }
            if (config.walMode && config.path != ":memory:") {
                st.execute("PRAGMA journal_mode = WAL")
            }
        }
        return conn
    }

    override suspend fun openConnection(): SqlConnection {
        check(!closed) { "SqliteDriver is closed" }
        val isMemory = config.path == ":memory:"
        return if (isMemory) {
            mutex.lock()
            try {
                val conn = sharedConn?.takeIf { !it.isClosed } ?: openJdbcConnection().also { sharedConn = it }
                JvmSqliteConnection(conn, ownedByDriver = true, unlockOnRelease = { mutex.unlock() })
            } catch (t: Throwable) {
                mutex.unlock()
                throw t
            }
        } else {
            JvmSqliteConnection(openJdbcConnection(), ownedByDriver = false, unlockOnRelease = null)
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is JvmSqliteConnection && connection.ownedByDriver) {
            connection.releaseShared()
        } else {
            connection.close()
        }
    }

    override suspend fun close() {
        mutex.withLock {
            if (closed) return
            closed = true
            runCatching { sharedConn?.close() }
            sharedConn = null
        }
    }
}

private class JvmSqliteConnection(
    private val conn: Connection,
    val ownedByDriver: Boolean,
    private val unlockOnRelease: (() -> Unit)?
) : SqlConnection {

    private var released = false
    override var isClosed: Boolean = false
        private set

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!isClosed) { "Connection is closed" }
        return JvmSqlitePreparedStatement(conn, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int {
        check(!isClosed) { "Connection is closed" }
        return try {
            conn.createStatement().use { st ->
                st.execute(sql)
                st.updateCount.coerceAtLeast(0)
            }
        } catch (e: SQLException) {
            throw SqlException(e.message, e, e.sqlState.orEmpty(), e.errorCode)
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
        val tables = mutableListOf<String>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").use { rs ->
                while (rs.next()) {
                    rs.getString(1)?.let { tables.add(it) }
                }
            }
        }
        return tables
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
        val escaped = tableName.replace("\"", "\"\"")
        val cols = mutableListOf<ColumnMetadata>()
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(\"$escaped\")").use { rs ->
                while (rs.next()) {
                    val name = rs.getString(2).orEmpty()
                    val typeStr = rs.getString(3).orEmpty().uppercase()
                    val notNull = rs.getInt(4) != 0
                    val defaultVal = rs.getString(5)
                    val isPk = rs.getInt(6) != 0
                    val sqlTypeCode = when {
                        typeStr.contains("INT") -> SqlTypes.INTEGER
                        typeStr.contains("CHAR") || typeStr.contains("TEXT") || typeStr.contains("CLOB") -> SqlTypes.VARCHAR
                        typeStr.contains("BLOB") -> SqlTypes.BLOB
                        typeStr.contains("REAL") || typeStr.contains("FLOA") || typeStr.contains("DOUB") -> SqlTypes.DOUBLE
                        else -> SqlTypes.NUMERIC
                    }
                    cols.add(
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
                    )
                }
            }
        }
        return cols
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
            conn.close()
        }
    }
}

private class JvmSqlitePreparedStatement(
    private val conn: Connection,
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
        return try {
            conn.prepareStatement(sql).use { ps ->
                bindAll(ps, currentParams)
                ps.executeQuery().use { rs ->
                    val meta = rs.metaData
                    val colCount = meta.columnCount
                    val colNames = List(colCount) { i -> meta.getColumnLabel(i + 1) }
                    val rows = mutableListOf<ListSqlRow>()
                    while (rs.next()) {
                        val values = List(colCount) { i -> rs.getObject(i + 1) }
                        rows.add(ListSqlRow(colNames, values))
                    }
                    ListSqlResult(rows)
                }
            }
        } catch (e: SQLException) {
            throw SqlException(e.message, e, e.sqlState.orEmpty(), e.errorCode)
        }
    }

    override suspend fun executeUpdate(): Int = executeSingleUpdate(currentParams)

    private fun executeSingleUpdate(params: Map<Int, Any?>): Int {
        return try {
            conn.prepareStatement(sql).use { ps ->
                bindAll(ps, params)
                val count = ps.executeUpdate()
                if (returnKeys && count > 0) {
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT last_insert_rowid()").use { rs ->
                            if (rs.next()) {
                                lastInsertedId = rs.getLong(1)
                            }
                        }
                    }
                }
                count
            }
        } catch (e: SQLException) {
            throw SqlException(e.message, e, e.sqlState.orEmpty(), e.errorCode)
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

    private fun bindAll(ps: java.sql.PreparedStatement, params: Map<Int, Any?>) {
        for ((idx, value) in params) {
            when (value) {
                null -> ps.setNull(idx, Types.NULL)
                is Long -> ps.setLong(idx, value)
                is Int -> ps.setInt(idx, value)
                is Double -> ps.setDouble(idx, value)
                is ByteArray -> ps.setBytes(idx, value)
                else -> ps.setString(idx, value.toString())
            }
        }
    }
}
