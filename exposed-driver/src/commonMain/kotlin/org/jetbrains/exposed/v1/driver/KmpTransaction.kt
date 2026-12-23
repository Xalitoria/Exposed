package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.CompositeSqlLogger
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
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
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Pure Kotlin Multiplatform suspending transaction backed by [SqlConnection].
 *
 * Instances are created and managed by [suspendTransaction] (the constructor is `internal` so
 * connection acquisition, rollback, and close lifecycles cannot be bypassed).
 *
 * - **Concurrency**: A single [KmpTransaction] represents one underlying database connection and is
 *   intended for sequential use within its owning coroutine. State transitions in [connection],
 *   [commit], [rollback], and [close] are guarded by an internal mutex, and interceptor/hook
 *   registrations are synchronized via a lock. Registered hooks execute *outside* the connection
 *   mutex so they may safely invoke [connection] (e.g., to flush dirty DAO entities) without
 *   deadlocking.
 * - **Nested transactions**: When `DatabaseConfig.useNestedTransactions` is `true`, nested
 *   [suspendTransaction] calls on the same [KmpDatabase] create a child [KmpTransaction] backed by
 *   a savepoint on [outerTransaction]. When `false`, nested calls reuse the outer transaction.
 * - **Retries**: Automatic retries are performed only by top-level [suspendTransaction] calls and
 *   only when an [ExposedSQLException] is thrown (wrapping driver-level [SqlException]s). User
 *   callback exceptions, non-SQL exceptions, [Error]s, and [CancellationException] are never
 *   wrapped or retried.
 */
