package org.jetbrains.exposed.v1.dao

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.AbstractQuery
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.CompositeColumn
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.NullableColumnWithTransform
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryParameter
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.transactions.suspend.TransactionCoroutineContext
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.driver.KmpTransaction
import org.jetbrains.exposed.v1.driver.currentCoroutineKmpTransaction
import org.jetbrains.exposed.v1.driver.currentCoroutineKmpTransactionOrNull
import org.jetbrains.exposed.v1.driver.currentKmpTransaction
import org.jetbrains.exposed.v1.driver.deleteWhere
import org.jetbrains.exposed.v1.driver.insert
import org.jetbrains.exposed.v1.driver.selectAll
import org.jetbrains.exposed.v1.driver.update
import kotlin.concurrent.atomics.AtomicInt
import kotlin.reflect.KProperty
import kotlin.uuid.Uuid

private object PendingIdSequence {
    private val next = AtomicInt(1)
    fun nextCode(): Int = next.fetchAndAdd(1)
}

/**
 * Deferred [EntityID] whose backing value is populated once [EntityClass.new] completes the database `INSERT`.
 *
 * Two unsaved [PendingEntityID] instances with `_value == null` are never considered equal unless identical.
 * While unsaved, [hashCode] returns a unique per-instance sequence number; once `_value` is populated on insert,
 * [hashCode] delegates to `_value.hashCode()` so it remains consistent with `EntityID(persistedValue, table)` in
 * hash-based collections. Consequently, do not insert an unsaved entity or its [PendingEntityID] into a [HashSet] or
 * [HashMap] inside [EntityClass.new] if the collection must still locate it after the insert finishes.
 */
private class PendingEntityID<T : Any>(table: IdTable<T>, id: T?) : EntityID<T>(table, id) {
    private val pendingHash: Int = PendingIdSequence.nextCode()

    internal fun pendingHashCode(): Int = pendingHash

    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other !is EntityID<*> -> false
        else -> {
            val thisVal = _value
            val otherVal = other._value
            thisVal != null && otherVal != null && thisVal == otherVal && table == other.table
        }
    }

    override fun hashCode(): Int = _value?.hashCode() ?: pendingHash

    override fun toString(): String = _value?.toString() ?: "PendingEntityID(${table.tableName}@$pendingHash)"
}

/**
 * Single-use wrapper around an [IColumnType] used during [Entity.flush] so [valueToDB] is evaluated at most once
 * (avoiding double encryption or duplicate serialization when updating the cached [ResultRow] in place), while
 * delegating [setParameter] directly to [delegate] so drivers observe the original column type.
 */
private class CachingDbValueColumnType(
    private val delegate: IColumnType<Any>
) : IColumnType<Any> by delegate {
    var hasConverted: Boolean = false
        private set
    var convertedValue: Any? = null
        private set

    override fun valueToDB(value: Any?): Any? {
        if (!hasConverted) {
            convertedValue = delegate.valueToDB(value)
            hasConverted = true
        }
        return convertedValue
    }

    override fun notNullValueToDB(value: Any): Any {
        if (!hasConverted) {
            val converted = delegate.notNullValueToDB(value)
            convertedValue = converted
            hasConverted = true
            return converted
        }
        return convertedValue!!
    }

    override fun setParameter(stmt: PreparedStatementApi, index: Int, value: Any?) {
        delegate.setParameter(stmt, index, value)
    }
}

/**
 * Pure Kotlin Multiplatform, reflection-free DAO entity base class.
 *
 * Each loaded or created entity is pinned to its owning [KmpTransaction]; mutating, flushing, refreshing,
 * or deleting an entity from a different transaction fails with [IllegalStateException].
 *
 * Subclasses delegate properties directly to columns of their [IdTable]:
 * ```kotlin
 * class Player(id: EntityID<Int>) : IntEntity(id) {
 *     companion object : IntEntityClass<Player>(Players, ::Player)
 *     var name by Players.name
 *     var score by Players.score
 * }
 * ```
 */
