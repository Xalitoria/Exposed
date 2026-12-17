package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.driver.spi.SqlConnection
import org.jetbrains.exposed.v1.driver.spi.SqlDriver
import kotlin.concurrent.atomics.AtomicReference

/**
 * Configuration options for [SqliteDriver].
 *
 * @property path File path, `":memory:"` for an in-memory SQLite database, or (only when
 *   [allowUri] is `true`) an SQLite `file:` URI or query-parameterized path (e.g.,
 *   `"file::memory:?cache=shared"`). Must be non-blank, must not contain NUL (`'\u0000'`), must
 *   not start with `":resource:"` (after trimming), and must not contain `'?'` when [allowUri] is
 *   `false`.
 * @property busyTimeoutMs Non-negative busy timeout in milliseconds applied via
 *   `PRAGMA busy_timeout` (including `0` on JVM to override `xerial:sqlite-jdbc`'s 3000ms default)
 *   when SQLite encounters a locked database.
 * @property foreignKeys Whether to execute `PRAGMA foreign_keys = ON` (or `OFF` when `false`) on
 *   connection initialization.
 * @property walMode Whether to enable Write-Ahead Logging (`PRAGMA journal_mode = WAL`) for
 *   file-backed databases. Ignored for in-memory paths (`:memory:`, `file::memory:...`, or
 *   `file:` URIs with `mode=memory`).
 * @property bridge Optional per-driver [SqliteHostBridge] override (for multi-instance Wasm hosts).
 *   Takes precedence over [SqliteHostRegistry.bridge].
 * @property ioDispatcher Optional I/O dispatcher for blocking Native/JVM SQLite operations
 *   (defaults to `Dispatchers.IO`).
 * @property allowUri Whether `file:` URI syntax (including query parameters such as `cache=shared`
 *   or `mode=memory`) is permitted in [path]. Defaults to `false` to prevent accidental URI
 *   parameter injection (`vfs`, `nolock`, `immutable`, etc.) on Native (`SQLITE_OPEN_URI`), JVM,
 *   and JS backends.
 */
data class SqliteDriverConfig(
    /** File path or `":memory:"` for an in-memory SQLite database. */
    val path: String = ":memory:",
    /** Busy timeout in milliseconds when SQLite encounters a locked database. */
    val busyTimeoutMs: Int = 5000,
    /** Whether to execute `PRAGMA foreign_keys = ON` (or `OFF` when false) on connection initialization. */
    val foreignKeys: Boolean = true,
    /** Whether to enable Write-Ahead Logging (`PRAGMA journal_mode = WAL`) for file-backed databases. */
    val walMode: Boolean = false,
    /** Optional per-driver [SqliteHostBridge] override (for multi-instance Wasm hosts). */
    val bridge: SqliteHostBridge? = null,
    /** Optional I/O dispatcher for blocking Native/JVM SQLite operations (defaults to `Dispatchers.IO`). */
    val ioDispatcher: CoroutineDispatcher? = null,
    /** Whether `file:` SQLite URIs are permitted in [path] (defaults to `false`). */
    val allowUri: Boolean = false
) {
    init {
        val trimmed = path.trim()
        require(trimmed.isNotEmpty()) { "SQLite database path must not be blank" }
        require('\u0000' !in path) { "SQLite database path must not contain NUL characters" }
        require(!trimmed.startsWith(":resource:", ignoreCase = true)) {
            "SQLite ':resource:' paths are not permitted"
        }
        require(allowUri || !trimmed.startsWith("file:", ignoreCase = true)) {
            "SQLite URI paths ('file:...') require allowUri = true"
        }
        require(allowUri || '?' !in path) {
            "SQLite URI query parameters ('?...') require allowUri = true"
        }
        require(busyTimeoutMs >= 0) { "busyTimeoutMs must be non-negative: $busyTimeoutMs" }
    }
}

