package org.jetbrains.exposed.v1.core.vendors

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.Function
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.transactions.currentTransaction

/**
 * Base implementation of a vendor dialect
 */
abstract class VendorDialect(
    override val name: String,
    override val dataTypeProvider: DataTypeProvider,
    override val functionProvider: FunctionProvider
) : DatabaseDialect {

    protected val identifierManager
        @OptIn(InternalApi::class)
        get() = currentTransaction().db.identifierManager

    @Suppress("UnnecessaryAbstractClass")
    abstract class DialectNameProvider(val dialectName: String)

    override val supportsMultipleGeneratedKeys: Boolean = true

    fun filterCondition(index: Index): String? {
        return index.filterCondition?.let {
            when (currentDialect) {
                is PostgreSQLDialect, is SQLServerDialect, is SQLiteDialect -> {
                    QueryBuilder(false)
                        .append(" WHERE ").append(it)
                        .toString()
                }

                else -> {
                    exposedLogger.warn("Index creation with a filter condition is not supported in ${currentDialect.name}")
                    return null
                }
            }
        } ?: ""
    }

    private fun indexFunctionToString(function: Function<*>, tableIdentifier: String): String {
        val baseString = function.toString()
        return when (currentDialect) {
            // SQLite & Oracle do not support "." operator (with table prefix) in index expressions
            is SQLiteDialect, is OracleDialect -> replaceQualifiedPrefixOutsideLiterals(baseString, tableIdentifier)
            is MysqlDialect -> if (baseString.isNotEmpty() && baseString.firstOrNull() != '(') "($baseString)" else baseString
            else -> baseString
        }
    }

    /**
     * Uniqueness might be required for foreign key constraints.
     *
     * In PostgreSQL (https://www.postgresql.org/docs/current/indexes-unique.html), UNIQUE means B-tree only.
     * Unique constraints can not be partial
     * Unique indexes can be partial
     */
    override fun createIndex(index: Index): String {
        @OptIn(InternalApi::class)
        val t = currentTransaction()
        val quotedTableName = t.identity(index.table)
        val quotedIndexName = t.db.identifierManager.cutIfNecessaryAndQuote(index.indexName)
        val keyFields = index.columns.plus(index.functions ?: emptyList())
        val fieldsList = keyFields.joinToString(prefix = "(", postfix = ")") {
            when (it) {
                is Column<*> -> t.identity(it)
                is Function<*> -> indexFunctionToString(it, quotedTableName)
                is LiteralOp<*> -> it.toString()
                else -> {
                    exposedLogger.warn("Unexpected defining key field will be passed as String: $it")
                    it.toString()
                }
            }
        }
        val includesOnlyColumns = index.functions?.isEmpty() != false
        val maybeFilterCondition = filterCondition(index) ?: return ""

        return when {
            // unique and no filter -> constraint, the type is not supported
            index.unique && maybeFilterCondition.isEmpty() && includesOnlyColumns -> {
                "ALTER TABLE $quotedTableName ADD CONSTRAINT $quotedIndexName UNIQUE $fieldsList"
            }
            // unique and filter -> index only, the type is not supported
            index.unique -> {
                "CREATE UNIQUE INDEX $quotedIndexName ON $quotedTableName $fieldsList$maybeFilterCondition"
            }
            // type -> can't be unique or constraint
            index.indexType != null -> {
                createIndexWithType(
                    name = quotedIndexName, table = quotedTableName,
                    columns = fieldsList, type = index.indexType, filterCondition = maybeFilterCondition
                )
            }

            else -> {
                "CREATE INDEX $quotedIndexName ON $quotedTableName $fieldsList$maybeFilterCondition"
            }
        }
    }

    protected open fun createIndexWithType(name: String, table: String, columns: String, type: String, filterCondition: String): String {
        validateIndexType(type)
        return "CREATE INDEX $name ON $table $columns USING $type$filterCondition"
    }

    override fun dropIndex(tableName: String, indexName: String, isUnique: Boolean, isPartialOrFunctional: Boolean): String {
        return "ALTER TABLE ${identifierManager.quoteIfNecessary(tableName)} DROP CONSTRAINT ${identifierManager.cutIfNecessaryAndQuote(indexName)}"
    }

    override fun modifyColumn(column: Column<*>, columnDiff: ColumnDiff): List<String> =
        @OptIn(InternalApi::class)
        listOf("ALTER TABLE ${currentTransaction().identity(column.table)} MODIFY COLUMN ${column.descriptionDdl(true)}")

    override fun addPrimaryKey(table: Table, pkName: String?, vararg pkColumns: Column<*>): String {
        @OptIn(InternalApi::class)
        val transaction = currentTransaction()
        val columns = pkColumns.joinToString(prefix = "(", postfix = ")") { transaction.identity(it) }
        val constraint = pkName?.let { " CONSTRAINT ${identifierManager.cutIfNecessaryAndQuote(it)} " } ?: " "
        return "ALTER TABLE ${transaction.identity(table)} ADD${constraint}PRIMARY KEY $columns"
    }
}

