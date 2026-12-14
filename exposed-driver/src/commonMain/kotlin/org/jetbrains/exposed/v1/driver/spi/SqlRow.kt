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
import org.jetbrains.exposed.v1.core.decimal.toBigDecimal
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.reflect.KClass
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Reusable in-memory [RowApi] backed by column names and values, providing standard KMP type conversions.
 */
class ListSqlRow(
    private val columnNames: List<String>,
    private val values: List<Any?>
) : RowApi {
    init {
        require(columnNames.size == values.size) {
            "Column count (${columnNames.size}) does not match value count (${values.size})"
        }
    }

    private val indexByLowerName: Map<String, Int> by lazy {
        buildMap(columnNames.size) {
            columnNames.forEachIndexed { i, col ->
                val lower = col.lowercase()
                if (lower !in this) {
                    put(lower, i)
                }
            }
        }
    }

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
                    is Number -> value.toDouble() != 0.0
                    is String -> when (value.trim().lowercase()) {
                        "true", "1", "t", "yes", "y" -> true
                        "false", "0", "f", "no", "n" -> false
                        else -> throw IllegalArgumentException("Cannot convert '$value' to Boolean")
                    }
                    else -> throw IllegalArgumentException("Cannot convert $value (${value::class.simpleName}) to Boolean")
                }
                Byte::class -> when (value) {
                    is Number -> value.toByte()
                    is BigDecimal -> value.toByte()
                    is BigInteger -> value.toByte()
                    is Boolean -> if (value) 1.toByte() else 0.toByte()
                    else -> value.toString().trim().toByte()
                }
                UByte::class -> when (value) {
                    is UByte -> value
                    is Byte -> value.toUByte()
                    is Number -> value.toShort().toUByte()
                    is BigDecimal -> value.toShort().toUByte()
                    is BigInteger -> value.toShort().toUByte()
                    else -> value.toString().trim().toUByte()
                }
                Short::class -> when (value) {
                    is Number -> value.toShort()
                    is BigDecimal -> value.toShort()
                    is BigInteger -> value.toShort()
                    is Boolean -> if (value) 1.toShort() else 0.toShort()
                    else -> value.toString().trim().toShort()
                }
                UShort::class -> when (value) {
                    is UShort -> value
                    is Short -> value.toUShort()
                    is Number -> value.toInt().toUShort()
                    is BigDecimal -> value.toInt().toUShort()
                    is BigInteger -> value.toInt().toUShort()
                    else -> value.toString().trim().toUShort()
                }
                Int::class -> when (value) {
                    is Number -> value.toInt()
                    is BigDecimal -> value.toInt()
                    is BigInteger -> value.toInt()
                    is Boolean -> if (value) 1 else 0
                    else -> value.toString().trim().toInt()
                }
                UInt::class -> when (value) {
                    is UInt -> value
                    is Int -> value.toUInt()
                    is Number -> value.toLong().toUInt()
                    is BigDecimal -> value.toLong().toUInt()
                    is BigInteger -> value.toLong().toUInt()
                    else -> value.toString().trim().toUInt()
                }
                Long::class -> when (value) {
                    is Number -> value.toLong()
                    is BigDecimal -> value.toLong()
                    is BigInteger -> value.toLong()
                    is Boolean -> if (value) 1L else 0L
                    else -> value.toString().trim().toLong()
                }
                ULong::class -> when (value) {
                    is ULong -> value
                    is Long -> value.toULong()
                    is BigInteger -> value.toString().toULong()
                    is BigDecimal -> value.toLong().toULong()
                    is Number -> value.toLong().toULong()
                    else -> value.toString().trim().toULong()
                }
                Float::class -> when (value) {
                    is Number -> value.toFloat()
                    is BigDecimal -> value.toFloat()
                    is BigInteger -> value.toFloat()
                    else -> value.toString().trim().toFloat()
                }
                Double::class -> when (value) {
                    is Number -> value.toDouble()
                    is BigDecimal -> value.toDouble()
                    is BigInteger -> value.toDouble()
                    else -> value.toString().trim().toDouble()
                }
                Char::class -> when (value) {
                    is Char -> value
                    is Number -> value.toInt().toChar()
                    is String -> value.single()
                    else -> throw IllegalArgumentException("Cannot convert $value to Char")
                }
                BigInteger::class -> when (value) {
                    is BigInteger -> value
                    is Long -> BigInteger.valueOf(value)
                    is Int -> BigInteger.valueOf(value)
                    else -> BigInteger.parse(value.toString().trim())
                }
                BigDecimal::class -> when (value) {
                    is BigDecimal -> value
                    is BigInteger -> BigDecimal(value, 0)
                    is Long -> value.toBigDecimal()
                    is Int -> value.toBigDecimal()
                    is Double -> value.toBigDecimal()
                    is Float -> value.toBigDecimal()
                    else -> BigDecimal(value.toString().trim())
                }
                ByteArray::class -> when (value) {
                    is ByteArray -> value
                    is ExposedBlob -> value.bytes
                    is String -> value.encodeToByteArray()
                    else -> throw IllegalArgumentException("Cannot convert $value to ByteArray")
                }
                ExposedBlob::class -> when (value) {
                    is ExposedBlob -> value
                    is ByteArray -> ExposedBlob(value)
                    is String -> ExposedBlob(value.encodeToByteArray())
                    else -> throw IllegalArgumentException("Cannot convert $value to ExposedBlob")
                }
                Uuid::class -> when (value) {
                    is Uuid -> value
                    is ByteArray -> Uuid.fromByteArray(value)
                    is ExposedBlob -> Uuid.fromByteArray(value.bytes)
                    is String -> Uuid.parse(value.trim())
                    else -> throw IllegalArgumentException("Cannot convert $value to Uuid")
                }
                LocalDate::class -> when (value) {
                    is LocalDate -> value
                    is LocalDateTime -> value.date
                    is OffsetDateTime -> value.date
                    is Instant -> value.toLocalDateTime(TimeZone.UTC).date
                    is Number -> Instant.fromEpochMilliseconds(value.toLong()).toLocalDateTime(TimeZone.UTC).date
                    else -> LocalDate.parse(value.toString().trim().substringBefore(' ').substringBefore('T').substringBefore('t'))
                }
                LocalTime::class -> when (value) {
                    is LocalTime -> value
                    is LocalDateTime -> value.time
                    is OffsetDateTime -> value.time
                    is Instant -> value.toLocalDateTime(TimeZone.UTC).time
                    is Number -> Instant.fromEpochMilliseconds(value.toLong()).toLocalDateTime(TimeZone.UTC).time
                    else -> parseLocalTime(value.toString())
                }
                LocalDateTime::class -> when (value) {
                    is LocalDateTime -> value
                    is OffsetDateTime -> value.localDateTime
                    is Instant -> value.toLocalDateTime(TimeZone.UTC)
                    is Number -> Instant.fromEpochMilliseconds(value.toLong()).toLocalDateTime(TimeZone.UTC)
                    else -> parseLocalDateTime(value.toString())
                }
                Instant::class -> when (value) {
                    is Instant -> value
                    is OffsetDateTime -> value.toInstant()
                    is LocalDateTime -> value.toInstant(TimeZone.UTC)
                    is Number -> Instant.fromEpochMilliseconds(value.toLong())
                    else -> parseInstant(value.toString())
                }
                OffsetDateTime::class -> when (value) {
                    is OffsetDateTime -> value
                    is Instant -> OffsetDateTime.ofInstant(value, UtcOffset.ZERO)
                    is LocalDateTime -> OffsetDateTime(value, UtcOffset.ZERO)
                    else -> OffsetDateTime.parse(value.toString())
                }
                FloatArray::class -> when (value) {
                    is FloatArray -> value
                    is Array<*> -> FloatArray(value.size) { (value[it] as Number).toFloat() }
                    is String -> value.trim().trim('[', ']').takeIf { it.isNotBlank() }
                        ?.split(",")?.map { it.trim().toFloat() }?.toFloatArray() ?: FloatArray(0)
                    else -> throw IllegalArgumentException("Cannot convert $value to FloatArray")
                }
                IntArray::class -> when (value) {
                    is IntArray -> value
                    is Array<*> -> IntArray(value.size) { (value[it] as Number).toInt() }
                    is String -> value.trim().trim('[', ']').takeIf { it.isNotBlank() }
                        ?.split(",")?.map { it.trim().toInt() }?.toIntArray() ?: IntArray(0)
                    else -> throw IllegalArgumentException("Cannot convert $value to IntArray")
                }
                else -> throw IllegalArgumentException(
                    "Cannot convert value of type ${value::class.simpleName} to ${type.simpleName}"
                )
            }
            return converted as T
        }

        private fun parseLocalTime(raw: String): LocalTime {
            val trimmed = raw.trim()
            val sepIdx = trimmed.indexOfAny(charArrayOf('T', 't', ' '))
            val timePart = if (sepIdx >= 0) trimmed.substring(sepIdx + 1).trimStart() else trimmed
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
