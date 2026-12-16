package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import org.jetbrains.exposed.v1.exceptions.UnsupportedByDialectException
import kotlin.test.*

@OptIn(InternalApi::class)
class AuditRemediationPass2SqliteTest {

    object Items : IntIdTable("pass2_sqlite_items") {
        val name = varchar("name", 64)
    }

    object AuditLog : IntIdTable("pass2_sqlite_audit_log") {
        val msg = varchar("msg", 128)
    }

    object CycleA : IntIdTable("pass2_cycle_a") {
        val label = varchar("label", 32)
        val bRef = optReference("b_ref", CycleB)
    }

    object CycleB : IntIdTable("pass2_cycle_b") {
        val label = varchar("label", 32)
        val aRef = optReference("a_ref", CycleA)
    }

    private class RecordingBridge(
        private val reportedVersion: String = "3.46.0"
    ) : SqliteHostBridge {
        var nextHandle = 1L
        var versionCalls = 0
        var failRollback = false
        val executed = mutableListOf<String>()

        override fun open(config: SqliteDriverConfig): Long = nextHandle++
        override fun close(handle: Long) = Unit

        override fun execute(handle: Long, sql: String, params: List<Any?>): SqliteExecResult {
            executed.add(sql)
            if (failRollback && sql == "ROLLBACK") {
                throw SqlException("simulated rollback failure", errorCode = 1)
            }
            return SqliteExecResult(changes = 0, lastInsertRowId = 0L)
        }

        override fun query(handle: Long, sql: String, params: List<Any?>): SqliteQueryResult =
            SqliteQueryResult(emptyList(), emptyList())

        override fun version(): String {
            versionCalls++
            return reportedVersion
        }
    }

    @Test
    fun testSqliteDriverConfigValidationAndMemoryPathDetection() {
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("   ") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("bad\u0000.db") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig(":resource:https://example.com/x.db") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig(":RESOURCE:local.db") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("file:test.db?mode=ro") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig(":memory:", busyTimeoutMs = -1) }

        val allowed = SqliteDriverConfig("file::memory:?cache=shared", allowUri = true)
        assertTrue(allowed.allowUri)

        assertTrue(isSqliteMemoryPath(":memory:"))
        assertTrue(isSqliteMemoryPath("file::memory:"))
        assertTrue(isSqliteMemoryPath("file::memory:?cache=shared"))
        assertTrue(isSqliteMemoryPath("FILE::memory:"))
        assertTrue(isSqliteMemoryPath("file:memdb1?mode=memory&cache=shared"))
        assertTrue(isSqliteMemoryPath("file:mem?MODE=MEMORY#frag"))

