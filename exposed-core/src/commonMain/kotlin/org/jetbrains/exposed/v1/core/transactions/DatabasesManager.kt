package org.jetbrains.exposed.v1.core.transactions

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentDeque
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
    private val databases = ConcurrentDeque<DB>()

    private val currentDefaultDatabase = AtomicReference<DB?>(null)

    override fun getDefaultDatabase(): DB? = currentDefaultDatabase.load()

    override fun setDefaultDatabase(db: DB?) {
        currentDefaultDatabase.store(db)
    }

    override fun getPrimaryDatabase(): DB? = getDefaultDatabase() ?: databases.firstOrNull()

    override fun addDatabase(db: DB) {
        if (db !in databases) {
            databases.addFirst(db)
        }
    }

    override fun removeDatabase(db: DB) {
        databases.remove(db)
        currentDefaultDatabase.compareAndSet(db, null)
    }
}
