package org.jetbrains.exposed.v1.driver

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Schema
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.inProperCase

/**
 * Pure Kotlin Multiplatform suspending schema management utilities (DDL creation, dropping, inspection).
 */
object SchemaUtils : SchemaUtilityApi() {

    /**
     * Sorts [tables] in foreign-key dependency order (referenced tables before referencing tables).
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
                if (target != table && target in tableSet) {
                    visit(target)
                }
            }
            result.add(table)
        }

        for (t in tableList) {
            visit(t)
        }
        return result
    }

    /**
     * Creates all specified [tables] (and their indexes/sequences) if they do not already exist.
     */
    @OptIn(InternalApi::class)
    suspend fun create(vararg tables: Table) {
        if (tables.isEmpty()) return
        val tx = currentKmpTransaction()
        val existing = tx.connection().listTables().map { it.lowercase() }.toSet()
        val sorted = sortTablesByReferences(tables.toList())
        val statements = buildList {
            for (table in sorted) {
                if (table.tableName.lowercase() !in existing) {
                    addAll(table.ddl)
                }
            }
        }
        for (sql in statements) {
            tx.exec(sql)
        }
    }

    /**
     * Drops all specified [tables] in reverse foreign-key dependency order.
     */
    suspend fun drop(vararg tables: Table) {
        if (tables.isEmpty()) return
        val tx = currentKmpTransaction()
        val sorted = sortTablesByReferences(tables.toList()).reversed()
        for (table in sorted) {
            for (sql in table.dropStatement()) {
                tx.exec(sql)
            }
        }
    }

    /**
     * Creates one or more database [schemas].
     */
    suspend fun createSchema(vararg schemas: Schema) {
        val tx = currentKmpTransaction()
        for (schema in schemas) {
            for (sql in schema.createStatement()) {
                tx.exec(sql)
            }
        }
    }

    /**
     * Drops one or more database [schemas].
     */
    suspend fun dropSchema(vararg schemas: Schema, cascade: Boolean = false) {
        val tx = currentKmpTransaction()
        for (schema in schemas) {
            for (sql in schema.dropStatement(cascade)) {
                tx.exec(sql)
            }
        }
    }

    /**
     * Lists all table names currently present in the database (optionally scoped to [schema]).
     */
    suspend fun listTables(schema: String? = null): List<String> =
        currentKmpTransaction().connection().listTables(schema)

    /**
     * Returns `true` if [table] currently exists in the database.
     */
    @OptIn(InternalApi::class)
    suspend fun exists(table: Table): Boolean {
        val target = table.tableName.inProperCase()
        return listTables(table.schemaName).any { it.equals(target, ignoreCase = true) }
    }

    /**
     * Computes DDL statements required to add any columns defined on [tables] that are missing in the database.
     */
    suspend fun addMissingColumnsStatements(vararg tables: Table): List<String> {
        if (tables.isEmpty()) return emptyList()
        val tx = currentKmpTransaction()
        val conn = tx.connection()
        val existingTables = conn.listTables().map { it.lowercase() }.toSet()
        val statements = mutableListOf<String>()

        for (table in sortTablesByReferences(tables.toList())) {
            if (table.tableName.lowercase() !in existingTables) {
                statements.addAll(table.ddl)
            } else {
                val existingCols = conn.tableColumns(table.tableName, table.schemaName)
                    .map { it.name.lowercase() }
                    .toSet()
                for (column in table.columns) {
                    if (column.nameUnquoted().lowercase() !in existingCols) {
                        statements.addAll(column.createStatement())
                    }
                }
            }
        }
        return statements
    }

    /**
     * Creates any missing tables and adds any missing columns for the given [tables].
     */
    suspend fun createMissingTablesAndColumns(vararg tables: Table) {
        val tx = currentKmpTransaction()
        val statements = addMissingColumnsStatements(*tables)
        for (sql in statements) {
            tx.exec(sql)
        }
    }
}
