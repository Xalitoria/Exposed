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

@JvmName("LocalDateDateFunction")
fun Date(expr: Expression<LocalDate>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE)

@JvmName("NullableLocalDateDateFunction")
fun Date(expr: Expression<LocalDate?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

@JvmName("LocalDateTimeDateFunction")
fun Date(expr: Expression<LocalDateTime>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE)

@JvmName("NullableLocalDateTimeDateFunction")
fun Date(expr: Expression<LocalDateTime?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

@JvmName("InstantDateFunction")
fun Date(expr: Expression<Instant>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE)

@JvmName("NullableInstantDateFunction")
fun Date(expr: Expression<Instant?>): Function<LocalDate?> = DateInternal(expr, nullableDateColumnType())

@JvmName("OffsetDateTimeDateFunction")
fun Date(expr: Expression<OffsetDateTime>): Function<LocalDate> = DateInternal(expr, KotlinLocalDateColumnType.INSTANCE)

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

@JvmName("LocalDateTimeFunction")
fun Time(expr: Expression<LocalDate>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE)

@JvmName("NullableLocalDateTimeFunction")
fun Time(expr: Expression<LocalDate?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

@JvmName("LocalDateTimeTimeFunction")
fun Time(expr: Expression<LocalDateTime>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE)

@JvmName("NullableLocalDateTimeTimeFunction")
fun Time(expr: Expression<LocalDateTime?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

@JvmName("InstantTimeFunction")
fun Time(expr: Expression<Instant>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE)

@JvmName("NullableInstantTimeFunction")
fun Time(expr: Expression<Instant?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

@JvmName("OffsetDateTimeTimeFunction")
fun Time(expr: Expression<OffsetDateTime>): Function<LocalTime> = TimeInternal(expr, KotlinLocalTimeColumnType.INSTANCE)

@JvmName("NullableOffsetDateTimeTimeFunction")
fun Time(expr: Expression<OffsetDateTime?>): Function<LocalTime?> = TimeInternal(expr, nullableTimeColumnType())

sealed class CurrentTimestampBase<T>(columnType: IColumnType<T & Any>) : Function<T>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        +when {
            (currentDialect as? MysqlDialect)?.isFractionDateTimeSupported() == true -> "CURRENT_TIMESTAMP(6)"
            else -> "CURRENT_TIMESTAMP"
        }
    }
}

object CurrentDateTime : CurrentTimestampBase<LocalDateTime>(KotlinLocalDateTimeColumnType.INSTANCE) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        +when {
            currentDialect is PostgreSQLDialect -> "LOCALTIMESTAMP"
            (currentDialect as? MysqlDialect)?.isFractionDateTimeSupported() == true -> "CURRENT_TIMESTAMP(6)"
            else -> "CURRENT_TIMESTAMP"
        }
    }
}

object CurrentTimestamp : CurrentTimestampBase<Instant>(KotlinInstantColumnType.INSTANCE)
object CurrentTimestampWithTimeZone : CurrentTimestampBase<OffsetDateTime>(KotlinOffsetDateTimeColumnType.INSTANCE)

object CurrentDate : Function<LocalDate>(KotlinLocalDateColumnType.INSTANCE) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) = queryBuilder {
        +when (currentDialect) {
            is MariaDBDialect -> "curdate()"
            is MysqlDialect -> "CURRENT_DATE"
            is SQLServerDialect -> "GETDATE()"
            else -> "CURRENT_DATE"
        }
    }
}

