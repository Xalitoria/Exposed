package org.jetbrains.exposed.v1.json

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.vendors.currentDialect

// Operator Classes

/**
 * Represents an SQL operator that checks whether a [candidate] expression is contained within a JSON [target].
 */
class Contains(
    /** The JSON expression being searched. */
    val target: Expression<*>,
    /** The expression being searched for in [target]. */
    val candidate: Expression<*>,
    /** An optional String representing JSON path/keys that match specific fields to search for [candidate]. */
    val path: String?,
    /** The column type of [target] to check, if casting to JSONB is required. */
    val jsonType: IColumnType<*>
) : Op<Boolean>(), ComplexExpression {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) =
        currentDialect.functionProvider.jsonContains(target, candidate, path, jsonType, queryBuilder)
}

/**
 * Represents an SQL operator that checks whether data exists within a JSON [expression] at the specified [path].
 */
class Exists(
    /** The JSON expression being checked. */
    val expression: Expression<*>,
    /** The array of Strings representing JSON path/keys that match fields to check for existing data. */
    vararg val path: String,
    /** An optional String representing any vendor-specific clause or argument. */
    val optional: String?,
    /** The column type of [expression] to check, if casting to JSONB is required. */
    val jsonType: IColumnType<*>
) : Op<Boolean>(), ComplexExpression {
    override fun toQueryBuilder(queryBuilder: QueryBuilder) =
        currentDialect.functionProvider.jsonExists(expression, path = path, optional, jsonType, queryBuilder)
}

// Extension Functions

/**
 * Checks whether a [candidate] expression is contained within [this] JSON expression.
 *
 * @param candidate Expression to search for in [this] JSON expression.
 * @param path String representing JSON path/keys that match specific fields to search for [candidate].
 * **Note:** Optional [path] argument is not supported by all vendors; please check the documentation.
 * It is bound as a query parameter, so it is treated as data and must be passed as is, without being escaped on the
 * client side.
 */
fun ExpressionWithColumnType<*>.contains(candidate: Expression<*>, path: String? = null): Contains =
    Contains(this, candidate, path, columnType)

/**
 * Checks whether a [candidate] value is contained within [this] JSON expression.
 *
 * The [candidate] is wrapped using [this] expression's column type (so `json<String>` columns serialize `String`
 * candidates as JSON strings). To pass a pre-encoded raw JSON fragment string instead, wrap it with `stringParam(...)`
 * and call the [contains] overload accepting an [Expression].
 *
 * @param candidate Value to search for in [this] JSON expression.
 * @param path String representing JSON path/keys that match specific fields to search for [candidate].
 * **Note:** Optional [path] argument is not supported by all vendors; please check the documentation.
 * It is bound as a query parameter, so it is treated as data and must be passed as is, without being escaped on the
 * client side.
 */
fun <T> ExpressionWithColumnType<T>.contains(candidate: T, path: String? = null): Contains =
    Contains(this, wrap(candidate), path, columnType)

/**
 * Checks whether data exists within [this] JSON expression at the specified [path].
 *
 * @param path String(s) representing JSON path/keys that match fields to check for existing data.
 * If none are provided, the root context item `'$'` will be used by default.
 * **Note:** Multiple [path] arguments are not supported by all vendors; please check the documentation.
 * It is bound as a query parameter, except on Oracle, where it is written into the statement as a string literal with
 * its single quotes escaped, because Oracle requires a JSON path to be a literal. Either way it is treated as data, so
 * it must be passed as is, without being escaped on the client side.
 * @param optional String representing any optional vendor-specific clause or argument.
 * **Note:** [optional] function arguments are not supported by all vendors; please check the documentation.
 * It is bound as a query parameter on PostgreSQL, and must be either `one` or `all` on MySQL and MariaDB. On Oracle it
 * is emitted as an SQL clause (not a bound parameter) and validated against an allowlist of `ON ERROR` / `ON EMPTY`
 * clauses (`ERROR`, `TRUE`, or `FALSE`, at most one `ON ERROR` followed by at most one `ON EMPTY`, separated by ASCII
 * spaces or tabs); invalid clauses are rejected, though callers should still pass only fixed, trusted clause strings.
 */
fun ExpressionWithColumnType<*>.exists(vararg path: String, optional: String? = null): Exists =
    Exists(this, path = path, optional, columnType)
