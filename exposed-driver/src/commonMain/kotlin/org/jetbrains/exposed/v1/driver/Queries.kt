package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Slice
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.isAutoInc
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.statements.BatchInsertStatement
import org.jetbrains.exposed.v1.core.statements.DeleteStatement
import org.jetbrains.exposed.v1.core.statements.InsertStatement
import org.jetbrains.exposed.v1.core.statements.ReturningStatement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.UpsertBuilder
import org.jetbrains.exposed.v1.core.statements.UpsertStatement
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import kotlin.time.Clock

// --- SELECT ---

/** Creates a [Query] selecting all columns from this [ColumnSet]. */
fun ColumnSet.selectAll(): Query = Query(this, null)

/** Creates a [Query] selecting the given [columns] from this [ColumnSet]. */
fun ColumnSet.select(columns: List<Expression<*>>): Query = Query(Slice(this, columns), null)

/** Creates a [Query] selecting the given [columns] from this [ColumnSet]. */
fun ColumnSet.select(column: Expression<*>, vararg columns: Expression<*>): Query =
    Query(Slice(this, listOf(column) + columns), null)

// --- INSERT ---

/** Inserts a new row into this [Table] and returns the executed [InsertStatement]. */
@OptIn(InternalApi::class)
suspend fun <T : Table> T.insert(
    body: T.(InsertStatement<Number>) -> Unit
): InsertStatement<Number> = executeInsert(InsertStatement<Number>(this, isIgnore = false).apply { body(this) })

/** Inserts a new row into this [IdTable] and returns the generated or supplied [EntityID]. */
@OptIn(InternalApi::class)
suspend fun <ID : Any, T : IdTable<ID>> T.insertAndGetId(
    body: T.(InsertStatement<EntityID<ID>>) -> Unit
): EntityID<ID> {
    val stmt = executeInsert(InsertStatement<EntityID<ID>>(this, isIgnore = false).apply { body(this) })
    return stmt[id]
}

/** Inserts a new row, ignoring constraint violations if supported by the dialect. */
@OptIn(InternalApi::class)
suspend fun <T : Table> T.insertIgnore(
    body: T.(UpdateBuilder<*>) -> Unit
): InsertStatement<Long> = executeInsert(InsertStatement<Long>(this, isIgnore = true).apply { body(this) })

/** Inserts a new row ignoring constraint violations and returns the [EntityID] if inserted, or `null`. */
@OptIn(InternalApi::class)
suspend fun <ID : Any, T : IdTable<ID>> T.insertIgnoreAndGetId(
    body: T.(UpdateBuilder<*>) -> Unit
): EntityID<ID>? {
    val stmt = executeInsert(InsertStatement<EntityID<ID>>(this, isIgnore = true).apply { body(this) })
    return if (stmt.insertedCount > 0) stmt.getOrNull(id) else null
}

@OptIn(InternalApi::class)
private suspend fun <Key : Any> executeInsert(statement: InsertStatement<Key>): InsertStatement<Key> {
    val tx = currentKmpTransaction()
    val table = statement.table
    val autoIncColumns = table.columns.filter { it.columnType.isAutoInc }
    val shouldReturnKeys = autoIncColumns.isNotEmpty()
    val baseSql = statement.prepareSQL(tx, prepared = true)
    val argsList = statement.arguments().firstOrNull() ?: emptyList()
    val ctx = StatementContext(statement, argsList)
    tx.logAndNotifyBefore(ctx)

    val useReturning = shouldReturnKeys && tx.db.dialect !is SQLiteDialect && tx.db.dialect.supportsOnlyIdentifiersInGeneratedKeys.not()
    val finalSql = if (useReturning) {
        tx.db.dialect.functionProvider.returning(baseSql, autoIncColumns, tx)
    } else {
        baseSql
    }

    val conn = tx.connection()
    val stmt = conn.prepareStatement(finalSql, returnKeys = shouldReturnKeys && !useReturning)
    val start = Clock.System.now().toEpochMilliseconds()
    try {
        stmt.fillParameters(argsList)
        val generatedMap = linkedMapOf<Expression<*>, Any?>()
        statement.arguments?.firstOrNull()?.forEach { (col, value) ->
            generatedMap[col] = value
        }

        val count: Int
        if (useReturning) {
            val res = stmt.executeQuery()
            var rowCount = 0
            try {
                val fieldIndex: Map<Expression<*>, Int> = autoIncColumns.mapIndexed { idx, c -> (c as Expression<*>) to idx }.toMap()
                res.mapRows { row ->
                    rowCount++
                    val r = ResultRow.create(row, fieldIndex)
                    autoIncColumns.forEach { col ->
                        generatedMap[col] = r[col]
                    }
                }.toList()
            } finally {
                res.close()
            }
            count = rowCount
        } else {
            count = stmt.executeUpdate()
            if (shouldReturnKeys && count > 0) {
                stmt.generatedKeys()?.use { keysRes ->
                    val fieldIndex: Map<Expression<*>, Int> = autoIncColumns.mapIndexed { idx, c -> (c as Expression<*>) to idx }.toMap()
                    keysRes.mapRows { row ->
                        val r = ResultRow.create(row, fieldIndex)
                        autoIncColumns.forEach { col ->
                            generatedMap[col] = r[col]
                        }
                    }.toList()
                }
            }
        }

        val elapsed = Clock.System.now().toEpochMilliseconds() - start
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)

        statement.insertedCount = count
        statement.resultedValues = if (count > 0) {
            listOf(ResultRow.createAndFillValues(generatedMap))
        } else {
            emptyList()
        }
        return statement
    } catch (t: Throwable) {
        throw ExposedSQLException(t, listOf(ctx), tx)
    } finally {
        stmt.close()
    }
}

