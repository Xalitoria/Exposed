package org.jetbrains.exposed.v1.migration.core

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import kotlinx.io.writeString
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.SchemaUtilityApi
import org.jetbrains.exposed.v1.core.Sequence
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.inProperCase

/**
 * Pure Kotlin Multiplatform base class representing helper functions necessary for performing database schema migrations.
 */
abstract class MigrationUtilityApi : SchemaUtilityApi() {
    /**
     * Formats this list of SQL statements into a single SQL migration script string.
     */
    fun List<String>.formatMigrationScript(): String = buildString {
        for (statement in this@formatMigrationScript) {
            val trimmed = statement.trimEnd()
            if (trimmed.isBlank()) continue
            val conditionalSemicolon = if (trimmed.last() == ';') "" else ";"
            append(trimmed).append(conditionalSemicolon).append('\n')
        }
    }

    /**
     * Writes this list of SQL statements to a file at [filePath] using `kotlinx-io` [SystemFileSystem],
     * automatically creating any missing parent directories, and returns the [Path].
     * @suppress
     */
    @InternalApi
    protected fun List<String>.writeMigrationScriptTo(filePath: String): Path {
        require(filePath.isNotBlank()) { "Migration script filePath must not be blank" }
        require('\u0000' !in filePath) { "Migration script filePath must not contain NUL byte" }
        val path = Path(filePath)
        path.parent?.let { parent ->
            SystemFileSystem.createDirectories(parent)
        }
        val content = formatMigrationScript()
        SystemFileSystem.sink(path).buffered().use { sink ->
            sink.writeString(content)
        }
        return path
    }

    /**
     * Reads a SQL migration script from [filePath] using `kotlinx-io` [SystemFileSystem].
     */
    fun readMigrationScript(filePath: String): String {
        require(filePath.isNotBlank()) { "Migration script filePath must not be blank" }
        require('\u0000' !in filePath) { "Migration script filePath must not contain NUL byte" }
        val path = Path(filePath)
        return SystemFileSystem.source(path).buffered().use { source ->
            source.readString()
        }
    }

    /**
     * Validates a migration script filename against path traversal (`..`, path separators, NUL bytes).
     */
    protected fun validateScriptName(scriptName: String): String {
        require(scriptName.isNotBlank()) { "Migration scriptName must not be blank" }
        require('\u0000' !in scriptName) { "Migration scriptName must not contain NUL byte" }
        require('/' !in scriptName && '\\' !in scriptName) {
            "Migration scriptName must be a filename without directory separators: '$scriptName'"
        }
        require(scriptName != "." && scriptName != ".." && !scriptName.contains("..")) {
            "Migration scriptName must not contain path traversal segments: '$scriptName'"
        }
        return if (scriptName.endsWith(".sql", ignoreCase = true)) scriptName else "$scriptName.sql"
    }

    /**
     * Adds DROP statements for all columns that exist in the database, but not this table mapping, to [destination].
     * @suppress
     */
    @InternalApi
    protected fun <C : MutableCollection<String>> Table.mapUnmappedColumnStatementsTo(
        destination: C,
        existingColumns: List<ColumnMetadata>
    ): C {
        val tr = currentTransaction()
        if (!tr.db.supportsAlterTableWithDropColumn) return destination
        val preserveCasing = tr.db.config.preserveIdentifierCasing
        val mappedColumns = existingColumns.mapNotNull { columnMetadata ->
            val mappedCol = columns.find { column ->
                val expected = column.nameUnquoted()
                if (preserveCasing) columnMetadata.name == expected else columnMetadata.name.equals(expected, true)
            }
            if (mappedCol != null) columnMetadata else null
        }.toSet()
        val unmappedColumns = existingColumns.filter { it !in mappedColumns }
        unmappedColumns.forEach {
            destination.add(
                "ALTER TABLE ${tr.identity(this)} DROP COLUMN " +
                    tr.db.identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(it.name)
            )
        }
        return destination
    }

    /**
     * Filters this set of sequence names and returns a [Sequence] for any missing from the database.
     * @suppress
     */
    @InternalApi
    protected fun Set<String>.filterMissingSequences(vararg tables: Table): List<Sequence> {
        val existingProperCase = this.map { it.inProperCase() }.toSet()
        val mappedSequences = tables.flatMap { table -> table.sequences }.toSet()
        return mappedSequences.filterNot { it.identifier.inProperCase() in existingProperCase }
    }

    /**
     * Filters this set of sequence names and returns a [Sequence] for any present in the database,
     * but not defined on a table object.
     * @suppress
     */
    @InternalApi
    protected fun Set<String>.filterUnmappedSequences(vararg tables: Table): List<Sequence> {
        val mappedSequencesNames = tables.flatMap { table ->
            table.sequences.map { it.identifier.inProperCase() }
        }.toSet()

        return filter { it.inProperCase() !in mappedSequencesNames }
            .map { Sequence(it) }
    }
}
