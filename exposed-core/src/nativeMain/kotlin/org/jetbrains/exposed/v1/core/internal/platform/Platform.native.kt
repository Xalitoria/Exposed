package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.IO

@kotlin.native.concurrent.ThreadLocal
private object NativeThreadLocalRegistry {
    val values = HashMap<Long, Any?>()
}

private val nextThreadLocalId = AtomicLong(1L)

@InternalApi
actual class PlatformLock actual constructor() {
    private val state = AtomicInt(0)

    actual fun lock() {
        while (!state.compareAndSet(0, 1)) {
            // Spin until lock is released
        }
    }

    actual fun unlock() {
        state.store(0)
    }
}

@InternalApi
actual class ConcurrentMap<K : Any, V : Any> actual constructor() : MutableMap<K, V> {
    private val lock = PlatformLock()
    private val map = HashMap<K, V>()

    override val size: Int get() = lock.withLock { map.size }
    override fun isEmpty(): Boolean = lock.withLock { map.isEmpty() }
    override fun containsKey(key: K): Boolean = lock.withLock { map.containsKey(key) }
    override fun containsValue(value: V): Boolean = lock.withLock { map.containsValue(value) }
    override operator fun get(key: K): V? = lock.withLock { map[key] }
    override fun put(key: K, value: V): V? = lock.withLock { map.put(key, value) }
    override fun remove(key: K): V? = lock.withLock { map.remove(key) }
    override fun putAll(from: Map<out K, V>) = lock.withLock { map.putAll(from) }
    override fun clear() = lock.withLock { map.clear() }

    actual fun putIfAbsent(key: K, value: V): V? = lock.withLock {
        val existing = map[key]
        if (existing == null) {
            map[key] = value
            null
        } else {
            existing
        }
    }

    override val keys: MutableSet<K> get() = lock.withLock { map.keys.toMutableSet() }
    override val values: MutableCollection<V> get() = lock.withLock { map.values.toMutableList() }
    override val entries: MutableSet<MutableMap.MutableEntry<K, V>> get() = lock.withLock { map.entries.toMutableSet() }
}

@InternalApi
actual class ConcurrentDeque<T : Any> actual constructor() : Iterable<T> {
    private val lock = PlatformLock()
    private val deque = ArrayDeque<T>()

    actual val size: Int get() = lock.withLock { deque.size }
    actual fun isEmpty(): Boolean = lock.withLock { deque.isEmpty() }
    actual fun addFirst(element: T) = lock.withLock { deque.addFirst(element) }
    actual fun addLast(element: T) = lock.withLock { deque.addLast(element) }
    actual fun firstOrNull(): T? = lock.withLock { deque.firstOrNull() }
    actual fun lastOrNull(): T? = lock.withLock { deque.lastOrNull() }
    actual fun removeFirstOrNull(): T? = lock.withLock { deque.removeFirstOrNull() }
    actual fun removeLastOrNull(): T? = lock.withLock { deque.removeLastOrNull() }
    actual fun remove(element: T): Boolean = lock.withLock { deque.remove(element) }
    actual operator fun contains(element: T): Boolean = lock.withLock { deque.contains(element) }
    actual fun clear() = lock.withLock { deque.clear() }
    override fun iterator(): Iterator<T> = lock.withLock { deque.toList().iterator() }
}

@InternalApi
actual class PlatformThreadLocal<T : Any> actual constructor() {
    private val id = nextThreadLocalId.fetchAndAdd(1L)

    @Suppress("UNCHECKED_CAST")
    actual fun get(): T? = NativeThreadLocalRegistry.values[id] as T?

    actual fun set(value: T?) {
        if (value == null) {
            NativeThreadLocalRegistry.values.remove(id)
        } else {
            NativeThreadLocalRegistry.values[id] = value
        }
    }

    actual fun remove() {
        NativeThreadLocalRegistry.values.remove(id)
    }
}

@InternalApi
actual class TransactionContextElement actual constructor(
    actual val transaction: Transaction
) : AbstractCoroutineContextElement(TransactionContextElementKey)
