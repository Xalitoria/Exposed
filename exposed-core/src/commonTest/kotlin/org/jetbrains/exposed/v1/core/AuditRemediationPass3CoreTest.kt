package org.jetbrains.exposed.v1.core

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.UtcOffset
import org.jetbrains.exposed.v1.core.DivideOp.Companion.withScale
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.datetime.DurationColumnType
import org.jetbrains.exposed.v1.core.datetime.InstantColumnType
import org.jetbrains.exposed.v1.core.datetime.LocalDateColumnType
import org.jetbrains.exposed.v1.core.datetime.LocalDateTimeColumnType
import org.jetbrains.exposed.v1.core.datetime.LocalTimeColumnType
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTimeColumnType
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.decimal.MathContext
import org.jetbrains.exposed.v1.core.decimal.RoundingMode
import org.jetbrains.exposed.v1.core.decimal.toBigDecimal
import org.jetbrains.exposed.v1.core.functions.math.CeilingFunction
import org.jetbrains.exposed.v1.core.ops.InTableOp
import org.jetbrains.exposed.v1.core.ops.MultipleInListOp
import org.jetbrains.exposed.v1.core.ops.SingleValueInListOp
import org.jetbrains.exposed.v1.core.statements.Statement
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.api.ResultApi
import org.jetbrains.exposed.v1.core.transactions.TransactionManagerApi
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(InternalApi::class)
class AuditRemediationPass3CoreTest {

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

    private fun createMockTransaction(
        dialect: DatabaseDialect,
        idManager: IdentifierManagerApi = TestIdentifierManager(),
        debug: Boolean = false
    ): Transaction {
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
        return object : Transaction() {
            override val db: DatabaseApi = db
            override val transactionManager: TransactionManagerApi = tm
            override val readOnly: Boolean = false
            override val outerTransaction: Transaction? = null
        }.also {
            it.debug = debug
        }
    }

    private fun <T> withMockTransaction(
        dialect: DatabaseDialect,
        idManager: IdentifierManagerApi = TestIdentifierManager(),
        debug: Boolean = false,
        block: (Transaction) -> T
    ): T {
        val tx = createMockTransaction(dialect, idManager, debug)
        return withThreadLocalTransaction(tx) { block(tx) }
    }

    private class FakeJsonBColumnType(
        override val usesBinaryFormat: Boolean = true,
        override val needsBinaryFormatCast: Boolean = true
    ) : ColumnType<String>(), JsonColumnMarker {
        override fun sqlType(): String = "JSONB"
        override fun valueFromDB(value: Any): String = value.toString()
        override fun clone(): IColumnType<String> =
            FakeJsonBColumnType(usesBinaryFormat, needsBinaryFormatCast).also { it.nullable = nullable }
    }

    private class NoCloneIntColumnType : ColumnType<Int>() {
        override fun sqlType(): String = "INT"
        override fun valueFromDB(value: Any): Int = value.toString().toInt()
    }

    private class PairCompositeColumn(
        c1: Column<Int>,
        c2: Column<String>
    ) : BiCompositeColumn<Int, String, Pair<Int, String>>(
        column1 = c1,
        column2 = c2,
        transformFromValue = { pair -> pair.first to pair.second },
        transformToValue = { a, b -> (a as Int) to (b as String) }
    )

    private object Users : IntIdTable("users") {
        val name = varchar("name", 64)
        val age = integer("age")
        val amount = decimal("amount", 10, 2)
        val jsonbCol = registerColumn<String>("payload", FakeJsonBColumnType())
        val transformedJsonb = registerColumn<String>("wrapped_payload", FakeJsonBColumnType())
            .transform(wrap = { it.uppercase() }, unwrap = { it.lowercase() })
        val nonNullDesc = text("desc").nullable()
            .nonNullTransform(wrap = { it ?: "default-desc" }, unwrap = { it.ifEmpty { null } })
        val comp = registerCompositeColumn(
            PairCompositeColumn(
                Column(this, "c1", IntegerColumnType()),
                Column(this, "c2", VarCharColumnType(16))
            )
        ).nullable()
    }

    private object Orders : IntIdTable("orders") {
        val userId = reference("user_id", Users)
        val code = varchar("code", 16)
    }

    private object CompositePkTable : Table("comp_pk") {
        val k1 = integer("k1")
        val k2 = varchar("k2", 16)
        val v = integer("v")
        override val primaryKey = PrimaryKey(k1, k2)
    }

    private object CompIdTbl : CompositeIdTable("comp_id_tbl") {
        val a = integer("a").entityId()
        val b = varchar("b", 16).entityId()
        val label = varchar("label", 32)
        override val primaryKey = PrimaryKey(a, b)
    }

    private object OrgTable : Table("org") {
        val url = varchar("url", 128)
    }

    private class PendingIntId(table: IdTable<Int>) : EntityID<Int>(table, null)

    private class DummyQuery(override val set: FieldSet) : AbstractQuery<DummyQuery>(listOf(Users)) {
        override fun arguments(): List<List<Pair<IColumnType<*>, Any?>>> = emptyList()
    }

    private class DummyStatement(private val sqlText: String) : Statement<ResultApi>(StatementType.SELECT, emptyList()) {
        override fun prepareSQL(transaction: Transaction, prepared: Boolean): String = sqlText
        override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> = emptyList()
    }

    private enum class Color { RED, GREEN }
    private enum class Shape { CIRCLE, SQUARE }

    // --- P3-H1: BigDecimal/BigInteger digit bounds ---

    @Test
    fun testBigDecimalAndBigIntegerDigitBounds() {
        assertFailsWith<ArithmeticException> { BigInteger.tenPow(100_000) }
        assertEquals(100_000, BigInteger.tenPow(99_999).decimalDigitCount())

        val fiftyKPlus = BigInteger.parse("1" + "0".repeat(50_000))
        assertFailsWith<ArithmeticException> { fiftyKPlus * fiftyKPlus }
        assertFailsWith<ArithmeticException> { BigDecimal(fiftyKPlus, 0) * BigDecimal(fiftyKPlus, 0) }

        // divideExact rejects when num digits + extraScale exceeds MAX_DECIMAL_DIGITS
        val hundredK = BigDecimal("9".repeat(100_000))
        assertFailsWith<ArithmeticException> { hundredK.divide(BigDecimal("2"), MathContext.UNLIMITED) }
    }

    // --- P3-H2: Bounded limb stripping in BigDecimal.divide(mc) ---

