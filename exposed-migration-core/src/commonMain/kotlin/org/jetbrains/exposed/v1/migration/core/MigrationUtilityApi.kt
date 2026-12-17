package org.jetbrains.exposed.v1.migration.core

import kotlinx.io.Buffer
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

private fun String.isWrappedInQuotePair(open: Char, close: Char): Boolean {
    if (length < 2 || first() != open || last() != close) return false
    val end = length - 1
    var i = 1
    while (i < end) {
        if (this[i] == close) {
            if (i + 1 >= end || this[i + 1] != close) return false
            i += 2
        } else {
            i++
        }
    }
    return true
}

internal fun String.isQuotedIdentifier(): Boolean {
    val trimmed = trim()
    return trimmed.isWrappedInQuotePair('"', '"') ||
        trimmed.isWrappedInQuotePair('`', '`') ||
        trimmed.isWrappedInQuotePair('[', ']')
}

internal fun String.unquoteSingleOuter(): String {
    val trimmed = trim()
    return when {
        trimmed.isWrappedInQuotePair('"', '"') ->
            trimmed.substring(1, trimmed.length - 1).replace("\"\"", "\"")
        trimmed.isWrappedInQuotePair('`', '`') ->
            trimmed.substring(1, trimmed.length - 1).replace("``", "`")
        trimmed.isWrappedInQuotePair('[', ']') ->
            trimmed.substring(1, trimmed.length - 1).replace("]]", "]")
        else -> trimmed
    }
}

/**
 * Pure Kotlin Multiplatform base class providing helper functions for database schema migrations.
 */
abstract class MigrationUtilityApi : SchemaUtilityApi() {
    /**
     * Formats this list of SQL statements into a single SQL migration script string, skipping blank entries
     * and ensuring each non-blank statement ends with a trailing semicolon and newline.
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
     * creating any missing parent directories, and returns the [Path].
     *
     * Callers passing untrusted paths should validate directory confinement and filename safety first
     * (see [MigrationUtils.generateMigrationScript]).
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
     * Reads a UTF-8 SQL migration script from [filePath] using `kotlinx-io` [SystemFileSystem],
     * refusing to read more than [maxBytes] bytes (default 10 MiB) to guard against unbounded files.
     *
     * **Note:** This helper does not enforce base-directory confinement; validate paths before passing
     * untrusted input.
     *
     * @throws IllegalArgumentException if [maxBytes] is negative or the file exceeds [maxBytes] bytes.
     */
    fun readMigrationScript(filePath: Path, maxBytes: Long = DEFAULT_MAX_SCRIPT_BYTES): String {
        require(maxBytes >= 0L) { "maxBytes must be >= 0, got $maxBytes" }
        val metadata = SystemFileSystem.metadataOrNull(filePath)
        if (metadata != null && metadata.size > maxBytes) {
            throw IllegalArgumentException(
                "Migration script exceeds maximum allowed size (${metadata.size} > $maxBytes bytes)"
            )
        }
        val buffer = Buffer()
        SystemFileSystem.source(filePath).use { source ->
            var totalRead = 0L
            while (true) {
                val remaining = maxBytes - totalRead
                val toRead = if (remaining < Long.MAX_VALUE) minOf(READ_CHUNK_BYTES, remaining + 1L) else READ_CHUNK_BYTES
                val read = source.readAtMostTo(buffer, toRead)
                if (read == -1L) break
                totalRead += read
                if (totalRead > maxBytes) {
                    throw IllegalArgumentException(
                        "Migration script exceeds maximum allowed size (> $maxBytes bytes)"
                    )
                }
            }
        }
        return buffer.readString()
    }

    /**
     * Reads a UTF-8 SQL migration script from [filePath] using `kotlinx-io` [SystemFileSystem],
     * enforcing [maxBytes] (default 10 MiB).
     *
     * **Note:** This helper rejects blank strings and NUL bytes but does not enforce base-directory confinement.
     *
     * @throws IllegalArgumentException if [filePath] is blank, contains a NUL byte, or exceeds [maxBytes] bytes.
     */
    fun readMigrationScript(filePath: String, maxBytes: Long = DEFAULT_MAX_SCRIPT_BYTES): String {
        require(filePath.isNotBlank()) { "Migration script filePath must not be blank" }
        require('\u0000' !in filePath) { "Migration script filePath must not contain NUL byte" }
        return readMigrationScript(Path(filePath), maxBytes)
    }

    /**
     * Validates a migration script filename against a strict cross-platform allowlist (`^[A-Za-z0-9._-]+$`).
     *
     * Rejects blank names, NUL/control characters, path separators, colons (Windows drive letters / NTFS ADS),
     * `.`, `..`, embedded `..`, leading or trailing dots, and Windows reserved device names (`CON`, `PRN`, `AUX`,
     * `NUL`, `COM1`–`COM9`, `LPT1`–`LPT9`, including before a dot such as `CON.sql`). Appends `.sql` when absent and
     * enforces a maximum normalized length of [MAX_SCRIPT_NAME_LENGTH] ASCII characters (255 bytes `NAME_MAX`).
     * @suppress
     */
    @InternalApi
    protected fun validateScriptName(scriptName: String): String {
        require(scriptName.isNotBlank()) { "Migration scriptName must not be blank" }
        require(scriptName.length <= MAX_SCRIPT_NAME_LENGTH) {
            "Migration scriptName exceeds maximum length of $MAX_SCRIPT_NAME_LENGTH characters"
        }
        require('\u0000' !in scriptName && '\n' !in scriptName && '\r' !in scriptName) {
            "Migration scriptName must not contain NUL or newline characters"
        }
        require(SAFE_SCRIPT_NAME_REGEX.matches(scriptName)) {
            "Migration scriptName may contain only ASCII letters, digits, '.', '_', and '-'"
        }
        require(scriptName != "." && scriptName != ".." && ".." !in scriptName) {
            "Migration scriptName must not contain path traversal segments"
        }
        require(!scriptName.startsWith('.') && !scriptName.endsWith('.')) {
            "Migration scriptName must not start or end with a dot"
        }
        val stem = scriptName.substringBefore('.').uppercase()
        require(stem !in WINDOWS_RESERVED_NAMES) {
            "Migration scriptName must not use a reserved Windows device name"
        }
        val normalized = if (scriptName.endsWith(".sql", ignoreCase = true)) scriptName else "$scriptName.sql"
        require(normalized.length <= MAX_SCRIPT_NAME_LENGTH) {
            "Migration scriptName exceeds maximum length of $MAX_SCRIPT_NAME_LENGTH characters (got ${normalized.length})"
        }
        return normalized
    }