// --- BATCH INSERT ---

/** Inserts multiple rows for each element in [data] and returns the resulting [ResultRow]s. */
@OptIn(InternalApi::class)
suspend fun <T : Table, E> T.batchInsert(
    data: Iterable<E>,
    ignore: Boolean = false,
    shouldReturnGeneratedValues: Boolean = true,
    body: BatchInsertStatement.(E) -> Unit
): List<ResultRow> {
    val items = data.toList()
    if (items.isEmpty()) return emptyList()

    val results = mutableListOf<ResultRow>()
    for (item in items) {
        val singleStmt = InsertStatement<Number>(this, isIgnore = ignore)
        val batchShim = BatchInsertStatement(this, ignore, shouldReturnGeneratedValues)
        batchShim.addBatch()
        batchShim.body(item)
        val rowData = batchShim.arguments?.firstOrNull().orEmpty()
        for ((col, value) in rowData) {
            @Suppress("UNCHECKED_CAST")
            singleStmt[col as Column<Any?>] = value
        }
        val executed = executeInsert(singleStmt)
        if (shouldReturnGeneratedValues) {
            executed.resultedValues?.let { results.addAll(it) }
        }
    }
    return results
}

// --- UPDATE ---

/** Updates rows matching [where] and returns the number of affected rows. */
suspend fun <T : Table> T.update(
    where: (() -> Op<Boolean>)? = null,
    limit: Int? = null,
    body: T.(UpdateStatement) -> Unit
): Int {
    val tx = currentKmpTransaction()
    val stmtObj = UpdateStatement(this, limit, where?.invoke()).apply {
        this@update.body(this)
    }
    val sql = stmtObj.prepareSQL(tx, prepared = true)
    val argsList = stmtObj.arguments().firstOrNull() ?: emptyList()
    val ctx = StatementContext(stmtObj, argsList)
    tx.logAndNotifyBefore(ctx)

    val conn = tx.connection()
    val stmt = conn.prepareStatement(sql, returnKeys = false)
    val start = Clock.System.now().toEpochMilliseconds()
    return try {
        stmt.fillParameters(argsList)
        val count = stmt.executeUpdate()
        val elapsed = Clock.System.now().toEpochMilliseconds() - start
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        count
    } catch (t: Throwable) {
        throw ExposedSQLException(t, listOf(ctx), tx)
    } finally {
        stmt.close()
    }
}

// --- UPSERT ---

/** Inserts a new row or updates the existing row on conflict. */
@OptIn(InternalApi::class)
suspend fun <T : Table> T.upsert(
    vararg keys: Column<*>,
    onUpdate: (UpsertBuilder.(UpdateStatement) -> Unit)? = null,
    onUpdateExclude: List<Column<*>>? = null,
    where: (() -> Op<Boolean>)? = null,
    body: T.(UpsertStatement<Long>) -> Unit
): UpsertStatement<Long> {
    val stmtObj = UpsertStatement<Long>(
        table = this,
        keys = keys,
        onUpdateExclude = onUpdateExclude,
        where = where?.invoke()
    ).apply {
        onUpdate?.let { storeUpdateValues(it) }
        this@upsert.body(this)
    }
    return executeInsert(stmtObj) as UpsertStatement<Long>
}

// --- DELETE ---

