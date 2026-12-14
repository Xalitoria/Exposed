package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.driver.KmpTransaction
import org.jetbrains.exposed.v1.driver.currentKmpTransaction

/**
 * Per-transaction identity map and dirty-entity tracker for pure Kotlin Multiplatform DAO entities.
 */
class EntityCache {
    private val data = LinkedHashMap<IdTable<*>, LinkedHashMap<Any, Entity<*>>>()
    private val dirty = LinkedHashSet<Entity<*>>()

    @Suppress("UNCHECKED_CAST")
    fun <ID : Any, T : Entity<ID>> find(table: IdTable<ID>, id: ID): T? =
        data[table]?.get(id) as T?

    fun <ID : Any> store(table: IdTable<ID>, entity: Entity<ID>) {
        data.getOrPut(table) { LinkedHashMap() }[entity.id.value] = entity
    }

    fun <ID : Any> remove(table: IdTable<ID>, entity: Entity<ID>) {
        data[table]?.remove(entity.id.value)
        dirty.remove(entity)
    }

    internal fun markDirty(entity: Entity<*>) {
        dirty.add(entity)
    }

    internal fun clearDirty(entity: Entity<*>) {
        dirty.remove(entity)
    }

    /** Flushes all modified entities tracked by this cache to the database. */
    suspend fun flush() {
        val snapshot = dirty.toList()
        for (entity in snapshot) {
            entity.flush()
        }
    }

    fun clear() {
        data.clear()
        dirty.clear()
    }

    companion object {
        private val CACHE_KEY = Key<EntityCache>()

        fun forTransaction(tx: KmpTransaction = currentKmpTransaction()): EntityCache =
            tx.getOrCreate(CACHE_KEY) { EntityCache() }
    }
}

/** Flushes all modified DAO entities in the current transaction's [EntityCache]. */
suspend fun KmpTransaction.flushEntityCache() {
    EntityCache.forTransaction(this).flush()
}