open class Entity<ID : Any>(val id: EntityID<ID>) {
    internal lateinit var klass: EntityClass<ID, Entity<ID>>
    internal var owningTransaction: KmpTransaction? = null
    internal var readValues: ResultRow? = null
    internal var _writeValues: LinkedHashMap<Column<Any?>, Any?>? = null
        private set
    internal val writeValues: LinkedHashMap<Column<Any?>, Any?>
        get() = _writeValues ?: LinkedHashMap<Column<Any?>, Any?>().also { _writeValues = it }
    internal var isNew: Boolean = false
    var isDeleted: Boolean = false
        internal set

    val table: IdTable<ID> get() = id.table

    internal fun klassOrNull(): EntityClass<ID, Entity<ID>>? = if (::klass.isInitialized) klass else null

    private fun checkNotDeleted() {
        check(!isDeleted) { "Entity ${table.tableName}#${id._value} has already been deleted" }
    }

    private fun checkSaved(operation: String) {
        check(!isNew) { "Cannot $operation an unsaved entity (${table.tableName})" }
    }

    private fun checkOwningTransaction(activeTx: KmpTransaction) {
        val owner = owningTransaction
        check(owner == null || owner === activeTx) {
            "Entity ${table.tableName}#${id._value} belongs to a different transaction"
        }
    }

    /** Reads a column value from pending writes or the loaded [ResultRow]. */
    @Suppress("UNCHECKED_CAST")
    operator fun <T> Column<T>.getValue(o: Entity<ID>, desc: KProperty<*>): T {
        val col = this as Column<Any?>
        val writes = _writeValues
        if (writes != null && col in writes) {
            return writes[col] as T
        }
        val row = readValues
            ?: error("Column '${this.name}' has no value on unsaved entity ${this@Entity.table.tableName}#${id._value}")
        return row[this]
    }

    /**
     * Records a column mutation and marks this entity dirty in the current transaction's [EntityCache].
     *
     * Because Kotlin property-delegate setters are synchronous, persisted entities resolve the active transaction via
     * thread-local [currentKmpTransaction]. On non-JVM targets (Native, JS, Wasm), switching dispatchers inside
     * `suspendTransaction` via raw `withContext(dispatcher)` replaces the `ContinuationInterceptor` and clears the
     * thread-local binding; use `withTransactionContext(...)` (in `org.jetbrains.exposed.v1.core.transactions`) when
     * hopping dispatchers, or apply mutations inside [EntityClass.findByIdAndUpdate] / [EntityClass.new].
     */
    @Suppress("UNCHECKED_CAST")
    operator fun <T> Column<T>.setValue(o: Entity<ID>, desc: KProperty<*>, value: T) {
        checkNotDeleted()
        val entityTable = this@Entity.table
        require(this.table == entityTable) {
            "Column '${this.name}' belongs to table '${this.table.tableName}', expected '${entityTable.tableName}'"
        }
        val isPrimaryKeyColumn = this == entityTable.id ||
            entityTable.idColumns.any { it == this } ||
            entityTable.primaryKey?.columns?.any { it == this } == true
        require(!isPrimaryKeyColumn) {
            "Cannot mutate primary key column '${this.name}' on entity ${entityTable.tableName}"
        }
        if (!isNew) {
            val activeTx = currentKmpTransaction()
            checkOwningTransaction(activeTx)
            writeValues[this as Column<Any?>] = value
            EntityCache.forTransaction(activeTx).markDirty(this@Entity)
        } else {
            writeValues[this as Column<Any?>] = value
        }
    }

    /** Persists any pending property changes on this entity to the database. */
    suspend fun flush(): Boolean = flush(currentCoroutineKmpTransaction())

    @OptIn(InternalApi::class)
    internal suspend fun flush(transaction: KmpTransaction): Boolean {
        if (currentCoroutineKmpTransactionOrNull() === transaction) {
            return flushInTransaction(transaction)
        }
        return withContext(TransactionCoroutineContext(transaction, currentCoroutineContext())) {
            flushInTransaction(transaction)
        }
    }

