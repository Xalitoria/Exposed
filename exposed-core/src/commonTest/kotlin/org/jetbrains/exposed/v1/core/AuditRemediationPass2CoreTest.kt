package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.datetime.DurationColumnType
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.decimal.MathContext
import org.jetbrains.exposed.v1.core.decimal.RoundingMode
import org.jetbrains.exposed.v1.core.decimal.toBigDecimal
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.core.transactions.TransactionManagerApi
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialectIfAvailable
import org.jetbrains.exposed.v1.core.vendors.validateExplainOptions
import org.jetbrains.exposed.v1.core.vendors.validateIndexType
import org.jetbrains.exposed.v1.core.vendors.withDialect
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

@OptIn(InternalApi::class)
class AuditRemediationPass2CoreTest {

    private class TestIdentifierManager(
        override val quoteString: String = "\"",
        override val maxColumnNameLength: Int = 63,
        private val extraKeywords: List<String> = emptyList()
    ) : IdentifierManagerApi() {
        override val isUpperCaseIdentifiers: Boolean = false
        override val isUpperCaseQuotedIdentifiers: Boolean = false
        override val isLowerCaseIdentifiers: Boolean = true
        override val isLowerCaseQuotedIdentifiers: Boolean = false
        override val supportsMixedIdentifiers: Boolean = false
        override val supportsMixedQuotedIdentifiers: Boolean = true
        override fun dbKeywords(): List<String> = extraKeywords
        override val extraNameCharacters: String = ""
        override val oracleVersion: OracleVersion = OracleVersion.NonOracle
    }

    private fun <T> withMockTransaction(
        dialect: DatabaseDialect,
        idManager: IdentifierManagerApi = TestIdentifierManager(),
        block: (Transaction) -> T
    ): T {
        val db = object : DatabaseApi(dialect.name.lowercase(), DatabaseConfig()) {
            override val url: String = "mock://${dialect.name.lowercase()}"
            override val vendor: String = dialect.name.lowercase()
            override val dialect: DatabaseDialect = dialect
            override val dialectMode: String? = null
            override val version: Version = Version.from("16.0.0")
            override val fullVersion: String = "16.0.0"
            override val supportsAlterTableWithAddColumn: Boolean = true
            override val supportsAlterTableWithDropColumn: Boolean = true
            override val supportsMultipleResultSets: Boolean = false
            override val supportsSelectForUpdate: Boolean = true
            override val identifierManager: IdentifierManagerApi = idManager
        }
        val tm = object : TransactionManagerApi {
            override var defaultReadOnly: Boolean = false
            override var defaultMaxAttempts: Int = 1
            override var defaultMinRetryDelay: Long = 0
            override var defaultMaxRetryDelay: Long = 0
        }
        val tx = object : Transaction() {
            override val db: DatabaseApi = db
            override val transactionManager: TransactionManagerApi = tm
            override val readOnly: Boolean = false
            override val outerTransaction: Transaction? = null
        }
        return withThreadLocalTransaction(tx) {
            block(tx)
        }
    }

    private object SampleTable : IntIdTable("sample_items") {
        val name = varchar("name", 64)
        val rawId = integer("raw_id")
    }

    private class DummyQuery(override val set: FieldSet) : AbstractQuery<DummyQuery>(listOf(SampleTable)) {
        override fun arguments(): List<List<Pair<IColumnType<*>, Any?>>> = emptyList()
    }

    private class DummyStatement(private val sqlText: String) : Statement<ResultApi>(StatementType.SELECT, emptyList()) {
        override fun prepareSQL(transaction: Transaction, prepared: Boolean): String = sqlText
        override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = emptyList()
    }

