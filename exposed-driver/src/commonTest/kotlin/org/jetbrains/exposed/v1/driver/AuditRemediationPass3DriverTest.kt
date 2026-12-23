package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.SqlLogger
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.transactions.currentTransactionOrNull
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.driver.spi.*
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(InternalApi::class)
class AuditRemediationPass3DriverTest {

    private object NoOpLogger : SqlLogger {
        override fun log(context: StatementContext, transaction: Transaction) = Unit
    }

    private class TrackedResult(
        private val rows: List<RowApi>,
        private val onClose: () -> Unit = {},
        private val throwAfterEmit: Throwable? = null,
        private val throwOnClose: Throwable? = null
    ) : SqlResult {
        var closed = false

        override fun <T> mapRows(block: (row: RowApi) -> T?): Flow<T?> = flow {
            for (r in rows) {
                emit(block(r))
            }
            throwAfterEmit?.let { throw it }
        }

        override fun close() {
            closed = true
            onClose()
            throwOnClose?.let { throw it }
        }
    }

    private class FlexibleDriver(
        override val dialect: DatabaseDialect = PostgreSQLDialect(),
        override val fullVersion: String = "16.0",
        override val dialectMode: String? = null
    ) : SqlDriver {
        override val url: String = "mock://p3"
        override val vendor: String = when (dialect) {
            is MariaDBDialect -> "mariadb"
            is MysqlDialect -> "mysql"
            is OracleDialect -> "oracle"
            else -> "postgresql"
        }
        override val version: Version = Version.from(fullVersion)
        override val identifierManager: IdentifierManagerApi = when (dialect) {
            is MysqlDialect -> DefaultIdentifierManager.mysql()
            else -> DefaultIdentifierManager.postgres()
        }

        var openCount = 0
        var activeConnections = 0
        var commitCount = 0
        var rollbackCount = 0
        var discardCount = 0
        var rawStmtCloseCount = 0
        var rawResultCloseCount = 0
        var lastQueryTimeout: Int? = null
        val preparedSql = mutableListOf<String>()
        val executedSql = mutableListOf<String>()
        val tableColumnsLookups = mutableListOf<Pair<String, String?>>()

        var tablesBySchema: Map<String?, List<String>> = emptyMap()
        var columnsByTable: Map<String, List<ColumnMetadata>> = emptyMap()
        var failListTablesWith: Throwable? = null
        var failTableColumnsWith: Throwable? = null
        var failReleaseOnCall: Int? = null
        var failStmtCloseWith: Throwable? = null
        var failResultCloseWith: Throwable? = null
        var executeDelayMs: Long = 0L
        var batchCounts: IntArray = intArrayOf()
        var generatedKeyRows: List<RowApi> = emptyList()
        var queryResultFactory: () -> SqlResult = { ListSqlResult.EMPTY }

        private var releaseCalls = 0

        override suspend fun openConnection(): SqlConnection {
            openCount++
            activeConnections++
            return object : SqlConnection {
                override var isClosed: Boolean = false
                override var isInTransaction: Boolean = false

                override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
                    preparedSql.add(sql)
                    return object : SqlPreparedStatement {
                        override var queryTimeoutSeconds: Int? = null
                            set(value) {
                                field = value
                                lastQueryTimeout = value
                            }

                        override fun set(index: Int, value: Any, columnType: IColumnType<*>) = Unit
                        override fun setNull(index: Int, columnType: IColumnType<*>) = Unit
                        override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) = Unit
                        override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) = Unit
                        override suspend fun executeQuery(): SqlResult = queryResultFactory()
                        override suspend fun executeUpdate(): Int = 1
                        override suspend fun addBatch() = Unit
                        override suspend fun executeBatch(): IntArray = batchCounts
                        override suspend fun generatedKeys(): SqlResult? {
                            if (generatedKeyRows.isEmpty()) return null
                            return TrackedResult(
                                rows = generatedKeyRows,
                                onClose = { rawResultCloseCount++ },
                                throwOnClose = failResultCloseWith
                            )
                        }

                        override suspend fun close() {
                            rawStmtCloseCount++
                            failStmtCloseWith?.let { throw it }
                        }
                    }
                }

