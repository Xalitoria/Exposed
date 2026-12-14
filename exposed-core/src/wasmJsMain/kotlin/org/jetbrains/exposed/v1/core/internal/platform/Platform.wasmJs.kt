package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import kotlin.coroutines.AbstractCoroutineContextElement

@InternalApi
actual val PlatformIoDispatcher: CoroutineDispatcher = Dispatchers.Default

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
    override fun iterator(): Iterator<T> = deque.toList().iterator()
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
