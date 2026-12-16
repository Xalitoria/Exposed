package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.exceptions.SqlException

/**
 * Pure Kotlin Multiplatform suspending schema management utilities (DDL creation, dropping, inspection).
 */
object SchemaUtils : SchemaUtilityApi() {

    /**
     * Sorts [tables] in foreign-key dependency order (referenced tables before referencing tables),
     * including transitive dependencies through intermediate tables not listed in [tables].
     */
    fun sortTablesByReferences(tables: Iterable<Table>): List<Table> {
        val tableList = tables.toList()
        val tableSet = tableList.toSet()
        val visited = LinkedHashSet<Table>()
        val result = mutableListOf<Table>()

        fun visit(table: Table) {
            if (!visited.add(table)) return
            for (fk in table.foreignKeys) {
                val target = fk.targetTable
                if (target != table) {
                    visit(target)
                }
            }
            if (table in tableSet) {
                result.add(table)
            }
        }

        for (t in tableList) {
            visit(t)
        }
        return result
    }

    @OptIn(InternalApi::class)
    private fun Table.isQuotedName(): Boolean {
        val raw = tableNameWithoutScheme.trim()
        if (raw.length < 2) return false
        return (raw.startsWith('"') && raw.endsWith('"')) ||
            (raw.startsWith('`') && raw.endsWith('`')) ||
            (raw.startsWith('[') && raw.endsWith(']'))
    }

    private fun String.unquoteSingleOuter(): String {
        val trimmed = trim()
        if (trimmed.length < 2) return trimmed
        return when {
            trimmed.startsWith('"') && trimmed.endsWith('"') ->
                trimmed.substring(1, trimmed.length - 1).replace("\"\"", "\"")
            trimmed.startsWith('`') && trimmed.endsWith('`') ->
                trimmed.substring(1, trimmed.length - 1).replace("``", "`")
            trimmed.startsWith('[') && trimmed.endsWith(']') ->
                trimmed.substring(1, trimmed.length - 1).replace("]]", "]")
            else -> trimmed
        }
    }

    private fun Table.unquotedSchemaName(): String? =
        schemaName?.unquoteSingleOuter()?.takeIf { it.isNotEmpty() }

    /**
     * Returns `true` if a catalog-reported [existingName] matches [table], honoring
     * [preserveCasing] and whether [table]'s identifier is explicitly quoted.
     * @suppress
     */
    @InternalApi
    fun matchesTableName(table: Table, existingName: String, preserveCasing: Boolean): Boolean {
        val expected = table.tableNameWithoutScheme.unquoteSingleOuter()
        val caseSensitive = preserveCasing || table.isQuotedName()
        return if (caseSensitive) existingName == expected else existingName.equals(expected, ignoreCase = true)
    }

    @OptIn(InternalApi::class)
    private fun matchesTableName(
        table: Table,
        existingNames: List<String>,
        preserveCasing: Boolean
    ): Boolean = existingNames.any { matchesTableName(table, it, preserveCasing) }

    private suspend fun fetchExistingTablesBySchema(
        tx: KmpTransaction,
        tables: Iterable<Table>
    ): Map<String?, List<String>> {
        val conn = tx.connection()
        val schemas = tables.map { it.unquotedSchemaName() }.distinct()
        return schemas.associateWith { schema -> conn.listTables(schema) }
    }

    /**
     * Partitions DDL statements so sequences, tables, and indexes are created across all tables
     * BEFORE deferred `ALTER TABLE ... ADD CONSTRAINT` (FK) and `COMMENT` statements, ensuring
     * mutual foreign-key cycles (`A <-> B`) succeed cleanly.
     */
    private fun partitionCreateDdl(statements: List<String>): List<String> {
        val phase1 = mutableListOf<String>()
        val phase2 = mutableListOf<String>()
        for (sql in statements) {
            val trimmed = sql.trim()
            if (trimmed.isEmpty()) continue
            val upper = trimmed.uppercase()
            if (upper.startsWith("ALTER TABLE") || upper.startsWith("COMMENT ON")) {
                phase2.add(sql)
            } else {
                phase1.add(sql)
            }
        }
        return phase1 + phase2
    }

