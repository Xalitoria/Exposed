package org.jetbrains.exposed.v1.driver.spi

import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.ExposedSavepoint
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect

/**
 * Pure Kotlin Multiplatform savepoint handle.
 */
class DriverSavepoint(name: String) : ExposedSavepoint(name) {
    init {
        require(name.isNotEmpty() && '\u0000' !in name) {
            "Savepoint name must be non-empty and must not contain NUL"
        }
    }
}

/**
 * Pure Kotlin Multiplatform SQL result stream.
 */
interface SqlResult : ResultApi

/**
 * Pure Kotlin Multiplatform precompiled SQL statement.
 */
interface SqlPreparedStatement : PreparedStatementApi {
    /** Optional per-statement query timeout in seconds (if supported by the driver). */
    var queryTimeoutSeconds: Int?
        get() = null
        set(_) {}

    /** Optional per-statement fetch size hint (if supported by the driver). */
    var fetchSize: Int?
        get() = null
        set(_) {}

    /** Executes a query statement and returns a streaming [SqlResult]. */
    suspend fun executeQuery(): SqlResult

    /** Executes an INSERT, UPDATE, DELETE, or DDL statement and returns the affected row count. */
    suspend fun executeUpdate(): Int

    /** Queues the current bound parameters into a batch. */
    suspend fun addBatch()

    /** Executes all queued batch parameter sets and returns affected row counts per batch item. */
    suspend fun executeBatch(): IntArray

    /** Returns generated keys produced by the last execution, if requested and available. */
    suspend fun generatedKeys(): SqlResult?

    /** Releases underlying statement resources. */
    suspend fun close()
}

/**
 * Pure Kotlin Multiplatform database connection.
 */
interface SqlConnection {
    /** Whether this connection has been closed. */
    val isClosed: Boolean

    /** Whether this connection currently has an active/uncommitted or aborted transaction. */
    val isInTransaction: Boolean get() = false

    /** Returns `true` if this connection is healthy and safe to reuse (e.g., in a connection pool). */
    suspend fun isValid(): Boolean = !isClosed && !isInTransaction

    /** Prepares an SQL statement with optional generated-key retrieval. */
    suspend fun prepareStatement(sql: String, returnKeys: Boolean = false): SqlPreparedStatement

    /** Executes a parameterless SQL statement (e.g., DDL) and returns affected row count. */
    suspend fun execute(sql: String): Int

    /** Begins an explicit transaction with the given [isolation] level and [readOnly] mode. */
    suspend fun beginTransaction(
        isolation: IsolationLevel = IsolationLevel.READ_COMMITTED,
        readOnly: Boolean = false
    )

    /** Commits the current active transaction. */
    suspend fun commit()

    /** Rolls back the current active transaction. */
    suspend fun rollback()

    /** Creates a named savepoint within the current transaction. */
    suspend fun setSavepoint(name: String): DriverSavepoint

    /** Rolls back work performed after [savepoint]. */
    suspend fun rollbackToSavepoint(savepoint: DriverSavepoint)

    /** Releases [savepoint]. */
    suspend fun releaseSavepoint(savepoint: DriverSavepoint)

    /** Lists table names visible in [schema] (or current schema when `null`). */
    suspend fun listTables(schema: String? = null): List<String>

    /** Returns column metadata for [tableName] in [schema] (or current schema when `null`). */
    suspend fun tableColumns(tableName: String, schema: String? = null): List<ColumnMetadata>

    /** Closes this connection and releases resources. */
    suspend fun close()
}

/**
 * Pure Kotlin Multiplatform database driver SPI.
 *
 * The SPI itself has zero dependency on JDBC or R2DBC, enabling portable database code across JVM,
 * Native, JS, WasmJS, and WasmWasi. Platform implementations provide native, wire-protocol, or
 * host-bridged execution, and may wrap platform drivers internally (for example, `SqliteDriver` on
 * JVM delegates to `org.xerial:sqlite-jdbc`).
 */
interface SqlDriver {
    /** Connection URL or identifier. */
    val url: String

    /** Vendor identifier (e.g., `"sqlite"`, `"postgresql"`). */
    val vendor: String

    /** Exposed [DatabaseDialect] used to generate SQL for this driver. */
    val dialect: DatabaseDialect

    /** Optional compatibility mode reported by the dialect (e.g., H2 compatibility mode). */
    val dialectMode: String? get() = null

    /** Parsed database engine version. */
    val version: Version

    /** Full database engine version string. */
    val fullVersion: String

    /** Identifier quoting and casing manager for this driver. */
    val identifierManager: IdentifierManagerApi

    val supportsAlterTableWithAddColumn: Boolean get() = true
    val supportsAlterTableWithDropColumn: Boolean get() = true
    val supportsMultipleResultSets: Boolean get() = false
    val supportsSelectForUpdate: Boolean get() = true

    /**
     * Whether independent connections from [openConnection] can be safely cached and multiplexed
     * in a [PooledSqlDriver] (false for single-handle `:memory:` SQLite drivers).
     */
    val supportsConnectionPooling: Boolean get() = true

    /** Opens or acquires a [SqlConnection]. */
    suspend fun openConnection(): SqlConnection

    /** Releases a healthy connection previously acquired from [openConnection]. Defaults to closing it. */
    suspend fun releaseConnection(connection: SqlConnection) {
        connection.close()
    }

    /**
     * Discards a dirty, broken, or desynchronized connection so it is never reused by a pool.
     * Defaults to delegating to [releaseConnection] (which closes non-pooled connections).
     */
    suspend fun discardConnection(connection: SqlConnection) {
        releaseConnection(connection)
    }

    /** Closes the driver and any underlying connection pools or resources. */
    suspend fun close()
}
