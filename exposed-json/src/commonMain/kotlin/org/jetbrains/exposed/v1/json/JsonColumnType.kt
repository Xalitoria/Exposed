package org.jetbrains.exposed.v1.json

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.JsonColumnMarker
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect

/**
 * Column for storing JSON data, either in non-binary text format or the vendor's default JSON type format.
 *
 * @sample json
 */
open class JsonColumnType<T : Any>(
    /** Encode an object of type [T] to a JSON String. */
    val serialize: (T) -> String,
    /** Decode a JSON String to an object of type [T]. */
    val deserialize: (String) -> T
) : ColumnType<T>(), JsonColumnMarker {
    override val usesBinaryFormat: Boolean = false

    override val needsBinaryFormatCast: Boolean = false

    override fun clone(): JsonColumnType<T> = JsonColumnType(serialize, deserialize).also {
        it.nullable = this.nullable
    }

    override fun sqlType(): String = currentDialect.dataTypeProvider.jsonType()

    @Suppress("UNCHECKED_CAST")
    override fun valueFromDB(value: Any): T {
        return when (value) {
            is String -> deserialize(value)
            is ByteArray -> deserialize(value.decodeToString())
            else -> value as? T ?: error("Unexpected value $value of type ${value::class.simpleName}")
        }
    }

    override fun parameterMarker(value: T?): String = when (currentDialect) {
        is H2Dialect if value != null -> "? FORMAT JSON"
        is PostgreSQLDialect -> {
            val castType = if (usesBinaryFormat) "jsonb" else "json"
            "?::$castType"
        }
        else -> {
            super.parameterMarker(value)
        }
    }

    override fun notNullValueToDB(value: T): Any = serialize(value)

    override fun nonNullValueToString(value: T): String {
        val raw = notNullValueToDB(value).toString()
        val escaped = escapeJsonSqlLiteral(raw)
        return when (currentDialect) {
            is H2Dialect -> "JSON '$escaped'"
            else -> "'$escaped'"
        }
    }

    internal fun escapeJsonSqlLiteral(rawJson: String): String {
        val isMysql = currentDialect is MysqlDialect
        var needsEscape = false
        for (i in rawJson.indices) {
            val c = rawJson[i]
            require(c != '\u0000') { "JSON SQL literal cannot contain NUL (\\u0000) character" }
            if (c == '\'' || (isMysql && (c == '\\' || c == '\r' || c == '\n'))) {
                needsEscape = true
            }
        }
        if (!needsEscape) return rawJson
        val sb = StringBuilder(rawJson.length + 8)
        for (i in rawJson.indices) {
            when (val c = rawJson[i]) {
                '\'' -> sb.append("''")
                '\\' -> if (isMysql) sb.append("\\\\") else sb.append(c)
                '\r' -> if (isMysql) sb.append("\\r") else sb.append(c)
                '\n' -> if (isMysql) sb.append("\\n") else sb.append(c)
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    override fun setParameter(stmt: PreparedStatementApi, index: Int, value: Any?) {
        val parameterValue = when (currentDialect) {
            is H2Dialect -> when (value) {
                null -> null
                is String -> value.encodeToByteArray()
                is ByteArray -> value
                else -> throw IllegalArgumentException(
                    "Expected JSON String parameter for H2, got ${value::class.simpleName}"
                )
            }
            else -> value
        }
        super.setParameter(stmt, index, parameterValue)
    }

    override fun readObject(rs: RowApi, index: Int): Any? {
        if (currentDialect is PostgreSQLDialect) return rs.getString(index)
        return super.readObject(rs, index)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false
        if (!super.equals(other)) return false
        other as JsonColumnType<*>
        return serialize == other.serialize && deserialize == other.deserialize
    }

    override fun hashCode(): Int {
        var result = super.hashCode()
        result = 31 * result + serialize.hashCode()
        result = 31 * result + deserialize.hashCode()
        return result
    }
}

/**
 * Creates a column, with the specified [name], for storing JSON data.
 *
 * **Note**: This column stores JSON either in non-binary text format or,
 * if the vendor only supports 1 format, the default JSON type format.
 * If JSON must be stored in binary format, and the vendor supports this, please use `jsonb()` instead.
 *
 * @param name Name of the column
 * @param serialize Function that encodes an object of type [T] to a JSON String
 * @param deserialize Function that decodes a JSON string to an object of type [T]
 */
fun <T : Any> Table.json(
    name: String,
    serialize: (T) -> String,
    deserialize: (String) -> T
): Column<T> =
    registerColumn(name, JsonColumnType(serialize, deserialize))

/**
 * Creates a column, with the specified [name], for storing JSON data.
 *
 * **Note**: This column stores JSON either in non-binary text format or,
 * if the vendor only supports 1 format, the default JSON type format.
 * If JSON must be stored in binary format, and the vendor supports this, please use `jsonb()` instead.
 *
 * @param name Name of the column
 * @param jsonConfig Configured instance of the `Json` class
 * @param kSerializer Serializer responsible for the representation of a serial form of type [T].
 * Defaults to a generic serializer for type [T]
 * @sample org.jetbrains.exposed.v1.json.JsonColumnKmpTest.testJsonSerializationRoundTrip
 */
inline fun <reified T : Any> Table.json(
    name: String,
    jsonConfig: Json,
    kSerializer: KSerializer<T> = serializer<T>()
): Column<T> =
    json(name, { jsonConfig.encodeToString(kSerializer, it) }, { jsonConfig.decodeFromString(kSerializer, it) })