    /**
     * Creates all specified [tables] (along with their sequences, indexes, unique indexes, and constraints)
     * if they do not already exist.
     */
    @OptIn(InternalApi::class)
    suspend fun create(vararg tables: Table) {
        if (tables.isEmpty()) return
        val tx = currentCoroutineKmpTransaction()
        val existingBySchema = fetchExistingTablesBySchema(tx, tables.toList())
        val preserveCasing = tx.db.config.preserveIdentifierCasing
        val sorted = sortTablesByReferences(tables.toList())
        val rawStatements = withThreadLocalTransaction(tx) {
            buildList {
                for (table in sorted) {
                    val existing = existingBySchema[table.unquotedSchemaName()].orEmpty()
                    if (!matchesTableName(table, existing, preserveCasing)) {
                        addAll(table.ddl)
                        for (index in table.indices) {
                            addAll(index.createStatement().filter { it.isNotBlank() })
                        }
                    }
                }
            }
        }
        for (sql in partitionCreateDdl(rawStatements)) {
            tx.exec(sql)
        }
    }

    /**
     * Drops all specified [tables] in reverse foreign-key dependency order, handling mutual FK cycles.
     *
     * On SQLite, `PRAGMA foreign_keys` cannot be toggled inside an active transaction, so cyclic drops
     * enable `PRAGMA defer_foreign_keys = ON` (if not already enabled) and clear rows from the target
     * tables before issuing `DROP TABLE` without altering the configured `PRAGMA foreign_keys` setting.
     */
    @OptIn(InternalApi::class)
    suspend fun drop(vararg tables: Table) {
        if (tables.isEmpty()) return
        val tx = currentCoroutineKmpTransaction()
        val tableSet = tables.toSet()
        val sorted = sortTablesByReferences(tables.toList()).reversed()
        val needsSqliteFkDefer = tx.db.dialect is SQLiteDialect && hasForeignKeyCycle(sorted)
        val (preDropFkStatements, sqliteClearStatements, dropStatements) = withThreadLocalTransaction(tx) {
            val fkDrops = mutableListOf<String>()
            // On dialects without DROP TABLE ... CASCADE (like MySQL), drop cyclic FKs first.
            if (tx.db.dialect is MysqlDialect) {
                for (table in sorted) {
                    for (fk in table.foreignKeys) {
                        if (fk.targetTable in tableSet && fk.targetTable != table) {
                            fkDrops.addAll(fk.dropStatement())
                        }
                    }
                }
            }
            val clearStmts = if (needsSqliteFkDefer) {
                sorted.map { "DELETE FROM ${tx.identity(it)}" }
            } else {
                emptyList()
            }
            val tableDrops = sorted.flatMap { it.dropStatement() }
            Triple(fkDrops, clearStmts, tableDrops)
        }
        var previousDeferFk = 1L
        if (needsSqliteFkDefer) {
            previousDeferFk = try {
                tx.exec("PRAGMA defer_foreign_keys") { row ->
                    row.getObject(1, Long::class) ?: 0L
                }.firstOrNull() ?: 0L
            } catch (e: CancellationException) {
                throw e
            } catch (_: SqlException) {
                0L
            }
            if (previousDeferFk == 0L) {
                tx.exec("PRAGMA defer_foreign_keys = ON")
            }
        }
        try {
            for (sql in preDropFkStatements) {
                try {
                    tx.exec(sql)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: SqlException) {
                    // Constraint may already be absent; continue dropping tables.
                }
            }
            for (sql in sqliteClearStatements) {
                try {
                    tx.exec(sql)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: SqlException) {
                    // Table may not exist yet (e.g. DROP TABLE IF EXISTS); continue dropping tables.
                }
            }
            for (sql in dropStatements) {
                tx.exec(sql)
            }
        } finally {
            if (needsSqliteFkDefer && previousDeferFk == 0L) {
                withContext(NonCancellable) {
                    try {
                        tx.exec("PRAGMA defer_foreign_keys = OFF")
                    } catch (_: SqlException) {
                        // Best-effort restore; do not mask an earlier exception.
                    }
                }
            }
        }
    }

    private fun hasForeignKeyCycle(tables: List<Table>): Boolean {
        val set = tables.toSet()
        val state = HashMap<Table, Int>() // 0 = unvisited, 1 = visiting, 2 = done
        fun dfs(t: Table): Boolean {
            state[t] = 1
            for (fk in t.foreignKeys) {
                val target = fk.targetTable
                if (target != t && target in set) {
                    when (state[target] ?: 0) {
                        1 -> return true
                        0 -> if (dfs(target)) return true
                    }
                }
            }
            state[t] = 2
            return false
        }
        return tables.any { (state[it] ?: 0) == 0 && dfs(it) }
    }

    /**
     * Creates one or more database [schemas].
     */
    @OptIn(InternalApi::class)
    suspend fun createSchema(vararg schemas: Schema) {
        val tx = currentCoroutineKmpTransaction()
        val stmts = withThreadLocalTransaction(tx) {
            schemas.flatMap { it.createStatement() }
        }
        for (sql in stmts) {
            tx.exec(sql)
        }
    }