                override suspend fun execute(sql: String): Int {
                    executedSql.add(sql)
                    if (executeDelayMs > 0L) delay(executeDelayMs.milliseconds)
                    return 0
                }

                override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
                    isInTransaction = true
                }

                override suspend fun commit() {
                    commitCount++
                    isInTransaction = false
                }

                override suspend fun rollback() {
                    rollbackCount++
                    isInTransaction = false
                }

                override suspend fun setSavepoint(name: String): DriverSavepoint = DriverSavepoint(name)
                override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) = Unit
                override suspend fun releaseSavepoint(savepoint: DriverSavepoint) = Unit

                override suspend fun listTables(schema: String?): List<String> {
                    failListTablesWith?.let { throw it }
                    return tablesBySchema[schema].orEmpty()
                }

                override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> {
                    tableColumnsLookups.add(tableName to schema)
                    failTableColumnsWith?.let { throw it }
                    return columnsByTable[tableName].orEmpty()
                }

                override suspend fun close() {
                    isClosed = true
                }
            }
        }

        override suspend fun releaseConnection(connection: SqlConnection) {
            activeConnections--
            releaseCalls++
            val call = releaseCalls
            connection.close()
            if (failReleaseOnCall == call) {
                throw IllegalStateException("close boom on call $call")
            }
        }

        override suspend fun discardConnection(connection: SqlConnection) {
            activeConnections--
            discardCount++
            connection.close()
        }

        override suspend fun close() = Unit
    }

    @Test
    fun testAfterCommitFailureDoesNotRollbackOrRetryAndRunsAllHooks() = runTest {
        val driver = FlexibleDriver()
        val db = KmpDatabase.connect(
            driver,
            DatabaseConfig {
                defaultMaxAttempts = 3
                sqlLogger = NoOpLogger
            }
        )
        try {
            var attempts = 0
            val events = mutableListOf<String>()
            var rollbackHookRan = false

            val err = assertFailsWith<ExposedSQLException> {
                suspendTransaction(db) {
                    attempts++
                    connection() // activate transaction
                    registerInterceptor(object : StatementInterceptor {
                        override fun afterCommit(transaction: Transaction) {
                            events.add("interceptor-1")
                            throw ExposedSQLException(SqlException("hook-sql-boom"), emptyList(), transaction)
                        }
                    })
                    registerInterceptor(object : StatementInterceptor {
                        override fun afterCommit(transaction: Transaction) {
                            events.add("interceptor-2")
                        }
                    })
                    registerAfterCommitHook {
                        events.add("hook-1")
                        throw IllegalStateException("hook-1-boom")
                    }
                    registerAfterCommitHook {
                        events.add("hook-2")
                    }
                    registerAfterRollbackHook {
                        rollbackHookRan = true
                    }
                }
            }

            assertEquals(1, attempts)
            assertEquals(1, driver.commitCount)
            assertEquals(0, driver.rollbackCount)
            assertFalse(rollbackHookRan)
            assertEquals(listOf("interceptor-1", "interceptor-2", "hook-1", "hook-2"), events)
            assertEquals("hook-sql-boom", err.message)
            assertEquals(1, err.suppressedExceptions.size)
            assertEquals("hook-1-boom", err.suppressedExceptions.single().message)
        } finally {
            db.close()
        }
    }

    @Test
    fun testRetryReleasesConnectionBeforeDelayAndDoesNotSwallowLaterCloseError() = runTest {
        val driver = FlexibleDriver()
        // Attempt 1 discards (or releases after rollback -> releaseCalls = 1); attempt 2 succeeds -> releaseCalls = 2
        driver.failReleaseOnCall = 2
        val db = KmpDatabase.connect(
            driver,
            DatabaseConfig {
                defaultMaxAttempts = 3
                defaultMinRetryDelay = 50L
                defaultMaxRetryDelay = 50L
                sqlLogger = NoOpLogger
            }
        )
        try {
            var attempts = 0
            val duringBackoff = async {
                delay(15.milliseconds)
                driver.activeConnections
            }
            val err = assertFailsWith<IllegalStateException> {
                suspendTransaction(db) {
                    attempts++
                    connection()
                    if (attempts == 1) {
                        throw ExposedSQLException(SqlException("transient"), emptyList(), this)
                    }
                }
            }
            assertEquals(2, attempts)
            assertEquals(0, duringBackoff.await())
            assertEquals("close boom on call 2", err.message)
        } finally {
            db.close()
        }
    }

    @Test
    fun testInterleavedDatabasesReuseOuterTransactionWithoutDeadlock() = runTest {
        for (useNested in listOf(false, true)) {
            val driverA = FlexibleDriver()
            val driverB = FlexibleDriver()
            val poolA = PooledSqlDriver(driverA, maxConnections = 1, acquireTimeoutMs = 200L)
            val poolB = PooledSqlDriver(driverB, maxConnections = 1, acquireTimeoutMs = 200L)
            val dbA = KmpDatabase.connect(poolA, DatabaseConfig {
                useNestedTransactions = useNested
                sqlLogger = NoOpLogger
            })
            val dbB = KmpDatabase.connect(poolB, DatabaseConfig {
                useNestedTransactions = useNested
                sqlLogger = NoOpLogger
            })
            try {
                suspendTransaction(dbA) {
                    val txAOuter = this
                    connection()
                    suspendTransaction(dbB) {
                        connection()
                        suspendTransaction(dbA) {
                            connection()
                            if (useNested) {
                                assertSame(txAOuter, outerTransaction)
                            } else {
                                assertSame(txAOuter, this)
                            }
                        }
                    }
                }
                assertEquals(1, driverA.openCount)
                assertEquals(1, driverB.openCount)
            } finally {
                dbB.close()
                dbA.close()
            }
        }
    }

    @Test
    fun testNestedSavepointInheritsAndValidatesIsolationAndReadOnly() = runTest {
        val driver = FlexibleDriver()
        val db = KmpDatabase.connect(
            driver,
            DatabaseConfig {
                useNestedTransactions = true
                sqlLogger = NoOpLogger
            }
        )
        try {
            suspendTransaction(db, transactionIsolation = IsolationLevel.SERIALIZABLE, readOnly = true) {
                suspendTransaction(db) {
                    assertEquals(IsolationLevel.SERIALIZABLE, isolationLevel)
                    assertTrue(readOnly)
                }
                suspendTransaction(db, transactionIsolation = IsolationLevel.SERIALIZABLE, readOnly = true) {
                    assertEquals(IsolationLevel.SERIALIZABLE, isolationLevel)
                    assertTrue(readOnly)
                }
                assertFailsWith<IllegalArgumentException> {
                    suspendTransaction(db, readOnly = false) {}
                }
                assertFailsWith<IllegalArgumentException> {
                    suspendTransaction(db, transactionIsolation = IsolationLevel.READ_COMMITTED) {}
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testExecFiresAfterExecutionAndAppliesQueryTimeoutAndCteInference() = runTest {
        assertEquals(StatementType.SELECT, inferStatementType("WITH cte AS (SELECT 1) SELECT * FROM cte"))
        assertEquals(StatementType.INSERT, inferStatementType("WITH cte AS (SELECT 1) INSERT INTO t SELECT * FROM cte"))
        assertEquals(
            StatementType.DELETE,
            inferStatementType("/* lead */ WITH RECURSIVE cte(n) AS (SELECT ') INSERT ') DELETE FROM t")
        )
        assertEquals(StatementType.UPDATE, inferStatementType("WITH cte AS (SELECT 1) UPDATE t SET x = 1"))
        assertEquals(StatementType.MERGE, inferStatementType("WITH cte AS (SELECT 1) MERGE INTO t USING cte ON 1=1"))

        val driver = FlexibleDriver()
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            val events = mutableListOf<Pair<String, StatementType>>()
            suspendTransaction(db) {
                registerInterceptor(object : StatementInterceptor {
                    override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                        events.add("before" to context.statement.type)
                    }

                    override fun afterExecution(
                        transaction: Transaction,
                        contexts: List<StatementContext>,
                        executedStatement: PreparedStatementApi
                    ) {
                        events.add("after" to contexts.single().statement.type)
                    }
                })
                exec("WITH c AS (SELECT 1) DELETE FROM items")
                queryTimeout = 7
                exec("UPDATE items SET x = 1")
            }
            assertEquals(
                listOf(
                    "before" to StatementType.DELETE,
                    "after" to StatementType.DELETE,
                    "before" to StatementType.UPDATE,
                    "after" to StatementType.UPDATE
                ),
                events
            )
            assertEquals(7, driver.lastQueryTimeout)
        } finally {
            db.close()
        }
    }

    @Test
    fun testInterceptorsReceiveThreadLocalTransaction() = runTest {
        val driver = FlexibleDriver()
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpLogger })
        val manager = KmpTransactionManager.managerFor(db)
        try {
            assertNull(currentTransactionOrNull())
            val seen = mutableListOf<String>()
            val tx = KmpTransaction(db, manager, IsolationLevel.READ_COMMITTED, readOnly = false)
            tx.registerInterceptor(object : StatementInterceptor {
                override fun beforeExecution(transaction: Transaction, context: StatementContext) {
                    assertSame(tx, currentTransaction())
                    seen.add("beforeExec")
                }

                override fun afterStatementPrepared(transaction: Transaction, preparedStatement: PreparedStatementApi) {
                    assertSame(tx, currentTransaction())
                    seen.add("prepared")
                }

                override fun afterExecution(
                    transaction: Transaction,
                    contexts: List<StatementContext>,
                    executedStatement: PreparedStatementApi
                ) {
                    assertSame(tx, currentTransaction())
                    seen.add("afterExec")
                }

                override fun beforeCommit(transaction: Transaction) {
                    assertSame(tx, currentTransaction())
                    seen.add("beforeCommit")
                }

                override fun afterCommit(transaction: Transaction) {
                    assertSame(tx, currentTransaction())
                    seen.add("afterCommit")
                }
            })
            tx.exec("SELECT 1") { it }
            tx.commit()
            tx.close()
            assertEquals(listOf("beforeExec", "prepared", "afterExec", "beforeCommit", "afterCommit"), seen)

            val rbSeen = mutableListOf<String>()
            val tx2 = KmpTransaction(db, manager, IsolationLevel.READ_COMMITTED, readOnly = false)
            tx2.registerInterceptor(object : StatementInterceptor {
                override fun beforeRollback(transaction: Transaction) {
                    assertSame(tx2, currentTransaction())
                    rbSeen.add("beforeRollback")
                }

                override fun afterRollback(transaction: Transaction) {
                    assertSame(tx2, currentTransaction())
                    rbSeen.add("afterRollback")
                }
            })
            tx2.connection()
            tx2.rollback()
            tx2.close()
            assertEquals(listOf("beforeRollback", "afterRollback"), rbSeen)
        } finally {
            db.close()
        }
    }

    @Test
    fun testPooledSqlDriverClosesLeakedResultsAndStatementsAndDiscardsOnCleanupFailure() = runTest {
        val delegate = FlexibleDriver()
        val results = mutableListOf<TrackedResult>()
        delegate.queryResultFactory = {
            TrackedResult(
                rows = listOf(ListSqlRow(listOf("v"), listOf(1))),
                onClose = { delegate.rawResultCloseCount++ },
                throwOnClose = delegate.failResultCloseWith
            ).also { results.add(it) }
        }
        delegate.generatedKeyRows = listOf(ListSqlRow(listOf("id"), listOf(99L)))
        val pool = PooledSqlDriver(delegate, maxConnections = 1)
        try {
            val conn = pool.openConnection()
            val stmt = conn.prepareStatement("INSERT INTO t VALUES (1)", returnKeys = true)
            val res = stmt.executeQuery()
            val keys = stmt.generatedKeys()!!

            pool.releaseConnection(conn)
            assertEquals(1, delegate.rawStmtCloseCount)
            assertEquals(2, delegate.rawResultCloseCount)
            assertEquals(0, delegate.discardCount)
            assertTrue(results.single().closed)

            assertFailsWith<IllegalStateException> { res.mapRows { it }.toList() }
            assertFailsWith<IllegalStateException> { keys.mapRows { it }.toList() }

            // Cleanup failure on stmt.close() discards the raw connection instead of recycling it
            val conn2 = pool.openConnection()
            assertEquals(1, delegate.openCount)
            conn2.prepareStatement("SELECT 2")
            delegate.failStmtCloseWith = SqlException("stmt close failed")
            pool.releaseConnection(conn2)
            assertEquals(1, delegate.discardCount)

            delegate.failStmtCloseWith = null
            val conn3 = pool.openConnection()
            assertEquals(2, delegate.openCount)
            pool.releaseConnection(conn3)
        } finally {
            pool.close()
        }
    }

    @Test
    fun testSchemaUtilsDdlOrderingQuotingMatchedTableCommentAndWrapping() = runTest {
        val parent = object : IntIdTable("p3_parent") {
            val code = varchar("code", 16)
        }
        val child = object : IntIdTable("p3_child") {
            val existing = varchar("existing", 16)
            val quotedCol = varchar("\"ExactCol\"", 16)
            val literalQuoted = varchar("\"\"\"lit\"\"\"", 16)
            val newIndexed = varchar("new_indexed", 32).index().comment("indexed col")
            val constraintCol = integer("constraint_col").index()
            val parentId = optReference("parent_id", parent)
        }
        val driver = FlexibleDriver(dialect = PostgreSQLDialect())
        driver.tablesBySchema = mapOf(null to listOf("p3_parent", "P3_CHILD"))
        driver.columnsByTable = mapOf(
            "P3_CHILD" to listOf(
                ColumnMetadata("id", 4, "INT", false, null, null, true, null, null),
                ColumnMetadata("EXISTING", 12, "VARCHAR", false, 16, null, false, null, null),
                ColumnMetadata("exactcol", 12, "VARCHAR", false, 16, null, false, null, null),
                ColumnMetadata("\"lit\"", 12, "VARCHAR", false, 16, null, false, null, null)
            )
        )
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(db) {
                val stmts = SchemaUtils.addMissingColumnsStatements(child)
                // Matched exact catalog table name was passed to tableColumns (P3-M43)
                assertEquals(listOf<Pair<String, String?>>("P3_CHILD" to null), driver.tableColumnsLookups)
                // Explicitly quoted "ExactCol" does not match lowercase "exactcol" (P3-M43)
                assertTrue(stmts.any { it.contains("ExactCol") })
                // Double-quoted literal ""lit"" unquotes once to "lit" and matches existing column (P3-M43)
                assertFalse(stmts.any { it.contains("lit") })
                // ADD new_indexed and ADD constraint_col precede their CREATE INDEX statements (P3-H18)
                val addIdx = stmts.indexOfFirst { it.contains("ADD") && it.contains("new_indexed") }
                val createIdx = stmts.indexOfFirst { it.uppercase().startsWith("CREATE INDEX") && it.contains("new_indexed") }
                assertTrue(addIdx in 0 until createIdx, "Expected ADD column before CREATE INDEX: $stmts")
                val addConstraintColIdx = stmts.indexOfFirst { it.contains("ADD") && it.contains("constraint_col") }
                val createConstraintColIdx = stmts.indexOfFirst {
                    it.uppercase().startsWith("CREATE INDEX") && it.contains("constraint_col")
                }
                assertTrue(
                    addConstraintColIdx in 0 until createConstraintColIdx,
                    "Expected ADD constraint_col before CREATE INDEX: $stmts"
                )
                // ADD CONSTRAINT FK and COMMENT ON are deferred after CREATE INDEX (P3-H18)
                val fkIdx = stmts.indexOfFirst { it.uppercase().contains("ADD CONSTRAINT ") }
                val commentIdx = stmts.indexOfFirst { it.uppercase().startsWith("COMMENT ON") }
                assertTrue(fkIdx > createConstraintColIdx, "Expected ADD CONSTRAINT after CREATE INDEX: $stmts")
                assertTrue(commentIdx > createConstraintColIdx, "Expected COMMENT ON after CREATE INDEX: $stmts")

                // Unescaped internal quotes are NOT treated as a single quoted identifier (P3-M43)
                val unescapedInternal = Table("\"a\"x\"b\"")
                assertTrue(SchemaUtils.matchesTableName(unescapedInternal, "\"A\"X\"B\"", preserveCasing = false))
                assertFalse(SchemaUtils.matchesTableName(unescapedInternal, "a\"x\"b", preserveCasing = false))

                // listTables and tableColumns wrap SqlException in ExposedSQLException (P3-M50)
                driver.failListTablesWith = SqlException("list boom")
                assertFailsWith<ExposedSQLException> { SchemaUtils.listTables() }
                assertFailsWith<ExposedSQLException> { SchemaUtils.exists(child) }
                driver.failListTablesWith = null
                driver.failTableColumnsWith = SqlException("cols boom")
                assertFailsWith<ExposedSQLException> { SchemaUtils.addMissingColumnsStatements(child) }
            }
        } finally {
            db.close()
        }

        // Inline-comment dialect (MySQL) must NOT emit duplicate MODIFY COLUMN for commented column (P3-M70)
        val mysqlDriver = FlexibleDriver(dialect = MysqlDialect(), fullVersion = "8.0.0")
        mysqlDriver.tablesBySchema = mapOf(null to listOf("p3_mysql_t"))
        mysqlDriver.columnsByTable = mapOf(
            "p3_mysql_t" to listOf(ColumnMetadata("id", 4, "INT", false, null, null, true, null, null))
        )
        val mysqlTable = object : IntIdTable("p3_mysql_t") {
            val note = varchar("note", 64).comment("inline note")
        }
        val mysqlDb = KmpDatabase.connect(mysqlDriver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(mysqlDb) {
                val stmts = SchemaUtils.addMissingColumnsStatements(mysqlTable)
                assertEquals(1, stmts.size, "Expected single inline-comment ADD statement, got: $stmts")
                assertFalse(stmts.any { it.uppercase().contains("MODIFY COLUMN") })
            }
        } finally {
            mysqlDb.close()
        }
    }

    @Test
    fun testQueryCountHavingOracleAndDuplicateColumns() = runTest {
        val left = object : IntIdTable("p3_left") {
            val name = varchar("name", 32)
        }
        val right = object : IntIdTable("p3_right") {
            val leftId = reference("left_id", left)
            val name = varchar("name", 32)
        }

        val pgDriver = FlexibleDriver(dialect = PostgreSQLDialect())
        pgDriver.queryResultFactory = { ListSqlResult(listOf(ListSqlRow(listOf("c"), listOf(1L)))) }
        val pgDb = KmpDatabase.connect(pgDriver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(pgDb) {
                left.select(left.id.count()).having { left.id.count() greater 1L }.count()
                val havingSql = pgDriver.preparedSql.last()
                assertTrue(havingSql.contains("FROM (SELECT"), "Expected subquery for HAVING without GROUP BY: $havingSql")
                assertTrue(havingSql.contains("HAVING"), havingSql)

                (left innerJoin right).selectAll().limit(5).count()
                val joinSql = pgDriver.preparedSql.last()
                assertTrue(joinSql.contains("_exposed_count_col_"), "Expected unique aliases for duplicate cols: $joinSql")
            }
        } finally {
            pgDb.close()
        }

        val oracleDriver = FlexibleDriver(dialect = OracleDialect(), fullVersion = "19.0.0")
        oracleDriver.queryResultFactory = { ListSqlResult(listOf(ListSqlRow(listOf("c"), listOf(1L)))) }
        val oracleDb = KmpDatabase.connect(oracleDriver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(oracleDb) {
                left.select(left.name).withDistinct().count()
                val oracleSql = oracleDriver.preparedSql.last()
                assertTrue(oracleSql.endsWith(") _exposed_count_subquery"), oracleSql)
                assertFalse(oracleSql.contains("AS _exposed_count_subquery"), oracleSql)
            }
        } finally {
            oracleDb.close()
        }
    }

    @Test
    fun testStreamingWrappingCloseSuppressionCompositeReturningAndMariaDbVersion() = runTest {
        val items = object : IntIdTable("p3_stream_items") {
            val name = varchar("name", 32)
        }
        val comp = object : CompositeIdTable("p3_comp") {
            val a = integer("a").entityId()
            val b = varchar("b", 16).entityId()
        }

        val driver = FlexibleDriver(dialect = PostgreSQLDialect())
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(db) {
                // Empty returning list rejected (P3-M48)
                assertFailsWith<IllegalArgumentException> { items.insertReturning(emptyList()) { it[name] = "x" } }
                assertFailsWith<IllegalArgumentException> { items.updateReturning(emptyList()) { it[name] = "x" } }
                assertFailsWith<IllegalArgumentException> { items.deleteReturning(emptyList()) }

                // CompositeIdTable.id unrolls into component columns (P3-M48)
                driver.queryResultFactory = { ListSqlResult.EMPTY }
                comp.insertReturning(listOf(comp.id)) {
                    it[a] = 1
                    it[b] = "k"
                }.toList()
                val compSql = driver.preparedSql.last()
                assertTrue(compSql.contains("RETURNING") && compSql.contains("p3_comp.\"a\"") && compSql.contains("p3_comp.b"), compSql)

                // Cursor fetch SqlException wrapped & result.close() error attached as suppressed (P3-M48)
                val cursorErr = SqlException("cursor boom")
                driver.queryResultFactory = {
                    TrackedResult(
                        rows = listOf(ListSqlRow(listOf("id", "name"), listOf(1, "a"))),
                        throwAfterEmit = cursorErr,
                        throwOnClose = IllegalStateException("close boom")
                    )
                }
                val wrapped = assertFailsWith<ExposedSQLException> { items.selectAll().toList() }
                assertSame(cursorErr, wrapped.cause)
                assertEquals("close boom", cursorErr.suppressedExceptions.single().message)

                // Collector emit SqlException escapes unwrapped (P3-M48)
                val userSqlErr = SqlException("user collector boom")
                driver.queryResultFactory = {
                    TrackedResult(
                        rows = listOf(ListSqlRow(listOf("id", "name"), listOf(1, "a"))),
                        throwOnClose = IllegalStateException("close boom 2")
                    )
                }
                val escaped = assertFailsWith<SqlException> {
                    items.selectAll().collect { throw userSqlErr }
                }
                assertSame(userSqlErr, escaped)
                assertEquals("close boom 2", userSqlErr.suppressedExceptions.single().message)
            }
        } finally {
            db.close()
        }

        // MariaDB < 10.5.0 does not emit RETURNING; >= 10.5.0 does (P3-M49)
        val oldMaria = FlexibleDriver(dialect = MariaDBDialect(), fullVersion = "10.4.9")
        val oldDb = KmpDatabase.connect(oldMaria, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(oldDb) {
                items.insert { it[name] = "x" }
                assertFalse(oldMaria.preparedSql.last().contains("RETURNING"))
            }
        } finally {
            oldDb.close()
        }

        val newMaria = FlexibleDriver(dialect = MariaDBDialect(), fullVersion = "10.5.0")
        val newDb = KmpDatabase.connect(newMaria, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(newDb) {
                items.insert { it[name] = "x" }
                assertTrue(newMaria.preparedSql.last().contains("RETURNING"))
            }
        } finally {
            newDb.close()
        }
    }

    @Test
    fun testBatchInsertNonReturningSkipsZeroAndExecuteFailed() = runTest {
        val items = object : IntIdTable("p3_batch_mysql") {
            val name = varchar("name", 32)
        }
        val driver = FlexibleDriver(dialect = MysqlDialect(), fullVersion = "8.0.0")
        driver.batchCounts = intArrayOf(0, -3, 1, -2)
        driver.generatedKeyRows = listOf(
            ListSqlRow(listOf("id"), listOf(10)),
            ListSqlRow(listOf("id"), listOf(20))
        )
        val db = KmpDatabase.connect(driver, DatabaseConfig { sqlLogger = NoOpLogger })
        try {
            suspendTransaction(db) {
                val rows = items.batchInsert(listOf("skip0", "fail1", "ok2", "ok3")) {
                    this[items.name] = it
                }
                assertEquals(listOf("ok2", "ok3"), rows.map { it[items.name] })
                assertEquals(listOf(10, 20), rows.map { it[items.id].value })
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testListSqlRowNanPiiRedactionLocalTimeAndArrayElements() {
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(Double.NaN, Boolean::class) }
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(Float.NaN, Boolean::class) }
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(Double.POSITIVE_INFINITY, Boolean::class) }

        val secret = "pii-secret-42-xyz"
        val targets = listOf(
            Byte::class,
            Short::class,
            Int::class,
            Long::class,
            Float::class,
            Double::class,
            BigInteger::class,
            BigDecimal::class,
            Uuid::class,
            LocalDate::class,
            LocalTime::class,
            LocalDateTime::class,
            Instant::class,
            OffsetDateTime::class,
            FloatArray::class,
            IntArray::class
        )
        for (target in targets) {
            val ex = assertFailsWith<IllegalArgumentException>("Expected IAE for $target") {
                ListSqlRow.convertValue(secret, target)
            }
            assertFalse(ex.message.orEmpty().contains(secret), "Leaked secret for $target: ${ex.message}")
            assertNull(ex.cause, "Unexpected cause carrying raw message for $target")
        }

        assertEquals(LocalTime(12, 34, 56), ListSqlRow.convertValue("12:34:56 +02:00", LocalTime::class))
        assertEquals(LocalTime(12, 34, 56), ListSqlRow.convertValue("12:34:56 -05:00", LocalTime::class))
        assertEquals(LocalTime(12, 34, 56, 123_000_000), ListSqlRow.convertValue("12:34:56.123 Z", LocalTime::class))
        assertEquals(LocalTime(12, 34, 56), ListSqlRow.convertValue("2026-06-15 12:34:56 +02:00", LocalTime::class))

        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(arrayOf<Any?>(1, null), FloatArray::class) }
        assertFailsWith<IllegalArgumentException> { ListSqlRow.convertValue(arrayOf<Any?>(1, "bad"), IntArray::class) }
        assertContentEquals(floatArrayOf(1.5f, 2.0f), ListSqlRow.convertValue(arrayOf<Any?>(1.5, BigDecimal("2.0")), FloatArray::class))
        assertContentEquals(intArrayOf(1, 2), ListSqlRow.convertValue(arrayOf<Any?>(1L, BigInteger.valueOf(2)), IntArray::class))
    }
}
