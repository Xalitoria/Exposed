package org.jetbrains.exposed.v1.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.datetime.DurationColumnType
import org.jetbrains.exposed.v1.core.datetime.InstantColumnType
import org.jetbrains.exposed.v1.core.datetime.LocalDateColumnType
import org.jetbrains.exposed.v1.core.datetime.LocalDateTimeColumnType
import org.jetbrains.exposed.v1.core.datetime.LocalTimeColumnType
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTimeColumnType
import kotlin.time.Duration
import kotlin.time.Instant

/** Column for storing dates, as [LocalDate]. */
class KotlinLocalDateColumnType : LocalDateColumnType<LocalDate>() {
    override fun toLocalDate(value: LocalDate) = value
    override fun fromLocalDate(value: LocalDate) = value
    override fun clone(): KotlinLocalDateColumnType = KotlinLocalDateColumnType().also { it.nullable = nullable }

    companion object {
        /** Shared read-only prototype; always call [clone] when constructing expressions or mutating [nullable]. */
        internal val INSTANCE = KotlinLocalDateColumnType()
    }
}

/** Column for storing dates and times without time zone, as [LocalDateTime]. */
class KotlinLocalDateTimeColumnType : LocalDateTimeColumnType<LocalDateTime>() {
    override fun toLocalDateTime(value: LocalDateTime) = value
    override fun fromLocalDateTime(value: LocalDateTime) = value
    override fun clone(): KotlinLocalDateTimeColumnType = KotlinLocalDateTimeColumnType().also { it.nullable = nullable }

    companion object {
        /** Shared read-only prototype; always call [clone] when constructing expressions or mutating [nullable]. */
        internal val INSTANCE = KotlinLocalDateTimeColumnType()
    }
}

/** Column for storing times, as [LocalTime]. */
class KotlinLocalTimeColumnType : LocalTimeColumnType<LocalTime>() {
    override fun toLocalTime(value: LocalTime): LocalTime = value
    override fun fromLocalTime(value: LocalTime) = value
    override fun clone(): KotlinLocalTimeColumnType = KotlinLocalTimeColumnType().also { it.nullable = nullable }

    companion object {
        /** Shared read-only prototype; always call [clone] when constructing expressions or mutating [nullable]. */
        internal val INSTANCE = KotlinLocalTimeColumnType()
    }
}

/** Column for storing instants in time, as [kotlin.time.Instant]. */
class KotlinInstantColumnType : InstantColumnType<Instant>() {
    override fun toInstant(value: Instant) = value
    override fun fromInstant(instant: Instant) = instant
    override fun clone(): KotlinInstantColumnType = KotlinInstantColumnType().also { it.nullable = nullable }

    companion object {
        /** Shared read-only prototype; always call [clone] when constructing expressions or mutating [nullable]. */
        internal val INSTANCE = KotlinInstantColumnType()
    }
}

/** Column for storing dates and times with UTC offset, as [OffsetDateTime]. */
class KotlinOffsetDateTimeColumnType : OffsetDateTimeColumnType<OffsetDateTime>() {
    override fun toOffsetDateTime(value: OffsetDateTime) = value
    override fun fromOffsetDateTime(datetime: OffsetDateTime) = datetime
    override fun clone(): KotlinOffsetDateTimeColumnType = KotlinOffsetDateTimeColumnType().also { it.nullable = nullable }

    companion object {
        /** Shared read-only prototype; always call [clone] when constructing expressions or mutating [nullable]. */
        internal val INSTANCE = KotlinOffsetDateTimeColumnType()
    }
}

/** Column for storing durations, as [kotlin.time.Duration]. */
class KotlinDurationColumnType : DurationColumnType<Duration>() {
    override fun toDuration(value: Duration): Duration = value
    override fun fromDuration(value: Duration): Duration = value
    override fun clone(): KotlinDurationColumnType = KotlinDurationColumnType().also { it.nullable = nullable }

    companion object {
        /** Shared read-only prototype; always call [clone] when constructing expressions or mutating [nullable]. */
        internal val INSTANCE = KotlinDurationColumnType()
    }
}

/** A date column to store a [LocalDate]. */
fun Table.date(name: String): Column<LocalDate> = registerColumn(name, KotlinLocalDateColumnType())

/** A datetime column to store a [LocalDateTime] without time zone. */
fun Table.datetime(name: String): Column<LocalDateTime> = registerColumn(name, KotlinLocalDateTimeColumnType())

/** A time column to store a [LocalTime]. */
fun Table.time(name: String): Column<LocalTime> = registerColumn(name, KotlinLocalTimeColumnType())

/** A timestamp column to store a [kotlin.time.Instant]. */
fun Table.timestamp(name: String): Column<Instant> = registerColumn(name, KotlinInstantColumnType())

/** A timestamp column to store an [OffsetDateTime] with UTC offset. */
fun Table.timestampWithTimeZone(name: String): Column<OffsetDateTime> =
    registerColumn(name, KotlinOffsetDateTimeColumnType())

/** A column to store a [Duration]. */
fun Table.duration(name: String): Column<Duration> = registerColumn(name, KotlinDurationColumnType())