        assertFalse(isSqliteMemoryPath("app.db"))
        assertFalse(isSqliteMemoryPath("/tmp/app.sqlite"))
        assertFalse(isSqliteMemoryPath("file:app.db?mode=rwc"))
        assertFalse(isSqliteMemoryPath("file:app.db?cache=shared"))
        assertFalse(isSqliteMemoryPath("file::memory:extra"))
    }

    @Test
    fun testEncodeSqliteArrayAndIsSqliteInsertStatement() {
        assertEquals("[]", encodeSqliteArray(emptyArray<Any?>()))
        assertEquals(
            "[\"a,b\",\"c\\\"d\",\"e[f]g\",\"h\\\\i\",\"j\\nk\\r\\tl\",\"\\u0001\"]",
            encodeSqliteArray(arrayOf("a,b", "c\"d", "e[f]g", "h\\i", "j\nk\r\tl", "\u0001"))
        )
        assertEquals("[1,2,3.5,true,false,null]", encodeSqliteArray(arrayOf<Any?>(1, 2L, 3.5, true, false, null)))
        assertEquals("[[\"x\",1],\"y\"]", encodeSqliteArray(arrayOf<Any?>(arrayOf<Any?>("x", 1), "y")))

        assertTrue(isSqliteInsertStatement("INSERT INTO t VALUES (1)"))
        assertTrue(isSqliteInsertStatement("  -- comment\n /* block */ replace into t values (1)"))
        assertTrue(isSqliteInsertStatement("\tINSERT\nINTO t"))
        assertFalse(isSqliteInsertStatement("INSERTED"))
        assertFalse(isSqliteInsertStatement("INSERT_LOG"))
        assertFalse(isSqliteInsertStatement("SELECT 1"))
        assertFalse(isSqliteInsertStatement("-- INSERT INTO t"))
        assertFalse(isSqliteInsertStatement("/* INSERT INTO t"))
        assertFalse(isSqliteInsertStatement(""))
    }

    @Test
    fun testBridgedSqliteDriverPragmasVersionCacheReadOnlyAndFailedRollback() = runTest {
        val fileBridge = RecordingBridge("3.46.1")
        val fileDriver = BridgedSqliteDriver(
            SqliteDriverConfig(
                path = "app.db",
                busyTimeoutMs = 2500,
                foreignKeys = true,
                walMode = true,
                bridge = fileBridge
            )
        )
        try {
            assertTrue(fileDriver.supportsConnectionPooling)
            val conn = fileDriver.openConnection()
            assertTrue("PRAGMA busy_timeout = 2500" in fileBridge.executed)
            assertTrue("PRAGMA foreign_keys = ON" in fileBridge.executed)
            assertTrue("PRAGMA journal_mode = WAL" in fileBridge.executed)

            assertEquals("3.46.1", fileDriver.fullVersion)
            assertEquals("3.46.1", fileDriver.fullVersion)
            assertTrue(fileDriver.version.covers(3, 46, 0))
            assertEquals(1, fileBridge.versionCalls)

            val stmt = conn.prepareStatement("SELECT ?")
            assertFailsWith<IllegalArgumentException> { stmt.set(0, 1, IntegerColumnType()) }
            assertFailsWith<IllegalArgumentException> {
                stmt.set(SQLITE_MAX_VARIABLE_NUMBER + 1, 1, IntegerColumnType())
            }
            stmt.close()

            conn.beginTransaction(readOnly = true)
            assertTrue("PRAGMA query_only = ON" in fileBridge.executed)
            conn.commit()
            assertTrue("PRAGMA query_only = OFF" in fileBridge.executed)

            // Failed rollback must keep connection marked in-transaction and invalid (not recycled)
            conn.beginTransaction(readOnly = false)
            fileBridge.failRollback = true
            assertFailsWith<SqlException> { conn.rollback() }
            assertTrue(conn.isInTransaction)
            assertFalse(conn.isValid())
            conn.close()
        } finally {
            fileDriver.close()
        }

        // Memory-backed bridge skips WAL and disables pooling; version cache invalidates on bridge swap
        val prevRegistryBridge = SqliteHostRegistry.bridge
        try {
            val memBridge1 = RecordingBridge("3.45.0")
            val memBridge2 = RecordingBridge("3.47.0")
            SqliteHostRegistry.bridge = memBridge1
            val memDriver = BridgedSqliteDriver(
                SqliteDriverConfig(path = ":memory:", busyTimeoutMs = 1000, foreignKeys = false, walMode = true)
            )
            try {
                assertFalse(memDriver.supportsConnectionPooling)
                assertEquals("3.45.0", memDriver.fullVersion)
                assertEquals("3.45.0", memDriver.fullVersion)
                assertEquals(1, memBridge1.versionCalls)

                SqliteHostRegistry.bridge = memBridge2
                assertEquals("3.47.0", memDriver.fullVersion)
                assertEquals(1, memBridge2.versionCalls)

                val memConn = memDriver.openConnection()
                assertTrue("PRAGMA busy_timeout = 1000" in memBridge2.executed)
                assertTrue("PRAGMA foreign_keys = OFF" in memBridge2.executed)
                assertFalse("PRAGMA journal_mode = WAL" in memBridge2.executed)
                memDriver.releaseConnection(memConn)
            } finally {
                memDriver.close()
            }
        } finally {
            SqliteHostRegistry.bridge = prevRegistryBridge
        }
    }

    @Test
    fun testReadOnlyTransactionRejectsWritesAndRestoresReadWrite() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Items)
                Items.insert { it[name] = "initial" }
            }

            suspendTransaction(db, readOnly = true) {
                assertEquals(1L, Items.selectAll().count())
                assertFailsWith<ExposedSQLException> {
                    Items.insert { it[name] = "blocked" }
                }
                assertFailsWith<ExposedSQLException> {
                    Items.deleteWhere { Items.name eq "initial" }
                }
            }

            // Read-only rollback path must also restore PRAGMA query_only = OFF
            assertFailsWith<IllegalStateException> {
                suspendTransaction(db, readOnly = true) {
                    assertEquals(1L, Items.selectAll().count())
                    error("abort read-only")
                }
            }

            suspendTransaction(db) {
                Items.insert { it[name] = "after" }
                assertEquals(2L, Items.selectAll().count())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testCreateTriggerMultiStatementBatchInsertAndNoForUpdate() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Items, AuditLog)
                exec(
                    """
                    CREATE TRIGGER trg_pass2_items_ins
                    AFTER INSERT ON pass2_sqlite_items
                    BEGIN
                        INSERT INTO pass2_sqlite_audit_log (msg) VALUES ('ins:' || NEW.name);
                        INSERT INTO pass2_sqlite_audit_log (msg) VALUES ('done:' || NEW.name);
                    END;
                    """.trimIndent()
                )

                val inserted = Items.batchInsert(listOf("alpha", "beta", "gamma")) { label ->
                    this[Items.name] = label
                }
                assertEquals(3, inserted.size)
                assertEquals(listOf("alpha", "beta", "gamma"), inserted.map { it[Items.name] })
                assertEquals(3, inserted.map { it[Items.id].value }.distinct().size)
                assertEquals(6L, AuditLog.selectAll().count())

                val noLockRows = Items.selectAll().forUpdate(ForUpdateOption.NoForUpdateOption).toList()
                assertEquals(3, noLockRows.size)
                assertFailsWith<UnsupportedByDialectException> {
                    Items.selectAll().forUpdate(ForUpdateOption.ForUpdate).toList()
                }

                assertTrue(Items.updateReturning { }.toList().isEmpty())
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testCyclicFkDropWithRowsAndForeignKeysOffPreserved() = runTest {
        val dbOn = KmpDatabase.connect(SqliteDriver(SqliteDriverConfig(":memory:", foreignKeys = true)))
        try {
            suspendTransaction(dbOn) {
                SchemaUtils.create(CycleA, CycleB)
                val aId = CycleA.insertAndGetId { it[label] = "a1" }
                val bId = CycleB.insertAndGetId {
                    it[label] = "b1"
                    it[aRef] = aId
                }
                CycleA.update({ CycleA.id eq aId }) { it[bRef] = bId }

                SchemaUtils.drop(CycleA, CycleB)
                assertFalse(SchemaUtils.exists(CycleA))
                assertFalse(SchemaUtils.exists(CycleB))
            }
        } finally {
            dbOn.close()
        }

        val dbOff = KmpDatabase.connect(SqliteDriver(SqliteDriverConfig(":memory:", foreignKeys = false)))
        try {
            suspendTransaction(dbOff) {
                SchemaUtils.create(CycleA, CycleB)
                SchemaUtils.drop(CycleA, CycleB)
                val fkEnabled = exec("PRAGMA foreign_keys") { it.getObject(1, Long::class) ?: -1L }.first()
                assertEquals(0L, fkEnabled)
            }
        } finally {
            dbOff.close()
        }
    }
}
