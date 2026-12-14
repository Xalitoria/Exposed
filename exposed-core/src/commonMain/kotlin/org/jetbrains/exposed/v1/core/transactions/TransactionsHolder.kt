package org.jetbrains.exposed.v1.core.transactions

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.concurrent.atomics.AtomicReference
import kotlin.reflect.KClass

/**
 * Base data structure for managing [Transaction] instances based on the underlying driver and/or manager combination.
 * @suppress
 */
@InternalApi
interface TransactionsHolder {
    val priority: Int
        get() = 0

    val size: Int

    fun storeTransaction(transaction: Transaction)

    fun removeTransaction(): Transaction

    fun getTransactionOrNull(): Transaction?

    fun getTransactionOrNull(db: DatabaseApi): Transaction?

    fun <T : Transaction> getTransactionIsInstance(klass: KClass<T>): T?

    fun isEmpty(): Boolean

    fun getTransactionsAsIds(): List<String>
}

/**
 * Object responsible for locating and providing the appropriate implementation
 * for the underlying transactions holder data structure.
 * @suppress
 */
@InternalApi
object TransactionsHolderProvider {
    private val holderRef = AtomicReference<TransactionsHolder>(ThreadLocalTransactionsStack)

    var holder: TransactionsHolder
        get() = holderRef.load()
        set(value) {
            holderRef.store(value)
        }
}
