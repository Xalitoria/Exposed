package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.statements.BatchDataInconsistentException
import org.jetbrains.exposed.v1.core.statements.MergeStatement
import org.jetbrains.exposed.v1.core.statements.MultiRowValuesInsertStatement
import org.jetbrains.exposed.v1.core.statements.SQLServerBatchInsertStatement
import org.jetbrains.exposed.v1.core.statements.UpsertStatement
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.transactions.TransactionManagerApi
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.ANSI_SQL_2003_KEYWORDS
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.core.vendors.FunctionProvider
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MariaDBDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlMatchMode
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.RedshiftDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.VENDORS_KEYWORDS
import org.jetbrains.exposed.v1.core.vendors.currentDialect
import org.jetbrains.exposed.v1.core.vendors.escapeSingleQuotes
import org.jetbrains.exposed.v1.core.vendors.isInlineCommentDialect
import org.jetbrains.exposed.v1.core.vendors.validateExplainOptions
import org.jetbrains.exposed.v1.core.vendors.validateIndexType
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.exceptions.UnsupportedByDialectException
import kotlin.test.*

@OptIn(InternalApi::class)
class AuditRemediationPass3VendorsTest {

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
        dialectMode: String? = null,
        versionStr: String = "16.0.0",
        fullVersionStr: String = versionStr,
        config: DatabaseConfig = DatabaseConfig(),
        idManager: IdentifierManagerApi = TestIdentifierManager(),
        block: (Transaction) -> T
    ): T {
        val db = object : DatabaseApi(dialect.name.lowercase(), config) {
            override val url: String = "mock://${dialect.name.lowercase()}"
            override val vendor: String = dialect.name.lowercase()
            override val dialect: DatabaseDialect = dialect
            override val dialectMode: String? = dialectMode
            override val version: Version = Version.from(versionStr)
            override val fullVersion: String = fullVersionStr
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

    private object Users : IntIdTable("users") {
        val name = varchar("name", 64)
        val x = integer("x")
        val y = integer("y")
    }

    private object Orders : IntIdTable("orders") {
        val userId = integer("user_id")
        val total = integer("total")
    }

    private class FakeJsonColumnType(
        override val usesBinaryFormat: Boolean,
        private val customSqlType: String = if (usesBinaryFormat) "JSONB" else "JSON"
    ) : ColumnType<String>(), JsonColumnMarker {
        override val needsBinaryFormatCast: Boolean = false
        override fun sqlType(): String = customSqlType
        override fun valueFromDB(value: Any): String = value.toString()
        override fun nonNullValueToString(value: String): String = "'${escapeSqlStringLiteral(value)}'"
    }

    private class FakeDateColumnType : ColumnType<String>(), IDateColumnType {
        override val hasTimePart: Boolean = true
        override fun sqlType(): String = "TIMESTAMP"
        override fun valueFromDB(value: Any): String = value.toString()
    }

    private class RawFunction(private val sql: String) : Function<String>(TextColumnType()) {
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append(sql)
        }
    }

    private class RawDateExpression(private val sql: String) : ExpressionWithColumnType<String>() {
        override val columnType: IColumnType<String> = FakeDateColumnType()
        override fun toQueryBuilder(queryBuilder: QueryBuilder) {
            queryBuilder.append(sql)
        }
    }

    private val identityStringTransformer = object : ColumnTransformer<String, String> {
        override fun wrap(value: String): String = value
        override fun unwrap(value: String): String = value
    }

    private fun countQuestionMarks(sql: String): Int = sql.count { it == '?' }

    @Test
    fun testC3ParenthesizedWhereInUpdateAndDelete() {
        val join = Users.innerJoin(Orders, { Users.x }, { Orders.userId })
        val orWhere = (Users.x eq 1) or (Users.y eq 2)

        withMockTransaction(PostgreSQLDialect()) { tx ->
            val upd = tx.db.dialect.functionProvider.update(join, listOf(Users.name to "a"), null, orWhere, tx)
            assertTrue(upd.endsWith("AND ((users.x = ?) OR (users.y = ?))"), "PG update: $upd")

            val del = tx.db.dialect.functionProvider.delete(false, join, listOf(Users), orWhere, null, tx)
            assertTrue(del.endsWith("AND ((users.x = ?) OR (users.y = ?))"), "PG delete: $del")
        }

        withMockTransaction(SQLServerDialect()) { tx ->
            val upd = tx.db.dialect.functionProvider.update(join, listOf(Users.name to "a"), null, orWhere, tx)
            assertTrue(upd.endsWith("AND ((users.x = ?) OR (users.y = ?))"), "SQLServer update: $upd")

            val del = tx.db.dialect.functionProvider.delete(false, join, listOf(Users), orWhere, null, tx)
            assertTrue(del.endsWith("AND ((users.x = ?) OR (users.y = ?))"), "SQLServer delete: $del")
        }

        withMockTransaction(OracleDialect()) { tx ->
            val upd = tx.db.dialect.functionProvider.update(Users, listOf(Users.name to "a"), 5, orWhere, tx)
            assertTrue(upd.contains("WHERE ((users.x = ?) OR (users.y = ?)) AND ROWNUM <= 5"), "Oracle update: $upd")

            val updNoWhere = tx.db.dialect.functionProvider.update(Users, listOf(Users.name to "a"), 5, null, tx)
            assertTrue(updNoWhere.endsWith("WHERE ROWNUM <= 5"), "Oracle update no where: $updNoWhere")

            val del = tx.db.dialect.functionProvider.delete(false, Users, "(users.x = 1) OR (users.y = 2)", 3, tx)
            assertTrue(del.endsWith("WHERE ((users.x = 1) OR (users.y = 2)) AND ROWNUM <= 3"), "Oracle delete: $del")

            val delNoWhere = tx.db.dialect.functionProvider.delete(false, Users, null, 3, tx)
            assertTrue(delNoWhere.endsWith("WHERE ROWNUM <= 3"), "Oracle delete no where: $delNoWhere")
        }
    }

    @Test
    fun testH9UpsertQueryParameterLiteralSafeReplaceAndEmptyInsert() {
        val simpleTable = object : Table("users") {
            val id = integer("id")
            val name = varchar("name", 64)
            override val primaryKey = PrimaryKey(id)
        }
        val seqOnlyTable = object : Table("seq_only") {
            val id = integer("id").autoIncrement("seq_only_id_seq")
            override val primaryKey = PrimaryKey(id)
        }
        val autoOnlyTable = object : Table("auto_only") {
            val id = integer("id").autoIncrement()
            override val primaryKey = PrimaryKey(id)
        }

        for (dialect in listOf(H2Dialect(), SQLServerDialect(), OracleDialect())) {
            withMockTransaction(dialect, versionStr = "2.2.224") { tx ->
                // QueryParameter in onUpdate must match bind arg count
                val stmt = UpsertStatement<Long>(simpleTable, simpleTable.id, onUpdateExclude = null, where = null)
                stmt[simpleTable.id] = 1
                stmt[simpleTable.name] = "alice"
                stmt.storeUpdateValues {
                    it[simpleTable.name] = stringParam("bob")
                }
                val sql = stmt.prepareSQL(tx, prepared = true)
                val args = stmt.arguments().single().toList()
                assertEquals(countQuestionMarks(sql), args.size, "Param mismatch for ${dialect.name}: $sql vs $args")
                assertFalse(sql.contains("'bob'"), "QueryParameter must not be inlined on ${dialect.name}: $sql")

                // Literal & suffix-matching table names must not be rewritten to T.
                val expr = RawFunction("COALESCE(users.name, 'users.literal', my_users.name)")
                val replaceSql = dialect.functionProvider.upsert(
                    table = simpleTable,
                    data = listOf(simpleTable.id to 1, simpleTable.name to "alice"),
                    expression = "",
                    onUpdate = listOf(simpleTable.name to expr),
                    keyColumns = listOf(simpleTable.id),
                    where = null,
                    transaction = tx
                )
                assertTrue(
                    replaceSql.contains("COALESCE(T.name, 'users.literal', my_users.name)"),
                    "Bad prefix replacement on ${dialect.name}: $replaceSql"
                )

                // Empty dataColumnsWithoutAutoInc with sequence must not emit leading comma
                val seqSql = dialect.functionProvider.upsert(
                    table = seqOnlyTable,
                    data = listOf(seqOnlyTable.id to 1),
                    expression = "",
                    onUpdate = emptyList(),
                    keyColumns = listOf(seqOnlyTable.id),
                    where = null,
                    transaction = tx
                )
                assertFalse(seqSql.contains("(,"), "Leading comma on ${dialect.name}: $seqSql")
                assertTrue(seqSql.contains("INSERT (id) VALUES("), "Seq insert on ${dialect.name}: $seqSql")

                // Empty dataColumnsWithoutAutoInc without sequence (H2/SQL Server)
                if (dialect !is OracleDialect) {
                    val autoSql = dialect.functionProvider.upsert(
                        table = autoOnlyTable,
                        data = listOf(autoOnlyTable.id to 1),
                        expression = "",
                        onUpdate = emptyList(),
                        keyColumns = listOf(autoOnlyTable.id),
                        where = null,
                        transaction = tx
                    )
                    assertFalse(autoSql.contains("INSERT () VALUES()"), "Empty insert on ${dialect.name}: $autoSql")
                    assertTrue(autoSql.contains("INSERT DEFAULT VALUES"), "Default values on ${dialect.name}: $autoSql")
                }
            }
        }
    }

    @Test
    fun testH12QuotedAliasInDeleteJoin() {
        val maliciousAlias = Users.alias("u; DROP TABLE users; --")
        val keywordAlias = Users.alias("order")
        val maliciousJoin = maliciousAlias.innerJoin(Orders, { maliciousAlias[Users.x] }, { Orders.userId })
        val keywordJoin = keywordAlias.innerJoin(Orders, { keywordAlias[Users.x] }, { Orders.userId })

        withMockTransaction(MysqlDialect(), idManager = TestIdentifierManager(quoteString = "`")) { tx ->
            val sql1 = tx.db.dialect.functionProvider.delete(false, maliciousJoin, listOf(maliciousAlias), null, null, tx)
            assertTrue(sql1.startsWith("DELETE `u; DROP TABLE users; --` FROM "), "MySQL delete: $sql1")

            val sql2 = tx.db.dialect.functionProvider.delete(false, keywordJoin, listOf(keywordAlias), null, null, tx)
            assertTrue(sql2.startsWith("DELETE `order` FROM "), "MySQL keyword delete: $sql2")
        }

        withMockTransaction(SQLServerDialect()) { tx ->
            val sql1 = tx.db.dialect.functionProvider.delete(false, maliciousJoin, listOf(maliciousAlias), null, null, tx)
            assertTrue(sql1.startsWith("DELETE FROM \"u; DROP TABLE users; --\" FROM "), "SQLServer delete: $sql1")

            val sql2 = tx.db.dialect.functionProvider.delete(false, keywordJoin, listOf(keywordAlias), null, null, tx)
            assertTrue(sql2.startsWith("DELETE FROM \"order\" FROM "), "SQLServer keyword delete: $sql2")
        }
    }

    @Test
    fun testH13SqliteDatabaseNameStrictAllowlist() {
        val sqlite = SQLiteDialect()
        withMockTransaction(sqlite) {
            assertEquals("ATTACH DATABASE 'my_db-1.db' AS \"my_db-1\"", sqlite.createDatabase("my_db-1"))
            assertEquals("DETACH DATABASE my_db_2", sqlite.dropDatabase("my_db_2"))

            val rejected = listOf(
                "",
                "   ",
                "file:%2e%2e%2fsecret#",
                "C:evil",
                "foo:stream",
                "o'brien",
                "../evil",
                "a/b",
                "a\\b",
                "a.b",
                "a b",
                "db\u0000x"
            )
            for (bad in rejected) {
                assertFailsWith<IllegalArgumentException>("Expected rejection for '$bad'") {
                    sqlite.createDatabase(bad)
                }
                assertFailsWith<IllegalArgumentException>("Expected drop rejection for '$bad'") {
                    sqlite.dropDatabase(bad)
                }
            }
        }
    }

    @Test
    fun testH14IndexFunctionToStringPreservesLiteralsDecimalsAndEmpty() {
        val t = object : Table("users") {
            val col = varchar("col", 64)
            val amount = double("amount")
        }
        val fn = RawFunction("INSTR(users.col,'a.b') + users.amount + 1.5 + other_users.amount")
        val idx = Index(emptyList(), unique = false, customName = "idx_fn", functions = listOf(fn), functionsTable = t)

        withMockTransaction(SQLiteDialect()) {
            val ddl = SQLiteDialect().createIndex(idx)
            assertTrue(ddl.contains("INSTR(col,'a.b') + amount + 1.5 + other_users.amount"), "SQLite index: $ddl")
        }

        withMockTransaction(OracleDialect()) {
            val ddl = OracleDialect().createIndex(idx)
            assertTrue(ddl.contains("INSTR(col,'a.b') + amount + 1.5 + other_users.amount"), "Oracle index: $ddl")
        }

        withMockTransaction(MysqlDialect(), versionStr = "8.0.35") { tx ->
            val emptyFn = RawFunction("")
            val emptyIdx = Index(emptyList(), unique = false, customName = "idx_empty", functions = listOf(emptyFn), functionsTable = t)
            val ddl = tx.db.dialect.createIndex(emptyIdx)
            assertTrue(ddl.contains("idx_empty"), "MySQL empty index: $ddl")
        }
    }

    @Test
    fun testH15AndH16SqlServerModifyColumn() {
        val schemaTable = object : Table("myschema.users") {
            val id = integer("order").autoIncrement()
            val age = integer("age")
            val score = integer("score").nullable()
            val dotted = integer("a.b").default(7)
            val autoWithDef = integer("seq_col").autoIncrement().default(0)
        }
        val diffNullFalse = ColumnDiff.NoneChanged.copy(type = true)
        val diffAutoInc = ColumnDiff.NoneChanged.copy(autoInc = true)
        val diffAutoIncAndDefaults = ColumnDiff.NoneChanged.copy(autoInc = true, defaults = true)
        val diffDefaults = ColumnDiff.NoneChanged.copy(defaults = true)

        withMockTransaction(SQLServerDialect()) { tx ->
            val dialect = tx.db.dialect as SQLServerDialect

            // Always emits NOT NULL / NULL on ALTER COLUMN even when columnDiff.nullability == false
            val ageStmts = dialect.modifyColumn(schemaTable.age, diffNullFalse)
            assertTrue(ageStmts.single().endsWith(" NOT NULL"), "Expected NOT NULL: $ageStmts")

            val scoreStmts = dialect.modifyColumn(schemaTable.score, diffNullFalse)
            assertTrue(scoreStmts.single().endsWith(" NULL"), "Expected NULL: $scoreStmts")
            assertFalse(scoreStmts.single().endsWith(" NOT NULL"), "Expected NULL not NOT NULL: $scoreStmts")

            // DF_ uses tableNameWithoutScheme and single-token quoting (no dot split)
            val dottedStmts = dialect.modifyColumn(schemaTable.dotted, diffDefaults)
            val defaultStmt = dottedStmts[1]
            assertTrue(defaultStmt.contains("\"DF_users_a.b\""), "Expected single-token DF constraint: $defaultStmt")
            assertFalse(defaultStmt.contains("DF_myschema"), "Expected tableNameWithoutScheme: $defaultStmt")

            // sp_rename unquotes @newname and emits N'...'
            val renameStmts = dialect.modifyColumn(schemaTable.id, diffAutoInc)
            val rename = renameStmts.last()
            assertTrue(rename.startsWith("EXEC sp_rename N'"), "Expected N'...' prefix: $rename")
            assertTrue(rename.endsWith(", N'order', 'COLUMN'"), "Expected unquoted @newname: $rename")

            // Skips re-adding DEFAULT when replaceWithNewColumn is true
            val replaceWithDefStmts = dialect.modifyColumn(schemaTable.autoWithDef, diffAutoIncAndDefaults)
            assertTrue(replaceWithDefStmts.any { it.contains("DROP CONSTRAINT IF EXISTS") }, "Should drop old constraint: $replaceWithDefStmts")
            assertFalse(replaceWithDefStmts.any { it.contains("ADD CONSTRAINT") }, "Must not re-add DEFAULT before DROP COLUMN: $replaceWithDefStmts")
        }
    }

    @Test
    fun testH17PostgresModifyColumnQuotesFallbackSeqAndHandlesType() {
        val longName = "my-table-" + "x".repeat(70)
        val hyphenTable = object : Table(longName) {
            val id = long("id").autoIncrement()
        }
        withMockTransaction(PostgreSQLDialect(), idManager = TestIdentifierManager(maxColumnNameLength = 63)) { tx ->
            val stmts = tx.db.dialect.modifyColumn(
                hyphenTable.id,
                ColumnDiff.NoneChanged.copy(autoInc = true, type = true)
            )
            val alterTable = stmts[0]
            val alterSeq = stmts[1]
            assertTrue(alterTable.contains("ALTER COLUMN id TYPE BIGINT"), "Expected TYPE BIGINT (not BIGSERIAL): $alterTable")
            val seqMatch = Regex("ALTER SEQUENCE ([^ ]+) OWNED BY").find(alterSeq)
            assertNotNull(seqMatch, "Expected ALTER SEQUENCE: $alterSeq")
            val quotedSeq = seqMatch.groupValues[1]
            assertTrue(quotedSeq.startsWith("\"") && quotedSeq.endsWith("\""), "Expected quoted seq: $quotedSeq")
            assertTrue(quotedSeq.length <= 65, "Expected truncated seq (<=63 + 2 quotes): $quotedSeq")
            assertTrue(alterTable.contains("nextval('$quotedSeq')"), "Expected matching nextval('$quotedSeq'): $alterTable")
        }
    }

    @Test
    fun testH32NestedColumnWithTransformJsonDefault() {
        val innerJsonb = FakeJsonColumnType(usesBinaryFormat = true)
        val nestedJsonb = ColumnWithTransform(ColumnWithTransform(innerJsonb, identityStringTransformer), identityStringTransformer)
        val innerJson = FakeJsonColumnType(usesBinaryFormat = false)
        val nestedJson = ColumnWithTransform(ColumnWithTransform(innerJson, identityStringTransformer), identityStringTransformer)

        withMockTransaction(PostgreSQLDialect()) { tx ->
            assertEquals(
                "'{\"a\":1}'::jsonb",
                tx.db.dialect.dataTypeProvider.processForDefaultValue(LiteralOp(nestedJsonb, "{\"a\":1}"))
            )
            assertEquals(
                "'{\"a\":1}'::json",
                tx.db.dialect.dataTypeProvider.processForDefaultValue(LiteralOp(nestedJson, "{\"a\":1}"))
            )
        }

        withMockTransaction(MysqlDialect(), versionStr = "8.0.35") { tx ->
            assertEquals(
                "('{\"a\":1}')",
                tx.db.dialect.dataTypeProvider.processForDefaultValue(LiteralOp(nestedJson, "{\"a\":1}"))
            )
        }

        withMockTransaction(MysqlDialect(), versionStr = "5.7.40") { tx ->
            assertFailsWith<UnsupportedByDialectException> {
                tx.db.dialect.dataTypeProvider.processForDefaultValue(LiteralOp(nestedJson, "{\"a\":1}"))
            }
        }
    }

    @Test
    fun testH33AndM68DatePartCasts() {
        withMockTransaction(SQLiteDialect()) { tx ->
            val fp = tx.db.dialect.functionProvider
            fun render(block: (QueryBuilder) -> Unit): String = QueryBuilder(false).also(block).toString()
            assertEquals("CAST(STRFTIME('%Y',users.\"name\") AS INTEGER)", render { fp.year(Users.name, it) })
            assertEquals("CAST(STRFTIME('%m',users.\"name\") AS INTEGER)", render { fp.month(Users.name, it) })
            assertEquals("CAST(STRFTIME('%d',users.\"name\") AS INTEGER)", render { fp.day(Users.name, it) })
            assertEquals("CAST(STRFTIME('%H',users.\"name\") AS INTEGER)", render { fp.hour(Users.name, it) })
            assertEquals("CAST(STRFTIME('%M',users.\"name\") AS INTEGER)", render { fp.minute(Users.name, it) })
            assertEquals("CAST(STRFTIME('%S',users.\"name\") AS INTEGER)", render { fp.second(Users.name, it) })
        }

        for (dialect in listOf(PostgreSQLDialect(), OracleDialect())) {
            withMockTransaction(dialect) { tx ->
                val qb = QueryBuilder(false)
                tx.db.dialect.functionProvider.second(Users.name, qb)
                assertEquals("CAST(FLOOR(EXTRACT(SECOND FROM users.\"name\")) AS INTEGER)", qb.toString())
            }
        }
    }

    @Test
    fun testM25MultiRowAndSqlServerBatchInsert() {
        val seqTable = object : Table("seq_items") {
            val id = integer("id").autoIncrement("seq_items_id_seq")
            val label = varchar("label", 32)
        }
        val defTable = object : Table("def_items") {
            val id = integer("id").autoIncrement()
            val label = varchar("label", 32).default("x")
        }
        val singleCol = object : Table("single_col") {
            val v = integer("v")
        }
        val fourColAuto = object : Table("four_col_auto") {
            val id = integer("id").autoIncrement()
            val a = integer("a")
            val b = integer("b")
            val c = integer("c")
        }

        // Empty batch arguments() must return emptyList() without throwing
        withMockTransaction(PostgreSQLDialect()) {
            assertTrue(MultiRowValuesInsertStatement(seqTable).arguments().isEmpty())
        }
        withMockTransaction(SQLServerDialect()) {
            assertTrue(SQLServerBatchInsertStatement(defTable).arguments().isEmpty())
        }

        // Sequence nextVal injected into EVERY row on non-Oracle
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val stmt = MultiRowValuesInsertStatement(seqTable)
            stmt.addBatch()
            stmt[seqTable.label] = "a)b"
            stmt.addBatch()
            stmt[seqTable.label] = "c"
            val sql = stmt.prepareSQL(tx, prepared = false)
            assertEquals(
                "INSERT INTO seq_items (label, id) VALUES ('a)b', NEXTVAL('seq_items_id_seq')), ('c', NEXTVAL('seq_items_id_seq'))",
                sql
            )

            // Empty-column multi-row emits one row per batch entry
            val defStmt = MultiRowValuesInsertStatement(defTable)
            repeat(3) { defStmt.addBatch() }
            val defSql = defStmt.prepareSQL(tx, prepared = true)
            assertEquals("INSERT INTO def_items (label) VALUES (DEFAULT), (DEFAULT), (DEFAULT)", defSql)
        }

        // SQLite rejects empty-column multi-row instead of silently inserting 1 row
        withMockTransaction(SQLiteDialect()) { tx ->
            val defStmt = MultiRowValuesInsertStatement(defTable)
            repeat(2) { defStmt.addBatch() }
            assertFailsWith<UnsupportedByDialectException> {
                defStmt.prepareSQL(tx, prepared = true)
            }
        }

        // SQL Server: no leading space before VALUES, nextVal per row, 1000-row & 2100-param limits
        withMockTransaction(SQLServerDialect()) { tx ->
            val seqStmt = SQLServerBatchInsertStatement(seqTable)
            seqStmt.addBatch()
            seqStmt[seqTable.label] = "first"
            seqStmt.addBatch()
            seqStmt[seqTable.label] = "second"
            val seqSql = seqStmt.prepareSQL(tx, prepared = true)
            assertFalse(seqSql.contains("  VALUES"), "Unexpected leading space before VALUES: $seqSql")
            assertEquals(
                "INSERT INTO seq_items (label, id) VALUES (?, NEXT VALUE FOR seq_items_id_seq), (?, NEXT VALUE FOR seq_items_id_seq)",
                seqSql
            )

            val noOutputStmt = SQLServerBatchInsertStatement(defTable, shouldReturnGeneratedValues = false)
            noOutputStmt.addBatch()
            noOutputStmt[defTable.label] = "a"
            assertEquals("INSERT INTO def_items (label) VALUES (?)", noOutputStmt.prepareSQL(tx, prepared = true))

            // 1001 rows rejected on MultiRowValuesInsertStatement for SQL Server
            val overRows = MultiRowValuesInsertStatement(singleCol)
            repeat(1001) {
                overRows.addBatch()
                overRows[singleCol.v] = it
            }
            assertFailsWith<BatchDataInconsistentException> {
                overRows.prepareSQL(tx, prepared = true)
            }

            // 526 * 4 = 2104 > 2100 params rejected on SQLServerBatchInsertStatement
            val overParams = SQLServerBatchInsertStatement(fourColAuto)
            repeat(526) {
                overParams.addBatch()
                overParams[fourColAuto.a] = it
                overParams[fourColAuto.b] = it
                overParams[fourColAuto.c] = it
            }
            assertFailsWith<BatchDataInconsistentException> {
                overParams.prepareSQL(tx, prepared = true)
            }
        }
    }

    @Test
    fun testM30EscapeSingleQuotesDelegatesToEscapeSqlStringLiteral() {
        withDialect(PostgreSQLDialect()) {
            assertFailsWith<IllegalArgumentException> { "a\u0000b".escapeSingleQuotes() }
            assertEquals("it''s\n", "it's\n".escapeSingleQuotes())
        }
        withDialect(MysqlDialect()) {
            assertFailsWith<IllegalArgumentException> { "a\u0000b".escapeSingleQuotes() }
            assertEquals("a''b\\\\c\\rd\\ne\\Zf", "a'b\\c\rd\ne\u001af".escapeSingleQuotes())
        }
    }

    @Test
    fun testM31OracleH2SqliteAvoidGlobalReplace() {
        val t = object : Table("items") {
            val nullableWithNullDefault = varchar("note", 32).nullable().default(null)
            val modifyLiteral = varchar("tag", 32).default("MODIFY COLUMN NULL NOT NULL")
        }
        withMockTransaction(OracleDialect()) { tx ->
            val stmts = tx.db.dialect.modifyColumn(t.nullableWithNullDefault, ColumnDiff.NoneChanged.copy(defaults = true))
            val sql = stmts.single()
            assertTrue(sql.contains("DEFAULT NULL"), "Must preserve DEFAULT NULL: $sql")
            assertFalse(sql.endsWith(" NULL NULL"), "Must not append column nullability when nullability diff is false: $sql")

            val tagSql = tx.db.dialect.modifyColumn(t.modifyLiteral, ColumnDiff.NoneChanged.copy(type = true)).single()
            assertTrue(tagSql.contains("'MODIFY COLUMN NULL NOT NULL'"), "Must not corrupt literal: $tagSql")
        }

        withMockTransaction(H2Dialect(), versionStr = "2.2.224") { tx ->
            val tagSql = tx.db.dialect.modifyColumn(t.modifyLiteral, ColumnDiff.NoneChanged.copy(type = true)).single()
            assertTrue(tagSql.startsWith("ALTER TABLE items ALTER COLUMN "), "H2 modify: $tagSql")
            assertTrue(tagSql.contains("'MODIFY COLUMN NULL NOT NULL'"), "H2 must not corrupt literal: $tagSql")
        }

        withMockTransaction(SQLiteDialect()) { tx ->
            val idx = Index(
                columns = listOf(t.modifyLiteral),
                unique = true,
                customName = "idx_tag",
                filterCondition = t.modifyLiteral eq "CREATE INDEX"
            )
            val ddl = tx.db.dialect.createIndex(idx)
            assertTrue(ddl.startsWith("CREATE UNIQUE INDEX "), "SQLite index: $ddl")
            assertTrue(ddl.contains("'CREATE INDEX'"), "SQLite must not corrupt filter literal: $ddl")
        }
    }

    @Test
    fun testM32OracleUpsertAndMultiRowWithReservedWordsInNames() {
        val weird = object : Table("A USING B ON C") {
            val id = integer("ID VALUES X").autoIncrement("weird_seq")
            val name = varchar("COL ON Y", 32)
            override val primaryKey = PrimaryKey(id)
        }
        withMockTransaction(OracleDialect(), config = DatabaseConfig { preserveIdentifierCasing = true }) { tx ->
            val fp = tx.db.dialect.functionProvider
            val upsertSql = fp.upsert(
                table = weird,
                data = listOf(weird.id to 1, weird.name to "v"),
                expression = "",
                onUpdate = listOf(weird.name to "w"),
                keyColumns = listOf(weird.id),
                where = null,
                transaction = tx
            )
            assertTrue(
                upsertSql.startsWith("MERGE INTO \"A USING B ON C\" T USING (SELECT ? AS \"ID VALUES X\", ? AS \"COL ON Y\" FROM DUAL) S ON "),
                "Oracle upsert: $upsertSql"
            )

            val multiSql = fp.insertMultiRowValues(
                ignore = false,
                table = weird,
                columns = listOf(weird.name),
                expr = "VALUES (?), (?)",
                valuesSize = 2,
                transaction = tx
            )
            assertTrue(
                multiSql.startsWith("INSERT INTO \"A USING B ON C\" (\"COL ON Y\", \"ID VALUES X\") SELECT DATA.*, ") &&
                    multiSql.contains("weird_seq") &&
                    multiSql.endsWith(".NEXTVAL FROM (VALUES (?), (?)) DATA(\"COL ON Y\")"),
                "Oracle multi-row: $multiSql"
            )
        }
    }

    @Test
    fun testM33MergeTrailingSpacesAndH2DefaultValues() {
        val plain = object : Table("plain_merge") {
            val id = integer("id")
            val name = varchar("name", 32)
        }
        val clauses = listOf(
            MergeStatement.Clause(
                type = MergeStatement.ClauseCondition.NOT_MATCHED,
                action = MergeStatement.ClauseAction.INSERT,
                arguments = emptyList(),
                and = null
            ),
            MergeStatement.Clause(
                type = MergeStatement.ClauseCondition.MATCHED,
                action = MergeStatement.ClauseAction.UPDATE,
                arguments = listOf(plain.name to "u"),
                and = null,
                deleteWhere = plain.id eq 0
            )
        )

        withMockTransaction(OracleDialect()) { tx ->
            val sql = tx.db.dialect.functionProvider.merge(plain, plain, tx, clauses, plain.id eq 1)
            assertTrue(sql.contains("DEFAULT VALUES WHEN MATCHED"), "Missing space after DEFAULT VALUES: $sql")
            assertTrue(sql.endsWith("DELETE WHERE plain_merge.id = 0 "), "Missing trailing space after DELETE WHERE: $sql")
        }

        withMockTransaction(H2Dialect(), versionStr = "2.2.224") { tx ->
            val sql = tx.db.dialect.functionProvider.merge(plain, plain, tx, listOf(clauses.first()), plain.id eq 1)
            assertTrue(sql.contains("INSERT DEFAULT VALUES "), "H2 merge empty insert: $sql")
            assertFalse(sql.contains("INSERT ()"), "H2 must not emit INSERT (): $sql")
        }
    }

    @Test
    fun testM34RedshiftUpsertFiltersAutoIncArgument() {
        val t = object : Table("rs_items") {
            val id = integer("id").autoIncrement()
            val name = varchar("name", 32)
            override val primaryKey = PrimaryKey(id)
        }
        withMockTransaction(RedshiftDialect()) { tx ->
            val stmt = UpsertStatement<Long>(t, t.id, onUpdateExclude = null, where = null)
            stmt[t.id] = 1
            stmt[t.name] = "a"
            stmt.storeUpdateValues {
                it[t.id] = 99
                it[t.name] = "b"
            }
            val sql = stmt.prepareSQL(tx, prepared = true)
            val args = stmt.arguments().single().toList()
            assertEquals(countQuestionMarks(sql), args.size, "Redshift param mismatch: $sql vs $args")
            assertEquals(3, args.size)
        }
    }

    @Test
    fun testM35ForUpdateAliasAndNegativeWait() {
        withMockTransaction(PostgreSQLDialect()) {
            val u = Users.alias("u")
            val kw = Users.alias("order")
            assertEquals("FOR UPDATE OF u", ForUpdateOption.PostgreSQL.ForUpdate(ofTables = arrayOf(u)).querySuffix)
            assertEquals("FOR UPDATE OF \"order\"", ForUpdateOption.PostgreSQL.ForUpdate(ofTables = arrayOf(kw)).querySuffix)
        }
        assertEquals("FOR UPDATE WAIT 0", ForUpdateOption.Oracle.ForUpdateWait(0).querySuffix)
        assertFailsWith<IllegalArgumentException> { ForUpdateOption.Oracle.ForUpdateWait(-1) }
    }

    @Test
    fun testM36IndexTypeAndExplainOptionsValidation() {
        validateIndexType("BTREE")
        validateIndexType("NONCLUSTERED COLUMNSTORE")
        for (bad in listOf("", "   ", "BTREE\n", "BTREE\r\n", "UNIQUE", "UNIQUE NONCLUSTERED", "BTREE WHERE x")) {
            assertFailsWith<IllegalArgumentException>("Expected index type failure: '$bad'") {
                validateIndexType(bad)
            }
        }

        validateExplainOptions("FORMAT=JSON")
        validateExplainOptions("ANALYZE TRUE, FORMAT JSON") // default allowAnalyze = true
        for (bad in listOf("", "   ", "FORMAT=JSON\n", "FORMAT=JSON\r\n")) {
            assertFailsWith<IllegalArgumentException>("Expected explain options failure: '$bad'") {
                validateExplainOptions(bad)
            }
        }

        withMockTransaction(PostgreSQLDialect()) { tx ->
            val fp = tx.db.dialect.functionProvider
            assertEquals("EXPLAIN (ANALYZE TRUE, FORMAT JSON) SELECT 1", fp.explain(true, "FORMAT JSON", "SELECT 1", tx))
            assertEquals("EXPLAIN (FORMAT JSON) SELECT 1", fp.explain(false, "FORMAT JSON", "SELECT 1", tx))
            assertFailsWith<IllegalArgumentException> { fp.explain(false, "ANALYZE", "DELETE FROM users", tx) }
            assertFailsWith<IllegalArgumentException> { fp.explain(false, "ANALYZE TRUE", "DELETE FROM users", tx) }
            assertFailsWith<IllegalArgumentException> { fp.explain(false, "ANALYSE", "DELETE FROM users", tx) }
            assertFailsWith<IllegalArgumentException> { fp.explain(true, "ANALYZE FALSE", "SELECT 1", tx) }
            assertFailsWith<IllegalArgumentException> { fp.explain(false, "   ", "SELECT 1", tx) }
        }
    }

    @Test
    fun testM37OracleJsonExistsOptionalRegex() {
        withMockTransaction(OracleDialect()) { tx ->
            val fp = tx.db.dialect.functionProvider
            for (ok in listOf("TRUE ON ERROR", "FALSE ON EMPTY", "ERROR ON ERROR FALSE ON EMPTY", "  true on error \t true on empty ")) {
                val qb = QueryBuilder(false)
                fp.jsonExists(Users.name, ".a", optional = ok, jsonType = TextColumnType(), queryBuilder = qb)
                assertTrue(qb.toString().startsWith("JSON_EXISTS("))
            }
            for (bad in listOf(
                "",
                "   ",
                "DEFAULT 1 ON ERROR",
                "TRUE ON ERROR FALSE ON ERROR",
                "TRUE ON EMPTY FALSE ON EMPTY",
                "FALSE ON EMPTY TRUE ON ERROR",
                "TRUE ON ERROR\nFALSE ON EMPTY",
                "TRUE ON ERROR\r"
            )) {
                assertFailsWith<IllegalArgumentException>("Expected jsonExists rejection for '$bad'") {
                    fp.jsonExists(Users.name, ".a", optional = bad, jsonType = TextColumnType(), queryBuilder = QueryBuilder(false))
                }
            }
        }
    }

    @Test
    fun testM38BooleanFromStringToBoolean() {
        assertTrue(SQLiteDialect().dataTypeProvider.booleanFromStringToBoolean("1"))
        assertFalse(SQLiteDialect().dataTypeProvider.booleanFromStringToBoolean("0"))
        assertTrue(SQLServerDialect().dataTypeProvider.booleanFromStringToBoolean("1"))
        assertFalse(SQLServerDialect().dataTypeProvider.booleanFromStringToBoolean("0"))
        assertTrue(PostgreSQLDialect().dataTypeProvider.booleanFromStringToBoolean("t"))
        assertTrue(PostgreSQLDialect().dataTypeProvider.booleanFromStringToBoolean("T"))
        assertFalse(PostgreSQLDialect().dataTypeProvider.booleanFromStringToBoolean("f"))
        assertFalse(PostgreSQLDialect().dataTypeProvider.booleanFromStringToBoolean("F"))
    }

    @Test
    fun testM39SqliteModifyColumnNoneChanged() {
        val meta = ColumnMetadata("old_name", SqlTypes.VARCHAR, "VARCHAR(64)", false, 64, null, false, null)
        withMockTransaction(SQLiteDialect()) { tx ->
            assertTrue(tx.db.dialect.modifyColumn(meta, Users.name, ColumnDiff.NoneChanged).isEmpty())
            assertTrue(tx.db.dialect.modifyColumn(meta, Users.name, ColumnDiff.NoneChanged.copy(type = true)).isEmpty())
            val renamed = tx.db.dialect.modifyColumn(meta, Users.name, ColumnDiff.NoneChanged.copy(caseSensitiveName = true, type = true))
            assertEquals(listOf("ALTER TABLE users RENAME COLUMN old_name TO \"name\""), renamed)
        }
    }

    @Test
    fun testM40PositiveLengthAndOracleRaw2000() {
        val pg = PostgreSQLDialect().dataTypeProvider
        assertFailsWith<IllegalArgumentException> { pg.varcharType(0) }
        assertFailsWith<IllegalArgumentException> { pg.varcharType(-1) }

        val h2 = H2Dialect().originalDataTypeProvider
        assertFailsWith<IllegalArgumentException> { h2.binaryType(0) }
        assertFailsWith<IllegalArgumentException> { h2.binaryType(-5) }

        val oracle = OracleDialect().dataTypeProvider
        assertFailsWith<IllegalArgumentException> { oracle.varcharType(0) }
        assertFailsWith<IllegalArgumentException> { oracle.binaryType(0) }
        assertEquals("RAW(2000)", oracle.binaryType(2000))
        assertFailsWith<IllegalStateException> { oracle.binaryType(2001) }
    }

    @Test
    fun testM41PostgresJsonContainsAndExtract() {
        val jsonType = FakeJsonColumnType(usesBinaryFormat = false, customSqlType = "JSON; DROP TABLE x")
        val jsonbType = FakeJsonColumnType(usesBinaryFormat = true, customSqlType = "JSONB; DROP TABLE x")
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val fp = tx.db.dialect.functionProvider

            val exJson = QueryBuilder(false)
            fp.jsonExtract(Users.name, "a", toScalar = true, jsonType = jsonType, queryBuilder = exJson)
            assertTrue(exJson.toString().startsWith("JSON_EXTRACT_PATH_TEXT("), "extract json: $exJson")

            val exJsonb = QueryBuilder(false)
            fp.jsonExtract(Users.name, "a", toScalar = false, jsonType = jsonbType, queryBuilder = exJsonb)
            assertTrue(exJsonb.toString().startsWith("JSONB_EXTRACT_PATH("), "extract jsonb: $exJsonb")

            // Non-binary JsonColumnMarker QueryParameter must still get ::jsonb cast against jsonb target
            val containsQb = QueryBuilder(true)
            val param = QueryParameter("{\"a\":1}", jsonType)
            fp.jsonContains(Users.name, param, null, jsonbType, containsQb)
            assertEquals("users.\"name\" @> ?::jsonb", containsQb.toString())

            // Binary JsonColumnMarker QueryParameter does not get redundant ::jsonb cast
            val containsJsonbQb = QueryBuilder(true)
            val paramB = QueryParameter("{\"a\":1}", jsonbType)
            fp.jsonContains(Users.name, paramB, null, jsonbType, containsJsonbQb)
            assertEquals("users.\"name\" @> ?", containsJsonbQb.toString())
        }
    }

    @Test
    fun testM42DialectParityFixes() {
        // Oracle LISTAGG emits WITHIN GROUP (ORDER BY NULL) when orderBy is empty
        withMockTransaction(OracleDialect()) { tx ->
            val qb = QueryBuilder(false)
            tx.db.dialect.functionProvider.groupConcat(GroupConcat(Users.name, ",", false), qb)
            assertTrue(qb.toString().endsWith("WITHIN GROUP (ORDER BY NULL)"), "Oracle LISTAGG: $qb")
        }

        // SQLite upsert rejects empty keyColumns
        withMockTransaction(SQLiteDialect()) { tx ->
            assertFailsWith<UnsupportedByDialectException> {
                tx.db.dialect.functionProvider.upsert(
                    Users, listOf(Users.name to "a"), "", listOf(Users.name to "b"), emptyList(), null, tx
                )
            }
        }

        // CROSS JOIN does not emit dangling WHERE
        val cross = Users.crossJoin(Orders)
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val delNoWhere = tx.db.dialect.functionProvider.delete(false, cross, listOf(Users), null, null, tx)
            assertFalse(delNoWhere.contains("WHERE"), "PG cross join delete no where: $delNoWhere")

            val delWithWhere = tx.db.dialect.functionProvider.delete(false, cross, listOf(Users), Users.x eq 1, null, tx)
            assertTrue(delWithWhere.endsWith("WHERE users.x = ?"), "PG cross join delete where: $delWithWhere")

            // PG rejects UPDATE/DELETE LIMIT
            assertFailsWith<UnsupportedByDialectException> {
                tx.db.dialect.functionProvider.update(Users, listOf(Users.name to "a"), 1, null, tx)
            }
            assertFailsWith<UnsupportedByDialectException> {
                tx.db.dialect.functionProvider.delete(false, Users, null, 1, tx)
            }

            // PG random ignores seed
            assertEquals("RANDOM()", tx.db.dialect.functionProvider.random(42))
        }

        withMockTransaction(SQLiteDialect()) { tx ->
            assertEquals("RANDOM()", tx.db.dialect.functionProvider.random(42))
        }

        // MariaDB & MySQL < 8 regexp respects caseSensitive
        withMockTransaction(MariaDBDialect()) { tx ->
            val cs = QueryBuilder(false)
            tx.db.dialect.functionProvider.regexp(Users.name, stringLiteral("^A"), true, cs)
            assertTrue(cs.toString().contains(" REGEXP BINARY "), "MariaDB CS: $cs")

            val ci = QueryBuilder(false)
            tx.db.dialect.functionProvider.regexp(Users.name, stringLiteral("^A"), false, ci)
            assertTrue(ci.toString().contains(" REGEXP ") && !ci.toString().contains("BINARY"), "MariaDB CI: $ci")
        }

        withMockTransaction(MysqlDialect(), versionStr = "5.7.40") { tx ->
            val cs = QueryBuilder(false)
            tx.db.dialect.functionProvider.regexp(Users.name, stringLiteral("^A"), true, cs)
            assertTrue(cs.toString().contains(" REGEXP BINARY "), "MySQL 5.7 CS: $cs")
        }

        // MySQL cast emits SIGNED / UNSIGNED for integer types
        withMockTransaction(MysqlDialect()) { tx ->
            val fp = tx.db.dialect.functionProvider
            val signed = QueryBuilder(false).also { fp.cast(Users.name, IntegerColumnType(), it) }.toString()
            val unsigned = QueryBuilder(false).also { fp.cast(Users.name, UIntegerColumnType(), it) }.toString()
            assertEquals("CAST(users.\"name\" AS SIGNED)", signed)
            assertEquals("CAST(users.\"name\" AS UNSIGNED)", unsigned)
        }

        // H2 arraySlice replaces null bounds with 1 and CARDINALITY(expr)
        withMockTransaction(H2Dialect(), versionStr = "2.2.224") { tx ->
            val fp = tx.db.dialect.functionProvider
            val bothNull = QueryBuilder(false).also { fp.arraySlice(Users.name, null, null, it) }.toString()
            assertEquals("ARRAY_SLICE(users.\"name\",1,CARDINALITY(users.\"name\"))", bothNull)
            val bounded = QueryBuilder(false).also { fp.arraySlice(Users.name, 2, 4, it) }.toString()
            assertEquals("ARRAY_SLICE(users.\"name\",2,4)", bounded)
        }
    }

    @Test
    fun testL20ThroughL26HardeningAndParity() {
        // L20: single-part identifier quoting (no dot split) and truncation in dropIndex/addPrimaryKey
        val shortIm = TestIdentifierManager(maxColumnNameLength = 10)
        withMockTransaction(PostgreSQLDialect(), idManager = shortIm) { tx ->
            assertEquals("CREATE DATABASE \"a.b\"", tx.db.dialect.createDatabase("a.b"))
            assertEquals("DROP DATABASE \"a.b\"", tx.db.dialect.dropDatabase("a.b"))
            assertTrue(tx.db.dialect.createSchema(Schema("s", authorization = "u.v")).contains("AUTHORIZATION \"u.v\""))
            assertTrue(tx.db.dialect.dropIndex("users", "very_long_index_name", isUnique = true, isPartialOrFunctional = false).contains("very_long_"))
            assertFalse(tx.db.dialect.dropIndex("users", "very_long_index_name", isUnique = true, isPartialOrFunctional = false).contains("very_long_index_name"))
            assertTrue(tx.db.dialect.addPrimaryKey(Users, "very_long_pk_name", Users.x).contains("CONSTRAINT very_long_ "))
        }
        withMockTransaction(OracleDialect()) { tx ->
            val ddl = tx.db.dialect.createSchema(Schema("app", password = "pw", defaultTablespace = "ts.one", quota = "1M", on = "ts.two"))
            assertTrue(ddl.contains("DEFAULT TABLESPACE \"ts.one\""), ddl)
            assertTrue(ddl.contains("ON \"ts.two\""), ddl)
            val err = assertFailsWith<IllegalArgumentException> {
                tx.db.dialect.createSchema(Schema("app", password = "pw", quota = "1M"))
            }
            assertEquals(true, err.message?.contains("none of them"), err.message)
        }

        // L21: hexToDb validation
        for (dtp in listOf(
            PostgreSQLDialect().dataTypeProvider,
            RedshiftDialect().dataTypeProvider,
            MysqlDialect().dataTypeProvider,
            OracleDialect().dataTypeProvider,
            SQLServerDialect().dataTypeProvider,
            H2Dialect().originalDataTypeProvider,
            SQLiteDialect().dataTypeProvider
        )) {
            dtp.hexToDb("")
            dtp.hexToDb("09abCF")
            assertFailsWith<IllegalArgumentException> { dtp.hexToDb("0g") }
            assertFailsWith<IllegalArgumentException> { dtp.hexToDb("aa'; DROP TABLE x; --") }
        }

        // L22: LiteralOp escaped in createIndex & functions = emptyList() creates regular index
        withMockTransaction(PostgreSQLDialect()) { tx ->
            val litIdx = Index(emptyList(), false, "idx_lit", functions = listOf(stringLiteral("a'); DROP TABLE x")), functionsTable = Users)
            val ddl = tx.db.dialect.createIndex(litIdx)
            assertTrue(ddl.contains("'a''); DROP TABLE x'"), ddl)
        }
        val emptyFnIdx = Index(listOf(Users.name), false, "idx_reg", functions = emptyList(), functionsTable = Users)
        for (dialect in listOf(H2Dialect(), MariaDBDialect(), SQLServerDialect())) {
            withMockTransaction(dialect, versionStr = "2.2.224") { tx ->
                assertTrue(tx.db.dialect.createIndex(emptyFnIdx).isNotEmpty(), "Expected index for ${dialect.name}")
            }
        }

        // L23: H2Dialect.name outside tx, withDialect across nested tx, isInlineCommentDialect, H2-Oracle MERGE deleteWhere, H2 MariaDB INSERT IGNORE
        assertEquals("H2", H2Dialect().name)
        val pg = PostgreSQLDialect()
        val sqlite = SQLiteDialect()
        withMockTransaction(pg) {
            withDialect(pg) {
                withMockTransaction(sqlite) {
                    assertSame(pg, currentDialect)
                }
            }
            withDialect(MysqlDialect()) {
                assertTrue(isInlineCommentDialect())
            }
        }
        withMockTransaction(H2Dialect(), dialectMode = "Oracle", versionStr = "2.2.224") { tx ->
            val mergeSql = tx.db.dialect.functionProvider.merge(
                Users,
                Users,
                tx,
                listOf(
                    MergeStatement.Clause(
                        MergeStatement.ClauseCondition.MATCHED,
                        MergeStatement.ClauseAction.UPDATE,
                        listOf(Users.name to "z"),
                        null,
                        deleteWhere = Users.x eq 1
                    )
                ),
                Users.x eq Users.y
            )
            assertTrue(mergeSql.contains("DELETE WHERE"), mergeSql)
        }
        withMockTransaction(H2Dialect(), dialectMode = "MariaDB", versionStr = "2.2.224") { tx ->
            val ins = tx.db.dialect.functionProvider.insert(true, Users, listOf(Users.name), "VALUES (?)", tx)
            assertTrue(ins.startsWith("INSERT IGNORE "), ins)
        }

        // L24: compound CURRENT_TIMESTAMP default parenthesized & case-insensitive notAcceptableDefaults
        withMockTransaction(SQLiteDialect()) { tx ->
            assertEquals("CURRENT_TIMESTAMP", tx.db.dialect.dataTypeProvider.processForDefaultValue(RawDateExpression("CURRENT_TIMESTAMP")))
            assertEquals("(CURRENT_TIMESTAMP + 1)", tx.db.dialect.dataTypeProvider.processForDefaultValue(RawDateExpression("CURRENT_TIMESTAMP + 1")))
        }
        withMockTransaction(MysqlDialect(), versionStr = "8.0.35") { tx ->
            assertEquals("CURRENT_TIMESTAMP(6)", tx.db.dialect.dataTypeProvider.processForDefaultValue(RawDateExpression("CURRENT_TIMESTAMP(6)")))
            assertEquals(
                "(CURRENT_TIMESTAMP + INTERVAL 1 DAY)",
                tx.db.dialect.dataTypeProvider.processForDefaultValue(RawDateExpression("CURRENT_TIMESTAMP + INTERVAL 1 DAY"))
            )
        }
        withMockTransaction(MysqlDialect(), versionStr = "5.7.40") { tx ->
            assertFalse(tx.db.dialect.isAllowedAsColumnDefault(RawDateExpression("current_date")))
            assertFalse(tx.db.dialect.isAllowedAsColumnDefault(RawDateExpression("current_date()")))
        }

        // L26: SQLite floatType REAL, H2 setColumnComment null, queryLimitAndOffset negative, MysqlMatchMode, Keywords, processOrderByClause
        assertEquals("REAL", SQLiteDialect().dataTypeProvider.floatType())
        withMockTransaction(H2Dialect(), dialectMode = "MySQL", versionStr = "2.2.224") { tx ->
            assertEquals(listOf("COMMENT ON COLUMN users.\"name\" IS NULL"), tx.db.dialect.setColumnComment(Users.name, null))
        }
        for (dialect in listOf(PostgreSQLDialect(), MysqlDialect(), SQLiteDialect(), OracleDialect(), SQLServerDialect())) {
            assertFailsWith<IllegalArgumentException> { dialect.functionProvider.queryLimitAndOffset(-1, 0, true) }
            assertFailsWith<IllegalArgumentException> { dialect.functionProvider.queryLimitAndOffset(1, -1, true) }
        }
        withMockTransaction(MysqlDialect()) { tx ->
            with(tx.db.dialect.functionProvider) {
                val qb = QueryBuilder(false)
                Users.name.match("hello", MysqlMatchMode.NATURAL_LANGUAGE).toQueryBuilder(qb)
                assertTrue(qb.toString().contains("IN NATURAL LANGUAGE MODE"), qb.toString())
                assertFailsWith<IllegalArgumentException> {
                    Users.name.match(
                        "hello",
                        object : FunctionProvider.MatchMode {
                            override fun mode(): String = "IN BOOLEAN MODE); DROP TABLE users; --"
                        }
                    ).toQueryBuilder(QueryBuilder(false))
                }
            }
        }
        assertFalse("NUMBER" in VENDORS_KEYWORDS[OracleDialect.dialectName].orEmpty())
        assertTrue("NUMBER" in ANSI_SQL_2003_KEYWORDS)
        assertTrue("ESCAPE" in ANSI_SQL_2003_KEYWORDS)

        withMockTransaction(PostgreSQLDialect()) { tx ->
            val qb = QueryBuilder(false)
            tx.db.dialect.dataTypeProvider.processOrderByClause(qb, Users.name, SortOrder.DESC)
            assertEquals("users.\"name\" DESC", qb.toString())
        }
    }
}
