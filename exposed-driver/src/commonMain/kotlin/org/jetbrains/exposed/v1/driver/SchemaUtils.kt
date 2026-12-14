package org.jetbrains.exposed.v1.driver

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect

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
        val raw = tableNameWithoutScheme
        return (raw.startsWith('"') && raw.endsWith('"')) ||
            (raw.startsWith('`') && raw.endsWith('`'))
    }

    private fun String.unquoteAll(): String {
        val trimmed = trim()
        return when {
            trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"') ->
                trimmed.substring(1, trimmed.length - 1).replace("\"\"", "\"")
            trimmed.length >= 2 && trimmed.startsWith('`') && trimmed.endsWith('`') ->
                trimmed.substring(1, trimmed.length - 1).replace("``", "`")
            else -> trimmed
        }
    }

    @OptIn(InternalApi::class)
    private fun matchesTableName(
        table: Table,
        existingNames: List<String>,
        preserveCasing: Boolean
    ): Boolean {
        val expected = table.tableNameWithoutSchemeSanitized.unquoteAll()
        val caseSensitive = preserveCasing || table.isQuotedName()
        return existingNames.any { existing ->
            if (caseSensitive) existing == expected else existing.equals(expected, ignoreCase = true)
        }
    }

    private suspend fun fetchExistingTablesBySchema(
        tx: KmpTransaction,
        tables: Iterable<Table>
    ): Map<String?, List<String>> {
        val conn = tx.connection()
        val schemas = tables.map { it.schemaName }.distinct()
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
                    val existing = existingBySchema[table.schemaName].orEmpty()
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
     */
    @OptIn(InternalApi::class)
    suspend fun drop(vararg tables: Table) {
        if (tables.isEmpty()) return
        val tx = currentCoroutineKmpTransaction()
        val tableSet = tables.toSet()
        val sorted = sortTablesByReferences(tables.toList()).reversed()
        val (preDropFkStatements, dropStatements) = withThreadLocalTransaction(tx) {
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
            val tableDrops = sorted.flatMap { it.dropStatement() }
            fkDrops to tableDrops
        }
        val needsSqliteFkDisable = tx.db.dialect is SQLiteDialect && hasForeignKeyCycle(sorted)
        if (needsSqliteFkDisable) {
            tx.exec("PRAGMA foreign_keys = OFF")
        }
        try {
            for (sql in preDropFkStatements) {
                runCatching { tx.exec(sql) }
            }
            for (sql in dropStatements) {
                tx.exec(sql)
            }
        } finally {
            if (needsSqliteFkDisable) {
                runCatching { tx.exec("PRAGMA foreign_keys = ON") }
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
        val existing = tx.connection().listTables(table.schemaName)
        return matchesTableName(table, existing, tx.db.config.preserveIdentifierCasing)
    }

    /**
     * Computes DDL statements required to create missing tables (with indexes) and add any columns
     * (plus their indexes/FKs/comments) defined on [tables] that are missing in the database.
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
            val existingTables = existingBySchema[table.schemaName].orEmpty()
            if (!matchesTableName(table, existingTables, preserveCasing)) {
                withThreadLocalTransaction(tx) {
                    rawStatements.addAll(table.ddl)
                    for (index in table.indices) {
                        rawStatements.addAll(index.createStatement().filter { it.isNotBlank() })
                    }
                }
            } else if (tx.db.supportsAlterTableWithAddColumn) {
                val cleanTableName = table.tableNameWithoutSchemeSanitized.unquoteAll()
                val existingCols = conn.tableColumns(cleanTableName, table.schemaName)
                val addedColumns = mutableSetOf<org.jetbrains.exposed.v1.core.Column<*>>()
                withThreadLocalTransaction(tx) {
                    for (column in table.columns) {
                        val expectedCol = column.nameUnquoted().unquoteAll()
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
