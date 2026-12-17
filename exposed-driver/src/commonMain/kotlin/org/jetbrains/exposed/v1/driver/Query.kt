package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first as flowFirst
import kotlinx.coroutines.flow.firstOrNull as flowFirstOrNull
import kotlinx.coroutines.flow.single as flowSingle
import kotlinx.coroutines.flow.singleOrNull as flowSingleOrNull
import kotlinx.coroutines.flow.toList as flowToList
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.FieldSet
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IExpressionAlias
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Slice
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.alias
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.targetTables
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import org.jetbrains.exposed.v1.exceptions.UnsupportedByDialectException
import kotlin.time.TimeSource

/**
 * Pure Kotlin Multiplatform suspending SQL `SELECT` query implementing a cold [Flow] of [ResultRow].
 *
 * **Mutability**: Builder methods (such as [where], [andWhere], [orWhere], [orderBy], [limit],
 * [offset], [forUpdate], [adjustSelect], and [adjustWhere]) mutate this instance in place and are
 * not thread-safe. Call [copy] before branching a query or sharing it across coroutines.
 *
 * **Cold execution**: Constructing a [Query] does not touch the database. Every terminal collection
 * (including [collect], [toList], [first], [firstOrNull], [single], [singleOrNull], [count], and
 * [empty]) re-executes the SQL statement against the active coroutine [KmpTransaction].
 */