/**
 * Host bridge SPI enabling WebAssembly (`wasmJs` / `wasmWasi`) modules and custom embedders
 * to delegate SQLite operations to a host runtime (for example, a Chasm WASM host).
 *
 * ### Contract for Embedders
 * - **Handle lifecycle**: [open] returns an opaque handle ID identifying an open SQLite database
 *   connection. Every successful [open] call is paired with a [close] call when the corresponding
 *   `SqlConnection` (for file-backed databases) or `SqliteDriver` (for in-memory databases) closes.
 *   For in-memory databases, `BridgedSqliteDriver` opens a single shared handle lazily and
 *   serializes access across callers with a coroutine mutex.
 * - **PRAGMAs**: After [open], `BridgedSqliteDriver` automatically executes `PRAGMA busy_timeout`
 *   (when `config.busyTimeoutMs > 0`), `PRAGMA foreign_keys`, and (for file-backed databases with
 *   `config.walMode == true`) `PRAGMA journal_mode = WAL`. Read-only transactions execute
 *   `PRAGMA query_only = ON` and restore `OFF` on commit/rollback/release.
 * - **Parameter types**: Elements of `params` in [execute] and [query] are normalized to
 *   `null`, [Long], [Double], [String], or [ByteArray].
 * - **Result types**: Cells in [SqliteQueryResult.rows] should be returned as `null`, [Long] (or
 *   [Int]/[Number] for integers), [Double] (for reals), [String] (for text), or [ByteArray] (for
 *   blobs). Each row must have the same length as [SqliteQueryResult.columns].
 * - **Error propagation**: Throw [org.jetbrains.exposed.v1.exceptions.SqlException] (preserving
 *   SQLite `errorCode` / `sqlState`) or any `RuntimeException` (which `BridgedSqliteDriver` wraps
 *   in `SqlException`).
 * - **Thread safety**: Each handle is serialized by an internal coroutine mutex per connection, but
 *   distinct file-backed handles (or [version]) may be called concurrently on multi-threaded hosts.
 *   [version] is cached per bridge instance identity (`===`).
 */
interface SqliteHostBridge {
    /** Opens a SQLite database connection according to [config] and returns an opaque handle. */
    fun open(config: SqliteDriverConfig): Long

    /** Closes the SQLite database connection previously returned by [open]. */
    fun close(handle: Long)

    /**
     * Executes a non-query SQL statement (or multi-statement DDL script when [params] is empty)
     * on [handle] with positional 1-based parameters from [params] and returns change metadata.
     */
    fun execute(handle: Long, sql: String, params: List<Any?>): SqliteExecResult

    /**
     * Executes a SQL query (or `INSERT ... RETURNING`) on [handle] with positional parameters from
     * [params] and returns column labels alongside materialized row values.
     */
    fun query(handle: Long, sql: String, params: List<Any?>): SqliteQueryResult

    /** Returns the host SQLite version string (e.g., `"3.45.0"`), cached per bridge instance. */
    fun version(): String = "3.45.0"
}

/**
 * Execution summary returned by [SqliteHostBridge.execute].
 *
 * @property changes Number of rows directly inserted, updated, or deleted (or total changes for a
 *   multi-statement script).
 * @property lastInsertRowId Rowid of the most recent successful `INSERT` into a rowid table on the
 *   connection (`sqlite3_last_insert_rowid`), used when `returnKeys = true`.
 */
data class SqliteExecResult(
    val changes: Int,
    val lastInsertRowId: Long
)

/**
 * Materialized query result returned by [SqliteHostBridge.query].
 *
 * @property columns Column labels in projection order (duplicates are preserved positionally).
 * @property rows Row values in column order; each inner list must match [columns] in length.
 */
data class SqliteQueryResult(
    val columns: List<String>,
    val rows: List<List<Any?>>
)

/**
 * Global host bridge registration for WASM runtimes without direct C-interop or Node.js bindings.
 *
 * Backed by an [AtomicReference] for safe cross-thread publication. Prefer passing a bridge via
 * [SqliteDriverConfig.bridge] when isolating multiple embedder instances in the same process.
 */
object SqliteHostRegistry {
    private val bridgeRef = AtomicReference<SqliteHostBridge?>(null)

    /** Fallback [SqliteHostBridge] used when [SqliteDriverConfig.bridge] is `null`. */
    var bridge: SqliteHostBridge?
        get() = bridgeRef.load()
        set(value) {
            bridgeRef.store(value)
        }
}

