package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.autoIncColumnType
import org.jetbrains.exposed.v1.core.isAutoInc
import org.jetbrains.exposed.v1.exceptions.throwUnsupportedException

private const val OUTPUT_ROW_LIMIT = SQLSERVER_ROW_LIMIT

/**
 * Represents the SQL statement that batch inserts new rows into a table, specifically for the SQL Server database.
 *
 * Before adding each new batch, the class validates that the database's maximum number of inserted rows (1000)
 * is not being exceeded.
 */
open class SQLServerBatchInsertStatement(
    table: Table,
    ignore: Boolean = false,
    shouldReturnGeneratedValues: Boolean = true
) : BatchInsertStatement(table, ignore, shouldReturnGeneratedValues) {
    override val rendersEveryRowInSQL: Boolean get() = true

    @OptIn(InternalApi::class)
    override fun validateLastBatch() {
        super.validateLastBatch()
        if (data.size > OUTPUT_ROW_LIMIT) {
            throw BatchDataInconsistentException("Too much rows in one batch. Exceed $OUTPUT_ROW_LIMIT limit")
        }
        val parameterCount = data.size.toLong() * table.columns.size.toLong()
        if (parameterCount > SQLSERVER_PARAMETER_LIMIT) {
            throw BatchDataInconsistentException(
                "Too many parameters in one batch. Exceeds SQL Server's limit of $SQLSERVER_PARAMETER_LIMIT bind parameters."
            )
        }
    }

    /** @suppress */
    @InternalApi
    val columnToReturnValue = table.autoIncColumn?.takeIf {
        shouldReturnGeneratedValues && it.autoIncColumnType?.nextValExpression == null
    }

    @OptIn(InternalApi::class)
    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String {
        if (data.isNotEmpty()) {
            validateLastBatch()
        }
        val values = arguments!!
        val columnsToUse = values.firstOrNull()?.map { it.first }.orEmpty()
        val output = columnToReturnValue?.let {
            "OUTPUT inserted.${transaction.identity(it)} AS GENERATED_KEYS "
        }.orEmpty()
        if (values.size > 1 && columnsToUse.isEmpty() && output.isNotEmpty()) {
            val targetCol = table.columns.firstOrNull { !it.columnType.isAutoInc }
                ?: transaction.throwUnsupportedException(
                    "${transaction.db.dialect.name} does not support inserting multiple empty rows in a single INSERT statement."
                )
            val rows = List(values.size) { "(DEFAULT)" }.joinToString(", ")
            return transaction.db.dialect.functionProvider
                .insert(isIgnore, table, listOf(targetCol), "${output}VALUES $rows", transaction)
        }
        val sql = if (values.isEmpty()) {
            ""
        } else {
            val builder = QueryBuilder(prepared).apply {
                values.appendTo(prefix = "${output}VALUES ") {
                    it.appendTo(prefix = "(", postfix = ")") { (col, value) ->
                        registerArgument(col, value)
                    }
                }
            }
            if (prepared && builder.args.size > SQLSERVER_PARAMETER_LIMIT) {
                throw BatchDataInconsistentException(
                    "Too many parameters in one batch. Exceeds SQL Server's limit of $SQLSERVER_PARAMETER_LIMIT bind parameters."
                )
            }
            builder.toString()
        }
        return transaction.db.dialect.functionProvider
            .insertMultiRowValues(isIgnore, table, columnsToUse, sql, values.size, transaction)
    }

    @OptIn(InternalApi::class)
    override fun arguments() = if (data.isEmpty()) emptyList() else listOf(super.arguments().flatten())
}