    @Test
    fun testIdentifierManagerQuotingEscapingAndNulRejection() {
        val im = TestIdentifierManager(quoteString = "\"", maxColumnNameLength = 8)
        withDialect(PostgreSQLDialect()) {
            // Embedded quote doubling & no whitespace trimming
            assertEquals("\"a\"\"b\"", im.quoteIfNecessary("a\"b"))
            assertEquals("\" spaced \"", im.quoteIfNecessary(" spaced "))

            // isAlreadyQuoted() bypass attempts must be quoted & escaped
            assertTrue(im.needQuotes("\""))
            assertEquals("\"\"\"\"", im.quoteIfNecessary("\""))

            val breakout = "\"a\"; DROP TABLE x; -- \""
            assertTrue(im.needQuotes(breakout))
            assertEquals("\"\"\"a\"\"; DROP TABLE x; -- \"\"\"", im.quoteIfNecessary(breakout))

            // Properly quoted identifier with doubled internal quote stays untouched
            assertFalse(im.needQuotes("\"a\"\"b\""))
            assertEquals("\"a\"\"b\"", im.quoteIfNecessary("\"a\"\"b\""))

            // Keyword lookup is O(1) case-insensitive
            assertTrue(im.needQuotes("select"))
            assertTrue(im.needQuotes("SELECT"))
            assertFalse(im.needQuotes("plain_col"))

            // NUL byte rejected across entry points
            assertFailsWith<IllegalArgumentException> { im.needQuotes("abc\u0000def") }
            assertFailsWith<IllegalArgumentException> { im.quoteIfNecessary("abc\u0000def") }
            assertFailsWith<IllegalArgumentException> { im.cutIfNecessaryAndQuote("abc\u0000def") }
            assertFailsWith<IllegalArgumentException> { im.inProperCase("abc\u0000def") }
            assertFailsWith<IllegalArgumentException> { im.shouldQuoteIdentifier("abc\u0000def") }

            // cutIfNecessaryAndQuote strips/unescapes before truncating & re-quotes safely
            assertEquals("\"very_lon\"", im.cutIfNecessaryAndQuote("\"very_long_name\""))
            assertEquals("\"1234567\"\"\"", im.cutIfNecessaryAndQuote("\"1234567\"\"89\""))
            assertEquals("\"a.b\".very_lon", im.cutIfNecessaryAndQuote("\"a.b\".very_long_table"))
        }
    }

    @Test
    fun testBigDecimalDosBoundsScaleAndDivision() {
        val huge = "1e1000000000".toBigDecimal()
        val tinyZero = "0e-1000000000".toBigDecimal()

        // toString uses scientific notation without OOM
        assertEquals("1E+1000000000", huge.toString())
        assertEquals("0E-1000000000", tinyZero.toString())

        // toLong / toInt avoid tenPow for huge negative scales (10^64 == 0 mod 2^64)
        assertEquals(0L, huge.toLong())
        assertEquals(0, huge.toInt())
        assertEquals(0L, BigDecimal("1e64").toLong())

        // Unbounded expansions throw ArithmeticException instead of OOM
        assertFailsWith<ArithmeticException> { huge.toPlainString() }
        assertFailsWith<ArithmeticException> { tinyZero.toPlainString() }
        assertFailsWith<ArithmeticException> { huge + BigDecimal.ONE }
        assertFailsWith<ArithmeticException> { tinyZero + BigDecimal.ONE }
        assertFailsWith<ArithmeticException> { BigInteger.TWO.pow(1_000_000) }
        assertFailsWith<ArithmeticException> { BigInteger.tenPow(200_000) }
        assertFailsWith<ArithmeticException> { BigDecimal.ONE.setScale(200_000) }

        // Cross-platform Double/Float scale parity (including Kotlin/JS)
        assertEquals(1, BigDecimal(1.0).scale())
        assertEquals(1, BigDecimal.valueOf(1.0).scale())
        assertEquals(1, 1.0f.toBigDecimal().scale())

        // Division with MathContext & fast stripTrailingZeros
        assertEquals(BigDecimal("0.5"), BigDecimal("1").divide(BigDecimal("2"), MathContext(4, RoundingMode.HALF_UP)))
        assertEquals(BigDecimal("0.3333"), BigDecimal("1").divide(BigDecimal("3"), MathContext(4, RoundingMode.HALF_UP)))
        assertEquals(BigDecimal("1.5"), BigDecimal("1.5000000000000").stripTrailingZeros())
    }

