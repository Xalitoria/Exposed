package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.*
import kotlinx.datetime.format.DateTimeFormat
import kotlinx.datetime.format.char
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.*
import kotlin.time.Instant

private val ORACLE_TIME_FORMAT: DateTimeFormat<LocalDateTime> by lazy {
    LocalDateTime.Format {
        chars("1970-01-01 ")
        hour()
        char(':')
        minute()
        char(':')
        second()
        char('.')
        secondFraction(6)
    }
}

private val MYSQL_TIME_FORMAT: DateTimeFormat<LocalTime> by lazy {
    LocalTime.Format {
        hour()
        char(':')
        minute()
        char(':')
        second()
    }
}

@Suppress("MagicNumber")
private fun formatOracleTime(time: LocalTime): String {
    return ORACLE_TIME_FORMAT.format(LocalDateTime(LocalDate(1970, 1, 1), time))
}

private fun formatDefaultTime(time: LocalTime): String {
    return LocalTime.Formats.ISO.format(time)
}

private fun formatMySqlTime(time: LocalTime): String {
    return MYSQL_TIME_FORMAT.format(time)
}

/**
 * Base column type for storing time-of-day values without date components.
 */
abstract class LocalTimeColumnType<T> : ColumnType<T>(), IDateColumnType {
    abstract fun toLocalTime(value: T): LocalTime

    abstract fun fromLocalTime(value: LocalTime): T

    override val hasTimePart: Boolean = true

    override fun sqlType(): String = currentDialect.dataTypeProvider.timeType()

    override fun nonNullValueToString(value: T & Any): String {
        val localTime = toLocalTime(value)
        val dialect = currentDialect
        if (dialect is OracleDialect || dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
            return "TIMESTAMP '${formatOracleTime(localTime)}'"
        }
        return "'${formatDefaultTime(localTime)}'"
    }

    private fun localTimeValueFromDB(value: Any): LocalTime = when (value) {
        is LocalTime -> value
        is LocalDateTime -> value.time
        is OffsetDateTime -> value.time
        is Instant -> value.toLocalDateTime(TimeZone.UTC).time
        is Long -> longToLocalTime(value)
        // Keep Double before Int: Kotlin/JS compiles both to `typeof === 'number'`.
        is Double -> longToLocalTime(doubleToExactLong(value, "LocalTime"))
        is Int -> longToLocalTime(value.toLong())
        is String -> parseLocalTimeFlexible(value)
        else -> parseLocalTimeFlexible(value.toString())
    }

    private fun parseLocalTimeFlexible(raw: String): LocalTime {
        val trimmed = raw.trim()
        val sepIdx = findDateTimeSeparator(trimmed)
        val timeSection = if (sepIdx >= 0) trimmed.substring(sepIdx + 1).trimStart() else trimmed
        val offsetIdx = when {
            timeSection.endsWith('Z', ignoreCase = true) -> timeSection.length - 1
            else -> timeSection.indexOfAny(charArrayOf('+', '-'))
        }
        val clean = if (offsetIdx >= 0) timeSection.substring(0, offsetIdx).trimEnd() else timeSection
        return LocalTime.parse(clean, LocalTime.Formats.ISO)
    }

    private fun longToLocalTime(millis: Long): LocalTime =
        Instant.fromEpochMilliseconds(millis)
            .toLocalDateTime(TimeZone.UTC).time

    override fun valueFromDB(value: Any): T? {
        return fromLocalTime(localTimeValueFromDB(value))
    }

    override fun notNullValueToDB(value: T & Any): Any {
        val localTimeValue = toLocalTime(value)
        return when {
            currentDialect is SQLiteDialect -> formatDefaultTime(localTimeValue)
            currentDialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle ->
                LocalDateTime(LocalDate(1970, 1, 1), localTimeValue).toInstant(TimeZone.UTC)
            else -> localTimeValue
        }
    }

    override fun nonNullValueAsDefaultString(value: T & Any): String {
        val localTime = toLocalTime(value)
        return when (currentDialect) {
            is PostgreSQLDialect -> "${nonNullValueToString(value)}::time without time zone"
            is MysqlDialect -> "'${formatMySqlTime(localTime)}'"
            else -> super.nonNullValueAsDefaultString(value)
        }
    }

    override fun readObject(rs: RowApi, index: Int): Any? = rs.getObject(index)
}
