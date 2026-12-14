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
class DriverSavepoint(name: String) : ExposedSavepoint(name)

/**
 * Pure Kotlin Multiplatform SQL result stream.
 */
interface SqlResult : ResultApi

/**
 * Pure Kotlin Multiplatform precompiled SQL statement.
 */
interface SqlPreparedStatement : PreparedStatementApi {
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
 * Implementations provide native, wire-protocol, or host-bridged SQL execution across JVM,
 * Native, JS, WasmJS, and WasmWasi without relying on JDBC or R2DBC.
 */
interface SqlDriver {
    /** Connection URL or identifier. */
    val url: String

    /** Vendor identifier (e.g., `"sqlite"`, `"postgresql"`). */
    val vendor: String

    /** Exposed [DatabaseDialect] used to generate SQL for this driver. */
    val dialect: DatabaseDialect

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

    /** Opens or acquires a [SqlConnection]. */
    suspend fun openConnection(): SqlConnection

    /** Releases a connection previously acquired from [openConnection]. Defaults to closing it. */
    suspend fun releaseConnection(connection: SqlConnection) {
        connection.close()
    }

    /** Closes the driver and any underlying connection pools or resources. */
    suspend fun close()
}
