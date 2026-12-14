package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.driver.KmpTransaction
import org.jetbrains.exposed.v1.driver.currentKmpTransaction

/**
 * Per-transaction identity map and dirty-entity tracker for pure Kotlin Multiplatform DAO entities.
 *
 * Automatically attaches to its owning [KmpTransaction] to:
 * - Flush dirty entities prior to commit (`beforeCommit` hook) and before DAO queries
 * - Clear cached state on rollback (`afterRollback` hook)
 * - Invalidate stale cached entities when raw DSL `UPDATE`/`DELETE`/`TRUNCATE` statements touch their tables
 * - Bound per-entity-class cache size via `db.config.maxEntitiesToStoreInCachePerEntity`
 */
class EntityCache(
    private val maxEntitiesPerClass: Int = Int.MAX_VALUE
) {
    private val data = LinkedHashMap<EntityClass<*, *>, LinkedHashMap<Any, Entity<*>>>()
    private val dirty = LinkedHashSet<Entity<*>>()
    internal var inInternalFlush: Boolean = false
        private set

    internal inline fun <R> withInternalFlush(block: () -> R): R {
        val prev = inInternalFlush
        inInternalFlush = true
        try {
            return block()
        } finally {
            inInternalFlush = prev
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun <ID : Any, T : Entity<ID>> find(entityClass: EntityClass<ID, T>, id: ID): T? =
        data[entityClass]?.get(id) as T?

    @Suppress("UNCHECKED_CAST")
    fun <ID : Any, T : Entity<ID>> find(table: IdTable<ID>, id: ID): T? {
        for ((klass, map) in data) {
            if (klass.table == table) {
                return map[id] as T?
            }
        }
        return null
    }

    fun <ID : Any> store(entityClass: EntityClass<ID, *>, entity: Entity<ID>) {
        val classMap = data.getOrPut(entityClass) { LinkedHashMap() }
        val key = entity.id.value
        classMap[key] = entity
        enforceCacheLimit(classMap)
    }

    fun <ID : Any> store(table: IdTable<ID>, entity: Entity<ID>) {
        store(entity.klass, entity)
    }

    fun <ID : Any> remove(entityClass: EntityClass<ID, *>, entity: Entity<ID>) {
        data[entityClass]?.remove(entity.id.value)
        dirty.remove(entity)
    }

    fun <ID : Any> remove(table: IdTable<ID>, entity: Entity<ID>) {
        remove(entity.klass, entity)
    }

    internal fun markDirty(entity: Entity<*>) {
        dirty.add(entity)
    }

    internal fun clearDirty(entity: Entity<*>) {
        dirty.remove(entity)
    }

    /** Evicts non-dirty cached entities belonging to any of [tables] (e.g. after raw DSL mutations). */
    internal fun invalidateTables(tables: Collection<Table>) {
        if (tables.isEmpty() || data.isEmpty()) return
        val tableSet = tables.toSet()
        for ((klass, classMap) in data) {
            if (klass.table in tableSet) {
                val iter = classMap.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.value !in dirty) {
                        iter.remove()
                    }
                }
            }
        }
    }

    private fun enforceCacheLimit(classMap: LinkedHashMap<Any, Entity<*>>) {
        if (maxEntitiesPerClass <= 0 || maxEntitiesPerClass == Int.MAX_VALUE) return
        if (classMap.size <= maxEntitiesPerClass) return
        val iter = classMap.entries.iterator()
        while (classMap.size > maxEntitiesPerClass && iter.hasNext()) {
            val entry = iter.next()
            if (entry.value !in dirty) {
                iter.remove()
            }
        }
    }

    /** Flushes all modified entities tracked by this cache to the database. */
    suspend fun flush() {
        if (dirty.isEmpty()) return
        val snapshot = dirty.toList()
        for (entity in snapshot) {
            if (entity in dirty && !entity.isDeleted) {
                entity.flush()
            }
        }
    }

    /** Flushes all modified entities belonging to [table] tracked by this cache. */
    suspend fun flush(table: IdTable<*>) {
        if (dirty.isEmpty()) return
        val snapshot = dirty.filter { it.table == table }
        for (entity in snapshot) {
            if (entity in dirty && !entity.isDeleted) {
                entity.flush()
            }
        }
    }

    fun clear() {
        data.clear()
        dirty.clear()
    }

    companion object {
        private val CACHE_KEY = Key<EntityCache>()

        fun forTransaction(tx: KmpTransaction = currentKmpTransaction()): EntityCache =
            tx.getOrCreate(CACHE_KEY) {
                val limit = tx.db.config.maxEntitiesToStoreInCachePerEntity
                val cache = EntityCache(maxEntitiesPerClass = limit)

                // Auto-flush dirty entities before transaction commit
                tx.registerBeforeCommitHook {
                    cache.flush()
                }

                // Clear cache after rollback so stale/uncommitted entity state is never reused
                tx.registerAfterRollbackHook {
                    cache.clear()
                }

                // For nested savepoint commits, invalidate affected tables in outer cache so it sees updates
                tx.outerTransaction?.let { outer ->
                    tx.registerAfterCommitHook {
                        val outerCache = outer.getUserData(CACHE_KEY)
                        if (outerCache != null && cache.data.isNotEmpty()) {
                            val touchedTables = cache.data.keys.map { it.table }
                            outerCache.invalidateTables(touchedTables)
                        }
                    }
                }

                // Invalidate cached entities when raw DSL UPDATE/DELETE/TRUNCATE mutates their table
                tx.registerInterceptor(object : StatementInterceptor {
                    override fun afterExecution(
                        transaction: Transaction,
                        contexts: List<StatementContext>,
                        executedStatement: PreparedStatementApi
                    ) {
                        if (cache.inInternalFlush) return
                        for (ctx in contexts) {
                            when (ctx.statement.type) {
                                StatementType.UPDATE,
                                StatementType.DELETE,
                                StatementType.MERGE,
                                StatementType.TRUNCATE -> cache.invalidateTables(ctx.statement.targets)
                                else -> Unit
                            }
                        }
                    }
                })

                cache
            }
    }
}

/** Flushes all modified DAO entities in the current transaction's [EntityCache]. */
suspend fun KmpTransaction.flushEntityCache() {
    EntityCache.forTransaction(this).flush()
}
