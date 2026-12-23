package org.jetbrains.exposed.v1.migration.core

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.exposedLogger
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.currentCoroutineKmpTransaction

/**
 * Pure Kotlin Multiplatform database schema migration utility backed by `exposed-driver`.
 *
 * Inspects the active coroutine [org.jetbrains.exposed.v1.driver.KmpTransaction] catalog metadata to generate
 * DDL statements for missing tables, newly added columns, and unmapped columns, and writes formatted `.sql`
 * migration scripts via `kotlinx-io`.
 */
object MigrationUtils : MigrationUtilityApi() {

    // Keep `\]` escaped inside `[^\]]`: ECMA-262 (Kotlin/JS) parses unescaped `[^]]` as `[^]` followed by `]`.
    @Suppress("RegExpRedundantEscape")
    private val PRIMARY_OR_UNIQUE_CONSTRAINT_REGEX = Regex(
        """\bADD\s+(?:CONSTRAINT\s+(?:"(?:""|[^"])*"|`(?:``|[^`])*`|\[(?:\]\]|[^\]])*\]|\S+)\s+)?(?:PRIMARY\s+KEY|UNIQUE)\s*\("""
    )

    private fun isPrimaryOrUniqueConstraint(upper: String): Boolean =
        upper.startsWith("ALTER TABLE") &&
            " FOREIGN KEY" !in upper &&
            " REFERENCES " !in upper &&
            PRIMARY_OR_UNIQUE_CONSTRAINT_REGEX.containsMatchIn(upper)

    private fun isInlineCommentDialect(dialect: DatabaseDialect): Boolean =
        dialect is MysqlDialect || (
            dialect is H2Dialect && (
                dialect.h2Mode == H2Dialect.H2CompatibilityMode.MySQL ||
                    dialect.h2Mode == H2Dialect.H2CompatibilityMode.MariaDB
                )
            )

    private fun Table.unquotedSchemaName(): String? =
        schemaName?.unquoteSingleOuter()?.takeIf { it.isNotEmpty() }

