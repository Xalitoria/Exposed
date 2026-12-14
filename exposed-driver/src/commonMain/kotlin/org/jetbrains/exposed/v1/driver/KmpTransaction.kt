package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.CompositeSqlLogger
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.transactions.currentTransactionOrNull
import org.jetbrains.exposed.v1.core.transactions.suspend.TransactionContextElementKeyRef
import org.jetbrains.exposed.v1.core.transactions.suspend.TransactionCoroutineContext
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.driver.spi.DriverSavepoint
import org.jetbrains.exposed.v1.driver.spi.IsolationLevel
import org.jetbrains.exposed.v1.driver.spi.SqlConnection
import org.jetbrains.exposed.v1.driver.spi.SqlPreparedStatement
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.time.Clock

/**
 * Pure Kotlin Multiplatform suspending transaction backed by [SqlConnection].
 */
class KmpTransaction(
    override val db: KmpDatabase,
    override val transactionManager: KmpTransactionManager,
    val isolationLevel: IsolationLevel,
    override val readOnly: Boolean,
    override val outerTransaction: KmpTransaction? = null
) : Transaction() {

    private val connMutex = Mutex()
    private var _connection: SqlConnection? = null
    private var savepoint: DriverSavepoint? = null
    private var transactionStarted: Boolean = false
    private var isClosed: Boolean = false
    private val interceptors = mutableListOf<StatementInterceptor>()
    private val beforeCommitHooks = mutableListOf<suspend (KmpTransaction) -> Unit>()
    private val afterCommitHooks = mutableListOf<suspend (KmpTransaction) -> Unit>()
    private val afterRollbackHooks = mutableListOf<suspend (KmpTransaction) -> Unit>()
    private val compositeLogger = CompositeSqlLogger()

    init {
        compositeLogger.addLogger(db.config.sqlLogger)
    }

    /** Returns the active [SqlConnection], acquiring and starting a transaction lazily if needed. */
    suspend fun connection(): SqlConnection = connMutex.withLock {
        check(!isClosed) { "Transaction $transactionId is already closed" }
        outerTransaction?.let { outer ->
            val outerConn = outer.connection()
            if (!transactionStarted && db.useNestedTransactions) {
                try {
                    savepoint = outerConn.setSavepoint("exposed_sp_${transactionId.replace("-", "")}")
                    transactionStarted = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SqlException) {
                    throw ExposedSQLException(e, emptyList(), this)
                }
            }
            return@withLock outerConn
        }
        val existing = _connection
        if (existing != null) {
            if (!transactionStarted) {
                try {
                    existing.beginTransaction(isolationLevel, readOnly)
                    transactionStarted = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SqlException) {
                    throw ExposedSQLException(e, emptyList(), this)
                }
            }
            return@withLock existing
        }
        val conn = try {
            db.driver.openConnection()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, emptyList(), this)
        }
        try {
            conn.beginTransaction(isolationLevel, readOnly)
            _connection = conn
            transactionStarted = true
            return@withLock conn
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { db.driver.discardConnection(conn) }
            }
            if (t is CancellationException) throw t
            if (t is SqlException) throw ExposedSQLException(t, emptyList(), this)
            throw t
        }
    }

    fun registerInterceptor(interceptor: StatementInterceptor) {
        interceptors.add(interceptor)
    }

    fun unregisterInterceptor(interceptor: StatementInterceptor) {
        interceptors.remove(interceptor)
    }

    /** Registers a suspending hook executed inside [commit] prior to DB commit (e.g. DAO dirty flush). */
    fun registerBeforeCommitHook(hook: suspend (KmpTransaction) -> Unit) {
        beforeCommitHooks.add(hook)
    }

    /** Registers a suspending hook executed after DB commit completes. */
    fun registerAfterCommitHook(hook: suspend (KmpTransaction) -> Unit) {
        afterCommitHooks.add(hook)
    }

    /** Registers a suspending hook executed after DB rollback completes. */
    fun registerAfterRollbackHook(hook: suspend (KmpTransaction) -> Unit) {
        afterRollbackHooks.add(hook)
    }

    override fun addLogger(vararg logger: SqlLogger): CompositeSqlLogger {
        logger.forEach { compositeLogger.addLogger(it) }
        return compositeLogger
    }

    internal fun logAndNotifyBefore(context: StatementContext) {
        interceptors.toList().forEach { it.beforeExecution(this, context) }
    }

    internal fun notifyStatementPrepared(stmt: SqlPreparedStatement) {
        interceptors.toList().forEach { it.afterStatementPrepared(this, stmt) }
    }

    @OptIn(InternalApi::class)
    internal fun logAndNotifyAfter(
        contexts: List<StatementContext>,
        stmt: SqlPreparedStatement,
        elapsedMs: Long
    ) {
        statementCount += contexts.size
        duration += elapsedMs
        withThreadLocalTransaction(this) {
            contexts.forEach { ctx ->
                compositeLogger.log(ctx, this)
                val warnThreshold = warnLongQueriesDuration
                if (warnThreshold != null && elapsedMs >= warnThreshold) {
                    exposedLogger.warn("Long query ($elapsedMs ms >= $warnThreshold ms): ${ctx.sql(this)}")
                }
                if (debug) {
                    val sql = ctx.sql(this)
                    statements.append(elapsedMs).append("ms: ").append(sql).append('\n')
                    val (cnt, time) = statementStats[sql] ?: (0 to 0L)
                    statementStats[sql] = (cnt + 1) to (time + elapsedMs)
                }
            }
            interceptors.toList().forEach { it.afterExecution(this, contexts, stmt) }
        }
    }

    internal fun recordRawExecution(sql: String, elapsedMs: Long) {
        statementCount++
        duration += elapsedMs
        val warnThreshold = warnLongQueriesDuration
        if (warnThreshold != null && elapsedMs >= warnThreshold) {
            exposedLogger.warn("Long query ($elapsedMs ms >= $warnThreshold ms): $sql")
        }
        if (debug) {
            statements.append(elapsedMs).append("ms: ").append(sql).append('\n')
            val (cnt, time) = statementStats[sql] ?: (0 to 0L)
            statementStats[sql] = (cnt + 1) to (time + elapsedMs)
        }
    }

    /** Executes raw SQL without parameters and returns affected row count. */
    suspend fun exec(sql: String): Int {
        val conn = connection()
        val start = Clock.System.now().toEpochMilliseconds()
        return try {
            val count = conn.execute(sql)
            val elapsed = Clock.System.now().toEpochMilliseconds() - start
            recordRawExecution(sql, elapsed)
            count
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw ExposedSQLException(t, emptyList(), this)
        }
    }

    /** Executes raw parameterized SQL query and transforms each row with [transform]. */
    suspend fun <T> exec(
        sql: String,
        args: Iterable<Pair<IColumnType<*>, Any?>> = emptyList(),
        transform: (RowApi) -> T
    ): List<T> {
        val conn = connection()
        val stmt = try {
            conn.prepareStatement(sql, returnKeys = false)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw ExposedSQLException(t, emptyList(), this)
        }
        val start = Clock.System.now().toEpochMilliseconds()
        return try {
            queryTimeout?.let { stmt.queryTimeoutSeconds = it }
            stmt.fillParameters(args)
            notifyStatementPrepared(stmt)
            val result = stmt.executeQuery()
            val elapsed = Clock.System.now().toEpochMilliseconds() - start
            recordRawExecution(sql, elapsed)
            try {
                buildList {
                    result.mapRows { row -> add(transform(row)) }.collect()
                }
            } finally {
                result.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            throw ExposedSQLException(t, emptyList(), this)
        } finally {
            withContext(NonCancellable) {
                runCatching { stmt.close() }
            }
        }
    }

    /** Commits the current transaction (or releases the nested savepoint). */
    suspend fun commit() {
        if (isClosed) return
        // Execute suspending pre-commit hooks (e.g., DAO dirty entity flush) before checking transactionStarted
        for (hook in beforeCommitHooks.toList()) {
            hook(this)
        }
        if (!transactionStarted || isClosed) {
            for (hook in afterCommitHooks.toList()) {
                hook(this)
            }
            return
        }
        interceptors.toList().forEach { it.beforeCommit(this) }
        val sp = savepoint
        try {
            if (outerTransaction != null) {
                if (sp != null) {
                    outerTransaction.connection().releaseSavepoint(sp)
                    savepoint = null
                }
            } else {
                _connection?.commit()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, emptyList(), this)
        }
        transactionStarted = false
        interceptors.toList().forEach { it.afterCommit(this) }
        for (hook in afterCommitHooks.toList()) {
            hook(this)
        }
    }

    /** Rolls back the current transaction (or rolls back to and releases the nested savepoint). */
    suspend fun rollback() {
        if (isClosed) return
        if (transactionStarted) {
            interceptors.toList().forEach { it.beforeRollback(this) }
            val sp = savepoint
            if (outerTransaction != null) {
                if (sp != null) {
                    val outerConn = outerTransaction.connection()
                    try {
                        outerConn.rollbackToSavepoint(sp)
                    } finally {
                        savepoint = null
                        runCatching { outerConn.releaseSavepoint(sp) }
                    }
                }
            } else {
                _connection?.rollback()
            }
            transactionStarted = false
            interceptors.toList().forEach { it.afterRollback(this) }
        }
        for (hook in afterRollbackHooks.toList()) {
            runCatching { hook(this) }
        }
    }

    internal suspend fun close() = withContext(NonCancellable) {
        connMutex.withLock {
            if (isClosed) return@withLock
            isClosed = true
            val conn = _connection
            _connection = null
            if (conn != null && outerTransaction == null) {
                if (transactionStarted || conn.isInTransaction) {
                    db.driver.discardConnection(conn)
                } else {
                    db.driver.releaseConnection(conn)
                }
            }
        }
    }
}

