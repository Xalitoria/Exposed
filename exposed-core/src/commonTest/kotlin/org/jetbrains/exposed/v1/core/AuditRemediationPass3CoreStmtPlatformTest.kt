package org.jetbrains.exposed.v1.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Delay
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap
import org.jetbrains.exposed.v1.core.internal.platform.SnapshotMutableMap
import org.jetbrains.exposed.v1.core.internal.platform.TransactionContinuationInterceptor
import org.jetbrains.exposed.v1.core.internal.platform.nonJvmTransactionCoroutineContext
import org.jetbrains.exposed.v1.core.internal.platform.secureRandomBytes
import org.jetbrains.exposed.v1.core.internal.platform.transactionCoroutineContext
import org.jetbrains.exposed.v1.core.statements.BatchDataInconsistentException
import org.jetbrains.exposed.v1.core.statements.BatchInsertStatement
import org.jetbrains.exposed.v1.core.statements.BatchUpdateStatement
import org.jetbrains.exposed.v1.core.statements.DeleteStatement
import org.jetbrains.exposed.v1.core.statements.InsertSelectStatement
import org.jetbrains.exposed.v1.core.statements.InsertStatement
import org.jetbrains.exposed.v1.core.statements.MergeTableStatement
import org.jetbrains.exposed.v1.core.statements.ReturningStatement
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.api.ExposedMetadataUtils
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.core.statements.api.RowApi
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.core.transactions.DatabasesManagerImpl
import org.jetbrains.exposed.v1.core.transactions.TransactionManagerApi
import org.jetbrains.exposed.v1.core.transactions.TransactionManagersContainerImpl
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolder
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.core.transactions.currentTransactionOrNull
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.transactions.withTransactionContext
import org.jetbrains.exposed.v1.core.utils.CachableMapWithDefault
import org.jetbrains.exposed.v1.core.utils.CachableMapWithSuspendableDefault
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.reflect.KClass
import kotlin.test.*

@OptIn(InternalApi::class, InternalCoroutinesApi::class, ExperimentalKeywordApi::class)
class AuditRemediationPass3CoreStmtPlatformTest {

    private object UsersTable : IntIdTable("p3_users") {
        val name = varchar("name", 64)
    }

    private object OrdersTable : IntIdTable("p3_orders") {
        val userId = reference("user_id", UsersTable)
        val optUserId = reference("opt_user_id", UsersTable).nullable()
        val note = varchar("note", 64)
        val tag = varchar("tag", 64).nullable()
        val extra = varchar("extra", 64).nullable()
        val other = varchar("other", 64).nullable()
    }

    private class TestIdentifierManager(
        override val quoteString: String = "\"",
        override val maxColumnNameLength: Int = 63,
        private val dbKeywordsProvider: () -> List<String> = { emptyList() }
    ) : IdentifierManagerApi() {
        override val isUpperCaseIdentifiers: Boolean = false
        override val isUpperCaseQuotedIdentifiers: Boolean = false
        override val isLowerCaseIdentifiers: Boolean = true
        override val isLowerCaseQuotedIdentifiers: Boolean = false
        override val supportsMixedIdentifiers: Boolean = false
        override val supportsMixedQuotedIdentifiers: Boolean = true
        override fun dbKeywords(): List<String> = dbKeywordsProvider()
        override val extraNameCharacters: String = ""
        override val oracleVersion: OracleVersion = OracleVersion.NonOracle
    }

    private class TestDatabase(
        override val dialect: DatabaseDialect,
        config: DatabaseConfig = DatabaseConfig(),
        override val identifierManager: IdentifierManagerApi = TestIdentifierManager(),
        label: String = dialect.name.lowercase()
    ) : DatabaseApi(label, config) {
        override val url: String = "mock://$label"
        override val vendor: String = dialect.name.lowercase()
        override val dialectMode: String? = null
        override val version: Version = Version.from("16.0.0")
        override val fullVersion: String = "16.0.0"
        override val supportsAlterTableWithAddColumn: Boolean = true
        override val supportsAlterTableWithDropColumn: Boolean = true
        override val supportsMultipleResultSets: Boolean = false
        override val supportsSelectForUpdate: Boolean = true
    }

    private class TestTransactionManager : TransactionManagerApi {
        override var defaultReadOnly: Boolean = false
        override var defaultMaxAttempts: Int = 1
        override var defaultMinRetryDelay: Long = 0
        override var defaultMaxRetryDelay: Long = 0
    }

    private class TestTransaction(
        override val db: DatabaseApi,
        override val transactionManager: TransactionManagerApi = TestTransactionManager()
    ) : Transaction() {
        override val readOnly: Boolean = false
        override val outerTransaction: Transaction? = null
    }

    private class TestQuery(
        override val set: FieldSet,
        condition: Op<Boolean>? = null
    ) : AbstractQuery<TestQuery>(set.source.targetTables()) {
        init {
            where = condition
        }
    }

    private class DummyStatement(
        private val sqlText: String,
        private val statementArgs: Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = emptyList()
    ) : Statement<ResultApi>(StatementType.SELECT, emptyList()) {
        override fun prepareSQL(transaction: Transaction, prepared: Boolean): String = sqlText
        override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = statementArgs
    }