    /**
     * Adds `ALTER TABLE ... DROP COLUMN` statements for columns present in [existingColumns] that are not
     * mapped on this [Table], respecting `DatabaseConfig.preserveIdentifierCasing` and explicitly quoted column names.
     *
     * Must be called within an active thread-local transaction context.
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
        val exactMappedNames = HashSet<String>(columns.size)
        val lowerMappedNames = if (preserveCasing) null else HashSet<String>(columns.size)
        for (column in columns) {
            val expected = column.name.unquoteSingleOuter()
            if (preserveCasing || column.name.isQuotedIdentifier()) {
                exactMappedNames.add(expected)
            } else {
                lowerMappedNames!!.add(expected.lowercase())
            }
        }
        for (columnMetadata in existingColumns) {
            val isMapped = columnMetadata.name in exactMappedNames ||
                (lowerMappedNames != null && columnMetadata.name.lowercase() in lowerMappedNames)
            if (!isMapped) {
                destination.add(
                    "ALTER TABLE ${tr.identity(this)} DROP COLUMN " +
                        tr.db.identifierManager.quoteIdentifierWhenWrongCaseOrNecessary(columnMetadata.name)
                )
            }
        }
        return destination
    }

    /**
     * Filters this set of sequence names and returns a [Sequence] for any missing from the database,
     * respecting `DatabaseConfig.preserveIdentifierCasing` and explicitly quoted sequence names.
     *
     * Must be called within an active thread-local transaction context.
     * @suppress
     */
    @InternalApi
    protected fun Set<String>.filterMissingSequences(vararg tables: Table): List<Sequence> {
        val tr = currentTransaction()
        val preserveCasing = tr.db.config.preserveIdentifierCasing
        val idManager = tr.db.identifierManager
        val exactExisting = HashSet<String>(size)
        val lowerExisting = if (preserveCasing) null else HashSet<String>(size)
        for (existing in this) {
            val unquoted = existing.unquoteSingleOuter()
            exactExisting.add(unquoted)
            lowerExisting?.add(unquoted.lowercase())
        }
        val mappedSequences = tables.flatMapTo(LinkedHashSet()) { table -> table.sequences }
        return mappedSequences.filterNot { seq ->
            val effective = seq.identifier.unquoteSingleOuter()
            when {
                preserveCasing -> effective in exactExisting
                seq.name.isQuotedIdentifier() -> idManager.inProperCase(seq.identifier).unquoteSingleOuter() in exactExisting
                else -> effective.lowercase() in lowerExisting!!
            }
        }
    }

    /**
     * Filters this set of sequence names and returns a [Sequence] for any present in the database,
     * but not defined on a table object, respecting `DatabaseConfig.preserveIdentifierCasing` and
     * explicitly quoted sequence names.
     *
     * Must be called within an active thread-local transaction context.
     * @suppress
     */
    @InternalApi
    protected fun Set<String>.filterUnmappedSequences(vararg tables: Table): List<Sequence> {
        val tr = currentTransaction()
        val preserveCasing = tr.db.config.preserveIdentifierCasing
        val idManager = tr.db.identifierManager
        val exactMapped = HashSet<String>()
        val lowerMapped = if (preserveCasing) null else HashSet<String>()
        for (table in tables) {
            for (seq in table.sequences) {
                val effective = seq.identifier.unquoteSingleOuter()
                when {
                    preserveCasing -> exactMapped.add(effective)
                    seq.name.isQuotedIdentifier() -> exactMapped.add(idManager.inProperCase(seq.identifier).unquoteSingleOuter())
                    else -> lowerMapped!!.add(effective.lowercase())
                }
            }
        }
        return filter { existing ->
            val unquoted = existing.unquoteSingleOuter()
            unquoted !in exactMapped && (lowerMapped == null || unquoted.lowercase() !in lowerMapped)
        }.map { Sequence(it) }
    }

    companion object {
        /** Default maximum script size in bytes accepted by [readMigrationScript] (10 MiB). */
        const val DEFAULT_MAX_SCRIPT_BYTES: Long = 10L * 1024L * 1024L

        /** Maximum normalized migration script filename length in ASCII bytes (including `.sql`). */
        const val MAX_SCRIPT_NAME_LENGTH: Int = 255

        private const val READ_CHUNK_BYTES: Long = 8192L
        private val SAFE_SCRIPT_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")
        private val WINDOWS_RESERVED_NAMES = hashSetOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
        )
    }
}
