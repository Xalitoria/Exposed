package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import kotlin.time.Instant

private val ORACLE_DATETIME_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter(fraction = 6) }

private val MYSQL_FRACTION_DATETIME_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter(fraction = 6) }

private val MYSQL_DATETIME_FORMAT: DateTimeFormat<LocalDateTime> by lazy { createLocalDateTimeFormatter() }

private val DEFAULT_DATETIME_FORMAT: DateTimeFormat<LocalDateTime> by lazy {
    LocalDateTime.Format {
        date(LocalDate.Formats.ISO)
        char('T')
        time(LocalTime.Formats.ISO)
    }
}

/**
 * Base column type for storing date and time values without timezone information.
 */
abstract class LocalDateTimeColumnType<T> : ColumnType<T>(), IDateColumnType {
    abstract fun toLocalDateTime(value: T): LocalDateTime

    abstract fun fromLocalDateTime(value: LocalDateTime): T

    override val hasTimePart: Boolean = true

    override fun sqlType(): String = currentDialect.dataTypeProvider.dateTimeType()

    override fun nonNullValueToString(value: T & Any): String {
        val dateTime = toLocalDateTime(value)

        return when (val dialect = currentDialect) {
            is SQLiteDialect -> "'${formatLocalDateTimeSql(dateTime)}'"
            is OracleDialect -> {
                val formatted = ORACLE_DATETIME_FORMAT.format(dateTime)
                "TO_TIMESTAMP('$formatted', 'YYYY-MM-DD HH24:MI:SS.FF6')"
            }
            is MysqlDialect -> {
                val formatter = if (dialect.isFractionDateTimeSupported()) {
                    MYSQL_FRACTION_DATETIME_FORMAT
                } else {
                    MYSQL_DATETIME_FORMAT
                }
                "'${formatter.format(dateTime)}'"
            }
            else -> "'${DEFAULT_DATETIME_FORMAT.format(dateTime)}'"
        }
    }

    private fun localDateTimeValueFromDB(value: Any): LocalDateTime? = when (value) {
        is LocalDateTime -> value
        is Instant -> value.toLocalDateTime(TimeZone.UTC)
        is OffsetDateTime -> value.localDateTime
        is Long -> longToLocalDateTime(value)
        // Keep Double before Int: Kotlin/JS compiles both to `typeof === 'number'`.
        is Double -> longToLocalDateTime(doubleToExactLong(value, "LocalDateTime"))
        is Int -> longToLocalDateTime(value.toLong())
        is String -> parseLocalDateTimeFlexible(value)
        else -> parseLocalDateTimeFlexible(value.toString())
    }

    override fun valueFromDB(value: Any): T? {
        return localDateTimeValueFromDB(value)?.let { fromLocalDateTime(it) }
    }

    private fun longToLocalDateTime(millis: Long): LocalDateTime {
        return Instant.fromEpochMilliseconds(millis).toLocalDateTime(TimeZone.UTC)
    }

    override fun notNullValueToDB(value: T & Any): Any {
        val localDateTime = toLocalDateTime(value)
        return when {
            currentDialect is SQLiteDialect -> formatLocalDateTimeSql(localDateTime)
            else -> localDateTime
        }
    }

    override fun readObject(rs: RowApi, index: Int): Any? = rs.getObject(index)

    override fun nonNullValueAsDefaultString(value: T & Any): String {
        val dialect = currentDialect
        val localDateTime = toLocalDateTime(value)

        return when {
            dialect is PostgreSQLDialect -> {
                val formatted = formatLocalDateTimeSql(localDateTime)
                "'$formatted'::timestamp without time zone"
            }
            (dialect as? H2Dialect)?.h2Mode == H2Dialect.H2CompatibilityMode.Oracle -> {
                val formatted = formatLocalDateTimeSql(localDateTime)
                "'$formatted'"
            }
            else -> super.nonNullValueAsDefaultString(value)
        }
    }
}

internal fun parseLocalDateTimeFlexible(value: String): LocalDateTime {
    val trimmed = value.trim()
    val sepIdx = findDateTimeSeparator(trimmed)
    if (sepIdx >= 0) {
        val datePart = trimmed.substring(0, sepIdx)
        val rest = trimmed.substring(sepIdx + 1).trimStart()
        val offsetIdx = when {
            rest.endsWith('Z', ignoreCase = true) -> rest.length - 1
            else -> rest.indexOfAny(charArrayOf('+', '-'))
        }
        val timePart = if (offsetIdx >= 0) rest.substring(0, offsetIdx).trimEnd() else rest
        return LocalDateTime.parse("${datePart}T$timePart")
    }
    return LocalDateTime.parse(trimmed)
}

internal fun createLocalDateTimeFormatter(fraction: Int = 0) = LocalDateTime.Format {
    date(LocalDate.Formats.ISO)
    char(' ')
    hour()
    char(':')
    minute()
    char(':')
    second()
    if (fraction in 1..9) {
        char('.')
        secondFraction(fraction)
    }
}
