@file:Suppress("FunctionName", "TooManyFunctions")

package org.jetbrains.exposed.v1.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.Function
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.core.vendors.h2Mode
import kotlin.jvm.JvmName
import kotlin.time.Duration
import kotlin.time.Instant

private fun nullableIntColumnType(): IColumnType<Int> = IntegerColumnType().apply { nullable = true }
private fun nullableDateColumnType(): IColumnType<LocalDate> = KotlinLocalDateColumnType().apply { nullable = true }
private fun nullableTimeColumnType(): IColumnType<LocalTime> = KotlinLocalTimeColumnType().apply { nullable = true }

internal class DateInternal<R : LocalDate?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        currentDialect.functionProvider.date(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the [LocalDate] component from [expr]. */
@JvmName("LocalDateDateFunction")
fun Date(expr: Expression<LocalDate>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalDate] component from [expr]. */
@JvmName("NullableLocalDateDateFunction")
fun Date(expr: Expression<LocalDate?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

/** Returns an SQL function extracting the [LocalDate] component from [expr]. */
@JvmName("LocalDateTimeDateFunction")
fun Date(expr: Expression<LocalDateTime>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalDate] component from [expr]. */
@JvmName("NullableLocalDateTimeDateFunction")
fun Date(expr: Expression<LocalDateTime?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

/** Returns an SQL function extracting the [LocalDate] component from [expr]. */
@JvmName("InstantDateFunction")
fun Date(expr: Expression<Instant>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalDate] component from [expr]. */
@JvmName("NullableInstantDateFunction")
fun Date(expr: Expression<Instant?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

/** Returns an SQL function extracting the [LocalDate] component from [expr]. */
@JvmName("OffsetDateTimeDateFunction")
fun Date(expr: Expression<OffsetDateTime>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalDate] component from [expr]. */
@JvmName("NullableOffsetDateTimeDateFunction")
fun Date(expr: Expression<OffsetDateTime?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

internal class TimeInternal<R : LocalTime?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer, H2Dialect.H2CompatibilityMode.PostgreSQL ->
                (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.time(expr, queryBuilder)
    }
}

/**
 * Returns an SQL function extracting the [LocalTime] component from [expr].
 *
 * **Warning:** [LocalDate] has no time component; this fails on PostgreSQL and SQLite.
 */
@Deprecated("Extracting time from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateTimeFunction")
fun Time(expr: Expression<LocalDate>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE.clone())

/**
 * Returns an SQL function extracting the nullable [LocalTime] component from [expr].
 *
 * **Warning:** [LocalDate] has no time component; this fails on PostgreSQL and SQLite.
 */
@Deprecated("Extracting time from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateTimeFunction")
fun Time(expr: Expression<LocalDate?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

/** Returns an SQL function extracting the [LocalTime] component from [expr]. */
@JvmName("LocalDateTimeTimeFunction")
fun Time(expr: Expression<LocalDateTime>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalTime] component from [expr]. */
@JvmName("NullableLocalDateTimeTimeFunction")
fun Time(expr: Expression<LocalDateTime?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

/** Returns an SQL function extracting the [LocalTime] component from [expr]. */
@JvmName("InstantTimeFunction")
fun Time(expr: Expression<Instant>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalTime] component from [expr]. */
@JvmName("NullableInstantTimeFunction")
fun Time(expr: Expression<Instant?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

/** Returns an SQL function extracting the [LocalTime] component from [expr]. */
@JvmName("OffsetDateTimeTimeFunction")
fun Time(expr: Expression<OffsetDateTime>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE.clone())

/** Returns an SQL function extracting the nullable [LocalTime] component from [expr]. */
@JvmName("NullableOffsetDateTimeTimeFunction")
fun Time(expr: Expression<OffsetDateTime?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

/** Base SQL function representing the current database timestamp (`CURRENT_TIMESTAMP`). */
sealed class CurrentTimestampBase<T>(columnType: IColumnType<T & Any>) : Function<T>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        +when {
            (currentDialect as? MysqlDialect)?.isFractionDateTimeSupported() == true -> "CURRENT_TIMESTAMP(6)"
            else -> "CURRENT_TIMESTAMP"
        }
    }
}

/** SQL expression representing the current date and time without time zone (`LOCALTIMESTAMP` on PostgreSQL, `SYSDATETIME()` on SQL Server). */
object CurrentDateTime : CurrentTimestampBase<LocalDateTime>(KotlinLocalDateTimeColumnType.INSTANCE.clone()) {
    override val columnType: IColumnType<LocalDateTime>
        get() = KotlinLocalDateTimeColumnType.INSTANCE.clone()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        +when {
            currentDialect is PostgreSQLDialect -> "LOCALTIMESTAMP"
            currentDialect is SQLServerDialect -> "SYSDATETIME()"
            (currentDialect as? MysqlDialect)?.isFractionDateTimeSupported() == true -> "CURRENT_TIMESTAMP(6)"
            else -> "CURRENT_TIMESTAMP"
        }
    }
}

/** SQL expression representing the current instant (`CURRENT_TIMESTAMP`). */
object CurrentTimestamp : CurrentTimestampBase<Instant>(KotlinInstantColumnType.INSTANCE.clone()) {
    override val columnType: IColumnType<Instant>
        get() = KotlinInstantColumnType.INSTANCE.clone()
}

/** SQL expression representing the current timestamp with UTC offset (`CURRENT_TIMESTAMP`, or `SYSDATETIMEOFFSET()` on SQL Server). */
object CurrentTimestampWithTimeZone : CurrentTimestampBase<OffsetDateTime>(KotlinOffsetDateTimeColumnType.INSTANCE.clone()) {
    override val columnType: IColumnType<OffsetDateTime>
        get() = KotlinOffsetDateTimeColumnType.INSTANCE.clone()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        if (currentDialect is SQLServerDialect) {
            queryBuilder.append("SYSDATETIMEOFFSET()")
        } else {
            super.toQueryBuilder(queryBuilder)
        }
    }
}

/** SQL expression representing the current database date (`CURRENT_DATE`, or `CAST(GETDATE() AS DATE)` on SQL Server). */
object CurrentDate : Function<LocalDate>(KotlinLocalDateColumnType.INSTANCE.clone()) {
    override val columnType: IColumnType<LocalDate>
        get() = KotlinLocalDateColumnType.INSTANCE.clone()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        +when (currentDialect) {
            is MariaDBDialect -> "curdate()"
            is MysqlDialect -> "CURRENT_DATE"
            is SQLServerDialect -> "CAST(GETDATE() AS DATE)"
            else -> "CURRENT_DATE"
        }
    }
}

internal class YearInternal<R : Int?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer -> (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.year(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the year field from [expr]. */
@JvmName("LocalDateYearFunction")
fun Year(expr: Expression<LocalDate>): Function<Int> = YearInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateYearFunction")
fun Year(expr: Expression<LocalDate?>): Function<Int?> = YearInternal(expr, nullableIntColumnType())

@JvmName("LocalDateTimeYearFunction")
fun Year(expr: Expression<LocalDateTime>): Function<Int> = YearInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateTimeYearFunction")
fun Year(expr: Expression<LocalDateTime?>): Function<Int?> = YearInternal(expr, nullableIntColumnType())

@JvmName("InstantYearFunction")
fun Year(expr: Expression<Instant>): Function<Int> = YearInternal(expr, IntegerColumnType())

@JvmName("NullableInstantYearFunction")
fun Year(expr: Expression<Instant?>): Function<Int?> = YearInternal(expr, nullableIntColumnType())

@JvmName("OffsetDateTimeYearFunction")
fun Year(expr: Expression<OffsetDateTime>): Function<Int> = YearInternal(expr, IntegerColumnType())

@JvmName("NullableOffsetDateTimeYearFunction")
fun Year(expr: Expression<OffsetDateTime?>): Function<Int?> = YearInternal(expr, nullableIntColumnType())

internal class MonthInternal<R : Int?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer -> (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.month(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the month field (1–12) from [expr]. */
@JvmName("LocalDateMonthFunction")
fun Month(expr: Expression<LocalDate>): Function<Int> = MonthInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateMonthFunction")
fun Month(expr: Expression<LocalDate?>): Function<Int?> = MonthInternal(expr, nullableIntColumnType())

@JvmName("LocalDateTimeMonthFunction")
fun Month(expr: Expression<LocalDateTime>): Function<Int> = MonthInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateTimeMonthFunction")
fun Month(expr: Expression<LocalDateTime?>): Function<Int?> = MonthInternal(expr, nullableIntColumnType())

@JvmName("InstantMonthFunction")
fun Month(expr: Expression<Instant>): Function<Int> = MonthInternal(expr, IntegerColumnType())

@JvmName("NullableInstantMonthFunction")
fun Month(expr: Expression<Instant?>): Function<Int?> = MonthInternal(expr, nullableIntColumnType())

@JvmName("OffsetDateTimeMonthFunction")
fun Month(expr: Expression<OffsetDateTime>): Function<Int> = MonthInternal(expr, IntegerColumnType())

@JvmName("NullableOffsetDateTimeMonthFunction")
fun Month(expr: Expression<OffsetDateTime?>): Function<Int?> = MonthInternal(expr, nullableIntColumnType())

internal class DayInternal<R : Int?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer -> (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.day(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the day-of-month field (1–31) from [expr]. */
@JvmName("LocalDateDayFunction")
fun Day(expr: Expression<LocalDate>): Function<Int> = DayInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateDayFunction")
fun Day(expr: Expression<LocalDate?>): Function<Int?> = DayInternal(expr, nullableIntColumnType())

@JvmName("LocalDateTimeDayFunction")
fun Day(expr: Expression<LocalDateTime>): Function<Int> = DayInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateTimeDayFunction")
fun Day(expr: Expression<LocalDateTime?>): Function<Int?> = DayInternal(expr, nullableIntColumnType())

@JvmName("InstantDayFunction")
fun Day(expr: Expression<Instant>): Function<Int> = DayInternal(expr, IntegerColumnType())

@JvmName("NullableInstantDayFunction")
fun Day(expr: Expression<Instant?>): Function<Int?> = DayInternal(expr, nullableIntColumnType())

@JvmName("OffsetDateTimeDayFunction")
fun Day(expr: Expression<OffsetDateTime>): Function<Int> = DayInternal(expr, IntegerColumnType())

@JvmName("NullableOffsetDateTimeDayFunction")
fun Day(expr: Expression<OffsetDateTime?>): Function<Int?> = DayInternal(expr, nullableIntColumnType())

internal class HourInternal<R : Int?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer -> (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.hour(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the hour field (0–23) from [expr]. */
@JvmName("LocalTimeHourFunction")
fun Hour(expr: Expression<LocalTime>): Function<Int> = HourInternal(expr, IntegerColumnType())

/** Returns an SQL function extracting the nullable hour field (0–23) from [expr]. */
@JvmName("NullableLocalTimeHourFunction")
fun Hour(expr: Expression<LocalTime?>): Function<Int?> = HourInternal(expr, nullableIntColumnType())

/** **Warning:** [LocalDate] has no time component; extracting hour fails on PostgreSQL and SQLite. */
@Deprecated("Extracting hour from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateHourFunction")
fun Hour(expr: Expression<LocalDate>): Function<Int> = HourInternal(expr, IntegerColumnType())

/** **Warning:** [LocalDate] has no time component; extracting hour fails on PostgreSQL and SQLite. */
@Deprecated("Extracting hour from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateHourFunction")
fun Hour(expr: Expression<LocalDate?>): Function<Int?> = HourInternal(expr, nullableIntColumnType())

@JvmName("LocalDateTimeHourFunction")
fun Hour(expr: Expression<LocalDateTime>): Function<Int> = HourInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateTimeHourFunction")
fun Hour(expr: Expression<LocalDateTime?>): Function<Int?> = HourInternal(expr, nullableIntColumnType())

@JvmName("InstantHourFunction")
fun Hour(expr: Expression<Instant>): Function<Int> = HourInternal(expr, IntegerColumnType())

@JvmName("NullableInstantHourFunction")
fun Hour(expr: Expression<Instant?>): Function<Int?> = HourInternal(expr, nullableIntColumnType())

@JvmName("OffsetDateTimeHourFunction")
fun Hour(expr: Expression<OffsetDateTime>): Function<Int> = HourInternal(expr, IntegerColumnType())

@JvmName("NullableOffsetDateTimeHourFunction")
fun Hour(expr: Expression<OffsetDateTime?>): Function<Int?> = HourInternal(expr, nullableIntColumnType())

internal class MinuteInternal<R : Int?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer -> (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.minute(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the minute field (0–59) from [expr]. */
@JvmName("LocalTimeMinuteFunction")
fun Minute(expr: Expression<LocalTime>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

/** Returns an SQL function extracting the nullable minute field (0–59) from [expr]. */
@JvmName("NullableLocalTimeMinuteFunction")
fun Minute(expr: Expression<LocalTime?>): Function<Int?> = MinuteInternal(expr, nullableIntColumnType())

/** **Warning:** [LocalDate] has no time component; extracting minute fails on PostgreSQL and SQLite. */
@Deprecated("Extracting minute from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateMinuteFunction")
fun Minute(expr: Expression<LocalDate>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

/** **Warning:** [LocalDate] has no time component; extracting minute fails on PostgreSQL and SQLite. */
@Deprecated("Extracting minute from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateMinuteFunction")
fun Minute(expr: Expression<LocalDate?>): Function<Int?> = MinuteInternal(expr, nullableIntColumnType())

@JvmName("LocalDateTimeMinuteFunction")
fun Minute(expr: Expression<LocalDateTime>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateTimeMinuteFunction")
fun Minute(expr: Expression<LocalDateTime?>): Function<Int?> = MinuteInternal(expr, nullableIntColumnType())

@JvmName("InstantMinuteFunction")
fun Minute(expr: Expression<Instant>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

@JvmName("NullableInstantMinuteFunction")
fun Minute(expr: Expression<Instant?>): Function<Int?> = MinuteInternal(expr, nullableIntColumnType())

@JvmName("OffsetDateTimeMinuteFunction")
fun Minute(expr: Expression<OffsetDateTime>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

@JvmName("NullableOffsetDateTimeMinuteFunction")
fun Minute(expr: Expression<OffsetDateTime?>): Function<Int?> = MinuteInternal(expr, nullableIntColumnType())

internal class SecondInternal<R : Int?>(
    val expr: Expression<*>,
    columnType: IColumnType<R & Any>
) : Function<R>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        val dialect = currentDialect
        val functionProvider = when (dialect.h2Mode) {
            H2Dialect.H2CompatibilityMode.SQLServer -> (dialect as H2Dialect).originalFunctionProvider
            else -> dialect.functionProvider
        }
        functionProvider.second(expr, queryBuilder)
    }
}

/** Returns an SQL function extracting the second field (0–59) from [expr]. */
@JvmName("LocalTimeSecondFunction")
fun Second(expr: Expression<LocalTime>): Function<Int> = SecondInternal(expr, IntegerColumnType())

/** Returns an SQL function extracting the nullable second field (0–59) from [expr]. */
@JvmName("NullableLocalTimeSecondFunction")
fun Second(expr: Expression<LocalTime?>): Function<Int?> = SecondInternal(expr, nullableIntColumnType())

/** **Warning:** [LocalDate] has no time component; extracting second fails on PostgreSQL and SQLite. */
@Deprecated("Extracting second from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateSecondFunction")
fun Second(expr: Expression<LocalDate>): Function<Int> = SecondInternal(expr, IntegerColumnType())

/** **Warning:** [LocalDate] has no time component; extracting second fails on PostgreSQL and SQLite. */
@Deprecated("Extracting second from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateSecondFunction")
fun Second(expr: Expression<LocalDate?>): Function<Int?> = SecondInternal(expr, nullableIntColumnType())

@JvmName("LocalDateTimeSecondFunction")
fun Second(expr: Expression<LocalDateTime>): Function<Int> = SecondInternal(expr, IntegerColumnType())

@JvmName("NullableLocalDateTimeSecondFunction")
fun Second(expr: Expression<LocalDateTime?>): Function<Int?> = SecondInternal(expr, nullableIntColumnType())

@JvmName("InstantSecondFunction")
fun Second(expr: Expression<Instant>): Function<Int> = SecondInternal(expr, IntegerColumnType())

@JvmName("NullableInstantSecondFunction")
fun Second(expr: Expression<Instant?>): Function<Int?> = SecondInternal(expr, nullableIntColumnType())

@JvmName("OffsetDateTimeSecondFunction")
fun Second(expr: Expression<OffsetDateTime>): Function<Int> = SecondInternal(expr, IntegerColumnType())

@JvmName("NullableOffsetDateTimeSecondFunction")
fun Second(expr: Expression<OffsetDateTime?>): Function<Int?> = SecondInternal(expr, nullableIntColumnType())

// Extension functions

@JvmName("LocalDateDateExt")
fun Expression<LocalDate>.date(): Function<LocalDate> = Date(this)

@JvmName("NullableLocalDateDateExt")
fun Expression<LocalDate?>.date(): Function<LocalDate?> = Date(this)

@JvmName("LocalDateTimeDateExt")
fun Expression<LocalDateTime>.date(): Function<LocalDate> = Date(this)

@JvmName("NullableLocalDateTimeDateExt")
fun Expression<LocalDateTime?>.date(): Function<LocalDate?> = Date(this)

@JvmName("InstantDateExt")
fun Expression<Instant>.date(): Function<LocalDate> = Date(this)

@JvmName("NullableInstantDateExt")
fun Expression<Instant?>.date(): Function<LocalDate?> = Date(this)

@JvmName("OffsetDateTimeDateExt")
fun Expression<OffsetDateTime>.date(): Function<LocalDate> = Date(this)

@JvmName("NullableOffsetDateTimeDateExt")
fun Expression<OffsetDateTime?>.date(): Function<LocalDate?> = Date(this)

/** **Warning:** [LocalDate] has no time component; extracting time fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting time from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateTimeExt")
fun Expression<LocalDate>.time(): Function<LocalTime> = Time(this)

/** **Warning:** [LocalDate] has no time component; extracting time fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting time from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateTimeExt")
fun Expression<LocalDate?>.time(): Function<LocalTime?> = Time(this)

@JvmName("LocalDateTimeTimeExt")
fun Expression<LocalDateTime>.time(): Function<LocalTime> = Time(this)

@JvmName("NullableLocalDateTimeTimeExt")
fun Expression<LocalDateTime?>.time(): Function<LocalTime?> = Time(this)

@JvmName("InstantTimeExt")
fun Expression<Instant>.time(): Function<LocalTime> = Time(this)

@JvmName("NullableInstantTimeExt")
fun Expression<Instant?>.time(): Function<LocalTime?> = Time(this)

@JvmName("OffsetDateTimeTimeExt")
fun Expression<OffsetDateTime>.time(): Function<LocalTime> = Time(this)

@JvmName("NullableOffsetDateTimeTimeExt")
fun Expression<OffsetDateTime?>.time(): Function<LocalTime?> = Time(this)

@JvmName("LocalDateYearExt")
fun Expression<LocalDate>.year(): Function<Int> = Year(this)

@JvmName("NullableLocalDateYearExt")
fun Expression<LocalDate?>.year(): Function<Int?> = Year(this)

@JvmName("LocalDateTimeYearExt")
fun Expression<LocalDateTime>.year(): Function<Int> = Year(this)

@JvmName("NullableLocalDateTimeYearExt")
fun Expression<LocalDateTime?>.year(): Function<Int?> = Year(this)

@JvmName("InstantYearExt")
fun Expression<Instant>.year(): Function<Int> = Year(this)

@JvmName("NullableInstantYearExt")
fun Expression<Instant?>.year(): Function<Int?> = Year(this)

@JvmName("OffsetDateTimeYearExt")
fun Expression<OffsetDateTime>.year(): Function<Int> = Year(this)

@JvmName("NullableOffsetDateTimeYearExt")
fun Expression<OffsetDateTime?>.year(): Function<Int?> = Year(this)

@JvmName("LocalDateMonthExt")
fun Expression<LocalDate>.month(): Function<Int> = Month(this)

@JvmName("NullableLocalDateMonthExt")
fun Expression<LocalDate?>.month(): Function<Int?> = Month(this)

@JvmName("LocalDateTimeMonthExt")
fun Expression<LocalDateTime>.month(): Function<Int> = Month(this)

@JvmName("NullableLocalDateTimeMonthExt")
fun Expression<LocalDateTime?>.month(): Function<Int?> = Month(this)

@JvmName("InstantMonthExt")
fun Expression<Instant>.month(): Function<Int> = Month(this)

@JvmName("NullableInstantMonthExt")
fun Expression<Instant?>.month(): Function<Int?> = Month(this)

@JvmName("OffsetDateTimeMonthExt")
fun Expression<OffsetDateTime>.month(): Function<Int> = Month(this)

@JvmName("NullableOffsetDateTimeMonthExt")
fun Expression<OffsetDateTime?>.month(): Function<Int?> = Month(this)

@JvmName("LocalDateDayExt")
fun Expression<LocalDate>.day(): Function<Int> = Day(this)

@JvmName("NullableLocalDateDayExt")
fun Expression<LocalDate?>.day(): Function<Int?> = Day(this)

@JvmName("LocalDateTimeDayExt")
fun Expression<LocalDateTime>.day(): Function<Int> = Day(this)

@JvmName("NullableLocalDateTimeDayExt")
fun Expression<LocalDateTime?>.day(): Function<Int?> = Day(this)

@JvmName("InstantDayExt")
fun Expression<Instant>.day(): Function<Int> = Day(this)

@JvmName("NullableInstantDayExt")
fun Expression<Instant?>.day(): Function<Int?> = Day(this)

@JvmName("OffsetDateTimeDayExt")
fun Expression<OffsetDateTime>.day(): Function<Int> = Day(this)

@JvmName("NullableOffsetDateTimeDayExt")
fun Expression<OffsetDateTime?>.day(): Function<Int?> = Day(this)

@JvmName("LocalTimeHourExt")
fun Expression<LocalTime>.hour(): Function<Int> = Hour(this)

@JvmName("NullableLocalTimeHourExt")
fun Expression<LocalTime?>.hour(): Function<Int?> = Hour(this)

/** **Warning:** [LocalDate] has no time component; extracting hour fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting hour from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateHourExt")
fun Expression<LocalDate>.hour(): Function<Int> = Hour(this)

/** **Warning:** [LocalDate] has no time component; extracting hour fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting hour from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateHourExt")
fun Expression<LocalDate?>.hour(): Function<Int?> = Hour(this)

@JvmName("LocalDateTimeHourExt")
fun Expression<LocalDateTime>.hour(): Function<Int> = Hour(this)

@JvmName("NullableLocalDateTimeHourExt")
fun Expression<LocalDateTime?>.hour(): Function<Int?> = Hour(this)

@JvmName("InstantHourExt")
fun Expression<Instant>.hour(): Function<Int> = Hour(this)

@JvmName("NullableInstantHourExt")
fun Expression<Instant?>.hour(): Function<Int?> = Hour(this)

@JvmName("OffsetDateTimeHourExt")
fun Expression<OffsetDateTime>.hour(): Function<Int> = Hour(this)

@JvmName("NullableOffsetDateTimeHourExt")
fun Expression<OffsetDateTime?>.hour(): Function<Int?> = Hour(this)

@JvmName("LocalTimeMinuteExt")
fun Expression<LocalTime>.minute(): Function<Int> = Minute(this)

@JvmName("NullableLocalTimeMinuteExt")
fun Expression<LocalTime?>.minute(): Function<Int?> = Minute(this)

/** **Warning:** [LocalDate] has no time component; extracting minute fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting minute from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateMinuteExt")
fun Expression<LocalDate>.minute(): Function<Int> = Minute(this)

/** **Warning:** [LocalDate] has no time component; extracting minute fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting minute from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateMinuteExt")
fun Expression<LocalDate?>.minute(): Function<Int?> = Minute(this)

@JvmName("LocalDateTimeMinuteExt")
fun Expression<LocalDateTime>.minute(): Function<Int> = Minute(this)

@JvmName("NullableLocalDateTimeMinuteExt")
fun Expression<LocalDateTime?>.minute(): Function<Int?> = Minute(this)

@JvmName("InstantMinuteExt")
fun Expression<Instant>.minute(): Function<Int> = Minute(this)

@JvmName("NullableInstantMinuteExt")
fun Expression<Instant?>.minute(): Function<Int?> = Minute(this)

@JvmName("OffsetDateTimeMinuteExt")
fun Expression<OffsetDateTime>.minute(): Function<Int> = Minute(this)

@JvmName("NullableOffsetDateTimeMinuteExt")
fun Expression<OffsetDateTime?>.minute(): Function<Int?> = Minute(this)

@JvmName("LocalTimeSecondExt")
fun Expression<LocalTime>.second(): Function<Int> = Second(this)

@JvmName("NullableLocalTimeSecondExt")
fun Expression<LocalTime?>.second(): Function<Int?> = Second(this)

/** **Warning:** [LocalDate] has no time component; extracting second fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting second from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("LocalDateSecondExt")
fun Expression<LocalDate>.second(): Function<Int> = Second(this)

/** **Warning:** [LocalDate] has no time component; extracting second fails on PostgreSQL and SQLite. */
@Suppress("DEPRECATION")
@Deprecated("Extracting second from date-only LocalDate fails on PostgreSQL and SQLite; use LocalDateTime, Instant, OffsetDateTime, or LocalTime.")
@JvmName("NullableLocalDateSecondExt")
fun Expression<LocalDate?>.second(): Function<Int?> = Second(this)

@JvmName("LocalDateTimeSecondExt")
fun Expression<LocalDateTime>.second(): Function<Int> = Second(this)

@JvmName("NullableLocalDateTimeSecondExt")
fun Expression<LocalDateTime?>.second(): Function<Int?> = Second(this)

@JvmName("InstantSecondExt")
fun Expression<Instant>.second(): Function<Int> = Second(this)

@JvmName("NullableInstantSecondExt")
fun Expression<Instant?>.second(): Function<Int?> = Second(this)

@JvmName("OffsetDateTimeSecondExt")
fun Expression<OffsetDateTime>.second(): Function<Int> = Second(this)

@JvmName("NullableOffsetDateTimeSecondExt")
fun Expression<OffsetDateTime?>.second(): Function<Int?> = Second(this)

// Query Parameters & Literals

/** Returns a bound SQL query parameter for a [LocalDate] [value]. */
fun dateParam(value: LocalDate): Expression<LocalDate> = QueryParameter(value, KotlinLocalDateColumnType.INSTANCE.clone())

/** Returns a bound SQL query parameter for a [LocalTime] [value]. */
fun timeParam(value: LocalTime): Expression<LocalTime> = QueryParameter(value, KotlinLocalTimeColumnType.INSTANCE.clone())

/** Returns a bound SQL query parameter for a [LocalDateTime] [value]. */
fun dateTimeParam(value: LocalDateTime): Expression<LocalDateTime> =
    QueryParameter(value, KotlinLocalDateTimeColumnType.INSTANCE.clone())

/** Returns a bound SQL query parameter for an [Instant] [value]. */
fun timestampParam(value: Instant): Expression<Instant> = QueryParameter(value, KotlinInstantColumnType.INSTANCE.clone())

/** Returns a bound SQL query parameter for an [OffsetDateTime] [value]. */
fun timestampWithTimeZoneParam(value: OffsetDateTime): Expression<OffsetDateTime> =
    QueryParameter(value, KotlinOffsetDateTimeColumnType.INSTANCE.clone())

/** Returns a bound SQL query parameter for a [Duration] [value]. */
fun durationParam(value: Duration): Expression<Duration> = QueryParameter(value, KotlinDurationColumnType.INSTANCE.clone())

/** Returns an SQL literal expression for a [LocalDate] [value]. */
fun dateLiteral(value: LocalDate): LiteralOp<LocalDate> = LiteralOp(KotlinLocalDateColumnType.INSTANCE.clone(), value)

/** Returns an SQL literal expression for a [LocalTime] [value]. */
fun timeLiteral(value: LocalTime): LiteralOp<LocalTime> = LiteralOp(KotlinLocalTimeColumnType.INSTANCE.clone(), value)

/** Returns an SQL literal expression for a [LocalDateTime] [value]. */
fun dateTimeLiteral(value: LocalDateTime): LiteralOp<LocalDateTime> =
    LiteralOp(KotlinLocalDateTimeColumnType.INSTANCE.clone(), value)

/** Returns an SQL literal expression for an [Instant] [value]. */
fun timestampLiteral(value: Instant): LiteralOp<Instant> = LiteralOp(KotlinInstantColumnType.INSTANCE.clone(), value)

/** Returns an SQL literal expression for an [OffsetDateTime] [value]. */
fun timestampWithTimeZoneLiteral(value: OffsetDateTime): LiteralOp<OffsetDateTime> =
    LiteralOp(KotlinOffsetDateTimeColumnType.INSTANCE.clone(), value)

/** Returns an SQL literal expression for a [Duration] [value]. */
fun durationLiteral(value: Duration): LiteralOp<Duration> = LiteralOp(KotlinDurationColumnType.INSTANCE.clone(), value)

/**
 * Calls a custom SQL function returning a nullable [LocalDate].
 *
 * **Security warning:** [functionName] is validated by [CustomFunction] and interpolated directly into SQL without
 * parameter binding. Never pass untrusted user input as [functionName].
 */
fun CustomDateFunction(functionName: String, vararg params: Expression<*>): CustomFunction<LocalDate?> =
    CustomFunction(functionName, KotlinLocalDateColumnType().apply { nullable = true }, *params)

/**
 * Calls a custom SQL function returning a nullable [LocalTime].
 *
 * **Security warning:** [functionName] is validated by [CustomFunction] and interpolated directly into SQL without
 * parameter binding. Never pass untrusted user input as [functionName].
 */
fun CustomTimeFunction(functionName: String, vararg params: Expression<*>): CustomFunction<LocalTime?> =
    CustomFunction(functionName, KotlinLocalTimeColumnType().apply { nullable = true }, *params)

/**
 * Calls a custom SQL function returning a nullable [LocalDateTime].
 *
 * **Security warning:** [functionName] is validated by [CustomFunction] and interpolated directly into SQL without
 * parameter binding. Never pass untrusted user input as [functionName].
 */
fun CustomDateTimeFunction(functionName: String, vararg params: Expression<*>): CustomFunction<LocalDateTime?> =
    CustomFunction(functionName, KotlinLocalDateTimeColumnType().apply { nullable = true }, *params)

/**
 * Calls a custom SQL function returning a nullable [Instant].
 *
 * **Security warning:** [functionName] is validated by [CustomFunction] and interpolated directly into SQL without
 * parameter binding. Never pass untrusted user input as [functionName].
 */
fun CustomTimeStampFunction(functionName: String, vararg params: Expression<*>): CustomFunction<Instant?> =
    CustomFunction(functionName, KotlinInstantColumnType().apply { nullable = true }, *params)

/**
 * Calls a custom SQL function returning a nullable [OffsetDateTime].
 *
 * **Security warning:** [functionName] is validated by [CustomFunction] and interpolated directly into SQL without
 * parameter binding. Never pass untrusted user input as [functionName].
 */
fun CustomTimestampWithTimeZoneFunction(
    functionName: String,
    vararg params: Expression<*>
): CustomFunction<OffsetDateTime?> =
    CustomFunction(functionName, KotlinOffsetDateTimeColumnType().apply { nullable = true }, *params)

/**
 * Calls a custom SQL function returning a nullable [Duration].
 *
 * **Security warning:** [functionName] is validated by [CustomFunction] and interpolated directly into SQL without
 * parameter binding. Never pass untrusted user input as [functionName].
 */
fun CustomDurationFunction(functionName: String, vararg params: Expression<*>): CustomFunction<Duration?> =
    CustomFunction(functionName, KotlinDurationColumnType().apply { nullable = true }, *params)
