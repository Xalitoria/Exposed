package org.jetbrains.exposed.v1.driver.spi

import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi

/**
 * Pure Kotlin Multiplatform [IdentifierManagerApi] implementation configurable per SQL dialect.
 */
class DefaultIdentifierManager(
    override val quoteString: String = "\"",
    override val isUpperCaseIdentifiers: Boolean = false,
    override val isUpperCaseQuotedIdentifiers: Boolean = false,
    override val isLowerCaseIdentifiers: Boolean = true,
    override val isLowerCaseQuotedIdentifiers: Boolean = false,
    override val supportsMixedIdentifiers: Boolean = false,
    override val supportsMixedQuotedIdentifiers: Boolean = true,
    private val vendorKeywords: List<String> = emptyList(),
    override val extraNameCharacters: String = "",
    override val maxColumnNameLength: Int = 63,
) : IdentifierManagerApi() {
    override fun dbKeywords(): List<String> = vendorKeywords

    override val oracleVersion: OracleVersion = OracleVersion.NonOracle

    companion object {
        private val SQLITE_KEYWORDS = listOf(
            "ABORT", "ACTION", "AFTER", "ANALYZE", "ATTACH", "AUTOINCREMENT", "BEFORE", "CASCADE",
            "CONFLICT", "DATABASE", "DEFERRABLE", "DEFERRED", "DETACH", "DO", "EXPLAIN", "FAIL",
            "GENERATED", "GLOB", "IF", "IGNORE", "IMMEDIATE", "INDEX", "INDEXED", "INITIALLY",
            "INSTEAD", "ISNULL", "KEY", "LIMIT", "NOTHING", "NOTNULL", "NULLS", "OFFSET", "PLAN",
            "PRAGMA", "QUERY", "RAISE", "REGEXP", "REINDEX", "RENAME", "REPLACE", "RESTRICT",
            "RETURNING", "TEMP", "TEMPORARY", "TRANSACTION", "VACUUM", "VIEW", "VIRTUAL"
        )

        private val POSTGRES_KEYWORDS = listOf(
            "ANALYSE", "ANALYZE", "ASC", "ASYMMETRIC", "CONCURRENTLY", "DEFERRABLE", "DESC", "DO",
            "FREEZE", "ILIKE", "INITIALLY", "ISNULL", "LIMIT", "NOTNULL", "OFFSET", "PLACING",
            "RETURNING", "SYMMETRIC", "VARIADIC", "VERBOSE"
        )

        private val MYSQL_KEYWORDS = listOf(
            "ACCESSIBLE", "ANALYZE", "CHANGE", "DATABASE", "DATABASES", "DELAYED", "DIV", "DUAL",
            "EMPTY", "ENCLOSED", "ESCAPED", "EXPLAIN", "FLOAT4", "FLOAT8", "FORCE", "FULLTEXT",
            "GENERATED", "HIGH_PRIORITY", "IF", "IGNORE", "INDEX", "INFILE", "INT1", "INT2", "INT3",
            "INT4", "INT8", "IO_AFTER_GTIDS", "IO_BEFORE_GTIDS", "JSON_TABLE", "KEY", "KEYS", "KILL",
            "LIMIT", "LINEAR", "LINES", "LOAD", "LOCK", "LONG", "LONGBLOB", "LONGTEXT", "LOW_PRIORITY",
            "MASTER_BIND", "MASTER_SSL_VERIFY_SERVER_CERT", "MAXVALUE", "MEDIUMBLOB", "MEDIUMINT",
            "MEDIUMTEXT", "MIDDLEINT", "NO_WRITE_TO_BINLOG", "OPTIMIZE", "OPTIMIZER_COSTS", "OPTION",
            "OPTIONALLY", "OUTFILE", "PURGE", "READ_WRITE", "REGEXP", "RENAME", "REPLACE", "REQUIRE",
            "RLIKE", "SCHEMAS", "SEPARATOR", "SHOW", "SPATIAL", "SQL_BIG_RESULT", "SQL_CALC_FOUND_ROWS",
            "SQL_SMALL_RESULT", "SSL", "STARTING", "STORED", "STRAIGHT_JOIN", "TERMINATED", "TINYBLOB",
            "TINYINT", "TINYTEXT", "UNLOCK", "UNSIGNED", "USAGE", "USE", "UTC_DATE", "UTC_TIME",
            "UTC_TIMESTAMP", "VARBINARY", "VARCHARACTER", "VIRTUAL", "XOR", "ZEROFILL"
        )

        fun sqlite(): DefaultIdentifierManager = DefaultIdentifierManager(
            quoteString = "\"",
            isUpperCaseIdentifiers = false,
            isUpperCaseQuotedIdentifiers = false,
            isLowerCaseIdentifiers = false,
            isLowerCaseQuotedIdentifiers = false,
            supportsMixedIdentifiers = true,
            supportsMixedQuotedIdentifiers = true,
            vendorKeywords = SQLITE_KEYWORDS,
            maxColumnNameLength = Int.MAX_VALUE
        )

        fun postgres(): DefaultIdentifierManager = DefaultIdentifierManager(
            quoteString = "\"",
            isUpperCaseIdentifiers = false,
            isUpperCaseQuotedIdentifiers = false,
            isLowerCaseIdentifiers = true,
            isLowerCaseQuotedIdentifiers = false,
            supportsMixedIdentifiers = false,
            supportsMixedQuotedIdentifiers = true,
            vendorKeywords = POSTGRES_KEYWORDS,
            maxColumnNameLength = 63
        )

        fun mysql(): DefaultIdentifierManager = DefaultIdentifierManager(
            quoteString = "`",
            isUpperCaseIdentifiers = false,
            isUpperCaseQuotedIdentifiers = false,
            isLowerCaseIdentifiers = false,
            isLowerCaseQuotedIdentifiers = false,
            supportsMixedIdentifiers = true,
            supportsMixedQuotedIdentifiers = true,
            vendorKeywords = MYSQL_KEYWORDS,
            maxColumnNameLength = 64
        )
    }
}
