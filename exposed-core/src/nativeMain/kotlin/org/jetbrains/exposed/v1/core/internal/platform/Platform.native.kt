@file:OptIn(
    kotlin.experimental.ExperimentalNativeApi::class,
    org.jetbrains.exposed.v1.core.InternalApi::class
)

package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.concurrent.atomics.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.native.ref.WeakReference

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.IO

private class ThreadLocalSlot(
    val owner: WeakReference<Any>,
    var value: Any?
)

@kotlin.native.concurrent.ThreadLocal
private object NativeThreadLocalRegistry {
    val slots = HashMap<Long, ThreadLocalSlot>()
    var opsSinceExpunge: Int = 0

    fun expungeStaleIfNeeded() {
        opsSinceExpunge++
        if (opsSinceExpunge >= 64) {
            opsSinceExpunge = 0
            val iter = slots.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.owner.get() == null) {
                    iter.remove()
                }
            }
        }
    }
}

private val nextThreadLocalId = AtomicLong(1L)

@InternalApi
actual class ConcurrentMap<K : Any, V : Any> actual constructor() : MutableMap<K, V> {
    private val lock = PlatformLock()
    private val map = HashMap<K, V>()

    actual override val size: Int get() = lock.withLock { map.size }
    actual override fun isEmpty(): Boolean = lock.withLock { map.isEmpty() }
    actual override fun containsKey(key: K): Boolean = lock.withLock { map.containsKey(key) }
    actual override fun containsValue(value: V): Boolean = lock.withLock { map.containsValue(value) }
    actual override operator fun get(key: K): V? = lock.withLock { map[key] }
    actual override fun put(key: K, value: V): V? = lock.withLock { map.put(key, value) }
    actual override fun remove(key: K): V? = lock.withLock { map.remove(key) }
    actual override fun putAll(from: Map<out K, V>) = lock.withLock { map.putAll(from) }
    actual override fun clear() = lock.withLock { map.clear() }

    actual fun putIfAbsent(key: K, value: V): V? = lock.withLock {
        val existing = map[key]
        if (existing == null) {
            map[key] = value
            null
        } else {
            existing
        }
    }

    private fun removeEntry(key: K, expectedValue: V): Boolean = lock.withLock {
        if (map.containsKey(key) && map[key] == expectedValue) {
            map.remove(key)
            true
        } else {
            false
        }
    }

    private inner class SnapshotEntry(
        override val key: K,
        private var cachedValue: V
    ) : MutableMap.MutableEntry<K, V> {
        override val value: V get() = cachedValue
        override fun setValue(newValue: V): V {
            val prev = lock.withLock { map.put(key, newValue) } ?: cachedValue
            cachedValue = newValue
            return prev
        }
        override fun equals(other: Any?): Boolean =
            other is Map.Entry<*, *> && other.key == key && other.value == cachedValue
        override fun hashCode(): Int = key.hashCode() xor cachedValue.hashCode()
        override fun toString(): String = "$key=$cachedValue"
    }

    actual override val keys: MutableSet<K>
        get() = object : AbstractMutableSet<K>() {
            override val size: Int get() = this@ConcurrentMap.size
            override fun add(element: K): Boolean = throw UnsupportedOperationException()
            override fun contains(element: K): Boolean = containsKey(element)
            override fun remove(element: K): Boolean = this@ConcurrentMap.remove(element) != null
            override fun clear() = this@ConcurrentMap.clear()
            override fun iterator(): MutableIterator<K> {
                val snapshot = lock.withLock { map.keys.toList() }.iterator()
                return object : MutableIterator<K> {
                    private var last: K? = null
                    override fun hasNext(): Boolean = snapshot.hasNext()
                    override fun next(): K = snapshot.next().also { last = it }
                    override fun remove() {
                        val k = last ?: throw IllegalStateException()
                        this@ConcurrentMap.remove(k)
                        last = null
                    }
                }
            }
        }

    actual override val values: MutableCollection<V>
        get() = object : AbstractMutableCollection<V>() {
            override val size: Int get() = this@ConcurrentMap.size
            override fun add(element: V): Boolean = throw UnsupportedOperationException()
            override fun contains(element: V): Boolean = containsValue(element)
            override fun remove(element: V): Boolean = lock.withLock {
                val iter = map.entries.iterator()
                while (iter.hasNext()) {
                    if (iter.next().value == element) {
                        iter.remove()
                        return@withLock true
                    }
                }
                false
            }
            override fun clear() = this@ConcurrentMap.clear()
            override fun iterator(): MutableIterator<V> {
                val snapshot = lock.withLock { map.entries.map { it.key to it.value } }.iterator()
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

    actual override val entries: MutableSet<MutableMap.MutableEntry<K, V>>
        get() = object : AbstractMutableSet<MutableMap.MutableEntry<K, V>>() {
            override val size: Int get() = this@ConcurrentMap.size
            override fun add(element: MutableMap.MutableEntry<K, V>): Boolean = throw UnsupportedOperationException()
            override fun contains(element: MutableMap.MutableEntry<K, V>): Boolean =
                lock.withLock { map[element.key] == element.value && map.containsKey(element.key) }
            override fun remove(element: MutableMap.MutableEntry<K, V>): Boolean =
                removeEntry(element.key, element.value)
            override fun clear() = this@ConcurrentMap.clear()
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<K, V>> {
                val snapshot = lock.withLock {
                    map.entries.map { (k, v) -> SnapshotEntry(k, v) }
                }.iterator()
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

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Map<*, *>) return false
        val snapshot = lock.withLock { HashMap(map) }
        return if (other is ConcurrentMap<*, *>) {
            other.lock.withLock { snapshot == other.map }
        } else {
            snapshot == other
        }
    }

    override fun hashCode(): Int = lock.withLock { map.hashCode() }

    override fun toString(): String = lock.withLock { map.toString() }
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
    actual override fun iterator(): Iterator<T> = lock.withLock { deque.toList().iterator() }
}

@InternalApi
actual class PlatformThreadLocal<T : Any> actual constructor() {
    private val id = nextThreadLocalId.fetchAndAdd(1L)
    private val weakSelf: WeakReference<Any> = WeakReference(this)

    @Suppress("UNCHECKED_CAST")
    actual fun get(): T? {
        NativeThreadLocalRegistry.expungeStaleIfNeeded()
        val slot = NativeThreadLocalRegistry.slots[id] ?: return null
        if (slot.owner.get() !== this) {
            NativeThreadLocalRegistry.slots.remove(id)
            return null
        }
        return slot.value as T?
    }

    actual fun set(value: T?) {
        NativeThreadLocalRegistry.expungeStaleIfNeeded()
        val slots = NativeThreadLocalRegistry.slots
        if (value == null) {
            slots.remove(id)
        } else {
            val existing = slots[id]
            if (existing != null && existing.owner.get() === this) {
                existing.value = value
            } else {
                slots[id] = ThreadLocalSlot(weakSelf, value)
            }
        }
    }

    actual fun remove() {
        NativeThreadLocalRegistry.slots.remove(id)
        NativeThreadLocalRegistry.expungeStaleIfNeeded()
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
