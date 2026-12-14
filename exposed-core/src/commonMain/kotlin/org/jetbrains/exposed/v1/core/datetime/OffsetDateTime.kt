package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.asTimeZone
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Pure Kotlin Multiplatform representation of a date-time with a UTC offset (ISO-8601).
 */
data class OffsetDateTime(
    val localDateTime: LocalDateTime,
    val offset: UtcOffset
) : Comparable<OffsetDateTime> {

    val date: LocalDate get() = localDateTime.date
    val time: LocalTime get() = localDateTime.time
    val year: Int get() = localDateTime.year
    val monthNumber: Int get() = localDateTime.month.ordinal + 1
    val dayOfMonth: Int get() = localDateTime.day
    val hour: Int get() = localDateTime.hour
    val minute: Int get() = localDateTime.minute
    val second: Int get() = localDateTime.second
    val nanosecond: Int get() = localDateTime.nanosecond

    fun toInstant(): Instant = localDateTime.toInstant(offset)

    fun withOffsetSameInstant(targetOffset: UtcOffset): OffsetDateTime {
        if (offset == targetOffset) return this
        return OffsetDateTime(toInstant().toLocalDateTime(targetOffset.asTimeZone()), targetOffset)
    }

    override fun compareTo(other: OffsetDateTime): Int {
        val instantCmp = toInstant().compareTo(other.toInstant())
        return if (instantCmp != 0) instantCmp else localDateTime.compareTo(other.localDateTime)
    }

    fun toIsoString(): String {
        val dt = formatLocalDateTimeIso(localDateTime)
        val off = if (offset == UtcOffset.ZERO) "Z" else offset.toString()
        return "$dt$off"
    }

    override fun toString(): String = toIsoString()

    companion object {
        fun of(localDateTime: LocalDateTime, offset: UtcOffset): OffsetDateTime = OffsetDateTime(localDateTime, offset)

        fun ofInstant(instant: Instant, offset: UtcOffset = UtcOffset.ZERO): OffsetDateTime =
            OffsetDateTime(instant.toLocalDateTime(offset.asTimeZone()), offset)

        fun now(offset: UtcOffset = UtcOffset.ZERO): OffsetDateTime = ofInstant(Clock.System.now(), offset)

        fun now(timeZone: TimeZone): OffsetDateTime {
            val instant = Clock.System.now()
            val offset = timeZone.offsetAt(instant)
            return OffsetDateTime(instant.toLocalDateTime(timeZone), offset)
        }

        /**
         * Parses ISO-8601 / SQL offset datetime strings such as:
         * - `2025-01-15T10:30:45Z`
         * - `2025-01-15t10:30:45+02:00`
         * - `2025-01-15 10:30:45.123456+02:00`
         * - `2025-01-15 10:30:45.123456 +02:00`
         * - `2025-01-15 10:30:45+02`
         * - `2025-01-15 10:30:45` (defaults to UTC)
         */
        fun parse(text: String): OffsetDateTime {
            val trimmed = text.trim()
            val sepIdx = findDateTimeSeparator(trimmed)
            if (sepIdx < 0) {
                throw IllegalArgumentException("Invalid OffsetDateTime: $text")
            }
            val datePart = trimmed.substring(0, sepIdx)
            val rest = trimmed.substring(sepIdx + 1).trimStart()
            if (rest.isEmpty()) {
                throw IllegalArgumentException("Invalid OffsetDateTime: $text")
            }
            if (rest.endsWith('Z', ignoreCase = true)) {
                val timePart = rest.dropLast(1).trimEnd()
                return OffsetDateTime(LocalDateTime.parse("${datePart}T$timePart"), UtcOffset.ZERO)
            }
            val signIdx = rest.indexOfAny(charArrayOf('+', '-'))
            if (signIdx < 0) {
                return OffsetDateTime(LocalDateTime.parse("${datePart}T$rest"), UtcOffset.ZERO)
            }
            val timePart = rest.substring(0, signIdx).trimEnd()
            val offsetPart = normalizeOffsetString(rest.substring(signIdx).trim())
            return OffsetDateTime(LocalDateTime.parse("${datePart}T$timePart"), UtcOffset.parse(offsetPart))
        }

        private fun normalizeOffsetString(raw: String): String {
            // Handle short offsets like +02 or +0200 -> +02:00
            val sign = raw[0]
            val rest = raw.substring(1)
            return when {
                rest.contains(':') -> raw
                rest.length == 2 -> "$sign$rest:00"
                rest.length == 4 -> "$sign${rest.substring(0, 2)}:${rest.substring(2, 4)}"
                rest.length == 6 -> "$sign${rest.substring(0, 2)}:${rest.substring(2, 4)}:${rest.substring(4, 6)}"
                else -> raw
            }
        }
    }
}

internal fun findDateTimeSeparator(text: String): Int {
    for (i in text.indices) {
        val c = text[i]
        if (c == 'T' || c == 't' || c == ' ') return i
    }
    return -1
}

internal fun formatLocalDateTimeIso(dt: LocalDateTime): String {
    val dateStr = "${pad4(dt.year)}-${pad2(dt.month.ordinal + 1)}-${pad2(dt.day)}"
    val timeStr = formatLocalTimeIso(dt.time)
    return "${dateStr}T$timeStr"
}

internal fun formatLocalDateTimeSql(dt: LocalDateTime): String {
    val dateStr = "${pad4(dt.year)}-${pad2(dt.month.ordinal + 1)}-${pad2(dt.day)}"
    val timeStr = formatLocalTimeIso(dt.time)
    return "$dateStr $timeStr"
}

internal fun formatLocalTimeIso(t: LocalTime): String {
    val base = "${pad2(t.hour)}:${pad2(t.minute)}:${pad2(t.second)}"
    if (t.nanosecond == 0) return base
    val frac = t.nanosecond.toString().padStart(9, '0').trimEnd('0')
    return "$base.$frac"
}

internal fun pad2(v: Int): String = v.toString().padStart(2, '0')

internal fun pad4(v: Int): String = when {
    v < 0 -> "-${(-v).toString().padStart(4, '0')}"
    v > 9999 -> "+$v"
    else -> v.toString().padStart(4, '0')
}
