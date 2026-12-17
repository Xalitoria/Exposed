package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.test.*

@OptIn(InternalApi::class)
class AuditRemediationPass3SqliteTest {

    private class SimBridge : SqliteHostBridge {
        var nextHandle = 1L
        var closeCalls = 0
        var inTx = false
        var queryOnly = false
        var failRollback = false
        var failQueryOnlyOff = false
        var throwOnExecute: Throwable? = null

        override fun open(config: SqliteDriverConfig): Long = nextHandle++

        override fun close(handle: Long) {
            closeCalls++
        }

        override fun execute(handle: Long, sql: String, params: List<Any?>): SqliteExecResult {
            throwOnExecute?.let { throw it }
            val upper = sql.trim().uppercase()
            when {
                upper == "BEGIN" || upper == "BEGIN IMMEDIATE" -> {
                    if (inTx) throw SqlException("cannot start a transaction within a transaction", errorCode = 1)
                    inTx = true
                }
                upper == "COMMIT" -> inTx = false
                upper == "ROLLBACK" -> {
                    if (failRollback) throw SqlException("simulated rollback failure", errorCode = 1)
                    if (!inTx) throw SqlException("cannot rollback - no transaction is active", errorCode = 1)
                    inTx = false
                }
                upper == "PRAGMA QUERY_ONLY = ON" -> queryOnly = true
                upper == "PRAGMA QUERY_ONLY = OFF" -> {
                    if (failQueryOnlyOff) throw SqlException("simulated query_only reset failure", errorCode = 1)
                    queryOnly = false
                }
            }
            return SqliteExecResult(0, 0L)
        }

        override fun query(handle: Long, sql: String, params: List<Any?>): SqliteQueryResult {
            if (sql.trim().equals("PRAGMA query_only", ignoreCase = true)) {
                return SqliteQueryResult(listOf("query_only"), listOf(listOf(if (queryOnly) 1L else 0L)))
            }
            return SqliteQueryResult(emptyList(), emptyList())
        }
    }

    object UpsertItems : IntIdTable("p3_upsert_items") {
        val code = varchar("code", 32).uniqueIndex()
        val label = varchar("label", 64)
        val preserved = varchar("preserved", 64)
    }

    object TriggerItems : IntIdTable("p3_trigger_items") {
        val name = varchar("name", 64)
    }

    object RestrictCycleA : IntIdTable("p3_restrict_a") {
        val label = varchar("label", 32)
        val bRef = optReference("b_ref", RestrictCycleB, onDelete = ReferenceOption.RESTRICT)
    }

    object RestrictCycleB : IntIdTable("p3_restrict_b") {
        val label = varchar("label", 32)
        val aRef = optReference("a_ref", RestrictCycleA, onDelete = ReferenceOption.RESTRICT)
    }

    @Test
    fun testConfigValidationMemoryPathPercentDecodingAndCteInsertDetection() {
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("app.db?enable_load_extension=true") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig(":memory:?cache=shared") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("  :resource:foo.db") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("\t:RESOURCE:foo.db") }
        assertFailsWith<IllegalArgumentException> { SqliteDriverConfig("  file:app.db?mode=ro") }

        assertTrue(SqliteDriverConfig("file::memory:?cache=shared", allowUri = true).allowUri)
        assertTrue(SqliteDriverConfig(":memory:?cache=shared", allowUri = true).allowUri)

        assertTrue(isSqliteMemoryPath(":memory:?cache=shared"))
        assertTrue(isSqliteMemoryPath(":memory:#frag"))
        assertTrue(isSqliteMemoryPath("file:mem?%6dode=memory"))
        assertTrue(isSqliteMemoryPath("file:mem?mode=%6demory"))
        assertTrue(isSqliteMemoryPath("file:mem?%4Dode=%4Demory#frag"))
        assertTrue(isSqliteMemoryPath("file:%3amemory%3a"))
        assertFalse(isSqliteMemoryPath(":memory:extra"))
        assertFalse(isSqliteMemoryPath("file:app.db?mode=rwc"))

