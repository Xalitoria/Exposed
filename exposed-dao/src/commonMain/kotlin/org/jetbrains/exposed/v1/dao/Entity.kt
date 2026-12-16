package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.CompositeColumn
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.driver.KmpTransaction
import org.jetbrains.exposed.v1.driver.currentCoroutineKmpTransaction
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
 */
private class PendingEntityID<T : Any>(table: IdTable<T>, id: T?) : EntityID<T>(table, id) {
    private val pendingHash: Int = PendingIdSequence.nextCode()

    internal fun pendingHashCode(): Int = pendingHash

    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other !is EntityID<*> -> false
        _value == null || other._value == null -> false
        else -> super.equals(other)
    }

    override fun hashCode(): Int = _value?.hashCode() ?: pendingHash

    override fun toString(): String = _value?.toString() ?: "PendingEntityID(${table.tableName}@$pendingHash)"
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

    /** Records a column mutation and marks this entity dirty in the current transaction's [EntityCache]. */
    @Suppress("UNCHECKED_CAST")
    operator fun <T> Column<T>.setValue(o: Entity<ID>, desc: KProperty<*>, value: T) {
        checkNotDeleted()
        require(this.table == this@Entity.table) {
            "Column '${this.name}' belongs to table '${this.table.tableName}', expected '${this@Entity.table.tableName}'"
        }
        require(this != this@Entity.table.id) {
            "Cannot mutate primary key column '${this.name}' on entity ${this@Entity.table.tableName}"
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
    @OptIn(InternalApi::class)
    suspend fun flush(): Boolean {
        checkNotDeleted()
        checkSaved("flush")
        val tx = currentCoroutineKmpTransaction()
        checkOwningTransaction(tx)
        val currentWrites = _writeValues
        if (currentWrites.isNullOrEmpty()) return false
        val cache = EntityCache.forTransaction(tx)
        val pending = LinkedHashMap(currentWrites)
        cache.recordTouchedTable(table)
        var registeredStmt: UpdateStatement? = null
        val updatedRows = try {
            table.update({ table.id eq id }) { stmt ->
                registeredStmt = stmt
                cache.registerInternalToken(stmt)
                for ((col, value) in pending) {
                    stmt[col] = value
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
        val existingRow = readValues
        val canUpdateInPlace = existingRow != null && pending.all { (col, value) ->
            value !is Expression<*> && col.table == table && existingRow.hasValue(col)
        }
        if (existingRow != null && canUpdateInPlace) {
            withThreadLocalTransaction(tx) {
                for ((col, value) in pending) {
                    @Suppress("UNCHECKED_CAST")
                    val rawValue = (col.columnType as IColumnType<Any>).valueToDB(value)
                    existingRow[col] = rawValue
                }
            }
        } else {
            val updatedRow = table.selectAll().where { table.id eq id }.singleOrNull()
            if (updatedRow != null) {
                readValues = updatedRow
            }
        }
        currentWrites.clear()
        cache.clearDirty(this)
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
        cache.remove(klass, this)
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

    /** Wraps an already-queried [ResultRow] into a cached [Entity] instance in the current thread-local transaction. */
    fun wrapRow(row: ResultRow): T = wrapRow(row, currentKmpTransaction())

    internal fun wrapRow(row: ResultRow, tx: KmpTransaction): T {
        val entityId = row[table.id]
        val cache = EntityCache.forTransaction(tx)
        val existing = cache.find(this, entityId.value)
        if (existing != null) {
            if (table.columns.all { row.hasValue(it) }) {
                existing.readValues = row
            }
            return existing
        }
        return createInstance(entityId).also { entity ->
            entity.owningTransaction = tx
            entity.readValues = row
            cache.store(this, entity)
        }
    }

    /**
     * Creates and immediately inserts a new entity row into [table], returning the persisted instance
     * with its generated or supplied [EntityID].
     */
    suspend fun new(id: ID? = null, init: T.() -> Unit): T {
        val tx = currentCoroutineKmpTransaction()
        val cache = EntityCache.forTransaction(tx)
        val pendingId = PendingEntityID(table, id)
        val entity = createInstance(pendingId)
        entity.owningTransaction = tx
        entity.isNew = true
        entity.init()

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
        cache.find(this, id.value)?.let { return it }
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
