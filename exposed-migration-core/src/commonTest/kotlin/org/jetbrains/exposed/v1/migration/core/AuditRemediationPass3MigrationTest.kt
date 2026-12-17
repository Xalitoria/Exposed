package org.jetbrains.exposed.v1.migration.core

import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Sequence
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.spi.DefaultIdentifierManager
import org.jetbrains.exposed.v1.driver.spi.DriverSavepoint
import org.jetbrains.exposed.v1.driver.spi.IsolationLevel
import org.jetbrains.exposed.v1.driver.spi.SqlConnection
import org.jetbrains.exposed.v1.driver.spi.SqlDriver
import org.jetbrains.exposed.v1.driver.spi.SqlPreparedStatement
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*
import kotlin.uuid.Uuid

class AuditRemediationPass3MigrationTest {

    @OptIn(InternalApi::class)
    private object Helper : MigrationUtilityApi() {
        fun checkName(name: String): String = validateScriptName(name)
        fun missingSeqs(existing: Set<String>, vararg tables: Table): List<Sequence> =
            existing.filterMissingSequences(*tables)
        fun unmappedSeqs(existing: Set<String>, vararg tables: Table): List<Sequence> =
            existing.filterUnmappedSequences(*tables)
    }

    private class FakeMigrationDriver(
        override val dialect: DatabaseDialect,
        override val identifierManager: IdentifierManagerApi,
        override val version: Version = Version.from("16.0"),
        private val existingTables: List<String> = emptyList(),
        private val existingColumns: Map<String, List<ColumnMetadata>> = emptyMap(),
        var openCount: Int = 0
    ) : SqlDriver {
        override val url: String = "fake://${dialect.name}"
        override val vendor: String = dialect.name
        override val fullVersion: String = version.toString()

        override suspend fun openConnection(): SqlConnection {
            openCount++
            return object : SqlConnection {
                override var isClosed: Boolean = false
                override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement =
                    error("Unexpected prepareStatement: $sql")
                override suspend fun execute(sql: String): Int = error("Unexpected execute: $sql")
                override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) = Unit
                override suspend fun commit() = Unit
                override suspend fun rollback() = Unit
                override suspend fun setSavepoint(name: String): DriverSavepoint = DriverSavepoint(name)
                override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) = Unit
                override suspend fun releaseSavepoint(savepoint: DriverSavepoint) = Unit
                override suspend fun listTables(schema: String?): List<String> = existingTables
                override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> =
                    existingColumns[tableName].orEmpty()
                override suspend fun close() {
                    isClosed = true
                }
            }
        }

        override suspend fun close() = Unit
    }

    object MissingParent : IntIdTable("p3_mig_parent") {
        val code = varchar("code", 32).uniqueIndex("uq_p3_mig_parent_code")
        val note = varchar("note", 64).index("idx_p3_mig_parent_note")
    }

    object MissingChild : IntIdTable("p3_mig_child") {
        val parentCode = varchar("parent_code", 32).references(MissingParent.code)
    }

    object OraclePkParent : Table("p3_oracle_pk_parent") {
        val existing = varchar("existing", 32)
        val id = integer("id")
        override val primaryKey = PrimaryKey(id, name = "pk_p3_oracle_pk_parent")
    }

    object OraclePkChild : Table("p3_oracle_pk_child") {
        val parentId = integer("parent_id").references(OraclePkParent.id)
    }

    object CommentedTable : IntIdTable("p3_commented") {
        val bio = varchar("bio", 64).comment("User bio")
    }

    object QuotedColTable : IntIdTable("p3_quoted_cols") {
        val userId = integer("\"UserId\"")
        val literalQuoted = varchar("\"\"\"foo\"\"\"", 32)
    }

    object SeqTable : Table("p3_seq_tbl") {
        val id = integer("id").autoIncrement(Sequence("MY_SEQ"))
        override val primaryKey = PrimaryKey(id)
    }

    object QuotedSeqTable : Table("p3_quoted_seq_tbl") {
        val id = integer("id").autoIncrement(Sequence("\"MySeq\""))
        override val primaryKey = PrimaryKey(id)
    }

    private fun colMeta(name: String) = ColumnMetadata(
        name = name,
        jdbcType = SqlTypes.VARCHAR,
        sqlType = "VARCHAR(32)",
        nullable = false,
        size = 32,
        scale = null,
        autoIncrement = false,
        defaultDbValue = null
    )

    @Test
    fun testUniqueAndPrimaryKeyConstraintsPrecedeDependentChildCreateTable() = runTest {
        // P3-H34: missing parent UNIQUE constraint precedes child CREATE TABLE; non-unique index stays after
        val pgDb = KmpDatabase.connect(FakeMigrationDriver(PostgreSQLDialect(), DefaultIdentifierManager.postgres()))
        try {
            suspendTransaction(pgDb) {
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(MissingChild, MissingParent, withLogs = false)
                val createParentIdx = stmts.indexOfFirst { it.contains("CREATE TABLE", ignoreCase = true) && it.contains("p3_mig_parent") }
                val uniqueIdx = stmts.indexOfFirst { it.contains("uq_p3_mig_parent_code") }
                val createChildIdx = stmts.indexOfFirst { it.contains("CREATE TABLE", ignoreCase = true) && it.contains("p3_mig_child") }
                val nonUniqueIdx = stmts.indexOfFirst { it.contains("idx_p3_mig_parent_note") }

                assertTrue(createParentIdx in 0 until uniqueIdx, "Expected CREATE parent before UNIQUE: $stmts")
                assertTrue(uniqueIdx < createChildIdx, "Expected UNIQUE before CREATE child: $stmts")
                assertTrue(createChildIdx < nonUniqueIdx, "Expected CREATE child before non-unique index: $stmts")
            }
        } finally {
            pgDb.close()
        }

        // P3-H34: Oracle separate ADD CONSTRAINT ... PRIMARY KEY on existing table precedes child CREATE TABLE
        val oracleDb = KmpDatabase.connect(
            FakeMigrationDriver(
                dialect = OracleDialect(),
                identifierManager = DefaultIdentifierManager.postgres(),
                existingTables = listOf("p3_oracle_pk_parent"),
                existingColumns = mapOf("p3_oracle_pk_parent" to listOf(colMeta("existing")))
            )
        )
        try {
            suspendTransaction(oracleDb) {
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(OraclePkChild, OraclePkParent, withLogs = false)
                val pkIdx = stmts.indexOfFirst { it.contains("PRIMARY KEY", ignoreCase = true) }
                val childIdx = stmts.indexOfFirst { it.contains("CREATE TABLE", ignoreCase = true) && it.contains("p3_oracle_pk_child", ignoreCase = true) }
                assertTrue(pkIdx >= 0 && childIdx >= 0, "Expected PK and child CREATE TABLE in: $stmts")
                assertTrue(pkIdx < childIdx, "Expected PRIMARY KEY constraint before child CREATE TABLE: $stmts")
            }
        } finally {
            oracleDb.close()
        }
    }

    @Test
    fun testQuotedIdentifierHelperAndColumnMatching() = runTest {
        // P3-M43: identifier quote parsing avoids double-unquoting and rejects malformed/dotted pairs
        assertTrue("\"UserId\"".isQuotedIdentifier())
        assertEquals("UserId", "\"UserId\"".unquoteSingleOuter())
        assertTrue("\"\"\"foo\"\"\"".isQuotedIdentifier())
        assertEquals("\"foo\"", "\"\"\"foo\"\"\"".unquoteSingleOuter())
        assertTrue("\"a\"\"b\"".isQuotedIdentifier())
        assertEquals("a\"b", "\"a\"\"b\"".unquoteSingleOuter())
        assertFalse("\"a\".\"b\"".isQuotedIdentifier())
        assertEquals("\"a\".\"b\"", "\"a\".\"b\"".unquoteSingleOuter())
        assertFalse("\"a\"b\"".isQuotedIdentifier())
        assertFalse("\"".isQuotedIdentifier())
        assertTrue("`[col]`".isQuotedIdentifier())
        assertEquals("[col]", "`[col]`".unquoteSingleOuter())
        assertTrue("[a]]b]".isQuotedIdentifier())
        assertEquals("a]b", "[a]]b]".unquoteSingleOuter())
        assertFalse("[a][b]".isQuotedIdentifier())

        // P3-M43: explicitly quoted column matches case-sensitively even when preserveIdentifierCasing = false
        val mismatchedDb = KmpDatabase.connect(
            FakeMigrationDriver(
                dialect = PostgreSQLDialect(),
                identifierManager = DefaultIdentifierManager.postgres(),
                existingTables = listOf("p3_quoted_cols"),
                existingColumns = mapOf("p3_quoted_cols" to listOf(colMeta("id"), colMeta("userid"), colMeta("foo")))
            ),
            config = DatabaseConfig { preserveIdentifierCasing = false }
        )
        try {
            suspendTransaction(mismatchedDb) {
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(QuotedColTable, withLogs = false)
                assertTrue(stmts.any { it.contains("ADD", ignoreCase = true) && it.contains("UserId") }, "Expected ADD UserId: $stmts")
                assertTrue(stmts.any { it.contains("DROP COLUMN", ignoreCase = true) && it.contains("userid") }, "Expected DROP userid: $stmts")
                assertTrue(stmts.any { it.contains("DROP COLUMN", ignoreCase = true) && it.contains("foo") }, "Expected DROP foo (not double-unquoted): $stmts")
            }
        } finally {
            mismatchedDb.close()
        }

        val matchedDb = KmpDatabase.connect(
            FakeMigrationDriver(
                dialect = PostgreSQLDialect(),
                identifierManager = DefaultIdentifierManager.postgres(),
                existingTables = listOf("p3_quoted_cols"),
                existingColumns = mapOf("p3_quoted_cols" to listOf(colMeta("id"), colMeta("UserId"), colMeta("\"foo\"")))
            ),
            config = DatabaseConfig { preserveIdentifierCasing = false }
        )
        try {
            suspendTransaction(matchedDb) {
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(QuotedColTable, withLogs = false)
                assertTrue(stmts.isEmpty(), "Expected exact match for quoted columns without double-unquoting, got: $stmts")
            }
        } finally {
            matchedDb.close()
        }
    }

    @Test
    fun testInlineCommentDialectSkipsDuplicateSetColumnComment() = runTest {
        // P3-M70
        val mysqlDb = KmpDatabase.connect(
            FakeMigrationDriver(
                dialect = MysqlDialect(),
                identifierManager = DefaultIdentifierManager.mysql(),
                version = Version.from("8.0.36"),
                existingTables = listOf("p3_commented"),
                existingColumns = mapOf("p3_commented" to listOf(colMeta("id")))
            )
        )
        try {
            suspendTransaction(mysqlDb) {
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(CommentedTable, withLogs = false)
                assertTrue(stmts.any { it.contains("COMMENT 'User bio'") }, "Expected inline comment in MySQL ADD: $stmts")
                assertTrue(stmts.none { it.contains("MODIFY COLUMN", ignoreCase = true) }, "Must not emit duplicate MODIFY COLUMN: $stmts")
            }
        } finally {
            mysqlDb.close()
        }

        val pgDb = KmpDatabase.connect(
            FakeMigrationDriver(
                dialect = PostgreSQLDialect(),
                identifierManager = DefaultIdentifierManager.postgres(),
                existingTables = listOf("p3_commented"),
                existingColumns = mapOf("p3_commented" to listOf(colMeta("id")))
            )
        )
        try {
            suspendTransaction(pgDb) {
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(CommentedTable, withLogs = false)
                assertTrue(stmts.any { it.startsWith("COMMENT ON COLUMN", ignoreCase = true) }, "Expected COMMENT ON COLUMN on PostgreSQL: $stmts")
            }
        } finally {
            pgDb.close()
        }
    }

    @Test
    fun testScriptNameMaxLengthAndTargetDirectoryChecks() = runTest {
        // P3-M72
        assertEquals(255, MigrationUtilityApi.MAX_SCRIPT_NAME_LENGTH)
        val ok251 = "a".repeat(251)
        assertEquals("$ok251.sql", Helper.checkName(ok251))
        assertEquals("$ok251.sql", Helper.checkName("$ok251.sql"))
        assertFailsWith<IllegalArgumentException> { Helper.checkName("a".repeat(252)) }
        assertFailsWith<IllegalArgumentException> { Helper.checkName("a".repeat(252) + ".sql") }

        val driver = FakeMigrationDriver(PostgreSQLDialect(), DefaultIdentifierManager.postgres())
        val db = KmpDatabase.connect(driver)
        val missingDir = Path(SystemTemporaryDirectory, "exposed_p3_mig_missing_${Uuid.random()}")
        val existingDir = Path(SystemTemporaryDirectory, "exposed_p3_mig_dir_${Uuid.random()}")
        val blockingSubdir = Path(existingDir, "V1.sql")
        try {
            suspendTransaction(db) {
                // Must reject >255 BEFORE opening DB connection or creating scriptDirectory
                assertFailsWith<IllegalArgumentException> {
                    MigrationUtils.generateMigrationScript(
                        MissingParent,
                        scriptDirectory = missingDir.toString(),
                        scriptName = "a".repeat(252),
                        withLogs = false
                    )
                }
                assertEquals(0, driver.openCount, "Oversized scriptName must fail before DB queries")
                assertFalse(SystemFileSystem.exists(missingDir), "Oversized scriptName must fail before dir creation")

                // P3-M71: existing non-regular entry (directory) rejected; regular file allowed
                SystemFileSystem.createDirectories(blockingSubdir)
                assertFailsWith<IllegalArgumentException> {
                    MigrationUtils.generateMigrationScript(
                        MissingParent,
                        scriptDirectory = existingDir.toString(),
                        scriptName = "V1",
                        withLogs = false
                    )
                }
                val validPath = MigrationUtils.generateMigrationScript(
                    MissingParent,
                    scriptDirectory = existingDir.toString(),
                    scriptName = "V2",
                    withLogs = false
                )
                assertTrue(SystemFileSystem.exists(validPath))
            }
        } finally {
            SystemFileSystem.delete(Path(existingDir, "V2.sql"), mustExist = false)
            SystemFileSystem.delete(blockingSubdir, mustExist = false)
            SystemFileSystem.delete(existingDir, mustExist = false)
            SystemFileSystem.delete(missingDir, mustExist = false)
            db.close()
        }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testSequenceFiltersRequireTransactionAndRespectCasing() = runTest {
        // P3-L42: fails fast outside thread-local transaction
        assertFailsWith<IllegalStateException> { Helper.missingSeqs(setOf("my_seq"), SeqTable) }
        assertFailsWith<IllegalStateException> { Helper.unmappedSeqs(setOf("my_seq"), SeqTable) }

        val insensitiveDb = KmpDatabase.connect(
            SqliteDriver(":memory:"),
            config = DatabaseConfig { preserveIdentifierCasing = false }
        )
        try {
            suspendTransaction(insensitiveDb) {
                withThreadLocalTransaction(this) {
                    assertTrue(Helper.missingSeqs(setOf("my_seq"), SeqTable).isEmpty())
                    assertTrue(Helper.unmappedSeqs(setOf("my_seq"), SeqTable).isEmpty())

                    // Explicitly quoted sequence remains case-sensitive
                    assertEquals(1, Helper.missingSeqs(setOf("myseq"), QuotedSeqTable).size)
                    assertEquals(1, Helper.unmappedSeqs(setOf("myseq"), QuotedSeqTable).size)
                    assertTrue(Helper.missingSeqs(setOf("MySeq"), QuotedSeqTable).isEmpty())
                    assertTrue(Helper.unmappedSeqs(setOf("MySeq"), QuotedSeqTable).isEmpty())
                }
            }
        } finally {
            insensitiveDb.close()
        }

        val sensitiveDb = KmpDatabase.connect(
            SqliteDriver(":memory:"),
            config = DatabaseConfig { preserveIdentifierCasing = true }
        )
        try {
            suspendTransaction(sensitiveDb) {
                withThreadLocalTransaction(this) {
                    assertEquals(1, Helper.missingSeqs(setOf("my_seq"), SeqTable).size)
                    assertEquals(1, Helper.unmappedSeqs(setOf("my_seq"), SeqTable).size)
                    assertTrue(Helper.missingSeqs(setOf("MY_SEQ"), SeqTable).isEmpty())
                    assertTrue(Helper.unmappedSeqs(setOf("MY_SEQ"), SeqTable).isEmpty())
                }
            }
        } finally {
            sensitiveDb.close()
        }
    }
}
