package org.jetbrains.exposed.v1.core.utils

import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock

interface CacheWithSuspendableDefault<K : Any, V : Any> {
    suspend fun get(key: K): V
}

/** @suppress */
@InternalApi
class CachableMapWithSuspendableDefault<K : Any, V : Any>(
    private val map: MutableMap<K, V> = ConcurrentMap(),
    val default: suspend (K) -> V
) : CacheWithSuspendableDefault<K, V> {
    private val lock = PlatformLock()
    private val inFlight = HashMap<K, CompletableDeferred<V>>()

    override suspend fun get(key: K): V {
        var owned: CompletableDeferred<V>? = null
        val existing = lock.withLock {
            map[key]?.let { return it }
            inFlight.getOrPut(key) {
                CompletableDeferred<V>().also { owned = it }
            }
        }

        val deferred = owned ?: return existing.await()
        return try {
            val computed = default(key)
            val winner = lock.withLock {
                val result = map[key] ?: computed.also { map[key] = it }
                if (inFlight[key] === deferred) {
                    inFlight.remove(key)
                }
                result
            }
            deferred.complete(winner)
            winner
        } catch (t: Throwable) {
            lock.withLock {
                if (inFlight[key] === deferred) {
                    inFlight.remove(key)
                }
            }
            deferred.completeExceptionally(t)
            throw t
        }
    }
}
