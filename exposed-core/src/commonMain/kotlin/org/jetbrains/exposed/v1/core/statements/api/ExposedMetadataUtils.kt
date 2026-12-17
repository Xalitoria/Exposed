package org.jetbrains.exposed.v1.core.statements.api

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect.H2CompatibilityMode
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.core.vendors.h2Mode
import org.jetbrains.exposed.v1.core.SqlTypes as Types

/** @suppress */
@InternalApi
object ExposedMetadataUtils {
    private val CHAR_VARYING_REGEX = Regex("CHARACTER VARYING(?:\\(\\d+\\))?")
    private val CHAR_REGEX = Regex("CHARACTER(?:\\(\\d+\\))?")
    private val BINARY_VARYING_REGEX = Regex("BINARY VARYING(?:\\(\\d+\\))?")

    /** Extracts result data about a specific column as [ColumnMetadata]. */
    fun RowApi.asColumnMetadata(prefetchedColumnTypes: Map<String, String> = emptyMap()): ColumnMetadata {
        val defaultDbValue = getObject("COLUMN_DEF", String::class)?.let {
            sanitizedDefault(it)
        }
        val autoIncrement = getObject("IS_AUTOINCREMENT", String::class) == "YES"
        val type = getObject("DATA_TYPE")?.toString()?.toInt() ?: 0
        val name = getStringOrThrow("COLUMN_NAME")
        val nullable = getObject("NULLABLE")?.toString()?.lowercase() in listOf("true", "1")
        val size = getObject("COLUMN_SIZE")?.toString()?.toInt().takeIf { it != 0 }
        val scale = getObject("DECIMAL_DIGITS")?.toString()?.toInt().takeIf { it != 0 }
        val sqlType = getColumnType(this, prefetchedColumnTypes)
        val comment = getObject("REMARKS")?.toString()?.takeIf { it.isNotBlank() }

        return ColumnMetadata(name, type, sqlType, nullable, size, scale, autoIncrement, defaultDbValue?.takeIf { !autoIncrement }, comment)
    }

    private fun RowApi.getStringOrThrow(
        field: String,
        transform: String.() -> String = { this }
    ): String {
        return getObject(field, String::class)
            ?.transform()
            ?: error("Object retrieved from field $field in current data row is null")
    }

    private fun getColumnType(result: RowApi, prefetchedColumnTypes: Map<String, String>): String {
        if (currentDialect !is H2Dialect) return ""

        val columnName = result.getStringOrThrow("COLUMN_NAME")
        val columnType = prefetchedColumnTypes[columnName]
            ?: result.getStringOrThrow("TYPE_NAME") { uppercase() }
        val dataType = result.getObject("DATA_TYPE")?.toString()?.toInt()
        return if (dataType == Types.ARRAY) {
            val baseType = columnType.substringBefore(" ARRAY")
            normalizedColumnType(baseType) + columnType.replaceBefore(" ARRAY", "")
        } else {
            normalizedColumnType(columnType)
        }
    }

    /** Returns the normalized column type. */
    private fun normalizedColumnType(columnType: String): String {
        val h2Mode = currentDialect.h2Mode
        return when {
            CHAR_VARYING_REGEX.matches(columnType) -> when (h2Mode) {
                H2CompatibilityMode.Oracle -> columnType.replace("CHARACTER VARYING", "VARCHAR2")
                else -> columnType.replace("CHARACTER VARYING", "VARCHAR")
            }
            CHAR_REGEX.matches(columnType) -> columnType.replace("CHARACTER", "CHAR")
            BINARY_VARYING_REGEX.matches(columnType) -> when (h2Mode) {
                H2CompatibilityMode.PostgreSQL -> "bytea"
                H2CompatibilityMode.Oracle -> columnType.replace("BINARY VARYING", "RAW")
                else -> columnType.replace("BINARY VARYING", "VARBINARY")
            }
            columnType == "BOOLEAN" -> when (h2Mode) {
                H2CompatibilityMode.SQLServer -> "BIT"
                else -> columnType
            }
            columnType == "BINARY LARGE OBJECT" -> "BLOB"
            columnType == "CHARACTER LARGE OBJECT" -> "CLOB"
            columnType == "INTEGER" && h2Mode != H2CompatibilityMode.Oracle -> "INT"
            else -> columnType
        }
    }

