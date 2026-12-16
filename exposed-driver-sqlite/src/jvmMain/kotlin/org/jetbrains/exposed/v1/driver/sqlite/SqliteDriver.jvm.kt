@file:OptIn(org.jetbrains.exposed.v1.core.InternalApi::class)

package org.jetbrains.exposed.v1.driver.sqlite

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
import org.jetbrains.exposed.v1.exceptions.SqlException
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Types
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference

actual class SqliteDriver actual constructor(
    private val config: SqliteDriverConfig
) : SqlDriver {

    private val isMemory: Boolean = isSqliteMemoryPath(config.path)
    private val ioDispatcher: CoroutineDispatcher = config.ioDispatcher ?: PlatformIoDispatcher
    private val mutex = Mutex()
    private var sharedConn: Connection? = null
    private val closed = AtomicBoolean(false)

    actual override val url: String = "sqlite:${config.path}"
    actual override val vendor: String = "sqlite"
    actual override val dialect: DatabaseDialect = SQLiteDialect()
    actual override val fullVersion: String get() = cachedVersion
    actual override val version: Version get() = cachedParsedVersion
    actual override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()
    override val supportsAlterTableWithDropColumn: Boolean get() = version.covers(3, 35, 0)
    override val supportsSelectForUpdate: Boolean = false
    override val supportsConnectionPooling: Boolean = !isMemory

    private fun openJdbcConnection(): Connection {
        val jdbcUrl = "jdbc:sqlite:${config.path}"
        val conn = try {
            DriverManager.getConnection(jdbcUrl)
        } catch (e: SQLException) {
            throw SqlException(e.message, e, e.sqlState.orEmpty(), e.errorCode)
        }
        try {
            conn.createStatement().use { st ->
                if (config.busyTimeoutMs > 0) {
                    st.execute("PRAGMA busy_timeout = ${config.busyTimeoutMs}")
                }
                st.execute("PRAGMA foreign_keys = ${if (config.foreignKeys) "ON" else "OFF"}")
                if (config.walMode && !isMemory) {
                    st.execute("PRAGMA journal_mode = WAL")
                }
            }
            return conn
        } catch (t: Throwable) {
            runCatching { conn.close() }
            if (t is SQLException) throw SqlException(t.message, t, t.sqlState.orEmpty(), t.errorCode)
            throw t
        }
    }

    private suspend fun openJdbcConnectionCancellably(): Connection {
        val opened = AtomicReference<Connection?>(null)
        return try {
            val conn = withContext(ioDispatcher) {
                val c = openJdbcConnection()
                opened.store(c)
                c
            }
            if (opened.compareAndSet(conn, null)) {
                conn
            } else {
                error("SQLite JDBC connection was closed during open")
            }
        } catch (t: Throwable) {
            val leaked = opened.exchange(null)
            if (leaked != null) {
                withContext(NonCancellable + ioDispatcher) {
                    runCatching { leaked.close() }
                }
            }
            throw t
        }
    }

    actual override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "SqliteDriver is closed" }
        return if (isMemory) {
            mutex.lock()
            try {
                check(!closed.load()) { "SqliteDriver is closed" }
                val conn = sharedConn?.takeIf { !it.isClosed }
                    ?: openJdbcConnectionCancellably().also { sharedConn = it }
                JvmSqliteConnection(
                    conn = conn,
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
            val conn = openJdbcConnectionCancellably()
            if (closed.load()) {
                withContext(NonCancellable + ioDispatcher) { runCatching { conn.close() } }
                error("SqliteDriver is closed")
            }
            JvmSqliteConnection(
                conn = conn,
                isMemory = false,
                ownedByDriver = false,
                ioDispatcher = ioDispatcher,
                unlockOnRelease = null
            )
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (connection is JvmSqliteConnection && connection.ownedByDriver) {
            connection.releaseShared()
        } else {
            connection.close()
        }
    }

    override suspend fun discardConnection(connection: SqlConnection) {
        releaseConnection(connection)
    }

    actual override suspend fun close() {
        withContext(NonCancellable) {
            mutex.withLock {
                if (!closed.compareAndSet(false, true)) return@withLock
                val c = sharedConn
                sharedConn = null
                if (c != null) {
                    withContext(ioDispatcher) { runCatching { c.close() } }
                }
            }
        }
    }

    companion object {
        private val cachedVersion: String by lazy {
            val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
            try {
                conn.metaData.databaseProductVersion ?: "3.54.0"
            } finally {
                conn.close()
            }
        }
        private val cachedParsedVersion: Version by lazy { Version.from(cachedVersion) }
    }
}

private class JvmSqliteConnection(
    private val conn: Connection,
    private val isMemory: Boolean,
    val ownedByDriver: Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    private val unlockOnRelease: (() -> Unit)?
) : SqlConnection {

    private val connMutex = Mutex()
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private val inTxFlag = AtomicBoolean(false)
    private val readOnlyFlag = AtomicBoolean(false)
    private val taintedFlag = AtomicBoolean(false)

    override val isClosed: Boolean get() = closedFlag.load()
    override val isInTransaction: Boolean get() = !closedFlag.load() && inTxFlag.load()
    override suspend fun isValid(): Boolean = !closedFlag.load() && !inTxFlag.load() && !taintedFlag.load()

    private fun resetReadOnly(c: Connection) {
        if (readOnlyFlag.exchange(false)) {
            if (runCatching { c.createStatement().use { it.execute("PRAGMA query_only = OFF") } }.isFailure) {
                taintedFlag.store(true)
            }
        }
    }

    internal suspend fun <R> withJdbc(block: (Connection) -> R): R = connMutex.withLock {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        withContext(ioDispatcher) {
            check(!closedFlag.load()) { "SQLite connection is closed" }
            try {
                block(conn)
            } catch (e: SQLException) {
                throw SqlException(e.message, e, e.sqlState.orEmpty(), e.errorCode)
            }
        }
    }

    private fun totalChanges(c: Connection): Long = c.createStatement().use { st ->
        st.executeQuery("SELECT total_changes()").use { rs ->
            if (rs.next()) rs.getLong(1) else 0L
        }
    }

    override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
        check(!closedFlag.load()) { "SQLite connection is closed" }
        return JvmSqlitePreparedStatement(this, sql, returnKeys)
    }

    override suspend fun execute(sql: String): Int = withJdbc { c ->
        val before = totalChanges(c)
        c.createStatement().use { st ->
            // executeUpdate delegates to sqlite3_exec in xerial sqlite-jdbc, executing multi-statement scripts
            st.executeUpdate(sql)
        }
        (totalChanges(c) - before).toInt().coerceAtLeast(0)
    }

    override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
        withJdbc { c ->
            if (readOnly) {
                c.createStatement().use { st -> st.execute("PRAGMA query_only = ON") }
                readOnlyFlag.store(true)
            }
            try {
                c.createStatement().use { st -> st.execute(sqliteBeginSql(readOnly, isMemory)) }
                inTxFlag.store(true)
            } catch (t: Throwable) {
                if (readOnly) {
                    resetReadOnly(c)
                }
                throw t
            }
        }
    }

    override suspend fun commit() {
        withJdbc { c ->
            c.createStatement().use { st -> st.execute("COMMIT") }
            inTxFlag.store(false)
            resetReadOnly(c)
        }
    }

    override suspend fun rollback() {
        withJdbc { c ->
            try {
                c.createStatement().use { st -> st.execute("ROLLBACK") }
                inTxFlag.store(false)
            } catch (t: Throwable) {
                taintedFlag.store(true)
                throw t
            }
            resetReadOnly(c)
        }
    }

    override suspend fun setSavepoint(name: String): DriverSavepoint {
        val quoted = quoteSqliteIdentifier(name)
        withJdbc { c -> c.createStatement().use { st -> st.execute("SAVEPOINT $quoted") } }
        return DriverSavepoint(name)
    }

    override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withJdbc { c -> c.createStatement().use { st -> st.execute("ROLLBACK TO SAVEPOINT $quoted") } }
    }

    override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
        val quoted = quoteSqliteIdentifier(savepoint.name)
        withJdbc { c -> c.createStatement().use { st -> st.execute("RELEASE SAVEPOINT $quoted") } }
    }

    override suspend fun listTables(schema: String?): List<String> = withJdbc { c ->
        val masterTable = if (schema != null) "${quoteSqliteIdentifier(schema)}.sqlite_master" else "sqlite_master"
        val tables = mutableListOf<String>()
        c.createStatement().use { st ->
            st.executeQuery("SELECT name FROM $masterTable WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").use { rs ->
                while (rs.next()) {
                    rs.getString(1)?.let { tables.add(it) }
                }
            }
        }
        tables
    }

    override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> = withJdbc { c ->
        val prefix = if (schema != null) "${quoteSqliteIdentifier(schema)}." else ""
        val quotedTable = quoteSqliteIdentifier(tableName)
        data class RawCol(val name: String, val typeStr: String, val notNull: Boolean, val defaultVal: String?, val pk: Int)
        val rawCols = mutableListOf<RawCol>()
        c.createStatement().use { st ->
            st.executeQuery("PRAGMA ${prefix}table_info($quotedTable)").use { rs ->
                while (rs.next()) {
                    rawCols.add(
                        RawCol(
                            name = rs.getString(2).orEmpty(),
                            typeStr = rs.getString(3).orEmpty().uppercase(),
                            notNull = rs.getInt(4) != 0,
                            defaultVal = rs.getString(5),
                            pk = rs.getInt(6)
                        )
                    )
                }
            }
        }
        val pkCount = rawCols.count { it.pk > 0 }
        rawCols.map { r ->
            ColumnMetadata(
                name = r.name,
                jdbcType = inferSqliteSqlType(r.typeStr),
                sqlType = r.typeStr,
                nullable = !r.notNull,
                size = null,
                scale = null,
                autoIncrement = pkCount == 1 && r.pk > 0 && r.typeStr == "INTEGER",
                defaultDbValue = r.defaultVal,
                comment = null
            )
        }
    }

    suspend fun releaseShared() {
        withContext(NonCancellable) {
            if (!releasedFlag.compareAndSet(false, true)) return@withContext
            connMutex.withLock {
                closedFlag.store(true)
                val wasInTx = inTxFlag.exchange(false)
                val wasReadOnly = readOnlyFlag.load()
                if (wasInTx || wasReadOnly) {
                    withContext(ioDispatcher) {
                        if (wasInTx) {
                            runCatching { conn.createStatement().use { it.execute("ROLLBACK") } }
                        }
                        resetReadOnly(conn)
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
                inTxFlag.store(false)
                withContext(ioDispatcher) {
                    runCatching { conn.close() }
                }
            }
        }
    }
}

private class JvmSqlitePreparedStatement(
    private val conn: JvmSqliteConnection,
    private val sql: String,
    private val returnKeys: Boolean
) : SqlPreparedStatement {

    private val closed = AtomicBoolean(false)
    private val currentParams = LinkedHashMap<Int, Any?>()
    private val batchParams = mutableListOf<Map<Int, Any?>>()
    private val lastInsertedIds = mutableListOf<Long>()

    override var queryTimeoutSeconds: Int? = null
    override var fetchSize: Int? = null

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

    override suspend fun executeQuery(): SqlResult {
        checkOpen()
        val paramsSnapshot = LinkedHashMap(currentParams)
        val timeout = queryTimeoutSeconds
        val fSize = fetchSize
        return conn.withJdbc { c ->
            c.prepareStatement(sql).use { ps ->
                if (timeout != null && timeout > 0) ps.queryTimeout = timeout
                if (fSize != null && fSize > 0) ps.fetchSize = fSize
                bindAll(ps, paramsSnapshot)
                ps.executeQuery().use { rs ->
                    val meta = rs.metaData
                    val colCount = meta.columnCount
                    val colNames = List(colCount) { i -> meta.getColumnLabel(i + 1) }
                    val indexMap = ListSqlRow.buildColumnIndexMap(colNames)
                    val rows = mutableListOf<ListSqlRow>()
                    while (rs.next()) {
                        val values = List(colCount) { i ->
                            when (val raw = rs.getObject(i + 1)) {
                                is Int -> raw.toLong()
                                else -> raw
                            }
                        }
                        rows.add(ListSqlRow(colNames, values, indexMap))
                    }
                    ListSqlResult(rows)
                }
            }
        }
    }

    override suspend fun executeUpdate(): Int {
        checkOpen()
        lastInsertedIds.clear()
        val paramsSnapshot = LinkedHashMap(currentParams)
        val captureKey = returnKeys && isSqliteInsertStatement(sql)
        val timeout = queryTimeoutSeconds
        return conn.withJdbc { c ->
            c.prepareStatement(sql).use { ps ->
                if (timeout != null && timeout > 0) ps.queryTimeout = timeout
                bindAll(ps, paramsSnapshot)
                val changes = ps.executeUpdate().coerceAtLeast(0)
                if (captureKey && changes > 0) {
                    readLastInsertRowId(c)?.let { lastInsertedIds.add(it) }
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
        val timeout = queryTimeoutSeconds

        return conn.withJdbc { c ->
            c.prepareStatement(sql).use { ps ->
                if (timeout != null && timeout > 0) ps.queryTimeout = timeout
                val counts = IntArray(items.size)
                for (i in items.indices) {
                    ps.clearParameters()
                    bindAll(ps, items[i])
                    val changes = ps.executeUpdate().coerceAtLeast(0)
                    counts[i] = changes
                    if (captureKey && changes > 0) {
                        readLastInsertRowId(c)?.let { lastInsertedIds.add(it) }
                    }
                }
                counts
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

    private fun readLastInsertRowId(c: Connection): Long? = c.createStatement().use { st ->
        st.executeQuery("SELECT last_insert_rowid()").use { rs ->
            if (rs.next()) rs.getLong(1) else null
        }
    }

    private fun bindAll(ps: java.sql.PreparedStatement, params: Map<Int, Any?>) {
        for ((idx, value) in params) {
            when (value) {
                null -> ps.setNull(idx, Types.NULL)
                is Long -> ps.setLong(idx, value)
                is Int -> ps.setInt(idx, value)
                is Double -> ps.setDouble(idx, value)
                is Float -> ps.setDouble(idx, value.toDouble())
                is ByteArray -> ps.setBytes(idx, value)
                else -> ps.setString(idx, value.toString())
            }
        }
    }
}
