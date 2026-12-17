package org.jetbrains.exposed.v1.migration.core

import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*
import kotlin.uuid.Uuid

class AuditRemediationPass2MigrationTest {

    @OptIn(InternalApi::class)
    private object TestHelper : MigrationUtilityApi() {
        fun checkName(name: String): String = validateScriptName(name)
    }

    object ParentV1 : IntIdTable("p2_mig_parent") {
        val name = varchar("name", 64)
    }

    object ParentV2 : IntIdTable("p2_mig_parent") {
        val name = varchar("name", 64)
        val code = varchar("code", 32).default("").uniqueIndex("uq_p2_mig_parent_code")
    }

    object MissingChild : IntIdTable("p2_mig_child") {
        val parentCode = varchar("parent_code", 32).references(ParentV2.code)
    }

    object LowerTable : IntIdTable("p2_case_tbl") {
        val title = varchar("title", 32)
    }

    object MixedCaseTable : IntIdTable("P2_Case_Tbl") {
        val title = varchar("title", 32)
    }

    @Test
    fun testValidateScriptNameStrictAllowlistAndReservedNames() {
        assertEquals("V1__init.sql", TestHelper.checkName("V1__init"))
        assertEquals("V1.2_add-users.sql", TestHelper.checkName("V1.2_add-users.sql"))
        assertEquals("V2.SQL", TestHelper.checkName("V2.SQL"))

        val rejected = listOf(
            "",
            "   ",
            ".",
            "..",
            ".hidden",
            ".hidden.sql",
            "trailing.",
            "a..b.sql",
            "../escape.sql",
            "dir/file.sql",
            "dir\\file.sql",
            "C:foo.sql",
            "a.sql:stream",
            "a\nb.sql",
            "a\rb.sql",
            "a\u0000b.sql",
            "space name.sql",
            "CON",
            "con.sql",
            "PRN.sql",
            "AUX",
            "NUL.sql",
            "COM1",
            "com9.sql",
            "LPT1.txt",
            "lpt9.sql"
        )
        for (bad in rejected) {
            assertFailsWith<IllegalArgumentException>("Expected script name '$bad' to be rejected") {
                TestHelper.checkName(bad)
            }
        }
    }

    @Test
    fun testReadMigrationScriptEnforcesMaxBytes() {
        val tempDir = Path(SystemTemporaryDirectory, "exposed_p2_mig_${Uuid.random()}")
        SystemFileSystem.createDirectories(tempDir)
        val scriptPath = Path(tempDir, "sample.sql")
        try {
            val content = "SELECT 1;\nSELECT 2;\n" // 20 ASCII bytes
            SystemFileSystem.sink(scriptPath).buffered().use { it.writeString(content) }

            assertEquals(content, MigrationUtils.readMigrationScript(scriptPath, maxBytes = 20L))
            assertEquals(content, MigrationUtils.readMigrationScript(scriptPath, maxBytes = 1024L))
            assertEquals(content, MigrationUtils.readMigrationScript(scriptPath.toString(), maxBytes = 20L))

            assertFailsWith<IllegalArgumentException> {
                MigrationUtils.readMigrationScript(scriptPath, maxBytes = 19L)
            }
            assertFailsWith<IllegalArgumentException> {
                MigrationUtils.readMigrationScript(scriptPath, maxBytes = 0L)
            }
            assertFailsWith<IllegalArgumentException> {
                MigrationUtils.readMigrationScript(scriptPath, maxBytes = -1L)
            }
        } finally {
            SystemFileSystem.delete(scriptPath, mustExist = false)
            SystemFileSystem.delete(tempDir, mustExist = false)
        }
    }

