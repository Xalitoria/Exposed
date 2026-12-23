package org.jetbrains.exposed.v1.dao

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.*

class AuditRemediationDaoTest {

    object Guilds : IntIdTable("audit_guilds") {
        val name = varchar("name", 64)
    }

    object Members : IntIdTable("audit_members") {
        val name = varchar("name", 64)
        val score = integer("score")
        val guildId = reference("guild_id", Guilds)
    }

    class Guild(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Guild>(Guilds, ::Guild)
        var name by Guilds.name
    }

    class Member(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<Member>(Members, ::Member)
        var name by Members.name
        var score by Members.score
        var guildId by Members.guildId
        suspend fun guild(): Guild = referenced(Guild, Members.guildId)
    }

    @Test
    fun testAutoFlushOnCommitPreQueryFlushReferencedWriteValuesAndDslInvalidation() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var g1Id = 0
            var g2Id = 0
            var mId = 0

            suspendTransaction(db) {
                SchemaUtils.create(Guilds, Members)

                // H29: EntityClass.new() keeps the exact same instance (draft is not discarded)
                var capturedInInit: Guild? = null
                val g1 = Guild.new {
                    name = "Builders"
                    capturedInInit = this
                }
                assertSame(capturedInInit, g1)
                g1Id = g1.id.value

                val g2 = Guild.new { name = "Explorers" }
                g2Id = g2.id.value

                val m = Member.new {
                    name = "Steve"
                    score = 10
                    guildId = g1.id
                }
                mId = m.id.value
            }

            // C24: Dirty mutation WITHOUT manual flush() must be visible to find() and persisted on commit!
            suspendTransaction(db) {
                val m = Member.findById(mId)!!
                assertEquals(g1Id, m.guildId.value)
                val g2 = Guild.findById(g2Id)!!
                m.score = 99
                m.guildId = g2.id

                // H29: referenced() must read uncommitted writeValues BEFORE flush!
                assertEquals("Explorers", m.guild().name)

                // C24: find() must auto-flush dirty entities before querying
                val top = Member.find { Members.score eq 99 }
                assertEquals(listOf("Steve"), top.map { it.name })

                // Mutate again without calling flush() -> must auto-flush on commit
                m.name = "Steve AutoFlushed"
            }

            // Verify persisted in a fresh transaction
            suspendTransaction(db) {
                val m = Member.findById(mId)!!
                assertEquals("Steve AutoFlushed", m.name)
                assertEquals(99, m.score)
                assertEquals(g2Id, m.guildId.value)

                // H29: Raw DSL UPDATE must invalidate non-dirty cached entity
                Members.update({ Members.id eq mId }) {
                    it[score] = 500
                }
                val reloaded = Member.findById(mId)!!
                assertEquals(500, reloaded.score)

                // H29: Deleted entity rejects subsequent mutations and flush
                reloaded.delete()
                assertTrue(reloaded.isDeleted)
                assertFailsWith<IllegalStateException> {
                    reloaded.name = "Ghost"
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testRollbackClearsEntityCache() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var gId = 0
            suspendTransaction(db) {
                SchemaUtils.create(Guilds)
                gId = Guild.new { name = "Original" }.id.value
            }

            suspendTransaction(db) {
                val g = Guild.findById(gId)!!
                g.name = "RolledBack"
                g.flush()
                rollback()

                // After rollback, EntityCache must be cleared and reload "Original" from DB
                val fresh = Guild.findById(gId)!!
                assertEquals("Original", fresh.name)
            }
        } finally {
            db.close()
        }
    }
}