    /**
     * Returns the globally ordered list of SQL DDL statements required to bring the current database schema
     * closer to the supplied [tables] definitions.
     *
     * ### What is emitted
     * - **Missing tables:** sequences, `CREATE TABLE`, indexes, constraints, and comments defined by `table.ddl`
     *   and `table.indices`.
     * - **Existing tables (missing columns):** when supported by the dialect (`supportsAlterTableWithAddColumn`),
     *   `ALTER TABLE ... ADD` statements for columns absent from the database, along with comments, indexes
     *   touching those newly added columns, and foreign-key constraints for newly added columns (skipped on SQLite,
     *   which does not support `ALTER TABLE ... ADD CONSTRAINT`).
     * - **Existing tables (unmapped columns):** when supported by the dialect (`supportsAlterTableWithDropColumn`),
     *   `ALTER TABLE ... DROP COLUMN` statements for database columns absent from the table definition.
     *
     * ### What is **not** emitted
     * - Alterations to existing column types, lengths, nullability, defaults, or comments.
     * - Table or column renames (a rename appears as add + drop).
     * - Indexes or constraints added/dropped solely on already-existing columns.
     * - Standalone unreferenced sequence creations or drops.
     *
     * ### Ordering and matching
     * Statements are partitioned globally across both missing and existing tables:
     * 1. `CREATE SEQUENCE`, `CREATE TABLE`, `ADD COLUMN`, and `PRIMARY KEY` / `UNIQUE` constraints & indexes
     *    (emitted alongside their owning table in FK dependency order so dependent inline FKs always find them)
     * 2. Non-unique `CREATE INDEX` statements
     * 3. Deferred `ALTER TABLE ... ADD CONSTRAINT` (e.g. foreign keys) / `COMMENT` statements
     * 4. `ALTER TABLE ... DROP COLUMN` statements
     *
     * Table and column matching respects `DatabaseConfig.preserveIdentifierCasing` and explicitly quoted names,
     * matching [SchemaUtils]. Catalog lookups (`listTables` and `tableColumns`) are cached once per distinct
     * schema and existing table.
     */
    @OptIn(InternalApi::class)
    suspend fun statementsRequiredForDatabaseMigration(
        vararg tables: Table,
        withLogs: Boolean = true
    ): List<String> {
        if (tables.isEmpty()) return emptyList()
        val tx = currentCoroutineKmpTransaction()
        val conn = tx.connection()
        val preserveCasing = tx.db.config.preserveIdentifierCasing
        val sortedTables = SchemaUtils.sortTablesByReferences(tables.toList())

        val existingTablesBySchema = HashMap<String?, List<String>>()
        val tableColumnsByKey = HashMap<Pair<String?, String>, List<ColumnMetadata>>()
        val matchedNameByTable = HashMap<Table, String?>()

        for (table in sortedTables) {
            val schema = table.unquotedSchemaName()
            val existingTables = existingTablesBySchema.getOrPut(schema) {
                conn.listTables(schema)
            }
            val matchedName = existingTables.firstOrNull {
                SchemaUtils.matchesTableName(table, it, preserveCasing)
            }
            matchedNameByTable[table] = matchedName
            if (matchedName != null) {
                val key = schema to matchedName
                if (key !in tableColumnsByKey) {
                    tableColumnsByKey[key] = conn.tableColumns(matchedName, schema)
                }
            }
        }

        val statements = withThreadLocalTransaction(tx) {
            val tableAndColumnStmts = mutableListOf<String>()
            val indexStmts = mutableListOf<String>()
            val deferredStmts = mutableListOf<String>()
            val dropColumnStmts = mutableListOf<String>()

            for (table in sortedTables) {
                val matchedName = matchedNameByTable[table]
                if (matchedName == null) {
                    for (stmt in table.ddl) {
                        if (stmt.isBlank()) continue
                        val upper = stmt.trimStart().uppercase()
                        when {
                            upper.startsWith("COMMENT ") -> deferredStmts.add(stmt)
                            isPrimaryOrUniqueConstraint(upper) || upper.startsWith("CREATE UNIQUE INDEX") ->
                                tableAndColumnStmts.add(stmt)
                            upper.startsWith("ALTER TABLE") -> deferredStmts.add(stmt)
                            upper.startsWith("CREATE INDEX") -> indexStmts.add(stmt)
                            else -> tableAndColumnStmts.add(stmt)
                        }
                    }
                    for (index in table.indices) {
                        val dest = if (index.unique) tableAndColumnStmts else indexStmts
                        for (stmt in index.createStatement()) {
                            if (stmt.isNotBlank()) dest.add(stmt)
                        }
                    }
                } else {
                    val dbCols = tableColumnsByKey[table.unquotedSchemaName() to matchedName].orEmpty()
                    if (tx.db.supportsAlterTableWithAddColumn) {
                        val exactExistingColNames = HashSet<String>(dbCols.size)
                        val lowerExistingColNames = if (preserveCasing) null else HashSet<String>(dbCols.size)
                        for ((name) in dbCols) {
                            exactExistingColNames.add(name)
                            lowerExistingColNames?.add(name.lowercase())
                        }
                        val inlineComments = isInlineCommentDialect(tx.db.dialect)
                        val addedColumns = LinkedHashSet<Column<*>>()
                        for (column in table.columns) {
                            val expectedCol = column.name.unquoteSingleOuter()
                            val caseSensitive = preserveCasing || column.name.isQuotedIdentifier()
                            val exists = if (caseSensitive) {
                                expectedCol in exactExistingColNames
                            } else {
                                expectedCol.lowercase() in lowerExistingColNames!!
                            }
                            if (!exists) {
                                addedColumns.add(column)
                                for (stmt in column.createStatement()) {
                                    if (stmt.isBlank()) continue
                                    val upper = stmt.trimStart().uppercase()
                                    when {
                                        upper.startsWith("COMMENT ") -> deferredStmts.add(stmt)
                                        isPrimaryOrUniqueConstraint(upper) || upper.startsWith("CREATE UNIQUE INDEX") ->
                                            tableAndColumnStmts.add(stmt)
                                        upper.startsWith("ALTER TABLE") &&
                                            (" ADD CONSTRAINT " in upper || " ADD FOREIGN KEY " in upper) ->
                                            deferredStmts.add(stmt)
                                        upper.startsWith("CREATE INDEX") -> indexStmts.add(stmt)
                                        else -> tableAndColumnStmts.add(stmt)
                                    }
                                }
                                if (!inlineComments) {
                                    column.comment()?.let { commentText ->
                                        for (stmt in tx.db.dialect.setColumnComment(column, commentText)) {
                                            if (stmt.isNotBlank()) deferredStmts.add(stmt)
                                        }
                                    }
                                }
                            }
                        }
                        if (addedColumns.isNotEmpty()) {
                            for (index in table.indices) {
                                if (index.columns.any { it in addedColumns }) {
                                    val dest = if (index.unique) tableAndColumnStmts else indexStmts
                                    for (stmt in index.createStatement()) {
                                        if (stmt.isNotBlank()) dest.add(stmt)
                                    }
                                }
                            }
                            if (tx.db.dialect !is SQLiteDialect) {
                                for (fk in table.foreignKeys) {
                                    if (fk.from.any { it in addedColumns }) {
                                        for (stmt in fk.createStatement()) {
                                            if (stmt.isNotBlank()) deferredStmts.add(stmt)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    table.mapUnmappedColumnStatementsTo(dropColumnStmts, dbCols)
                }
            }

            buildList(tableAndColumnStmts.size + indexStmts.size + deferredStmts.size + dropColumnStmts.size) {
                addAll(tableAndColumnStmts)
                addAll(indexStmts)
                addAll(deferredStmts)
                addAll(dropColumnStmts)
            }
        }

        if (withLogs && statements.isNotEmpty()) {
            exposedLogger.info("MigrationUtils generated ${statements.size} DDL statement(s).")
        }
        return statements
    }

    /**
     * Returns `ALTER TABLE ... DROP COLUMN ...` statements for columns present in the database
     * that are no longer defined on the given [tables], respecting `DatabaseConfig.preserveIdentifierCasing`
     * and caching `listTables`/`tableColumns` per distinct schema and existing table.
     */
    @OptIn(InternalApi::class)
    suspend fun dropUnmappedColumnsStatements(vararg tables: Table): List<String> {
        if (tables.isEmpty()) return emptyList()
        val tx = currentCoroutineKmpTransaction()
        val conn = tx.connection()
        val preserveCasing = tx.db.config.preserveIdentifierCasing
        val uniqueTables = tables.distinct()

        val existingTablesBySchema = HashMap<String?, List<String>>()
        val tableColumnsByKey = HashMap<Pair<String?, String>, List<ColumnMetadata>>()
        val matchedEntries = mutableListOf<Pair<Table, List<ColumnMetadata>>>()

        for (table in uniqueTables) {
            val schema = table.unquotedSchemaName()
            val existingTables = existingTablesBySchema.getOrPut(schema) {
                conn.listTables(schema)
            }
            val matchedName = existingTables.firstOrNull {
                SchemaUtils.matchesTableName(table, it, preserveCasing)
            }
            if (matchedName != null) {
                val dbCols = tableColumnsByKey.getOrPut(schema to matchedName) {
                    conn.tableColumns(matchedName, schema)
                }
                matchedEntries.add(table to dbCols)
            }
        }

        return withThreadLocalTransaction(tx) {
            val statements = mutableListOf<String>()
            for ((table, dbCols) in matchedEntries) {
                table.mapUnmappedColumnStatementsTo(statements, dbCols)
            }
            statements
        }
    }

    /**
     * Generates a formatted `.sql` migration script file for [tables] inside [scriptDirectory]
     * with filename [scriptName] (validated via [validateScriptName]).
     *
     * ### Path-safety guarantees
     * - Rejects blank [scriptDirectory] or NUL bytes.
     * - Restricts [scriptName] to `^[A-Za-z0-9._-]+$` (rejecting separators, colons, `.`/`..`,
     *   leading/trailing dots, control characters, and Windows reserved device names).
     * - Resolves [scriptDirectory] canonically via [kotlinx.io.files.FileSystem.resolve] after creating it,
     *   confirms the target's parent resolves to that directory, and if the target already exists,
     *   verifies it is a regular file resolving strictly to the same entry inside [scriptDirectory]
     *   (rejecting escaping and intra-directory symlinks). When `metadataOrNull` returns `null`, also
     *   checks directory entries via [kotlinx.io.files.FileSystem.list] to reject pre-existing dangling symlinks.
     * - **Limitation:** `kotlinx-io` does not expose `O_NOFOLLOW`, so concurrent filesystem TOCTOU
     *   swaps between validation and opening the sink cannot be completely eliminated.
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

        val dirPath = Path(scriptDirectory)
        SystemFileSystem.createDirectories(dirPath)
        val resolvedDir = SystemFileSystem.resolve(dirPath)
        require(SystemFileSystem.metadataOrNull(resolvedDir)?.isDirectory == true) {
            "scriptDirectory is not a directory"
        }

        val targetPath = Path(resolvedDir, safeName)
        val parent = targetPath.parent
        require(parent != null && SystemFileSystem.resolve(parent) == resolvedDir) {
            "Migration script target parent escapes scriptDirectory"
        }

        val existingMeta = SystemFileSystem.metadataOrNull(targetPath)
        if (existingMeta != null) {
            require(existingMeta.isRegularFile) {
                "Migration script target already exists and is not a regular file"
            }
            val resolvedTarget = SystemFileSystem.resolve(targetPath)
            require(resolvedTarget.parent == resolvedDir && resolvedTarget.name == safeName) {
                "Migration script target escapes scriptDirectory or points to a symlink"
            }
        } else {
            require(SystemFileSystem.list(resolvedDir).none { it.name == safeName }) {
                "Migration script target already exists as a dangling symlink or non-regular entry"
            }
        }

        val content = statements.formatMigrationScript()
        SystemFileSystem.sink(targetPath).buffered().use { sink ->
            sink.writeString(content)
        }
        return targetPath
    }
}
