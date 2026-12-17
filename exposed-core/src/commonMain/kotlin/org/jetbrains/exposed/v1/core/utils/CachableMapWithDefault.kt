package org.jetbrains.exposed.v1.core.utils

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock

interface CacheWithDefault<K, V> {
    fun get(key: K): V
}

/** @suppress */
@InternalApi
class CachableMapWithDefault<K, V>(
    private val map: MutableMap<K, V> = mutableMapOf(),
    val default: (K) -> V
) : CacheWithDefault<K, V> {
    private val lock = PlatformLock()
    private val nullKeys = HashSet<K>()

    @Suppress("UNCHECKED_CAST")
    override fun get(key: K): V = lock.withLock {
        if (map.containsKey(key)) {
            return map[key] as V
        }
        if (key in nullKeys) {
            return null as V
        }
        val computed = default(key)
        if (computed == null) {
            nullKeys.add(key)
        } else {
            map[key] = computed
        }
        computed
    }
}