    /**
     * Here is the table of default values which are returned from the column `"COLUMN_DEF"` depending on how it was configured:
     *
     * - Not set: `varchar("any", 128).nullable()`
     * - Set null: `varchar("any", 128).nullable().default(null)`
     * - Set "NULL": `varchar("any", 128).nullable().default("NULL")`
     * ```
     * DB                  Not set    Set null                    Set "NULL"
     * SqlServer           null       "(NULL)"                    "('NULL')"
     * SQLite              null       "NULL"                      "'NULL'"
     * Postgres            null       "NULL::character varying"   "'NULL'::character varying"
     * PostgresNG          null       "NULL::character varying"   "'NULL'::character varying"
     * Oracle              null       "NULL "                     "'NULL' "
     * MySql5              null       null                        "NULL"
     * MySql8              null       null                        "NULL"
     * MariaDB3            "NULL"     "NULL"                      "'NULL'"
     * MariaDB2            "NULL"     "NULL"                      "'NULL'"
     * H2V2                null       "NULL"                      "'NULL'"
     * H2V2 (MySql)        null       "NULL"                      "'NULL'"
     * H2V2 (MariaDB)      null       "NULL"                      "'NULL'"
     * H2V2 (PSQL)         null       "NULL"                      "'NULL'"
     * H2V2 (Oracle)       null       "NULL"                      "'NULL'"
     * H2V2 (SqlServer)    null       "NULL"                      "'NULL'"
     * ```
     * According to this table there is no simple rule of what is the default value. It should be checked
     * for each DB (or groups of DBs) specifically.
     * In the case of MySql and MariaDB it's also not possible to say whether was default value skipped or
     * explicitly set to `null`.
     *
     * @return `null` - if the value was set to `null` or not configured. `defaultValue` in other case.
     */
    private fun sanitizedDefault(defaultValue: String): String? {
        val dialect = currentDialect
        val h2Mode = dialect.h2Mode
        return when {
            // Check for MariaDB must be before MySql because MariaDBDialect as a class inherits MysqlDialect
            dialect is MariaDBDialect || h2Mode == H2CompatibilityMode.MariaDB -> when {
                defaultValue.startsWith("b'") -> defaultValue.substringAfter("b'").trim('\'')
                else -> defaultValue.extractNullAndStringFromDefaultValue()
            }
            // A special case, because MySql returns default string "NULL" as string "NULL", but other DBs return it as "'NULL'"
            dialect is MysqlDialect && defaultValue == "NULL" -> defaultValue
            dialect is MysqlDialect || h2Mode == H2CompatibilityMode.MySQL -> when {
                defaultValue.startsWith("b'") -> defaultValue.substringAfter("b'").trim('\'')
                else -> defaultValue.extractNullAndStringFromDefaultValue()
            }
            dialect is SQLServerDialect -> defaultValue.stripBalancedOuterParens().extractNullAndStringFromDefaultValue()
            dialect is OracleDialect -> defaultValue.trim().extractNullAndStringFromDefaultValue()
            else -> defaultValue.extractNullAndStringFromDefaultValue()
        }
    }

    private fun String.stripBalancedOuterParens(): String {
        var current = this
        while (current.length >= 2 && current.first() == '(' && current.last() == ')') {
            var depth = 0
            var inQuote = false
            var wrapsWhole = true
            var i = 0
            while (i < current.length) {
                val c = current[i]
                if (inQuote) {
                    if (c == '\'') {
                        if (i + 1 < current.length && current[i + 1] == '\'') {
                            i += 2
                            continue
                        }
                        inQuote = false
                    }
                } else {
                    when (c) {
                        '\'' -> inQuote = true
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0 && i < current.length - 1) {
                                wrapsWhole = false
                                break
                            }
                        }
                    }
                }
                i++
            }
            if (!wrapsWhole || depth != 0 || inQuote) break
            current = current.substring(1, current.length - 1)
        }
        return current
    }

    private fun String.isSingleQuotedString(): Boolean {
        if (length < 2 || first() != '\'' || last() != '\'') return false
        var i = 1
        while (i < length - 1) {
            if (this[i] == '\'') {
                if (i + 1 >= length - 1 || this[i + 1] != '\'') return false
                i += 2
            } else {
                i++
            }
        }
        return true
    }

    private fun String.extractNullAndStringFromDefaultValue() = when {
        this == "NULL" || this.startsWith("NULL::") -> null
        this.isSingleQuotedString() -> this.substring(1, this.length - 1).replace("''", "'")
        else -> this
    }
}
