package org.jetbrains.exposed.v1.dao

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.select
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*

class AuditRemediationPass2DaoTest {

    object Groups : IntIdTable("p2_groups") {
        val name = varchar("name", 64)
    }

    object Items : IntIdTable("p2_items") {
        val name = varchar("name", 64)
        val note = varchar("note", 64)
        val groupId = reference("group_id", Groups).nullable()
    }

    object OtherTable : IntIdTable("p2_other") {
        val label = varchar("label", 64)
    }

    class Group(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Group>(Groups, ::Group)
        var name by Groups.name
        suspend fun items(): List<Item> = optionalReferrers(Item, Items.groupId)
    }

    class Item(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Item>(Items, ::Item)
        var name by Items.name
        var note by Items.note
        var groupId by Items.groupId
        var wrongCol by OtherTable.label
        var pkCol by Items.id
        suspend fun group(): Group? = optionalReferenced(Group, Items.groupId)
    }

    private class NullEntityID<T : Any>(table: IdTable<T>) : EntityID<T>(table, null)

    @Suppress("UNCHECKED_CAST")
    private fun detachedItem(id: Int? = null): Item {
        val eid = if (id != null) EntityID(id, Items) else NullEntityID(Items)
        return Item(eid).apply {
            klass = Item as EntityClass<Int, Entity<Int>>
        }
    }

    @Test
    fun testPendingEntityEqualityAndTableBeforeKlass() {
        val raw = Item(EntityID(42, Items))
        assertEquals(Items, raw.table)

        val u1 = Item(NullEntityID(Items))
        val u2 = Item(NullEntityID(Items))
        assertEquals(u1, u1)
        assertNotEquals(u1, u2)
    }

    @Test
    fun testCacheLimitZeroAndLruEviction() {
        val disabled = EntityCache(maxEntitiesPerClass = 0)
        val e1 = detachedItem(1)
        disabled.store(Item, e1)
        assertNull(disabled.find(Item, 1))
        // Dirty entity remains tracked even when maxEntitiesPerClass == 0
        disabled.markDirty(e1)
        assertSame(e1, disabled.find(Item, 1))
        disabled.clearDirty(e1)
        assertNull(disabled.find(Item, 1))

        val lru = EntityCache(maxEntitiesPerClass = 2)
        val a = detachedItem(1)
        val b = detachedItem(2)
        val c = detachedItem(3)
        lru.store(Item, a)
        lru.store(Item, b)
        // Promote 'a' so 'b' becomes least-recently used
        assertSame(a, lru.find(Item, 1))
        lru.store(Item, c)
        assertSame(a, lru.find(Item, 1))
        assertNull(lru.find(Item, 2))
        assertSame(c, lru.find(Item, 3))
    }

    @Test
    fun testCoroutineContextCrossTxIsNewSetValuePartialWrapAndRelations() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var itemId = 0
            var savedGroupId = 0
            lateinit var leaked: Item

            suspendTransaction(db) {
                SchemaUtils.create(Groups, Items, OtherTable)

                // flush/refresh/delete rejected while isNew
                val unsaved = detachedItem(null).apply { isNew = true }
                assertFailsWith<IllegalStateException> { unsaved.flush() }
                assertFailsWith<IllegalStateException> { unsaved.refresh() }
                assertFailsWith<IllegalStateException> { unsaved.delete() }

                val g = Group.new { name = "Alpha" }
                savedGroupId = g.id.value

                var selectCount = 0
                registerInterceptor(object : StatementInterceptor {
                    override fun afterExecution(
                        transaction: Transaction,
                        contexts: List<StatementContext>,
                        executedStatement: PreparedStatementApi
                    ) {
                        selectCount += contexts.count { it.statement.type == StatementType.SELECT }
                    }
                })

                val created = Item.new {
                    name = "Sword"
                    note = "Sharp"
                    groupId = g.id
                }
                itemId = created.id.value
                assertEquals(0, selectCount, "new() should reuse resultedValues when all columns are populated")

                // Wrong-table column and PK mutation rejected
                assertFailsWith<IllegalArgumentException> { created.wrongCol = "nope" }
                assertFailsWith<IllegalArgumentException> { created.pkCol = EntityID(999, Items) }

                // flush() updates readValues in-place without an extra SELECT
                selectCount = 0
                created.note = "Very Sharp"
                assertTrue(created.flush())
                assertEquals(0, selectCount, "flush() should update readValues in-place for literal values")
                assertEquals("Very Sharp", created.note)

                // Coroutine transaction cache resolves after suspension / dispatcher hop
                val txCache = EntityCache.forCurrentTransaction()
                yield()
                assertSame(txCache, EntityCache.forCurrentTransaction())
                withContext(Dispatchers.Default) {
                    assertSame(txCache, EntityCache.forCurrentTransaction())
                    assertSame(created, Item.findById(itemId))
                }

                leaked = created
            }

