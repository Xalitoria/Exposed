package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.vendors.*
import kotlin.time.Instant

@Suppress("MagicNumber")
private val MYSQL_TIMESTAMP_FRACTION_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter(fraction = 6) }

private val MYSQL_TIMESTAMP_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter() }

@Suppress("MagicNumber")
private val ORACLE_SQLITE_TIMESTAMP_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter(3) }

private val DEFAULT_TIMESTAMP_FORMAT: DateTimeFormat<LocalDateTime> = LocalDateTime.Formats.ISO

/**
 * Base column type for storing timestamp values representing instants in time.
 */
abstract class InstantColumnType<T> : ColumnType<T>(), IDateColumnType {
    abstract fun toInstant(value: T): Instant

    abstract fun fromInstant(instant: Instant): T

    override val hasTimePart: Boolean = true

    override fun sqlType(): String = currentDialect.dataTypeProvider.timestampType()

    override fun nonNullValueToString(value: T & Any): String {
        val localDateTime = toInstant(value).toLocalDateTime(TimeZone.currentSystemDefault())

        return when (val dialect = currentDialect) {
            is MysqlDialect -> {
                val formatter = if (dialect.isFractionDateTimeSupported()) {
                    MYSQL_TIMESTAMP_FRACTION_FORMAT
                } else {
                    MYSQL_TIMESTAMP_FORMAT
                }
                "'${formatter.formatAndTrimStart(localDateTime)}'"
            }
            is SQLiteDialect -> "'${ORACLE_SQLITE_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)}'"
            is OracleDialect -> {
                val formatted = ORACLE_SQLITE_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)
                "TO_TIMESTAMP('$formatted', 'YYYY-MM-DD HH24:MI:SS.FF3')"
            }
            else -> "'${DEFAULT_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)}'"
        }
    }

    private fun instantValueFromDB(value: Any): Instant = when (value) {
        is Instant -> value
        is OffsetDateTime -> value.toInstant()
        is LocalDateTime -> value.toInstant(TimeZone.currentSystemDefault())
        is Long -> Instant.fromEpochMilliseconds(value)
        is String -> parseInstantFromString(value)
        else -> parseInstantFromString(value.toString())
    }

    private fun parseInstantFromString(value: String): Instant {
        val trimmed = value.trim()
        val hasExplicitOffset = trimmed.endsWith('Z', ignoreCase = true) ||
            trimmed.indexOfAny(charArrayOf('+', '-'), startIndex = 10) >= 0
        return if (hasExplicitOffset) {
            try {
                Instant.parse(trimmed)
            } catch (_: IllegalArgumentException) {
                OffsetDateTime.parse(trimmed).toInstant()
            }
        } else {
            parseLocalDateTimeFlexible(trimmed).toInstant(TimeZone.currentSystemDefault())
        }
    }

    override fun valueFromDB(value: Any): T {
        return fromInstant(instantValueFromDB(value))
    }

    override fun readObject(rs: RowApi, index: Int): Any? {
        return if (currentDialect is SQLiteDialect) {
            rs.getObject(index)
        } else {
            rs.getObject(index, Instant::class, this)
        }
    }

    override fun notNullValueToDB(value: T & Any): Any {
        val instant = toInstant(value)
        val localDateTime = instant.toLocalDateTime(TimeZone.currentSystemDefault())

        @OptIn(InternalApi::class)
        @Suppress("MagicNumber")
        return when (val dialect = currentDialect) {
            is SQLiteDialect -> ORACLE_SQLITE_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)
            is MysqlDialect if (
                dialect !is MariaDBDialect &&
                    !currentTransaction().db.version.covers(8, 0)
                ) -> {
                if (dialect.isFractionDateTimeSupported()) {
                    MYSQL_TIMESTAMP_FRACTION_FORMAT.formatAndTrimStart(localDateTime)
                } else {
                    MYSQL_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)
                }
            }
            else -> instant
        }
    }

    override fun nonNullValueAsDefaultString(value: T & Any): String {
        val dialect = currentDialect
        val localDateTime = toInstant(value).toLocalDateTime(TimeZone.currentSystemDefault())

        return when {
            dialect is PostgreSQLDialect -> {
                val formatted = ORACLE_SQLITE_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)
                "'${formatted.trimEnd('0').trimEnd('.')}'::timestamp without time zone"
            }
            dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle -> {
                val formatted = ORACLE_SQLITE_TIMESTAMP_FORMAT.formatAndTrimStart(localDateTime)
                "'${formatted.trimEnd('0').trimEnd('.')}'"
            }
            else -> super.nonNullValueAsDefaultString(value)
        }
    }

    private fun DateTimeFormat<LocalDateTime>.formatAndTrimStart(value: LocalDateTime): String = format(value).trimStart('+')
}
