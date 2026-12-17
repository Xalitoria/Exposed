package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect

/**
 * Base class representing an SQL statement that can be executed.
 *
 * @param type The specific [StatementType], usually represented by the leading word in the command syntax.
 * @param targets Tables on which to perform the SQL statement.
 */
abstract class Statement<out T>(val type: StatementType, val targets: List<Table>) {
    /**
     * Returns the string representation of an SQL statement.
     *
     * If necessary, [transaction] can be used to ensure that database-specific syntax is used to generate the string.
     * To return a non-parameterized string, set [prepared] to `false`.
     */
    abstract fun prepareSQL(transaction: Transaction, prepared: Boolean = true): String

    /** Returns all mappings of columns and expression types to their values needed to prepare an SQL statement. */
    abstract fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>>
}

/** Holds information related to a particular [statement] and the [args] needed to prepare it for execution. */
class StatementContext(val statement: Statement<*>, val args: Iterable<Pair<IColumnType<*>, Any?>>) {
    /** Returns the string representation of the SQL statement associated with this [StatementContext]. */
    fun sql(transaction: Transaction) = statement.prepareSQL(transaction)
}

/**
 * Returns the string representation of [this] context's [Statement] with its argument values included
 * directly instead of parameter placeholders.
 */
fun StatementContext.expandArgs(transaction: Transaction): String {
    val sql = sql(transaction)
    val iterator = args.iterator()

    if (!iterator.hasNext()) return sql

    val dialect = transaction.db.dialect
    val isMysql = dialect is MysqlDialect
    val isPostgres = dialect is PostgreSQLDialect
    val isSqlServer = dialect is SQLServerDialect
    val supportsNestedBlockComments = isPostgres || isSqlServer || dialect is H2Dialect

    return buildString(sql.length + 32) {
        var activeQuote: Char? = null
        var inEscapeString = false
        var lastPos = 0

        var i = 0
        while (i < sql.length) {
            val char = sql[i]
            if (activeQuote != null) {
                val supportsBackslashEscape = (isMysql && (activeQuote == '\'' || activeQuote == '"')) ||
                    (inEscapeString && activeQuote == '\'')
                if (supportsBackslashEscape && char == '\\') {
                    i += 2
                    continue
                }
                if (char == activeQuote) {
                    if (sql.getOrNull(i + 1) == activeQuote) {
                        i += 2
                        continue
                    }
                    activeQuote = null
                    inEscapeString = false
                }
                i++
                continue
            }

            when {
                char == '-' && sql.getOrNull(i + 1) == '-' -> {
                    i += 2
                    while (i < sql.length && sql[i] != '\n' && sql[i] != '\r') i++
                    if (i < sql.length) i++
                }
                isMysql && char == '#' -> {
                    i++
                    while (i < sql.length && sql[i] != '\n' && sql[i] != '\r') i++
                    if (i < sql.length) i++
                }
                char == '/' && sql.getOrNull(i + 1) == '*' -> {
                    var depth = 1
                    i += 2
                    while (i < sql.length && depth > 0) {
                        if (supportsNestedBlockComments && sql[i] == '/' && sql.getOrNull(i + 1) == '*') {
                            depth++
                            i += 2
                        } else if (sql[i] == '*' && sql.getOrNull(i + 1) == '/') {
                            depth--
                            i += 2
                        } else {
                            i++
                        }
                    }
                }
                isPostgres && char == '$' && !sql.getOrNull(i - 1).isSqlIdentifierChar() -> {
                    val tagEnd = findDollarQuoteTagEnd(sql, i)
                    if (tagEnd > i) {
                        val tag = sql.substring(i, tagEnd + 1)
                        val closeIdx = sql.indexOf(tag, tagEnd + 1)
                        i = if (closeIdx < 0) sql.length else closeIdx + tag.length
                    } else {
                        i++
                    }
                }
                isPostgres && (char == 'E' || char == 'e') && sql.getOrNull(i + 1) == '\'' &&
                    !sql.getOrNull(i - 1).isSqlIdentifierChar() -> {
                    activeQuote = '\''
                    inEscapeString = true
                    i += 2
                }
                isSqlServer && char == '[' -> {
                    i++
                    while (i < sql.length) {
                        if (sql[i] == ']') {
                            if (sql.getOrNull(i + 1) == ']') {
                                i += 2
                            } else {
                                i++
                                break
                            }
                        } else {
                            i++
                        }
                    }
                }
                char == '\'' || char == '"' || (isMysql && char == '`') -> {
                    activeQuote = char
                    i++
                }
                char == '?' -> {
                    if (sql.getOrNull(i + 1) == '?') {
                        i += 2
                        continue
                    }
                    if (!iterator.hasNext()) {
                        i++
                        continue
                    }
                    append(sql, lastPos, i)
                    lastPos = i + 1
                    @Suppress("UNCHECKED_CAST")
                    val (col, value) = iterator.next()
                    append((col as IColumnType<Any>).valueToString(value))
                    i++
                }
                else -> i++
            }
        }

        if (lastPos < sql.length) {
            append(sql, lastPos, sql.length)
        }
    }
}