/**
 * Kotlin Multiplatform SQLite [SqlDriver] implementation.
 *
 * - **Native (Linux, macOS, iOS, Windows)**: Direct C-interop to `libsqlite3`.
 * - **JVM**: Delegates to `org.xerial:sqlite-jdbc` (dispatched onto [SqliteDriverConfig.ioDispatcher]
 *   or `Dispatchers.IO`).
 * - **JS (Node.js)**: Built-in `node:sqlite` (`DatabaseSync`, requires Node.js >= 22.16 / >= 24.0
 *   for `setReturnArrays(true)` and `columns()`).
 * - **WasmJS / WasmWasi**: Pluggable [SqliteHostBridge] via [SqliteDriverConfig.bridge] or
 *   [SqliteHostRegistry.bridge].
 *
 * For in-memory paths (`":memory:"`, `"file::memory:..."`, or `file:` URIs with `mode=memory`),
 * [supportsConnectionPooling] is `false`: a single underlying SQLite handle is retained for the
 * lifetime of the driver so data survives across transactions, and concurrent [openConnection]
 * callers are serialized through an internal coroutine mutex (and any uncommitted transaction or
 * `PRAGMA query_only` flag is cleaned up on release).
 */
expect class SqliteDriver(config: SqliteDriverConfig = SqliteDriverConfig()) : SqlDriver {
    override val url: String
    override val vendor: String
    override val dialect: DatabaseDialect
    override val fullVersion: String
    override val version: Version
    override val identifierManager: IdentifierManagerApi
    override suspend fun openConnection(): SqlConnection
    override suspend fun close()
}

/** Creates a [SqliteDriver] for a file or `:memory:` path. */
fun SqliteDriver(
    path: String,
    busyTimeoutMs: Int = 5000,
    foreignKeys: Boolean = true,
    walMode: Boolean = false
): SqliteDriver = SqliteDriver(
    SqliteDriverConfig(
        path = path,
        busyTimeoutMs = busyTimeoutMs,
        foreignKeys = foreignKeys,
        walMode = walMode
    )
)

internal fun quoteSqliteIdentifier(name: String): String {
    require(name.isNotEmpty() && '\u0000' !in name) { "Invalid SQLite identifier" }
    return "\"${name.replace("\"", "\"\"")}\""
}

internal fun sqliteBeginSql(readOnly: Boolean, isMemory: Boolean): String =
    if (readOnly || isMemory) "BEGIN" else "BEGIN IMMEDIATE"

internal fun inferSqliteSqlType(typeStr: String): Int {
    val upper = typeStr.uppercase()
    return when {
        upper.contains("INT") -> SqlTypes.INTEGER
        upper.contains("CHAR") || upper.contains("TEXT") || upper.contains("CLOB") -> SqlTypes.VARCHAR
        upper.contains("BLOB") -> SqlTypes.BLOB
        upper.contains("REAL") || upper.contains("FLOA") || upper.contains("DOUB") -> SqlTypes.DOUBLE
        else -> SqlTypes.NUMERIC
    }
}

internal const val SQLITE_MAX_VARIABLE_NUMBER = 32766

internal fun requireValidSqliteParamIndex(index: Int) {
    require(index in 1..SQLITE_MAX_VARIABLE_NUMBER) {
        "Parameter index must be in 1..$SQLITE_MAX_VARIABLE_NUMBER, got $index"
    }
}

internal fun rejectNulSql(sql: String) {
    require('\u0000' !in sql) { "SQL string must not contain NUL characters" }
}

internal fun mayAlterSqliteTransaction(sql: String): Boolean {
    val upper = sql.uppercase()
    return "BEGIN" in upper || "COMMIT" in upper || "END" in upper ||
        "ROLLBACK" in upper || "SAVEPOINT" in upper || "RELEASE" in upper
}

internal fun isNoActiveTransactionError(message: String?): Boolean {
    val msg = message?.lowercase() ?: return false
    return "no transaction is active" in msg || "cannot rollback - no transaction" in msg
}

