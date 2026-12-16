@file:Suppress("UnsafeCastFromDynamic")

package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.khronos.webgl.Uint8Array
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.Default

@InternalApi
actual fun secureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "size must be non-negative: $size" }
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    // Web Crypto getRandomValues has a 65536-byte per-call quota
    var offset = 0
    while (offset < size) {
        val chunkLen = minOf(65536, size - offset)
        val arr = Uint8Array(chunkLen)
        val filled: Boolean = js(
            """
            (function(a) {
                if (typeof globalThis !== 'undefined' && globalThis.crypto && typeof globalThis.crypto.getRandomValues === 'function') {
                    globalThis.crypto.getRandomValues(a);
                    return true;
                }
                if (typeof process !== 'undefined' && typeof process.getBuiltinModule === 'function') {
                    var c = process.getBuiltinModule('node:crypto');
                    if (c && typeof c.randomFillSync === 'function') {
                        c.randomFillSync(a);
                        return true;
                    }
                }
                return false;
            })(arr)
            """
        ) as Boolean
        check(filled) { "No cryptographically secure random generator (Web Crypto / node:crypto) available in JS runtime" }
        val dyn: dynamic = arr
        for (i in 0 until chunkLen) {
            out[offset + i] = (dyn[i] as Int).toByte()
        }
        offset += chunkLen
    }
    return out
}

@InternalApi
actual class PlatformLock actual constructor() {
    actual fun lock() {}
    actual fun unlock() {}
}

@InternalApi
actual class ConcurrentMap<K : Any, V : Any> private constructor(
    private val delegate: HashMap<K, V>
) : MutableMap<K, V> by delegate {
    actual constructor() : this(HashMap())

    actual fun putIfAbsent(key: K, value: V): V? {
        val existing = delegate[key]
        if (existing == null) {
            delegate[key] = value
            return null
        }
        return existing
    }
}

@InternalApi
actual class ConcurrentDeque<T : Any> actual constructor() : Iterable<T> {
    private val deque = ArrayDeque<T>()

    actual val size: Int get() = deque.size
    actual fun isEmpty(): Boolean = deque.isEmpty()
    actual fun addFirst(element: T) = deque.addFirst(element)
    actual fun addLast(element: T) = deque.addLast(element)
    actual fun firstOrNull(): T? = deque.firstOrNull()
    actual fun lastOrNull(): T? = deque.lastOrNull()
    actual fun removeFirstOrNull(): T? = deque.removeFirstOrNull()
    actual fun removeLastOrNull(): T? = deque.removeLastOrNull()
    actual fun remove(element: T): Boolean = deque.remove(element)
    actual operator fun contains(element: T): Boolean = deque.contains(element)
    actual fun clear() = deque.clear()
    actual override fun iterator(): Iterator<T> = deque.toList().iterator()
}

@InternalApi
actual class PlatformThreadLocal<T : Any> actual constructor() {
    private var value: T? = null
    actual fun get(): T? = value
    actual fun set(value: T?) {
        this.value = value
    }
    actual fun remove() {
        this.value = null
    }
}

@InternalApi
actual class TransactionContextElement actual constructor(
    actual val transaction: Transaction
) : AbstractCoroutineContextElement(TransactionContextElementKey)

@InternalApi
actual fun transactionCoroutineContext(
    transaction: Transaction,
    parentContext: CoroutineContext
): CoroutineContext = nonJvmTransactionCoroutineContext(transaction, parentContext)
