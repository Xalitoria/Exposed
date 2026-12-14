package org.jetbrains.exposed.v1.migration.core

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*

class AuditRemediationMigrationTest {

    object UsersV1 : IntIdTable("mig_users") {
        val name = varchar("name", 64)
        val legacy = varchar("legacy", 32).nullable()
    }

    object UsersV2 : IntIdTable("mig_users") {
        val name = varchar("name", 64)
        val email = varchar("email", 128).nullable()
    }

    object NewLogs : IntIdTable("mig_logs") {
        val message = text("message")
    }

    @Test
    fun testMigrationUtilsDetectsMissingTablesMissingColumnsAndUnmappedColumns() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(UsersV1)

                val stmts = MigrationUtils.statementsRequiredForDatabaseMigration(UsersV2, NewLogs, withLogs = false)
                assertTrue(stmts.any { it.contains("CREATE TABLE", ignoreCase = true) && it.contains("mig_logs", ignoreCase = true) })
                assertTrue(stmts.any { it.contains("ALTER TABLE", ignoreCase = true) && it.contains(" ADD ", ignoreCase = true) && it.contains("email", ignoreCase = true) })
                assertTrue(stmts.any { it.contains("DROP COLUMN", ignoreCase = true) && it.contains("legacy", ignoreCase = true) })

                // Applying generated statements succeeds and makes subsequent diff empty
                for (sql in stmts) {
                    exec(sql)
                }
                val after = MigrationUtils.statementsRequiredForDatabaseMigration(UsersV2, NewLogs, withLogs = false)
                assertTrue(after.isEmpty(), "Expected no remaining migration statements, got: $after")
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun testFormatMigrationScriptTrailingWhitespaceAndPathTraversalRejected() = runTest {
        val formatted = with(MigrationUtils) {
            listOf("SELECT 1;   ", "   ", "SELECT 2  ").formatMigrationScript()
        }
        assertEquals("SELECT 1;\nSELECT 2;\n", formatted)

        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                assertFailsWith<IllegalArgumentException> {
                    MigrationUtils.generateMigrationScript(
                        NewLogs,
                        scriptDirectory = "/tmp",
                        scriptName = "../escape.sql"
                    )
                }
                assertFailsWith<IllegalArgumentException> {
                    MigrationUtils.generateMigrationScript(
                        NewLogs,
                        scriptDirectory = "/tmp",
                        scriptName = "nested/escape.sql"
                    )
                }
            }
        } finally {
            db.close()
        }
    }
}
