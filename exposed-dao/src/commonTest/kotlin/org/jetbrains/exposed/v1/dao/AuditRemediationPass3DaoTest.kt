package org.jetbrains.exposed.v1.dao

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.ColumnType
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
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
import org.jetbrains.exposed.v1.driver.currentKmpTransaction
import org.jetbrains.exposed.v1.driver.deleteAll
import org.jetbrains.exposed.v1.driver.select
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import org.jetbrains.exposed.v1.driver.upsert
import kotlin.test.*

class AuditRemediationPass3DaoTest {

    private class CountingTextColumnType : ColumnType<String>() {
        var valueToDbCalls: Int = 0

        override fun sqlType(): String = "TEXT"

        override fun valueFromDB(value: Any): String = value.toString().removePrefix("ENC:")

        override fun notNullValueToDB(value: String): Any {
            valueToDbCalls++
            return "ENC:$value"
        }

        override fun clone(): IColumnType<String> = CountingTextColumnType().also { it.nullable = nullable }
    }

    object Groups : IntIdTable("p3_dao_groups") {
        val name = varchar("name", 64)
    }

    object Items : IntIdTable("p3_dao_items") {
        val name = varchar("name", 64)
        val note = varchar("note", 64)
        val groupId = reference("group_id", Groups).nullable()
    }

    private object Secrets : IntIdTable("p3_dao_secrets") {
        val secretType = CountingTextColumnType()
        val secret = registerColumn<String>("secret", secretType)
    }

    private object RequiredChildren : IntIdTable("p3_dao_req_children") {
        val groupId = reference("group_id", Groups)
    }

    object Tenants : CompositeIdTable("p3_dao_tenants") {
        val tenantId = integer("tenant_id").entityId()
        val code = varchar("code", 32).entityId()
        val label = varchar("label", 64)
        override val primaryKey = PrimaryKey(tenantId, code)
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
    }

    private class Secret(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Secret>(Secrets, ::Secret)
        var secret by Secrets.secret
    }

    private class RequiredChild(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<RequiredChild>(RequiredChildren, ::RequiredChild)
    }

    class Tenant(id: EntityID<CompositeID>) : CompositeEntity(id) {
        companion object : CompositeEntityClass<Tenant>(Tenants, ::Tenant)
        var tenantId by Tenants.tenantId
        var code by Tenants.code
        var label by Tenants.label
    }

    private class NullEntityID<T : Any>(table: IdTable<T>) : EntityID<T>(table, null)

    @Suppress("UNCHECKED_CAST")
    private fun detachedGroup(id: Int): Group = Group(EntityID(id, Groups)).apply {
        klass = Group as EntityClass<Int, Entity<Int>>
    }

    @Test
    fun testUpsertInvalidatesEntityCache() = runTest {
        // P3-H29
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Groups)
                val g = Group.new { name = "Initial" }
                val gId = g.id.value
                assertSame(g, Group.findById(gId))

                Groups.upsert(Groups.id) {
                    it[id] = g.id
                    it[name] = "Upserted"
                }

