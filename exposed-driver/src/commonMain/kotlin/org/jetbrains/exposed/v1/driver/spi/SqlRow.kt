package org.jetbrains.exposed.v1.driver.spi

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.toBigDecimal
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.jetbrains.exposed.v1.core.statements.api.RowApi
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
    private val indexByLowerName: Map<String, Int> by lazy {
        buildMap(columnNames.size) {
            columnNames.forEachIndexed { i, col ->
                put(col.lowercase(), i)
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
                    else -> value.toString()
                }
                Boolean::class -> when (value) {
                    is Boolean -> value
                    is Number -> value.toLong() != 0L
                    is String -> value.equals("true", true) || value == "1" || value.equals("t", true)
                    else -> error("Cannot convert $value to Boolean")
                }
                Byte::class -> (value as? Number)?.toByte() ?: value.toString().toByte()
                Short::class -> (value as? Number)?.toShort() ?: value.toString().toShort()
                Int::class -> (value as? Number)?.toInt() ?: value.toString().toInt()
                Long::class -> (value as? Number)?.toLong() ?: value.toString().toLong()
                Float::class -> (value as? Number)?.toFloat() ?: value.toString().toFloat()
                Double::class -> (value as? Number)?.toDouble() ?: value.toString().toDouble()
                BigDecimal::class -> when (value) {
                    is BigDecimal -> value
                    is Long -> value.toBigDecimal()
                    is Int -> value.toBigDecimal()
                    is Double -> value.toBigDecimal()
                    else -> BigDecimal(value.toString())
                }
                ByteArray::class -> when (value) {
                    is ByteArray -> value
                    is ExposedBlob -> value.bytes
                    is String -> value.encodeToByteArray()
                    else -> error("Cannot convert $value to ByteArray")
                }
                ExposedBlob::class -> when (value) {
                    is ExposedBlob -> value
                    is ByteArray -> ExposedBlob(value)
                    is String -> ExposedBlob(value.encodeToByteArray())
                    else -> error("Cannot convert $value to ExposedBlob")
                }
                Uuid::class -> when (value) {
                    is Uuid -> value
                    is ByteArray -> Uuid.fromByteArray(value)
                    is String -> Uuid.parse(value)
                    else -> error("Cannot convert $value to Uuid")
                }
                LocalDate::class -> when (value) {
                    is LocalDate -> value
                    is String -> LocalDate.parse(value.trim().substringBefore(' ').substringBefore('T'))
                    else -> LocalDate.parse(value.toString())
                }
                LocalTime::class -> when (value) {
                    is LocalTime -> value
                    is String -> LocalTime.parse(value.trim())
                    else -> LocalTime.parse(value.toString())
                }
                LocalDateTime::class -> when (value) {
                    is LocalDateTime -> value
                    is String -> LocalDateTime.parse(value.trim().replace(' ', 'T'))
                    else -> LocalDateTime.parse(value.toString().replace(' ', 'T'))
                }
                Instant::class -> when (value) {
                    is Instant -> value
                    is OffsetDateTime -> value.toInstant()
                    is String -> try {
                        Instant.parse(value.trim())
                    } catch (_: IllegalArgumentException) {
                        OffsetDateTime.parse(value.trim()).toInstant()
                    }
                    else -> Instant.parse(value.toString())
                }
                OffsetDateTime::class -> when (value) {
                    is OffsetDateTime -> value
                    is String -> OffsetDateTime.parse(value)
                    else -> OffsetDateTime.parse(value.toString())
                }
                else -> value
            }
            return converted as T
        }
    }
}

/**
 * Simple materialized [SqlResult] backed by a list of [RowApi] rows.
 */
class ListSqlResult(
    private val rows: List<RowApi>
) : SqlResult {
    private var consumed = false

    override fun <T> mapRows(block: (row: RowApi) -> T?): Flow<T?> = flow {
        check(!consumed) { "Result has already been consumed" }
        consumed = true
        for (row in rows) {
            emit(block(row))
        }
    }

    override fun close() {
        // No external resources held
    }

    companion object {
        val EMPTY: SqlResult = ListSqlResult(emptyList())
    }
}