    @Test
    fun testOracleCreateSchemaJsonExistsAndGroupConcat() {
        val oracle = OracleDialect()
        withMockTransaction(oracle) {
            // createSchema requires password and rejects unsafe passwords/quotas
            assertFailsWith<IllegalArgumentException> { oracle.createSchema(Schema("app")) }
            assertFailsWith<IllegalArgumentException> { oracle.createSchema(Schema("app", password = "p\"w")) }
            assertFailsWith<IllegalArgumentException> { oracle.createSchema(Schema("app", password = "p\u0000w")) }
            assertFailsWith<IllegalArgumentException> { oracle.createSchema(Schema("app", password = "p\nw")) }
            assertFailsWith<IllegalArgumentException> {
                oracle.createSchema(Schema("app", password = "secret", quota = "10M; DROP USER x", on = "users"))
            }

            val ddl = oracle.createSchema(
                Schema(
                    name = "app",
                    password = "secret",
                    defaultTablespace = "my ts",
                    temporaryTablespace = "temp_ts",
                    quota = "10M",
                    on = "data ts"
                )
            )
            assertFalse(ddl.contains("  "), "Expected no double spaces in: $ddl")
            assertTrue(ddl.contains("IDENTIFIED BY \"secret\""))
            assertTrue(ddl.contains("DEFAULT TABLESPACE \"my ts\""))
            assertTrue(ddl.contains("QUOTA 10M ON \"data ts\""))

            // jsonExists optional validation
            val validQb = QueryBuilder(false)
            oracle.functionProvider.jsonExists(
                SampleTable.name,
                ".a",
                optional = "TRUE ON ERROR FALSE ON EMPTY",
                jsonType = TextColumnType(),
                queryBuilder = validQb
            )
            assertTrue(validQb.toString().contains("TRUE ON ERROR FALSE ON EMPTY"))

            assertFailsWith<IllegalArgumentException> {
                oracle.functionProvider.jsonExists(
                    SampleTable.name,
                    ".a",
                    optional = "ERROR ON ERROR); DROP TABLE x; --",
                    jsonType = TextColumnType(),
                    queryBuilder = QueryBuilder(false)
                )
            }

            // groupConcat emits SortOrder.code instead of SortOrder.name
            val gcQb = QueryBuilder(false)
            GroupConcat(SampleTable.name, ",", false, SampleTable.name to SortOrder.ASC_NULLS_LAST).toQueryBuilder(gcQb)
            assertTrue(gcQb.toString().contains("ASC NULLS LAST"))
            assertFalse(gcQb.toString().contains("ASC_NULLS_LAST"))
        }
    }

    @Test
    fun testSqliteCreateDatabaseAndTimeFunction() {
        val sqlite = SQLiteDialect()
        withMockTransaction(sqlite) {
            assertFailsWith<IllegalArgumentException> { sqlite.createDatabase("../evil") }
            assertFailsWith<IllegalArgumentException> { sqlite.createDatabase("dir/db") }
            assertFailsWith<IllegalArgumentException> { sqlite.createDatabase("dir\\db") }
            assertFailsWith<IllegalArgumentException> { sqlite.createDatabase("db\u0000name") }
            assertFailsWith<IllegalArgumentException> { sqlite.dropDatabase("../evil") }

            assertFailsWith<IllegalArgumentException> { sqlite.createDatabase("o'brien") }
            val attach = sqlite.createDatabase("my_db-1")
            assertEquals("ATTACH DATABASE 'my_db-1.db' AS \"my_db-1\"", attach)

            val qb = QueryBuilder(false)
            sqlite.functionProvider.time(SampleTable.name, qb)
            assertTrue(qb.toString().startsWith("STRFTIME('%H:%M:%f',"))
        }
    }

