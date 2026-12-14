package org.jetbrains.exposed.v1.core.transactions

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap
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
        return TransactionsHolderProvider.holder.getTransactionIsInstance(transactionClass())?.transactionManager
            ?: databases.getPrimaryDatabase()?.let { getTransactionManager(it) }
    }

    override fun getTransactionManager(db: DB): TransactionManagerApi? = registeredDatabases[db]

    override fun registerDatabaseManager(db: DB, manager: TransactionManagerApi) {
        databases.addDatabase(db)
        registeredDatabases[db] = manager
    }

    override fun closeAndUnregisterDatabase(db: DB) {
        registeredDatabases.remove(db)
        databases.removeDatabase(db)
    }
}
