package org.jetbrains.exposed.v1.core.transactions

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.internal.platform.TransactionContextElementKey
import org.jetbrains.exposed.v1.core.internal.platform.transactionCoroutineContext
import kotlin.coroutines.CoroutineContext

/**
 * Returns the current [Transaction] from the current transaction manager instance,
 * or `null` if none exists.
 * @suppress
 */
@InternalApi
fun currentTransactionOrNull(): Transaction? {
    return TransactionsHolderProvider.holder.getTransactionOrNull()
}

/**
 * Returns the current [Transaction] from the current transaction manager instance.
 *
 * @throws IllegalStateException If a transaction is not currently open.
 * @suppress
 */
@InternalApi
fun currentTransaction(): Transaction = currentTransactionOrNull() ?: error("No transaction in context.")

/**
 * Calls the specified suspending [block] with the given coroutine [context] while preserving the active
 * transaction propagation element across dispatcher switches on all Kotlin Multiplatform targets.
 *
 * On non-JVM targets (Native, JS, Wasm), switching dispatchers via raw [withContext] replaces the internal
 * [kotlin.coroutines.ContinuationInterceptor] that binds the active transaction onto the thread/turn-local stack.
 * Using [withTransactionContext] re-wraps the target dispatcher so the active transaction remains visible inside
 * [block]. If no transaction is present in the current coroutine context, this delegates directly to [withContext].
 */
@OptIn(InternalApi::class)
suspend fun <T> withTransactionContext(
    context: CoroutineContext,
    block: suspend CoroutineScope.() -> T
): T {
    val current = currentCoroutineContext()
    val tx = current[TransactionContextElementKey]?.transaction
    return if (tx != null) {
        withContext(context + transactionCoroutineContext(tx, current + context), block)
    } else {
        withContext(context, block)
    }
}

/**
 * The method runs code block within the context of provided transaction.
 * If [transaction] is `null`, [block] is executed directly without modifying the current thread-local
 * transaction context.
 *
 * Provided transaction will be pushed into [TransactionsHolder] before executing code block,
 * and will be popped from the stack after code block is executed.
 *
 * @param transaction The transaction to be used in the context.
 * @param block The code block to be executed in the context.
 * @return The result of executing the code block.
 * @suppress
 */
@InternalApi
fun <T> withThreadLocalTransaction(transaction: Transaction?, block: () -> T): T {
    if (transaction == null) {
        return block()
    }

    val holder = TransactionsHolderProvider.holder
    // Check if this transaction is already on the stack to avoid duplicate push/pop.
    // Compare by identity to avoid eagerly generating a lazy UUID transactionId on every entry.
    if (holder.getTransactionOrNull() === transaction) {
        return block()
    }

    // Transaction is not on stack, so we need to push/pop it on the same snapshotted holder
    holder.storeTransaction(transaction)
    return try {
        block()
    } finally {
        holder.removeTransaction()
    }
}