private val INDEX_TYPE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(?:[ \t]+[A-Za-z0-9_]+)*$")
private val INDEX_TYPE_WHITESPACE_REGEX = Regex("[ \t]+")
private val FORBIDDEN_INDEX_TYPE_KEYWORDS = setOf(
    "UNIQUE", "WHERE", "ON", "WITH", "INCLUDE", "USING", "TABLESPACE",
    "CONCURRENTLY", "INDEX", "IF", "OR", "REPLACE", "ASC", "DESC",
    "NULLS", "FIRST", "LAST", "FILTER", "PARTITION", "DROP", "ALTER", "CREATE"
)

internal fun validateIndexType(type: String) {
    require(type.isNotBlank() && INDEX_TYPE_REGEX.matches(type)) { "Invalid SQL index type: $type" }
    require(type.split(INDEX_TYPE_WHITESPACE_REGEX).none { it.uppercase() in FORBIDDEN_INDEX_TYPE_KEYWORDS }) {
        "Invalid SQL index type: $type"
    }
}

/**
 * Recursively unwraps any [ColumnWithTransform] wrappers around this column type.
 */
internal fun IColumnType<*>.unwrapTransform(): IColumnType<*> =
    (this as? ColumnWithTransform<*, *>)?.originalColumnType ?: this

/**
 * Quotes [identity] as a single SQL identifier token without splitting on `.` characters.
 */
internal fun IdentifierManagerApi.quoteSingleIdentifier(identity: String): String {
    require('\u0000' !in identity) { "SQL identifier must not contain NUL characters" }
    return if (isDotPrefixedAndUnquoted(identity) && quoteString.isNotEmpty()) {
        val q = quoteString
        quoteIfNecessary("$q${identity.replace(q, "$q$q")}$q")
    } else {
        quoteIfNecessary(identity)
    }
}

/**
 * Removes a single matched outer pair of [IdentifierManagerApi.quoteString] delimiters from [identity]
 * and unescapes doubled internal quote strings. Returns [identity] unchanged if it is not a single quoted token.
 */
internal fun IdentifierManagerApi.unquoteSingleIdentifier(identity: String): String {
    val q = quoteString
    if (q.isEmpty() || identity.length < 2 * q.length || !identity.startsWith(q) || !identity.endsWith(q)) {
        return identity
    }
    val end = identity.length - q.length
    var i = q.length
    while (i < end) {
        if (identity.startsWith(q, i)) {
            if (i + q.length >= end || !identity.startsWith(q, i + q.length)) return identity
            i += 2 * q.length
        } else {
            i++
        }
    }
    return identity.substring(q.length, end).replace("$q$q", q)
}

/**
 * Escapes this string so that it can be placed inside a SQL string literal without breaking out of it,
 * rejecting NUL bytes and additionally escaping backslash, CR, LF, and SUB on MySQL and MariaDB.
 */
@OptIn(InternalApi::class)
internal fun String.escapeSingleQuotes(): String = escapeSqlStringLiteral(this)

/**
 * Appends [value] as the string argument of a SQL function, bound as a query parameter, so that the database can
 * only ever read it as data and never as SQL.
 */
internal fun QueryBuilder.appendStringArgument(value: String) {
    registerArgument(TextColumnType(), value)
}

/**
 * Appends [value] as an escaped SQL string literal, for the positions where the database does not accept a bound
 * parameter.
 */
internal fun QueryBuilder.appendStringLiteral(value: String) {
    append("'", value.escapeSingleQuotes(), "'")
}

/**
 * Checks if the current dialect uses inline comments (MySQL syntax).
 * Returns true for MySQL and H2 in MySQL/MariaDB compatibility modes.
 * @suppress
 */
@InternalApi
internal fun isInlineCommentDialect(): Boolean {
    val dialect = currentDialect
    val isH2MysqlMode = dialect is H2Dialect && (
        dialect.h2Mode == H2Dialect.H2CompatibilityMode.MySQL ||
            dialect.h2Mode == H2Dialect.H2CompatibilityMode.MariaDB
        )
    return dialect is MysqlDialect || isH2MysqlMode
}