    @OptIn(InternalApi::class)
    private suspend fun flushInTransaction(tx: KmpTransaction): Boolean {
        checkNotDeleted()
        checkSaved("flush")
        checkOwningTransaction(tx)
        val currentWrites = _writeValues
        if (currentWrites.isNullOrEmpty()) return false
        val cache = EntityCache.forTransaction(tx)
        val pending = LinkedHashMap(currentWrites)
        cache.recordTouchedTable(table)
        val existingRow = readValues
        val canUpdateInPlace = existingRow != null && pending.all { (col, value) ->
            value !is Expression<*> &&
                value !is AbstractQuery<*> &&
                (value as? EntityID<*>)?.value !is CompositeID &&
                col.table == table &&
                existingRow.hasValue(col)
        }
        val cachedDbValues = if (canUpdateInPlace) HashMap<Column<*>, CachingDbValueColumnType>(pending.size) else null
        var registeredStmt: UpdateStatement? = null
        val updatedRows = try {
            table.update({ table.id eq id }) { stmt ->
                registeredStmt = stmt
                cache.registerInternalToken(stmt)
                for ((col, value) in pending) {
                    if (cachedDbValues != null) {
                        val colType = col.columnType
                        require(
                            colType is NullableColumnWithTransform<*, *> ||
                                colType.nullable ||
                                value != null
                        ) {
                            "Trying to set null to not nullable column $col"
                        }
                        colType.validateValueBeforeUpdate(value)
                        val caching = CachingDbValueColumnType(colType)
                        cachedDbValues[col] = caching
                        stmt.update(col, QueryParameter<Any?>(value, caching))
                    } else {
                        stmt[col] = value
                    }
                }
            }
        } finally {
            registeredStmt?.let { cache.unregisterInternalToken(it) }
        }
        if (updatedRows == 0) {
            throw IllegalStateException(
                "Entity ${table.tableName}#${id.value} could not be flushed: row no longer exists (0 rows updated)"
            )
        }
        val targetRow = readValues
        if (targetRow != null && canUpdateInPlace && targetRow === existingRow) {
            withThreadLocalTransaction(tx) {
                for ((col, value) in pending) {
                    val cached = cachedDbValues?.get(col)
                    val rawValue = if (cached != null && cached.hasConverted) {
                        cached.convertedValue
                    } else {
                        col.columnType.valueToDB(value)
                    }
                    targetRow[col] = rawValue
                }
            }
        } else {
            val updatedRow = table.selectAll().where { table.id eq id }.singleOrNull()
            if (updatedRow != null) {
                readValues = updatedRow
            }
        }
        for ((col, flushedValue) in pending) {
            if (currentWrites.containsKey(col) && currentWrites[col] === flushedValue) {
                currentWrites.remove(col)
            }
        }
        if (currentWrites.isEmpty()) {
            cache.clearDirty(this)
        }
        return true
    }

    /** Reloads this entity's column values from the database, discarding uncommitted local changes. */
    suspend fun refresh() {
        checkNotDeleted()
        checkSaved("refresh")
        val tx = currentCoroutineKmpTransaction()
        checkOwningTransaction(tx)
        _writeValues?.clear()
        EntityCache.forTransaction(tx).clearDirty(this)
        readValues = table.selectAll().where { table.id eq id }.single()
    }

    /** Deletes this entity from the database and evicts it from the transaction's [EntityCache]. */
    suspend fun delete() {
        checkNotDeleted()
        checkSaved("delete")
        val tx = currentCoroutineKmpTransaction()
        checkOwningTransaction(tx)
        val targetId = this@Entity.id
        val cache = EntityCache.forTransaction(tx)
        cache.recordTouchedTable(table)
        var condToken: Op<Boolean>? = null
        try {
            table.deleteWhere {
                (table.id eq targetId).also {
                    condToken = it
                    cache.registerInternalToken(it)
                }
            }
        } finally {
            condToken?.let { cache.unregisterInternalToken(it) }
        }
        _writeValues?.clear()
        isDeleted = true
        val entityClass = klassOrNull()
        if (entityClass != null) {
            cache.remove(entityClass, this)
        } else {
            cache.remove(table, this)
        }
    }

