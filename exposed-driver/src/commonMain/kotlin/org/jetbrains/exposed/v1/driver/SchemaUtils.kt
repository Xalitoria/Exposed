package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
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

    private fun isWrappedInQuotes(trimmed: String, open: Char, close: Char): Boolean {
        if (trimmed.length < 2 || trimmed.first() != open || trimmed.last() != close) return false
        val end = trimmed.length - 1
        var i = 1
        while (i < end) {
            if (trimmed[i] == close) {
                if (i + 1 >= end || trimmed[i + 1] != close) return false
                i += 2
            } else {
                i++
            }
        }
        return true
    }

    private fun isQuotedIdentifier(raw: String): Boolean {
        val trimmed = raw.trim()
        return isWrappedInQuotes(trimmed, '"', '"') ||
            isWrappedInQuotes(trimmed, '`', '`') ||
            isWrappedInQuotes(trimmed, '[', ']')
    }

    @OptIn(InternalApi::class)
    private fun Table.isQuotedName(): Boolean = isQuotedIdentifier(tableNameWithoutScheme)

    private fun String.unquoteSingleOuter(): String {
        val trimmed = trim()
        return when {
            isWrappedInQuotes(trimmed, '"', '"') ->
                trimmed.substring(1, trimmed.length - 1).replace("\"\"", "\"")
            isWrappedInQuotes(trimmed, '`', '`') ->
                trimmed.substring(1, trimmed.length - 1).replace("``", "`")
            isWrappedInQuotes(trimmed, '[', ']') ->
                trimmed.substring(1, trimmed.length - 1).replace("]]", "]")
            else -> trimmed
        }
    }

    private fun DatabaseDialect.isInlineCommentDialect(): Boolean {
        val isH2MysqlMode = this is H2Dialect && (
            h2Mode == H2Dialect.H2CompatibilityMode.MySQL ||
                h2Mode == H2Dialect.H2CompatibilityMode.MariaDB
            )
        return this is MysqlDialect || isH2MysqlMode
    }

    private inline fun <R> wrapSql(tx: KmpTransaction, block: () -> R): R = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ExposedSQLException) {
        throw e
    } catch (e: SqlException) {
        throw ExposedSQLException(e, emptyList(), tx)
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
    private fun findMatchingTableName(
        table: Table,
        existingNames: List<String>,
        preserveCasing: Boolean
    ): String? = existingNames.firstOrNull { matchesTableName(table, it, preserveCasing) }

    private fun matchesTableName(
        table: Table,
        existingNames: List<String>,
        preserveCasing: Boolean
    ): Boolean = findMatchingTableName(table, existingNames, preserveCasing) != null

    private suspend fun fetchExistingTablesBySchema(
        tx: KmpTransaction,
        tables: Iterable<Table>
    ): Map<String?, List<String>> {
        val conn = tx.connection()
        val schemas = tables.map { it.unquotedSchemaName() }.distinct()
        return schemas.associateWith { schema -> wrapSql(tx) { conn.listTables(schema) } }
    }

    private fun skipDdlWhitespace(sql: String, start: Int): Int {
        var i = start
        while (i < sql.length && sql[i].isWhitespace()) i++
        return i
    }

    private fun readDdlToken(sql: String, start: Int): Triple<String, Boolean, Int>? {
        val i = skipDdlWhitespace(sql, start)
        if (i >= sql.length) return null
        val c = sql[i]
        val closeChar = when (c) {
            '"' -> '"'
            '`' -> '`'
            '[' -> ']'
            else -> null
        }
        if (closeChar != null) {
            var j = i + 1
            while (j < sql.length) {
                if (sql[j] == closeChar) {
                    if (j + 1 < sql.length && sql[j + 1] == closeChar) {
                        j += 2
                    } else {
                        return Triple(sql.substring(i, j + 1), true, j + 1)
                    }
                } else {
                    j++
                }
            }
            return Triple(sql.substring(i), true, sql.length)
        }
        if (c.isLetterOrDigit() || c == '_' || c == '$') {
            var j = i + 1
            while (j < sql.length && (sql[j].isLetterOrDigit() || sql[j] == '_' || sql[j] == '$')) j++
            return Triple(sql.substring(i, j), false, j)
        }
        return Triple(c.toString(), false, i + 1)
    }

    private fun isDeferredDdlStatement(trimmed: String): Boolean {
        val t1 = readDdlToken(trimmed, 0) ?: return false
        if (!t1.second && t1.first.equals("COMMENT", ignoreCase = true)) {
            val t2 = readDdlToken(trimmed, t1.third) ?: return false
            return !t2.second && t2.first.equals("ON", ignoreCase = true)
        }
        if (t1.second || !t1.first.equals("ALTER", ignoreCase = true)) return false
        val t2 = readDdlToken(trimmed, t1.third) ?: return false
        if (t2.second || !t2.first.equals("TABLE", ignoreCase = true)) return false

        var pos = t2.third
        // Skip optional ONLY / IF EXISTS modifiers before the table name
        var next = readDdlToken(trimmed, pos) ?: return false
        if (!next.second && next.first.equals("ONLY", ignoreCase = true)) {
            pos = next.third
            next = readDdlToken(trimmed, pos) ?: return false
        }
        if (!next.second && next.first.equals("IF", ignoreCase = true)) {
            val existsTok = readDdlToken(trimmed, next.third)
            if (existsTok != null && !existsTok.second && existsTok.first.equals("EXISTS", ignoreCase = true)) {
                pos = existsTok.third
                next = readDdlToken(trimmed, pos) ?: return false
            }
        }
        // Skip possibly schema-qualified table identifier (e.g. schema.table or "s"."t")
        pos = next.third
        while (true) {
            val dotPos = skipDdlWhitespace(trimmed, pos)
            if (dotPos < trimmed.length && trimmed[dotPos] == '.') {
                val part = readDdlToken(trimmed, dotPos + 1) ?: return false
                pos = part.third
            } else {
                break
            }
        }
        val action = readDdlToken(trimmed, pos) ?: return false
        if (action.second || !action.first.equals("ADD", ignoreCase = true)) return false
        val target = readDdlToken(trimmed, action.third) ?: return false
        if (target.second) return false
        if (target.first.equals("CONSTRAINT", ignoreCase = true)) return true
        if (target.first.equals("FOREIGN", ignoreCase = true)) {
            val keyTok = readDdlToken(trimmed, target.third) ?: return false
            return !keyTok.second && keyTok.first.equals("KEY", ignoreCase = true)
        }
        return false
    }

    /**
     * Partitions DDL statements so sequences, tables, `ALTER TABLE ... ADD` column additions, and
     * indexes are executed across all tables BEFORE deferred `ALTER TABLE ... ADD CONSTRAINT` /
     * `ADD FOREIGN KEY` and `COMMENT ON` statements, ensuring mutual foreign-key cycles (`A <-> B`)
     * succeed cleanly and newly added columns exist before indexes referencing them are created.
     */
    private fun partitionCreateDdl(statements: List<String>): List<String> {
        val phase1 = mutableListOf<String>()
        val phase2 = mutableListOf<String>()
        for (sql in statements) {
            val trimmed = sql.trim()
            if (trimmed.isEmpty()) continue
            if (isDeferredDdlStatement(trimmed)) {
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
     * enable `PRAGMA defer_foreign_keys = ON` (if not already enabled), first set nullable cyclic
     * foreign-key columns to `NULL` (so `ON DELETE RESTRICT` on nullable FKs does not block removal),
     * and then delete rows from existing target tables before issuing `DROP TABLE` without altering
     * the configured `PRAGMA foreign_keys` setting. Non-nullable cyclic foreign keys declared with
     * `ON DELETE RESTRICT` cannot be deleted inside a SQLite transaction when `PRAGMA foreign_keys = ON`
     * because SQLite enforces `RESTRICT` immediately even with `defer_foreign_keys = ON`.
     */
    @OptIn(InternalApi::class)
    suspend fun drop(vararg tables: Table) {
        if (tables.isEmpty()) return
        val tx = currentCoroutineKmpTransaction()
        val tableSet = tables.toSet()
        val sorted = sortTablesByReferences(tables.toList()).reversed()
        val needsSqliteFkDefer = tx.db.dialect is SQLiteDialect && hasForeignKeyCycle(sorted)
        val existingSqliteTables = if (needsSqliteFkDefer) {
            val existingBySchema = fetchExistingTablesBySchema(tx, sorted)
            val preserveCasing = tx.db.config.preserveIdentifierCasing
            sorted.filter { matchesTableName(it, existingBySchema[it.unquotedSchemaName()].orEmpty(), preserveCasing) }
        } else {
            emptyList()
        }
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
                buildList {
                    for (table in existingSqliteTables) {
                        val nullableCyclicCols = table.foreignKeys
                            .filter { fk -> fk.targetTable in tableSet && fk.targetTable != table }
                            .flatMap { fk -> fk.from.filter { it.columnType.nullable } }
                            .distinct()
                        if (nullableCyclicCols.isNotEmpty()) {
                            val assignments = nullableCyclicCols.joinToString(", ") { "${tx.identity(it)} = NULL" }
                            add("UPDATE ${tx.identity(table)} SET $assignments")
                        }
                    }
                    for (table in existingSqliteTables) {
                        add("DELETE FROM ${tx.identity(table)}")
                    }
                }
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
                tx.exec(sql)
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
    suspend fun listTables(schema: String? = null): List<String> {
        val tx = currentCoroutineKmpTransaction()
        val conn = tx.connection()
        return wrapSql(tx) { conn.listTables(schema) }
    }

    /**
     * Returns `true` if [table] currently exists in the database.
     */
    @OptIn(InternalApi::class)
    suspend fun exists(table: Table): Boolean {
        val tx = currentCoroutineKmpTransaction()
        val conn = tx.connection()
        val existing = wrapSql(tx) { conn.listTables(table.unquotedSchemaName()) }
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
            val matchedTableName = findMatchingTableName(table, existingTables, preserveCasing)
            if (matchedTableName == null) {
                withThreadLocalTransaction(tx) {
                    rawStatements.addAll(table.ddl)
                    for (index in table.indices) {
                        rawStatements.addAll(index.createStatement().filter { it.isNotBlank() })
                    }
                }
            } else if (tx.db.supportsAlterTableWithAddColumn) {
                val existingCols = wrapSql(tx) { conn.tableColumns(matchedTableName, unquotedSchema) }
                val addedColumns = mutableSetOf<org.jetbrains.exposed.v1.core.Column<*>>()
                withThreadLocalTransaction(tx) {
                    val isInlineComment = tx.db.dialect.isInlineCommentDialect()
                    for (column in table.columns) {
                        val expectedCol = column.name.unquoteSingleOuter()
                        val colCaseSensitive = preserveCasing || isQuotedIdentifier(column.name)
                        val exists = existingCols.any { meta ->
                            if (colCaseSensitive) meta.name == expectedCol else meta.name.equals(expectedCol, ignoreCase = true)
                        }
                        if (!exists) {
                            rawStatements.addAll(column.createStatement())
                            addedColumns.add(column)
                            if (!isInlineComment) {
                                column.comment()?.let { commentText ->
                                    rawStatements.addAll(tx.db.dialect.setColumnComment(column, commentText))
                                }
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
