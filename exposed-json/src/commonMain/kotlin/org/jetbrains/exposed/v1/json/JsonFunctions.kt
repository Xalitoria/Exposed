@file:Suppress("INVISIBLE_REFERENCE", "MatchingDeclarationName")

package org.jetbrains.exposed.v1.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.Function
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import kotlin.internal.LowPriorityInOverloadResolution
import kotlin.jvm.JvmName

// Function Classes

/**
 * Represents an SQL function that returns extracted data from a JSON object at the specified [path],
 * either as a JSON representation or as a scalar value.
 */
class Extract<T>(
    /** The expression from which to extract JSON subcomponents matched by [path]. */
    val expression: Expression<*>,
    /** Array of Strings representing JSON path/keys that match fields to be extracted. */
    vararg val path: String,
    /** Whether the extracted result should be a scalar or text value; if `false`, result will be a JSON object. */
    val toScalar: Boolean,
    /** The column type of [expression] to check, if casting to JSONB is required. */
    val jsonType: IColumnType<*>,
    columnType: IColumnType<T & Any>
) : Function<T>(columnType) {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) =
        currentDialect.functionProvider.jsonExtract(expression, path = path, toScalar, jsonType, queryBuilder)
}

// Extension Functions

/**
 * Returns the extracted data from a JSON object at the specified [path], either as a JSON representation or as a scalar value.
 *
 * Returns a nullable [Extract] because SQL JSON extraction returns `NULL` when [path] does not match
 * or resolves to JSON `null`.
 *
 * @param path String(s) representing JSON path/keys that match fields to be extracted.
 * If none are provided, the root context item `'$'` will be used by default.
 * @param toScalar If `true`, the extracted result is a scalar or text value; otherwise, it is decoded as JSON via [jsonConfig].
 * @param jsonConfig Custom [Json] configuration used when decoding non-scalar JSON values (defaults to [Json]).
 * @sample org.jetbrains.exposed.v1.json.JsonColumnTests.testJsonExtractWithArrays
 */
inline fun <reified T : Any> ExpressionWithColumnType<*>.extract(
    vararg path: String,
    toScalar: Boolean = true,
    jsonConfig: Json = Json
): Extract<T?> {
    val jsonFallback = JsonColumnType<T>(
        { jsonConfig.encodeToString(serializer<T>(), it) },
        { jsonConfig.decodeFromString(serializer<T>(), it) }
    )
    @OptIn(InternalApi::class)
    val resolvedType: IColumnType<T> = if (toScalar) {
        resolveColumnType(T::class, defaultType = jsonFallback).clone()
    } else {
        jsonFallback
    }
    resolvedType.nullable = true
    return Extract(this, path = path, toScalar, this.columnType, resolvedType)
}

/**
 * Specifies a casting of the calling expression's data type to the non-binary JSON data type. This is useful when it may be
 * necessary to cast a JSONB column or expression to JSON, but some dialects also support casting text types as well.
 *
 * @return An expression with a non-binary [JsonColumnType] preserving the nullability of the receiver.
 * @see org.jetbrains.exposed.v1.core.castTo
 */
@JvmName("castToJsonReceiverType")
inline fun <reified T : Any, E : T?> ExpressionWithColumnType<E>.castToJson(
    jsonConfig: Json = Json
): CastToJson<E> {
    @Suppress("UNCHECKED_CAST")
    val existing = this.columnType as? JsonColumnType<T>
    val nonBinaryType = if (existing != null) {
        JsonColumnType(existing.serialize, existing.deserialize)
    } else {
        JsonColumnType(
            { jsonConfig.encodeToString(serializer<T>(), it) },
            { jsonConfig.decodeFromString(serializer<T>(), it) }
        )
    }
    nonBinaryType.nullable = this.columnType.nullable
    @Suppress("UNCHECKED_CAST")
    return CastToJson(this, nonBinaryType as IColumnType<E & Any>)
}

/**
 * Specifies a casting of the calling expression's data type to the non-binary JSON data type for a target type [T].
 *
 * @return An expression with a non-binary [JsonColumnType] that can handle the type specified by parameter [T] in JSON format.
 * @see org.jetbrains.exposed.v1.core.castTo
 */
@LowPriorityInOverloadResolution
inline fun <reified T : Any> ExpressionWithColumnType<*>.castToJson(
    jsonConfig: Json = Json
): CastToJson<T> {
    @Suppress("UNCHECKED_CAST")
    val existing = this.columnType as? JsonColumnType<T>
    val nonBinaryType = if (existing != null) {
        JsonColumnType(existing.serialize, existing.deserialize)
    } else {
        JsonColumnType(
            { jsonConfig.encodeToString(serializer<T>(), it) },
            { jsonConfig.decodeFromString(serializer<T>(), it) }
        )
    }
    nonBinaryType.nullable = this.columnType.nullable
    return CastToJson(this, nonBinaryType)
}