class YearInternal<R : Int?>(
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

@JvmName("LocalTimeHourFunction")
fun Hour(expr: Expression<LocalTime>): Function<Int> = HourInternal(expr, IntegerColumnType())

@JvmName("NullableLocalTimeHourFunction")
fun Hour(expr: Expression<LocalTime?>): Function<Int?> = HourInternal(expr, nullableIntColumnType())

@JvmName("LocalDateHourFunction")
fun Hour(expr: Expression<LocalDate>): Function<Int> = HourInternal(expr, IntegerColumnType())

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

@JvmName("LocalTimeMinuteFunction")
fun Minute(expr: Expression<LocalTime>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

@JvmName("NullableLocalTimeMinuteFunction")
fun Minute(expr: Expression<LocalTime?>): Function<Int?> = MinuteInternal(expr, nullableIntColumnType())

@JvmName("LocalDateMinuteFunction")
fun Minute(expr: Expression<LocalDate>): Function<Int> = MinuteInternal(expr, IntegerColumnType())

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

@JvmName("LocalTimeSecondFunction")
fun Second(expr: Expression<LocalTime>): Function<Int> = SecondInternal(expr, IntegerColumnType())

@JvmName("NullableLocalTimeSecondFunction")
fun Second(expr: Expression<LocalTime?>): Function<Int?> = SecondInternal(expr, nullableIntColumnType())

@JvmName("LocalDateSecondFunction")
fun Second(expr: Expression<LocalDate>): Function<Int> = SecondInternal(expr, IntegerColumnType())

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

@JvmName("LocalDateTimeExt")
fun Expression<LocalDate>.time(): Function<LocalTime> = Time(this)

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

@JvmName("LocalDateHourExt")
fun Expression<LocalDate>.hour(): Function<Int> = Hour(this)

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

@JvmName("LocalDateMinuteExt")
fun Expression<LocalDate>.minute(): Function<Int> = Minute(this)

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

@JvmName("LocalDateSecondExt")
fun Expression<LocalDate>.second(): Function<Int> = Second(this)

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

fun dateParam(value: LocalDate): Expression<LocalDate> = QueryParameter(value, KotlinLocalDateColumnType.INSTANCE)
fun timeParam(value: LocalTime): Expression<LocalTime> = QueryParameter(value, KotlinLocalTimeColumnType.INSTANCE)
fun dateTimeParam(value: LocalDateTime): Expression<LocalDateTime> = QueryParameter(value, KotlinLocalDateTimeColumnType.INSTANCE)
fun timestampParam(value: Instant): Expression<Instant> = QueryParameter(value, KotlinInstantColumnType.INSTANCE)
fun timestampWithTimeZoneParam(value: OffsetDateTime): Expression<OffsetDateTime> =
    QueryParameter(value, KotlinOffsetDateTimeColumnType.INSTANCE)
fun durationParam(value: Duration): Expression<Duration> = QueryParameter(value, KotlinDurationColumnType.INSTANCE)

fun dateLiteral(value: LocalDate): LiteralOp<LocalDate> = LiteralOp(KotlinLocalDateColumnType.INSTANCE, value)
fun timeLiteral(value: LocalTime): LiteralOp<LocalTime> = LiteralOp(KotlinLocalTimeColumnType.INSTANCE, value)
fun dateTimeLiteral(value: LocalDateTime): LiteralOp<LocalDateTime> = LiteralOp(KotlinLocalDateTimeColumnType.INSTANCE, value)
fun timestampLiteral(value: Instant): LiteralOp<Instant> = LiteralOp(KotlinInstantColumnType.INSTANCE, value)
fun timestampWithTimeZoneLiteral(value: OffsetDateTime): LiteralOp<OffsetDateTime> =
    LiteralOp(KotlinOffsetDateTimeColumnType.INSTANCE, value)
fun durationLiteral(value: Duration): LiteralOp<Duration> = LiteralOp(KotlinDurationColumnType.INSTANCE, value)

fun CustomDateFunction(functionName: String, vararg params: Expression<*>): CustomFunction<LocalDate?> =
    CustomFunction(functionName, KotlinLocalDateColumnType().apply { nullable = true }, *params)

fun CustomTimeFunction(functionName: String, vararg params: Expression<*>): CustomFunction<LocalTime?> =
    CustomFunction(functionName, KotlinLocalTimeColumnType().apply { nullable = true }, *params)

fun CustomDateTimeFunction(functionName: String, vararg params: Expression<*>): CustomFunction<LocalDateTime?> =
    CustomFunction(functionName, KotlinLocalDateTimeColumnType().apply { nullable = true }, *params)

fun CustomTimeStampFunction(functionName: String, vararg params: Expression<*>): CustomFunction<Instant?> =
    CustomFunction(functionName, KotlinInstantColumnType().apply { nullable = true }, *params)

fun CustomTimestampWithTimeZoneFunction(
    functionName: String,
    vararg params: Expression<*>
): CustomFunction<OffsetDateTime?> =
    CustomFunction(functionName, KotlinOffsetDateTimeColumnType().apply { nullable = true }, *params)

fun CustomDurationFunction(functionName: String, vararg params: Expression<*>): CustomFunction<Duration?> =
    CustomFunction(functionName, KotlinDurationColumnType().apply { nullable = true }, *params)