internal fun isAlreadyInTransactionError(message: String?): Boolean {
    val msg = message?.lowercase() ?: return false
    return "cannot start a transaction within a transaction" in msg
}

internal fun percentDecodeSqliteUri(input: String): String {
    if ('%' !in input) return input
    val out = StringBuilder(input.length)
    var bytes: ByteArray? = null
    var i = 0
    val len = input.length
    while (i < len) {
        if (input[i] == '%' && i + 2 < len) {
            val hi = hexDigitValue(input[i + 1])
            val lo = hexDigitValue(input[i + 2])
            if (hi >= 0 && lo >= 0) {
                val buf = bytes ?: ByteArray(len - i).also { bytes = it }
                var count = 0
                while (i + 2 < len && input[i] == '%') {
                    val h = hexDigitValue(input[i + 1])
                    val l = hexDigitValue(input[i + 2])
                    if (h < 0 || l < 0) break
                    buf[count++] = ((h shl 4) or l).toByte()
                    i += 3
                }
                out.append(buf.decodeToString(0, count))
                continue
            }
        }
        out.append(input[i])
        i++
    }
    return out.toString()
}

private fun hexDigitValue(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

internal fun isSqliteMemoryPath(path: String): Boolean {
    if (path.startsWith(":memory:")) {
        val next = path.getOrNull(8)
        if (next == null || next == '?' || next == '#') return true
    }
    if (!path.startsWith("file:", ignoreCase = true)) return false
    val afterScheme = path.substring(5)
    val queryStart = afterScheme.indexOf('?')
    val fragStart = afterScheme.indexOf('#')
    val pathEnd = when {
        queryStart >= 0 && fragStart >= 0 -> minOf(queryStart, fragStart)
        queryStart >= 0 -> queryStart
        fragStart >= 0 -> fragStart
        else -> afterScheme.length
    }
    val rawTarget = afterScheme.substring(0, pathEnd)
    if (rawTarget == ":memory:" || percentDecodeSqliteUri(rawTarget) == ":memory:") return true
    if (queryStart < 0 || (fragStart in 0 until queryStart)) return false
    val queryEnd = if (fragStart > queryStart) fragStart else afterScheme.length
    val query = afterScheme.substring(queryStart + 1, queryEnd)
    return query.split('&').any { param ->
        val eq = param.indexOf('=')
        eq > 0 &&
            percentDecodeSqliteUri(param.substring(0, eq)).equals("mode", ignoreCase = true) &&
            percentDecodeSqliteUri(param.substring(eq + 1)).equals("memory", ignoreCase = true)
    }
}

internal fun encodeSqliteArray(array: Array<*>): String = buildString {
    appendSqliteJsonArray(array)
}

private fun StringBuilder.appendSqliteJsonArray(array: Array<*>) {
    append('[')
    for (i in array.indices) {
        if (i > 0) append(',')
        appendSqliteJsonValue(array[i])
    }
    append(']')
}

private fun StringBuilder.appendSqliteJsonValue(value: Any?) {
    when (value) {
        null -> append("null")
        is Boolean -> append(if (value) "true" else "false")
        is Byte, is Short, is Int, is Long -> append(value.toString())
        is UByte, is UShort, is UInt, is ULong -> append(value.toString())
        is Float -> if (value.isFinite()) append(value.toString()) else append("null")
        is Double -> if (value.isFinite()) append(value.toString()) else append("null")
        is org.jetbrains.exposed.v1.core.decimal.BigInteger -> append(value.toString())
        is org.jetbrains.exposed.v1.core.decimal.BigDecimal -> append(value.toString())
        is Array<*> -> appendSqliteJsonArray(value)
        is ByteArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                append(value[i].toInt())
            }
            append(']')
        }
        is ShortArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                append(value[i].toInt())
            }
            append(']')
        }
        is IntArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                append(value[i])
            }
            append(']')
        }
        is LongArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                append(value[i])
            }
            append(']')
        }
        is FloatArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                val v = value[i]
                if (v.isFinite()) append(v.toString()) else append("null")
            }
            append(']')
        }
        is DoubleArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                val v = value[i]
                if (v.isFinite()) append(v.toString()) else append("null")
            }
            append(']')
        }
        is BooleanArray -> {
            append('[')
            for (i in value.indices) {
                if (i > 0) append(',')
                append(if (value[i]) "true" else "false")
            }
            append(']')
        }
        else -> appendJsonString(value.toString())
    }
}