            // Cross-transaction mutation, flush, refresh, delete must fail
            suspendTransaction(db) {
                assertFailsWith<IllegalStateException> { leaked.name = "Hijacked" }
                assertFailsWith<IllegalStateException> { leaked.flush() }
                assertFailsWith<IllegalStateException> { leaked.refresh() }
                assertFailsWith<IllegalStateException> { leaked.delete() }

                // Read-only entity does not eagerly allocate _writeValues
                val loaded = Item.findById(itemId)!!
                assertEquals("Sword", loaded.name)
                assertEquals("Very Sharp", loaded.note)
                assertNull(loaded._writeValues)

                // Partial-row wrapRow must not overwrite full cached entity
                val partial: ResultRow = Items.select(Items.id, Items.name).where { Items.id eq itemId }.single()
                val wrapped = Item.wrapRow(partial)
                assertSame(loaded, wrapped)
                assertEquals("Very Sharp", wrapped.note)

                // Deleted entity rejects relation accessors
                val group = Group.findById(savedGroupId)!!
                loaded.delete()
                assertFailsWith<IllegalStateException> { loaded.group() }
                group.delete()
                assertFailsWith<IllegalStateException> { group.items() }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testNestedSavepointInvalidatesOuterCacheAndZeroLimitConfig() = runTest {
        val uncachedDb = KmpDatabase.connect(
            SqliteDriver(":memory:"),
            config = DatabaseConfig { maxEntitiesToStoreInCachePerEntity = 0 }
        )
        try {
            var gId = 0
            suspendTransaction(uncachedDb) {
                SchemaUtils.create(Groups)
                gId = Group.new { name = "V1" }.id.value
                val first = Group.findById(gId)!!
                val second = Group.findById(gId)!!
                assertNotSame(first, second, "maxEntitiesToStoreInCachePerEntity = 0 must disable clean caching")
                second.name = "V1-dirty"
                assertSame(second, Group.findById(gId), "Dirty entity remains tracked until flush")
            }
            suspendTransaction(uncachedDb) {
                assertEquals("V1-dirty", Group.findById(gId)!!.name)
            }
        } finally {
            uncachedDb.close()
        }

        val cachedDb = KmpDatabase.connect(
            SqliteDriver(":memory:"),
            config = DatabaseConfig { useNestedTransactions = true }
        )
        try {
            var gId = 0
            suspendTransaction(cachedDb) {
                SchemaUtils.create(Groups)
                gId = Group.new { name = "V1" }.id.value
            }
            suspendTransaction(cachedDb) {
                val outer = Group.findById(gId)!!
                assertEquals("V1", outer.name)
                suspendTransaction(cachedDb) {
                    val innerCache = EntityCache.forCurrentTransaction()
                    val inner = Group.findById(gId)!!
                    inner.name = "V2"
                    inner.flush()
                    // Remove from inner cache map so only touchedTables records the mutation
                    innerCache.remove(Group, inner)
                    assertFailsWith<IllegalStateException> { outer.name = "Corrupt" }
                }
                val reloaded = Group.findById(gId)!!
                assertEquals("V2", reloaded.name)
            }
        } finally {
            cachedDb.close()
        }
    }
}
