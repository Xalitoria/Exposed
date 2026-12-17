@file:Suppress("PackageDirectoryMismatch", "InvalidPackageDeclaration")

package org.jetbrains.exposed.v1.exceptions

import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect

/**
 * Pure Kotlin Multiplatform base SQL exception carrying optional SQLSTATE and vendor error code.
 */
open class SqlException(
    message: String? = null,
    cause: Throwable? = null,
    val sqlState: String = "",
    val errorCode: Int = 0
) : RuntimeException(message ?: cause?.message, cause)

/**
 * An exception that provides information about a database access error,
 * within the [contexts] of the executed statements that caused the exception.
 */
class ExposedSQLException(
    cause: Throwable?,
    val contexts: List<StatementContext>,
    private val transaction: Transaction,
    sqlState: String = (cause as? SqlException)?.sqlState.orEmpty(),
    errorCode: Int = (cause as? SqlException)?.errorCode ?: 0
) : SqlException(
    message = cause?.message,
    cause = cause,
    sqlState = sqlState,
    errorCode = errorCode
) {
    @OptIn(InternalApi::class)
    private val capturedQueries: List<String> = withThreadLocalTransaction(transaction) {
        contexts.map {
            try {
                if (transaction.debug) {
                    it.expandArgs(transaction)
                } else {
                    it.sql(transaction)
                }
            } catch (_: Throwable) {
                try {
                    (it.statement as? AbstractQuery<*>)?.prepareSQL(QueryBuilder(!transaction.debug))
                } catch (_: Throwable) {
                    null
                } ?: "Failed on expanding args for ${it.statement.type}: ${it.statement}"
            }
        }
    }

    fun causedByQueries(): List<String> = capturedQueries

    override fun toString() = "${super.toString()}\nSQL: $capturedQueries"
}

/**
 * An exception that provides information about an operation that is not supported by
 * the provided [dialect].
 */
class UnsupportedByDialectException(baseMessage: String, val dialect: DatabaseDialect) : UnsupportedOperationException(
    baseMessage + ", dialect: ${dialect.name}."
)

/**
 * Thrown when attempting to create or replace a column in a table with a duplicate column name.
 */
class DuplicateColumnException(columnName: String, tableName: String) : IllegalStateException(
    "Duplicate column name \"$columnName\" in table \"$tableName\""
)

/**
 * Thrown when query running time is greater than value defined in DatabaseConfig.warnLongQueriesDuration.
 */
class LongQueryException : RuntimeException("Long query was executed")

internal fun Transaction.throwUnsupportedException(message: String): Nothing = throw UnsupportedByDialectException(
    message,
    db.dialect
)