    /** Resolves a required foreign-key reference to another [Entity]. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <REF_ID : Any, TARGET : Entity<REF_ID>> referenced(
        targetClass: EntityClass<REF_ID, TARGET>,
        column: Column<EntityID<REF_ID>>
    ): TARGET {
        checkNotDeleted()
        require(column.table == table) {
            "Reference column '${column.name}' belongs to table '${column.table.tableName}', expected '${table.tableName}'"
        }
        val col = column as Column<Any?>
        val writes = _writeValues
        val refId: EntityID<REF_ID> = (if (writes != null && col in writes) {
            writes[col] as? EntityID<REF_ID>
        } else {
            readValues?.get(column)
        }) ?: error("Reference column ${column.name} is not populated")
        return targetClass.findById(refId)
            ?: error("Referenced ${targetClass.table.tableName}#${refId.value} not found")
    }

    /** Resolves an optional foreign-key reference to another [Entity]. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <REF_ID : Any, TARGET : Entity<REF_ID>> optionalReferenced(
        targetClass: EntityClass<REF_ID, TARGET>,
        column: Column<EntityID<REF_ID>?>
    ): TARGET? {
        checkNotDeleted()
        require(column.table == table) {
            "Reference column '${column.name}' belongs to table '${column.table.tableName}', expected '${table.tableName}'"
        }
        val col = column as Column<Any?>
        val writes = _writeValues
        val refId: EntityID<REF_ID> = (if (writes != null && col in writes) {
            writes[col] as? EntityID<REF_ID>
        } else {
            readValues?.get(column)
        }) ?: return null
        return targetClass.findById(refId)
    }

    /** Queries all child entities referencing this entity via [refColumn]. */
    suspend fun <CHILD_ID : Any, CHILD : Entity<CHILD_ID>> referrers(
        childClass: EntityClass<CHILD_ID, CHILD>,
        refColumn: Column<EntityID<ID>>
    ): List<CHILD> {
        checkNotDeleted()
        checkSaved("load referrers for")
        require(refColumn.table == childClass.table) {
            "Referrer column '${refColumn.name}' belongs to table '${refColumn.table.tableName}', expected '${childClass.table.tableName}'"
        }
        return childClass.find { refColumn eq id }
    }

    /** Queries all child entities optionally referencing this entity via [refColumn]. */
    suspend fun <CHILD_ID : Any, CHILD : Entity<CHILD_ID>> optionalReferrers(
        childClass: EntityClass<CHILD_ID, CHILD>,
        refColumn: Column<EntityID<ID>?>
    ): List<CHILD> {
        checkNotDeleted()
        checkSaved("load referrers for")
        require(refColumn.table == childClass.table) {
            "Referrer column '${refColumn.name}' belongs to table '${refColumn.table.tableName}', expected '${childClass.table.tableName}'"
        }
        return childClass.find { refColumn eq id }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false
        other as Entity<*>
        val thisId = id._value
        val otherId = other.id._value
        if (thisId == null || otherId == null) return false
        return thisId == otherId && table == other.table
    }

    /**
     * Returns the hash code of the persisted primary key, or a unique per-instance pending hash while unsaved.
     *
     * Note that this value changes once [EntityClass.new] assigns the generated primary key; avoid storing unsaved
     * entities as keys in hash-based collections across the `INSERT`.
     */
    override fun hashCode(): Int =
        id._value?.hashCode() ?: (id as? PendingEntityID<*>)?.pendingHashCode() ?: 0

    override fun toString(): String = "${this::class.simpleName ?: "Entity"}(id=${id._value})"
}