/** Returns the active [KmpTransaction] in the current synchronous thread/turn context. */
@OptIn(InternalApi::class)
fun currentKmpTransaction(): KmpTransaction =
    currentTransaction() as? KmpTransaction
        ?: error("Current transaction is not a KmpTransaction")

/** Returns the active [KmpTransaction] in the current synchronous thread/turn context, or `null`. */
@OptIn(InternalApi::class)
fun currentKmpTransactionOrNull(): KmpTransaction? =
    currentTransactionOrNull() as? KmpTransaction

/** Returns the active [KmpTransaction] from the current coroutine context or thread-local stack. */
@OptIn(InternalApi::class)
suspend fun currentCoroutineKmpTransaction(): KmpTransaction =
    currentCoroutineKmpTransactionOrNull()
        ?: error("No KmpTransaction in context.")

/** Returns the active [KmpTransaction] from the current coroutine context or thread-local stack, or `null`. */
@OptIn(InternalApi::class)
suspend fun currentCoroutineKmpTransactionOrNull(): KmpTransaction? =
    (currentCoroutineContext()[TransactionContextElementKeyRef]?.transaction as? KmpTransaction)
        ?: currentKmpTransactionOrNull()

private fun findOuterForDatabase(start: KmpTransaction?, targetDb: KmpDatabase): KmpTransaction? {
    var cursor = start
    while (cursor != null) {
        if (cursor.db == targetDb) return cursor
        cursor = cursor.outerTransaction
    }
    return null
}

