package org.jetbrains.exposed.v1.core.transactions

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock
import kotlin.reflect.KClass

internal interface TransactionManagersContainer<DB : DatabaseApi> {
    fun getTransactionManager(db: DB): TransactionManagerApi?
    fun getCurrentTransactionManager(): TransactionManagerApi
    fun getCurrentTransactionManagerOrNull(): TransactionManagerApi?
    fun registerDatabaseManager(db: DB, manager: TransactionManagerApi)
    fun closeAndUnregisterDatabase(db: DB)
}

/**
 * Base implementation of [TransactionManagersContainer] that manages transaction managers for database instances.
 * @suppress
 */
@InternalApi
abstract class TransactionManagersContainerImpl<DB : DatabaseApi>(
    val databases: DatabasesManager<DB>
) : TransactionManagersContainer<DB> {
    private val lock = PlatformLock()
    private val registeredDatabases = ConcurrentMap<DatabaseApi, TransactionManagerApi>()

    override fun getCurrentTransactionManager(): TransactionManagerApi {
        return getCurrentTransactionManagerOrNull()
            ?: throw IllegalStateException(
                "No transaction manager available: no transaction is active and no database has been registered. " +
                    "Please call KmpDatabase.connect() first."
            )
    }

    protected abstract fun transactionClass(): KClass<out Transaction>

    override fun getCurrentTransactionManagerOrNull(): TransactionManagerApi? {
        TransactionsHolderProvider.holder.getTransactionIsInstance(transactionClass())?.transactionManager
            ?.let { return it }
        return lock.withLock {
            databases.getPrimaryDatabase()?.let { registeredDatabases[it] }
        }
    }

    override fun getTransactionManager(db: DB): TransactionManagerApi? = lock.withLock {
        registeredDatabases[db]
    }

    override fun registerDatabaseManager(db: DB, manager: TransactionManagerApi) = lock.withLock {
        registeredDatabases[db] = manager
        databases.addDatabase(db)
    }

    override fun closeAndUnregisterDatabase(db: DB) {
        lock.withLock {
            databases.removeDatabase(db)
            registeredDatabases.remove(db)
        }
    }
}
