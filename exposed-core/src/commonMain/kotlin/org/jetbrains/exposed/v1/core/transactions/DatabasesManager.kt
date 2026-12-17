package org.jetbrains.exposed.v1.core.transactions

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentDeque
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock
import kotlin.concurrent.atomics.AtomicReference

/**
 * Manager interface for database instances of type [DB].
 * @suppress
 */
@InternalApi
interface DatabasesManager<DB : DatabaseApi> {
    fun getDefaultDatabase(): DB?
    fun setDefaultDatabase(db: DB?)
    fun getPrimaryDatabase(): DB?
    fun addDatabase(db: DB)
    fun removeDatabase(db: DB)
}

/**
 * @suppress
 */
@InternalApi
abstract class DatabasesManagerImpl<DB : DatabaseApi> : DatabasesManager<DB> {
    private val lock = PlatformLock()
    private val databases = ConcurrentDeque<DB>()

    private val currentDefaultDatabase = AtomicReference<DB?>(null)

    override fun getDefaultDatabase(): DB? = currentDefaultDatabase.load()

    override fun setDefaultDatabase(db: DB?) = lock.withLock {
        currentDefaultDatabase.store(db)
    }

    override fun getPrimaryDatabase(): DB? = lock.withLock {
        currentDefaultDatabase.load() ?: databases.firstOrNull()
    }

    override fun addDatabase(db: DB) = lock.withLock {
        if (db !in databases) {
            databases.addFirst(db)
        }
    }

    override fun removeDatabase(db: DB) {
        lock.withLock {
            databases.remove(db)
            currentDefaultDatabase.compareAndSet(db, null)
        }
    }
}
