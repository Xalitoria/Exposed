package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first as flowFirst
import kotlinx.coroutines.flow.firstOrNull as flowFirstOrNull
import kotlinx.coroutines.flow.single as flowSingle
import kotlinx.coroutines.flow.singleOrNull as flowSingleOrNull
import kotlinx.coroutines.flow.toList as flowToList
import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.FieldSet
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Slice
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.targetTables
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import kotlin.time.Clock

/**
 * Pure Kotlin Multiplatform suspending SQL `SELECT` query implementing [Flow] of [ResultRow].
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
        limit = count
    }

    fun offset(start: Long): Query = apply {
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
        val tx = currentKmpTransaction()
        val sql = prepareSQL(tx, prepared = true)
        val argsList = arguments().firstOrNull() ?: emptyList()
        val ctx = StatementContext(this, argsList)
        tx.logAndNotifyBefore(ctx)

        val fieldIndex: Map<Expression<*>, Int> = set.realFields.toSet().mapIndexed { idx, expr -> expr to idx }.toMap()
        val conn = tx.connection()
        val stmt = conn.prepareStatement(sql, returnKeys = false)
        val start = Clock.System.now().toEpochMilliseconds()
        try {
            stmt.fillParameters(argsList)
            val result: ResultApi = stmt.executeQuery()
            val elapsed = Clock.System.now().toEpochMilliseconds() - start
            tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
            try {
                result.mapRows { row ->
                    ResultRow.create(row, fieldIndex)
                }.collect { resultRow ->
                    if (resultRow != null) {
                        collector.emit(resultRow)
                    }
                }
            } finally {
                result.close()
            }
        } catch (t: Throwable) {
            throw ExposedSQLException(t, listOf(ctx), tx)
        } finally {
            stmt.close()
        }
    }

    /** Returns the number of rows matching this query. */
    suspend fun count(): Long {
        val tx = currentKmpTransaction()
        val countQuery = copy().apply {
            count = true
        }
        val sql = countQuery.prepareSQL(tx, prepared = true)
        val argsList = countQuery.arguments().firstOrNull() ?: emptyList()
        val conn = tx.connection()
        val stmt = conn.prepareStatement(sql, returnKeys = false)
        return try {
            stmt.fillParameters(argsList)
            val result = stmt.executeQuery()
            try {
                val rows = result.mapRows { row -> row.getObject(1, Long::class) ?: 0L }.flowToList()
                rows.firstOrNull() ?: 0L
            } finally {
                result.close()
            }
        } catch (t: Throwable) {
            throw ExposedSQLException(t, listOf(StatementContext(countQuery, argsList)), tx)
        } finally {
            stmt.close()
        }
    }

    /** Returns `true` if this query returns no rows. */
    suspend fun empty(): Boolean = copy().apply { limit = 1 }.firstOrNull() == null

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
