package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atTime
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.core.vendors.h2Mode
import kotlin.time.Instant

private fun formatDate(localDate: LocalDate): String = LocalDate.Formats.ISO.format(localDate)

private fun oracleDateLiteral(localDate: LocalDate): String {
    val formatted = formatDate(localDate)
    return "TO_DATE('$formatted', 'YYYY-MM-DD')"
}

/**
 * Base column type for storing date values without time components.
 */
abstract class LocalDateColumnType<T> : ColumnType<T>(), IDateColumnType {
    abstract fun toLocalDate(value: T): LocalDate

    abstract fun fromLocalDate(value: LocalDate): T

    override val hasTimePart: Boolean = false

    override fun sqlType(): String = currentDialect.dataTypeProvider.dateType()

    override fun nonNullValueToString(value: T & Any): String {
        val localDate = toLocalDate(value)
        return if (currentDialect is OracleDialect) {
            oracleDateLiteral(localDate)
        } else {
            "'${formatDate(localDate)}'"
        }
    }

    private fun localDateValueFromDB(value: Any): LocalDate = when (value) {
        is LocalDate -> value
        is LocalDateTime -> value.date
        is Instant -> value.toLocalDateTime(TimeZone.currentSystemDefault()).date
        is Int -> longToLocalDate(value.toLong())
        is Long -> longToLocalDate(value)
        is String -> LocalDate.parse(value.trim().substringBefore(' ').substringBefore('T'))
        else -> LocalDate.parse(value.toString().trim().substringBefore(' ').substringBefore('T'))
    }

    override fun valueFromDB(value: Any): T? {
        return fromLocalDate(localDateValueFromDB(value))
    }

    private fun longToLocalDate(epochMillis: Long): LocalDate {
        val instant = Instant.fromEpochMilliseconds(epochMillis)
        return instant.toLocalDateTime(TimeZone.currentSystemDefault()).date
    }

    override fun notNullValueToDB(value: T & Any): Any {
        val localDate = toLocalDate(value)
        return when {
            currentDialect is SQLiteDialect -> formatDate(localDate)
            else -> localDate
        }
    }

    override fun nonNullValueAsDefaultString(value: T & Any): String {
        return when (currentDialect) {
            is PostgreSQLDialect -> "${nonNullValueToString(value)}::date"
            else -> super.nonNullValueAsDefaultString(value)
        }
    }

    override fun readObject(rs: RowApi, index: Int): Any? {
        val dialect = currentDialect
        return if (dialect is OracleDialect || dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
            rs.getObject(index, Instant::class, this)
        } else {
            rs.getObject(index, LocalDate::class, this)
        }
    }
}

private fun LocalDate.atStartOfDayIn(timeZone: TimeZone): Instant {
    return this.atTime(LocalTime(0, 0, 0)).toInstant(timeZone)
}
