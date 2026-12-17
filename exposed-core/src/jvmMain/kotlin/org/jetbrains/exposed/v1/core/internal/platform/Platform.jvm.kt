package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ThreadContextElement
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolder
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.IO

private val jvmSecureRandom: ThreadLocal<SecureRandom> = ThreadLocal.withInitial(::SecureRandom)

@InternalApi
actual fun secureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "size must be non-negative: $size" }
    if (size == 0) return ByteArray(0)
    return ByteArray(size).also { jvmSecureRandom.get().nextBytes(it) }
}

@InternalApi
actual class ConcurrentMap<K : Any, V : Any> private constructor(
    private val delegate: ConcurrentHashMap<K, V>
) : MutableMap<K, V> by delegate {
    actual constructor() : this(ConcurrentHashMap())

    actual fun putIfAbsent(key: K, value: V): V? = delegate.putIfAbsent(key, value)
    override fun equals(other: Any?): Boolean = this === other || (other is Map<*, *> && delegate == other)
    override fun hashCode(): Int = delegate.hashCode()
    override fun toString(): String = delegate.toString()
}

@InternalApi
actual class ConcurrentDeque<T : Any> actual constructor() : Iterable<T> {
    private val delegate = ConcurrentLinkedDeque<T>()

    actual val size: Int get() = delegate.size
    actual fun isEmpty(): Boolean = delegate.isEmpty()
    actual fun addFirst(element: T) = delegate.addFirst(element)
    actual fun addLast(element: T) = delegate.addLast(element)
    actual fun firstOrNull(): T? = delegate.peekFirst()
    actual fun lastOrNull(): T? = delegate.peekLast()
    actual fun removeFirstOrNull(): T? = delegate.pollFirst()
    actual fun removeLastOrNull(): T? = delegate.pollLast()
    actual fun remove(element: T): Boolean = delegate.remove(element)
    actual operator fun contains(element: T): Boolean = delegate.contains(element)
    actual fun clear() = delegate.clear()
    actual override fun iterator(): Iterator<T> = delegate.iterator()
}

@InternalApi
actual class PlatformThreadLocal<T : Any> actual constructor() {
    private val delegate = ThreadLocal<T?>()
    actual fun get(): T? = delegate.get()
    actual fun set(value: T?) {
        if (value == null) delegate.remove() else delegate.set(value)
    }
    actual fun remove() = delegate.remove()
}

@InternalApi
actual class PlatformLock actual constructor() {
    private val delegate = ReentrantLock()
    actual fun lock() = delegate.lock()
    actual fun unlock() = delegate.unlock()
}

@InternalApi
actual class TransactionContextElement actual constructor(
    actual val transaction: Transaction
) : ThreadContextElement<TransactionsHolder?>, AbstractCoroutineContextElement(TransactionContextElementKey) {

    override fun updateThreadContext(context: CoroutineContext): TransactionsHolder? {
        val holder = TransactionsHolderProvider.holder
        if (holder.getTransactionOrNull() === transaction) return null

        holder.storeTransaction(transaction)
        return holder
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: TransactionsHolder?) {
        val holder = oldState ?: return

        val currentTransaction = holder.getTransactionOrNull()
        if (currentTransaction == null) {
            exposedLogger.warn(
                "restoreThreadContext called for transaction ${transaction.transactionId} but stack is already empty."
            )
            return
        }

        if (currentTransaction !== transaction) {
            exposedLogger.warn(
                "restoreThreadContext called for transaction ${transaction.transactionId} but top of stack is ${currentTransaction.transactionId}."
            )
            return
        }

        holder.removeTransaction()
    }
}

@InternalApi
actual fun transactionCoroutineContext(
    transaction: Transaction,
    parentContext: CoroutineContext
): CoroutineContext = TransactionContextElement(transaction)
