package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.coroutines.CoroutineContext

/**
 * Default I/O [CoroutineDispatcher] for the current platform (`Dispatchers.IO` on JVM/Native, `Dispatchers.Default` on Web/Wasm).
 * @suppress
 */
@InternalApi
expect val PlatformIoDispatcher: CoroutineDispatcher

/**
 * Multiplatform thread-safe mutable map.
 * @suppress
 */
@InternalApi
expect class ConcurrentMap<K : Any, V : Any>() : MutableMap<K, V> {
    fun putIfAbsent(key: K, value: V): V?
}

/**
 * Multiplatform thread-safe double-ended queue.
 * @suppress
 */
@InternalApi
expect class ConcurrentDeque<T : Any>() : Iterable<T> {
    val size: Int
    fun isEmpty(): Boolean
    fun addFirst(element: T)
    fun addLast(element: T)
    fun firstOrNull(): T?
    fun lastOrNull(): T?
    fun removeFirstOrNull(): T?
    fun removeLastOrNull(): T?
    fun remove(element: T): Boolean
    operator fun contains(element: T): Boolean
    fun clear()
}

/**
 * Multiplatform thread-local storage cell.
 * @suppress
 */
@InternalApi
expect class PlatformThreadLocal<T : Any>() {
    fun get(): T?
    fun set(value: T?)
    fun remove()
}

/**
 * Multiplatform mutual exclusion lock.
 * @suppress
 */
@InternalApi
expect class PlatformLock() {
    fun lock()
    fun unlock()
}

/**
 * Executes [block] while holding [this] lock.
 * @suppress
 */
@InternalApi
inline fun <T> PlatformLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}

/**
 * Coroutine context element key for propagating the active [Transaction].
 * @suppress
 */
@InternalApi
object TransactionContextElementKey : CoroutineContext.Key<TransactionContextElement>

/**
 * Platform-aware coroutine context element that carries the active [Transaction]
 * and synchronizes thread-local transaction stacks on multithreaded targets.
 * @suppress
 */
@InternalApi
expect class TransactionContextElement(transaction: Transaction) : CoroutineContext.Element {
    val transaction: Transaction
}

/**
 * Multiplatform platform-specific helper for formatting a byte as 2 lowercase hex characters.
 * @suppress
 */
@InternalApi
internal fun ByteArray.toLowerHexString(): String {
    val hexChars = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = hexChars[v ushr 4]
        out[i * 2 + 1] = hexChars[v and 0x0F]
    }
    return out.concatToString()
}