    @Test
    fun testBigDecimalDivideStripsTrailingZeroLimbs() {
        val res = BigDecimal.ONE.divide(BigDecimal.ONE, MathContext(100_000, RoundingMode.HALF_UP))
        assertEquals(BigDecimal.ONE, res)

        // Respects preferredScale when dividend has explicit fractional zeros
        val withScale = BigDecimal("1." + "0".repeat(25)).divide(BigDecimal.ONE, MathContext(50, RoundingMode.HALF_UP))
        assertEquals(25, withScale.scale())
        assertEquals(0, withScale.compareTo(BigDecimal.ONE))
    }

    // --- P3-H6: Large downward scale shifts ---

    @Test
    fun testBigDecimalDownwardScaleShifts() {
        val tiny = BigDecimal("1e-200000")
        assertEquals(BigDecimal("0.00"), tiny.setScale(2, RoundingMode.HALF_UP))
        assertEquals(BigDecimal("0.01"), tiny.setScale(2, RoundingMode.UP))
        assertEquals(BigDecimal("0.01"), tiny.setScale(2, RoundingMode.CEILING))
        assertEquals(BigDecimal("0.00"), tiny.setScale(2, RoundingMode.FLOOR))
        assertFailsWith<ArithmeticException> { tiny.setScale(2, RoundingMode.UNNECESSARY) }

        val negTiny = BigDecimal("-1e-200000")
        assertEquals(BigDecimal("0.00"), negTiny.setScale(2, RoundingMode.CEILING))
        assertEquals(BigDecimal("-0.01"), negTiny.setScale(2, RoundingMode.FLOOR))

        assertEquals(BigDecimal(BigInteger.ZERO, Int.MIN_VALUE), BigDecimal.ONE.setScale(Int.MIN_VALUE, RoundingMode.DOWN))

        val exactFive = BigDecimal("5." + "0".repeat(120_000))
        assertEquals(5L, exactFive.toLong())
        assertEquals(BigDecimal("5"), exactFive.setScale(0, RoundingMode.UNNECESSARY))

        val twoAndHalf = BigDecimal("2.5" + "0".repeat(120_000))
        assertEquals(BigDecimal("2"), twoAndHalf.setScale(0, RoundingMode.HALF_EVEN))
        assertEquals(BigDecimal("3"), twoAndHalf.setScale(0, RoundingMode.HALF_UP))
        assertEquals(BigDecimal("2"), twoAndHalf.setScale(0, RoundingMode.HALF_DOWN))

        val rounded = BigDecimal("1" + "2".repeat(120_000)).round(MathContext(3, RoundingMode.HALF_UP))
        assertEquals(BigDecimal(BigInteger.valueOf(122), -119_998), rounded)

        assertEquals(BigDecimal("0.00"), tiny.divide(BigDecimal("2"), 2, RoundingMode.HALF_UP))
        assertEquals(BigDecimal("0.01"), tiny.divide(BigDecimal("2"), 2, RoundingMode.UP))
    }

    // --- P3-M1: Aligned MSB-to-LSB compareTo & divide(mc) ---

    @Test
    fun testBigDecimalLargeScaleGapCompareAndDivide() {
        val onePadded = BigDecimal("1." + "0".repeat(120_000))
        val oneSlightlyMore = BigDecimal("1." + "0".repeat(119_999) + "1")
        assertEquals(0, BigDecimal.ONE.compareTo(onePadded))
        assertEquals(0, onePadded.compareTo(BigDecimal.ONE))
        assertTrue(BigDecimal.ONE < oneSlightlyMore)
        assertTrue(oneSlightlyMore > BigDecimal.ONE)
        assertTrue(-BigDecimal.ONE > -oneSlightlyMore)

        val quotient = BigDecimal.ONE.divide(onePadded, MathContext(5, RoundingMode.HALF_UP))
        assertEquals(BigDecimal.ONE, quotient)
    }

    // --- P3-M2: Canonical Double/Float formatting parity ---

    @Test
    fun testBigDecimalFloatingPointCanonicalization() {
        assertEquals(-6, BigDecimal(1.0e7).scale())
        assertEquals(BigDecimal("1.0E7"), BigDecimal(1.0e7))
        assertEquals(BigDecimal("1.0E7"), BigDecimal.valueOf(1.0e7))
        assertEquals(1, BigDecimal(1.0e6).scale())
        assertEquals(BigDecimal("1000000.0"), BigDecimal(1.0e6))
        assertEquals(3, BigDecimal(1.0e-3).scale())
        assertEquals(BigDecimal("0.001"), BigDecimal(1.0e-3))
        assertEquals(5, BigDecimal(1.0e-4).scale())
        assertEquals(BigDecimal("1.0E-4"), BigDecimal(1.0e-4))
        assertEquals(1, BigDecimal(0.0).scale())
        assertEquals(1, BigDecimal(-0.0).scale())
        assertEquals(-6, 1.0e7f.toBigDecimal().scale())
        assertFailsWith<NumberFormatException> { BigDecimal(Double.NaN) }
        assertFailsWith<NumberFormatException> { BigDecimal(Double.POSITIVE_INFINITY) }
    }

    // --- P3-H3: COLLATE validation ---

    @Test
    fun testCollateRejectsEmptyAndDoubleDash() {
        withDialect(SQLiteDialect()) {
            assertEquals("VARCHAR(32) COLLATE NOCASE", VarCharColumnType(32, "NOCASE").sqlType())
            assertFailsWith<IllegalArgumentException> { VarCharColumnType(32, "NOCASE--").sqlType() }
            assertFailsWith<IllegalArgumentException> { VarCharColumnType(32, "").sqlType() }
            assertFailsWith<IllegalArgumentException> { VarCharColumnType(32, "a-b").sqlType() }
            assertFailsWith<IllegalArgumentException> { VarCharColumnType(32, "a.b").sqlType() }
        }
        withDialect(PostgreSQLDialect()) {
            assertFailsWith<IllegalArgumentException> { VarCharColumnType(32, "").sqlType() }
            assertEquals("VARCHAR(32) COLLATE \"en_US.utf8\"", VarCharColumnType(32, "en_US.utf8").sqlType())
        }
    }

    // --- P3-H4 & P3-H32 & P3-L53: appendForJsonBCast & ColumnWithTransform unwrap ---