    /**
     * Drops one or more database [schemas].
     */
    @OptIn(InternalApi::class)
    suspend fun dropSchema(vararg schemas: Schema, cascade: Boolean = false) {
        val tx = currentCoroutineKmpTransaction()
        val stmts = withThreadLocalTransaction(tx) {
            schemas.flatMap { it.dropStatement(cascade) }
        }
        for (sql in stmts) {
            tx.exec(sql)
        }
    }

    /**
     * Lists all table names currently present in the database (optionally scoped to [schema]).
     */
    suspend fun listTables(schema: String? = null): List<String> =
        currentCoroutineKmpTransaction().connection().listTables(schema)

    /**
     * Returns `true` if [table] currently exists in the database.
     */
    @OptIn(InternalApi::class)
    suspend fun exists(table: Table): Boolean {
        val tx = currentCoroutineKmpTransaction()
        val existing = tx.connection().listTables(table.unquotedSchemaName())
        return matchesTableName(table, existing, tx.db.config.preserveIdentifierCasing)
    }

    /**
     * Computes DDL statements required to create missing tables (with indexes) and add any columns
     * (plus their indexes, FKs, and comments) defined on [tables] that are missing in the database.
     *
     * Returned statements are ordered so sequences, `CREATE TABLE`, `ADD COLUMN`, and `CREATE INDEX`
     * statements precede deferred `ALTER TABLE` foreign-key and `COMMENT ON` statements.
     *
     * **Note**: This method does not execute the returned statements (see
     * [createMissingTablesAndColumns]), does not alter existing column types/nullability or drop
     * unmapped columns, and skips `ALTER TABLE ... ADD CONSTRAINT` foreign keys for newly added
     * columns on SQLite (which does not support adding FK constraints via `ALTER TABLE`).
     * Table and column matching honors `DatabaseConfig.preserveIdentifierCasing` and explicit quotes.
     */
    @OptIn(InternalApi::class)
    suspend fun addMissingColumnsStatements(vararg tables: Table): List<String> {
        if (tables.isEmpty()) return emptyList()
        val tx = currentCoroutineKmpTransaction()
        val conn = tx.connection()
        val existingBySchema = fetchExistingTablesBySchema(tx, tables.toList())
        val preserveCasing = tx.db.config.preserveIdentifierCasing
        val sorted = sortTablesByReferences(tables.toList())

        val rawStatements = mutableListOf<String>()
        for (table in sorted) {
            val unquotedSchema = table.unquotedSchemaName()
            val existingTables = existingBySchema[unquotedSchema].orEmpty()
            if (!matchesTableName(table, existingTables, preserveCasing)) {
                withThreadLocalTransaction(tx) {
                    rawStatements.addAll(table.ddl)
                    for (index in table.indices) {
                        rawStatements.addAll(index.createStatement().filter { it.isNotBlank() })
                    }
                }
            } else if (tx.db.supportsAlterTableWithAddColumn) {
                val cleanTableName = table.tableNameWithoutScheme.unquoteSingleOuter()
                val existingCols = conn.tableColumns(cleanTableName, unquotedSchema)
                val addedColumns = mutableSetOf<org.jetbrains.exposed.v1.core.Column<*>>()
                withThreadLocalTransaction(tx) {
                    for (column in table.columns) {
                        val expectedCol = column.nameUnquoted().unquoteSingleOuter()
                        val exists = existingCols.any { meta ->
                            if (preserveCasing) meta.name == expectedCol else meta.name.equals(expectedCol, ignoreCase = true)
                        }
                        if (!exists) {
                            rawStatements.addAll(column.createStatement())
                            addedColumns.add(column)
                            column.comment()?.let { commentText ->
                                rawStatements.addAll(tx.db.dialect.setColumnComment(column, commentText))
                            }
                        }
                    }
                    if (addedColumns.isNotEmpty()) {
                        for (index in table.indices) {
                            if (index.columns.any { it in addedColumns }) {
                                rawStatements.addAll(index.createStatement().filter { it.isNotBlank() })
                            }
                        }
                        if (tx.db.dialect !is SQLiteDialect) {
                            for (fk in table.foreignKeys) {
                                if (fk.from.any { it in addedColumns }) {
                                    rawStatements.addAll(fk.createStatement())
                                }
                            }
                        }
                    }
                }
            }
        }
        return partitionCreateDdl(rawStatements)
    }

    /**
     * Creates any missing tables and adds any missing columns for the given [tables].
     */
    suspend fun createMissingTablesAndColumns(vararg tables: Table) {
        val tx = currentCoroutineKmpTransaction()
        val statements = addMissingColumnsStatements(*tables)
        for (sql in statements) {
            tx.exec(sql)
        }
    }
}
