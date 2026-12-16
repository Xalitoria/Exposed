package org.jetbrains.exposed.v1.core.utils

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap

interface CacheWithSuspendableDefault<K : Any, V : Any> {
    suspend fun get(key: K): V
}

/** @suppress */
@InternalApi
class CachableMapWithSuspendableDefault<K : Any, V : Any>(
    private val map: MutableMap<K, V> = ConcurrentMap(),
    val default: suspend (K) -> V
) : CacheWithSuspendableDefault<K, V> {
    override suspend fun get(key: K): V {
        map[key]?.let { return it }
        val computed = default(key)
        return if (map is ConcurrentMap<K, V>) {
            map.putIfAbsent(key, computed) ?: computed
        } else {
            map[key] ?: computed.also { map[key] = it }
        }
    }
}