    @Test
    fun testAppendForJsonBCastAndTransformUnwrap() {
        withMockTransaction(SQLiteDialect()) {
            val aliasExpr = Users.jsonbCol.alias("x")
            assertEquals(
                "JSON(users.payload) x",
                QueryBuilder(false).apply { appendForJsonBCast(aliasExpr) }.toString()
            )
            val alreadyCastAlias = CastToJson(Users.jsonbCol, Users.jsonbCol.columnType).alias("y")
            assertEquals(
                "JSON(users.payload) y",
                QueryBuilder(false).apply { appendForJsonBCast(alreadyCastAlias) }.toString()
            )
            val plainAlias = ExpressionAlias(Users.jsonbCol, "z")
            assertEquals(
                "JSON(users.payload) z",
                QueryBuilder(false).apply { appendForJsonBCast(plainAlias) }.toString()
            )

            // P3-H32: ColumnWithTransform wrapping JsonColumnMarker
            assertTrue(Users.transformedJsonb.isJsonBColumnForCasting())
            assertEquals(
                "JSON(users.wrapped_payload)",
                QueryBuilder(false).apply { appendForJsonBCast(Users.transformedJsonb) }.toString()
            )
            assertEquals(
                "JSON(users.wrapped_payload) wp",
                QueryBuilder(false).apply { appendForJsonBCast(Users.transformedJsonb.alias("wp")) }.toString()
            )
        }
    }

    // --- P3-H5: BooleanColumnType BigDecimal/BigInteger before Number ---

    @Test
    fun testBooleanColumnTypeBigDecimalAndBigInteger() {
        val boolType = BooleanColumnType()
        assertTrue(boolType.valueFromDB(BigDecimal("0.5")))
        assertFalse(boolType.valueFromDB(BigDecimal("0.0")))
        assertTrue(boolType.valueFromDB(BigInteger.TWO.pow(64)))
        assertFalse(boolType.valueFromDB(BigInteger.ZERO))
    }

    // --- P3-M3: Alias quoting outside transactions & QueryAlias dot separation ---

    @Test
    fun testAliasQuotingAndQueryAliasDotSeparation() {
        // Outside transaction: fallback-quoted & NUL rejected
        withDialect(PostgreSQLDialect()) {
            val aliased = intLiteral(1).alias("select")
            assertEquals("1 \"select\"", QueryBuilder(false).append(aliased).toString())
            val injected = intLiteral(1).alias("a\" ; DROP TABLE x; --")
            assertEquals("1 \"a\"\" ; DROP TABLE x; --\"", QueryBuilder(false).append(injected).toString())
            assertFailsWith<IllegalArgumentException> {
                QueryBuilder(false).append(intLiteral(1).alias("bad\u0000alias"))
            }
        }
        withDialect(MysqlDialect()) {
            assertEquals("1 `a``b`", QueryBuilder(false).append(intLiteral(1).alias("a`b")).toString())
        }

        // QueryAlias quotes alias and member alias separately (no dot-splitting)
        withMockTransaction(PostgreSQLDialect()) {
            val innerAlias = Users.age.alias("a.b")
            val q = DummyQuery(Slice(Users, listOf(innerAlias))).alias("q.1")
            val projected = q[innerAlias]
            assertEquals("\"q.1\".\"a.b\"", QueryBuilder(false).append(projected).toString())
            assertEquals("\"q.1\".\"a.b\"", QueryBuilder(false).append(q.aliasedFields.single()).toString())
        }
    }

    // --- P3-M4: replaceQualifiedPrefixOutsideLiterals & CheckConstraint.from ---

    @Test
    fun testReplaceQualifiedPrefixOutsideLiteralsAndCheckConstraint() {
        assertEquals("org.url = 'x'", replaceQualifiedPrefixOutsideLiterals("org.url = 'x'", ""))

        withMockTransaction(PostgreSQLDialect()) {
            val cc = CheckConstraint.from(OrgTable, "chk_url", OrgTable.url neq "example.org.uk")
            assertEquals("url <> 'example.org.uk'", cc.checkOp)

            // Escaped strings, PG E'...', quoted idents, comments, identifier boundaries
            val sql = "t.a = 't.b''t.c' AND E'it\\'s t.d' = 'x' AND \"t.e\" = 1 AND other_t.f = 2 -- t.g\n/* t.h /* t.i */ t.j */ AND t.k = 3"
            val replaced = replaceQualifiedPrefixOutsideLiterals(sql, "t", "T.")
            assertEquals(
                "T.a = 't.b''t.c' AND E'it\\'s t.d' = 'x' AND \"t.e\" = 1 AND other_t.f = 2 -- t.g\n/* t.h /* t.i */ t.j */ AND T.k = 3",
                replaced
            )

            // Quoted qualifier matches itself, not other quoted identifiers
            assertEquals(
                "T.a AND \"my_t.b\" AND [my_t].c",
                replaceQualifiedPrefixOutsideLiterals("\"my_t\".a AND \"my_t.b\" AND [my_t].c", "\"my_t\"", "T.")
            )
        }
        withDialect(MysqlDialect()) {
            val sql = "t.a = 'it\\'s t.b' AND `t`.c = 1 AND `t.d` = 2"
            assertEquals(
                "a = 'it\\'s t.b' AND `t`.c = 1 AND `t.d` = 2",
                replaceQualifiedPrefixOutsideLiterals(sql, "t")
            )
            assertEquals(
                "t.a = 'x' AND c = 1 AND `t.d` = 2",
                replaceQualifiedPrefixOutsideLiterals("t.a = 'x' AND `t`.c = 1 AND `t.d` = 2", "`t`")
            )
        }
        withDialect(SQLServerDialect()) {
            assertEquals(
                "T.a AND [t.b] = 1",
                replaceQualifiedPrefixOutsideLiterals("[t].a AND [t.b] = 1", "[t]", "T.")
            )
        }
    }

    // --- P3-M5: DurationColumnType.valueFromDB ---