open class Query(
    set: FieldSet,
    where: Op<Boolean>?
) : AbstractQuery<Query>(set.source.targetTables()), Flow<ResultRow> {

    final override var set: FieldSet = set
        private set

    init {
        this.where = where
    }

    fun adjustSelect(body: ColumnSet.() -> List<Expression<*>>): Query = apply {
        set = Slice(set.source, set.source.body())
    }

    fun adjustWhere(body: (Op<Boolean>?) -> Op<Boolean>?): Query = apply {
        where = body(where)
    }

    fun where(predicate: () -> Op<Boolean>): Query = apply {
        check(where == null) { "WHERE clause is already defined. Use andWhere, orWhere, or adjustWhere instead." }
        where = predicate()
    }

    fun andWhere(andPart: () -> Op<Boolean>): Query = adjustWhere { old ->
        val expr = andPart()
        if (old == null) expr else old and expr
    }

    fun orWhere(orPart: () -> Op<Boolean>): Query = adjustWhere { old ->
        val expr = orPart()
        if (old == null) expr else old or expr
    }

    fun orderBy(column: Expression<*>, order: SortOrder = SortOrder.ASC): Query = orderBy(column to order)

    fun orderBy(vararg order: Pair<Expression<*>, SortOrder>): Query = apply {
        (orderByExpressions as MutableList).addAll(order)
    }

    fun limit(count: Int): Query = apply {
        require(count >= 0) { "LIMIT count must be non-negative: $count" }
        limit = count
    }

    fun offset(start: Long): Query = apply {
        require(start >= 0L) { "OFFSET must be non-negative: $start" }
        offset = start
    }

    fun forUpdate(option: ForUpdateOption = ForUpdateOption.ForUpdate): Query = apply {
        forUpdate = option
    }

    fun copy(): Query = Query(set, where).also { copy ->
        copyTo(copy)
    }

    @OptIn(InternalApi::class)
    override suspend fun collect(collector: FlowCollector<ResultRow>) {
        val tx = currentCoroutineKmpTransaction()
        if (isForUpdate() && !tx.db.supportsSelectForUpdate) {
            throw UnsupportedByDialectException(
                "FOR UPDATE is not supported by ${tx.db.dialect.name}",
                tx.db.dialect
            )
        }

        val (sql, argsList) = withThreadLocalTransaction(tx) {
            val qb = QueryBuilder(prepared = true)
            val rendered = prepareSQL(qb)
            rendered to qb.args
        }
        val ctx = StatementContext(this, argsList)
        tx.logAndNotifyBefore(ctx)

        val mapping = withThreadLocalTransaction(tx) {
            buildExpressionColumnMapping(set.realFields)
        }
        val conn = tx.connection()
        val stmt = try {
            conn.prepareStatement(sql, returnKeys = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, listOf(ctx), tx)
        }

        val start = TimeSource.Monotonic.markNow()
        try {
            val result: ResultApi = try {
                tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
                (fetchSize ?: tx.db.defaultFetchSize)?.let { stmt.fetchSize = it }
                withThreadLocalTransaction(tx) {
                    stmt.fillParameters(argsList)
                }
                tx.notifyStatementPrepared(stmt)
                stmt.executeQuery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, listOf(ctx), tx)
            }

            val elapsed = start.elapsedNow().inWholeMilliseconds
            tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)

            var inEmit = false
            try {
                result.use { res ->
                    // Track inEmit so collector.emit exceptions (including AbortFlowException
                    // from first/firstOrNull/empty/singleOrNull/take and user exceptions) propagate
                    // intact, while streaming cursor fetch SqlExceptions are wrapped in ExposedSQLException.
                    res.mapRows { row ->
                        withThreadLocalTransaction(tx) {
                            mapping.createResultRow(row)
                        }
                    }.collect { resultRow ->
                        if (resultRow != null) {
                            inEmit = true
                            collector.emit(resultRow)
                            inEmit = false
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                if (inEmit) throw e
                throw ExposedSQLException(e, listOf(ctx), tx)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { stmt.close() }
            }
        }
    }

    /** Returns the number of rows matching this query (honoring DISTINCT, GROUP BY, HAVING, LIMIT, and OFFSET). */
    @OptIn(InternalApi::class)
    suspend fun count(): Long {
        val tx = currentCoroutineKmpTransaction()
        val needsSubquery = distinct || distinctOn != null || groupedByColumns.isNotEmpty() || having != null || limit != null || offset > 0L
        val countQuery = copy().apply {
            forUpdate = null
            if (!needsSubquery) {
                count = true
            } else {
                if (limit == null && offset == 0L) {
                    (orderByExpressions as MutableList).clear()
                }
                val realFields = set.realFields
                val fieldKeys = realFields.map { expr ->
                    when (expr) {
                        is IExpressionAlias<*> -> expr.alias.trim('"', '`', '[', ']').lowercase()
                        is Column<*> -> expr.name.trim('"', '`', '[', ']').lowercase()
                        else -> null
                    }
                }
                val seenCheck = HashSet<String>(realFields.size)
                val needsAliasing = fieldKeys.any { key -> key == null || !seenCheck.add(key) }
                if (needsAliasing) {
                    val reserved = fieldKeys.filterNotNullTo(HashSet(realFields.size))
                    val emitted = HashSet<String>(realFields.size)
                    var suffix = 0
                    fun nextUniqueAlias(): String {
                        while (true) {
                            val candidate = "_exposed_count_col_${suffix++}"
                            if (reserved.add(candidate)) {
                                emitted.add(candidate)
                                return candidate
                            }
                        }
                    }
                    val uniqueFields = realFields.mapIndexed { idx, expr ->
                        val key = fieldKeys[idx]
                        when {
                            key != null && emitted.add(key) -> expr
                            expr is IExpressionAlias<*> -> expr.delegate.alias(nextUniqueAlias())
                            else -> expr.alias(nextUniqueAlias())
                        }
                    }
                    adjustSelect { uniqueFields }
                }
            }
        }

        val (sql, argsList) = withThreadLocalTransaction(tx) {
            val qb = QueryBuilder(prepared = true)
            val innerSql = countQuery.prepareSQL(qb)
            val finalSql = if (needsSubquery) {
                val dialect = tx.db.dialect
                val omitAs = dialect is OracleDialect ||
                    (dialect is H2Dialect && dialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle)
                if (omitAs) {
                    "SELECT COUNT(*) FROM ($innerSql) _exposed_count_subquery"
                } else {
                    "SELECT COUNT(*) FROM ($innerSql) AS _exposed_count_subquery"
                }
            } else {
                innerSql
            }
            finalSql to qb.args
        }
        val ctx = StatementContext(countQuery, argsList)
        tx.logAndNotifyBefore(ctx)

        val conn = tx.connection()
        val stmt = try {
            conn.prepareStatement(sql, returnKeys = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, listOf(ctx), tx)
        }
        val start = TimeSource.Monotonic.markNow()
        return try {
            tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
            withThreadLocalTransaction(tx) {
                stmt.fillParameters(argsList)
            }
            tx.notifyStatementPrepared(stmt)
            val result = stmt.executeQuery()
            val elapsed = start.elapsedNow().inWholeMilliseconds
            tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
            result.use { res ->
                val rows = res.mapRows { row -> row.getObject(1, Long::class) ?: 0L }.flowToList()
                rows.firstOrNull() ?: 0L
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, listOf(ctx), tx)
        } finally {
            withContext(NonCancellable) {
                runCatching { stmt.close() }
            }
        }
    }

    /** Returns `true` if this query returns no rows. */
    suspend fun empty(): Boolean {
        if (limit == 0) return true
        return copy().apply {
            limit = 1
            forUpdate = null
        }.firstOrNull() == null
    }

    /** Executes this query and collects all rows into a [List]. */
    suspend fun toList(): List<ResultRow> = (this as Flow<ResultRow>).flowToList()

    /** Executes this query and returns the single result row. */
    suspend fun single(): ResultRow = (this as Flow<ResultRow>).flowSingle()

    /** Executes this query and returns the single result row, or `null` if empty. */
    suspend fun singleOrNull(): ResultRow? = (this as Flow<ResultRow>).flowSingleOrNull()

    /** Executes this query and returns the first result row. */
    suspend fun first(): ResultRow = (this as Flow<ResultRow>).flowFirst()

    /** Executes this query and returns the first result row, or `null` if empty. */
    suspend fun firstOrNull(): ResultRow? = (this as Flow<ResultRow>).flowFirstOrNull()
}

/**
 * Maps distinct selected/returned expressions to dense [ResultRow] slots alongside their exact 1-based SQL
 * column positions, preventing column-shift bugs when expressions appear multiple times in a projection.
 */
internal class ExpressionColumnMapping(
    val fieldIndex: Map<Expression<*>, Int>,
    private val columnTypes: Array<IColumnType<*>?>,
    private val exprColumnTypes: Array<ExpressionWithColumnType<*>?>,
    private val sqlPositions: IntArray
) {
    @OptIn(InternalApi::class)
    fun createResultRow(row: RowApi): ResultRow {
        val size = sqlPositions.size
        val data = arrayOfNulls<Any?>(size)
        for (i in 0 until size) {
            val sqlIndex = sqlPositions[i]
            val exprWithType = exprColumnTypes[i]
            data[i] = if (exprWithType != null) {
                exprWithType.columnType.readObject(row, sqlIndex)
            } else {
                row.getObject(sqlIndex)
            }
        }
        return ResultRow.createFromValues(fieldIndex, data, columnTypes)
    }
}

@OptIn(InternalApi::class)
internal fun buildExpressionColumnMapping(expressions: List<Expression<*>>): ExpressionColumnMapping {
    val fieldIndex = LinkedHashMap<Expression<*>, Int>(expressions.size)
    val distinctExprs = ArrayList<Expression<*>>(expressions.size)
    val sqlPositions = ArrayList<Int>(expressions.size)
    expressions.forEachIndexed { idx, expr ->
        if (expr !in fieldIndex) {
            fieldIndex[expr] = distinctExprs.size
            distinctExprs.add(expr)
            sqlPositions.add(idx + 1)
        }
    }
    val columnTypes = ResultRow.columnTypesOf(fieldIndex)
    val exprColumnTypes = Array<ExpressionWithColumnType<*>?>(distinctExprs.size) { i ->
        distinctExprs[i] as? ExpressionWithColumnType<*>
    }
    return ExpressionColumnMapping(fieldIndex, columnTypes, exprColumnTypes, sqlPositions.toIntArray())
}
