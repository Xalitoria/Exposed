package org.jetbrains.exposed.v1.driver.spi

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.decimal.RoundingMode
import org.jetbrains.exposed.v1.core.decimal.toBigDecimal
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.reflect.KClass
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Reusable in-memory [RowApi] backed by column names and values, providing standard KMP type conversions.
 *
 * Callers constructing many rows for the same result set should pass a shared [sharedIndexByLowerName]
 * built once via [buildColumnIndexMap] to avoid rebuilding lowercase lookup maps per row.
 */
class ListSqlRow(
    private val columnNames: List<String>,
    private val values: List<Any?>,
    private val sharedIndexByLowerName: Map<String, Int>? = null
) : RowApi {
    init {
        require(columnNames.size == values.size) {
            "Column count (${columnNames.size}) does not match value count (${values.size})"
        }
    }

    private val lazyIndexByLowerName: Map<String, Int> by lazy {
        buildColumnIndexMap(columnNames)
    }

    private val indexByLowerName: Map<String, Int>
        get() = sharedIndexByLowerName ?: lazyIndexByLowerName

    override fun getObject(index: Int): Any? {
        val zeroBased = index - 1
        require(zeroBased in values.indices) {
            "Column index $index out of bounds (1..${values.size})"
        }
        return values[zeroBased]
    }

    override fun getObject(name: String): Any? {
        val idx = indexByLowerName[name.lowercase()]
            ?: throw NoSuchElementException("Column '$name' not found in row (available: $columnNames)")
        return values[idx]
    }

    override fun <T : Any> getObject(index: Int, type: KClass<T>): T? = convertValue(getObject(index), type)

    override fun <T : Any> getObject(name: String, type: KClass<T>): T? = convertValue(getObject(name), type)

    override fun getString(index: Int): String? = getObject(index)?.let {
        when (it) {
            is String -> it
            is ByteArray -> it.decodeToString()
            is ExposedBlob -> it.bytes.decodeToString()
            else -> it.toString()
        }
    }

    companion object {
        private val BIG_INT_ULONG_MAX: BigInteger = BigInteger.parse("18446744073709551615")
        private val BIG_DEC_ULONG_MAX: BigDecimal = BigDecimal(BIG_INT_ULONG_MAX, 0)

        /**
         * Builds a case-insensitive column-name-to-index map (first occurrence wins) that can be
         * shared across all [ListSqlRow] instances in a result set.
         */
        fun buildColumnIndexMap(columnNames: List<String>): Map<String, Int> = buildMap(columnNames.size) {
            columnNames.forEachIndexed { i, col ->
                val lower = col.lowercase()
                if (lower !in this) {
                    put(lower, i)
                }
            }
        }

        private fun conversionError(value: Any, targetType: KClass<*>): Nothing =
            throw IllegalArgumentException(
                "Cannot convert value of type ${value::class.simpleName} to ${targetType.simpleName}"
            )

        private fun rangeError(value: Any, targetType: KClass<*>): Nothing =
            throw IllegalArgumentException(
                "Value of type ${value::class.simpleName} is out of range for ${targetType.simpleName}"
            )

        private inline fun <R> parseOrFail(value: Any, targetType: KClass<*>, block: () -> R): R = try {
            block()
        } catch (_: IllegalArgumentException) {
            conversionError(value, targetType)
        } catch (_: ArithmeticException) {
            rangeError(value, targetType)
        }

        private fun toUnsignedLongInRange(value: Any, max: Long, targetType: KClass<*>): Long = when (value) {
            is BigInteger -> {
                if (value.signum() < 0 || value > BigInteger.valueOf(max)) rangeError(value, targetType)
                value.toLong()
            }
            is BigDecimal -> {
                if (value.signum() < 0 || value > BigDecimal.valueOf(max)) rangeError(value, targetType)
                value.toLong()
            }
            is Double -> {
                if (!value.isFinite() || value < 0.0 || value > max.toDouble()) rangeError(value, targetType)
                value.toLong()
            }
            is Float -> {
                val d = value.toDouble()
                if (!d.isFinite() || d < 0.0 || d > max.toDouble()) rangeError(value, targetType)
                d.toLong()
            }
            is Number -> {
                val l = value.toLong()
                if (l < 0L || l > max) rangeError(value, targetType)
                l
            }
            else -> {
                val parsed = try {
                    value.toString().trim().toLong()
                } catch (_: NumberFormatException) {
                    conversionError(value, targetType)
                }
                if (parsed < 0L || parsed > max) rangeError(value, targetType)
                parsed
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun <T : Any> convertValue(value: Any?, type: KClass<T>): T? {
            if (value == null) return null
            if (type.isInstance(value)) return value as T
            val converted: Any = when (type) {
                String::class -> when (value) {
                    is ByteArray -> value.decodeToString()
                    is ExposedBlob -> value.bytes.decodeToString()
                    else -> value.toString()
                }
                Boolean::class -> when (value) {
                    is Boolean -> value
                    is BigDecimal -> value.signum() != 0
                    is BigInteger -> value.signum() != 0
                    is Double -> {
                        if (!value.isFinite()) conversionError(value, type)
                        value != 0.0
                    }
                    is Float -> {
                        if (!value.isFinite()) conversionError(value, type)
                        value != 0.0f
                    }
                    is Number -> value.toDouble() != 0.0
                    is String -> when (value.trim().lowercase()) {
                        "true", "1", "t", "yes", "y" -> true
                        "false", "0", "f", "no", "n" -> false
                        else -> conversionError(value, type)
                    }
                    else -> conversionError(value, type)
                }
                Byte::class -> when (value) {
                    is Number -> value.toByte()
                    is BigDecimal -> value.toByte()
                    is BigInteger -> value.toByte()
                    is Boolean -> if (value) 1.toByte() else 0.toByte()
                    else -> parseOrFail(value, type) { value.toString().trim().toByte() }
                }
                UByte::class -> when (value) {
                    is UByte -> value
                    else -> toUnsignedLongInRange(value, UByte.MAX_VALUE.toLong(), UByte::class).toUByte()
                }
                Short::class -> when (value) {
                    is Number -> value.toShort()
                    is BigDecimal -> value.toShort()
                    is BigInteger -> value.toShort()
                    is Boolean -> if (value) 1.toShort() else 0.toShort()
                    else -> parseOrFail(value, type) { value.toString().trim().toShort() }
                }
                UShort::class -> when (value) {
                    is UShort -> value
                    else -> toUnsignedLongInRange(value, UShort.MAX_VALUE.toLong(), UShort::class).toUShort()
                }
                Int::class -> when (value) {
                    is Number -> value.toInt()
                    is BigDecimal -> value.toInt()
                    is BigInteger -> value.toInt()
                    is Boolean -> if (value) 1 else 0
                    else -> parseOrFail(value, type) { value.toString().trim().toInt() }
                }
                UInt::class -> when (value) {
                    is UInt -> value
                    else -> toUnsignedLongInRange(value, UInt.MAX_VALUE.toLong(), UInt::class).toUInt()
                }
                Long::class -> when (value) {
                    is Number -> value.toLong()
                    is BigDecimal -> value.toLong()
                    is BigInteger -> value.toLong()
                    is Boolean -> if (value) 1L else 0L
                    else -> parseOrFail(value, type) { value.toString().trim().toLong() }
                }
                ULong::class -> when (value) {
                    is ULong -> value
                    is BigInteger -> {
                        if (value.signum() < 0 || value > BIG_INT_ULONG_MAX) rangeError(value, ULong::class)
                        value.toString().toULong()
                    }
                    is BigDecimal -> {
                        if (value.signum() < 0 || value > BIG_DEC_ULONG_MAX) rangeError(value, ULong::class)
                        if (value < BigDecimal.ONE) 0uL
                        else value.setScale(0, RoundingMode.DOWN).unscaledValue().toString().toULong()
                    }
                    is Double -> {
                        if (!value.isFinite() || value < 0.0 || value >= 18446744073709551616.0) {
                            rangeError(value, ULong::class)
                        }
                        value.toULong()
                    }
                    is Float -> {
                        if (!value.isFinite() || value < 0.0f || value >= 18446744073709551616.0f) {
                            rangeError(value, ULong::class)
                        }
                        value.toULong()
                    }
                    is Number -> {
                        val l = value.toLong()
                        if (l < 0L) rangeError(value, ULong::class)
                        l.toULong()
                    }
                    else -> try {
                        value.toString().trim().toULong()
                    } catch (_: NumberFormatException) {
                        conversionError(value, ULong::class)
                    }
                }
                Float::class -> when (value) {
                    is Number -> value.toFloat()
                    is BigDecimal -> value.toFloat()
                    is BigInteger -> value.toFloat()
                    else -> parseOrFail(value, type) { value.toString().trim().toFloat() }
                }
                Double::class -> when (value) {
                    is Number -> value.toDouble()
                    is BigDecimal -> value.toDouble()
                    is BigInteger -> value.toDouble()
                    else -> parseOrFail(value, type) { value.toString().trim().toDouble() }
                }
                Char::class -> when (value) {
                    is Char -> value
                    is Number -> value.toInt().toChar()
                    is String -> if (value.length == 1) value[0] else conversionError(value, type)
                    else -> conversionError(value, type)
                }
                BigInteger::class -> when (value) {
                    is BigInteger -> value
                    is Long -> BigInteger.valueOf(value)
                    is Int -> BigInteger.valueOf(value)
                    else -> parseOrFail(value, type) { BigInteger.parse(value.toString().trim()) }
                }
                BigDecimal::class -> when (value) {
                    is BigDecimal -> value
                    is BigInteger -> BigDecimal(value, 0)
                    is Long -> value.toBigDecimal()
                    is Int -> value.toBigDecimal()
                    is Double -> parseOrFail(value, type) { value.toBigDecimal() }
                    is Float -> parseOrFail(value, type) { value.toBigDecimal() }
                    else -> parseOrFail(value, type) { BigDecimal(value.toString().trim()) }
                }
                ByteArray::class -> when (value) {
                    is ByteArray -> value
                    is ExposedBlob -> value.bytes
                    is String -> value.encodeToByteArray()
                    else -> conversionError(value, type)
                }
                ExposedBlob::class -> when (value) {
                    is ExposedBlob -> value
                    is ByteArray -> ExposedBlob(value)
                    is String -> ExposedBlob(value.encodeToByteArray())
                    else -> conversionError(value, type)
                }
                Uuid::class -> when (value) {
                    is Uuid -> value
                    is ByteArray -> parseOrFail(value, type) { Uuid.fromByteArray(value) }
                    is ExposedBlob -> parseOrFail(value, type) { Uuid.fromByteArray(value.bytes) }
                    is String -> parseOrFail(value, type) { Uuid.parse(value.trim()) }
                    else -> conversionError(value, type)
                }
                LocalDate::class -> when (value) {
                    is LocalDate -> value
                    is LocalDateTime -> value.date
                    is OffsetDateTime -> value.date
                    is Instant -> value.toLocalDateTime(TimeZone.UTC).date
                    is Number -> parseOrFail(value, type) {
                        Instant.fromEpochMilliseconds(value.toLong()).toLocalDateTime(TimeZone.UTC).date
                    }
                    else -> parseOrFail(value, type) {
                        LocalDate.parse(value.toString().trim().substringBefore(' ').substringBefore('T').substringBefore('t'))
                    }
                }
                LocalTime::class -> when (value) {
                    is LocalTime -> value
                    is LocalDateTime -> value.time
                    is OffsetDateTime -> value.time
                    is Instant -> value.toLocalDateTime(TimeZone.UTC).time
                    is Number -> parseOrFail(value, type) {
                        Instant.fromEpochMilliseconds(value.toLong()).toLocalDateTime(TimeZone.UTC).time
                    }
                    else -> parseOrFail(value, type) { parseLocalTime(value.toString()) }
                }
                LocalDateTime::class -> when (value) {
                    is LocalDateTime -> value
                    is OffsetDateTime -> value.localDateTime
                    is Instant -> value.toLocalDateTime(TimeZone.UTC)
                    is Number -> parseOrFail(value, type) {
                        Instant.fromEpochMilliseconds(value.toLong()).toLocalDateTime(TimeZone.UTC)
                    }
                    else -> parseOrFail(value, type) { parseLocalDateTime(value.toString()) }
                }
                Instant::class -> when (value) {
                    is Instant -> value
                    is OffsetDateTime -> value.toInstant()
                    is LocalDateTime -> value.toInstant(TimeZone.UTC)
                    is Number -> parseOrFail(value, type) { Instant.fromEpochMilliseconds(value.toLong()) }
                    else -> parseOrFail(value, type) { parseInstant(value.toString()) }
                }
                OffsetDateTime::class -> when (value) {
                    is OffsetDateTime -> value
                    is Instant -> OffsetDateTime.ofInstant(value, UtcOffset.ZERO)
                    is LocalDateTime -> OffsetDateTime(value, UtcOffset.ZERO)
                    else -> parseOrFail(value, type) { OffsetDateTime.parse(value.toString()) }
                }
                FloatArray::class -> when (value) {
                    is FloatArray -> value
                    is Array<*> -> FloatArray(value.size) { i ->
                        when (val elem = value[i]) {
                            is Number -> elem.toFloat()
                            is BigDecimal -> elem.toFloat()
                            is BigInteger -> elem.toFloat()
                            else -> conversionError(value, type)
                        }
                    }
                    is String -> parseOrFail(value, type) {
                        value.trim().trim('[', ']').takeIf { it.isNotBlank() }
                            ?.split(",")?.map { it.trim().toFloat() }?.toFloatArray() ?: FloatArray(0)
                    }
                    else -> conversionError(value, type)
                }
                IntArray::class -> when (value) {
                    is IntArray -> value
                    is Array<*> -> IntArray(value.size) { i ->
                        when (val elem = value[i]) {
                            is Number -> elem.toInt()
                            is BigDecimal -> elem.toInt()
                            is BigInteger -> elem.toInt()
                            else -> conversionError(value, type)
                        }
                    }
                    is String -> parseOrFail(value, type) {
                        value.trim().trim('[', ']').takeIf { it.isNotBlank() }
                            ?.split(",")?.map { it.trim().toInt() }?.toIntArray() ?: IntArray(0)
                    }
                    else -> conversionError(value, type)
                }
                else -> conversionError(value, type)
            }
            return converted as T
        }

        private fun parseLocalTime(raw: String): LocalTime {
            val trimmed = raw.trim()
            val sepIdx = trimmed.indexOfAny(charArrayOf('T', 't', ' '))
            val timePart = if (sepIdx >= 0) {
                val before = trimmed.substring(0, sepIdx)
                val after = trimmed.substring(sepIdx + 1).trimStart()
                if (':' !in before && after.isNotEmpty() && after[0].isDigit()) {
                    after
                } else {
                    trimmed
                }
            } else {
                trimmed
            }
            val offsetIdx = when {
                timePart.endsWith('Z', ignoreCase = true) -> timePart.length - 1
                else -> timePart.indexOfAny(charArrayOf('+', '-'))
            }
            val clean = if (offsetIdx >= 0) timePart.substring(0, offsetIdx).trimEnd() else timePart
            return LocalTime.parse(clean)
        }

        private fun parseLocalDateTime(raw: String): LocalDateTime {
            val trimmed = raw.trim()
            return try {
                OffsetDateTime.parse(trimmed).localDateTime
            } catch (_: IllegalArgumentException) {
                LocalDateTime.parse(trimmed.replace(' ', 'T'))
            }
        }

        private fun parseInstant(raw: String): Instant {
            val trimmed = raw.trim()
            return try {
                Instant.parse(trimmed)
            } catch (_: IllegalArgumentException) {
                OffsetDateTime.parse(trimmed).toInstant()
            }
        }
    }
}

/**
 * Simple materialized [SqlResult] backed by a list of [RowApi] rows.
 *
 * **Single-consumption**: The [Flow] returned by [mapRows] may be collected at most once per
 * instance; collecting it a second time throws [IllegalStateException]. Use [EMPTY] when a
 * stateless, repeatedly collectible empty result is required.
 */
class ListSqlResult(
    private val rows: List<RowApi>
) : SqlResult {
    private val consumed = AtomicBoolean(false)

    override fun <T> mapRows(block: (row: RowApi) -> T?): Flow<T?> = flow {
        check(consumed.compareAndSet(false, true)) { "Result has already been consumed" }
        for (row in rows) {
            emit(block(row))
        }
    }

    override fun close() {
        // No external resources held
    }

    companion object {
        /** Stateless reusable empty [SqlResult] safe for repeated consumption. */
        val EMPTY: SqlResult = object : SqlResult {
            override fun <T> mapRows(block: (row: RowApi) -> T?): Flow<T?> = emptyFlow()
            override fun close() {}
        }
    }
}
