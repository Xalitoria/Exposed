package org.jetbrains.exposed.v1.dao

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.driver.deleteWhere
import org.jetbrains.exposed.v1.driver.insert
import org.jetbrains.exposed.v1.driver.selectAll
import org.jetbrains.exposed.v1.driver.update
import kotlin.reflect.KProperty
import kotlin.uuid.Uuid

/**
 * Deferred [EntityID] whose backing value is populated once [EntityClass.new] completes the database `INSERT`.
 */
private class PendingEntityID<T : Any>(table: IdTable<T>, id: T?) : EntityID<T>(table, id)

/**
 * Pure Kotlin Multiplatform, reflection-free DAO entity base class.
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
    internal var readValues: ResultRow? = null
    internal val writeValues = LinkedHashMap<Column<Any?>, Any?>()
    internal var isNew: Boolean = false
    var isDeleted: Boolean = false
        internal set

    val table: IdTable<ID> get() = klass.table

    private fun checkNotDeleted() {
        check(!isDeleted) { "Entity ${klass.table.tableName}#${id._value} has already been deleted" }
    }

    /** Reads a column value from pending writes or the loaded [ResultRow]. */
    @Suppress("UNCHECKED_CAST")
    operator fun <T> Column<T>.getValue(o: Entity<ID>, desc: KProperty<*>): T {
        val col = this as Column<Any?>
        if (col in writeValues) {
            return writeValues[col] as T
        }
        val row = readValues
            ?: error("Column '${this.name}' has no value on unsaved entity ${klass.table.tableName}#${id._value}")
        return row[this]
    }

    /** Records a column mutation and marks this entity dirty in the current transaction's [EntityCache]. */
    @Suppress("UNCHECKED_CAST")
    operator fun <T> Column<T>.setValue(o: Entity<ID>, desc: KProperty<*>, value: T) {
        checkNotDeleted()
        writeValues[this as Column<Any?>] = value
        if (!isNew) {
            EntityCache.forTransaction().markDirty(this@Entity)
        }
    }

    /** Persists any pending property changes on this entity to the database. */
    suspend fun flush(): Boolean {
        checkNotDeleted()
        if (writeValues.isEmpty()) return false
        val cache = EntityCache.forTransaction()
        val pending = LinkedHashMap(writeValues)
        val updatedRows = cache.withInternalFlush {
            table.update({ table.id eq id }) { stmt ->
                for ((col, value) in pending) {
                    stmt[col] = value
                }
            }
        }
        if (updatedRows == 0) {
            throw IllegalStateException(
                "Entity ${table.tableName}#${id.value} could not be flushed: row no longer exists (0 rows updated)"
            )
        }
        val updatedRow = table.selectAll().where { table.id eq id }.singleOrNull()
        if (updatedRow != null) {
            readValues = updatedRow
        }
        writeValues.clear()
        cache.clearDirty(this)
        return true
    }

    /** Reloads this entity's column values from the database, discarding uncommitted local changes. */
    suspend fun refresh() {
        checkNotDeleted()
        writeValues.clear()
        EntityCache.forTransaction().clearDirty(this)
        readValues = table.selectAll().where { table.id eq id }.single()
    }

    /** Deletes this entity from the database and evicts it from the transaction's [EntityCache]. */
    suspend fun delete() {
        checkNotDeleted()
        val targetId = this@Entity.id
        val cache = EntityCache.forTransaction()
        cache.withInternalFlush {
            table.deleteWhere { table.id eq targetId }
        }
        writeValues.clear()
        isDeleted = true
        cache.remove(klass, this)
    }

    /** Resolves a required foreign-key reference to another [Entity]. */
    @Suppress("UNCHECKED_CAST")
    suspend fun <REF_ID : Any, TARGET : Entity<REF_ID>> referenced(
        targetClass: EntityClass<REF_ID, TARGET>,
        column: Column<EntityID<REF_ID>>
    ): TARGET {
        require(column.table == table) {
            "Reference column '${column.name}' belongs to table '${column.table.tableName}', expected '${table.tableName}'"
        }
        val col = column as Column<Any?>
        val refId: EntityID<REF_ID> = (if (col in writeValues) {
            writeValues[col] as? EntityID<REF_ID>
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
        require(column.table == table) {
            "Reference column '${column.name}' belongs to table '${column.table.tableName}', expected '${table.tableName}'"
        }
        val col = column as Column<Any?>
        val refId: EntityID<REF_ID> = (if (col in writeValues) {
            writeValues[col] as? EntityID<REF_ID>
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
        require(refColumn.table == childClass.table) {
            "Referrer column '${refColumn.name}' belongs to table '${refColumn.table.tableName}', expected '${childClass.table.tableName}'"
        }
        return childClass.find { refColumn eq id }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false
        other as Entity<*>
        return id == other.id
    }

    override fun hashCode(): Int = id._value?.hashCode() ?: 0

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

    /** Wraps an already-queried [ResultRow] into a cached [Entity] instance. */
    fun wrapRow(row: ResultRow): T {
        val entityId = row[table.id]
        val cache = EntityCache.forTransaction()
        val existing = cache.find(this, entityId.value)
        if (existing != null) {
            existing.readValues = row
            return existing
        }
        return createInstance(entityId).also { entity ->
            entity.readValues = row
            cache.store(this, entity)
        }
    }

    /**
     * Creates and immediately inserts a new entity row into [table], returning the persisted instance
     * with its generated or supplied [EntityID].
     */
    suspend fun new(id: ID? = null, init: T.() -> Unit): T {
        val pendingId = PendingEntityID(table, id)
        val entity = createInstance(pendingId)
        entity.isNew = true
        entity.init()

        val cache = EntityCache.forTransaction()
        val inserted = cache.withInternalFlush {
            @Suppress("UNCHECKED_CAST")
            val idCol = table.id as Column<Any?>
            table.insert { stmt ->
                if (id != null && idCol !in entity.writeValues) {
                    stmt[table.id] = EntityID(id, table)
                }
                for ((col, value) in entity.writeValues) {
                    stmt[col] = value
                }
            }
        }
        val persistedId = inserted[table.id]
        pendingId._value = persistedId.value
        val loadedRow = table.selectAll().where { table.id eq persistedId }.single()
        entity.readValues = loadedRow
        entity.writeValues.clear()
        entity.isNew = false
        cache.store(this, entity)
        return entity
    }

    /** Finds an entity by its raw primary key [id], consulting the transaction's [EntityCache] first. */
    suspend fun findById(id: ID): T? = findById(EntityID(id, table))

    /** Finds an entity by its [EntityID], consulting the transaction's [EntityCache] first. */
    suspend fun findById(id: EntityID<ID>): T? {
        require(id.table == table) {
            "EntityID table '${id.table.tableName}' does not match EntityClass table '${table.tableName}'"
        }
        val cache = EntityCache.forTransaction()
        cache.find(this, id.value)?.let { return it }
        val row = table.selectAll().where { table.id eq id }.singleOrNull() ?: return null
        return wrapRow(row)
    }

    /** Finds an entity by [id], applies [block], and immediately flushes the changes to the database. */
    suspend fun findByIdAndUpdate(id: ID, block: (T) -> Unit): T? {
        val entity = findById(id) ?: return null
        block(entity)
        entity.flush()
        return entity
    }

    /** Returns all entities from [table], flushing pending dirty changes first. */
    suspend fun all(): List<T> {
        EntityCache.forTransaction().flush()
        return table.selectAll().toList().map { wrapRow(it) }
    }

    /** Returns all entities from [table] matching the predicate [op], flushing pending dirty changes first. */
    suspend fun find(op: () -> Op<Boolean>): List<T> {
        EntityCache.forTransaction().flush()
        return table.selectAll().where(op).toList().map { wrapRow(it) }
    }

    /** Returns the count of rows in [table] (optionally filtered by [op]), flushing pending dirty changes first. */
    suspend fun count(op: (() -> Op<Boolean>)? = null): Long {
        EntityCache.forTransaction().flush()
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
