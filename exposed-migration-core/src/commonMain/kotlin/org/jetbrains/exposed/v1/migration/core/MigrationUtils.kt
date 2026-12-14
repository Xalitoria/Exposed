package org.jetbrains.exposed.v1.migration.core

import kotlinx.io.files.Path
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.currentKmpTransaction

/**
 * Pure Kotlin Multiplatform database schema migration utility backed by `exposed-driver`.
 *
 * Inspects the active [org.jetbrains.exposed.v1.driver.KmpTransaction] database metadata to compute
 * missing tables, missing columns/indexes/constraints, and unmapped columns, and writes formatted
 * `.sql` migration scripts using `kotlinx-io`.
 */
object MigrationUtils : MigrationUtilityApi() {

    /**
     * Returns the ordered list of SQL DDL statements required to bring the current database schema
     * in line with the supplied [tables] definitions (creating missing tables/indexes/constraints,
     * adding missing columns, and dropping unmapped columns where supported by the dialect).
     */
    @OptIn(InternalApi::class)
    suspend fun statementsRequiredForDatabaseMigration(
        vararg tables: Table,
        withLogs: Boolean = true
    ): List<String> {
        if (tables.isEmpty()) return emptyList()
        val tx = currentKmpTransaction()
        val conn = tx.connection()
        val sortedTables = SchemaUtils.sortTablesByReferences(tables.toList())
        val existingTablesBySchema = HashMap<String?, Set<String>>()

        suspend fun existingTablesFor(schema: String?): Set<String> =
            existingTablesBySchema.getOrPut(schema) {
                conn.listTables(schema).map { it.lowercase() }.toSet()
            }

        val missingTables = mutableListOf<Table>()
        val existingTables = mutableListOf<Table>()
        for (table in sortedTables) {
            val schema = table.schemaName?.takeIf { it.isNotBlank() }
            val existing = existingTablesFor(schema)
            if (table.tableNameWithoutSchemeSanitized.lowercase() in existing) {
                existingTables.add(table)
            } else {
                missingTables.add(table)
            }
        }

        val statements = mutableListOf<String>()

        // 1. Missing tables: CREATE SEQUENCE / CREATE TABLE / CREATE INDEX first, then deferred FK ALTERs & COMMENTs
        if (missingTables.isNotEmpty()) {
            val createAndIndexStmts = mutableListOf<String>()
            val alterAndCommentStmts = mutableListOf<String>()
            for (table in missingTables) {
                for (stmt in table.ddl) {
                    if (stmt.isBlank()) continue
                    val upper = stmt.trimStart().uppercase()
                    if (upper.startsWith("ALTER TABLE") || upper.startsWith("COMMENT ")) {
                        alterAndCommentStmts.add(stmt)
                    } else {
                        createAndIndexStmts.add(stmt)
                    }
                }
                for (index in table.indices) {
                    for (stmt in index.createStatement()) {
                        if (stmt.isNotBlank()) createAndIndexStmts.add(stmt)
                    }
                }
            }
            statements.addAll(createAndIndexStmts)
            statements.addAll(alterAndCommentStmts)
        }

        // 2. Existing tables: missing columns & unmapped columns
        if (existingTables.isNotEmpty()) {
            statements.addAll(SchemaUtils.addMissingColumnsStatements(*existingTables.toTypedArray()))
            for (table in existingTables) {
                val schema = table.schemaName?.takeIf { it.isNotBlank() }
                val dbCols = conn.tableColumns(table.tableNameWithoutSchemeSanitized, schema)
                table.mapUnmappedColumnStatementsTo(statements, dbCols)
            }
        }

        if (withLogs && statements.isNotEmpty()) {
            exposedLogger.info("MigrationUtils generated ${statements.size} DDL statement(s).")
        }
        return statements
    }

    /**
     * Returns `ALTER TABLE ... DROP COLUMN ...` statements for columns present in the database
     * that are no longer defined on the given [tables].
     */
    @OptIn(InternalApi::class)
    suspend fun dropUnmappedColumnsStatements(vararg tables: Table): List<String> {
        if (tables.isEmpty()) return emptyList()
        val tx = currentKmpTransaction()
        val conn = tx.connection()
        val statements = mutableListOf<String>()
        for (table in tables) {
            val schema = table.schemaName?.takeIf { it.isNotBlank() }
            val existing = conn.listTables(schema).map { it.lowercase() }.toSet()
            if (table.tableNameWithoutSchemeSanitized.lowercase() in existing) {
                val dbCols = conn.tableColumns(table.tableNameWithoutSchemeSanitized, schema)
                table.mapUnmappedColumnStatementsTo(statements, dbCols)
            }
        }
        return statements
    }

    /**
     * Generates a formatted `.sql` migration script file for [tables] inside [scriptDirectory]
     * with filename [scriptName] (automatically validated against path traversal).
     */
    @OptIn(InternalApi::class)
    suspend fun generateMigrationScript(
        vararg tables: Table,
        scriptDirectory: String,
        scriptName: String,
        withLogs: Boolean = true
    ): Path {
        require(scriptDirectory.isNotBlank()) { "scriptDirectory must not be blank" }
        require('\u0000' !in scriptDirectory) { "scriptDirectory must not contain NUL byte" }
        val safeName = validateScriptName(scriptName)
        val statements = statementsRequiredForDatabaseMigration(*tables, withLogs = withLogs)
        val normalizedDir = scriptDirectory.trimEnd('/', '\\')
        val targetPath = "$normalizedDir/$safeName"
        return statements.writeMigrationScriptTo(targetPath)
    }
}