    private class StubRow(private val rowValues: Map<String, Any?>) : RowApi {
        override fun getObject(index: Int): Any? = null
        override fun getObject(name: String): Any? = rowValues[name]
        override fun <T : Any> getObject(index: Int, type: KClass<T>): T? = null
        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> getObject(name: String, type: KClass<T>): T? = rowValues[name] as T?
        override fun getString(index: Int): String? = null
    }

    private class RecordingTransactionsHolder : TransactionsHolder {
        private val stack = ArrayDeque<Transaction>()
        override val size: Int get() = stack.size
        override fun storeTransaction(transaction: Transaction) = stack.addLast(transaction)
        override fun removeTransaction(): Transaction = stack.removeLast()
        override fun getTransactionOrNull(): Transaction? = stack.lastOrNull()
        override fun getTransactionOrNull(db: DatabaseApi): Transaction? = stack.findLast { it.db == db }
        @Suppress("UNCHECKED_CAST")
        override fun <T : Transaction> getTransactionIsInstance(klass: KClass<T>): T? =
            stack.findLast { klass.isInstance(it) } as T?
        override fun isEmpty(): Boolean = stack.isEmpty()
        override fun getTransactionsAsIds(): List<String> = stack.map { it.transactionId }
    }

    private fun <T> withMockTransaction(
        dialect: DatabaseDialect,
        config: DatabaseConfig = DatabaseConfig(),
        idManager: IdentifierManagerApi = TestIdentifierManager(),
        block: (Transaction) -> T
    ): T {
        val tx = TestTransaction(TestDatabase(dialect, config, idManager))
        return withThreadLocalTransaction(tx) { block(tx) }
    }

