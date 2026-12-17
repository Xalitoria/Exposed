// INVISIBLE_REFERENCE is required solely for kotlin.internal.LowPriorityInOverloadResolution on the 1-type-arg
// castToJson<T>() overload below so 0-type-arg castToJson() stays unambiguous when an expected nullable return type
// is present, preserving the receiver's existing serializer.
// Kotlin 2.5 migration note: if Kotlin 2.5 disallows suppressing INVISIBLE_REFERENCE, replace this annotation (e.g.,
// by renaming the 1-type-arg overload or adopting a supported public overload-resolution mechanism).
@file:Suppress("INVISIBLE_REFERENCE", "MatchingDeclarationName")

package org.jetbrains.exposed.v1.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.Function
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import kotlin.internal.LowPriorityInOverloadResolution
import kotlin.jvm.JvmName

@PublishedApi
internal object UnresolvedJsonScalarColumnType : ColumnType<Any>() {
    override fun sqlType(): String = error("UnresolvedJsonScalarColumnType must never be used directly")
    override fun valueFromDB(value: Any): Any? = error("UnresolvedJsonScalarColumnType must never be used directly")
    override fun clone(): IColumnType<Any> = this
}

@PublishedApi
internal fun requireJsonColumnType(columnType: IColumnType<*>) {
    val unwrapped = (columnType as? ColumnWithTransform<*, *>)?.originalColumnType ?: columnType
    require(unwrapped is JsonColumnMarker) {
        "JSON extract requires a JSON or JSONB column expression, got ${unwrapped::class.simpleName}"
    }
}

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
    init {
        requireJsonColumnType(jsonType)
    }

    override fun toQueryBuilder(queryBuilder: QueryBuilder) =
        currentDialect.functionProvider.jsonExtract(expression, path = path, toScalar, jsonType, queryBuilder)
}

// Extension Functions

/**
 * Returns the extracted data from a JSON object at the specified [path], either as a JSON representation or as a scalar value.
 *
 * Returns a nullable [Extract] because SQL JSON extraction returns `NULL` when [path] does not match
 * or resolves to JSON `null`. The receiver must be backed by a JSON or JSONB column type (implementing
 * [JsonColumnMarker], after unwrapping any [ColumnWithTransform]).
 *
 * @param path String(s) representing JSON path/keys that match fields to be extracted.
 * On dialects using JSONPath syntax (e.g. SQLite, MySQL, SQL Server, Oracle), omitting [path] selects the root
 * context item `'$'`. **Note (PostgreSQL):** PostgreSQL's `json_extract_path` / `jsonb_extract_path` interprets
 * `'$'` as a literal object key rather than the root document, so pass explicit key/index segments on PostgreSQL
 * (or select the column directly for the root value).
 * @param toScalar If `true`, the extracted result is a scalar or text value; otherwise, it is decoded as JSON via [jsonConfig].
 * @param jsonConfig Custom [Json] configuration used when decoding non-scalar JSON values (defaults to [Json]).
 * @throws IllegalArgumentException if [this] expression does not have a JSON/JSONB column type.
 * @sample org.jetbrains.exposed.v1.json.AuditRemediationJsonTest.testJsonExtractNullSafetyAndQuotesRoundTrip
 */
inline fun <reified T : Any> ExpressionWithColumnType<*>.extract(
    vararg path: String,
    toScalar: Boolean = true,
    jsonConfig: Json = Json
): Extract<T?> {
    requireJsonColumnType(this.columnType)
    @OptIn(InternalApi::class)
    val resolvedType: IColumnType<T> = if (toScalar) {
        val candidate = resolveColumnType<T>(T::class, defaultType = UnresolvedJsonScalarColumnType)
        if ((candidate as IColumnType<*>) === UnresolvedJsonScalarColumnType) {
            val kSerializer = serializer<T>()
            JsonColumnType(
                { jsonConfig.encodeToString(kSerializer, it) },
                { jsonConfig.decodeFromString(kSerializer, it) }
            )
        } else {
            candidate.clone()
        }
    } else {
        val kSerializer = serializer<T>()
        JsonColumnType(
            { jsonConfig.encodeToString(kSerializer, it) },
            { jsonConfig.decodeFromString(kSerializer, it) }
        )
    }
    resolvedType.nullable = true
    return Extract(this, path = path, toScalar, this.columnType, resolvedType)
}

/**
 * Specifies a casting of the calling expression's data type to the non-binary JSON data type. This is useful when it may be
 * necessary to cast a JSONB column or expression to JSON, but some dialects also support casting text types as well.
 *
 * @param jsonConfig Optional [Json] configuration used to encode and decode [T]. When `null` (the default) and the
 * receiver is already backed by a [JsonColumnType], its existing serializer and deserializer are reused; when non-null
 * (or when the receiver is not a [JsonColumnType]), a fresh [JsonColumnType] is built using [jsonConfig] (defaulting
 * to [Json]) and `serializer<T>()`.
 * @return An expression with a non-binary [JsonColumnType] preserving the nullability of the receiver.
 * @see org.jetbrains.exposed.v1.core.castTo
 */
@JvmName("castToJsonReceiverType")
inline fun <reified T : Any, E : T?> ExpressionWithColumnType<E>.castToJson(
    jsonConfig: Json? = null
): CastToJson<E> {
    @Suppress("UNCHECKED_CAST")
    val existing = if (jsonConfig == null) this.columnType as? JsonColumnType<T> else null
    val nonBinaryType = if (existing != null) {
        JsonColumnType(existing.serialize, existing.deserialize)
    } else {
        val effectiveJson = jsonConfig ?: Json
        val kSerializer = serializer<T>()
        JsonColumnType(
            { effectiveJson.encodeToString(kSerializer, it) },
            { effectiveJson.decodeFromString(kSerializer, it) }
        )
    }
    nonBinaryType.nullable = this.columnType.nullable
    @Suppress("UNCHECKED_CAST")
    return CastToJson(this, nonBinaryType as IColumnType<E & Any>)
}

/**
 * Specifies a casting of the calling expression's data type to the non-binary JSON data type for a target type [T].
 *
 * **Note:** Always constructs a fresh [JsonColumnType] using `serializer<T>()` and [jsonConfig], dropping any custom
 * serializer or deserializer previously attached to the receiver column (even when [T] matches the receiver's element
 * type). Omit the explicit type argument and leave `jsonConfig = null` to reuse the receiver's serializer via the
 * sibling overload. Returns a nullable [CastToJson] because the star-projected receiver may be nullable, while
 * propagating `this.columnType.nullable` onto the underlying [JsonColumnType].
 *
 * @return An expression with a non-binary [JsonColumnType] that handles [T] in JSON format.
 * @see org.jetbrains.exposed.v1.core.castTo
 */
@LowPriorityInOverloadResolution
inline fun <reified T : Any> ExpressionWithColumnType<*>.castToJson(
    jsonConfig: Json = Json
): CastToJson<T?> {
    val kSerializer = serializer<T>()
    val nonBinaryType = JsonColumnType(
        { jsonConfig.encodeToString(kSerializer, it) },
        { jsonConfig.decodeFromString(kSerializer, it) }
    )
    nonBinaryType.nullable = this.columnType.nullable
    return CastToJson(this, nonBinaryType)
}