@OptIn(InternalApi::class)
class KmpTransaction internal constructor(
    override val db: KmpDatabase,
    override val transactionManager: KmpTransactionManager,
    val isolationLevel: IsolationLevel,
    override val readOnly: Boolean,
    override val outerTransaction: KmpTransaction? = null
) : Transaction() {

    private val connMutex = Mutex()
    private val hooksLock = PlatformLock()
    private var _connection: SqlConnection? = null
    private var savepoint: DriverSavepoint? = null
    private var transactionStarted: Boolean = false
    internal var committed: Boolean = false
        private set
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
                    committed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ExposedSQLException) {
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
                    committed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ExposedSQLException) {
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
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, emptyList(), this)
        }
        try {
            conn.beginTransaction(isolationLevel, readOnly)
            _connection = conn
            transactionStarted = true
            committed = false
            return@withLock conn
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { db.driver.discardConnection(conn) }
            }
            if (t is CancellationException) throw t
            if (t is ExposedSQLException) throw t
            if (t is SqlException) throw ExposedSQLException(t, emptyList(), this)
            throw t
        }
    }

    fun registerInterceptor(interceptor: StatementInterceptor) {
        hooksLock.withLock { interceptors.add(interceptor) }
    }

    fun unregisterInterceptor(interceptor: StatementInterceptor) {
        hooksLock.withLock { interceptors.remove(interceptor) }
    }

    /** Registers a suspending hook executed inside [commit] prior to DB commit (e.g. DAO dirty flush). */
    fun registerBeforeCommitHook(hook: suspend (KmpTransaction) -> Unit) {
        hooksLock.withLock { beforeCommitHooks.add(hook) }
    }

    /** Registers a suspending hook executed after DB commit completes. */
    fun registerAfterCommitHook(hook: suspend (KmpTransaction) -> Unit) {
        hooksLock.withLock { afterCommitHooks.add(hook) }
    }

    /** Registers a suspending hook executed after DB rollback completes. */
    fun registerAfterRollbackHook(hook: suspend (KmpTransaction) -> Unit) {
        hooksLock.withLock { afterRollbackHooks.add(hook) }
    }

    private fun snapshotInterceptors(): List<StatementInterceptor> =
        hooksLock.withLock { interceptors.toList() }

    private fun snapshotBeforeCommitHooks(): List<suspend (KmpTransaction) -> Unit> =
        hooksLock.withLock { beforeCommitHooks.toList() }

    private fun snapshotAfterCommitHooks(): List<suspend (KmpTransaction) -> Unit> =
        hooksLock.withLock { afterCommitHooks.toList() }

    private fun snapshotAfterRollbackHooks(): List<suspend (KmpTransaction) -> Unit> =
        hooksLock.withLock { afterRollbackHooks.toList() }

    override fun addLogger(vararg logger: SqlLogger): CompositeSqlLogger {
        logger.forEach { compositeLogger.addLogger(it) }
        return compositeLogger
    }

    internal fun logAndNotifyBefore(context: StatementContext) {
        withThreadLocalTransaction(this) {
            snapshotInterceptors().forEach { it.beforeExecution(this, context) }
        }
    }

    internal fun notifyStatementPrepared(stmt: SqlPreparedStatement) {
        withThreadLocalTransaction(this) {
            snapshotInterceptors().forEach { it.afterStatementPrepared(this, stmt) }
        }
    }

    internal fun logAndNotifyAfter(
        contexts: List<StatementContext>,
        stmt: PreparedStatementApi,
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
            snapshotInterceptors().forEach { it.afterExecution(this, contexts, stmt) }
        }
    }

    /** Executes raw SQL without parameters and returns affected row count. */
    suspend fun exec(sql: String): Int {
        val stmtType = inferStatementType(sql)
        val ctx = StatementContext(RawSqlStatement(sql, type = stmtType), emptyList())
        logAndNotifyBefore(ctx)
        val conn = connection()
        val timeout = queryTimeout
        if (timeout != null && timeout > 0 && isSingleNonQueryStatement(sql, stmtType)) {
            val stmt = try {
                conn.prepareStatement(sql, returnKeys = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, listOf(ctx), this)
            }
            val start = TimeSource.Monotonic.markNow()
            return try {
                stmt.queryTimeoutSeconds = timeout
                notifyStatementPrepared(stmt)
                val count = stmt.executeUpdate()
                val elapsed = start.elapsedNow().inWholeMilliseconds
                logAndNotifyAfter(listOf(ctx), stmt, elapsed)
                count
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, listOf(ctx), this)
            } finally {
                withContext(NonCancellable) {
                    runCatching { stmt.close() }
                }
            }
        }
        val start = TimeSource.Monotonic.markNow()
        return try {
            val count = if (timeout != null && timeout > 0) {
                withTimeoutOrNull(timeout.seconds) {
                    conn.execute(sql)
                } ?: throw SqlException("SQL execution timed out after ${timeout}s")
            } else {
                conn.execute(sql)
            }
            val elapsed = start.elapsedNow().inWholeMilliseconds
            logAndNotifyAfter(listOf(ctx), RawSqlPreparedStatement, elapsed)
            count
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, listOf(ctx), this)
        }
    }

    /**
     * Executes raw parameterized SQL query and transforms each row with [transform].
     *
     * Only driver-level [SqlException]s are wrapped in [ExposedSQLException]; exceptions thrown by
     * [transform], non-SQL exceptions, [Error]s, and [CancellationException] propagate directly.
     */
    suspend fun <T> exec(
        sql: String,
        args: Iterable<Pair<IColumnType<*>, Any?>> = emptyList(),
        transform: (RowApi) -> T
    ): List<T> {
        val argsList = args.toList()
        val ctx = StatementContext(RawSqlStatement(sql, argsList, inferStatementType(sql)), argsList)
        logAndNotifyBefore(ctx)
        val conn = connection()
        val stmt = try {
            conn.prepareStatement(sql, returnKeys = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ExposedSQLException) {
            throw e
        } catch (e: SqlException) {
            throw ExposedSQLException(e, listOf(ctx), this)
        }
        val start = TimeSource.Monotonic.markNow()
        return try {
            val result = try {
                queryTimeout?.let { stmt.queryTimeoutSeconds = it }
                withThreadLocalTransaction(this) {
                    stmt.fillParameters(argsList)
                }
                notifyStatementPrepared(stmt)
                stmt.executeQuery()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, listOf(ctx), this)
            }
            val elapsed = start.elapsedNow().inWholeMilliseconds
            logAndNotifyAfter(listOf(ctx), stmt, elapsed)
            var inTransform = false
            try {
                result.use { res ->
                    buildList {
                        res.mapRows { row ->
                            inTransform = true
                            val mapped = transform(row)
                            inTransform = false
                            add(mapped)
                        }.collect()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                if (inTransform) throw e
                throw ExposedSQLException(e, listOf(ctx), this)
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { stmt.close() }
            }
        }
    }

    private suspend fun runAfterCommitCallbacks(
        afterInterceptors: List<StatementInterceptor>,
        postHooks: List<suspend (KmpTransaction) -> Unit>
    ) {
        var firstError: Throwable? = null
        fun recordError(t: Throwable) {
            val existing = firstError
            if (existing == null) {
                firstError = t
            } else {
                existing.addSuppressed(t)
            }
        }
        if (afterInterceptors.isNotEmpty()) {
            withThreadLocalTransaction(this) {
                for (interceptor in afterInterceptors) {
                    try {
                        interceptor.afterCommit(this)
                    } catch (t: Throwable) {
                        recordError(t)
                    }
                }
            }
        }
        for (hook in postHooks) {
            try {
                hook(this)
            } catch (t: Throwable) {
                recordError(t)
            }
        }
        firstError?.let { throw it }
    }

    /** Commits the current transaction (or releases the nested savepoint). */
    suspend fun commit() {
        val preHooks = connMutex.withLock {
            if (isClosed || committed) return
            snapshotBeforeCommitHooks()
        }
        // Execute suspending pre-commit hooks (e.g., DAO dirty entity flush) outside connMutex
        // so hooks can call connection() to execute statements without deadlocking.
        for (hook in preHooks) {
            hook(this)
        }
        val commitState: Triple<Boolean, List<StatementInterceptor>, List<suspend (KmpTransaction) -> Unit>> =
            connMutex.withLock {
                if (isClosed || committed) return
                if (!transactionStarted) {
                    committed = true
                    Triple(false, emptyList(), snapshotAfterCommitHooks())
                } else {
                    Triple(true, snapshotInterceptors(), emptyList())
                }
            }
        val (started, beforeInterceptors, idleAfterHooks) = commitState
        if (!started) {
            runAfterCommitCallbacks(emptyList(), idleAfterHooks)
            return
        }
        withThreadLocalTransaction(this) {
            beforeInterceptors.forEach { it.beforeCommit(this) }
        }
        val (afterInterceptors, postHooks) = connMutex.withLock {
            if (isClosed || committed) return
            if (!transactionStarted) return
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
            } catch (e: ExposedSQLException) {
                throw e
            } catch (e: SqlException) {
                throw ExposedSQLException(e, emptyList(), this)
            }
            transactionStarted = false
            committed = true
            snapshotInterceptors() to snapshotAfterCommitHooks()
        }
        runAfterCommitCallbacks(afterInterceptors, postHooks)
    }

    /** Rolls back the current transaction (or rolls back to and releases the nested savepoint). */
    suspend fun rollback() {
        val beforeInterceptors = connMutex.withLock {
            if (isClosed || (committed && !transactionStarted)) return
            if (!transactionStarted) null else snapshotInterceptors()
        }
        if (beforeInterceptors != null) {
            withThreadLocalTransaction(this) {
                beforeInterceptors.forEach { it.beforeRollback(this) }
            }
        }
        val (didRollback, afterInterceptors, postHooks) = connMutex.withLock {
            if (isClosed || (committed && !transactionStarted)) return
            if (!transactionStarted) {
                Triple(false, emptyList(), snapshotAfterRollbackHooks())
            } else {
                val sp = savepoint
                try {
                    if (outerTransaction != null) {
                        if (sp != null) {
                            val outerConn = outerTransaction.connection()
                            try {
                                outerConn.rollbackToSavepoint(sp)
                            } finally {
                                savepoint = null
                                try {
                                    outerConn.releaseSavepoint(sp)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    // Best-effort savepoint cleanup after rollback.
                                }
                            }
                        }
                    } else {
                        _connection?.rollback()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ExposedSQLException) {
                    throw e
                } catch (e: SqlException) {
                    throw ExposedSQLException(e, emptyList(), this)
                }
                transactionStarted = false
                committed = false
                Triple(true, snapshotInterceptors(), snapshotAfterRollbackHooks())
            }
        }
        if (didRollback) {
            withThreadLocalTransaction(this) {
                afterInterceptors.forEach { it.afterRollback(this) }
            }
        }
        for (hook in postHooks) {
            try {
                hook(this)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                exposedLogger.warn("After-rollback hook failed for transaction $transactionId", t)
            }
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
suspend fun currentCoroutineKmpTransaction(): KmpTransaction =
    currentCoroutineKmpTransactionOrNull()
        ?: error("No KmpTransaction in context.")

/** Returns the active [KmpTransaction] from the current coroutine context or thread-local stack, or `null`. */
@OptIn(InternalApi::class)
suspend fun currentCoroutineKmpTransactionOrNull(): KmpTransaction? =
    (currentCoroutineContext()[TransactionContextElementKeyRef]?.transaction as? KmpTransaction)
        ?: currentKmpTransactionOrNull()

private class ActiveDatabaseTransactionsElement(
    val transactions: Map<KmpDatabase, KmpTransaction>
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveDatabaseTransactionsElement>

    fun with(db: KmpDatabase, tx: KmpTransaction): ActiveDatabaseTransactionsElement =
        ActiveDatabaseTransactionsElement(transactions + (db to tx))
}

private fun findOuterForDatabase(start: KmpTransaction?, targetDb: KmpDatabase): KmpTransaction? {
    var cursor = start
    while (cursor != null) {
        if (cursor.db == targetDb) return cursor
        cursor = cursor.outerTransaction
    }
    return null
}

private object RawSqlPreparedStatement : PreparedStatementApi {
    private fun unsupported(): Nothing =
        throw UnsupportedOperationException("Raw parameterless SQL statement does not support parameter binding")

    override fun set(index: Int, value: Any, columnType: IColumnType<*>) = unsupported()
    override fun setNull(index: Int, columnType: IColumnType<*>) = unsupported()
    override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) = unsupported()
    override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) = unsupported()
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

private class RawSqlStatement(
    private val sql: String,
    private val rawArgs: Iterable<Pair<IColumnType<*>, Any?>> = emptyList(),
    type: StatementType = StatementType.OTHER
) : Statement<Unit>(type, emptyList()) {
    override fun prepareSQL(transaction: Transaction, prepared: Boolean): String = sql
    override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = listOf(rawArgs)
}

private fun skipSqlTrivia(sql: String, start: Int): Int {
    var i = start
    val len = sql.length
    while (i < len) {
        val c = sql[i]
        when {
            c.isWhitespace() -> i++
            c == '-' && i + 1 < len && sql[i + 1] == '-' -> {
                val nl = sql.indexOf('\n', i + 2)
                i = if (nl < 0) len else nl + 1
            }
            c == '/' && i + 1 < len && sql[i + 1] == '*' -> {
                val end = sql.indexOf("*/", i + 2)
                i = if (end < 0) len else end + 2
            }
            else -> break
        }
    }
    return i
}

private fun skipSqlQuoted(sql: String, start: Int, closeChar: Char): Int {
    var i = start + 1
    val len = sql.length
    while (i < len) {
        if (sql[i] == closeChar) {
            if (i + 1 < len && sql[i + 1] == closeChar) {
                i += 2
            } else {
                return i + 1
            }
        } else {
            i++
        }
    }
    return len
}

private fun skipDollarQuoted(sql: String, start: Int): Int {
    val len = sql.length
    var tagEnd = start + 1
    while (tagEnd < len && (sql[tagEnd].isLetterOrDigit() || sql[tagEnd] == '_')) tagEnd++
    if (tagEnd < len && sql[tagEnd] == '$') {
        val tag = sql.substring(start, tagEnd + 1)
        val close = sql.indexOf(tag, tagEnd + 1)
        return if (close < 0) len else close + tag.length
    }
    return start + 1
}

internal fun inferStatementType(sql: String): StatementType {
    val len = sql.length
    var i = skipSqlTrivia(sql, 0)
    if (i >= len || !(sql[i].isLetter() || sql[i] == '_')) return StatementType.OTHER
    val start = i
    while (i < len && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
    val first = sql.substring(start, i).uppercase()
    val effective = if (first == "WITH") {
        var parenDepth = 0
        var resolved: String? = null
        while (i < len) {
            i = skipSqlTrivia(sql, i)
            if (i >= len) break
            when (val c = sql[i]) {
                '(' -> {
                    parenDepth++
                    i++
                }
                ')' -> {
                    if (parenDepth > 0) parenDepth--
                    i++
                }
                '\'' -> i = skipSqlQuoted(sql, i, '\'')
                '"' -> i = skipSqlQuoted(sql, i, '"')
                '`' -> i = skipSqlQuoted(sql, i, '`')
                '[' -> i = skipSqlQuoted(sql, i, ']')
                '$' -> i = skipDollarQuoted(sql, i)
                else -> if (c.isLetter() || c == '_') {
                    val ws = i
                    while (i < len && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                    if (parenDepth == 0) {
                        val word = sql.substring(ws, i).uppercase()
                        if (word == "SELECT" || word == "VALUES" || word == "INSERT" ||
                            word == "UPDATE" || word == "DELETE" || word == "MERGE"
                        ) {
                            resolved = word
                            break
                        }
                    }
                } else {
                    i++
                }
            }
        }
        resolved ?: "SELECT"
    } else {
        first
    }
    return when (effective) {
        "SELECT", "VALUES" -> StatementType.SELECT
        "INSERT" -> StatementType.INSERT
        "UPDATE" -> StatementType.UPDATE
        "DELETE" -> StatementType.DELETE
        "MERGE" -> StatementType.MERGE
        "CREATE" -> StatementType.CREATE
        "ALTER" -> StatementType.ALTER
        "DROP" -> StatementType.DROP
        "TRUNCATE" -> StatementType.TRUNCATE
        "GRANT" -> StatementType.GRANT
        "PRAGMA" -> StatementType.PRAGMA
        "SHOW" -> StatementType.SHOW
        else -> StatementType.OTHER
    }
}

private fun isSingleNonQueryStatement(sql: String, stmtType: StatementType): Boolean {
    if (stmtType == StatementType.SELECT || stmtType == StatementType.PRAGMA || stmtType == StatementType.SHOW) {
        return false
    }
    val len = sql.length
    var i = 0
    while (i < len) {
        i = skipSqlTrivia(sql, i)
        if (i >= len) break
        when (val c = sql[i]) {
            '\'' -> i = skipSqlQuoted(sql, i, '\'')
            '"' -> i = skipSqlQuoted(sql, i, '"')
            '`' -> i = skipSqlQuoted(sql, i, '`')
            '[' -> i = skipSqlQuoted(sql, i, ']')
            '$' -> i = skipDollarQuoted(sql, i)
            ';' -> {
                val after = skipSqlTrivia(sql, i + 1)
                return after >= len
            }
            else -> if (c.isLetter() || c == '_') {
                val ws = i
                while (i < len && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                if (sql.substring(ws, i).equals("RETURNING", ignoreCase = true)) {
                    return false
                }
            } else {
                i++
            }
        }
    }
    return true
}

/**
 * Executes [statement] inside a suspending database transaction on [db] (or the primary registered database).
 *
 * - **Lifecycle**: Automatically commits on normal completion, rolls back on exception or
 *   cancellation (under [NonCancellable]) unless the commit has already succeeded, and returns
 *   healthy connections to the driver/pool (discarding connections still in a transaction).
 * - **Concurrency & propagation**: Propagates the transaction cleanly across coroutine thread hops
 *   and concurrent sibling coroutines on all KMP targets. On non-JVM targets (Native, JS, WasmJS,
 *   WasmWasi), propagation relies on a `ContinuationInterceptor`, so switching dispatchers with
 *   [withContext] (e.g., `withContext(Dispatchers.IO)`) replaces the interceptor and drops the
 *   transaction context; use `org.jetbrains.exposed.v1.core.transactions.withTransactionContext(...)`
 *   when switching dispatchers inside a transaction. Do not share a single [KmpTransaction]
 *   instance across concurrent mutating coroutines without external synchronization.
 * - **Nested transactions**: When `DatabaseConfig.useNestedTransactions` is `true`, a nested call on
 *   the same [KmpDatabase] opens a savepoint on the outer transaction, inheriting the outer
 *   transaction's [transactionIsolation] and [readOnly] mode when omitted and throwing
 *   [IllegalArgumentException] if explicitly specified with different values (since savepoints
 *   cannot change transaction isolation or read-only mode). When `false`, the block runs directly
 *   within the outer transaction (and [transactionIsolation]/[readOnly] are ignored). Interleaved
 *   transactions across distinct databases (`dbA -> dbB -> dbA`) are tracked per database so the
 *   enclosing `dbA` transaction is still found and reused without deadlocking.
 * - **Retries**: Top-level calls retry up to `defaultMaxAttempts` with exponential backoff bounded
 *   by `defaultMinRetryDelay`..`defaultMaxRetryDelay` (after closing the failed attempt's transaction
 *   and releasing its connection), *only* for [ExposedSQLException] thrown before commit succeeds.
 *   Nested transactions do not retry independently, and post-commit hook failures,
 *   [CancellationException], non-SQL exceptions, or [Error]s are never retried.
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
    val parentContext = currentCoroutineContext()
    val activeElement = parentContext[ActiveDatabaseTransactionsElement]
    val outer = activeElement?.transactions?.get(targetDb)
        ?: findOuterForDatabase(currentCoroutineKmpTransactionOrNull(), targetDb)

    if (outer != null && !targetDb.useNestedTransactions) {
        val nextActive = activeElement?.with(targetDb, outer)
            ?: ActiveDatabaseTransactionsElement(mapOf(targetDb to outer))
        return withContext(TransactionCoroutineContext(outer, parentContext) + nextActive) {
            outer.statement()
        }
    }

    if (outer != null && targetDb.useNestedTransactions) {
        if (transactionIsolation != null && transactionIsolation != outer.isolationLevel) {
            throw IllegalArgumentException(
                "Nested savepoint transaction isolation level ($transactionIsolation) " +
                    "must match outer transaction (${outer.isolationLevel})"
            )
        }
        if (readOnly != null && readOnly != outer.readOnly) {
            throw IllegalArgumentException(
                "Nested savepoint transaction readOnly ($readOnly) " +
                    "must match outer transaction (${outer.readOnly})"
            )
        }
    }

    val isolation = transactionIsolation ?: outer?.isolationLevel ?: IsolationLevel.fromCode(manager.defaultIsolationLevel)
    val isReadOnly = readOnly ?: outer?.readOnly ?: manager.defaultReadOnly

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
        val attemptParent = currentCoroutineContext()
        val attemptActive = attemptParent[ActiveDatabaseTransactionsElement]?.with(targetDb, tx)
            ?: ActiveDatabaseTransactionsElement(mapOf(targetDb to tx))
        val txContext = TransactionCoroutineContext(tx, attemptParent) + attemptActive
        var succeeded = false
        var attemptError: Throwable? = null
        try {
            val result = withContext(txContext) {
                val res = tx.statement()
                tx.commit()
                res
            }
            succeeded = true
            return result
        } catch (t: Throwable) {
            attemptError = t
            lastError = t
            if (!tx.committed) {
                withContext(NonCancellable + TransactionCoroutineContext(tx, currentCoroutineContext())) {
                    try {
                        tx.rollback()
                    } catch (rollbackErr: Throwable) {
                        t.addSuppressed(rollbackErr)
                        exposedLogger.warn("Failed to rollback transaction ${tx.transactionId}", rollbackErr)
                    }
                }
            }
            if (tx.committed || t is CancellationException || attempt >= maxAttempts || t !is ExposedSQLException) {
                throw t
            }
        } finally {
            try {
                tx.close()
            } catch (closeErr: Throwable) {
                if (attemptError != null) {
                    attemptError.addSuppressed(closeErr)
                } else if (succeeded) {
                    throw closeErr
                } else {
                    exposedLogger.warn("Failed to close transaction ${tx.transactionId}", closeErr)
                }
            }
        }
        val delayMs = computeRetryDelayMs(attempt, manager.defaultMinRetryDelay, manager.defaultMaxRetryDelay)
        if (delayMs > 0L) {
            delay(delayMs.milliseconds)
        }
    }

    throw lastError ?: IllegalStateException("Transaction failed after $maxAttempts attempts")
}
