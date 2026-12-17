package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * Default I/O [CoroutineDispatcher] for the current platform (`Dispatchers.IO` on JVM/Native, `Dispatchers.Default` on Web/Wasm).
 * @suppress
 */
@InternalApi
expect val PlatformIoDispatcher: CoroutineDispatcher

/**
 * Generates [size] cryptographically secure random bytes using the platform's OS/runtime CSPRNG.
 * @suppress
 */
@InternalApi
expect fun secureRandomBytes(size: Int): ByteArray

/**
 * Multiplatform thread-safe mutable map.
 * @suppress
 */
@InternalApi
expect class ConcurrentMap<K : Any, V : Any>() : MutableMap<K, V> {
    override val size: Int
    override val keys: MutableSet<K>
    override val values: MutableCollection<V>
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
    override fun isEmpty(): Boolean
    override fun containsKey(key: K): Boolean
    override fun containsValue(value: V): Boolean
    override operator fun get(key: K): V?
    override fun put(key: K, value: V): V?
    override fun remove(key: K): V?
    override fun putAll(from: Map<out K, V>)
    override fun clear()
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
    override fun iterator(): Iterator<T>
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
 * Multiplatform reentrant mutual exclusion lock.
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
expect class TransactionContextElement(transaction: Transaction) : AbstractCoroutineContextElement {
    val transaction: Transaction
}

/**
 * Builds the [CoroutineContext] needed to propagate [transaction] cleanly across suspension points,
 * thread hops, and concurrent coroutines on the current platform.
 * @suppress
 */
@InternalApi
expect fun transactionCoroutineContext(
    transaction: Transaction,
    parentContext: CoroutineContext
): CoroutineContext

/**
 * Continuation interceptor used on non-JVM targets (Native, JS, WasmJS, WasmWasi) to bind
 * [transaction] onto the thread/turn-local stack strictly around each synchronous coroutine resume
 * and pop it immediately on suspension or completion.
 * @suppress
 */
@InternalApi
internal open class TransactionContinuationInterceptor(
    val delegate: ContinuationInterceptor?,
    val transaction: Transaction
) : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {

    override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> {
        val wrapped = object : Continuation<T> {
            override val context: CoroutineContext get() = continuation.context
            override fun resumeWith(result: Result<T>) {
                withThreadLocalTransaction(transaction) {
                    continuation.resumeWith(result)
                }
            }
        }
        return delegate?.interceptContinuation(wrapped) ?: wrapped
    }

    override fun releaseInterceptedContinuation(continuation: Continuation<*>) {
        delegate?.releaseInterceptedContinuation(continuation)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransactionContinuationInterceptor) return false
        if (this::class != other::class) return false
        return delegate == other.delegate && transaction === other.transaction
    }

    override fun hashCode(): Int {
        var result = this::class.hashCode()
        result = 31 * result + (delegate?.hashCode() ?: 0)
        result = 31 * result + transaction.hashCode()
        return result
    }
}

@InternalApi
@OptIn(InternalCoroutinesApi::class)
private class DelayTransactionContinuationInterceptor(
    delegate: ContinuationInterceptor,
    private val delayDelegate: Delay,
    transaction: Transaction
) : TransactionContinuationInterceptor(delegate, transaction), Delay by delayDelegate

@InternalApi
@OptIn(InternalCoroutinesApi::class)
internal fun nonJvmTransactionCoroutineContext(
    transaction: Transaction,
    parentContext: CoroutineContext
): CoroutineContext {
    val baseInterceptor = when (val existing = parentContext[ContinuationInterceptor]) {
        is TransactionContinuationInterceptor -> existing.delegate
        else -> existing
    }
    val interceptor = if (baseInterceptor is Delay) {
        DelayTransactionContinuationInterceptor(baseInterceptor, baseInterceptor, transaction)
    } else {
        TransactionContinuationInterceptor(baseInterceptor, transaction)
    }
    return TransactionContextElement(transaction) + interceptor
}

/**
 * Single-threaded [MutableMap] wrapper whose [keys], [values], and [entries] iterators operate on snapshots
 * so mutating the map across suspension points does not throw `ConcurrentModificationException`.
 */
internal class SnapshotMutableMap<K : Any, V : Any> : MutableMap<K, V> {
    private val map = HashMap<K, V>()

