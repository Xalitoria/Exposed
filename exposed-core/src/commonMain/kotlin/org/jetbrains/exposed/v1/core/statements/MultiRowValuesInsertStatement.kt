package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect

/** The documented hard limit on bind parameters per statement (protocol int16 count field) for most supported databases. */
private const val DEFAULT_PARAMETER_LIMIT = 65535

/** The documented hard limit on bind parameters per statement for SQLite. */
private const val SQLITE_PARAMETER_LIMIT = 32766

/** The documented hard limit on bind parameters per statement for SQL Server. */
internal const val SQLSERVER_PARAMETER_LIMIT = 2100

/** The documented hard limit on rows in a single `VALUES` table value constructor for SQL Server. */
internal const val SQLSERVER_ROW_LIMIT = 1000

private fun parameterLimitFor(dialect: DatabaseDialect): Int = when (dialect) {
    is SQLiteDialect -> SQLITE_PARAMETER_LIMIT
    is SQLServerDialect -> SQLSERVER_PARAMETER_LIMIT
    else -> DEFAULT_PARAMETER_LIMIT
}

/**
 * Represents the SQL statement that batch inserts new rows into a table by using a single multi-row
 * `INSERT ... VALUES (...), (...), ...` statement instead of executing one bound statement per row.
 *
 * Before adding each new batch, the class validates that the database's maximum bind-parameter count is not being exceeded.
 */
open class MultiRowValuesInsertStatement(
    table: Table,
    ignore: Boolean = false,
    shouldReturnGeneratedValues: Boolean = true
) : BatchInsertStatement(table, ignore, shouldReturnGeneratedValues) {
    override val rendersEveryRowInSQL: Boolean get() = true

    @OptIn(InternalApi::class)
    override fun validateLastBatch() {
        super.validateLastBatch()
        val dialect = currentDialect
        if (dialect is SQLServerDialect && data.size > SQLSERVER_ROW_LIMIT) {
            throw BatchDataInconsistentException(
                "Too many rows in one batch. Exceeds SQL Server's limit of $SQLSERVER_ROW_LIMIT rows."
            )
        }
        val parameterCount = data.size.toLong() * table.columns.size.toLong()
        val limit = parameterLimitFor(dialect)
        if (parameterCount > limit) {
            throw BatchDataInconsistentException(
                "Too many parameters in one batch. Exceeds the database's limit of $limit bind parameters."
            )
        }
    }

    @OptIn(InternalApi::class)
    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String {
        if (data.isNotEmpty()) {
            validateLastBatch()
        }
        val values = arguments!!
        val sql = if (values.isEmpty()) {
            ""
        } else {
            val builder = QueryBuilder(prepared).apply {
                values.appendTo(prefix = "VALUES ") {
                    it.appendTo(prefix = "(", postfix = ")") { (col, value) ->
                        registerArgument(col, value)
                    }
                }
            }
            if (prepared) {
                val limit = parameterLimitFor(transaction.db.dialect)
                if (builder.args.size > limit) {
                    throw BatchDataInconsistentException(
                        "Too many parameters in one batch. Exceeds the database's limit of $limit bind parameters."
                    )
                }
            }
            builder.toString()
        }
        val columnsToUse = values.firstOrNull()?.map { it.first }.orEmpty()
        return transaction.db.dialect.functionProvider
            .insertMultiRowValues(isIgnore, table, columnsToUse, sql, values.size, transaction)
    }

    @OptIn(InternalApi::class)
    override fun arguments() = if (data.isEmpty()) emptyList() else listOf(super.arguments().flatten())
}
