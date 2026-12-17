@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.js.JsAny
import kotlin.js.js

private fun wasmJsAllocUint8Array(len: Int): JsAny = js("new Uint8Array(len)")

private fun wasmJsFillRandomBytes(buf: JsAny, len: Int): Boolean =
    js("(() => { const c = typeof globalThis !== 'undefined' ? globalThis.crypto : undefined; if (!c || typeof c.getRandomValues !== 'function') { return false; } const view = len === buf.length ? buf : buf.subarray(0, len); c.getRandomValues(view); return true; })()")

private fun wasmJsUint8Get(arr: JsAny, i: Int): Int = js("arr[i]")

private fun wasmJsUint8Zero(arr: JsAny): Unit = js("(() => { arr.fill(0); })()")

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.Default

@InternalApi
actual fun secureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "size must be non-negative: $size" }
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    val bufSize = minOf(65536, size)
    val buf = wasmJsAllocUint8Array(bufSize)
    try {
        var offset = 0
        while (offset < size) {
            val chunkLen = minOf(bufSize, size - offset)
            val filled = try {
                wasmJsFillRandomBytes(buf, chunkLen)
            } catch (e: Throwable) {
                throw IllegalStateException("Web Crypto API (globalThis.crypto.getRandomValues) failed: ${e.message}", e)
            }
            check(filled) { "Web Crypto API (globalThis.crypto.getRandomValues) is not available" }
            for (i in 0 until chunkLen) {
                out[offset + i] = wasmJsUint8Get(buf, i).toByte()
            }
            offset += chunkLen
        }
    } finally {
        wasmJsUint8Zero(buf)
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
    private val delegate: SnapshotMutableMap<K, V>
) : MutableMap<K, V> by delegate {
    actual constructor() : this(SnapshotMutableMap())

    actual fun putIfAbsent(key: K, value: V): V? = delegate.putIfAbsent(key, value)
    override fun equals(other: Any?): Boolean = this === other || (other is Map<*, *> && delegate == other)
    override fun hashCode(): Int = delegate.hashCode()
    override fun toString(): String = delegate.toString()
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