private fun Char?.isSqlIdentifierChar(): Boolean =
    this != null && (this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_' || this == '$')

private fun findDollarQuoteTagEnd(sql: String, start: Int): Int {
    var j = start + 1
    if (j >= sql.length) return -1
    if (sql[j] == '$') return j
    val first = sql[j]
    if (first !in 'a'..'z' && first !in 'A'..'Z' && first != '_') return -1
    j++
    while (j < sql.length) {
        val c = sql[j]
        if (c == '$') return j
        if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9' && c != '_') return -1
        j++
    }
    return -1
}

/** Represents the groups that are used to classify the purpose of an SQL statement. */
enum class StatementGroup {
    /** Data definition language group. */
    DDL,

    /** Data manipulation language group. */
    DML
}

/**
 * Possible SQL statement types, most often represented by the leading word in the command syntax.
 *
 * @property group The [StatementGroup] associated with the SQL statement.
 */
enum class StatementType(val group: StatementGroup) {
    /** A SELECT statement to query data. */
    SELECT(StatementGroup.DML),

    /** An INSERT statement to insert new records. */
    INSERT(StatementGroup.DML),

    /** An UPDATE statement to modify existing records. */
    UPDATE(StatementGroup.DML),

    /** A DELETE statement to delete existing records. */
    DELETE(StatementGroup.DML),

    /** A GRANT statement to provide privileges on database objects. */
    GRANT(StatementGroup.DDL),

    /** A CREATE statement to create database objects. */
    CREATE(StatementGroup.DDL),

    /** An ALTER statement to modify database objects. */
    ALTER(StatementGroup.DDL),

    /** A TRUNCATE statement to delete data in a database object. */
    TRUNCATE(StatementGroup.DDL),

    /** A DROP statement to delete database objects. */
    DROP(StatementGroup.DDL),

    /** An EXEC statement to execute a stored procedure or command. */
    EXEC(StatementGroup.DML),

    /** A PRAGMA statement to configure or query the internal database state. */
    PRAGMA(StatementGroup.DML),

    /** A SHOW statement to provide information about database objects. */
    SHOW(StatementGroup.DML),

    /** Represents multiple statements of mixed types concatenated in a single string. */
    MULTI(StatementGroup.DML),

    /** Represents statements not covered by existing constants. */
    OTHER(StatementGroup.DDL),

    /** A MERGE statement to insert, update, or delete values by comparing data between source and destination tables. */
    MERGE(StatementGroup.DML),
}

/** Stores the result generated by a database after statement execution and indicates the form of the result. */
sealed class StatementResult {
    /** Stores the affected row [count] (or update count) retrieved on statement execution. */
    data class Count(val count: Int) : StatementResult()

    /** Stores the [resultSet] retrieved on statement execution. */
    data class Object(val resultSet: ResultApi) : StatementResult()
}