    @Test
    fun testCollateEscapingStringLiteralsAndVectors() {
        withDialect(PostgreSQLDialect()) {
            val col = VarCharColumnType(32, collate = "en\" ; DROP TABLE x; --")
            assertEquals("VARCHAR(32) COLLATE \"en\"\" ; DROP TABLE x; --\"", col.sqlType())
            // ANSI dialects do not backslash-escape newlines
            assertEquals("'line1\nline2'", TextColumnType().nonNullValueToString("line1\nline2"))
            assertFailsWith<IllegalArgumentException> { TextColumnType().nonNullValueToString("a\u0000b") }
            assertFailsWith<IllegalArgumentException> { CharacterColumnType().nonNullValueToString('\u0000') }
        }
        withDialect(MysqlDialect()) {
            assertEquals("VARCHAR(32) COLLATE utf8mb4_unicode_ci", VarCharColumnType(32, "utf8mb4_unicode_ci").sqlType())
            assertFailsWith<IllegalArgumentException> { VarCharColumnType(32, "utf8; DROP TABLE x").sqlType() }
            assertEquals("'a''s\\n\\\\'", TextColumnType().nonNullValueToString("a's\n\\"))
            assertFailsWith<IllegalArgumentException> { TextColumnType().nonNullValueToString("a\u0000b") }
        }

        val vec = FloatVectorColumnType(2, VectorFormat.FLOAT32)
        withDialect(PostgreSQLDialect()) {
            assertFailsWith<IllegalArgumentException> { vec.nonNullValueToString(floatArrayOf(1.0f, Float.NaN)) }
            assertFailsWith<IllegalArgumentException> { vec.nonNullValueToString(floatArrayOf(Float.POSITIVE_INFINITY, 0.0f)) }
            assertFailsWith<IllegalArgumentException> { vec.nonNullValueToString(floatArrayOf(Float.NEGATIVE_INFINITY, 0.0f)) }
            assertEquals("'[1.5, 2.5]'", vec.nonNullValueToString(floatArrayOf(1.5f, 2.5f)))
        }
    }

