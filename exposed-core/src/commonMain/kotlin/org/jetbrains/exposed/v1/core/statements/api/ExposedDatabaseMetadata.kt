package org.jetbrains.exposed.v1.core.statements.api

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect.H2CompatibilityMode
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.core.vendors.h2Mode
import org.jetbrains.exposed.v1.core.SqlTypes as Types

/**
 * Base class responsible for shared utility methods needed for retrieving and storing information about
 * the underlying driver and associated [database].
 */
abstract class ExposedDatabaseMetadata(val database: String) {
    /** Clears and resets any stored information about the database's current schema to default values. */
    abstract fun resetCurrentScheme()

    /**
     * Returns the corresponding [ReferenceOption] for the specified [refOption] result,
     * or `null` if the database result is an invalid string without a corresponding match.
     */
    protected abstract fun resolveReferenceOption(refOption: String): ReferenceOption?

    /** Clears any cached values. */
    abstract fun cleanCache()

    /** The database-specific and metadata-reliant implementation of [IdentifierManagerApi]. */
    abstract val identifierManager: IdentifierManagerApi

    /** Returns whether a defined column is of the same type as the column to which it is mapped in the database. */
    fun areEquivalentColumnTypes(
        columnMetadataSqlType: String,
        columnMetadataType: Int,
        columnType: String
    ): Boolean {
        return when {
            columnMetadataSqlType.equals(columnType, ignoreCase = true) -> true
            currentDialect is H2Dialect -> areEquivalentColumnTypesH2(columnMetadataSqlType, columnMetadataType, columnType)
            else -> false
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun areEquivalentColumnTypesH2(columnMetadataSqlType: String, columnMetadataJdbcType: Int, columnType: String): Boolean {
        val dialect = currentDialect

        val columnMetadataSqlType = columnMetadataSqlType.uppercase()
        val columnType = columnType.uppercase()

        if (columnMetadataJdbcType == Types.ARRAY) {
            val baseType = columnMetadataSqlType.substringBefore(" ARRAY")
            return areEquivalentColumnTypes(baseType, Types.OTHER, columnType.substringBefore(" ARRAY")) &&
                areEquivalentColumnTypes(columnMetadataSqlType.replaceBefore("ARRAY", ""), Types.OTHER, columnType.replaceBefore("ARRAY", ""))
        }

        if (columnType == "TEXT" && columnMetadataSqlType == "VARCHAR") {
            return true
        }

        if (H2Dialect.VARCHAR_REGEX.matches(columnMetadataSqlType) && H2Dialect.VARCHAR_REGEX.matches(columnType)) {
            return true
        }

        if (H2Dialect.VARBINARY_REGEX.matches(columnMetadataSqlType) && H2Dialect.VARBINARY_REGEX.matches(columnType)) {
            return true
        }

        return when (dialect.h2Mode) {
            H2CompatibilityMode.PostgreSQL -> {
                when {
                    // Auto-increment difference is dealt with elsewhere
                    (columnType == "SERIAL" && columnMetadataSqlType == "INT") || (columnType == "BIGSERIAL" && columnMetadataSqlType == "BIGINT") -> true
                    else -> false
                }
            }
            H2CompatibilityMode.Oracle -> {
                when {
                    columnType == "DATE" && columnMetadataSqlType == "TIMESTAMP(0)" -> true
                    // Unlike Oracle, H2 Oracle mode does not distinguish between VARCHAR2(4000) and VARCHAR2(4000 CHAR).
                    // It treats the length as a character count and does not enforce a separate byte limit.
                    H2Dialect.VARCHAR2_REGEX.matches(columnMetadataSqlType) && H2Dialect.VARCHAR2_REGEX.matches(columnType) -> true
                    else -> {
                        // H2 maps NUMBER to NUMERIC
                        val numberMatch = H2Dialect.NUMBER_REGEX.find(columnType)
                        val numericMatch = H2Dialect.NUMERIC_REGEX.find(columnMetadataSqlType)
                        if (numberMatch != null && numericMatch != null) {
                            numberMatch.groupValues[1] == numericMatch.groupValues[1] // compare precision
                        } else {
                            false
                        }
                    }
                }
            }
            H2CompatibilityMode.SQLServer ->
                when {
                    columnType.equals("uniqueidentifier", ignoreCase = true) && columnMetadataSqlType == "UUID" -> true
                    // Auto-increment difference is dealt with elsewhere
                    columnType.contains(" IDENTITY") ->
                        areEquivalentColumnTypes(columnMetadataSqlType, columnMetadataJdbcType, columnType.substringBefore(" IDENTITY"))
                    // H2 maps DATETIME2 to TIMESTAMP
                    H2Dialect.DATETIME2_REGEX.matches(columnType) && H2Dialect.TIMESTAMP_REGEX.matches(columnMetadataSqlType) -> true
                    // H2 maps NVARCHAR to VARCHAR
                    H2Dialect.NVARCHAR_REGEX.matches(columnType) && H2Dialect.VARCHAR_REGEX.matches(columnMetadataSqlType) -> true
                    else -> false
                }
            null, H2CompatibilityMode.MySQL, H2CompatibilityMode.MariaDB ->
                when {
                    // Auto-increment difference is dealt with elsewhere
                    columnType.contains(" AUTO_INCREMENT") ->
                        areEquivalentColumnTypes(columnMetadataSqlType, columnMetadataJdbcType, columnType.substringBefore(" AUTO_INCREMENT"))
                    // H2 maps DATETIME to TIMESTAMP
                    H2Dialect.DATETIME_REGEX.matches(columnType) && H2Dialect.TIMESTAMP_REGEX.matches(columnMetadataSqlType) -> true
                    else -> false
                }
        }
    }
}