    @Test
    fun testGlobalDdlOrderingAndPreserveIdentifierCasing() = runTest {
        // 1. Existing-table ADD COLUMN (and its unique index) precedes missing-table referencing it (and any FK constraint)
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(ParentV1)
                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(
                    MissingChild,
                    ParentV2,
                    withLogs = false
                )
                val addColIdx = stmts.indexOfFirst {
                    it.contains("p2_mig_parent", ignoreCase = true) && it.contains("ADD", ignoreCase = true) && it.contains("code", ignoreCase = true)
                }
                val createChildIdx = stmts.indexOfFirst {
                    it.contains("CREATE TABLE", ignoreCase = true) && it.contains("p2_mig_child", ignoreCase = true)
                }
                val createIndexIdx = stmts.indexOfFirst {
                    it.contains("CREATE", ignoreCase = true) && it.contains("INDEX", ignoreCase = true) && it.contains("uq_p2_mig_parent_code", ignoreCase = true)
                }
                val fkAlterIdx = stmts.indexOfFirst {
                    it.contains("ALTER TABLE", ignoreCase = true) && it.contains("ADD CONSTRAINT", ignoreCase = true)
                }
                assertTrue(addColIdx >= 0, "Expected ADD COLUMN statement in: $stmts")
                assertTrue(createChildIdx >= 0, "Expected CREATE TABLE statement for MissingChild in: $stmts")
                assertTrue(addColIdx < createChildIdx, "Expected ADD COLUMN before CREATE TABLE MissingChild: $stmts")
                if (createIndexIdx >= 0) {
                    assertTrue(addColIdx < createIndexIdx, "Expected ADD COLUMN before CREATE UNIQUE INDEX: $stmts")
                    assertTrue(createIndexIdx < createChildIdx, "Expected CREATE UNIQUE INDEX before CREATE TABLE MissingChild: $stmts")
                }
                if (fkAlterIdx >= 0) {
                    assertTrue(addColIdx < fkAlterIdx, "Expected ADD COLUMN before deferred FK constraint: $stmts")
                }
                for (sql in stmts) {
                    exec(sql)
                }
                assertTrue(
                    MigrationUtils.statementsRequiredForDatabaseMigration(MissingChild, ParentV2, withLogs = false).isEmpty()
                )
            }
        } finally {
            db.close()
        }

        // 2. preserveIdentifierCasing = true treats differing case as distinct table
        val caseDb = KmpDatabase.connect(
            SqliteDriver(":memory:"),
            config = DatabaseConfig { preserveIdentifierCasing = true }
        )
        try {
            suspendTransaction(caseDb) {
                SchemaUtils.create(LowerTable)
                val diffSame = MigrationUtils.statementsRequiredForDatabaseMigration(LowerTable, withLogs = false)
                assertTrue(diffSame.isEmpty(), "Exact-case match should emit no DDL, got: $diffSame")

                val diffMixed = MigrationUtils.statementsRequiredForDatabaseMigration(MixedCaseTable, withLogs = false)
                assertTrue(
                    diffMixed.any { it.contains("CREATE TABLE", ignoreCase = true) && it.contains("P2_Case_Tbl") },
                    "preserveIdentifierCasing=true should detect P2_Case_Tbl as missing when only p2_case_tbl exists: $diffMixed"
                )
            }
        } finally {
            caseDb.close()
        }
    }

    @Test
    fun testGenerateMigrationScriptWritesConfinedFileAndRejectsInvalidDir() = runTest {
        val tempDir = Path(SystemTemporaryDirectory, "exposed_p2_gen_${Uuid.random()}")
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                assertFailsWith<IllegalArgumentException> {
                    MigrationUtils.generateMigrationScript(ParentV1, scriptDirectory = "   ", scriptName = "V1")
                }
                assertFailsWith<IllegalArgumentException> {
                    MigrationUtils.generateMigrationScript(ParentV1, scriptDirectory = "/tmp/bad\u0000dir", scriptName = "V1")
                }
                val written = MigrationUtils.generateMigrationScript(
                    ParentV1,
                    scriptDirectory = tempDir.toString(),
                    scriptName = "V1__create_parent",
                    withLogs = false
                )
                assertEquals("V1__create_parent.sql", written.name)
                val content = MigrationUtils.readMigrationScript(written)
                assertTrue(content.contains("CREATE TABLE", ignoreCase = true))
                // Re-writing an existing regular file inside scriptDirectory succeeds
                val rewritten = MigrationUtils.generateMigrationScript(
                    ParentV1,
                    scriptDirectory = tempDir.toString(),
                    scriptName = "V1__create_parent.sql",
                    withLogs = false
                )
                assertEquals(written, rewritten)
            }
        } finally {
            SystemFileSystem.delete(Path(tempDir, "V1__create_parent.sql"), mustExist = false)
            SystemFileSystem.delete(tempDir, mustExist = false)
        }
    }
}
