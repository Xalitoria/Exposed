package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ColumnSet
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Slice
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.autoIncColumnType
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.isAutoInc
import org.jetbrains.exposed.v1.core.statements.BatchInsertStatement
import org.jetbrains.exposed.v1.core.statements.DeleteStatement
import org.jetbrains.exposed.v1.core.statements.InsertStatement
import org.jetbrains.exposed.v1.core.statements.ReturningStatement
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.UpsertBuilder
import org.jetbrains.exposed.v1.core.statements.UpsertStatement
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.time.TimeSource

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

private fun dialectSupportsReturning(tx: KmpTransaction): Boolean = when (tx.db.dialect) {
    is PostgreSQLDialect -> true
    is MariaDBDialect -> tx.db.version.covers(10, 5, 0)
    is SQLiteDialect -> tx.db.version.covers(3, 35, 0)
    else -> false
}

@OptIn(InternalApi::class)
private suspend fun <Key : Any> executeInsert(
    statement: InsertStatement<Key>,
    fetchGeneratedValues: Boolean = true
): InsertStatement<Key> {
    val tx = currentCoroutineKmpTransaction()
    val table = statement.table
    val useReturningDialect = dialectSupportsReturning(tx)

    val (finalSql, argsList, keyColumns, useReturning, argIndexToColumn) = withThreadLocalTransaction(tx) {
        val baseSql = statement.prepareSQL(tx, prepared = true)
        val preparedArgs = statement.arguments().firstOrNull()?.toList() ?: emptyList()
        val supplied = statement.arguments?.firstOrNull().orEmpty()
        val suppliedCols = supplied.map { it.first }.toSet()

        val argMap = if (fetchGeneratedValues) {
            HashMap<Int, Column<*>>(supplied.size).also { map ->
                var argOffset = 0
                for ((col, value) in supplied) {
                    if (value is Expression<*>) {
                        val qb = QueryBuilder(prepared = true)
                        qb.append(value)
                        argOffset += qb.args.size
                    } else {
                        map[argOffset] = col
                        argOffset++
                    }
                }
            }
        } else {
            emptyMap()
        }

        val autoIncCols = table.columns.filter { it.columnType.isAutoInc }
        val returningCols = if (!fetchGeneratedValues) {
            emptyList()
        } else if (useReturningDialect) {
            if (statement is UpsertStatement<*>) {
                table.columns
            } else {
                table.columns.filter { col ->
                    col.columnType.isAutoInc ||
                        col.isDatabaseGenerated() ||
                        (col.defaultValueInDb() != null && col !in suppliedCols) ||
                        (col in suppliedCols && supplied.firstOrNull { it.first == col }?.second is Expression<*>)
                }
            }
        } else {
            autoIncCols
        }

        val useRet = fetchGeneratedValues && returningCols.isNotEmpty() && useReturningDialect
        val returningColSet = if (useRet) returningCols.toSet() else emptySet()
        val effectiveArgMap = if (useRet && returningColSet.isNotEmpty()) {
            argMap.filterValues { it !in returningColSet }
        } else {
            argMap
        }
        val sql = if (useRet) {
            tx.db.dialect.functionProvider.returning(baseSql, returningCols, tx)
        } else {
            baseSql
        }
        InsertPlan(sql, preparedArgs, returningCols, useRet, effectiveArgMap)
    }

    val ctx = StatementContext(statement, argsList)
    tx.logAndNotifyBefore(ctx)

    val conn = tx.connection()
    val shouldRequestKeys = fetchGeneratedValues && keyColumns.isNotEmpty() && !useReturning
    val stmt = try {
        conn.prepareStatement(finalSql, returnKeys = shouldRequestKeys)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ExposedSQLException) {
        throw e
    } catch (e: SqlException) {
        throw ExposedSQLException(e, listOf(ctx), tx)
    }

    val start = TimeSource.Monotonic.markNow()
    try {
        tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
        // Convert each parameter via valueToDB once and reuse the exact bound DB value in generatedMap
        // so stateful/randomized transforms (e.g. encryption nonces) stay identical and ResultRow
        // runs valueFromDB exactly once.
        val generatedMap = linkedMapOf<Expression<*>, Any?>()
        withThreadLocalTransaction(tx) {
            var paramIndex = 0
            for ((colType, value) in argsList) {
                @Suppress("UNCHECKED_CAST")
                val typed = colType as IColumnType<Any>
                val dbValue = typed.valueToDB(value)
                typed.setParameter(stmt, paramIndex + 1, dbValue)
                argIndexToColumn[paramIndex]?.let { col ->
                    generatedMap[col] = dbValue
                }
                paramIndex++
            }
        }
        tx.notifyStatementPrepared(stmt)

        val count: Int
        if (useReturning) {
            val res = stmt.executeQuery()
            var rowCount = 0
            res.use { r ->
                r.mapRows { row ->
                    rowCount++
                    withThreadLocalTransaction(tx) {
                        keyColumns.forEachIndexed { idx, col ->
                            generatedMap[col] = col.columnType.readObject(row, idx + 1)
                        }
                    }
                }.toList()
            }
            count = rowCount
        } else {
            count = stmt.executeUpdate()
            if (shouldRequestKeys && count > 0) {
                stmt.generatedKeys()?.use { keysRes ->
                    keysRes.mapRows { row ->
                        withThreadLocalTransaction(tx) {
                            keyColumns.forEachIndexed { idx, col ->
                                generatedMap[col] = col.columnType.readObject(row, idx + 1)
                            }
                        }
                    }.toList()
                }
            }
        }

        val elapsed = start.elapsedNow().inWholeMilliseconds
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)

        statement.insertedCount = count
        statement.resultedValues = if (count > 0 && fetchGeneratedValues) {
            withThreadLocalTransaction(tx) {
                listOf(ResultRow.createAndFillValues(generatedMap))
            }
        } else {
            emptyList()
        }
        return statement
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

private data class InsertPlan(
    val sql: String,
    val args: List<Pair<IColumnType<*>, Any?>>,
    val keyColumns: List<Column<*>>,
    val useReturning: Boolean,
    val argIndexToColumn: Map<Int, Column<*>>
)

private class BatchReturnPlan(
    val returningCols: List<Column<*>>,
    val projectedReturningCols: List<Column<*>>,
    val projectedReturningSlots: IntArray,
    val useRet: Boolean,
    val hasNextVal: Boolean,
    val fieldIndex: Map<Expression<*>, Int>,
    val firstColSlots: IntArray,
    val returningColSlots: IntArray,
    val columnTypes: Array<IColumnType<*>?>
)

private class BatchChunkStatement(
    table: Table,
    private val sql: String,
    private val chunkArgs: List<Pair<IColumnType<*>, Any?>>
) : Statement<Int>(StatementType.INSERT, listOf(table)) {
    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String = sql
    override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = listOf(chunkArgs)
}

private const val MAX_BATCH_MULTI_ROW_PARAMS = 900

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

    val tx = currentCoroutineKmpTransaction()
    // Build and validate all rows through a single BatchInsertStatement
    val batchStmt = withThreadLocalTransaction(tx) {
        BatchInsertStatement(this, ignore, shouldReturnGeneratedValues).apply {
            for (item in items) {
                addBatch()
                body(item)
            }
            validateLastBatch()
        }
    }

    val allRowData = withThreadLocalTransaction(tx) { batchStmt.arguments.orEmpty() }
    if (allRowData.isEmpty()) return emptyList()

    // Fast paths when all rows share identical column/non-expression shapes.
    val firstCols = allRowData.first().map { it.first }
    val uniformSimple = allRowData.all { row ->
        row.size == firstCols.size &&
            row.indices.all { i -> row[i].first == firstCols[i] && row[i].second !is Expression<*> }
    }

    if (uniformSimple && !shouldReturnGeneratedValues) {
        val sampleInsert = withThreadLocalTransaction(tx) {
            InsertStatement<Number>(this, isIgnore = ignore).apply {
                for ((col, value) in allRowData.first()) {
                    @Suppress("UNCHECKED_CAST")
                    this[col as Column<Any?>] = value
                }
            }
        }
        val sql = withThreadLocalTransaction(tx) { sampleInsert.prepareSQL(tx, prepared = true) }
        val rowArgsList = allRowData.map { row -> row.map { (col, value) -> col.columnType to value } }
        val contexts = rowArgsList.map { args -> StatementContext(sampleInsert, args) }
        contexts.forEach { tx.logAndNotifyBefore(it) }

        val conn = tx.connection()
        val stmt = try {
            conn.prepareStatement(sql, returnKeys = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, contexts, tx)
        }
        val start = TimeSource.Monotonic.markNow()
        try {
            tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
            for (args in rowArgsList) {
                withThreadLocalTransaction(tx) {
                    stmt.fillParameters(args)
                }
                stmt.addBatch()
            }
            tx.notifyStatementPrepared(stmt)
            stmt.executeBatch()
            val elapsed = start.elapsedNow().inWholeMilliseconds
            tx.logAndNotifyAfter(contexts, stmt, elapsed)
            return emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, contexts, tx)
        } finally {
            withContext(NonCancellable) {
                runCatching { stmt.close() }
            }
        }
    }

    if (uniformSimple && shouldReturnGeneratedValues && !ignore) {
        val useReturningDialect = dialectSupportsReturning(tx)
        val batchPlan = withThreadLocalTransaction(tx) {
            val suppliedCols = firstCols.toSet()
            val returningCols = if (useReturningDialect) {
                columns.filter { col ->
                    col.columnType.isAutoInc ||
                        col.isDatabaseGenerated() ||
                        (col.defaultValueInDb() != null && col !in suppliedCols)
                }
            } else {
                columns.filter { it.columnType.isAutoInc }
            }
            val useRet = returningCols.isNotEmpty() && useReturningDialect
            val hasNextVal = autoIncColumn?.let { autoCol ->
                autoCol !in suppliedCols && autoCol.autoIncColumnType?.nextValExpression != null
            } == true

            val fieldIndex = LinkedHashMap<Expression<*>, Int>(firstCols.size + returningCols.size)
            val firstColSlots = IntArray(firstCols.size) { i ->
                val col = firstCols[i]
                fieldIndex[col] ?: fieldIndex.size.also { fieldIndex[col] = it }
            }
            val returningColSlots = IntArray(returningCols.size) { i ->
                val col = returningCols[i]
                fieldIndex[col] ?: fieldIndex.size.also { fieldIndex[col] = it }
            }
            val projectedReturningCols = if (useRet) (firstCols + returningCols).distinct() else emptyList()
            val projectedReturningSlots = IntArray(projectedReturningCols.size) { i ->
                fieldIndex.getValue(projectedReturningCols[i])
            }
            val columnTypes = ResultRow.columnTypesOf(fieldIndex)
            BatchReturnPlan(
                returningCols = returningCols,
                projectedReturningCols = projectedReturningCols,
                projectedReturningSlots = projectedReturningSlots,
                useRet = useRet,
                hasNextVal = hasNextVal,
                fieldIndex = fieldIndex,
                firstColSlots = firstColSlots,
                returningColSlots = returningColSlots,
                columnTypes = columnTypes
            )
        }
        val returningCols = batchPlan.returningCols
        val projectedReturningCols = batchPlan.projectedReturningCols
        val projectedReturningSlots = batchPlan.projectedReturningSlots
        val useRet = batchPlan.useRet
        val hasNextVal = batchPlan.hasNextVal
        val fieldIndex = batchPlan.fieldIndex
        val firstColSlots = batchPlan.firstColSlots
        val returningColSlots = batchPlan.returningColSlots
        val columnTypes = batchPlan.columnTypes
        val rowWidth = fieldIndex.size

        if (useRet && firstCols.isNotEmpty() && !hasNextVal) {
            val rowsPerChunk = (MAX_BATCH_MULTI_ROW_PARAMS / firstCols.size).coerceAtLeast(1)
            val results = ArrayList<ResultRow>(allRowData.size)
            val conn = tx.connection()
            var offset = 0
            while (offset < allRowData.size) {
                val end = minOf(offset + rowsPerChunk, allRowData.size)
                val chunk = allRowData.subList(offset, end)
                val (sql, chunkArgs) = withThreadLocalTransaction(tx) {
                    val qb = QueryBuilder(prepared = true)
                    qb.append("VALUES ")
                    chunk.forEachIndexed { rIdx, row ->
                        if (rIdx > 0) qb.append(", ")
                        qb.append('(')
                        row.forEachIndexed { cIdx, (col, value) ->
                            if (cIdx > 0) qb.append(", ")
                            qb.registerArgument(col, value)
                        }
                        qb.append(')')
                    }
                    val baseSql = tx.db.dialect.functionProvider.insertMultiRowValues(
                        ignore = false,
                        table = this@batchInsert,
                        columns = firstCols,
                        expr = qb.toString(),
                        valuesSize = chunk.size,
                        transaction = tx
                    )
                    tx.db.dialect.functionProvider.returning(baseSql, projectedReturningCols, tx) to qb.args
                }
                val ctx = StatementContext(BatchChunkStatement(this@batchInsert, sql, chunkArgs), chunkArgs)
                tx.logAndNotifyBefore(ctx)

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
                    tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
                    withThreadLocalTransaction(tx) {
                        var paramIndex = 0
                        for (rIdx in chunk.indices) {
                            val row = chunk[rIdx]
                            for (cIdx in row.indices) {
                                val (col, value) = row[cIdx]
                                @Suppress("UNCHECKED_CAST")
                                val typed = col.columnType as IColumnType<Any>
                                val dbValue = typed.valueToDB(value)
                                typed.setParameter(stmt, paramIndex + 1, dbValue)
                                paramIndex++
                            }
                        }
                    }
                    tx.notifyStatementPrepared(stmt)
                    val res = stmt.executeQuery()
                    val chunkRows = ArrayList<Array<Any?>>(chunk.size)
                    res.use { r ->
                        r.mapRows { row ->
                            val rowData = arrayOfNulls<Any?>(rowWidth)
                            withThreadLocalTransaction(tx) {
                                for (kIdx in projectedReturningCols.indices) {
                                    rowData[projectedReturningSlots[kIdx]] =
                                        projectedReturningCols[kIdx].columnType.readObject(row, kIdx + 1)
                                }
                            }
                            chunkRows.add(rowData)
                        }.toList()
                    }
                    val elapsed = start.elapsedNow().inWholeMilliseconds
                    tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
                    withThreadLocalTransaction(tx) {
                        for (rowData in chunkRows) {
                            results.add(ResultRow.createFromValues(fieldIndex, rowData, columnTypes))
                        }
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
                offset = end
            }
            return results
        } else if (!useRet) {
            val sampleInsert = withThreadLocalTransaction(tx) {
                InsertStatement<Number>(this, isIgnore = false).apply {
                    for ((col, value) in allRowData.first()) {
                        @Suppress("UNCHECKED_CAST")
                        this[col as Column<Any?>] = value
                    }
                }
            }
            val sql = withThreadLocalTransaction(tx) { sampleInsert.prepareSQL(tx, prepared = true) }
            val contexts = allRowData.map { row ->
                StatementContext(sampleInsert, row.map { (col, value) -> col.columnType to value })
            }
            contexts.forEach { tx.logAndNotifyBefore(it) }

            val shouldRequestKeys = returningCols.isNotEmpty()
            val conn = tx.connection()
            val stmt = try {
                conn.prepareStatement(sql, returnKeys = shouldRequestKeys)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, contexts, tx)
            }
            val start = TimeSource.Monotonic.markNow()
            try {
                tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
                val allData = Array(allRowData.size) { arrayOfNulls<Any?>(rowWidth) }
                for (rIdx in allRowData.indices) {
                    val row = allRowData[rIdx]
                    val rowData = allData[rIdx]
                    withThreadLocalTransaction(tx) {
                        for (cIdx in row.indices) {
                            val (col, value) = row[cIdx]
                            @Suppress("UNCHECKED_CAST")
                            val typed = col.columnType as IColumnType<Any>
                            val dbValue = typed.valueToDB(value)
                            typed.setParameter(stmt, cIdx + 1, dbValue)
                            rowData[firstColSlots[cIdx]] = dbValue
                        }
                    }
                    stmt.addBatch()
                }
                tx.notifyStatementPrepared(stmt)
                val counts = stmt.executeBatch()
                // Skip rows reported as unaffected (0) or EXECUTE_FAILED (-3, or any < -2);
                // keep positive counts and SUCCESS_NO_INFO (-2).
                fun isSkippedOrFailed(rIdx: Int): Boolean =
                    rIdx < counts.size && (counts[rIdx] == 0 || counts[rIdx] < -2)
                if (shouldRequestKeys) {
                    stmt.generatedKeys()?.use { keysRes ->
                        var rIdx = 0
                        keysRes.mapRows { row ->
                            while (rIdx < allData.size && isSkippedOrFailed(rIdx)) {
                                rIdx++
                            }
                            if (rIdx < allData.size) {
                                val target = allData[rIdx++]
                                withThreadLocalTransaction(tx) {
                                    for (kIdx in returningCols.indices) {
                                        target[returningColSlots[kIdx]] =
                                            returningCols[kIdx].columnType.readObject(row, kIdx + 1)
                                    }
                                }
                            }
                        }.toList()
                    }
                }
                val elapsed = start.elapsedNow().inWholeMilliseconds
                tx.logAndNotifyAfter(contexts, stmt, elapsed)
                return withThreadLocalTransaction(tx) {
                    buildList(allData.size) {
                        for (rIdx in allData.indices) {
                            if (!isSkippedOrFailed(rIdx)) {
                                add(ResultRow.createFromValues(fieldIndex, allData[rIdx], columnTypes))
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, contexts, tx)
            } finally {
                withContext(NonCancellable) {
                    runCatching { stmt.close() }
                }
            }
        }
    }

    val results = mutableListOf<ResultRow>()
    for (rowData in allRowData) {
        val singleStmt = withThreadLocalTransaction(tx) {
            InsertStatement<Number>(this, isIgnore = ignore).apply {
                for ((col, value) in rowData) {
                    if (value is Expression<*>) {
                        @Suppress("UNCHECKED_CAST")
                        update(col as Column<Any?>, value as Expression<Any?>)
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        this[col as Column<Any?>] = value
                    }
                }
            }
        }
        val executed = executeInsert(singleStmt, fetchGeneratedValues = shouldReturnGeneratedValues)
        if (shouldReturnGeneratedValues) {
            executed.resultedValues?.let { results.addAll(it) }
        }
    }
    return results
}

// --- UPDATE ---

/** Updates rows matching [where] and returns the number of affected rows. */
@OptIn(InternalApi::class)
suspend fun <T : Table> T.update(
    where: (() -> Op<Boolean>)? = null,
    limit: Int? = null,
    body: T.(UpdateStatement) -> Unit
): Int {
    limit?.let { require(it >= 0) { "LIMIT must be non-negative: $it" } }
    val tx = currentCoroutineKmpTransaction()
    val stmtObj = withThreadLocalTransaction(tx) {
        UpdateStatement(this, limit, where?.invoke()).apply {
            this@update.body(this)
        }
    }
    if (stmtObj.firstDataSet.isEmpty()) return 0

    val (sql, argsList) = withThreadLocalTransaction(tx) {
        stmtObj.prepareSQL(tx, prepared = true) to (stmtObj.arguments().firstOrNull() ?: emptyList())
    }
    val ctx = StatementContext(stmtObj, argsList)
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
        val count = stmt.executeUpdate()
        val elapsed = start.elapsedNow().inWholeMilliseconds
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        count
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
    val tx = currentCoroutineKmpTransaction()
    val stmtObj = withThreadLocalTransaction(tx) {
        UpsertStatement<Long>(
            table = this,
            keys = keys,
            onUpdateExclude = onUpdateExclude,
            where = where?.invoke()
        ).apply {
            onUpdate?.let { storeUpdateValues(it) }
            this@upsert.body(this)
        }
    }
    return executeInsert(stmtObj) as UpsertStatement<Long>
}

// --- DELETE ---

/** Deletes rows matching [op] and returns the number of deleted rows. */
@OptIn(InternalApi::class)
suspend fun <T : Table> T.deleteWhere(
    limit: Int? = null,
    op: T.() -> Op<Boolean>
): Int {
    limit?.let { require(it >= 0) { "LIMIT must be non-negative: $it" } }
    val tx = currentCoroutineKmpTransaction()
    val (stmtObj, sql, argsList) = withThreadLocalTransaction(tx) {
        val s = DeleteStatement(
            targetsSet = this,
            where = op(),
            isIgnore = false,
            limit = limit
        )
        Triple(s, s.prepareSQL(tx, prepared = true), s.arguments().firstOrNull() ?: emptyList())
    }
    val ctx = StatementContext(stmtObj, argsList)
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
        val count = stmt.executeUpdate()
        val elapsed = start.elapsedNow().inWholeMilliseconds
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        count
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

/** Deletes all rows in this [Table] and returns the number of deleted rows. */
@OptIn(InternalApi::class)
suspend fun Table.deleteAll(): Int {
    val tx = currentCoroutineKmpTransaction()
    val (stmtObj, sql) = withThreadLocalTransaction(tx) {
        val s = DeleteStatement(targetsSet = this, where = null)
        s to s.prepareSQL(tx, prepared = true)
    }
    val ctx = StatementContext(stmtObj, emptyList())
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
        tx.notifyStatementPrepared(stmt)
        val count = stmt.executeUpdate()
        val elapsed = start.elapsedNow().inWholeMilliseconds
        tx.logAndNotifyAfter(listOf(ctx), stmt, elapsed)
        count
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

// --- RETURNING ---

/**
 * Creates a cold [Flow] that inserts a row when collected and streams the [returning] expressions as [ResultRow]s.
 * Note: Because this returns a cold [Flow], the INSERT executes each time the flow is collected.
 */
fun <T : Table> T.insertReturning(
    returning: List<Expression<*>> = columns,
    ignoreErrors: Boolean = false,
    body: T.(InsertStatement<Number>) -> Unit
): Flow<ResultRow> {
    require(returning.isNotEmpty()) { "RETURNING clause requires at least one expression" }
    return executeReturning {
        val insertStmt = InsertStatement<Number>(this, isIgnore = ignoreErrors).apply { this@insertReturning.body(this) }
        val unrolled = unrollExpressions(this, returning)
        require(unrolled.isNotEmpty()) { "RETURNING clause requires at least one expression" }
        ReturningStatement(this, unrolled, insertStmt)
    }
}

/**
 * Creates a cold [Flow] that updates rows matching [where] when collected and streams the [returning] expressions.
 * Note: Because this returns a cold [Flow], the UPDATE executes each time the flow is collected.
 */
@OptIn(InternalApi::class)
fun <T : Table> T.updateReturning(
    returning: List<Expression<*>> = columns,
    where: (() -> Op<Boolean>)? = null,
    body: T.(UpdateStatement) -> Unit
): Flow<ResultRow> {
    require(returning.isNotEmpty()) { "RETURNING clause requires at least one expression" }
    return executeReturning {
        val updateStmt = UpdateStatement(this, null, where?.invoke()).apply {
            this@updateReturning.body(this)
        }
        if (updateStmt.firstDataSet.isEmpty()) return@executeReturning null
        val unrolled = unrollExpressions(this, returning)
        require(unrolled.isNotEmpty()) { "RETURNING clause requires at least one expression" }
        ReturningStatement(this, unrolled, updateStmt)
    }
}

/**
 * Creates a cold [Flow] that deletes rows matching [where] when collected and streams the [returning] expressions.
 * Note: Because this returns a cold [Flow], the DELETE executes each time the flow is collected.
 */
fun <T : Table> T.deleteReturning(
    returning: List<Expression<*>> = columns,
    where: (() -> Op<Boolean>)? = null
): Flow<ResultRow> {
    require(returning.isNotEmpty()) { "RETURNING clause requires at least one expression" }
    return executeReturning {
        val deleteStmt = DeleteStatement(this, where?.invoke())
        val unrolled = unrollExpressions(this, returning)
        require(unrolled.isNotEmpty()) { "RETURNING clause requires at least one expression" }
        ReturningStatement(this, unrolled, deleteStmt)
    }
}

private fun unrollExpressions(table: Table, expressions: List<Expression<*>>): List<Expression<*>> =
    Slice(table, expressions).realFields

@OptIn(InternalApi::class)
private fun executeReturning(buildStatement: () -> ReturningStatement?): Flow<ResultRow> = flow {
    val tx = currentCoroutineKmpTransaction()
    val returningStatement = withThreadLocalTransaction(tx) { buildStatement() } ?: return@flow
    require(returningStatement.returningExpressions.isNotEmpty()) {
        "RETURNING clause requires at least one expression"
    }
    val (sql, argsList) = withThreadLocalTransaction(tx) {
        val mainSql = returningStatement.mainStatement.prepareSQL(tx, prepared = true)
        val mainArgs = returningStatement.mainStatement.arguments().firstOrNull()?.toList() ?: emptyList()
        val retBuilder = QueryBuilder(prepared = true)
        returningStatement.returningExpressions.forEachIndexed { idx, expr ->
            if (idx > 0) retBuilder.append(", ")
            retBuilder.append(expr)
        }
        val combinedSql = tx.db.dialect.functionProvider.returning(mainSql, returningStatement.returningExpressions, tx)
        // Combine mainStatement parameters with any bound parameters in returningExpressions
        combinedSql to (mainArgs + retBuilder.args)
    }
    val ctx = StatementContext(returningStatement, argsList)
    tx.logAndNotifyBefore(ctx)

    val mapping = withThreadLocalTransaction(tx) {
        buildExpressionColumnMapping(returningStatement.returningExpressions)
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
        val result = try {
            tx.queryTimeout?.let { stmt.queryTimeoutSeconds = it }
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
                // Track inEmit so emit() exceptions (including AbortFlowException from
                // first/firstOrNull/take and user exceptions) propagate intact, while streaming
                // cursor fetch SqlExceptions are wrapped in ExposedSQLException.
                res.mapRows { row ->
                    withThreadLocalTransaction(tx) {
                        mapping.createResultRow(row)
                    }
                }.collect { r ->
                    if (r != null) {
                        inEmit = true
                        emit(r)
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