        assertTrue(isSqliteInsertStatement("WITH cte AS (SELECT 1) INSERT INTO t VALUES (1)"))
        assertTrue(isSqliteInsertStatement("/* c */ WITH RECURSIVE cte(n) AS (SELECT 1) REPLACE INTO t SELECT n FROM cte"))
        assertFalse(isSqliteInsertStatement("WITH cte AS (SELECT 'INSERT') SELECT * FROM cte"))
        assertFalse(isSqliteInsertStatement("WITH cte AS (SELECT 1) DELETE FROM t"))
    }

    @Test
    fun testNulSqlRejectedOnSqliteAndBridgedDrivers() = runTest {
        val driver = SqliteDriver(":memory:")
        try {
            val conn = driver.openConnection()
            try {
                assertFailsWith<IllegalArgumentException> { conn.prepareStatement("SELECT 1\u0000; DROP TABLE x") }
                assertFailsWith<IllegalArgumentException> { conn.execute("DELETE FROM x\u0000 WHERE id = 999") }
            } finally {
                driver.releaseConnection(conn)
            }
        } finally {
            driver.close()
        }

        val bridged = BridgedSqliteDriver(SqliteDriverConfig(":memory:", bridge = SimBridge()))
        try {
            val conn = bridged.openConnection()
            try {
                assertFailsWith<IllegalArgumentException> { conn.prepareStatement("SELECT 1\u0000") }
                assertFailsWith<IllegalArgumentException> { conn.execute("SELECT 1\u0000") }
            } finally {
                bridged.releaseConnection(conn)
            }
        } finally {
            bridged.close()
        }
    }

    @Test
    fun testBridgedDriverTaintPropagationRethrowAndDeferredClose() = runTest {
        // Rethrows Error, IAE, ISE directly without wrapping in SqlException (P3-M53)
        val bridge = SimBridge()
        val driver = BridgedSqliteDriver(SqliteDriverConfig(":memory:", bridge = bridge))
        try {
            val conn = driver.openConnection()
            try {
                bridge.throwOnExecute = IllegalArgumentException("bad arg")
                assertFailsWith<IllegalArgumentException> { conn.execute("SELECT 1") }
                bridge.throwOnExecute = IllegalStateException("bad state")
                assertFailsWith<IllegalStateException> { conn.execute("SELECT 1") }
                bridge.throwOnExecute = AssertionError("fatal")
                assertFailsWith<AssertionError> { conn.execute("SELECT 1") }
                bridge.throwOnExecute = null

                // Deferred close while holding shared handle (P3-M51)
                driver.close()
                assertEquals(0, bridge.closeCalls)
                assertFailsWith<IllegalStateException> { driver.openConnection() }
            } finally {
                driver.releaseConnection(conn)
            }
            assertEquals(1, bridge.closeCalls)
        } finally {
            driver.close()
        }

        // Failed rollback taints shared :memory: handle on driver (P3-H21)
        val taintBridge = SimBridge()
        val taintDriver = BridgedSqliteDriver(SqliteDriverConfig(":memory:", bridge = taintBridge))
        try {
            val c1 = taintDriver.openConnection()
            c1.beginTransaction()
            taintBridge.failRollback = true
            taintDriver.releaseConnection(c1)
            assertEquals(1, taintBridge.closeCalls)
            assertFailsWith<IllegalStateException> { taintDriver.openConnection() }
        } finally {
            taintDriver.close()
        }

        // Failed PRAGMA query_only = OFF reset taints shared :memory: handle (P3-H21)
        val roBridge = SimBridge()
        val roDriver = BridgedSqliteDriver(SqliteDriverConfig(":memory:", bridge = roBridge))
        try {
            val c1 = roDriver.openConnection()
            c1.execute("PRAGMA query_only = ON")
            assertFalse(c1.isValid())
            roBridge.failQueryOnlyOff = true
            roDriver.releaseConnection(c1)
            assertFailsWith<IllegalStateException> { roDriver.openConnection() }
        } finally {
            roDriver.close()
        }
    }

    @Test
    fun testRawBeginQueryOnlyCleanupAndDeferredCloseOnSqliteDriver() = runTest {
        val driver = SqliteDriver(":memory:")
        try {
            val c1 = driver.openConnection()
            c1.execute("CREATE TABLE p3_raw (x INT)")
            c1.execute("BEGIN")
            assertTrue(c1.isInTransaction)
            assertFalse(c1.isValid())
            c1.execute("INSERT INTO p3_raw VALUES (1)")
            driver.releaseConnection(c1)

            // Uncommitted raw BEGIN must have been rolled back before handing out c2
            val c2 = driver.openConnection()
            assertFalse(c2.isInTransaction)
            assertTrue(c2.isValid())
            val countStmt = c2.prepareStatement("SELECT COUNT(*) FROM p3_raw")
            val rows = mutableListOf<Long>()
            countStmt.executeQuery().use { res ->
                res.mapRows { it.getObject(1, Long::class) ?: -1L }.collect { v -> if (v != null) rows.add(v) }
            }
            countStmt.close()
            assertEquals(listOf(0L), rows)

            // Raw PRAGMA query_only = ON marks invalid and is reset to OFF on release
            c2.execute("PRAGMA query_only = ON")
            assertFalse(c2.isValid())
            driver.releaseConnection(c2)

            val c3 = driver.openConnection()
            assertTrue(c3.isValid())
            c3.execute("INSERT INTO p3_raw VALUES (2)")
            // Calling close() while holding shared :memory: connection must not self-deadlock (P3-M51)
            driver.close()
            assertFailsWith<IllegalStateException> { driver.openConnection() }
            driver.releaseConnection(c3)
        } finally {
            driver.close()
        }
    }

    @Test
    fun testStaleChangesNotReturnedForDdlOrPragmaAfterDml() = runTest {
        val driver = SqliteDriver(":memory:")
        try {
            val conn = driver.openConnection()
            try {
                conn.execute("CREATE TABLE p3_chg_t (x INT)")
                val ins = conn.prepareStatement("INSERT INTO p3_chg_t VALUES (1)")
                assertEquals(1, ins.executeUpdate())
                ins.close()

                val ddl = conn.prepareStatement("CREATE TABLE p3_chg_u (x INT)")
                assertEquals(0, ddl.executeUpdate())
                ddl.close()

                val pragma = conn.prepareStatement("PRAGMA user_version = 42")
                assertEquals(0, pragma.executeUpdate())
                pragma.close()

                assertEquals(0, conn.execute("PRAGMA user_version = 43"))
            } finally {
                driver.releaseConnection(conn)
            }
        } finally {
            driver.close()
        }
    }

    @Test
    fun testUpsertReturningBatchInsertTriggerIndexedMissingColumnHavingAndCyclicRestrictDrop() = runTest {
        val dbA = KmpDatabase.connect(SqliteDriver(":memory:"))
        val dbB = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(dbA) {
                // P3-H23: upsert returns actual onUpdate & onUpdateExclude values on conflict
                SchemaUtils.create(UpsertItems, TriggerItems, RestrictCycleA, RestrictCycleB)
                UpsertItems.insert {
                    it[code] = "k1"
                    it[label] = "orig-label"
                    it[preserved] = "keep-me"
                }
                val excludedRes = UpsertItems.upsert(
                    UpsertItems.code,
                    onUpdateExclude = listOf(UpsertItems.preserved)
                ) {
                    it[code] = "k1"
                    it[label] = "new-label"
                    it[preserved] = "overwrite-ignored"
                }
                assertEquals("new-label", excludedRes[UpsertItems.label])
                assertEquals("keep-me", excludedRes[UpsertItems.preserved])

                val customRes = UpsertItems.upsert(
                    UpsertItems.code,
                    onUpdate = { it[UpsertItems.label] = "from-onUpdate" }
                ) {
                    it[code] = "k1"
                    it[label] = "stale-insert-label"
                    it[preserved] = "stale-preserved"
                }
                assertEquals("from-onUpdate", customRes[UpsertItems.label])

                // P3-H24: batchInsert with BEFORE INSERT trigger skipping row 0 aligns generated ID to row 1
                exec(
                    """
                    CREATE TRIGGER trg_p3_skip BEFORE INSERT ON p3_trigger_items
                    WHEN NEW.name = 'skip'
                    BEGIN
                        SELECT RAISE(IGNORE);
                    END;
                    """.trimIndent()
                )
                val inserted = TriggerItems.batchInsert(listOf("skip", "keep")) {
                    this[TriggerItems.name] = it
                }
                assertEquals(1, inserted.size)
                assertEquals("keep", inserted.single()[TriggerItems.name])
                assertEquals(1, inserted.single()[TriggerItems.id].value)

                // P3-M47: count() with HAVING without GROUP BY
                assertEquals(0L, TriggerItems.select(TriggerItems.id.count()).having { TriggerItems.id.count() greater 5L }.count())
                assertEquals(1L, TriggerItems.select(TriggerItems.id.count()).having { TriggerItems.id.count() greater 0L }.count())

                // P3-H18: adding a new indexed column to an existing table succeeds
                val v1 = object : Table("p3_evolve") {
                    val id = integer("id")
                    override val primaryKey = PrimaryKey(id)
                }
                val v2 = object : Table("p3_evolve") {
                    val id = integer("id")
                    val email = varchar("email", 64).nullable().index("idx_p3_evolve_email")
                    override val primaryKey = PrimaryKey(id)
                }
                SchemaUtils.create(v1)
                SchemaUtils.createMissingTablesAndColumns(v2)

                // P3-M50: cyclic SQLite drop succeeds with nullable ON DELETE RESTRICT FKs
                val aId = RestrictCycleA.insertAndGetId { it[label] = "a" }
                val bId = RestrictCycleB.insertAndGetId {
                    it[label] = "b"
                    it[aRef] = aId
                }
                RestrictCycleA.update({ RestrictCycleA.id eq aId }) { it[bRef] = bId }
                SchemaUtils.drop(RestrictCycleA, RestrictCycleB)
                assertFalse(SchemaUtils.exists(RestrictCycleA))
                assertFalse(SchemaUtils.exists(RestrictCycleB))
                // Dropping non-existent cyclic tables is safe
                SchemaUtils.drop(RestrictCycleA, RestrictCycleB)

                // P3-M50: cyclic SQLite drop propagates real SqlException instead of swallowing
                SchemaUtils.create(RestrictCycleA, RestrictCycleB)
                exec("PRAGMA query_only = ON")
                try {
                    assertFailsWith<ExposedSQLException> { SchemaUtils.drop(RestrictCycleA, RestrictCycleB) }
                } finally {
                    exec("PRAGMA query_only = OFF")
                }

                // P3-H20: interleaved real :memory: SQLite transactions (dbA -> dbB -> dbA) do not deadlock
                suspendTransaction(dbB) {
                    exec("SELECT 1")
                    suspendTransaction(dbA) {
                        assertEquals(1L, TriggerItems.selectAll().count())
                    }
                }
            }
        } finally {
            dbB.close()
            dbA.close()
        }
    }
}
