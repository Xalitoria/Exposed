package org.jetbrains.exposed.v1.driver.spi

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * Pure Kotlin Multiplatform coroutine-native connection pool wrapping any [SqlDriver].
 *
 * Uses a bounded [Semaphore], lock-free [Channel], and leased [PooledConnection] wrappers
 * with idempotent release guards, TOCTOU close protection, dirty-connection eviction,
 * and `NonCancellable` cleanup.
 */
class PooledSqlDriver(
    private val delegate: SqlDriver,
    val maxConnections: Int = 10
) : SqlDriver {
    init {
        require(maxConnections > 0) { "maxConnections must be positive: $maxConnections" }
    }

    private val permits = Semaphore(maxConnections)
    private val idle = Channel<SqlConnection>(capacity = maxConnections)
    private val closed = AtomicBoolean(false)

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

        permits.acquire()
        try {
            check(!closed.load()) { "Connection pool is closed" }
            while (true) {
                val pooled = idle.tryReceive().getOrNull() ?: break
                val valid = runCatching { !pooled.isClosed && !pooled.isInTransaction && pooled.isValid() }.getOrDefault(false)
                if (valid) {
                    return PooledConnection(this, pooled)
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
            return PooledConnection(this, fresh)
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
        if (!lease.markReleased()) return

        val raw = lease.raw
        withContext(NonCancellable) {
            try {
                val reusable = !closed.load() &&
                    runCatching { !raw.isClosed && !raw.isInTransaction && raw.isValid() }.getOrDefault(false)
                if (!reusable) {
                    runCatching { delegate.discardConnection(raw) }
                } else {
                    val sent = idle.trySend(raw).isSuccess
                    if (!sent || closed.load()) {
                        if (sent) {
                            // Drain if pool closed concurrently with trySend
                            drainIdle()
                        } else {
                            runCatching { delegate.discardConnection(raw) }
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
        if (!lease.markReleased()) return

        val raw = lease.raw
        withContext(NonCancellable) {
            try {
                runCatching { delegate.discardConnection(raw) }
            } finally {
                permits.release()
            }
        }
    }

    private suspend fun drainIdle() {
        while (true) {
            val conn = idle.tryReceive().getOrNull() ?: break
            runCatching { delegate.discardConnection(conn) }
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

    private class PooledConnection(
        val pool: PooledSqlDriver,
        val raw: SqlConnection
    ) : SqlConnection {
        private val released = AtomicBoolean(false)

        fun markReleased(): Boolean = released.compareAndSet(false, true)

        override val isClosed: Boolean get() = released.load() || raw.isClosed
        override val isInTransaction: Boolean get() = !released.load() && raw.isInTransaction

        private fun checkActive() {
            check(!released.load()) { "Pooled connection has already been released back to the pool" }
        }

        override suspend fun isValid(): Boolean = !released.load() && raw.isValid()

        override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
            checkActive()
            return raw.prepareStatement(sql, returnKeys)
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
}