    @Test
    fun testSchemaRedactionCommentNulArraysUpdateBuilderAndHelpers() {
        // Schema.toString() redacts password
        val withPw = Schema("app", password = "super-secret-password").toString()
        assertFalse(withPw.contains("super-secret-password"))
        assertTrue(withPw.contains("password=***"))
        assertTrue(Schema("app", password = null).toString().contains("password=null"))

        // AbstractQuery comment rejects NUL
        assertFailsWith<IllegalArgumentException> { DummyQuery(SampleTable).comment("ok\u0000bad") }

        // isArrayOfByteArrays empty array is false
        assertFalse(isArrayOfByteArrays(emptyArray<Any>()))
        assertFalse(isArrayOfByteArrays(arrayOf("not-bytes")))
        assertTrue(isArrayOfByteArrays(arrayOf(byteArrayOf(1, 2))))

        // UpdateBuilder setting null on nullable EntityID column must not NPE
        val nullableIdType = EntityIDColumnType(SampleTable.id).apply { nullable = true }
        val nullableIdCol = Column<EntityID<EntityID<Int>>?>(SampleTable, SampleTable.id.name, nullableIdType)
        val stmt = UpdateStatement(SampleTable, null)
        stmt.set<EntityID<EntityID<Int>>?>(nullableIdCol, null)
        assertNull(stmt.values[nullableIdCol])

        // compoundAnd / compoundOr flatten into single AndOp / OrOp
        val op1 = SampleTable.rawId eq 1
        val op2 = SampleTable.rawId eq 2
        val op3 = SampleTable.rawId eq 3
        val combinedAnd = listOf(op1, op2 and op3).compoundAnd()
        assertTrue(combinedAnd is AndOp)
        assertEquals(3, combinedAnd.expressions.size)
        val combinedOr = listOf(op1, op2 or op3).compoundOr()
        assertTrue(combinedOr is OrOp)
        assertEquals(3, combinedOr.expressions.size)

        // withDialect short-circuit preserves outer & restores cleanly
        val pg = PostgreSQLDialect()
        assertNull(currentDialectIfAvailable)
        withDialect(pg) {
            withDialect(pg) {
                assertSame(pg, currentDialectIfAvailable)
            }
            assertSame(pg, currentDialectIfAvailable)
        }
        assertNull(currentDialectIfAvailable)

        // CharsetOption, CustomFunction, EXPLAIN options, indexType validation
        assertEquals("DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci", Table.CharsetOption("utf8mb4", "utf8mb4_0900_ai_ci").toSQL())
        assertFailsWith<IllegalArgumentException> { Table.CharsetOption("utf8; DROP TABLE x") }
        assertFailsWith<IllegalArgumentException> { Table.CharsetOption("utf8", "bad collation") }

        assertEquals("pg_catalog.lower", CustomFunction("pg_catalog.lower", TextColumnType(), stringLiteral("A")).functionName)
        assertFailsWith<IllegalArgumentException> { CustomFunction("LOWER('x'); DROP TABLE y --", TextColumnType()) }

        validateExplainOptions("ANALYZE TRUE, FORMAT JSON")
        validateExplainOptions("FORMAT=JSON")
        assertFailsWith<IllegalArgumentException> { validateExplainOptions("ANALYZE); DROP TABLE x; --") }

        validateIndexType("BTREE")
        validateIndexType("NONCLUSTERED")
        assertFailsWith<IllegalArgumentException> { validateIndexType("BTREE; DROP TABLE x") }

        // resolveColumnType(BigDecimal::class) returns fresh instances
        val d1 = resolveColumnType(BigDecimal::class)
        val d2 = resolveColumnType(BigDecimal::class)
        assertNotSame(d1, d2)
        d1.nullable = true
        assertFalse(d2.nullable)

        // DatabaseConfig snapshots builder immutably
        val builder = DatabaseConfig.Builder().apply { defaultMaxAttempts = 5 }
        val config = DatabaseConfigImpl(builder)
        builder.defaultMaxAttempts = 1
        assertEquals(5, config.defaultMaxAttempts)

        // SQLServer setSchema requires non-null authorization
        withMockTransaction(SQLServerDialect()) {
            assertFailsWith<IllegalArgumentException> { SQLServerDialect().setSchema(Schema("dbo")) }
            assertEquals(
                "ALTER USER \"app user\" WITH DEFAULT_SCHEMA = dbo",
                SQLServerDialect().setSchema(Schema("dbo", authorization = "app user"))
            )
        }

        // expandArgs skips MySQL \' / backticks and PG dollar quotes
        withMockTransaction(MysqlDialect()) { tx ->
            val ctx = StatementContext(
                DummyStatement("SELECT `col?`, 'it\\'s ?' WHERE id = ?"),
                listOf(IntegerColumnType() to 42)
            )
            assertEquals("SELECT `col?`, 'it\\'s ?' WHERE id = 42", ctx.expandArgs(tx))
        }
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val ctx = StatementContext(
                DummyStatement("SELECT \$\$literal ?\$\$, \$tag\$other ?\$tag\$ WHERE id = ?"),
                listOf(IntegerColumnType() to 99)
            )
            assertEquals("SELECT \$\$literal ?\$\$, \$tag\$other ?\$tag\$ WHERE id = 99", ctx.expandArgs(tx))
        }

        // DurationColumnType rejects saturating finite durations while preserving INFINITE
        val durType = object : DurationColumnType<Duration>() {
            override fun toDuration(value: Duration): Duration = value
            override fun fromDuration(value: Duration): Duration = value
        }
        assertEquals(Long.MAX_VALUE, durType.notNullValueToDB(Duration.INFINITE))
        assertEquals(Long.MIN_VALUE, durType.notNullValueToDB(-Duration.INFINITE))
        assertEquals(5_000_000_000L, durType.notNullValueToDB(5.seconds))
        assertFailsWith<IllegalArgumentException> { durType.notNullValueToDB(200_000.days) }
        assertFailsWith<IllegalArgumentException> { durType.notNullValueToDB((-200_000).days) }

        // EntityIDColumnType and EnumerationNameColumnType equals/hashCode
        val eid1 = EntityIDColumnType(SampleTable.id)
        val eid2 = EntityIDColumnType(SampleTable.id).apply { nullable = true }
        assertNotEquals(eid1, eid2)

        val en1 = EnumerationNameColumnType(SortOrder::class, 16, SortOrder.entries)
        val en2 = EnumerationNameColumnType(SortOrder::class, 32, SortOrder.entries)
        assertNotEquals(en1, en2)
    }
}
