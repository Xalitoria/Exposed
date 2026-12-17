package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import org.jetbrains.exposed.v1.exceptions.UnsupportedByDialectException
import kotlin.test.*

@OptIn(InternalApi::class)
class AuditRemediationPass2DriverTest {

    private object NoOpSqlLogger : SqlLogger {
        override fun log(context: StatementContext, transaction: Transaction) = Unit
    }

    private class StubStatement(
        private val queryRows: List<ListSqlRow>,
        private val onBound: (Int, Any?) -> Unit,
        private val onClose: () -> Unit
    ) : SqlPreparedStatement {
        override var queryTimeoutSeconds: Int? = null
        override var fetchSize: Int? = null

        override fun set(index: Int, value: Any, columnType: IColumnType<*>) = onBound(index, value)
        override fun setNull(index: Int, columnType: IColumnType<*>) = onBound(index, null)
        override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) = onBound(index, bytes)
        override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) = onBound(index, array)
        override suspend fun executeQuery(): SqlResult = ListSqlResult(queryRows)
        override suspend fun executeUpdate(): Int = 1
        override suspend fun addBatch() = Unit
        override suspend fun executeBatch(): IntArray = IntArray(0)
        override suspend fun generatedKeys(): SqlResult? = null
        override suspend fun close() = onClose()
    }

    private class StubConnection(
        private val driver: StubDriver
    ) : SqlConnection {
        override var isClosed: Boolean = false
        override var isInTransaction: Boolean = false
        var failRollbackWith: Throwable? = null

        override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
            driver.preparedSql.add(sql)
            return StubStatement(
                queryRows = driver.nextQueryRows,
                onBound = { _, v -> driver.lastBoundValue = v },
                onClose = { driver.rawStmtCloseCount++ }
            )
        }

        override suspend fun execute(sql: String): Int = 0
        override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
            isInTransaction = true
        }

        override suspend fun commit() {
            isInTransaction = false
        }

        override suspend fun rollback() {
            failRollbackWith?.let { throw it }
            isInTransaction = false
        }

        override suspend fun setSavepoint(name: String): DriverSavepoint = DriverSavepoint(name)
        override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) = Unit
        override suspend fun releaseSavepoint(savepoint: DriverSavepoint) = Unit
        override suspend fun listTables(schema: String?): List<String> = emptyList()
        override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> = emptyList()
        override suspend fun close() {
            isClosed = true
        }
    }

    private class StubDriver(
        override val dialect: DatabaseDialect = PostgreSQLDialect(),
        override val supportsSelectForUpdate: Boolean = true
    ) : SqlDriver {
        var openCount = 0
        var rawStmtCloseCount = 0
        var lastBoundValue: Any? = null
        var nextQueryRows: List<ListSqlRow> = emptyList()
        var lastConnection: StubConnection? = null
        val preparedSql = mutableListOf<String>()

        override val url = "mock://pass2"
        override val vendor = if (dialect is SQLiteDialect) "sqlite" else "postgresql"
        override val fullVersion = "16.0"
        override val version = Version.from("16.0")
        override val identifierManager: IdentifierManagerApi =
            if (dialect is SQLiteDialect) DefaultIdentifierManager.sqlite() else DefaultIdentifierManager.postgres()

        override suspend fun openConnection(): SqlConnection {
            openCount++
            return StubConnection(this).also { lastConnection = it }
        }

        override suspend fun close() = Unit
    }

    @Test
    fun testPooledPreparedStatementGuardsUseAfterReleaseAndIdempotentClose() = runTest {
        val delegate = StubDriver()
        val pool = PooledSqlDriver(delegate, maxConnections = 1)
        try {
            val conn = pool.openConnection()
            val stmt = conn.prepareStatement("SELECT 1")
            stmt.executeQuery()

            pool.releaseConnection(conn)
            // Releasing the connection closes all still-open pooled statements for that lease (P3-M44)
            assertEquals(1, delegate.rawStmtCloseCount)

            val colType = VarCharColumnType(32)
            assertFailsWith<IllegalStateException> { stmt.set(1, "x", colType) }
            assertFailsWith<IllegalStateException> { stmt.setNull(1, colType) }
            assertFailsWith<IllegalStateException> { stmt.executeQuery() }
            assertFailsWith<IllegalStateException> { stmt.executeUpdate() }
            assertFailsWith<IllegalStateException> { stmt.addBatch() }
            assertFailsWith<IllegalStateException> { stmt.executeBatch() }
            assertFailsWith<IllegalStateException> { stmt.generatedKeys() }
            assertFailsWith<IllegalStateException> { stmt.queryTimeoutSeconds = 5 }
            assertFailsWith<IllegalStateException> { stmt.fetchSize = 10 }

            // Closing after release must be idempotent and must not touch the underlying raw statement again
            stmt.close()
            stmt.close()
            assertEquals(1, delegate.rawStmtCloseCount)

            // Closing while active closes the raw statement once and blocks further use
            val conn2 = pool.openConnection()
            val stmt2 = conn2.prepareStatement("SELECT 2")
            stmt2.close()
            stmt2.close()
            assertEquals(2, delegate.rawStmtCloseCount)
            assertFailsWith<IllegalStateException> { stmt2.executeQuery() }
            pool.releaseConnection(conn2)
            assertEquals(2, delegate.rawStmtCloseCount)
        } finally {
            pool.close()
        }
    }

    @Test
    fun testPooledSqlDriverAcquireTimeoutAndValidation() = runTest {
        val delegate = StubDriver()
        assertFailsWith<IllegalArgumentException> { PooledSqlDriver(delegate, acquireTimeoutMs = -1L) }
        assertFailsWith<IllegalArgumentException> { PooledSqlDriver(delegate, idleTimeoutMs = -1L) }
        assertFailsWith<IllegalArgumentException> { PooledSqlDriver(delegate, maxLifetimeMs = -1L) }

        val pool = PooledSqlDriver(delegate, maxConnections = 1, acquireTimeoutMs = 50L)
        try {
            val conn1 = pool.openConnection()
            val err = assertFailsWith<SqlException> { pool.openConnection() }
            assertTrue(err.message.orEmpty().contains("50ms"))

            pool.releaseConnection(conn1)
            val conn2 = pool.openConnection()
            assertEquals(1, delegate.openCount)
            pool.releaseConnection(conn2)
        } finally {
            pool.close()
        }
    }

    @Test
    fun testAfterCommitHooksSkippedWhenClosed() = runTest {
        val driver = StubDriver()
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpSqlLogger })
        try {
            val manager = KmpTransactionManager.managerFor(db)
            var hookCount = 0
            val closedTx = KmpTransaction(db, manager, IsolationLevel.READ_COMMITTED, readOnly = false)
            closedTx.registerAfterCommitHook { hookCount++ }
            closedTx.close()
            closedTx.commit()
            assertEquals(0, hookCount)

            val openTx = KmpTransaction(db, manager, IsolationLevel.READ_COMMITTED, readOnly = false)
            openTx.registerAfterCommitHook { hookCount++ }
            openTx.commit()
            assertEquals(1, hookCount)
            openTx.close()
            openTx.commit()
            assertEquals(1, hookCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun testExecTransformExceptionNotWrappedOrRetriedAndRollbackWrapsSqlException() = runTest {
        val driver = StubDriver()
        driver.nextQueryRows = listOf(ListSqlRow(listOf("v"), listOf(1)))
        val db = KmpDatabase.connect(
            driver,
            DatabaseConfig {
                defaultMaxAttempts = 3
                sqlLogger = NoOpSqlLogger
            }
        )
        try {
            var attempts = 0
            val ex = assertFailsWith<IllegalArgumentException> {
                suspendTransaction(db) {
                    attempts++
                    exec("SELECT 1") {
                        throw IllegalArgumentException("user transform failure")
                    }
                }
            }
            assertEquals("user transform failure", ex.message)
            assertEquals(1, attempts)

            val manager = KmpTransactionManager.managerFor(db)
            val tx = KmpTransaction(db, manager, IsolationLevel.READ_COMMITTED, readOnly = false)
            try {
                tx.connection()
                driver.lastConnection!!.failRollbackWith = SqlException("rollback boom", errorCode = 42)
                val wrapped = assertFailsWith<ExposedSQLException> { tx.rollback() }
                assertEquals(42, wrapped.errorCode)
            } finally {
                tx.close()
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testDriverSavepointRejectsEmptyAndNul() {
        assertFailsWith<IllegalArgumentException> { DriverSavepoint("") }
        assertFailsWith<IllegalArgumentException> { DriverSavepoint("sp\u0000inject") }
        assertEquals("sp_valid", DriverSavepoint("sp_valid").name)
    }

    @Test
    fun testListSqlRowUnsignedRangeChecksRedactedErrorsAndSharedIndexMap() {
        for (neg in listOf<Any>(-1, (-1).toByte(), (-1).toShort(), -1L, BigInteger.valueOf(-1), BigDecimal("-1"), -1.0)) {
            assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(neg, UByte::class) }
            assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(neg, UShort::class) }
            assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(neg, UInt::class) }
            assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(neg, ULong::class) }
        }
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(256, UByte::class) }
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(65536, UShort::class) }
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(4294967296L, UInt::class) }
        assertFailsWith<IllegalArgumentException> {
            ListSqlRow.convertValue(BigInteger.parse("18446744073709551616"), ULong::class)
        }

        assertEquals(0.toUByte(), ListSqlRow.convertValue(0, UByte::class))
        assertEquals(UByte.MAX_VALUE, ListSqlRow.convertValue(255, UByte::class))
        assertEquals(UShort.MAX_VALUE, ListSqlRow.convertValue(65535, UShort::class))
        assertEquals(UInt.MAX_VALUE, ListSqlRow.convertValue(4294967295L, UInt::class))
        assertEquals(
            ULong.MAX_VALUE,
            ListSqlRow.convertValue(BigInteger.parse("18446744073709551615"), ULong::class)
        )

        val secret = "super-secret-pii-token-98765"
        val boolErr = assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(secret, Boolean::class) }
        assertFalse(boolErr.message.orEmpty().contains(secret))
        assertTrue(boolErr.message.orEmpty().contains("String"))

        val bytesErr = assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(987654321, ByteArray::class) }
        assertFalse(bytesErr.message.orEmpty().contains("987654321"))

        val cols = listOf("Id", "UserName", "id")
        val indexMap = ListSqlRow.buildColumnIndexMap(cols)
        val row = ListSqlRow(cols, listOf(1, "Alice", 99), indexMap)
        assertEquals(1, row.getObject("ID"))
        assertEquals("Alice", row.getObject("username"))
    }

    private class CountingVarCharColumnType : VarCharColumnType(64) {
        var calls = 0
        override fun notNullValueToDB(value: String): Any {
            calls++
            return "enc-$calls:$value"
        }
    }

    @Test
    fun testQueriesNegativeLimitRejectedInsertReusesConvertedValueAndNoForUpdate() = runTest {
        val countingType = CountingVarCharColumnType()
        val table = object : Table("pass2_items") {
            val payload = registerColumn<String>("payload", countingType)
        }
        val driver = StubDriver(dialect = SQLiteDialect(), supportsSelectForUpdate = false)
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpSqlLogger })
        try {
            suspendTransaction(db) {
                assertFailsWith<IllegalArgumentException> {
                    table.update(limit = -1) { it[table.payload] = "x" }
                }
                assertFailsWith<IllegalArgumentException> {
                    table.deleteWhere(limit = -2) { table.payload eq "x" }
                }

                countingType.calls = 0
                val inserted = table.insert { it[table.payload] = "hello" }
                assertEquals(1, countingType.calls)
                assertEquals("enc-1:hello", driver.lastBoundValue)
                assertEquals("enc-1:hello", inserted[table.payload])

                assertTrue(table.selectAll().forUpdate(ForUpdateOption.NoForUpdateOption).toList().isEmpty())
                assertFailsWith<UnsupportedByDialectException> {
                    table.selectAll().forUpdate(ForUpdateOption.ForUpdate).toList()
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testSchemaUtilsMatchesTableNameQuoting() {
        val plain = Table("users")
        val quotedMixed = Table("\"MixedCase\"")
        val bracketed = Table("[BracketName]")
        val embeddedQuote = Table("\"my\"\"tbl\"")
        val singleQuote = Table("\"")

        assertTrue(SchemaUtils.matchesTableName(plain, "USERS", preserveCasing = false))
        assertFalse(SchemaUtils.matchesTableName(plain, "USERS", preserveCasing = true))
        assertTrue(SchemaUtils.matchesTableName(quotedMixed, "MixedCase", preserveCasing = false))
        assertFalse(SchemaUtils.matchesTableName(quotedMixed, "mixedcase", preserveCasing = false))
        assertTrue(SchemaUtils.matchesTableName(bracketed, "BracketName", preserveCasing = false))
        assertFalse(SchemaUtils.matchesTableName(bracketed, "bracketname", preserveCasing = false))
        assertTrue(SchemaUtils.matchesTableName(embeddedQuote, "my\"tbl", preserveCasing = false))
        assertTrue(SchemaUtils.matchesTableName(singleQuote, "\"", preserveCasing = false))
    }
}