                val reloaded = Group.findById(gId)!!
                assertEquals("Upserted", reloaded.name)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testThreeLevelSavepointPropagationHardInvalidationAndCleanReadPreservation() = runTest {
        // P3-H30
        val db = KmpDatabase.connect(
            SqliteDriver(":memory:"),
            config = DatabaseConfig { useNestedTransactions = true }
        )
        try {
            var gId = 0
            suspendTransaction(db) {
                SchemaUtils.create(Groups)
                gId = Group.new { name = "V1" }.id.value
            }

            // 1. Clean read in inner savepoint must NOT mark table touched or evict outer cache
            suspendTransaction(db) {
                val outer = Group.findById(gId)!!
                suspendTransaction(db) {
                    assertEquals("V1", Group.findById(gId)!!.name)
                }
                assertSame(outer, Group.findById(gId), "Read-only nested savepoint must not evict outer cached entity")
            }

            // 2. 3-level nesting where middle savepoint never accesses EntityCache
            suspendTransaction(db) {
                val grandOuter = Group.findById(gId)!!
                assertEquals("V1", grandOuter.name)
                suspendTransaction(db) {
                    // Intentionally do NOT touch EntityCache in middle savepoint
                    suspendTransaction(db) {
                        val inner = Group.findById(gId)!!
                        inner.name = "V2"
                        inner.flush()
                    }
                }
                val reloaded = Group.findById(gId)!!
                assertEquals("V2", reloaded.name)
            }

            // 3. 3-level nesting where middle rolls back must NOT invalidate grandOuter
            suspendTransaction(db) {
                val grandOuter = Group.findById(gId)!!
                assertEquals("V2", grandOuter.name)
                suspendTransaction(db) {
                    suspendTransaction(db) {
                        val inner = Group.findById(gId)!!
                        inner.name = "RolledBack"
                        inner.flush()
                    }
                    rollback()
                }
                assertSame(grandOuter, Group.findById(gId))
                assertEquals("V2", grandOuter.name)
            }

            // 4. Hard invalidation (unqualified DELETE) in inner savepoint evicts dirty outer entity & clears _writeValues
            suspendTransaction(db) {
                val grandOuter = Group.findById(gId)!!
                grandOuter.name = "OuterDirty"
                assertFalse(grandOuter._writeValues.isNullOrEmpty())
                suspendTransaction(db) {
                    // middle untouched
                    suspendTransaction(db) {
                        // Ensure inner cache/interceptor is attached
                        EntityCache.forCurrentTransaction()
                        Groups.deleteAll()
                    }
                }
                assertTrue(grandOuter._writeValues.isNullOrEmpty(), "Hard-evicted entity must have _writeValues cleared")
                assertNull(Group.findById(gId))
                // Commit must succeed without attempting to flush the deleted grandOuter entity
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testFlushPreservesConcurrentAfterExecutionMutationsAndMultiPassCycleGuard() = runTest {
        // P3-H31 & P3-M63
        val db1 = KmpDatabase.connect(SqliteDriver(":memory:"))
        val db2 = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var gId = 0
            suspendTransaction(db1) {
                SchemaUtils.create(Groups)
                gId = Group.new { name = "Start" }.id.value
            }

            // P3-H31: mutation performed during afterExecution of flush() is not discarded
            suspendTransaction(db1) {
                val g = Group.findById(gId)!!
                var reDirtied = false
                val interceptor = object : StatementInterceptor {
                    override fun afterExecution(
                        transaction: Transaction,
                        contexts: List<StatementContext>,
                        executedStatement: PreparedStatementApi
                    ) {
                        if (!reDirtied && contexts.any { it.statement.type == StatementType.UPDATE }) {
                            reDirtied = true
                            g.name = "DuringAfterExecution"
                        }
                    }
                }
                registerInterceptor(interceptor)
                g.name = "First"
                assertTrue(g.flush())
                assertEquals("DuringAfterExecution", g.name)
                assertEquals("DuringAfterExecution", (g._writeValues as Map<*, *>?)?.get(Groups.name))
                unregisterInterceptor(interceptor)

                // P3-M63: multi-pass EntityCache.flush() persists re-dirtied mutations
                var cascade = 0
                val cascadeInterceptor = object : StatementInterceptor {
                    override fun afterExecution(
                        transaction: Transaction,
                        contexts: List<StatementContext>,
                        executedStatement: PreparedStatementApi
                    ) {
                        if (cascade < 2 && contexts.any { it.statement.type == StatementType.UPDATE }) {
                            cascade++
                            g.name = "Cascade-$cascade"
                        }
                    }
                }
                registerInterceptor(cascadeInterceptor)
                EntityCache.forCurrentTransaction().flush()
                unregisterInterceptor(cascadeInterceptor)
                assertEquals("Cascade-2", g.name)
                assertTrue(g._writeValues.isNullOrEmpty())

                // P3-M63: cycle guard terminates infinite re-dirty loops
                var loopCount = 0
                val cycleInterceptor = object : StatementInterceptor {
                    override fun afterExecution(
                        transaction: Transaction,
                        contexts: List<StatementContext>,
                        executedStatement: PreparedStatementApi
                    ) {
                        if (contexts.any { it.statement.type == StatementType.UPDATE }) {
                            loopCount++
                            g.name = "Loop-$loopCount"
                        }
                    }
                }
                registerInterceptor(cycleInterceptor)
                g.name = "Loop-0"
                assertFailsWith<IllegalStateException> {
                    EntityCache.forCurrentTransaction().flush()
                }
                unregisterInterceptor(cycleInterceptor)
                rollback()
            }

            // P3-M63: EntityCache.flush() uses its bound transaction even when called inside another tx context
            suspendTransaction(db2) {
                SchemaUtils.create(Groups)
            }
            suspendTransaction(db1) {
                val tx1 = this
                val g = Group.findById(gId)!!
                g.name = "CrossContextFlushed"
                suspendTransaction(db2) {
                    tx1.flushEntityCache()
                }
                assertTrue(g._writeValues.isNullOrEmpty())
            }
            suspendTransaction(db1) {
                assertEquals("CrossContextFlushed", Group.findById(gId)!!.name)
            }
        } finally {
            db1.close()
            db2.close()
        }
    }

    @Test
    fun testCompositePkImmutablePartialWrapNotCachedAndNewBindsThreadLocalTx() = runTest {
        // P3-M61, P3-M62, P3-M64
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var itemId = 0
            suspendTransaction(db) {
                val tx = this
                SchemaUtils.create(Groups, Items, Tenants)

                // P3-M64: EntityClass.new binds thread-local tx around init even after dispatcher hop
                val created = withContext(Dispatchers.Default) {
                    Item.new {
                        assertSame(tx, currentKmpTransaction())
                        name = "Alpha"
                        note = "OriginalNote"
                    }
                }
                itemId = created.id.value

                // P3-M61: CompositeEntity component PK columns cannot be mutated
                val t1 = Tenant.new(CompositeID {
                    it[Tenants.tenantId] = 1
                    it[Tenants.code] = "us"
                }) {
                    label = "US-1"
                }
                val t2 = Tenant.new(CompositeID {
                    it[Tenants.tenantId] = 2
                    it[Tenants.code] = "eu"
                }) {
                    label = "EU-2"
                }
                assertFailsWith<IllegalArgumentException> { t1.tenantId = t2.tenantId }
                assertFailsWith<IllegalArgumentException> { t1.code = t2.code }
                t1.label = "US-1-Updated"
                assertTrue(t1.flush())
            }

            // P3-M62: partial ResultRow wrapped when absent must NOT populate EntityCache
            suspendTransaction(db) {
                val partialRow = Items.select(Items.id, Items.name).where { Items.id eq itemId }.single()
                val partial = Item.wrapRow(partialRow)
                assertEquals("Alpha", partial.name)
                assertNull(EntityCache.forCurrentTransaction().find(Item, itemId))

                val full = Item.findById(itemId)!!
                assertNotSame(partial, full)
                assertEquals("OriginalNote", full.note)
                assertSame(full, EntityCache.forCurrentTransaction().find(Item, itemId))
            }

            // P3-M62: if a partial wrapped entity is dirtied and then loaded via findById, unloaded columns reload
            suspendTransaction(db) {
                val partialRow = Items.select(Items.id, Items.name).where { Items.id eq itemId }.single()
                val partial = Item.wrapRow(partialRow)
                partial.name = "EditedName"
                val loaded = Item.findById(itemId)!!
                assertSame(partial, loaded)
                assertEquals("EditedName", loaded.name)
                assertEquals("OriginalNote", loaded.note)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testCacheIdentityChecksSingleValueToDbKlassOrNullAndUnsavedReferrers() = runTest {
        // P3-M65: identity checks prevent dirty vs bucket.dirty split-brain
        val cache = EntityCache()
        val e1 = detachedGroup(1)
        val e2 = detachedGroup(1)
        assertEquals(e1, e2)
        assertNotSame(e1, e2)

        cache.markDirty(e1)
        // clearDirty / remove with equal-but-distinct instance must not touch e1
        cache.clearDirty(e2)
        cache.remove(Group, e2)
        assertSame(e1, cache.find(Group, 1))

        // store with equal-but-distinct clean instance replaces e1 cleanly (no split-brain in dirty)
        cache.store(Group, e2)
        assertSame(e2, cache.find(Group, 1))
        // flush must be a no-op (e1 is no longer in dirty; would otherwise fail with no tx in context)
        cache.flush()

        // markDirty with equal-but-distinct instance replaces prior dirty entry
        cache.markDirty(e1)
        cache.markDirty(e2)
        assertSame(e2, cache.find(Group, 1))
        cache.clearDirty(e2)
        cache.flush()

        // P3-L40: store/remove without initialized klass
        val raw = Group(EntityID(99, Groups))
        assertFailsWith<IllegalStateException> { cache.store(Groups, raw) }
        cache.remove(Groups, raw) // must not throw UninitializedPropertyAccessException

        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var secretId = 0
            var groupId = 0
            suspendTransaction(db) {
                SchemaUtils.create(Groups, Items, Secrets)

                // P3-L40: referrers/optionalReferrers reject unsaved entities
                val unsavedGroup = Group(NullEntityID(Groups)).apply { isNew = true }
                assertFailsWith<IllegalStateException> { unsavedGroup.items() }
                assertFailsWith<IllegalStateException> { unsavedGroup.referrers(RequiredChild, RequiredChildren.groupId) }

                // P3-M65: PendingEntityID hashCode matches EntityID after insert
                val g = Group.new { name = "Temp" }
                groupId = g.id.value
                val plainId = EntityID(groupId, Groups)
                assertEquals(plainId, g.id)
                assertEquals(g.id, plainId)
                assertEquals(plainId.hashCode(), g.id.hashCode())

                // P3-L40: Entity.flush() calls valueToDB once (not twice)
                val s = Secret.new { secret = "initial" }
                secretId = s.id.value
                Secrets.secretType.valueToDbCalls = 0
                s.secret = "updated"
                assertTrue(s.flush())
                assertEquals(1, Secrets.secretType.valueToDbCalls, "flush() must invoke valueToDB once per column")
                assertEquals("updated", s.secret)
            }

            suspendTransaction(db) {
                assertEquals("updated", Secret.findById(secretId)!!.secret)

                // P3-L40: Entity.delete() without initialized klass does not throw UninitializedPropertyAccessException
                val uninit = Group(EntityID(groupId, Groups))
                uninit.delete()
                assertTrue(uninit.isDeleted)
                assertNull(Group.findById(groupId))
            }
        } finally {
            db.close()
        }
    }
}
