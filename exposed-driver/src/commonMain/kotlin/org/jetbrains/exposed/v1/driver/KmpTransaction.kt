package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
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
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.transactions.currentTransactionOrNull
import org.jetbrains.exposed.v1.core.transactions.suspend.TransactionContextElement
import org.jetbrains.exposed.v1.driver.spi.DriverSavepoint
import org.jetbrains.exposed.v1.driver.spi.IsolationLevel
import org.jetbrains.exposed.v1.driver.spi.SqlConnection
import org.jetbrains.exposed.v1.driver.spi.SqlPreparedStatement
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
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

    private var _connection: SqlConnection? = null
    private var savepoint: DriverSavepoint? = null
    private var transactionStarted: Boolean = false
    private var isClosed: Boolean = false
    private val interceptors = mutableListOf<StatementInterceptor>()
    private val compositeLogger = CompositeSqlLogger()

    init {
        compositeLogger.addLogger(db.config.sqlLogger)
    }

    /** Returns the active [SqlConnection], acquiring and starting a transaction lazily if needed. */
    suspend fun connection(): SqlConnection {
        check(!isClosed) { "Transaction $transactionId is already closed" }
        outerTransaction?.let { outer ->
            val outerConn = outer.connection()
            if (!transactionStarted && db.useNestedTransactions) {
                savepoint = outerConn.setSavepoint("exposed_sp_${transactionId.replace("-", "")}")
                transactionStarted = true
            }
            return outerConn
        }
        val existing = _connection
        if (existing != null) return existing
        val conn = db.driver.openConnection()
        _connection = conn
        conn.beginTransaction(isolationLevel, readOnly)
        transactionStarted = true
        return conn
    }

    fun registerInterceptor(interceptor: StatementInterceptor) {
        interceptors.add(interceptor)
    }

    fun unregisterInterceptor(interceptor: StatementInterceptor) {
        interceptors.remove(interceptor)
    }

    override fun addLogger(vararg logger: SqlLogger): CompositeSqlLogger {
        logger.forEach { compositeLogger.addLogger(it) }
        return compositeLogger
    }

    internal fun logAndNotifyBefore(context: StatementContext) {
        interceptors.forEach { it.beforeExecution(this, context) }
    }

    internal fun logAndNotifyAfter(
        contexts: List<StatementContext>,
        stmt: SqlPreparedStatement,
        elapsedMs: Long
    ) {
        statementCount += contexts.size
        duration += elapsedMs
        contexts.forEach { ctx ->
            compositeLogger.log(ctx, this)
            if (debug) {
                val sql = ctx.sql(this)
                statements.append(elapsedMs).append("ms: ").append(sql).append('\n')
                val (cnt, time) = statementStats[sql] ?: (0 to 0L)
                statementStats[sql] = (cnt + 1) to (time + elapsedMs)
            }
        }
        interceptors.forEach { it.afterExecution(this, contexts, stmt) }
    }

    /** Executes raw SQL without parameters and returns affected row count. */
    suspend fun exec(sql: String): Int {
        val conn = connection()
        val start = Clock.System.now().toEpochMilliseconds()
        return try {
            val count = conn.execute(sql)
            val elapsed = Clock.System.now().toEpochMilliseconds() - start
            statementCount++
            duration += elapsed
            count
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
        val stmt = conn.prepareStatement(sql, returnKeys = false)
        return try {
            stmt.fillParameters(args)
            val result = stmt.executeQuery()
            try {
                result.mapRows { row -> transform(row) }.toList().filterNotNull()
            } finally {
                result.close()
            }
        } catch (t: Throwable) {
            throw ExposedSQLException(t, emptyList(), this)
        } finally {
            stmt.close()
        }
    }

    /** Commits the current transaction (or releases the nested savepoint). */
    suspend fun commit() {
        if (!transactionStarted || isClosed) return
        interceptors.forEach { it.beforeCommit(this) }
        val sp = savepoint
        if (outerTransaction != null) {
            if (sp != null) {
                outerTransaction.connection().releaseSavepoint(sp)
                savepoint = null
            }
        } else {
            _connection?.commit()
        }
        transactionStarted = false
        interceptors.forEach { it.afterCommit(this) }
    }

    /** Rolls back the current transaction (or rolls back to the nested savepoint). */
    suspend fun rollback() {
        if (!transactionStarted || isClosed) return
        interceptors.forEach { it.beforeRollback(this) }
        val sp = savepoint
        if (outerTransaction != null) {
            if (sp != null) {
                outerTransaction.connection().rollbackToSavepoint(sp)
                savepoint = null
            }
        } else {
            _connection?.rollback()
        }
        transactionStarted = false
        interceptors.forEach { it.afterRollback(this) }
    }

    internal suspend fun close() {
        if (isClosed) return
        isClosed = true
        val conn = _connection
        _connection = null
        if (conn != null && outerTransaction == null) {
            db.driver.releaseConnection(conn)
        }
    }
}

/** Returns the active [KmpTransaction] in the current context. */
@OptIn(InternalApi::class)
fun currentKmpTransaction(): KmpTransaction =
    currentTransaction() as? KmpTransaction
        ?: error("Current transaction is not a KmpTransaction")

/** Returns the active [KmpTransaction] in the current context, or `null` if none is open. */
@OptIn(InternalApi::class)
fun currentKmpTransactionOrNull(): KmpTransaction? =
    currentTransactionOrNull() as? KmpTransaction

/**
 * Executes [statement] inside a suspending database transaction on [db] (or the primary registered database).
 *
 * Automatically commits on normal completion, rolls back on exception, and supports nested transactions
 * via savepoints when `DatabaseConfig.useNestedTransactions` is enabled.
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
    val outer = currentKmpTransactionOrNull()?.takeIf { it.db == targetDb }
    val isolation = transactionIsolation ?: IsolationLevel.fromCode(manager.defaultIsolationLevel)
    val isReadOnly = readOnly ?: manager.defaultReadOnly

    if (outer != null && !targetDb.useNestedTransactions) {
        return outer.statement()
    }

    val maxAttempts = if (outer != null) 1 else manager.defaultMaxAttempts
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
        val holder = TransactionsHolderProvider.holder
        holder.storeTransaction(tx)
        try {
            val result = withContext(TransactionContextElement(tx)) {
                tx.statement()
            }
            tx.commit()
            return result
        } catch (t: Throwable) {
            lastError = t
            runCatching { tx.rollback() }.onFailure { rollbackErr ->
                exposedLogger.warn("Failed to rollback transaction ${tx.transactionId}", rollbackErr)
            }
            if (attempt >= maxAttempts || t !is ExposedSQLException) {
                throw t
            }
            val delayMs = manager.defaultMinRetryDelay
            if (delayMs > 0) {
                delay(delayMs)
            }
        } finally {
            runCatching { tx.close() }
            if (holder.getTransactionOrNull()?.transactionId == tx.transactionId) {
                holder.removeTransaction()
            }
        }
    }

    throw lastError ?: IllegalStateException("Transaction failed after $maxAttempts attempts")
}
