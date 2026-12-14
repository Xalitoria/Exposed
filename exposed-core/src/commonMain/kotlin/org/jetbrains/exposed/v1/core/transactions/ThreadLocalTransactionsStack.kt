package org.jetbrains.exposed.v1.core.transactions

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.internal.platform.PlatformThreadLocal
import kotlin.reflect.KClass

/**
 * A thread-local stack for managing [Transaction] objects across all Kotlin Multiplatform targets.
 */
@OptIn(InternalApi::class)
internal object ThreadLocalTransactionsStack : TransactionsHolder {
    private val transactions = PlatformThreadLocal<ArrayDeque<Transaction>>()

    private fun getOrCreateStack(): ArrayDeque<Transaction> {
        return transactions.get() ?: ArrayDeque<Transaction>().also { transactions.set(it) }
    }

    override val size: Int
        get() = transactions.get()?.size ?: 0

    override fun storeTransaction(transaction: Transaction) {
        getOrCreateStack().addLast(transaction)
    }

    override fun removeTransaction(): Transaction {
        val stack = transactions.get()
        require(stack != null && stack.isNotEmpty()) { "No transaction to pop" }
        val result = stack.removeLast()

        if (stack.isEmpty()) {
            transactions.remove()
        }

        return result
    }

    override fun getTransactionOrNull(): Transaction? {
        val stack = transactions.get() ?: return null
        return stack.lastOrNull()
    }

    override fun getTransactionOrNull(db: DatabaseApi): Transaction? {
        return transactions.get()?.findLast { it.db == db }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Transaction> getTransactionIsInstance(klass: KClass<T>): T? {
        return transactions.get()?.findLast { klass.isInstance(it) } as T?
    }

    override fun isEmpty(): Boolean {
        val stack = transactions.get() ?: return true
        return stack.isEmpty()
    }

    override fun getTransactionsAsIds(): List<String> {
        return transactions.get()?.map { it.transactionId } ?: emptyList()
    }
}