abstract class IntEntity(id: EntityID<Int>) : Entity<Int>(id)
abstract class UIntEntity(id: EntityID<UInt>) : Entity<UInt>(id)
abstract class LongEntity(id: EntityID<Long>) : Entity<Long>(id)
abstract class ULongEntity(id: EntityID<ULong>) : Entity<ULong>(id)
abstract class UuidEntity(id: EntityID<Uuid>) : Entity<Uuid>(id)
abstract class CompositeEntity(id: EntityID<CompositeID>) : Entity<CompositeID>(id)

/**
 * Reflection-free companion base class for DAO [Entity] types.
 *
 * Pass a constructor reference `::MyEntity` so instantiation works across JVM, Native, JS, WasmJS, and WasmWasi
 * without `kotlin-reflect`.
 */
abstract class EntityClass<ID : Any, out T : Entity<ID>>(
    val table: IdTable<ID>,
    private val entityCtor: (EntityID<ID>) -> T
) {
    @Suppress("UNCHECKED_CAST")
    private fun createInstance(id: EntityID<ID>): T = entityCtor(id).also {
        it.klass = this as EntityClass<ID, Entity<ID>>
    }

    /**
     * Wraps an already-queried [ResultRow] into an [Entity] instance in the current thread-local transaction.
     *
     * Only complete rows containing every column in [table] are stored in (or used to update) [EntityCache];
     * partial projections are returned uncached so subsequent [findById] calls never observe unloaded columns.
     */
    fun wrapRow(row: ResultRow): T = wrapRow(row, currentKmpTransaction())

    internal fun wrapRow(row: ResultRow, tx: KmpTransaction): T {
        val entityId = row[table.id]
        val isCompleteRow = table.columns.all { row.hasValue(it) }
        val cache = EntityCache.forTransaction(tx)
        val existing = cache.find(this, entityId.value)
        if (existing != null) {
            if (isCompleteRow) {
                existing.readValues = row
            }
            return existing
        }
        return createInstance(entityId).also { entity ->
            entity.owningTransaction = tx
            entity.readValues = row
            if (isCompleteRow) {
                cache.store(this, entity)
            }
        }
    }

    /**
     * Creates and immediately inserts a new entity row into [table], returning the persisted instance
     * with its generated or supplied [EntityID].
     *
     * [init] runs with [tx][KmpTransaction] bound as the thread-local transaction so synchronous column helpers remain
     * accessible after coroutine dispatcher hops. Do not place `this` or `this.id` into a [HashSet] or [HashMap] inside
     * [init], because its [Entity.hashCode] transitions to the persisted key's hash code once the `INSERT` completes.
     */
    @OptIn(InternalApi::class)
    suspend fun new(id: ID? = null, init: T.() -> Unit): T {
        val tx = currentCoroutineKmpTransaction()
        val cache = EntityCache.forTransaction(tx)
        val pendingId = PendingEntityID(table, id)
        val entity = createInstance(pendingId)
        entity.owningTransaction = tx
        entity.isNew = true
        withThreadLocalTransaction(tx) {
            entity.init()
        }

        val initialWrites = entity._writeValues
        @Suppress("UNCHECKED_CAST")
        val idCol = table.id as Column<Any?>
        val inserted = table.insert { stmt ->
            if (id != null && (initialWrites == null || idCol !in initialWrites)) {
                stmt[table.id] = EntityID(id, table)
            }
            if (initialWrites != null) {
                for ((col, value) in initialWrites) {
                    stmt[col] = value
                }
            }
        }
        val persistedId = inserted[table.id]
        pendingId._value = persistedId.value
        val returnedRow = inserted.resultedValues?.firstOrNull()
        val loadedRow = if (returnedRow != null && table.columns.all { returnedRow.hasValue(it) }) {
            returnedRow
        } else {
            table.selectAll().where { table.id eq persistedId }.single()
        }
        entity.readValues = loadedRow
        initialWrites?.clear()
        entity.isNew = false
        cache.recordTouchedTable(table)
        cache.store(this, entity)
        return entity
    }

    /** Finds an entity by its raw primary key [id], consulting the transaction's [EntityCache] first. */
    suspend fun findById(id: ID): T? = findById(EntityID(id, table))

    /** Finds an entity by its [EntityID], consulting the transaction's [EntityCache] first. */
    @OptIn(InternalApi::class)
    suspend fun findById(id: EntityID<ID>): T? {
        require(id.table == table) {
            "EntityID table '${id.table.tableName}' does not match EntityClass table '${table.tableName}'"
        }
        val tx = currentCoroutineKmpTransaction()
        val cache = EntityCache.forTransaction(tx)
        cache.find(this, id.value)?.let { cached ->
            val cachedRow = cached.readValues
            if (cachedRow == null || table.columns.all { cachedRow.hasValue(it) }) {
                return cached
            }
            val fullRow = table.selectAll().where { table.id eq id }.singleOrNull() ?: return null
            cached.readValues = fullRow
            return cached
        }
        val row = table.selectAll().where { table.id eq id }.singleOrNull() ?: return null
        return withThreadLocalTransaction(tx) { wrapRow(row, tx) }
    }

    /** Finds an entity by [id], applies [block], and immediately flushes the changes to the database. */
    @OptIn(InternalApi::class)
    suspend fun findByIdAndUpdate(id: ID, block: (T) -> Unit): T? {
        val entity = findById(id) ?: return null
        val tx = currentCoroutineKmpTransaction()
        withThreadLocalTransaction(tx) {
            block(entity)
        }
        entity.flush()
        return entity
    }

    /** Returns all entities from [table], flushing pending dirty changes first. */
    @OptIn(InternalApi::class)
    suspend fun all(): List<T> {
        val tx = currentCoroutineKmpTransaction()
        EntityCache.forTransaction(tx).flush()
        val rows = table.selectAll().toList()
        return withThreadLocalTransaction(tx) { rows.map { wrapRow(it, tx) } }
    }

    /** Returns all entities from [table] matching the predicate [op], flushing pending dirty changes first. */
    @OptIn(InternalApi::class)
    suspend fun find(op: () -> Op<Boolean>): List<T> {
        val tx = currentCoroutineKmpTransaction()
        EntityCache.forTransaction(tx).flush()
        val rows = table.selectAll().where(op).toList()
        return withThreadLocalTransaction(tx) { rows.map { wrapRow(it, tx) } }
    }

    /** Returns the count of rows in [table] (optionally filtered by [op]), flushing pending dirty changes first. */
    suspend fun count(op: (() -> Op<Boolean>)? = null): Long {
        EntityCache.forCurrentTransaction().flush()
        val q = table.selectAll()
        if (op != null) q.where(op)
        return q.count()
    }
}

abstract class IntEntityClass<out E : IntEntity>(
    table: IdTable<Int>,
    entityCtor: (EntityID<Int>) -> E
) : EntityClass<Int, E>(table, entityCtor)

abstract class UIntEntityClass<out E : UIntEntity>(
    table: IdTable<UInt>,
    entityCtor: (EntityID<UInt>) -> E
) : EntityClass<UInt, E>(table, entityCtor)

abstract class LongEntityClass<out E : LongEntity>(
    table: IdTable<Long>,
    entityCtor: (EntityID<Long>) -> E
) : EntityClass<Long, E>(table, entityCtor)

abstract class ULongEntityClass<out E : ULongEntity>(
    table: IdTable<ULong>,
    entityCtor: (EntityID<ULong>) -> E
) : EntityClass<ULong, E>(table, entityCtor)

abstract class UuidEntityClass<out E : UuidEntity>(
    table: IdTable<Uuid>,
    entityCtor: (EntityID<Uuid>) -> E
) : EntityClass<Uuid, E>(table, entityCtor)

abstract class CompositeEntityClass<out E : CompositeEntity>(
    table: CompositeIdTable,
    entityCtor: (EntityID<CompositeID>) -> E
) : EntityClass<CompositeID, E>(table, entityCtor)
