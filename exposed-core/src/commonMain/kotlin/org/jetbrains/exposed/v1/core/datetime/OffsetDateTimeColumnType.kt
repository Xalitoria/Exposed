package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.UtcOffset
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

private fun formatOffset(offset: UtcOffset, useZ: Boolean = true): String {
    if (useZ && offset == UtcOffset.ZERO) return "Z"
    val totalSeconds = offset.totalSeconds
    val sign = if (totalSeconds < 0) "-" else "+"
    val absSec = if (totalSeconds < 0) -totalSeconds else totalSeconds
    val hours = absSec / 3600
    val minutes = (absSec % 3600) / 60
    return "$sign${pad2(hours)}:${pad2(minutes)}"
}

private fun formatSqliteOffsetDateTime(dt: OffsetDateTime): String {
    val d = "${pad4(dt.year)}-${pad2(dt.monthNumber)}-${pad2(dt.dayOfMonth)}"
    val t = "${pad2(dt.hour)}:${pad2(dt.minute)}:${pad2(dt.second)}"
    val millis = dt.nanosecond / 1_000_000
    val frac = if (millis != 0) ".${millis.toString().padStart(3, '0')}" else ""
    return "$d $t$frac${formatOffset(dt.offset, useZ = true)}"
}

private fun formatMysqlOffsetDateTime(dt: OffsetDateTime): String {
    val d = "${pad4(dt.year)}-${pad2(dt.monthNumber)}-${pad2(dt.dayOfMonth)}"
    val t = "${pad2(dt.hour)}:${pad2(dt.minute)}:${pad2(dt.second)}"
    val micros = (dt.nanosecond / 1_000).toString().padStart(6, '0')
    return "$d $t.$micros${formatOffset(dt.offset, useZ = false)}"
}

private fun formatOracleOffsetDateTime(dt: OffsetDateTime): String {
    val d = "${pad4(dt.year)}-${pad2(dt.monthNumber)}-${pad2(dt.dayOfMonth)}"
    val t = "${pad2(dt.hour)}:${pad2(dt.minute)}:${pad2(dt.second)}"
    val micros = (dt.nanosecond / 1_000).toString().padStart(6, '0')
    return "$d $t.$micros ${formatOffset(dt.offset, useZ = false)}"
}

private fun formatPostgresDefaultOffsetDateTime(dt: OffsetDateTime): String {
    val d = "${pad4(dt.year)}-${pad2(dt.monthNumber)}-${pad2(dt.dayOfMonth)}"
    val t = formatLocalTimeIso(dt.time)
    return "$d $t"
}

private fun formatMysqlDefaultOffsetDateTime(dt: OffsetDateTime): String {
    val utc = dt.withOffsetSameInstant(UtcOffset.ZERO)
    val d = "${pad4(utc.year)}-${pad2(utc.monthNumber)}-${pad2(utc.dayOfMonth)}"
    val t = "${pad2(utc.hour)}:${pad2(utc.minute)}:${pad2(utc.second)}"
    val micros = (utc.nanosecond / 1_000).toString().padStart(6, '0')
    return "$d $t.$micros"
}

private fun oracleDateTimeWithTimezoneLiteral(dateTime: OffsetDateTime): String {
    return "TO_TIMESTAMP_TZ('${formatOracleOffsetDateTime(dateTime)}', 'YYYY-MM-DD HH24:MI:SS.FF6 TZH:TZM')"
}

/**
 * Base column type for storing date and time values with timezone offset information.
 */
abstract class OffsetDateTimeColumnType<T> : ColumnType<T>(), IDateColumnType {
    abstract fun toOffsetDateTime(value: T): OffsetDateTime

    abstract fun fromOffsetDateTime(datetime: OffsetDateTime): T

    override val hasTimePart: Boolean = true

    override fun sqlType(): String = currentDialect.dataTypeProvider.timestampWithTimeZoneType()

    override fun nonNullValueToString(value: T & Any): String {
        val datetime = toOffsetDateTime(value)
        return when (currentDialect) {
            is SQLiteDialect -> "'${formatSqliteOffsetDateTime(datetime)}'"
            is MysqlDialect -> "'${formatMysqlOffsetDateTime(datetime)}'"
            is OracleDialect -> oracleDateTimeWithTimezoneLiteral(datetime)
            else -> "'${datetime.toIsoString()}'"
        }
    }

    private fun offsetDatetimeValueFromDB(value: Any): OffsetDateTime = when (value) {
        is OffsetDateTime -> value
        is Instant -> OffsetDateTime.ofInstant(value, UtcOffset.ZERO)
        is String -> OffsetDateTime.parse(value)
        else -> error("Unexpected value: $value of ${value::class.simpleName}")
    }

    override fun valueFromDB(value: Any): T? = fromOffsetDateTime(offsetDatetimeValueFromDB(value))

    override fun readObject(rs: RowApi, index: Int): Any? = when (currentDialect) {
        is SQLiteDialect -> super.readObject(rs, index)
        else -> rs.getObject(index, OffsetDateTime::class, this)
    }

    override fun notNullValueToDB(value: T & Any): Any {
        val offsetDateTime = toOffsetDateTime(value)
        return when (currentDialect) {
            is SQLiteDialect -> formatSqliteOffsetDateTime(offsetDateTime)
            is MysqlDialect -> formatMysqlOffsetDateTime(offsetDateTime)
            else -> offsetDateTime
        }
    }

    override fun nonNullValueAsDefaultString(value: T & Any): String {
        val offsetDateTime = toOffsetDateTime(value)
        return when (val dialect = currentDialect) {
            is PostgreSQLDialect -> "'${formatPostgresDefaultOffsetDateTime(offsetDateTime)}+00'::timestamp with time zone"
            is H2Dialect if dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle ->
                "'${formatPostgresDefaultOffsetDateTime(offsetDateTime)}'"
            is MysqlDialect -> "'${formatMysqlDefaultOffsetDateTime(offsetDateTime)}'"
            is OracleDialect -> oracleDateTimeWithTimezoneLiteral(offsetDateTime)
            else -> super.nonNullValueAsDefaultString(value)
        }
    }
}