    // P3-H7: BatchUpdateStatement validates last batch row and rejects empty batch in prepareSQL
    @Test
    fun testBatchUpdateValidatesLastRowAndEmptyData() {
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val empty = BatchUpdateStatement(OrdersTable)
            assertFailsWith<IllegalArgumentException> { empty.prepareSQL(tx, prepared = true) }
            assertEquals(emptyList(), empty.arguments().toList())

            val missingCol = BatchUpdateStatement(OrdersTable).apply {
                addBatch(EntityID(1, OrdersTable))
                this[OrdersTable.note] = "a"
                this[OrdersTable.tag] = "t1"
                addBatch(EntityID(2, OrdersTable))
                this[OrdersTable.note] = "b"
            }
            assertFailsWith<BatchDataInconsistentException> { missingCol.prepareSQL(tx, prepared = true) }
            assertFailsWith<BatchDataInconsistentException> { missingCol.arguments() }

            val extraCol = BatchUpdateStatement(OrdersTable).apply {
                addBatch(EntityID(1, OrdersTable))
                this[OrdersTable.note] = "a"
                addBatch(EntityID(2, OrdersTable))
                this[OrdersTable.note] = "b"
                this[OrdersTable.tag] = "unexpected"
            }
            assertFailsWith<BatchDataInconsistentException> { extraCol.prepareSQL(tx, prepared = true) }
            assertFailsWith<BatchDataInconsistentException> { extraCol.arguments() }

            val valid = BatchUpdateStatement(OrdersTable).apply {
                addBatch(EntityID(1, OrdersTable))
                this[OrdersTable.note] = "a"
                addBatch(EntityID(2, OrdersTable))
                this[OrdersTable.note] = "b"
            }
            assertTrue(valid.prepareSQL(tx, prepared = true).contains("WHERE"))
            assertEquals(2, valid.arguments().toList().size)
        }
    }

    // P3-H8: ReturningStatement preserves bind parameters in returningExpressions
    @Test
    fun testReturningStatementIncludesReturningArgs() {
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val insert = InsertStatement<Int>(UsersTable).apply {
                this[UsersTable.name] = "alice"
            }
            val returning = ReturningStatement(
                UsersTable,
                listOf(UsersTable.id, UsersTable.name eq "alice"),
                insert
            )
            val sql = returning.prepareSQL(tx, prepared = true)
            val args = returning.arguments().map { row -> row.map { it.second } }
            assertEquals(listOf(listOf("alice", "alice")), args)
            assertEquals(2, sql.count { it == '?' })

            val batchInsert = BatchInsertStatement(UsersTable).apply {
                addBatch()
                this[UsersTable.name] = "u1"
                addBatch()
                this[UsersTable.name] = "u2"
            }
            val batchReturning = ReturningStatement(
                UsersTable,
                listOf(UsersTable.name eq "u1"),
                batchInsert
            )
            assertEquals(
                listOf(listOf("u1", "u1"), listOf("u2", "u1")),
                batchReturning.arguments().map { row -> row.map { it.second } }
            )

            // When main statement emits no args (UpdateStatement returns emptyList()), still emit returningArgs
            val literalUpdate = UpdateStatement(UsersTable, null).apply {
                this[UsersTable.name] = stringLiteral("fixed")
            }
            val updateReturning = ReturningStatement(
                UsersTable,
                listOf(UsersTable.name eq "fixed"),
                literalUpdate
            )
            assertEquals(
                listOf(listOf("fixed")),
                updateReturning.arguments().map { row -> row.map { it.second } }
            )

            // No returning params returns main arguments unchanged
            val plainReturning = ReturningStatement(UsersTable, listOf(UsersTable.id), insert)
            assertEquals(
                listOf(listOf("alice")),
                plainReturning.arguments().map { row -> row.map { it.second } }
            )
        }
    }

    // P3-H10: UpdateStatement / DeleteStatement join parameter ordering across dialects
    @Test
    fun testUpdateAndDeleteJoinArgumentOrdering() {
        fun buildJoin(): Join {
            val q1 = QueryAlias(TestQuery(UsersTable, UsersTable.name eq "sq_base"), "q1")
            val q2 = QueryAlias(TestQuery(UsersTable, UsersTable.name eq "sq_part"), "q2")
            val q3 = QueryAlias(TestQuery(UsersTable, UsersTable.name eq "sq_nested_l"), "q3")
            val q4 = QueryAlias(TestQuery(UsersTable, UsersTable.name eq "sq_nested_r"), "q4")
            val nested = Join(
                q3, q4, JoinType.INNER,
                onColumn = q3[UsersTable.id], otherColumn = q4[UsersTable.id],
                additionalConstraint = { q4[UsersTable.name] eq "nested_cond" }
            )
            return q1
                .join(OrdersTable, JoinType.INNER, onColumn = OrdersTable.note, otherColumn = stringParam("on_cond1")) {
                    OrdersTable.tag eq "add_cond1"
                }
                .join(q2, JoinType.INNER, onColumn = OrdersTable.id, otherColumn = q2[UsersTable.id]) {
                    q2[UsersTable.name] eq "add_cond2"
                }
                .join(nested, JoinType.INNER, onColumn = OrdersTable.id, otherColumn = q3[UsersTable.id]) {
                    OrdersTable.tag eq "add_cond3"
                }
        }

        val expectedSplitJoin = listOf(
            "sq_base", "sq_part", "sq_nested_l", "sq_nested_r", "nested_cond",
            "on_cond1", "add_cond1", "add_cond2", "add_cond3"
        )
        val expectedInterleavedJoin = listOf(
            "sq_base", "on_cond1", "add_cond1", "sq_part", "add_cond2",
            "sq_nested_l", "sq_nested_r", "nested_cond", "add_cond3"
        )

        for (dialect in listOf<DatabaseDialect>(PostgreSQLDialect(), SQLServerDialect())) {
            withMockTransaction(dialect) { tx ->
                val join = buildJoin()
                val update = UpdateStatement(join, null, OrdersTable.note eq "where_val").apply {
                    this[OrdersTable.note] = "set_val"
                }
                val updateSql = update.prepareSQL(tx, prepared = true)
                val updateArgs = update.arguments().single().map { it.second }
                assertEquals(listOf("set_val") + expectedSplitJoin + listOf("where_val"), updateArgs)
                assertEquals(updateArgs.size, updateSql.count { it == '?' })

                val delete = DeleteStatement(join, where = OrdersTable.note eq "where_val", targetTables = listOf(OrdersTable))
                val deleteSql = delete.prepareSQL(tx, prepared = true)
                val deleteArgs = delete.arguments().single().map { it.second }
                assertEquals(expectedSplitJoin + listOf("where_val"), deleteArgs)
                assertEquals(deleteArgs.size, deleteSql.count { it == '?' })
            }
        }

        withMockTransaction(MysqlDialect()) { tx ->
            val join = buildJoin()
            val update = UpdateStatement(join, null, OrdersTable.note eq "where_val").apply {
                this[OrdersTable.note] = "set_val"
            }
            val updateSql = update.prepareSQL(tx, prepared = true)
            val updateArgs = update.arguments().single().map { it.second }
            assertEquals(expectedInterleavedJoin + listOf("set_val", "where_val"), updateArgs)
            assertEquals(updateArgs.size, updateSql.count { it == '?' })

            val delete = DeleteStatement(join, where = OrdersTable.note eq "where_val", targetTables = listOf(OrdersTable))
            val deleteSql = delete.prepareSQL(tx, prepared = true)
            val deleteArgs = delete.arguments().single().map { it.second }
            assertEquals(expectedInterleavedJoin + listOf("where_val"), deleteArgs)
            assertEquals(deleteArgs.size, deleteSql.count { it == '?' })
        }

        withMockTransaction(OracleDialect()) { tx ->
            val q1 = QueryAlias(TestQuery(UsersTable, UsersTable.name eq "sq_base"), "q1")
            val q2 = QueryAlias(TestQuery(UsersTable, UsersTable.name eq "sq_part"), "q2")
            val oracleJoin = q1
                .join(OrdersTable, JoinType.INNER, onColumn = OrdersTable.note, otherColumn = stringParam("on_cond1")) {
                    OrdersTable.tag eq "add_cond1"
                }
                .join(q2, JoinType.INNER, onColumn = OrdersTable.id, otherColumn = q2[UsersTable.id]) {
                    q2[UsersTable.name] eq "add_cond2"
                }
            val sharedExpr = stringParam("expr_shared")
            val secondExpr = stringParam("expr_second")
            val oracleUpdate = UpdateStatement(oracleJoin, null, OrdersTable.note eq "where_val").apply {
                this[OrdersTable.note] = sharedExpr
                this[OrdersTable.tag] = "non_expr_val"
                this[OrdersTable.extra] = sharedExpr
                this[OrdersTable.other] = secondExpr
            }
            val sql = oracleUpdate.prepareSQL(tx, prepared = true)
            val args = oracleUpdate.arguments().single().map { it.second }
            assertEquals(
                listOf(
                    "expr_shared", "expr_second",
                    "sq_base", "on_cond1", "add_cond1", "sq_part", "add_cond2",
                    "where_val",
                    "non_expr_val"
                ),
                args
            )
            assertEquals(args.size, sql.count { it == '?' })
        }
    }

    // P3-H11: withTransactionContext and TransactionContinuationInterceptor equals/hashCode
    @Test
    fun testWithTransactionContextAndInterceptorEquality() = runTest {
        // Without active transaction, delegates directly to withContext
        assertNull(currentTransactionOrNull())
        val noTxResult = withTransactionContext(CoroutineName("plain")) {
            assertNull(currentTransactionOrNull())
            currentCoroutineContext()[CoroutineName]?.name
        }
        assertEquals("plain", noTxResult)

        val tx1 = TestTransaction(TestDatabase(PostgreSQLDialect()))
        val tx2 = TestTransaction(TestDatabase(PostgreSQLDialect()))

        var customInterceptCount = 0
        val customInterceptor = object : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
            override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> {
                customInterceptCount++
                return continuation
            }
        }
        val otherDispatcher = StandardTestDispatcher(testScheduler)

        withContext(transactionCoroutineContext(tx1, currentCoroutineContext())) {
            assertSame(tx1, currentTransactionOrNull())
            withTransactionContext(otherDispatcher + CoroutineName("switched")) {
                assertSame(tx1, currentTransactionOrNull())
                assertEquals("switched", currentCoroutineContext()[CoroutineName]?.name)
                yield()
                assertSame(tx1, currentTransactionOrNull())
            }
            withTransactionContext(customInterceptor + CoroutineName("custom")) {
                assertSame(tx1, currentTransactionOrNull())
                assertEquals("custom", currentCoroutineContext()[CoroutineName]?.name)
            }
            assertSame(tx1, currentTransactionOrNull())
        }
        assertTrue(customInterceptCount > 0)

        // TransactionContinuationInterceptor equals/hashCode including Delay subclass distinction
        val i1 = TransactionContinuationInterceptor(customInterceptor, tx1)
        val i2 = TransactionContinuationInterceptor(customInterceptor, tx1)
        val iDiffTx = TransactionContinuationInterceptor(customInterceptor, tx2)
        val iDiffDelegate = TransactionContinuationInterceptor(null, tx1)
        assertEquals(i1, i2)
        assertEquals(i1.hashCode(), i2.hashCode())
        assertNotEquals(i1, iDiffTx)
        assertNotEquals(i1, iDiffDelegate)

        val dispatcherAsAny: Any = otherDispatcher
        assertTrue(dispatcherAsAny is Delay)
        val delayCtx1 = nonJvmTransactionCoroutineContext(tx1, otherDispatcher)
        val delayCtx2 = nonJvmTransactionCoroutineContext(tx1, delayCtx1)
        val delayInt1 = delayCtx1[ContinuationInterceptor]!!
        val delayInt2 = delayCtx2[ContinuationInterceptor]!!
        assertTrue(delayInt1 is Delay)
        assertEquals(delayInt1, delayInt2)
        assertEquals(delayInt1.hashCode(), delayInt2.hashCode())
        assertNotEquals(delayInt1 as Any, TransactionContinuationInterceptor(otherDispatcher, tx1) as Any)
    }

    // P3-L15: withThreadLocalTransaction snapshots holder and keeps current tx on null
    @Test
    fun testWithThreadLocalTransactionHolderSnapshotAndNullBehavior() {
        val original = TransactionsHolderProvider.holder
        val holderA = RecordingTransactionsHolder()
        val holderB = RecordingTransactionsHolder()
        TransactionsHolderProvider.holder = holderA
        try {
            val tx = TestTransaction(TestDatabase(PostgreSQLDialect()))
            withThreadLocalTransaction(tx) {
                assertSame(tx, currentTransactionOrNull())
                assertEquals(1, holderA.size)
                withThreadLocalTransaction(null) {
                    assertSame(tx, currentTransactionOrNull())
                }
                withThreadLocalTransaction(tx) {
                    assertEquals(1, holderA.size)
                }
                TransactionsHolderProvider.holder = holderB
            }
            assertEquals(0, holderA.size)
            assertEquals(0, holderB.size)
        } finally {
            TransactionsHolderProvider.holder = original
        }
    }

    // P3-M19: StatementContext.expandArgs dialect-aware lexer fixes
    @Test
    fun testExpandArgsDialectLexer() {
        fun expand(dialect: DatabaseDialect, sql: String, vararg values: Int): String =
            withMockTransaction(dialect) { tx ->
                StatementContext(DummyStatement(sql), values.map { IntegerColumnType() to it }).expandArgs(tx)
            }

        // PostgreSQL: E'...' / e'...', mid-identifier $, non-escape word ending in E, nested /* */, array [...]
        assertEquals("SELECT E'it\\'s ?', 1", expand(PostgreSQLDialect(), "SELECT E'it\\'s ?', ?", 1))
        assertEquals("SELECT e'a\\\\\\'?', 2", expand(PostgreSQLDialect(), "SELECT e'a\\\\\\'?', ?", 2))
        assertEquals("SELECT ELSE'a\\'3", expand(PostgreSQLDialect(), "SELECT ELSE'a\\'?", 3))
        assertEquals("SELECT a\$b\$ FROM t WHERE id = 4", expand(PostgreSQLDialect(), "SELECT a\$b\$ FROM t WHERE id = ?", 4))
        assertEquals("SELECT \$tag\$?\$tag\$, 5", expand(PostgreSQLDialect(), "SELECT \$tag\$?\$tag\$, ?", 5))
        assertEquals("SELECT arr[6], 7", expand(PostgreSQLDialect(), "SELECT arr[?], ?", 6, 7))
        assertEquals("SELECT /* /* ? */ ? */ 8", expand(PostgreSQLDialect(), "SELECT /* /* ? */ ? */ ?", 8))

        // SQL Server and H2 support nested /* */
        assertEquals("SELECT /* /* ? */ ? */ 9", expand(SQLServerDialect(), "SELECT /* /* ? */ ? */ ?", 9))
        assertEquals("SELECT /* /* ? */ ? */ 10", expand(H2Dialect(), "SELECT /* /* ? */ ? */ ?", 10))

        // SQLite, MySQL, Oracle do NOT nest /* */
        assertEquals("SELECT /* /* */ 11", expand(SQLiteDialect(), "SELECT /* /* */ ?", 11))
        assertEquals("SELECT /* /* */ 12", expand(MysqlDialect(), "SELECT /* /* */ ?", 12))
        assertEquals("SELECT /* /* */ 13", expand(OracleDialect(), "SELECT /* /* */ ?", 13))

        // MySQL: # comments and \" escapes inside "..."
        assertEquals("SELECT 1 # skip ?\nWHERE id = 14", expand(MysqlDialect(), "SELECT 1 # skip ?\nWHERE id = ?", 14))
        assertEquals("SELECT \"a\\\"?\" WHERE id = 15", expand(MysqlDialect(), "SELECT \"a\\\"?\" WHERE id = ?", 15))

        // SQL Server: [...] bracketed identifiers including doubled ]]
        assertEquals("SELECT [col?], [a]]?] WHERE id = 16", expand(SQLServerDialect(), "SELECT [col?], [a]]?] WHERE id = ?", 16))
    }

    // P3-M20, P3-M21, P3-M22, P3-L18: IdentifierManagerApi caches, truncation, and lock-free default computation
    @Test
    fun testIdentifierManagerCacheKeyingCasingBypassTruncationAndReentrancy() {
        withDialect(PostgreSQLDialect()) {
            // P3-M20: no Unicode lowercase cache collision between "\u212A" (Kelvin sign) and "k"
            val im1 = TestIdentifierManager()
            assertFalse(im1.needQuotes("col_k"))
            assertTrue(im1.needQuotes("col_\u212A"))

            val im2 = TestIdentifierManager()
            assertTrue(im2.needQuotes("col_\u212A"))
            assertFalse(im2.needQuotes("col_k"))

            // P3-M22: surrogate-pair truncation & quoting truncated unquoted tokens that look quoted
            val im3 = TestIdentifierManager(maxColumnNameLength = 3)
            assertEquals("ab", im3.cutIfNecessaryAndQuote("ab\uD83D\uDE00"))
            assertEquals("\"ab\"", im3.cutIfNecessaryAndQuote("\"ab\uD83D\uDE00\""))

            val im4 = TestIdentifierManager(maxColumnNameLength = 4)
            assertEquals("\"ab\uD83D\uDE00\"", im4.cutIfNecessaryAndQuote("ab\uD83D\uDE00x"))

            val im5 = TestIdentifierManager(maxColumnNameLength = 5)
            assertEquals("\"\"\"abc\"\"\"", im5.cutIfNecessaryAndQuote("\"abc\"extra"))
            assertEquals("\"abc\"", im5.cutIfNecessaryAndQuote("\"abc\""))

            val im1Char = TestIdentifierManager(maxColumnNameLength = 1)
            assertEquals("\"\"", im1Char.cutIfNecessaryAndQuote("\uD83D\uDE00"))

            // P3-L18: dbKeywords() executes outside IdentifiersCache lock
            var kwLoaded = false
            lateinit var imReentrant: TestIdentifierManager
            imReentrant = TestIdentifierManager(dbKeywordsProvider = {
                kwLoaded = true
                assertFalse(imReentrant.needQuotes("\"already_quoted\""))
                listOf("CUSTOM_KW")
            })
            assertTrue(imReentrant.needQuotes("custom_kw"))
            assertTrue(kwLoaded)
            assertFalse(imReentrant.needQuotes("plain_ident"))
        }

        // P3-M21: bypass cache when preserveKeywordCasing is false
        val sharedIm = TestIdentifierManager()
        val cfgTrue = DatabaseConfig { preserveKeywordCasing = true }
        val cfgFalse = DatabaseConfig { preserveKeywordCasing = false }
        withMockTransaction(PostgreSQLDialect(), config = cfgTrue, idManager = sharedIm) {
            assertTrue(sharedIm.shouldQuoteIdentifier("select"))
            assertEquals("SELECT", sharedIm.inProperCase("SELECT"))
        }
        withMockTransaction(PostgreSQLDialect(), config = cfgFalse, idManager = sharedIm) {
            assertFalse(sharedIm.shouldQuoteIdentifier("select"))
            assertEquals("select", sharedIm.inProperCase("SELECT"))
        }
        val freshIm = TestIdentifierManager()
        withMockTransaction(PostgreSQLDialect(), config = cfgFalse, idManager = freshIm) {
            assertFalse(freshIm.shouldQuoteIdentifier("select"))
            assertEquals("select", freshIm.inProperCase("SELECT"))
        }
        withMockTransaction(PostgreSQLDialect(), config = cfgTrue, idManager = freshIm) {
            assertTrue(freshIm.shouldQuoteIdentifier("select"))
            assertEquals("SELECT", freshIm.inProperCase("SELECT"))
        }
    }

    // P3-M23: BatchInsertStatement.removeLastBatch keeps values attached and metadata consistent
    @Test
    fun testBatchInsertRemoveLastBatch() {
        withMockTransaction(PostgreSQLDialect()) {
            val stmt = BatchInsertStatement(UsersTable)
            // Safe no-op on empty
            stmt.removeLastBatch()
            assertTrue(stmt.data.isEmpty())

            stmt.addBatch()
            stmt[UsersTable.name] = "first"
            stmt.addBatch()
            stmt[UsersTable.name] = "second"

            stmt.removeLastBatch()
            assertEquals(1, stmt.data.size)
            assertSame(stmt.values, stmt.data.last())

            // Subsequent writes must update the restored batch rather than a detached map
            stmt[UsersTable.name] = "first-updated"
            assertEquals(listOf(listOf("first-updated")), stmt.arguments().map { row -> row.map { it.second } })

            // Removing the last remaining batch resets cleanly
            stmt.removeLastBatch()
            assertTrue(stmt.data.isEmpty())
            assertTrue(stmt.values.isEmpty())
        }
    }

    // P3-M24 & P3-L13: EntityID set delegation, previous-batch expression guard, and arguments cache invalidation
    @Test
    fun testEntityIdSetDelegationBatchExpressionGuardAndCacheInvalidation() {
        withMockTransaction(PostgreSQLDialect()) {
            // BatchUpdateStatement rejects EntityID expression via delegated update()
            val batchUpdate = BatchUpdateStatement(OrdersTable).apply {
                addBatch(EntityID(1, OrdersTable))
            }
            assertFailsWith<IllegalStateException> {
                batchUpdate[OrdersTable.userId] = intParam(7)
            }

            // EntityID overloads delegate through overridden set()
            var setCalls = 0
            val trackingBatch = object : BatchInsertStatement(OrdersTable) {
                override fun <S> set(column: Column<S>, value: S) {
                    setCalls++
                    super.set(column, value)
                }
            }
            trackingBatch.addBatch()
            trackingBatch[OrdersTable.userId] = 10
            trackingBatch[OrdersTable.optUserId] = 20
            val nullUserId: Int? = null
            trackingBatch[OrdersTable.optUserId] = nullUserId
            trackingBatch[OrdersTable.note] = "ok"
            assertEquals(4, setCalls)

            // BatchInsertStatement.set enforces previous-batch presence for raw EntityID values
            val inconsistentBatch = BatchInsertStatement(OrdersTable).apply {
                addBatch()
                this[OrdersTable.note] = "row1"
                addBatch()
                this[OrdersTable.note] = "row2"
            }
            assertFailsWith<BatchDataInconsistentException> {
                inconsistentBatch[OrdersTable.userId] = 1
            }

            // checkThatExpressionWasNotSetInPreviousBatch checks allColumnsInDataSet, not cleared values
            val exprBatch = BatchInsertStatement(UsersTable).apply {
                addBatch()
                this[UsersTable.name] = "u1"
                addBatch()
            }
            assertFailsWith<IllegalArgumentException> {
                exprBatch.update(UsersTable.name, stringParam("u2"))
            }

            // P3-L13: InsertStatement invalidates cached arguments on set() and update()
            val insert = InsertStatement<Int>(UsersTable).apply {
                this[UsersTable.name] = "v1"
            }
            assertEquals("v1", insert.arguments().single().single().second)
            insert[UsersTable.name] = "v2"
            assertEquals("v2", insert.arguments().single().single().second)
            insert.update(UsersTable.name, stringParam("v3"))
            assertEquals("v3", insert.arguments().single().single().second)

            // P3-L13: BatchInsertStatement invalidates cached arguments on set() and EntityID set()
            val batch = BatchInsertStatement(OrdersTable).apply {
                addBatch()
                this[OrdersTable.userId] = 1
                this[OrdersTable.note] = "n1"
            }
            assertEquals(1, (batch.arguments().single().first { it.second is EntityID<*> }.second as EntityID<*>).value)
            batch[OrdersTable.userId] = 2
            batch[OrdersTable.note] = "n2"
            val updatedRow = batch.arguments().single().map { it.second }
            assertTrue(updatedRow.contains(EntityID(2, UsersTable)))
            assertTrue(updatedRow.contains("n2"))
        }
    }

    // P3-M26: DatabasesManagerImpl and TransactionManagersContainerImpl synchronization & consistency
    @Test
    fun testDatabasesManagerAndTransactionManagersContainer() {
        val dbManager = object : DatabasesManagerImpl<TestDatabase>() {}
        val container = object : TransactionManagersContainerImpl<TestDatabase>(dbManager) {
            override fun transactionClass(): KClass<out Transaction> = TestTransaction::class
        }
        val db1 = TestDatabase(PostgreSQLDialect(), label = "db1")
        val db2 = TestDatabase(PostgreSQLDialect(), label = "db2")
        val tm1 = TestTransactionManager()
        val tm2 = TestTransactionManager()

        assertNull(container.getCurrentTransactionManagerOrNull())
        container.registerDatabaseManager(db1, tm1)
        assertSame(db1, dbManager.getPrimaryDatabase())
        assertSame(tm1, container.getCurrentTransactionManagerOrNull())

        container.registerDatabaseManager(db2, tm2)
        assertSame(db2, dbManager.getPrimaryDatabase())
        assertSame(tm2, container.getCurrentTransactionManagerOrNull())

        dbManager.setDefaultDatabase(db1)
        assertSame(db1, dbManager.getPrimaryDatabase())
        assertSame(tm1, container.getCurrentTransactionManagerOrNull())

        // Unregistering default clears default and falls back to remaining db
        container.closeAndUnregisterDatabase(db1)
        assertNull(dbManager.getDefaultDatabase())
        assertNull(container.getTransactionManager(db1))
        assertSame(db2, dbManager.getPrimaryDatabase())
        assertSame(tm2, container.getCurrentTransactionManagerOrNull())

        container.closeAndUnregisterDatabase(db2)
        assertNull(dbManager.getPrimaryDatabase())
        assertNull(container.getCurrentTransactionManagerOrNull())
    }

    // P3-M28 & P3-L17: Snapshot-backed ConcurrentMap views and Map equality/conditional removal
    @Test
    fun testConcurrentMapSnapshotViewsAndEquality() = runTest {
        val map = ConcurrentMap<String, Int>()
        map["a"] = 1
        map["b"] = 2

        val seenKeys = mutableListOf<String>()
        for (k in map.keys) {
            seenKeys.add(k)
            map["c"] = 3
            yield()
        }
        assertTrue(seenKeys.containsAll(listOf("a", "b")))

        for (v in map.values) {
            map.remove("c")
            yield()
            assertTrue(v >= 1)
        }
        for (e in map.entries) {
            map["d"] = 4
            yield()
            assertNotNull(e.key)
        }

        val m1 = ConcurrentMap<String, Int>().apply { put("x", 10); put("y", 20) }
        val m2 = ConcurrentMap<String, Int>().apply { put("y", 20); put("x", 10) }
        assertEquals(m1, m2)
        assertEquals(m1.hashCode(), m2.hashCode())
        assertEquals(mapOf("x" to 10, "y" to 20), m1)
        assertEquals(m1, mapOf("x" to 10, "y" to 20))

        // SnapshotMutableMap (used by JS/Wasm ConcurrentMap) conditional iterator removal & equality
        val snap = SnapshotMutableMap<String, Int>().apply { put("k", 1) }
        val valIter = snap.values.iterator()
        assertEquals(1, valIter.next())
        snap["k"] = 99
        valIter.remove() // must not remove updated value 99
        assertEquals(99, snap["k"])

        val entryIter = snap.entries.iterator()
        val entry = entryIter.next()
        assertEquals("k", entry.key)
        snap["k"] = 100
        entryIter.remove() // must not remove updated value 100
        assertEquals(100, snap["k"])

        assertEquals(mapOf("k" to 100), snap)
        assertEquals(mapOf("k" to 100).hashCode(), snap.hashCode())
        assertEquals("{k=100}", snap.toString())
    }

    // P3-M29: ExposedMetadataUtils.sanitizedDefault parsing
    @Test
    fun testSanitizedDefaultParsing() {
        fun parseDefault(dialect: DatabaseDialect, raw: String?): String? =
            withDialect(dialect) {
                val row = StubRow(
                    mapOf(
                        "COLUMN_DEF" to raw,
                        "IS_AUTOINCREMENT" to "NO",
                        "DATA_TYPE" to SqlTypes.VARCHAR,
                        "COLUMN_NAME" to "col",
                        "NULLABLE" to "true",
                        "COLUMN_SIZE" to 64,
                        "DECIMAL_DIGITS" to 0,
                        "REMARKS" to null
                    )
                )
                with(ExposedMetadataUtils) { row.asColumnMetadata() }.defaultDbValue
            }

        assertNull(parseDefault(PostgreSQLDialect(), "NULL"))
        assertNull(parseDefault(PostgreSQLDialect(), "NULL::character varying"))
        assertEquals("NULLIF(a, b)", parseDefault(PostgreSQLDialect(), "NULLIF(a, b)"))
        assertEquals("NULLABLE", parseDefault(PostgreSQLDialect(), "NULLABLE"))
        assertEquals("", parseDefault(PostgreSQLDialect(), "''"))
        assertEquals("'", parseDefault(PostgreSQLDialect(), "''''"))
        assertEquals("a'b", parseDefault(PostgreSQLDialect(), "'a''b'"))
        assertEquals("'hello'", parseDefault(PostgreSQLDialect(), "'''hello'''"))
        assertEquals("'a' || 'b'", parseDefault(PostgreSQLDialect(), "'a' || 'b'"))

        assertNull(parseDefault(SQLServerDialect(), "(NULL)"))
        assertEquals("NULL", parseDefault(SQLServerDialect(), "('NULL')"))
        assertEquals("0", parseDefault(SQLServerDialect(), "((0))"))
        assertEquals("GETDATE()", parseDefault(SQLServerDialect(), "(GETDATE())"))
        assertEquals("GETDATE()", parseDefault(SQLServerDialect(), "((GETDATE()))"))
        assertEquals("(1)+(2)", parseDefault(SQLServerDialect(), "(1)+(2)"))
        assertEquals("a)(", parseDefault(SQLServerDialect(), "('a)(')"))
        assertEquals("it's)", parseDefault(SQLServerDialect(), "('it''s)')"))

        assertEquals("NULL", parseDefault(MysqlDialect(), "NULL"))
        assertNull(parseDefault(OracleDialect(), "NULL "))
        assertEquals("NULL", parseDefault(OracleDialect(), "'NULL' "))
    }

    // P3-L14 & P3-L19: Negative limit rejection, InsertSelectStatement table names, empty whenMatchedUpdate
    @Test
    fun testNegativeLimitsAndMinorStatementValidations() {
        assertFailsWith<IllegalArgumentException> { UpdateStatement(UsersTable, limit = -1) }
        assertFailsWith<IllegalArgumentException> { DeleteStatement(UsersTable, limit = -1) }
        assertEquals(0, UpdateStatement(UsersTable, limit = 0).limit)
        assertEquals(0, DeleteStatement(UsersTable, limit = 0).limit)

        val err = assertFailsWith<IllegalStateException> {
            InsertSelectStatement(listOf(UsersTable.name, OrdersTable.note), TestQuery(UsersTable))
        }
        assertTrue(err.message!!.contains("p3_users"))
        assertTrue(err.message!!.contains("p3_orders"))

        val merge = MergeTableStatement(UsersTable, OrdersTable, UsersTable.id eq OrdersTable.userId)
        assertFailsWith<IllegalArgumentException> {
            merge.whenMatchedUpdate {}
        }

        // Exercises multi-chunk (>65536) CSPRNG path & scratch-buffer reuse/zeroing across all targets
        val large = secureRandomBytes(70_000)
        assertEquals(70_000, large.size)
        assertTrue(large.sliceArray(65_536 until 70_000).any { it != 0.toByte() })
    }

    // P3-L16: CachableMapWithDefault caches nulls; CachableMapWithSuspendableDefault coalesces misses
    @Test
    fun testCachableMapWithDefaultAndSuspendableDefault() = runTest {
        var syncCalls = 0
        val syncCache = CachableMapWithDefault<String?, String?> { key ->
            syncCalls++
            if (key == "null") null else "v:$key"
        }
        assertNull(syncCache.get("null"))
        assertNull(syncCache.get("null"))
        assertEquals(1, syncCalls)
        assertEquals("v:null", syncCache.get(null))
        assertEquals("v:null", syncCache.get(null))
        assertEquals(2, syncCalls)

        // Coalesce concurrent misses on same key
        val gate = CompletableDeferred<Unit>()
        var suspendCalls = 0
        val asyncCache = CachableMapWithSuspendableDefault<String, String> { key ->
            suspendCalls++
            gate.await()
            "val:$key:$suspendCalls"
        }
        val d1 = async { asyncCache.get("k") }
        val d2 = async { asyncCache.get("k") }
        testScheduler.runCurrent()
        assertEquals(1, suspendCalls)
        gate.complete(Unit)
        assertEquals("val:k:1", d1.await())
        assertEquals("val:k:1", d2.await())
        assertEquals("val:k:1", asyncCache.get("k"))
        assertEquals(1, suspendCalls)

        // Distinct keys do not block each other (lock not held across suspension)
        val k1Started = CompletableDeferred<Unit>()
        val k1Gate = CompletableDeferred<Unit>()
        val parallelCache = CachableMapWithSuspendableDefault<String, String> { key ->
            if (key == "k1") {
                k1Started.complete(Unit)
                k1Gate.await()
            }
            "v:$key"
        }
        val p1 = async { parallelCache.get("k1") }
        k1Started.await()
        assertEquals("v:k2", parallelCache.get("k2"))
        k1Gate.complete(Unit)
        assertEquals("v:k1", p1.await())

        // Failure propagates to waiters and clears in-flight entry so retry succeeds
        val failGate = CompletableDeferred<Unit>()
        var attempt = 0
        val retryCache = CachableMapWithSuspendableDefault<String, String> {
            attempt++
            if (attempt == 1) {
                failGate.await()
                error("boom")
            }
            "recovered"
        }
        val f1 = async { runCatching { retryCache.get("k") } }
        val f2 = async { runCatching { retryCache.get("k") } }
        testScheduler.runCurrent()
        failGate.complete(Unit)
        assertEquals("boom", f1.await().exceptionOrNull()?.message)
        assertEquals("boom", f2.await().exceptionOrNull()?.message)
        assertEquals("recovered", retryCache.get("k"))
        assertEquals(2, attempt)
    }
}
