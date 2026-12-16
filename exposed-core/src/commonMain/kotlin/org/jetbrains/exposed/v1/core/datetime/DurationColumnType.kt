package org.jetbrains.exposed.v1.core.datetime

import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * Base column type for storing duration/time interval values as nanosecond `BIGINT` values.
 *
 * `Long.MAX_VALUE` and `Long.MIN_VALUE` are reserved as sentinels for [Duration.INFINITE] and `-Duration.INFINITE`.
 * Finite durations whose magnitude exceeds `Long.MAX_VALUE - 1` nanoseconds (approximately ±292 years) are rejected
 * with [IllegalArgumentException] instead of silently saturating into infinity.
 *
 * @param T The application-specific duration type (e.g., [kotlin.time.Duration])
 */
abstract class DurationColumnType<T> : ColumnType<T>() {
    abstract fun toDuration(value: T): Duration

    abstract fun fromDuration(value: Duration): T

    override fun sqlType(): String = currentDialect.dataTypeProvider.longType()

    private fun toWholeNanosecondsChecked(duration: Duration): Long {
        if (duration.isInfinite()) return duration.inWholeNanoseconds
        val nanos = duration.inWholeNanoseconds
        require(nanos != Long.MAX_VALUE && nanos != Long.MIN_VALUE) {
            "Finite duration $duration exceeds nanosecond BIGINT range (approx. +/-292 years)"
        }
        return nanos
    }

    override fun nonNullValueToString(value: T & Any): String {
        return toWholeNanosecondsChecked(toDuration(value)).toString()
    }

    private fun durationValueFromDB(value: Any): Duration = when (value) {
        is Duration -> value
        Duration.INFINITE.inWholeNanoseconds -> Duration.INFINITE
        (-Duration.INFINITE).inWholeNanoseconds -> -Duration.INFINITE
        is Long -> value.nanoseconds
        is BigDecimal -> durationValueFromDB(value.toLong())
        is BigInteger -> durationValueFromDB(value.toLong())
        is Number -> durationValueFromDB(value.toLong())
        is String -> {
            val trimmed = value.trim()
            trimmed.toLongOrNull()?.let { durationValueFromDB(it) } ?: Duration.parse(trimmed)
        }
        else -> durationValueFromDB(value.toString())
    }

    override fun valueFromDB(value: Any): T? = fromDuration(durationValueFromDB(value))

    override fun notNullValueToDB(value: T & Any): Any = toWholeNanosecondsChecked(toDuration(value))
}
