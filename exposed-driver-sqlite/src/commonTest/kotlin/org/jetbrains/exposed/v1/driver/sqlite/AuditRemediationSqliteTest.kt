package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import kotlin.test.*

class AuditRemediationSqliteTest {

    object Users : IntIdTable("audit_users") {
        val email = varchar("email", 128).uniqueIndex("uq_audit_users_email")
        val name = varchar("name", 64)
        val seed = long("seed")
        val data = binary("data")
    }

    object Orders : IntIdTable("audit_orders") {
        val userId = reference("user_id", Users)
        val name = varchar("name", 64)
        val category = varchar("category", 32)
    }

    object CycleA : IntIdTable("cycle_a") {
        val label = varchar("label", 32)
        val bRef = optReference("b_ref", CycleB)
    }

    object CycleB : IntIdTable("cycle_b") {
        val label = varchar("label", 32)
        val aRef = optReference("a_ref", CycleA)
    }

    @Test
    fun testFlowShortCircuitCountDistinctEmptyAndJoinDuplicateColumns() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Users, Orders)

                val u1 = Users.insertAndGetId {
                    it[email] = "steve@mc.net"
                    it[name] = "Steve"
                    it[seed] = 9007199254740993L // 2^53 + 1 (C15/C16: exceeds JS Number safe integer)
                    it[data] = ByteArray(0) // C14: empty NOT NULL blob
                }
                val u2 = Users.insertAndGetId {
                    it[email] = "alex@mc.net"
                    it[name] = "Alex"
                    it[seed] = Long.MAX_VALUE
                    it[data] = byteArrayOf(0x00, 0xFF.toByte(), 0x7F)
                }

                // C21: uniqueIndex actually created and enforced
                assertFailsWith<ExposedSQLException> {
                    Users.insert {
                        it[email] = "steve@mc.net"
                        it[name] = "Dup"
                        it[seed] = 0L
                        it[data] = ByteArray(0)
                    }
                }

                Orders.insert { it[userId] = u1; it[name] = "Sword"; it[category] = "gear" }
                Orders.insert { it[userId] = u1; it[name] = "Shield"; it[category] = "gear" }
                Orders.insert { it[userId] = u2; it[name] = "Pickaxe"; it[category] = "tools" }

                // C3: Flow short-circuit operators (first, firstOrNull, empty, take) must NOT crash
                assertFalse(Users.selectAll().empty())
                assertTrue(Users.selectAll().limit(0).empty())
                assertNotNull(Users.selectAll().firstOrNull())
                val firstUser = Users.selectAll().orderBy(Users.id to SortOrder.ASC).first()
                assertEquals("Steve", firstUser[Users.name])
                assertEquals(9007199254740993L, firstUser[Users.seed])
                assertContentEquals(ByteArray(0), firstUser[Users.data])

                val secondUser = Users.selectAll().where { Users.id eq u2 }.single()
                assertEquals(Long.MAX_VALUE, secondUser[Users.seed])
                assertContentEquals(byteArrayOf(0x00, 0xFF.toByte(), 0x7F), secondUser[Users.data])

                assertEquals(2, Orders.selectAll().take(2).toList().size)

                // C22: Query.count() with DISTINCT, GROUP BY, LIMIT/OFFSET
                assertEquals(2L, Orders.select(Orders.category).withDistinct().count())
                assertEquals(2L, Orders.select(Orders.category).groupBy(Orders.category).count())
                assertEquals(1L, Orders.selectAll().limit(1).count())

                // C17: JOIN with duplicate column names ("id", "name") must NOT overwrite left table columns
                val joined = (Users innerJoin Orders)
                    .selectAll()
                    .where { Users.id eq u2 }
                    .single()
                assertEquals(u2.value, joined[Users.id].value)
                assertEquals("Alex", joined[Users.name])
                assertEquals("Pickaxe", joined[Orders.name])
                assertNotEquals(joined[Users.id].value, joined[Orders.id].value)
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testSqliteUpsertReturnsCorrectIdSavepointEscapingAndConcurrentMemoryTx() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Users)

                val id1 = Users.insertAndGetId {
                    it[email] = "a@mc.net"
                    it[name] = "A"
                    it[seed] = 1L
                    it[data] = ByteArray(0)
                }
                val id2 = Users.insertAndGetId {
                    it[email] = "b@mc.net"
                    it[name] = "B"
                    it[seed] = 2L
                    it[data] = ByteArray(0)
                }

                // C23: Upsert updating row 1 after row 2 was inserted must return id1 (NOT stale last_insert_rowid id2!)
                val upserted = Users.upsert(Users.email) {
                    it[email] = "a@mc.net"
                    it[name] = "A-updated"
                    it[seed] = 10L
                    it[data] = ByteArray(0)
                }
                assertEquals(id1.value, upserted[Users.id].value)
                assertNotEquals(id2.value, upserted[Users.id].value)

                // C11: Savepoint name containing quotes must NOT permit SQL injection
                val conn = connection()
                val sp = conn.setSavepoint("sp\"inject; DROP TABLE audit_users; --")
                conn.rollbackToSavepoint(sp)
                conn.releaseSavepoint(sp)
                assertEquals(2L, Users.selectAll().count())
            }

            // C1 & C18: Concurrent suspendTransactions on shared :memory: serialize cleanly
            coroutineScope {
                val jobs = (1..6).map { i ->
                    async {
                        suspendTransaction(db) {
                            Users.insert {
                                it[email] = "concurrent$i@mc.net"
                                it[name] = "User$i"
                                it[seed] = Long.MIN_VALUE + i
                                it[data] = byteArrayOf(i.toByte())
                            }
                        }
                    }
                }
                jobs.awaitAll()
            }

            suspendTransaction(db) {
                assertEquals(8L, Users.selectAll().count())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testMutualFkCycleCreateAndDropAndClosedGuard() = runTest {
        val driver = SqliteDriver(":memory:")
        val db = KmpDatabase.connect(driver)
        try {
            suspendTransaction(db) {
                SchemaUtils.create(CycleA, CycleB)
                assertTrue(SchemaUtils.exists(CycleA))
                assertTrue(SchemaUtils.exists(CycleB))
                SchemaUtils.drop(CycleA, CycleB)
                assertFalse(SchemaUtils.exists(CycleA))
                assertFalse(SchemaUtils.exists(CycleB))
            }
        } finally {
            db.close()
            // Double close must be safe (C13)
            driver.close()
        }

        // Operations on closed driver must throw IllegalStateException (C13)
        assertFailsWith<IllegalStateException> {
            driver.openConnection()
        }
    }
}
