package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.wasm.ExperimentalWasmInterop
import kotlin.wasm.WasmImport
import kotlin.wasm.unsafe.UnsafeWasmMemoryApi
import kotlin.wasm.unsafe.withScopedMemoryAllocator

@OptIn(ExperimentalWasmInterop::class)
@WasmImport("wasi_snapshot_preview1", "random_get")
private external fun wasiRandomGet(bufPtr: Int, bufLen: Int): Int

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.Default

private const val WASI_RANDOM_CHUNK_SIZE = 65536

@OptIn(UnsafeWasmMemoryApi::class, ExperimentalWasmInterop::class)
@InternalApi
actual fun secureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "size must be non-negative: $size" }
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    val bufSize = minOf(WASI_RANDOM_CHUNK_SIZE, size)
    withScopedMemoryAllocator { allocator ->
        val ptr = allocator.allocate(bufSize)
        try {
            val ptrAddr = ptr.address.toInt()
            var offset = 0
            while (offset < size) {
                val chunkLen = minOf(bufSize, size - offset)
                val errno = wasiRandomGet(ptrAddr, chunkLen)
                check(errno == 0) { "WASI random_get failed with errno=$errno" }
                for (i in 0 until chunkLen) {
                    out[offset + i] = (ptr + i).loadByte()
                }
                offset += chunkLen
            }
        } finally {
            for (i in 0 until bufSize) {
                (ptr + i).storeByte(0)
            }
        }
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