    @Test
    fun testDurationColumnTypeValueFromDbValidation() {
        val durType = object : DurationColumnType<Duration>() {
            override fun toDuration(value: Duration): Duration = value
            override fun fromDuration(value: Duration): Duration = value
        }
        assertEquals(5.seconds, durType.valueFromDB(BigDecimal("5000000000.0")))
        assertEquals(42.nanoseconds, durType.valueFromDB(42.0))
        assertEquals(Duration.INFINITE, durType.valueFromDB(BigInteger.valueOf(Long.MAX_VALUE)))
        assertEquals(-Duration.INFINITE, durType.valueFromDB(BigDecimal(Long.MIN_VALUE)))

        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(BigDecimal("1e100")) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(BigDecimal("1.5")) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(BigInteger.TWO.pow(64)) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(1e30) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(1.5) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(Float.NaN) }
        assertFailsWith<IllegalArgumentException> { durType.valueFromDB(1.5f) }
    }

    // --- P3-M6: ULongColumnType.valueFromDB ---

    @Test
    fun testULongColumnTypeValueFromDbValidation() {
        val ul = ULongColumnType()
        assertEquals(42uL, ul.valueFromDB(42.0))
        assertEquals(42uL, ul.valueFromDB(42.0f))
        assertEquals(0uL, ul.valueFromDB(-0.0))
        assertEquals(ULong.MAX_VALUE, ul.valueFromDB(BigDecimal("18446744073709551615.0")))

        assertFailsWith<IllegalStateException> { ul.valueFromDB(1.5) }
        assertFailsWith<IllegalStateException> { ul.valueFromDB(1.5f) }
        assertFailsWith<IllegalStateException> { ul.valueFromDB(1e30) }
        assertFailsWith<IllegalStateException> { ul.valueFromDB(Double.NaN) }
        val hugeErr = assertFailsWith<IllegalStateException> { ul.valueFromDB(BigDecimal("1e1000000")) }
        assertTrue(hugeErr.message!!.contains("out of range", ignoreCase = true))
        val fracErr = assertFailsWith<IllegalStateException> { ul.valueFromDB(BigDecimal("1e-200000")) }
        assertTrue(fracErr.message!!.contains("Non-integral", ignoreCase = true))
    }

    // --- P3-M7: ClonedColumnType, AutoIncColumnType.clone(), BinaryLiteralColumnType.clone() ---

    @Test
    fun testColumnTypeCloning() {
        val raw = NoCloneIntColumnType()
        val auto = AutoIncColumnType(raw, null, "t_id_seq")
        val autoClone = auto.clone()
        autoClone.nullable = true
        assertFalse(auto.nullable)
        assertTrue(autoClone.isAutoInc)

        val cloned = raw.clone()
        val initialHash = cloned.hashCode()
        raw.nullable = true
        assertEquals(initialHash, cloned.hashCode())
        assertFalse(cloned.nullable)

        withDialect(PostgreSQLDialect()) {
            val bin = BinaryLiteralColumnType()
            val binClone = bin.clone()
            assertTrue(binClone is BinaryLiteralColumnType)
            assertEquals(bin.nonNullValueToString(byteArrayOf(1, 2)), binClone.nonNullValueToString(byteArrayOf(1, 2)))
            assertTrue(binClone.nonNullValueToString(byteArrayOf(1, 2)).endsWith("::bytea"))
        }
    }

    // --- P3-M8: DecimalColumnType & BooleanColumnType non-shared instances ---

    @Test
    fun testDecimalAndBooleanInstanceFreshAndValidPrecision() {
        val d1 = DecimalColumnType.INSTANCE
        val d2 = DecimalColumnType.INSTANCE
        assertEquals(38, d1.precision)
        assertEquals(20, d1.scale)
        assertNotSame(d1, d2)
        d1.nullable = true
        assertFalse(d2.nullable)

        val resolved = resolveColumnType(BigDecimal::class) as DecimalColumnType
        assertEquals(38, resolved.precision)
        assertEquals(20, resolved.scale)

        val b1 = BooleanColumnType.INSTANCE
        val b2 = BooleanColumnType.INSTANCE
        assertNotSame(b1, b2)
        b1.nullable = true
        assertFalse(b2.nullable)
    }

    // --- P3-M9: ArrayColumnType null sublists & dimension/cardinality validation ---

    @Test
    fun testArrayColumnTypeNullSublistsAndValidation() {
        assertFailsWith<IllegalArgumentException> { ArrayColumnType<Int, List<Int>>(IntegerColumnType(), dimensions = 0) }
        assertFailsWith<IllegalArgumentException> { ArrayColumnType<Int, List<Int>>(IntegerColumnType(), dimensions = -2) }
        assertFailsWith<IllegalArgumentException> { ArrayColumnType<Int, List<Int>>(IntegerColumnType(), listOf(0)) }
        assertFailsWith<IllegalArgumentException> { ArrayColumnType<Int, List<Int>>(IntegerColumnType(), listOf(2, -1), dimensions = 2) }

        val arr2d = ArrayColumnType<Int?, List<List<Int?>?>>(IntegerColumnType(), dimensions = 2)
        val input: List<List<Int?>?> = listOf(listOf(1, null), null)
        withDialect(PostgreSQLDialect()) {
            assertEquals("ARRAY[[1,null],null]", arr2d.nonNullValueToString(input))
            assertEquals("ARRAY[[1,null],null]", arr2d.nonNullValueAsDefaultString(input))
        }
        val toDb = arr2d.notNullValueToDB(input) as Array<*>
        assertEquals(2, toDb.size)
        assertNull(toDb[1])
        val fromDb = arr2d.valueFromDB(arrayOf<Any?>(arrayOf<Any?>(1, null), null))
        assertEquals(input, fromDb)
    }

    // --- P3-M10: CaseWhen / Case / ValueCaseWhen ---

    @Test
    fun testCaseWhenLiteralAndResultTypeReuse() {
        withMockTransaction(PostgreSQLDialect()) {
            val expr = case()
                .When(Users.age greater 18, "adult")
                .When(Users.age greater 13, "teenager")
                .Else("child")
            val sql = QueryBuilder(false).append(expr).toString()
            assertEquals(
                "CASE WHEN users.age > 18 THEN 'adult' WHEN users.age > 13 THEN 'teenager' ELSE 'child' END",
                sql
            )

            val customType = VarCharColumnType(10)
            val valueCase = case(Users.age)
                .When(1, "one", customType)
                .When(2, "two")
            val secondParam = valueCase.cases[1].second as QueryParameter<*>
            assertSame(customType, secondParam.columnType)
        }
    }

    // --- P3-M11: ModOp with EntityID preserves referencing column ---

    @Test
    fun testModOpEntityIdPreservesReferencingColumn() {
        withMockTransaction(PostgreSQLDialect()) {
            assertEquals("(orders.user_id % 2)", QueryBuilder(false).append(Orders.userId % 2).toString())
            assertEquals("(10 % orders.user_id)", QueryBuilder(false).append(intLiteral(10) % Orders.userId).toString())
        }
        withMockTransaction(OracleDialect()) {
            assertEquals("MOD(orders.user_id, 2)", QueryBuilder(false).append(Orders.userId % 2).toString())
        }
    }

    // --- P3-M12 & P3-L5: MultipleInListOp validation & OpBoolean ---

    @Test
    fun testInListValidationAndOpBoolean() {
        assertFailsWith<IllegalArgumentException> { MultipleInListOp(emptyList(), listOf(emptyList<Any?>())) }

        val opTooShort = MultipleInListOp(listOf(Orders.userId, Orders.code), listOf(listOf(1)))
        val opTooLong = MultipleInListOp(listOf(Orders.userId, Orders.code), listOf(listOf(1, "a", "extra")))

        withMockTransaction(PostgreSQLDialect()) {
            assertFailsWith<IllegalArgumentException> { QueryBuilder(false).append(opTooShort) }
            assertFailsWith<IllegalArgumentException> { QueryBuilder(false).append(opTooLong) }
        }
        withMockTransaction(SQLServerDialect()) {
            assertFailsWith<IllegalArgumentException> { QueryBuilder(false).append(opTooShort) }
            assertFailsWith<IllegalArgumentException> { QueryBuilder(false).append(opTooLong) }
        }

        // P3-L5: OpBoolean for CASE result type inference
        val singleIn: Op<Boolean> = SingleValueInListOp(Users.age, listOf(1, 2))
        val tableIn: Op<Boolean> = InTableOp(Users.age, Users)
        assertTrue(singleIn is Op.OpBoolean)
        assertTrue(tableIn is Op.OpBoolean)
    }

    // --- P3-M13: ResultRow ---

    @Test
    fun testResultRowSemanticsAndCache() {
        // CompositeColumn & CompositeIdTable.id in hasValue / getOrNull
        val compRow = ResultRow.createAndFillValues(mapOf(Users.comp.getRealColumns()[0] to 10, Users.comp.getRealColumns()[1] to "hi"))
        assertTrue(compRow.hasValue(Users.comp))
        assertEquals(10 to "hi", compRow.getOrNull(Users.comp))

        val partialCompRow = ResultRow.createAndFillValues(mapOf(Users.comp.getRealColumns()[0] to 10))
        assertFalse(partialCompRow.hasValue(Users.comp))
        assertNull(partialCompRow.getOrNull(Users.comp))

        val idRow = ResultRow.createAndFillValues(mapOf(CompIdTbl.a to 1, CompIdTbl.b to "k"))
        assertTrue(idRow.hasValue(CompIdTbl.id))
        val cid = idRow.getOrNull(CompIdTbl.id)
        assertNotNull(cid)
        assertEquals(1, cid.value[CompIdTbl.a].value)
        assertEquals("k", cid.value[CompIdTbl.b].value)

        val partialIdRow = ResultRow.createAndFillValues(mapOf(CompIdTbl.a to 1))
        assertFalse(partialIdRow.hasValue(CompIdTbl.id))
        assertNull(partialIdRow.getOrNull(CompIdTbl.id))

        val nullIdRow = ResultRow.createAndFillValues(mapOf(CompIdTbl.a to 1, CompIdTbl.b to null))
        assertTrue(nullIdRow.hasValue(CompIdTbl.id))
        assertNull(nullIdRow.getOrNull(CompIdTbl.id))

        // Alias delegate hasValue/getOrNull and cache invalidation on set
        val nameAlias = Users.name.alias("u_name")
        val aliasRow = ResultRow.createAndFillValues(mapOf(nameAlias to "alice"))
        assertTrue(aliasRow.hasValue(Users.name))
        assertEquals("alice", aliasRow.getOrNull(Users.name))
        assertEquals("alice", aliasRow[nameAlias])
        aliasRow[Users.name] = "bob"
        assertEquals("bob", aliasRow[nameAlias])
        assertEquals("bob", aliasRow[Users.name])
        aliasRow[nameAlias] = "carol"
        assertEquals("carol", aliasRow[Users.name])

        // rawToColumnValue check order: NotInitializedValue before NonNullableColumnWithTransform; alias unwrap before null
        val uninitRow = ResultRow.createAndFillValues(mapOf(Users.nonNullDesc to ResultRow.NotInitializedValue))
        val err = assertFailsWith<IllegalStateException> { uninitRow[Users.nonNullDesc] }
        assertTrue(err.message!!.contains("not initialized"))

        val aliasedTransform = ExpressionAlias(Users.nonNullDesc, "d_alias")
        val nullTransformRow = ResultRow.createAndFillValues(mapOf(aliasedTransform to null))
        assertEquals("default-desc", nullTransformRow[aliasedTransform])

        // Overflow caches null values without recomputing initializer
        var wrapCount = 0
        val countingTransform = NonNullableColumnWithTransform(
            TextColumnType().apply { nullable = true },
            object : ColumnTransformer<String?, String?> {
                override fun wrap(value: String?): String? {
                    wrapCount++
                    return null
                }

                override fun unwrap(value: String?): String? = value
            }
        )
        val countingCol = Column<String?>(Users, Users.name.name, countingTransform)
        val nullRow = ResultRow.createAndFillValues(mapOf(Users.name to null))
        assertNull(nullRow[countingCol])
        assertNull(nullRow[countingCol])
        assertEquals(1, wrapCount)
    }

    // --- P3-M14: Alias.primaryKey composite & Table.equals symmetry ---

    @Test
    fun testAliasCompositePrimaryKeyAndEqualsSymmetry() {
        val aliasedPk = CompositePkTable.alias("cp")
        assertEquals(listOf("k1", "k2"), aliasedPk.primaryKey?.columns?.map { it.name })

        val sameNameTable = Table("cp")
        assertFalse(aliasedPk.equals(sameNameTable))
        assertFalse(sameNameTable.equals(aliasedPk))
    }

    // --- P3-M15: CeilingFunction resolves dialect at render time ---

    @Test
    fun testCeilingFunctionResolvesDialectAtRenderTime() {
        val fn = CeilingFunction(intLiteral(5))
        assertEquals("CEILING(5)", withDialect(PostgreSQLDialect()) { QueryBuilder(false).append(fn).toString() })
        assertEquals("CEIL(5)", withDialect(SQLiteDialect()) { QueryBuilder(false).append(fn).toString() })
        assertEquals("CEIL(5)", withDialect(OracleDialect()) { QueryBuilder(false).append(fn).toString() })
    }

    // --- P3-M16: ExposedSQLException eagerly captures queries ---

    @Test
    fun testExposedSqlExceptionEagerCaptureOutsideTransaction() {
        val stmt = object : Statement<ResultApi>(StatementType.SELECT, emptyList()) {
            override fun prepareSQL(transaction: Transaction, prepared: Boolean): String =
                QueryBuilder(prepared).apply {
                    append("SELECT ", Users.name, " FROM ", transaction.identity(Users), " WHERE ", Users.age, " = ")
                    registerArgument(Users.age, 42)
                }.toString()

            override fun arguments(): Iterable<Iterable<Pair<IColumnType<*>, Any?>>> =
                listOf(listOf(Users.age.columnType to 42))
        }
        val ctx = StatementContext(stmt, listOf(Users.age.columnType to 42))

        val exDebug = withMockTransaction(PostgreSQLDialect(), debug = true) { tx ->
            ExposedSQLException(SqlException("boom"), listOf(ctx), tx)
        }
        // Called completely outside any transaction
        assertEquals(listOf("SELECT users.\"name\" FROM users WHERE users.age = 42"), exDebug.causedByQueries())

        val txNoThreadLocal = createMockTransaction(PostgreSQLDialect(), debug = false)
        val exNoTl = ExposedSQLException(SqlException("boom"), listOf(ctx), txNoThreadLocal)
        assertEquals(listOf("SELECT users.\"name\" FROM users WHERE users.age = ?"), exNoTl.causedByQueries())
    }

    // --- P3-M17: SchemaUtilityApi ---

    @Test
    fun testSchemaUtilityApiFixes() {
        val helper = object : SchemaUtilityApi() {
            fun ddlWithoutSeq(table: Table, seq: Sequence?) = tableDdlWithoutExistingSequence(table, seq)
            fun filterChecks(existing: Map<Table, List<CheckConstraint>>, vararg tables: Table) =
                existing.filterAndLogMissingAndUnmappedCheckConstraints(false, *tables)
            fun missingCols(table: Table, cols: List<ColumnMetadata>) =
                table.mapMissingColumnStatementsTo(mutableListOf(), cols, null, true) { _, _ -> false }
        }

        // Exact sequence identifier match (case-insensitive, not substring)
        val seqTable = object : Table("seq_tbl") {
            val id = integer("id").autoIncrement("seq_users")
            override val primaryKey = PrimaryKey(id)
        }
        withMockTransaction(PostgreSQLDialect()) {
            val (createKeep, _) = helper.ddlWithoutSeq(seqTable, Sequence("seq"))
            assertTrue(createKeep.any { it.startsWith("CREATE SEQUENCE") && it.contains("seq_users") })

            val (createDrop, _) = helper.ddlWithoutSeq(seqTable, Sequence("SEQ_USERS"))
            assertFalse(createDrop.any { it.startsWith("CREATE SEQUENCE") })
        }

        // filterAndLogMissingAndUnmappedCheckConstraints on empty map still reports mapped checks
        val chkTable = object : Table("chk_tbl") {
            val x = integer("x").check("  chk_x  ") { it greater 0 }
        }
        withMockTransaction(PostgreSQLDialect()) {
            val (missing, unmapped) = helper.filterChecks(emptyMap(), chkTable)
            assertEquals(1, missing.size)
            assertEquals("chk_x", missing.single().checkName)
            assertTrue(unmapped.isEmpty())
        }

        // PG escaped default strings & array defaults with nulls/nesting; MySQL BigDecimal scale rounding
        val pgDefaults = object : Table("pg_def") {
            val label = varchar("label", 32).default("it's")
            val tags = registerColumn<List<String?>>("tags", ArrayColumnType<String?, List<String?>>(TextColumnType()))
                .default(listOf("a'b", null))
        }
        withMockTransaction(PostgreSQLDialect()) {
            val diffs = helper.missingCols(
                pgDefaults,
                listOf(
                    ColumnMetadata("label", 0, "VARCHAR(32)", false, 32, null, false, "'it''s'::character varying"),
                    ColumnMetadata("tags", 0, "TEXT[]", false, null, null, false, "ARRAY['a''b'::text, NULL]")
                )
            )
            assertTrue(diffs.isEmpty(), "Expected no diffs, got: $diffs")
        }

        val mysqlDefaults = object : Table("my_def") {
            val price = decimal("price", 10, 2).default(BigDecimal("1.234"))
        }
        withMockTransaction(MysqlDialect()) {
            val diffs = helper.missingCols(
                mysqlDefaults,
                listOf(ColumnMetadata("price", 0, "DECIMAL(10, 2)", false, 10, 2, false, "1.23"))
            )
            assertTrue(diffs.isEmpty(), "Expected no diffs, got: $diffs")
        }
    }

    // --- P3-M18: IntVectorColumnType & FloatVectorColumnType ---

    @Test
    fun testVectorColumnTypesEndiannessLengthAndArrayElements() {
        val iv = IntVectorColumnType(2, VectorFormat.INT8)
        val fv = FloatVectorColumnType(2, VectorFormat.FLOAT32)

        assertFailsWith<IllegalArgumentException> { iv.valueFromDB(byteArrayOf(1, 2, 3)) }
        assertFailsWith<IllegalArgumentException> { fv.valueFromDB(byteArrayOf(1, 2, 3)) }

        // Little-endian 4-byte Int encoding matches FloatVectorColumnType
        val captured = mutableListOf<Any>()
        val stubStmt = object : PreparedStatementApi {
            override fun set(index: Int, value: Any, columnType: IColumnType<*>) { captured.add(value) }
            override fun setNull(index: Int, columnType: IColumnType<*>) {}
            override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {}
            override fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>) {}
        }
        withDialect(MysqlDialect()) {
            iv.setParameter(stubStmt, 1, intArrayOf(0x01020304, -1))
        }
        val bytes = captured.single() as ByteArray
        assertContentEquals(byteArrayOf(4, 3, 2, 1, -1, -1, -1, -1), bytes)
        assertContentEquals(intArrayOf(0x01020304, -1), iv.valueFromDB(bytes))

        // Array<*> conversion via asNumericOrNull()
        assertContentEquals(floatArrayOf(1.5f, 2.0f), fv.valueFromDB(arrayOf<Any>(1.5, BigDecimal("2.0"))))
        assertContentEquals(intArrayOf(3, 4), iv.valueFromDB(arrayOf<Any>(3L, BigInteger.valueOf(4))))
        assertFailsWith<IllegalStateException> { fv.valueFromDB(arrayOf<Any>("bad")) }
        assertFailsWith<IllegalStateException> { iv.valueFromDB(arrayOf<Any>("bad")) }
    }

    // --- P3-M30 & P3-M31: escapeSqlStringLiteral & Column.descriptionDdl(includeNullability) ---

    @Test
    fun testEscapeSqlStringLiteralAndDescriptionDdlNullability() {
        withDialect(MysqlDialect()) {
            assertEquals("a''b\\\\c\\rd\\ne\\Zf", escapeSqlStringLiteral("a'b\\c\rd\ne\u001af"))
            assertFailsWith<IllegalArgumentException> { escapeSqlStringLiteral("bad\u0000str") }
        }
        withDialect(MariaDBDialect()) {
            assertEquals("a\\Zb", escapeSqlStringLiteral("a\u001ab"))
        }
        withDialect(PostgreSQLDialect()) {
            assertEquals("a''b\\c\nd", escapeSqlStringLiteral("a'b\\c\nd"))
            assertFailsWith<IllegalArgumentException> { escapeSqlStringLiteral("bad\u0000str") }
        }

        withMockTransaction(MysqlDialect()) {
            val commented = object : Table("c_tbl") {
                val col = varchar("col", 16).comment("a'b\nc\u001a")
            }
            val ddl = commented.col.descriptionDdl()
            assertTrue(ddl.contains("COMMENT 'a''b\\nc\\Z'"), "Unexpected DDL: $ddl")
            assertTrue(ddl.contains("NOT NULL"))

            val noNull = commented.col.descriptionDdl(includeNullability = false)
            assertFalse(noNull.contains("NOT NULL"), "Unexpected DDL: $noNull")
        }
    }

    // --- P3-M65 & P3-L7: EntityID & CompositeID ---

    @Test
    fun testEntityIdAndCompositeIdEqualityAndValidation() {
        val p1 = PendingIntId(Users)
        val p2 = PendingIntId(Users)
        assertEquals(p1, p1)
        assertNotEquals(p1, p2)
        assertNotEquals<EntityID<Int>>(p1, EntityID(1, Users))
        assertNotEquals<EntityID<Int>>(EntityID(1, Users), p1)
        assertEquals(EntityID(1, Users), EntityID(1, Users))

        val cid = CompositeID { it[CompIdTbl.a] = 1 }
        val eid = EntityID(cid, CompIdTbl)
        assertFalse(cid.equals(eid))
        assertFalse(eid.equals(cid))

        assertFailsWith<IllegalStateException> { cid[CompIdTbl.b] }
    }

    // --- P3-L1, P3-L2, P3-L3, P3-L4, P3-L6 ---

    @Test
    fun testTablePrimaryKeyJoinDivideOpAndCheckTrimming() {
        // P3-L1
        assertNull(Table("\"a.b\"").schemaName)
        assertEquals("\"a\"", Table("\"a\".\"b\"").schemaName)
        assertNull(Table("\"").schemaName)
        val overrideName = object : Table("placeholder") {
            override val tableName: String = "my_schema.my_table"
        }
        assertEquals("my_schema", overrideName.schemaName)

        // P3-L2
        assertFailsWith<IllegalArgumentException> {
            val t = object : Table("empty_pk") {
                override val primaryKey = PrimaryKey(emptyArray())
            }
            t.primaryKey
        }

        // P3-L3
        val nested = Users.innerJoin(Orders, { Users.id }, { Orders.userId })
        assertTrue(nested.alreadyInJoin(Users))
        assertTrue(nested.alreadyInJoin(Orders))
        assertFalse(nested.alreadyInJoin(OrgTable))
        val outerJoin = Join(nested).innerJoin(OrgTable, additionalConstraint = { Users.name eq OrgTable.url })
        assertTrue(outerJoin.alreadyInJoin(Users))
        assertTrue(outerJoin.alreadyInJoin(Orders))
        assertTrue(outerJoin.alreadyInJoin(OrgTable))
        val err = assertFailsWith<IllegalArgumentException> {
            Join.JoinPart(JoinType.INNER, OrgTable, emptyList())
        }
        assertTrue(err.message!!.startsWith("Missing join condition on "))
        assertFalse(err.message!!.contains("$$"))

        // P3-L4
        val bigDiv = DivideOp(decimalLiteral(BigDecimal.ONE), decimalLiteral(BigDecimal.ONE), DecimalColumnType(Int.MAX_VALUE, 0))
        val scaled = bigDiv.withScale(4)
        val scaledType = scaled.columnType as DecimalColumnType
        assertEquals(Int.MAX_VALUE, scaledType.precision)
        assertEquals(4, scaledType.scale)

        // P3-L6
        val chk = object : Table("chk_trim") {
            val a = integer("a").check("  c1  ") { it greater 0 }
            val b = integer("b").check("C1") { it greater 0 }
            val c = integer("c").check("   ") { it greater 0 }
            val d = integer("d").check("   ") { it greater 1 }
        }
        withMockTransaction(PostgreSQLDialect()) {
            val constraints = chk.checkConstraints()
            assertEquals(3, constraints.size)
            assertEquals("c1", constraints[0].checkName)
            assertTrue(constraints[1].checkName.startsWith("check_chk_trim_"))
            assertTrue(constraints[2].checkName.startsWith("check_chk_trim_"))
        }
    }

    // --- P3-L8: FloatColumnType / DoubleColumnType non-finite quoting ---

    @Test
    fun testFloatAndDoubleNonFiniteQuoting() {
        val ft = FloatColumnType()
        val dt = DoubleColumnType()
        assertEquals("'NaN'", ft.nonNullValueToString(Float.NaN))
        assertEquals("'Infinity'", ft.nonNullValueToString(Float.POSITIVE_INFINITY))
        assertEquals("'-Infinity'", ft.nonNullValueToString(Float.NEGATIVE_INFINITY))
        assertEquals("'NaN'", dt.nonNullValueToString(Double.NaN))
        assertEquals("'Infinity'", dt.nonNullValueToString(Double.POSITIVE_INFINITY))
        assertEquals("'-Infinity'", dt.nonNullValueToString(Double.NEGATIVE_INFINITY))
        withDialect(PostgreSQLDialect()) {
            assertEquals("'NaN'", ft.nonNullValueAsDefaultString(Float.NaN))
            assertEquals("'-Infinity'", dt.nonNullValueAsDefaultString(Double.NEGATIVE_INFINITY))
        }
    }

    // --- P3-L9: Datetime sub-minute offsets, Oracle FF6, Double epoch millis ---

    @Test
    fun testDatetimeSubMinuteOffsetsOraclePrecisionAndDoubleMillis() {
        val odtCol = object : OffsetDateTimeColumnType<OffsetDateTime>() {
            override fun toOffsetDateTime(value: OffsetDateTime) = value
            override fun fromOffsetDateTime(datetime: OffsetDateTime) = datetime
        }
        val instCol = object : InstantColumnType<Instant>() {
            override fun toInstant(value: Instant) = value
            override fun fromInstant(instant: Instant) = instant
        }
        val ldtCol = object : LocalDateTimeColumnType<LocalDateTime>() {
            override fun toLocalDateTime(value: LocalDateTime) = value
            override fun fromLocalDateTime(value: LocalDateTime) = value
        }
        val ltCol = object : LocalTimeColumnType<LocalTime>() {
            override fun toLocalTime(value: LocalTime) = value
            override fun fromLocalTime(value: LocalTime) = value
        }
        val ldCol = object : LocalDateColumnType<LocalDate>() {
            override fun toLocalDate(value: LocalDate) = value
            override fun fromLocalDate(value: LocalDate) = value
        }

        // Sub-minute offset normalized to UTC
        val subMin = OffsetDateTime.of(LocalDateTime(2026, 1, 1, 12, 0, 30, 123_456_000), UtcOffset(seconds = 3630))
        withDialect(SQLiteDialect()) {
            assertEquals("'2026-01-01 11:00:00.123456Z'", odtCol.nonNullValueToString(subMin))
        }
        withDialect(MysqlDialect()) {
            assertEquals("'2026-01-01 11:00:00.123456+00:00'", odtCol.nonNullValueToString(subMin))
        }
        withDialect(OracleDialect()) {
            assertEquals(
                "TO_TIMESTAMP_TZ('2026-01-01 11:00:00.123456 +00:00', 'YYYY-MM-DD HH24:MI:SS.FF6 TZH:TZM')",
                odtCol.nonNullValueToString(subMin)
            )
            assertEquals(
                "TO_TIMESTAMP('2026-01-01 11:00:00.123456', 'YYYY-MM-DD HH24:MI:SS.FF6')",
                instCol.nonNullValueToString(subMin.toInstant())
            )
            assertEquals(
                "TO_TIMESTAMP('2026-01-01 12:00:30.123456', 'YYYY-MM-DD HH24:MI:SS.FF6')",
                ldtCol.nonNullValueToString(subMin.localDateTime)
            )
            assertEquals(
                "TIMESTAMP '1970-01-01 12:00:30.123456'",
                ltCol.nonNullValueToString(subMin.time)
            )
        }

        // JS Double epoch millis
        val epochMs = 1_700_000_000_000.0
        val expectedInstant = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        assertEquals(expectedInstant, instCol.valueFromDB(epochMs))
        assertEquals(expectedInstant, odtCol.valueFromDB(epochMs)?.toInstant())
        assertEquals(LocalDate(2023, 11, 14), ldCol.valueFromDB(epochMs))
        assertEquals(LocalDateTime(2023, 11, 14, 22, 13, 20), ldtCol.valueFromDB(epochMs))
        assertEquals(LocalTime(22, 13, 20), ltCol.valueFromDB(epochMs))
        assertFailsWith<IllegalArgumentException> { instCol.valueFromDB(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { instCol.valueFromDB(1.5) }
    }

    // --- P3-L10, P3-L11, P3-L12 ---

    @Test
    fun testExpressionHashCodeEnumCharVectorsAndToStringOutsideTx() {
        // P3-L10
        val ceilFn = CeilingFunction(intLiteral(2))
        val pgHash = withDialect(PostgreSQLDialect()) { ceilFn.hashCode() }
        val sqHash = withDialect(SQLiteDialect()) { ceilFn.hashCode() }
        assertNotEquals(pgHash, sqHash)
        withDialect(PostgreSQLDialect()) {
            assertEquals(0, stringParam("a\u0000b").hashCode())
        }

        // P3-L11
        assertEquals('A', CharacterColumnType().valueFromDB(BigDecimal("65")))
        assertEquals('A', CharacterColumnType().valueFromDB(BigInteger.valueOf(65)))

        val enumOrd = EnumerationColumnType(Color::class, Color.entries)
        assertEquals(Color.RED, enumOrd.valueFromDB(Color.RED))
        assertFailsWith<IllegalStateException> { enumOrd.valueFromDB(Shape.CIRCLE) }

        val enumName = EnumerationNameColumnType(Color::class, 16, Color.entries)
        assertEquals(Color.GREEN, enumName.valueFromDB(Color.GREEN))
        assertFailsWith<IllegalStateException> { enumName.valueFromDB(Shape.SQUARE) }

        val customUuid = object : BasicUuidColumnType<String>() {
            override fun valueFromDB(value: Any): String = value.toString()
        }
        withDialect(PostgreSQLDialect()) {
            assertEquals("'a''b'", customUuid.nonNullValueToString("a'b"))
            assertFailsWith<IllegalArgumentException> { customUuid.nonNullValueToString("a\u0000b") }
        }

        assertNull((vectorLiteral(floatArrayOf()).columnType as FloatVectorColumnType).dimensions)
        assertNull((vectorLiteral(intArrayOf()).columnType as IntVectorColumnType).dimensions)
        assertNull(((vectorParam(floatArrayOf()) as QueryParameter<*>).columnType as FloatVectorColumnType).dimensions)
        assertNull(((vectorParam(intArrayOf()) as QueryParameter<*>).columnType as IntVectorColumnType).dimensions)

        val compositeLogger = CompositeSqlLogger()
        val seen = mutableListOf<Int>()
        lateinit var selfRemoving: SqlLogger
        selfRemoving = object : SqlLogger {
            override fun log(context: StatementContext, transaction: Transaction) {
                seen.add(1)
                compositeLogger.removeLogger(selfRemoving)
            }
        }
        compositeLogger.addLogger(selfRemoving)
        compositeLogger.addLogger(object : SqlLogger {
            override fun log(context: StatementContext, transaction: Transaction) {
                seen.add(2)
            }
        })
        withMockTransaction(PostgreSQLDialect()) { tx ->
            compositeLogger.log(StatementContext(DummyStatement("SELECT 1"), emptyList()), tx)
        }
        assertEquals(listOf(1, 2), seen)

        // P3-L12: Sequence & ForeignKeyConstraint toString() outside transaction
        assertEquals("Sequence(identifier=my_seq)", Sequence("my_seq").toString())
        val fk = ForeignKeyConstraint(Users.id, Orders.userId, null, null, null)
        assertTrue(fk.toString().contains("fk_orders_user_id__id"))
    }
}
