package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.UtcOffset
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.driver.spi.*
import kotlin.test.*
import kotlin.time.Instant

@OptIn(InternalApi::class)
class AuditRemediationDriverTest {

    private class MockConn(
        private val onRollback: () -> Unit = {},
        private val onDiscard: () -> Unit = {}
    ) : SqlConnection {
        override var isClosed: Boolean = false
        override var isInTransaction: Boolean = false
        var rolledBack = false

        override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement =
            object : SqlPreparedStatement {
                override fun set(index: Int, value: Any, columnType: IColumnType<*>) = Unit
                override fun setNull(index: Int, columnType: IColumnType<*>) = Unit
                override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) = Unit
                override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) = Unit
                override suspend fun executeQuery(): SqlResult = ListSqlResult.EMPTY
                override suspend fun executeUpdate(): Int = 0
                override suspend fun addBatch() = Unit
                override suspend fun executeBatch(): IntArray = IntArray(0)
                override suspend fun generatedKeys(): SqlResult? = null
                override suspend fun close() = Unit
            }

        override suspend fun execute(sql: String): Int = 0
        override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
            isInTransaction = true
        }
        override suspend fun commit() {
            isInTransaction = false
        }
        override suspend fun rollback() {
            rolledBack = true
            isInTransaction = false
            onRollback()
        }
        override suspend fun setSavepoint(name: String) = DriverSavepoint(name)
        override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) = Unit
        override suspend fun releaseSavepoint(savepoint: DriverSavepoint) = Unit
        override suspend fun listTables(schema: String?): List<String> = emptyList()
        override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> = emptyList()
        override suspend fun close() {
            isClosed = true
            onDiscard()
        }
    }

    private class MockDriver(
        override val supportsConnectionPooling: Boolean = true
    ) : SqlDriver {
        var openCount = 0
        var discardCount = 0
        var rollbackCount = 0

        override val url = "mock://test"
        override val vendor = "postgresql"
        override val dialect: DatabaseDialect = PostgreSQLDialect()
        override val fullVersion = "16.0"
        override val version = Version.from("16.0")
        override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.postgres()
        override val supportsAlterTableWithAddColumn = true
        override val supportsAlterTableWithDropColumn = true
        override val supportsMultipleResultSets = false
        override val supportsSelectForUpdate = true

        override suspend fun openConnection(): SqlConnection {
            openCount++
            return MockConn(onRollback = { rollbackCount++ })
        }

        override suspend fun discardConnection(connection: SqlConnection) {
            discardCount++
            connection.close()
        }

        override suspend fun close() = Unit
    }

    @Test
    fun testConcurrentSuspendTransactionsMaintainIsolatedContext() = runTest {
        val db = KmpDatabase.connect(MockDriver())
        try {
            val (id1, id2) = coroutineScope {
                val a = async {
                    suspendTransaction(db) {
                        val myId = transactionId
                        assertEquals(myId, currentTransaction().transactionId)
                        assertEquals(myId, currentKmpTransaction().transactionId)
                        yield()
                        assertEquals(myId, currentTransaction().transactionId)
                        assertEquals(myId, currentKmpTransaction().transactionId)
                        myId
                    }
                }
                val b = async {
                    suspendTransaction(db) {
                        val myId = transactionId
                        assertEquals(myId, currentTransaction().transactionId)
                        assertEquals(myId, currentKmpTransaction().transactionId)
                        yield()
                        assertEquals(myId, currentTransaction().transactionId)
                        assertEquals(myId, currentKmpTransaction().transactionId)
                        myId
                    }
                }
                a.await() to b.await()
            }
            assertNotEquals(id1, id2)
        } finally {
            db.close()
        }
    }

    @Test
    fun testCancellationNotWrappedNotRetriedAndRollsBack() = runTest {
        val driver = MockDriver()
        val db = KmpDatabase.connect(driver)
        var attempts = 0
        try {
            assertFailsWith<CancellationException> {
                suspendTransaction(db) {
                    attempts++
                    connection() // acquire & begin tx
                    throw CancellationException("user cancelled")
                }
            }
            assertEquals(1, attempts)
            assertEquals(1, driver.rollbackCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun testPooledSqlDriverIdempotentReleaseAndDirtyEviction() = runTest {
        val delegate = MockDriver(supportsConnectionPooling = true)
        val pool = PooledSqlDriver(delegate, maxConnections = 1)
        try {
            val conn = pool.openConnection()
            conn.beginTransaction(IsolationLevel.READ_COMMITTED, false)
            // Release while still in transaction -> must be discarded, not recycled
            pool.releaseConnection(conn)
            // Double release must be a safe no-op (no permit inflation)
            pool.releaseConnection(conn)
            assertEquals(1, delegate.discardCount)

            // Acquiring next connection should succeed and open a fresh one
            val conn2 = pool.openConnection()
            assertEquals(2, delegate.openCount)
            pool.releaseConnection(conn2)
        } finally {
            pool.close()
        }
    }

    @Test
    fun testListSqlResultEmptyReusableAndConvertValue() = runTest {
        // H20: ListSqlResult.EMPTY can be iterated repeatedly
        assertTrue(ListSqlResult.EMPTY.mapRows { it }.toList().isEmpty())
        assertTrue(ListSqlResult.EMPTY.mapRows { it }.toList().isEmpty())

        // C25 & H20: LocalDateTime & OffsetDateTime -> Instant + unsigned ints
        val dt = LocalDateTime(2026, 6, 15, 12, 0, 0)
        val odt = OffsetDateTime.of(dt, UtcOffset(hours = 2))
        val row = ListSqlRow(
            listOf("ts", "tstz", "u", "ul", "ch"),
            listOf(dt, odt, 42L, 99L, "A")
        )
        assertEquals(Instant.parse("2026-06-15T12:00:00Z"), row.getObject(1, Instant::class))
        assertEquals(Instant.parse("2026-06-15T10:00:00Z"), row.getObject(2, Instant::class))
        assertEquals(42u, row.getObject(3, UInt::class))
        assertEquals(99uL, row.getObject(4, ULong::class))
        assertEquals('A', row.getObject(5, Char::class))
    }

    @Test
    fun testDefaultIdentifierManagerQuotesDialectKeywords() {
        withDialect(PostgreSQLDialect()) {
            val pg = DefaultIdentifierManager.postgres()
            assertTrue(pg.needQuotes("limit"))
            assertTrue(pg.needQuotes("returning"))
        }
        withDialect(SQLiteDialect()) {
            val sqlite = DefaultIdentifierManager.sqlite()
            assertTrue(sqlite.needQuotes("offset"))
            assertTrue(sqlite.needQuotes("index"))
        }
        withDialect(MysqlDialect()) {
            val mysql = DefaultIdentifierManager.mysql()
            assertTrue(mysql.needQuotes("show"))
        }
    }
}
