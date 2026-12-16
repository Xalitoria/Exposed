package org.jetbrains.exposed.v1.core

import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.internal.platform.PlatformIoDispatcher
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect

/**
 * Base configuration for a [DatabaseApi] instance.
 *
 * Parameters set in this class apply to all transactions that use the [DatabaseApi] instance,
 * unless an applicable override is specified in an individual transaction block.
 */
interface DatabaseConfig {
    val sqlLogger: SqlLogger
    val useNestedTransactions: Boolean
    val defaultFetchSize: Int?
    val defaultIsolationLevel: Int
    val defaultMaxAttempts: Int
    val defaultMinRetryDelay: Long
    val defaultMaxRetryDelay: Long
    val defaultReadOnly: Boolean
    val defaultQueryTimeout: Int
    val warnLongQueriesDuration: Long?
    val maxEntitiesToStoreInCachePerEntity: Int
    val keepLoadedReferencesOutOfTransaction: Boolean
    val explicitDialect: DatabaseDialect?
    val defaultSchema: Schema?
    val logTooMuchResultSetsThreshold: Int
    val preserveKeywordCasing: Boolean
    val preserveIdentifierCasing: Boolean

    /**
     * The [CoroutineDispatcher] to be used when determining the scope of an Exposed transaction if
     * it is run in a context with no dispatcher.
     *
     * Defaults to the platform I/O dispatcher (`Dispatchers.IO` on JVM/Native, `Dispatchers.Default` on JS/Wasm).
     */
    val dispatcher: CoroutineDispatcher

    /**
     * Builder API responsible for constructing a custom [DatabaseApi] configuration parameter state.
     */
    open class Builder {
        /**
         * [SqlLogger] used to log all SQL statements. Defaults to [Slf4jSqlDebugLogger], which delegates to [exposedLogger] at DEBUG level.
         */
        var sqlLogger: SqlLogger? = null

        /**
         * Turn on/off nested transactions support. Is disabled by default
         */
        var useNestedTransactions: Boolean = false

        /**
         * How many records will be fetched at once by select queries
         */
        var defaultFetchSize: Int? = null

        /**
         * Default transaction isolation level. If not specified (`-1`), the database-specific level will be used.
         * This can be overridden on a per-transaction level when starting a transaction.
         */
        open var defaultIsolationLevel: Int = -1

        /**
         * The maximum amount of attempts that will be made to perform any transaction block.
         * If this value is set to 1 and a database exception happens, the exception will be thrown without performing a retry.
         * This can be overridden on a per-transaction level by specifying the `maxAttempts` property in a
         * `transaction` block.
         * Default amount of attempts is 3.
         *
         * @throws IllegalArgumentException If the amount of attempts is set to a value less than 1.
         */
        @Suppress("MagicNumber")
        var defaultMaxAttempts: Int = 3

        /**
         * The minimum number of milliseconds to wait before retrying a transaction if a database exception happens.
         * This can be overridden on a per-transaction level by specifying the `minRetryDelay` property in a
         * `transaction` block.
         * Default minimum delay is 0.
         */
        var defaultMinRetryDelay: Long = 0

        /**
         * The maximum number of milliseconds to wait before retrying a transaction if a database exception happens.
         * This can be overridden on a per-transaction level by specifying the `maxRetryDelay` property in a
         * `transaction` block.
         * Default maximum delay is 0.
         */
        var defaultMaxRetryDelay: Long = 0

        /**
         * Should all connections/transactions be executed in read-only mode by default or not.
         * Default state is false.
         */
        var defaultReadOnly: Boolean = false

        /**
         * How many seconds the driver should wait for a statement to execute in a transaction before timing out.
         * Note that not all drivers implement this limit. For more information, refer to the relevant driver documentation.
         * Default timeout is 0.
         */
        var defaultQueryTimeout: Int = 0

        /**
         * Threshold in milliseconds to log queries which exceed the threshold with WARN level.
         * No tracing enabled by default.
         * This can be set on a per-transaction level by setting [Transaction.warnLongQueriesDuration] field.
         */
        var warnLongQueriesDuration: Long? = null

        /**
         * Amount of entities to keep in an `EntityCache` per entity class when `exposed-dao` is used.
         * All entities will be kept by default.
         */
        var maxEntitiesToStoreInCachePerEntity: Int = Int.MAX_VALUE

