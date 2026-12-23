package org.jetbrains.exposed.v1.driver.spi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Pure Kotlin Multiplatform coroutine-native connection pool wrapping any [SqlDriver].
 *
 * Uses a bounded [Semaphore], lock-free [Channel], and leased [PooledConnection] /
 * [PooledPreparedStatement] wrappers with idempotent release guards, post-release use protection,
 * TOCTOU close protection, dirty-connection eviction, monotonic timeout checks, and
 * [NonCancellable] cleanup.
 *
 * - **Non-poolable delegates**: When [delegate] reports `supportsConnectionPooling == false`
 *   (e.g., single-handle in-memory SQLite drivers), [openConnection], [releaseConnection], and
 *   [discardConnection] bypass pooling and delegate directly so the driver's own serialization
 *   mutex is respected without deadlocking.
 * - **Timeouts** (`0L` disables each timeout):
 *   - [acquireTimeoutMs]: maximum time [openConnection] waits for a pool permit before throwing
 *     [SqlException].
 *   - [idleTimeoutMs]: maximum time an idle connection may remain in the pool before being
 *     discarded on the next acquire (measured with [TimeSource.Monotonic]).
 *   - [maxLifetimeMs]: maximum total lifetime of a connection since creation before being
 *     discarded on acquire or release (measured with [TimeSource.Monotonic]).
 * - **Lifecycle**: Calling [close] is idempotent, drains and discards all idle connections, and
 *   closes the underlying [delegate].
 */