/** Deletes rows matching [op] and returns the number of deleted rows. */
suspend fun <T : Table> T.deleteWhere(
    limit: Int? = null,
    op: T.() -> Op<Boolean>
): Int {
    val tx = currentKmpTransaction()
    val stmtObj = DeleteStatement(
        targetsSet = this,
        where = op(),
        isIgnore = false,
        limit = limit
    )
    val sql = stmtObj.prepareSQL(tx, prepared = true)
    val argsList = stmtObj.arguments().firstOrNull() ?: emptyList()
    val ctx = StatementContext(stmtObj, argsList)
    tx.logAndNotifyBefore(ctx)

    val conn = tx.connection()
    val stmt = conn.prepareStatement(sql, returnKeys = false)
    val start = Clock.System.now().toEpochMilliseconds()
    return try {
        stmt.fillParameters(argsList)
        val count = stmt.executeUpdate()
        val elapsed = Clock.System.now().toEpochMilliseconds() - start
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        count
    } catch (t: Throwable) {
        throw ExposedSQLException(t, listOf(ctx), tx)
    } finally {
        stmt.close()
    }
}

/** Deletes all rows in this [Table] and returns the number of deleted rows. */
suspend fun Table.deleteAll(): Int {
    val tx = currentKmpTransaction()
    val stmtObj = DeleteStatement(targetsSet = this, where = null)
    val sql = stmtObj.prepareSQL(tx, prepared = true)
    val ctx = StatementContext(stmtObj, emptyList())
    tx.logAndNotifyBefore(ctx)

    val conn = tx.connection()
    val stmt = conn.prepareStatement(sql, returnKeys = false)
    val start = Clock.System.now().toEpochMilliseconds()
    return try {
        val count = stmt.executeUpdate()
        val elapsed = Clock.System.now().toEpochMilliseconds() - start
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        count
    } catch (t: Throwable) {
        throw ExposedSQLException(t, listOf(ctx), tx)
    } finally {
        stmt.close()
    }
}

// --- RETURNING ---

/** Inserts a row and streams the [returning] expressions as a [Flow] of [ResultRow]. */
fun <T : Table> T.insertReturning(
    returning: List<Expression<*>> = columns,
    ignoreErrors: Boolean = false,
    body: T.(InsertStatement<Number>) -> Unit
): Flow<ResultRow> {
    val insertStmt = InsertStatement<Number>(this, isIgnore = ignoreErrors).apply { this@insertReturning.body(this) }
    return executeReturning(ReturningStatement(this, returning, insertStmt))
}

/** Updates rows matching [where] and streams the [returning] expressions as a [Flow] of [ResultRow]. */
fun <T : Table> T.updateReturning(
    returning: List<Expression<*>> = columns,
    where: (() -> Op<Boolean>)? = null,
    body: T.(UpdateStatement) -> Unit
): Flow<ResultRow> {
    val updateStmt = UpdateStatement(this, null, where?.invoke()).apply {
        this@updateReturning.body(this)
    }
    return executeReturning(ReturningStatement(this, returning, updateStmt))
}

/** Deletes rows matching [where] and streams the [returning] expressions as a [Flow] of [ResultRow]. */
fun <T : Table> T.deleteReturning(
    returning: List<Expression<*>> = columns,
    where: (() -> Op<Boolean>)? = null
): Flow<ResultRow> {
    val deleteStmt = DeleteStatement(this, where?.invoke())
    return executeReturning(ReturningStatement(this, returning, deleteStmt))
}

private fun executeReturning(returningStatement: ReturningStatement): Flow<ResultRow> = flow {
    val tx = currentKmpTransaction()
    val sql = returningStatement.prepareSQL(tx, prepared = true)
    val argsList = returningStatement.arguments().firstOrNull() ?: emptyList()
    val ctx = StatementContext(returningStatement, argsList)
    tx.logAndNotifyBefore(ctx)

    val fieldIndex: Map<Expression<*>, Int> = returningStatement.returningExpressions.mapIndexed { idx, expr -> expr to idx }.toMap()
    val conn = tx.connection()
    val stmt = conn.prepareStatement(sql, returnKeys = false)
    val start = Clock.System.now().toEpochMilliseconds()
    try {
        stmt.fillParameters(argsList)
        val result = stmt.executeQuery()
        val elapsed = Clock.System.now().toEpochMilliseconds() - start
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        try {
            result.mapRows { row -> ResultRow.create(row, fieldIndex) }.collect { r ->
                if (r != null) emit(r)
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