private fun StringBuilder.appendJsonString(text: String) {
    append('"')
    for (c in text) {
        when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) {
                append("\\u")
                val hex = c.code.toString(16)
                repeat(4 - hex.length) { append('0') }
                append(hex)
            } else {
                append(c)
            }
        }
    }
    append('"')
}

internal fun isSqliteInsertStatement(sql: String): Boolean {
    val len = sql.length
    var i = skipSqliteTrivia(sql, 0)
    if (i >= len) return false
    val first = readSqliteWord(sql, i) ?: return false
    if (first.equals("INSERT", ignoreCase = true) || first.equals("REPLACE", ignoreCase = true)) {
        return true
    }
    if (!first.equals("WITH", ignoreCase = true)) return false

    i += first.length
    var parenDepth = 0
    while (i < len) {
        i = skipSqliteTrivia(sql, i)
        if (i >= len) break
        when (val c = sql[i]) {
            '(' -> {
                parenDepth++
                i++
            }
            ')' -> {
                if (parenDepth > 0) parenDepth--
                i++
            }
            '\'' -> i = skipQuotedSegment(sql, i, '\'')
            '"' -> i = skipQuotedSegment(sql, i, '"')
            '`' -> i = skipQuotedSegment(sql, i, '`')
            '[' -> i = skipQuotedSegment(sql, i, ']')
            else -> if (c.isLetter() || c == '_') {
                val word = readSqliteWord(sql, i)!!
                if (parenDepth == 0) {
                    val upper = word.uppercase()
                    if (upper == "INSERT" || upper == "REPLACE") return true
                    if (upper == "SELECT" || upper == "UPDATE" || upper == "DELETE" || upper == "VALUES") return false
                }
                i += word.length
            } else {
                i++
            }
        }
    }
    return false
}

private fun skipSqliteTrivia(sql: String, start: Int): Int {
    var i = start
    val len = sql.length
    while (i < len) {
        val c = sql[i]
        when {
            c.isWhitespace() -> i++
            c == '-' && i + 1 < len && sql[i + 1] == '-' -> {
                val nl = sql.indexOf('\n', i + 2)
                i = if (nl < 0) len else nl + 1
            }
            c == '/' && i + 1 < len && sql[i + 1] == '*' -> {
                val end = sql.indexOf("*/", i + 2)
                i = if (end < 0) len else end + 2
            }
            else -> break
        }
    }
    return i
}

private fun skipQuotedSegment(sql: String, start: Int, closeChar: Char): Int {
    var i = start + 1
    val len = sql.length
    while (i < len) {
        if (sql[i] == closeChar) {
            if (i + 1 < len && sql[i + 1] == closeChar) {
                i += 2
            } else {
                return i + 1
            }
        } else {
            i++
        }
    }
    return len
}

private fun readSqliteWord(sql: String, start: Int): String? {
    val len = sql.length
    if (start >= len || !(sql[start].isLetter() || sql[start] == '_')) return null
    var i = start + 1
    while (i < len && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
    return sql.substring(start, i)
}

internal fun normalizeSqliteParam(value: Any?): Any? = when (value) {
    null -> null
    is Boolean -> if (value) 1L else 0L
    is Byte -> value.toLong()
    is Short -> value.toLong()
    is Int -> value.toLong()
    is Long -> value
    is UInt -> value.toLong()
    is UShort -> value.toLong()
    is UByte -> value.toLong()
    is ULong -> value.toString()
    is Float -> value.toDouble()
    is Double -> value
    is ByteArray -> value
    is org.jetbrains.exposed.v1.core.statements.api.ExposedBlob -> value.bytes
    is org.jetbrains.exposed.v1.core.decimal.BigDecimal -> value.toPlainString()
    is kotlin.uuid.Uuid -> value.toByteArray()
    else -> value.toString()
}
