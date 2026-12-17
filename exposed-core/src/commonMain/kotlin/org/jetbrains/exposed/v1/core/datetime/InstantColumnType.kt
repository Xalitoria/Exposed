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
private val ORACLE_TIMESTAMP_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter(6) }

/**
 * Base column type for storing timestamp values representing instants in time (always stored and parsed in UTC).
 */
abstract class InstantColumnType<T> : ColumnType<T>(), IDateColumnType {
    abstract fun toInstant(value: T): Instant

    abstract fun fromInstant(instant: Instant): T

    override val hasTimePart: Boolean = true

    override fun sqlType(): String = currentDialect.dataTypeProvider.timestampType()

    override fun nonNullValueToString(value: T & Any): String {
        val localDateTime = toInstant(value).toLocalDateTime(TimeZone.UTC)

        return when (val dialect = currentDialect) {
            is MysqlDialect -> {
                val formatter = if (dialect.isFractionDateTimeSupported()) {
                    MYSQL_TIMESTAMP_FRACTION_FORMAT
                } else {
                    MYSQL_TIMESTAMP_FORMAT
                }
                "'${formatter.format(localDateTime)}'"
            }
            is SQLiteDialect -> "'${formatLocalDateTimeSql(localDateTime)}'"
            is OracleDialect -> {
                val formatted = ORACLE_TIMESTAMP_FORMAT.format(localDateTime)
                "TO_TIMESTAMP('$formatted', 'YYYY-MM-DD HH24:MI:SS.FF6')"
            }
            else -> "'${formatLocalDateTimeIso(localDateTime)}'"
        }
    }

    private fun instantValueFromDB(value: Any): Instant = when (value) {
        is Instant -> value
        is OffsetDateTime -> value.toInstant()
        is LocalDateTime -> value.toInstant(TimeZone.UTC)
        is Long -> Instant.fromEpochMilliseconds(value)
        // Keep Double before Int: Kotlin/JS compiles both to `typeof === 'number'`.
        is Double -> Instant.fromEpochMilliseconds(doubleToExactLong(value, "Instant"))
        is Int -> Instant.fromEpochMilliseconds(value.toLong())
        is String -> parseInstantFromString(value)
        else -> parseInstantFromString(value.toString())
    }

    private fun parseInstantFromString(value: String): Instant {
        val trimmed = value.trim()
        val sepIdx = findDateTimeSeparator(trimmed)
        val hasExplicitOffset = sepIdx >= 0 && run {
            val timePart = trimmed.substring(sepIdx + 1)
            timePart.endsWith('Z', ignoreCase = true) ||
                timePart.indexOfAny(charArrayOf('+', '-')) >= 0
        }
        return if (hasExplicitOffset) {
            try {
                Instant.parse(trimmed)
            } catch (_: IllegalArgumentException) {
                OffsetDateTime.parse(trimmed).toInstant()
            }
        } else {
            parseLocalDateTimeFlexible(trimmed).toInstant(TimeZone.UTC)
        }
    }

    override fun valueFromDB(value: Any): T {
        return fromInstant(instantValueFromDB(value))
    }

    override fun readObject(rs: RowApi, index: Int): Any? = rs.getObject(index)

    override fun notNullValueToDB(value: T & Any): Any {
        val instant = toInstant(value)
        val localDateTime = instant.toLocalDateTime(TimeZone.UTC)

        @OptIn(InternalApi::class)
        @Suppress("MagicNumber")
        return when (val dialect = currentDialect) {
            is SQLiteDialect -> formatLocalDateTimeSql(localDateTime)
            is MysqlDialect if (
                dialect !is MariaDBDialect &&
                    !currentTransaction().db.version.covers(8, 0)
                ) -> {
                if (dialect.isFractionDateTimeSupported()) {
                    MYSQL_TIMESTAMP_FRACTION_FORMAT.format(localDateTime)
                } else {
                    MYSQL_TIMESTAMP_FORMAT.format(localDateTime)
                }
            }
            else -> instant
        }
    }

    override fun nonNullValueAsDefaultString(value: T & Any): String {
        val dialect = currentDialect
        val localDateTime = toInstant(value).toLocalDateTime(TimeZone.UTC)

        return when {
            dialect is PostgreSQLDialect -> {
                val formatted = formatLocalDateTimeSql(localDateTime)
                "'$formatted'::timestamp without time zone"
            }
            dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle -> {
                val formatted = formatLocalDateTimeSql(localDateTime)
                "'$formatted'"
            }
            else -> super.nonNullValueAsDefaultString(value)
        }
    }
}
