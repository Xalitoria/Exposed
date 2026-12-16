package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock
import org.jetbrains.exposed.v1.core.statements.DeleteStatement
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.driver.KmpTransaction
import org.jetbrains.exposed.v1.driver.currentCoroutineKmpTransaction
import org.jetbrains.exposed.v1.driver.currentKmpTransaction
import kotlin.concurrent.atomics.AtomicBoolean

/**
 * Per-transaction identity map and dirty-entity tracker for pure Kotlin Multiplatform DAO entities.
 *
 * Automatically attaches to its owning [KmpTransaction] to:
 * - Flush dirty entities prior to commit (`beforeCommit` hook) and before DAO queries in deterministic order
 * - Clear cached state on rollback (`afterRollback` hook)
 * - Invalidate touched tables in the enclosing transaction's cache when a nested savepoint commits
 * - Invalidate stale cached entities when raw DSL `UPDATE`/`DELETE`/`MERGE`/`TRUNCATE` statements touch their tables
 * - Bound per-entity-class cache size via LRU eviction using `db.config.maxEntitiesToStoreInCachePerEntity`
 *   (values `<= 0` disable caching of clean entities while continuing to track dirty entities until flush)
 */
@OptIn(InternalApi::class)
class EntityCache(
    private val maxEntitiesPerClass: Int = Int.MAX_VALUE
) {
    private class ClassBucket {
        /** Clean cached entities in LRU order (eldest first, most recently used last). */
        val clean = LinkedHashMap<Any, Entity<*>>()

        /** Dirty cached entities pinned until flushed or removed. */
        val dirty = LinkedHashMap<Any, Entity<*>>()

        fun findAndPromote(id: Any): Entity<*>? {
            dirty[id]?.let { return it }
            val found = clean.remove(id) ?: return null
            clean[id] = found
            return found
        }
    }

    private val lock = PlatformLock()
    private val data = LinkedHashMap<EntityClass<*, *>, ClassBucket>()
    private val dirty = LinkedHashSet<Entity<*>>()
    private val touchedTables = LinkedHashSet<Table>()
    private val internalTokens = mutableListOf<Any>()
    private val hooksRegistered = AtomicBoolean(false)
    internal var transaction: KmpTransaction? = null

    internal fun registerInternalToken(token: Any) = lock.withLock {
        internalTokens.add(token)
    }

    internal fun unregisterInternalToken(token: Any) = lock.withLock {
        val idx = internalTokens.indexOfFirst { it === token }
        if (idx >= 0) {
            internalTokens.removeAt(idx)
        }
    }

    internal fun isInternalStatement(statement: Statement<*>): Boolean = lock.withLock {
        internalTokens.any { token ->
            token === statement || (statement is DeleteStatement && token === statement.where)
        }
    }

    internal fun recordTouchedTable(table: Table) = lock.withLock {
        touchedTables.add(table)
    }

    private fun snapshotTouchedTables(): List<Table> = lock.withLock {
        if (touchedTables.isEmpty()) emptyList() else touchedTables.toList()
    }

    @Suppress("UNCHECKED_CAST")
    fun <ID : Any, T : Entity<ID>> find(entityClass: EntityClass<ID, T>, id: ID): T? = lock.withLock {
        data[entityClass]?.findAndPromote(id) as T?
    }

    @Suppress("UNCHECKED_CAST")
    fun <ID : Any, T : Entity<ID>> find(table: IdTable<ID>, id: ID): T? = lock.withLock {
        for ((klass, bucket) in data) {
            if (klass.table == table) {
                return@withLock bucket.findAndPromote(id) as T?
            }
        }
        null
    }

    fun <ID : Any> store(entityClass: EntityClass<ID, *>, entity: Entity<ID>) = lock.withLock {
        transaction?.let { tx ->
            val owner = entity.owningTransaction
            if (owner == null) {
                entity.owningTransaction = tx
            } else {
                check(owner === tx) {
                    "Entity ${entity.table.tableName}#${entity.id._value} belongs to a different transaction"
                }
            }
        }
        val key = entity.id.value
        touchedTables.add(entityClass.table)
        val bucket = data.getOrPut(entityClass) { ClassBucket() }
        if (entity in dirty) {
            bucket.clean.remove(key)
            bucket.dirty[key] = entity
            enforceCacheLimit(bucket)
        } else {
            bucket.dirty.remove(key)
            if (maxEntitiesPerClass <= 0) {
                bucket.clean.clear()
            } else {
                bucket.clean.remove(key)
                bucket.clean[key] = entity
                enforceCacheLimit(bucket)
            }
        }
    }

    fun <ID : Any> store(table: IdTable<ID>, entity: Entity<ID>) {
        store(entity.klass, entity)
    }

    fun <ID : Any> remove(entityClass: EntityClass<ID, *>, entity: Entity<ID>) = lock.withLock {
        dirty.remove(entity)
        val key = entity.id._value ?: return@withLock
        val bucket = data[entityClass] ?: return@withLock
        bucket.clean.remove(key)
        bucket.dirty.remove(key)
    }

    fun <ID : Any> remove(table: IdTable<ID>, entity: Entity<ID>) {
        remove(entity.klass, entity)
    }

    internal fun markDirty(entity: Entity<*>) = lock.withLock {
        dirty.add(entity)
        touchedTables.add(entity.table)
        val key = entity.id._value ?: return@withLock
        val klass = entity.klassOrNull() ?: return@withLock
        val bucket = data.getOrPut(klass) { ClassBucket() }
        bucket.clean.remove(key)
        bucket.dirty[key] = entity
        enforceCacheLimit(bucket)
    }

    internal fun clearDirty(entity: Entity<*>) = lock.withLock {
        dirty.remove(entity)
        val key = entity.id._value ?: return@withLock
        val klass = entity.klassOrNull() ?: return@withLock
        val bucket = data[klass] ?: return@withLock
        val removed = bucket.dirty.remove(key)
        if (removed != null && !entity.isDeleted && maxEntitiesPerClass > 0) {
            bucket.clean.remove(key)
            bucket.clean[key] = entity
            enforceCacheLimit(bucket)
        }
    }

    /**
     * Evicts cached entities belonging to any of [tables] (e.g. after raw DSL mutations).
     *
     * When [includeDirty] is `true` (e.g. for `TRUNCATE` or unqualified `DELETE`), dirty entries for those
     * tables are also cleared.
     */
    internal fun invalidateTables(tables: Collection<Table>, includeDirty: Boolean = false) = lock.withLock {
        if (tables.isEmpty()) return@withLock
        touchedTables.addAll(tables)
        if (data.isEmpty() && (!includeDirty || dirty.isEmpty())) return@withLock
        val singleTable = if (tables.size == 1) tables.first() else null
        val tableSet = if (singleTable == null) tables.toHashSet() else null
        fun matches(table: Table): Boolean = if (singleTable != null) table == singleTable else table in tableSet!!

        for ((klass, bucket) in data) {
            if (matches(klass.table)) {
                bucket.clean.clear()
                if (includeDirty && bucket.dirty.isNotEmpty()) {
                    for (entity in bucket.dirty.values) {
                        dirty.remove(entity)
                    }
                    bucket.dirty.clear()
                }
            }
        }
        if (includeDirty && dirty.isNotEmpty()) {
            dirty.removeAll { matches(it.table) }
        }
    }

    private fun enforceCacheLimit(bucket: ClassBucket) {
        if (maxEntitiesPerClass == Int.MAX_VALUE) return
        if (maxEntitiesPerClass <= 0) {
            bucket.clean.clear()
            return
        }
        if (bucket.clean.isEmpty()) return
        val iter = bucket.clean.entries.iterator()
        while (bucket.clean.size + bucket.dirty.size > maxEntitiesPerClass && iter.hasNext()) {
            iter.next()
            iter.remove()
        }
    }

    /** Flushes all modified entities tracked by this cache to the database in deterministic `(table, id)` order. */
    suspend fun flush() {
        val snapshot = lock.withLock {
            if (dirty.isEmpty()) return
            dirty.sortedWith(compareBy({ it.table.tableName }, { it.id._value?.toString() ?: "" }))
        }
        for (entity in snapshot) {
            val shouldFlush = lock.withLock { entity in dirty && !entity.isDeleted }
            if (shouldFlush) {
                entity.flush()
            }
        }
    }

    /** Flushes all modified entities belonging to [table] tracked by this cache in deterministic `id` order. */
    suspend fun flush(table: IdTable<*>) {
        val snapshot = lock.withLock {
            if (dirty.isEmpty()) return
            dirty.filter { it.table == table }.sortedBy { it.id._value?.toString() ?: "" }
        }
        for (entity in snapshot) {
            val shouldFlush = lock.withLock { entity in dirty && !entity.isDeleted }
            if (shouldFlush) {
                entity.flush()
            }
        }
    }

    fun clear() = lock.withLock {
        data.clear()
        dirty.clear()
        touchedTables.clear()
    }

    private fun attachHooks(tx: KmpTransaction) {
        // Auto-flush dirty entities before transaction commit
        tx.registerBeforeCommitHook {
            flush()
        }

        // Clear cache after rollback so stale/uncommitted entity state is never reused
        tx.registerAfterRollbackHook {
            clear()
        }

        // For nested savepoint commits, invalidate affected tables in outer cache even if clean/dirty maps are empty
        tx.outerTransaction?.let { outer ->
            tx.registerAfterCommitHook {
                val outerCache = outer.getUserData(CACHE_KEY)
                if (outerCache != null) {
                    val touched = snapshotTouchedTables()
                    if (touched.isNotEmpty()) {
                        outerCache.invalidateTables(touched)
                    }
                }
            }
        }

        // Invalidate cached entities when raw DSL UPDATE/DELETE/MERGE/TRUNCATE mutates their table
        tx.registerInterceptor(object : StatementInterceptor {
            override fun afterExecution(
                transaction: Transaction,
                contexts: List<StatementContext>,
                executedStatement: PreparedStatementApi
            ) {
                for (ctx in contexts) {
                    val stmt = ctx.statement
                    if (isInternalStatement(stmt)) continue
                    when (stmt.type) {
                        StatementType.UPDATE,
                        StatementType.MERGE -> invalidateTables(stmt.targets)
                        StatementType.DELETE -> {
                            val unqualified = stmt is DeleteStatement && stmt.where == null
                            invalidateTables(stmt.targets, includeDirty = unqualified)
                        }
                        StatementType.TRUNCATE -> invalidateTables(stmt.targets, includeDirty = true)
                        else -> Unit
                    }
                }
            }
        })
    }

    companion object {
        private val CACHE_KEY = Key<EntityCache>()

        /** Returns the [EntityCache] bound to [tx], attaching transaction lifecycle hooks at most once. */
        fun forTransaction(tx: KmpTransaction = currentKmpTransaction()): EntityCache {
            val cache = tx.getOrCreate(CACHE_KEY) {
                EntityCache(maxEntitiesPerClass = tx.db.config.maxEntitiesToStoreInCachePerEntity).also {
                    it.transaction = tx
                }
            }
            if (cache.hooksRegistered.compareAndSet(false, true)) {
                cache.attachHooks(tx)
            }
            return cache
        }

        /** Returns the [EntityCache] bound to the active coroutine [KmpTransaction]. */
        suspend fun forCurrentTransaction(): EntityCache = forTransaction(currentCoroutineKmpTransaction())
    }
}

/** Flushes all modified DAO entities in the current transaction's [EntityCache]. */
suspend fun KmpTransaction.flushEntityCache() {
    EntityCache.forTransaction(this).flush()
}
