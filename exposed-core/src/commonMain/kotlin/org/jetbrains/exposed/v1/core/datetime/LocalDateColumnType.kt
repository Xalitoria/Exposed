package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.IDateColumnType
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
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
        is OffsetDateTime -> value.date
        is Instant -> value.toLocalDateTime(TimeZone.UTC).date
        is Long -> longToLocalDate(value)
        // Keep Double before Int: Kotlin/JS compiles both to `typeof === 'number'`.
        is Double -> longToLocalDate(doubleToExactLong(value, "LocalDate"))
        is Int -> longToLocalDate(value.toLong())
        is String -> LocalDate.parse(value.trim().substringBefore(' ').substringBefore('T').substringBefore('t'))
        else -> LocalDate.parse(value.toString().trim().substringBefore(' ').substringBefore('T').substringBefore('t'))
    }

    override fun valueFromDB(value: Any): T? {
        return fromLocalDate(localDateValueFromDB(value))
    }

    private fun longToLocalDate(epochMillis: Long): LocalDate {
        val instant = Instant.fromEpochMilliseconds(epochMillis)
        return instant.toLocalDateTime(TimeZone.UTC).date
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

    override fun readObject(rs: RowApi, index: Int): Any? = rs.getObject(index)
}