    override val size: Int get() = map.size
    override fun isEmpty(): Boolean = map.isEmpty()
    override fun containsKey(key: K): Boolean = map.containsKey(key)
    override fun containsValue(value: V): Boolean = map.containsValue(value)
    override operator fun get(key: K): V? = map[key]
    override fun put(key: K, value: V): V? = map.put(key, value)
    override fun remove(key: K): V? = map.remove(key)
    override fun putAll(from: Map<out K, V>) = map.putAll(from)
    override fun clear() = map.clear()

    fun putIfAbsent(key: K, value: V): V? {
        val existing = map[key]
        if (existing == null) {
            map[key] = value
            return null
        }
        return existing
    }

    private fun removeEntry(key: K, expectedValue: V): Boolean =
        if (map.containsKey(key) && map[key] == expectedValue) {
            map.remove(key)
            true
        } else {
            false
        }

    private inner class SnapshotEntry(
        override val key: K,
        private var cachedValue: V
    ) : MutableMap.MutableEntry<K, V> {
        override val value: V get() = cachedValue
        override fun setValue(newValue: V): V {
            val prev = map.put(key, newValue) ?: cachedValue
            cachedValue = newValue
            return prev
        }
        override fun equals(other: Any?): Boolean =
            other is Map.Entry<*, *> && other.key == key && other.value == cachedValue
        override fun hashCode(): Int = key.hashCode() xor cachedValue.hashCode()
        override fun toString(): String = "$key=$cachedValue"
    }

    override val keys: MutableSet<K>
        get() = object : AbstractMutableSet<K>() {
            override val size: Int get() = map.size
            override fun add(element: K): Boolean = throw UnsupportedOperationException()
            override fun contains(element: K): Boolean = map.containsKey(element)
            override fun remove(element: K): Boolean = map.remove(element) != null
            override fun clear() = map.clear()
            override fun iterator(): MutableIterator<K> {
                val snapshot = map.keys.toList().iterator()
                return object : MutableIterator<K> {
                    private var last: K? = null
                    override fun hasNext(): Boolean = snapshot.hasNext()
                    override fun next(): K = snapshot.next().also { last = it }
                    override fun remove() {
                        val k = last ?: throw IllegalStateException()
                        map.remove(k)
                        last = null
                    }
                }
            }
        }

    override val values: MutableCollection<V>
        get() = object : AbstractMutableCollection<V>() {
            override val size: Int get() = map.size
            override fun add(element: V): Boolean = throw UnsupportedOperationException()
            override fun contains(element: V): Boolean = map.containsValue(element)
            override fun remove(element: V): Boolean {
                val iter = map.entries.iterator()
                while (iter.hasNext()) {
                    if (iter.next().value == element) {
                        iter.remove()
                        return true
                    }
                }
                return false
            }
            override fun clear() = map.clear()
            override fun iterator(): MutableIterator<V> {
                val snapshot = map.entries.map { it.key to it.value }.iterator()
                return object : MutableIterator<V> {
                    private var lastKey: K? = null
                    private var lastValue: V? = null
                    override fun hasNext(): Boolean = snapshot.hasNext()
                    override fun next(): V = snapshot.next().let { (k, v) ->
                        lastKey = k
                        lastValue = v
                        v
                    }
                    override fun remove() {
                        val k = lastKey ?: throw IllegalStateException()
                        val v = lastValue ?: throw IllegalStateException()
                        removeEntry(k, v)
                        lastKey = null
                        lastValue = null
                    }
                }
            }
        }

    override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = object : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
            override val size: Int get() = map.size
            override fun add(element: MutableMap.MutableEntry<K, V>): Boolean = throw UnsupportedOperationException()
            override fun contains(element: MutableMap.MutableEntry<K, V>): Boolean =
                map.containsKey(element.key) && map[element.key] == element.value
            override fun remove(element: MutableMap.MutableEntry<K, V>): Boolean =
                removeEntry(element.key, element.value)
            override fun clear() = map.clear()
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
                val snapshot = map.entries.map { (k, v) -> SnapshotEntry(k, v) }.iterator()
                return object : MutableIterator<MutableMap.MutableEntry<K, V>> {
                    private var last: SnapshotEntry? = null
                    override fun hasNext(): Boolean = snapshot.hasNext()
                    override fun next(): MutableMap.MutableEntry<K, V> = snapshot.next().also { last = it }
                    override fun remove() {
                        val e = last ?: throw IllegalStateException()
                        removeEntry(e.key, e.value)
                        last = null
                    }
                }
            }
        }

    override fun equals(other: Any?): Boolean = this === other || (other is Map<*, *> && map == other)
    override fun hashCode(): Int = map.hashCode()
    override fun toString(): String = map.toString()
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