private fun computeRetryDelayMs(attempt: Int, minDelay: Long, maxDelay: Long): Long {
    val lo = minDelay.coerceAtLeast(0L)
    val hi = maxDelay.coerceAtLeast(lo)
    if (hi == 0L) return 0L
    if (lo == hi) return lo
    val shift = (attempt - 1).coerceIn(0, 16)
    val base = if (lo > 0L) lo else 10L
    val exp = base shl shift
    return exp.coerceIn(lo, hi)
}

/**
 * Executes [statement] inside a suspending database transaction on [db] (or the primary registered database).
 *
 * Automatically commits on normal completion, rolls back on exception or cancellation (under [NonCancellable]),
 * propagates the transaction cleanly across coroutine thread hops and concurrent coroutines on all KMP targets,
 * and supports nested transactions via savepoints when `DatabaseConfig.useNestedTransactions` is enabled.
 */
@OptIn(InternalApi::class)
suspend fun <T> suspendTransaction(
    db: KmpDatabase? = null,
    transactionIsolation: IsolationLevel? = null,
    readOnly: Boolean? = null,
    statement: suspend KmpTransaction.() -> T
): T {
    val targetDb = db ?: KmpTransactionManager.primaryDatabase()
        ?: error("No KmpDatabase registered. Call KmpDatabase.connect(driver) first.")
    val manager = KmpTransactionManager.managerFor(targetDb)
    val outer = findOuterForDatabase(currentCoroutineKmpTransactionOrNull(), targetDb)
    val isolation = transactionIsolation ?: IsolationLevel.fromCode(manager.defaultIsolationLevel)
    val isReadOnly = readOnly ?: manager.defaultReadOnly

    if (outer != null && !targetDb.useNestedTransactions) {
        return withContext(TransactionCoroutineContext(outer, currentCoroutineContext())) {
            outer.statement()
        }
    }

    val maxAttempts = if (outer != null) 1 else manager.defaultMaxAttempts
    require(maxAttempts >= 1) { "defaultMaxAttempts must be >= 1, got $maxAttempts" }
    var attempt = 0
    var lastError: Throwable? = null

    while (attempt < maxAttempts) {
        attempt++
        val tx = KmpTransaction(
            db = targetDb,
            transactionManager = manager,
            isolationLevel = isolation,
            readOnly = isReadOnly,
            outerTransaction = outer
        )
        val txContext = TransactionCoroutineContext(tx, currentCoroutineContext())
        var succeeded = false
        try {
            val result = withContext(txContext) {
                val res = tx.statement()
                tx.commit()
                res
            }
            succeeded = true
            return result
        } catch (t: Throwable) {
            lastError = t
            withContext(NonCancellable + TransactionCoroutineContext(tx, currentCoroutineContext())) {
                try {
                    tx.rollback()
                } catch (rollbackErr: Throwable) {
                    t.addSuppressed(rollbackErr)
                    exposedLogger.warn("Failed to rollback transaction ${tx.transactionId}", rollbackErr)
                }
            }
            if (t is CancellationException) {
                throw t
            }
            if (attempt >= maxAttempts || t !is ExposedSQLException) {
                throw t
            }
            val delayMs = computeRetryDelayMs(attempt, manager.defaultMinRetryDelay, manager.defaultMaxRetryDelay)
            if (delayMs > 0L) {
                delay(delayMs)
            }
        } finally {
            try {
                tx.close()
            } catch (closeErr: Throwable) {
                if (lastError != null) {
                    lastError.addSuppressed(closeErr)
                } else if (succeeded) {
                    throw closeErr
                } else {
                    exposedLogger.warn("Failed to close transaction ${tx.transactionId}", closeErr)
                }
            }
        }
    }

    throw lastError ?: IllegalStateException("Transaction failed after $maxAttempts attempts")
}