class PooledSqlDriver(
    private val delegate: SqlDriver,
    val maxConnections: Int = 10,
    val acquireTimeoutMs: Long = 0L,
    val idleTimeoutMs: Long = 0L,
    val maxLifetimeMs: Long = 0L
) : SqlDriver {
    init {
        require(maxConnections > 0) { "maxConnections must be positive: $maxConnections" }
        require(acquireTimeoutMs >= 0L) { "acquireTimeoutMs must be non-negative: $acquireTimeoutMs" }
        require(idleTimeoutMs >= 0L) { "idleTimeoutMs must be non-negative: $idleTimeoutMs" }
        require(maxLifetimeMs >= 0L) { "maxLifetimeMs must be non-negative: $maxLifetimeMs" }
    }

    private data class PooledEntry(
        val connection: SqlConnection,
        val createdAt: TimeMark,
        val lastUsedAt: TimeMark
    )

    private val permits = Semaphore(maxConnections)
    private val idle = Channel<PooledEntry>(capacity = maxConnections)
    private val closed = AtomicBoolean(false)

    private fun isExpired(createdAt: TimeMark, lastUsedAt: TimeMark? = null): Boolean {
        if (maxLifetimeMs > 0L && createdAt.elapsedNow().inWholeMilliseconds >= maxLifetimeMs) return true
        if (idleTimeoutMs > 0L && lastUsedAt != null && lastUsedAt.elapsedNow().inWholeMilliseconds >= idleTimeoutMs) return true
        return false
    }

    override val url: String get() = delegate.url
    override val vendor: String get() = delegate.vendor
    override val dialect: DatabaseDialect get() = delegate.dialect
    override val dialectMode: String? get() = delegate.dialectMode
    override val version: Version get() = delegate.version
    override val fullVersion: String get() = delegate.fullVersion
    override val identifierManager: IdentifierManagerApi get() = delegate.identifierManager
    override val supportsAlterTableWithAddColumn: Boolean get() = delegate.supportsAlterTableWithAddColumn
    override val supportsAlterTableWithDropColumn: Boolean get() = delegate.supportsAlterTableWithDropColumn
    override val supportsMultipleResultSets: Boolean get() = delegate.supportsMultipleResultSets
    override val supportsSelectForUpdate: Boolean get() = delegate.supportsSelectForUpdate
    override val supportsConnectionPooling: Boolean get() = delegate.supportsConnectionPooling

    override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "Connection pool is closed" }
        // Single-handle drivers (e.g., SQLite `:memory:`) manage their own serialization mutex;
        // pooling them across idle channels would deadlock concurrent waiters.
        if (!delegate.supportsConnectionPooling) {
            return delegate.openConnection()
        }

        if (acquireTimeoutMs > 0L) {
            val acquired = withTimeoutOrNull(acquireTimeoutMs.milliseconds) {
                permits.acquire()
                true
            }
            if (acquired != true) {
                throw SqlException("Timed out waiting for pooled SQL connection after ${acquireTimeoutMs}ms")
            }
        } else {
            permits.acquire()
        }
        try {
            check(!closed.load()) { "Connection pool is closed" }
            while (true) {
                val entry = idle.tryReceive().getOrNull() ?: break
                val pooled = entry.connection
                val valid = !isExpired(entry.createdAt, entry.lastUsedAt) && try {
                    !pooled.isClosed && !pooled.isInTransaction && pooled.isValid()
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        runCatching { delegate.discardConnection(pooled) }
                    }
                    throw e
                } catch (_: Throwable) {
                    false
                }
                if (valid) {
                    return PooledConnection(this, pooled, entry.createdAt)
                }
                withContext(NonCancellable) {
                    runCatching { delegate.discardConnection(pooled) }
                }
            }
            val fresh = delegate.openConnection()
            if (closed.load()) {
                withContext(NonCancellable) {
                    runCatching { delegate.discardConnection(fresh) }
                }
                error("Connection pool is closed")
            }
            return PooledConnection(this, fresh, TimeSource.Monotonic.markNow())
        } catch (t: Throwable) {
            permits.release()
            throw t
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        if (!delegate.supportsConnectionPooling) {
            delegate.releaseConnection(connection)
            return
        }
        val lease = connection as? PooledConnection
            ?: throw IllegalArgumentException("Connection does not belong to this PooledSqlDriver")
        require(lease.pool === this) { "Connection belongs to a different PooledSqlDriver instance" }
        val drained = lease.markReleasedAndDrain() ?: return
        val (openResults, openStatements) = drained
        val raw = lease.raw
        withContext(NonCancellable) {
            try {
                var cleanupFailed = false
                for (res in openResults) {
                    if (runCatching { res.closeForRelease() }.isFailure) {
                        cleanupFailed = true
                    }
                }
                for (stmt in openStatements) {
                    if (runCatching { stmt.closeForRelease() }.isFailure) {
                        cleanupFailed = true
                    }
                }
                val reusable = !cleanupFailed &&
                    !closed.load() &&
                    !isExpired(lease.createdAt) &&
                    runCatching { !raw.isClosed && !raw.isInTransaction && raw.isValid() }.getOrDefault(false)
                if (!reusable) {
                    runCatching { delegate.discardConnection(raw) }
                } else {
                    val sent = idle.trySend(
                        PooledEntry(raw, lease.createdAt, TimeSource.Monotonic.markNow())
                    ).isSuccess
                    if (!sent || closed.load()) {
                        if (sent) {
                            // Drain if pool closed concurrently with trySend
                            drainIdle()
                        } else {
                            try {
                                delegate.discardConnection(raw)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            } finally {
                permits.release()
            }
        }
    }

    override suspend fun discardConnection(connection: SqlConnection) {
        if (!delegate.supportsConnectionPooling) {
            delegate.discardConnection(connection)
            return
        }
        val lease = connection as? PooledConnection
            ?: throw IllegalArgumentException("Connection does not belong to this PooledSqlDriver")
        require(lease.pool === this) { "Connection belongs to a different PooledSqlDriver instance" }
        val drained = lease.markReleasedAndDrain() ?: return
        val (openResults, openStatements) = drained
        val raw = lease.raw
        withContext(NonCancellable) {
            try {
                for (res in openResults) {
                    try {
                        res.closeForRelease()
                    } catch (_: Throwable) {
                    }
                }
                for (stmt in openStatements) {
                    try {
                        stmt.closeForRelease()
                    } catch (_: Throwable) {
                    }
                }
                try {
                    delegate.discardConnection(raw)
                } catch (_: Throwable) {
                }
            } finally {
                permits.release()
            }
        }
    }

    private suspend fun drainIdle() {
        while (true) {
            val entry = idle.tryReceive().getOrNull() ?: break
            try {
                delegate.discardConnection(entry.connection)
            } catch (_: Throwable) {
            }
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            idle.close()
            drainIdle()
            delegate.close()
        }
    }

    @OptIn(InternalApi::class)
    private class PooledConnection(
        val pool: PooledSqlDriver,
        val raw: SqlConnection,
        val createdAt: TimeMark
    ) : SqlConnection {
        private val stateLock = PlatformLock()
        private val released = AtomicBoolean(false)
        private val openStatements = LinkedHashSet<PooledPreparedStatement>()
        private val openResults = LinkedHashSet<PooledSqlResult>()

        fun markReleasedAndDrain(): Pair<List<PooledSqlResult>, List<PooledPreparedStatement>>? = stateLock.withLock {
            if (!released.compareAndSet(false, true)) return null
            val results = openResults.toList()
            openResults.clear()
            val statements = openStatements.toList()
            openStatements.clear()
            results to statements
        }

        fun registerStatement(stmt: PooledPreparedStatement): Boolean = stateLock.withLock {
            if (released.load()) {
                false
            } else {
                openStatements.add(stmt)
                true
            }
        }

        fun claimStatementClose(stmt: PooledPreparedStatement, claim: () -> Boolean): Boolean = stateLock.withLock {
            val won = claim()
            if (!released.load() && won) {
                openStatements.remove(stmt)
                true
            } else {
                false
            }
        }

        fun wrapResult(rawResult: SqlResult): SqlResult {
            val wrapped = PooledSqlResult(this, rawResult)
            val registered = stateLock.withLock {
                if (released.load()) {
                    false
                } else {
                    openResults.add(wrapped)
                    true
                }
            }
            if (!registered) {
                try {
                    rawResult.close()
                } catch (_: Throwable) {
                }
                error("Pooled connection has already been released back to the pool")
            }
            return wrapped
        }

        fun claimResultClose(result: PooledSqlResult, claim: () -> Boolean): Boolean = stateLock.withLock {
            val won = claim()
            if (!released.load() && won) {
                openResults.remove(result)
                true
            } else {
                false
            }
        }

        override val isClosed: Boolean get() = released.load() || raw.isClosed
        override val isInTransaction: Boolean get() = !released.load() && raw.isInTransaction

        fun checkActive() {
            check(!released.load()) { "Pooled connection has already been released back to the pool" }
        }

        override suspend fun isValid(): Boolean = !released.load() && raw.isValid()

        override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
            checkActive()
            val rawStmt = raw.prepareStatement(sql, returnKeys)
            val wrapped = PooledPreparedStatement(this, rawStmt)
            if (!registerStatement(wrapped)) {
                withContext(NonCancellable) { runCatching { rawStmt.close() } }
                error("Pooled connection has already been released back to the pool")
            }
            return wrapped
        }

        override suspend fun execute(sql: String): Int {
            checkActive()
            return raw.execute(sql)
        }

        override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
            checkActive()
            raw.beginTransaction(isolation, readOnly)
        }

        override suspend fun commit() {
            checkActive()
            raw.commit()
        }

        override suspend fun rollback() {
            checkActive()
            raw.rollback()
        }

        override suspend fun setSavepoint(name: String): DriverSavepoint {
            checkActive()
            return raw.setSavepoint(name)
        }

        override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
            checkActive()
            raw.rollbackToSavepoint(savepoint)
        }

        override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
            checkActive()
            raw.releaseSavepoint(savepoint)
        }

        override suspend fun listTables(schema: String?): List<String> {
            checkActive()
            return raw.listTables(schema)
        }

        override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
            checkActive()
            return raw.tableColumns(tableName, schema)
        }

        override suspend fun close() {
            pool.discardConnection(this)
        }
    }

    private class PooledPreparedStatement(
        private val lease: PooledConnection,
        private val raw: SqlPreparedStatement
    ) : SqlPreparedStatement {
        private val closed = AtomicBoolean(false)

        private fun checkActive() {
            lease.checkActive()
            check(!closed.load()) { "Pooled prepared statement is closed" }
        }

        override var queryTimeoutSeconds: Int?
            get() {
                checkActive()
                return raw.queryTimeoutSeconds
            }
            set(value) {
                checkActive()
                raw.queryTimeoutSeconds = value
            }

        override var fetchSize: Int?
            get() {
                checkActive()
                return raw.fetchSize
            }
            set(value) {
                checkActive()
                raw.fetchSize = value
            }

        override fun fillParameters(args: Iterable<Pair<IColumnType<*>, Any?>>): Int {
            checkActive()
            return raw.fillParameters(args)
        }

        override fun set(index: Int, value: Any, columnType: IColumnType<*>) {
            checkActive()
            raw.set(index, value, columnType)
        }

        override fun setNull(index: Int, columnType: IColumnType<*>) {
            checkActive()
            raw.setNull(index, columnType)
        }

        override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {
            checkActive()
            raw.setBlob(index, bytes, setAsBlobObject)
        }

        override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {
            checkActive()
            raw.setArray(index, type, array)
        }

        override suspend fun executeQuery(): SqlResult {
            checkActive()
            return lease.wrapResult(raw.executeQuery())
        }

        override suspend fun executeUpdate(): Int {
            checkActive()
            return raw.executeUpdate()
        }

        override suspend fun addBatch() {
            checkActive()
            raw.addBatch()
        }

        override suspend fun executeBatch(): IntArray {
            checkActive()
            return raw.executeBatch()
        }

        override suspend fun generatedKeys(): SqlResult? {
            checkActive()
            return raw.generatedKeys()?.let { lease.wrapResult(it) }
        }

        suspend fun closeForRelease() {
            if (!closed.compareAndSet(false, true)) return
            raw.close()
        }

        override suspend fun close() {
            val shouldCloseRaw = lease.claimStatementClose(this) { closed.compareAndSet(false, true) }
            if (!shouldCloseRaw) return
            raw.close()
        }
    }

    private class PooledSqlResult(
        private val lease: PooledConnection,
        private val raw: SqlResult
    ) : SqlResult {
        private val closed = AtomicBoolean(false)

        private fun checkActive() {
            lease.checkActive()
            check(!closed.load()) { "Pooled SQL result is closed" }
        }

        override fun <T> mapRows(block: (row: RowApi) -> T?): Flow<T?> {
            checkActive()
            val rawFlow = raw.mapRows(block)
            return flow {
                checkActive()
                rawFlow.collect { item ->
                    checkActive()
                    emit(item)
                }
            }
        }

        fun closeForRelease() {
            if (!closed.compareAndSet(false, true)) return
            raw.close()
        }

        override fun close() {
            val shouldCloseRaw = lease.claimResultClose(this) { closed.compareAndSet(false, true) }
            if (!shouldCloseRaw) return
            raw.close()
        }
    }
}
