package org.jetbrains.exposed.v1.driver.spi

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * Pure Kotlin Multiplatform coroutine-native connection pool wrapping any [SqlDriver].
 *
 * Uses a bounded [Semaphore] and lock-free [Channel] so it works identically on JVM,
 * Native, JS, WasmJS, and WasmWasi.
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
    override val version: Version get() = delegate.version
    override val fullVersion: String get() = delegate.fullVersion
    override val identifierManager: IdentifierManagerApi get() = delegate.identifierManager
    override val supportsAlterTableWithAddColumn: Boolean get() = delegate.supportsAlterTableWithAddColumn
    override val supportsAlterTableWithDropColumn: Boolean get() = delegate.supportsAlterTableWithDropColumn
    override val supportsMultipleResultSets: Boolean get() = delegate.supportsMultipleResultSets
    override val supportsSelectForUpdate: Boolean get() = delegate.supportsSelectForUpdate

    override suspend fun openConnection(): SqlConnection {
        check(!closed.load()) { "Connection pool is closed" }
        permits.acquire()
        try {
            while (true) {
                val pooled = idle.tryReceive().getOrNull() ?: break
                if (!pooled.isClosed) {
                    return pooled
                }
            }
            return delegate.openConnection()
        } catch (t: Throwable) {
            permits.release()
            throw t
        }
    }

    override suspend fun releaseConnection(connection: SqlConnection) {
        try {
            if (closed.load() || connection.isClosed) {
                runCatching { connection.close() }
            } else {
                val sent = idle.trySend(connection).isSuccess
                if (!sent) {
                    runCatching { connection.close() }
                }
            }
        } finally {
            permits.release()
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        idle.close()
        while (true) {
            val conn = idle.tryReceive().getOrNull() ?: break
            runCatching { conn.close() }
        }
        delegate.close()
    }
}