        /**
         * Reserved configuration flag controlling whether loaded DAO references are retained outside a transaction.
         * Note: check the `exposed-dao` documentation for current support status.
         */
        var keepLoadedReferencesOutOfTransaction: Boolean = false

        /**
         * Set the explicit dialect for a database.
         * This can be useful when working with unsupported dialects which have the same behavior as the one that
         * Exposed supports.
         */
        var explicitDialect: DatabaseDialect? = null

        /**
         * Set the default schema for a database.
         */
        var defaultSchema: Schema? = null

        /**
         * Log too much result sets opened in parallel.
         * The error log will contain the stacktrace of the place in the code where a new result set occurs, and it
         * exceeds the threshold.
         * 0 value means no log needed.
         */
        var logTooMuchResultSetsThreshold: Int = 0

        /**
         * Toggle whether table and column identifiers that are also keywords should retain their case sensitivity.
         * Keeping user-defined case sensitivity (value set to `true`) is the default setting.
         */
        @ExperimentalKeywordApi
        var preserveKeywordCasing: Boolean = true

        /**
         * Toggle whether all table and column identifiers should be quoted to preserve their case sensitivity.
         * When enabled, identifiers will be quoted regardless of their casing, ensuring case-sensitive matching
         * in databases like PostgreSQL.
         *
         * Example usage:
         * ```kotlin
         * KmpDatabase.connect(
         *     driver = driver,
         *     databaseConfig = DatabaseConfig {
         *         preserveIdentifierCasing = true
         *     }
         * )
         * ```
         *
         * With this flag enabled:
         * - `Table("MyTable")` will generate `"MyTable"` in SQL (preserving case)
         * - `integer("UpperCaseColumn")` will generate `"UpperCaseColumn"` in SQL
         *
         * Without this flag (default):
         * - PostgreSQL would fold unquoted identifiers to lowercase: `mytable`, `uppercasecolumn`
         *
         * Default is `false`.
         */
        var preserveIdentifierCasing: Boolean = false

        /**
         * The [CoroutineDispatcher] to be used when determining the scope of an Exposed transaction if
         * it is run in a context with no dispatcher.
         *
         * Defaults to the platform I/O dispatcher (`Dispatchers.IO` on JVM/Native, `Dispatchers.Default` on JS/Wasm).
         */
        @OptIn(InternalApi::class)
        var dispatcher: CoroutineDispatcher = PlatformIoDispatcher
    }

    companion object {
        operator fun invoke(body: Builder.() -> Unit = {}): DatabaseConfig {
            val builder = Builder().apply(body)
            require(builder.defaultMaxAttempts > 0) { "defaultMaxAttempts must be set to perform at least 1 attempt." }

            @OptIn(InternalApi::class)
            return DatabaseConfigImpl(builder)
        }
    }
}

/** @suppress */
@InternalApi
open class DatabaseConfigImpl(builder: DatabaseConfig.Builder) : DatabaseConfig {
    override val sqlLogger: SqlLogger = builder.sqlLogger ?: Slf4jSqlDebugLogger
    override val useNestedTransactions: Boolean = builder.useNestedTransactions
    override val defaultFetchSize: Int? = builder.defaultFetchSize
    override val defaultIsolationLevel: Int = builder.defaultIsolationLevel
    override val defaultMaxAttempts: Int = builder.defaultMaxAttempts
    override val defaultMinRetryDelay: Long = builder.defaultMinRetryDelay
    override val defaultMaxRetryDelay: Long = builder.defaultMaxRetryDelay
    override val defaultReadOnly: Boolean = builder.defaultReadOnly
    override val defaultQueryTimeout: Int = builder.defaultQueryTimeout
    override val warnLongQueriesDuration: Long? = builder.warnLongQueriesDuration
    override val maxEntitiesToStoreInCachePerEntity: Int = builder.maxEntitiesToStoreInCachePerEntity
    override val keepLoadedReferencesOutOfTransaction: Boolean = builder.keepLoadedReferencesOutOfTransaction
    override val explicitDialect: DatabaseDialect? = builder.explicitDialect
    override val defaultSchema: Schema? = builder.defaultSchema
    override val logTooMuchResultSetsThreshold: Int = builder.logTooMuchResultSetsThreshold
    override val dispatcher: CoroutineDispatcher = builder.dispatcher

    @OptIn(ExperimentalKeywordApi::class)
    override val preserveKeywordCasing: Boolean = builder.preserveKeywordCasing

    override val preserveIdentifierCasing: Boolean = builder.preserveIdentifierCasing
}
