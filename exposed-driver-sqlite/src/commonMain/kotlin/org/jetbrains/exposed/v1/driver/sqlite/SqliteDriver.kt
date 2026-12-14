package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.CoroutineDispatcher
import org.jetbrains.exposed.v1.core.SqlTypes
import org.jetbrains.exposed.v1.driver.spi.SqlDriver
import kotlin.concurrent.atomics.AtomicReference

/**
 * Configuration options for [SqliteDriver].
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
    val ioDispatcher: CoroutineDispatcher? = null
)

/**
 * Host bridge SPI enabling WebAssembly (`wasmJs` / `wasmWasi`) modules and custom embedders
 * to delegate SQLite operations to a host runtime (e.g., a Chasm WASM host).
 */
interface SqliteHostBridge {
    fun open(config: SqliteDriverConfig): Long
    fun close(handle: Long)
    fun execute(handle: Long, sql: String, params: List<Any?>): SqliteExecResult
    fun query(handle: Long, sql: String, params: List<Any?>): SqliteQueryResult
    fun version(): String = "3.45.0"
}

data class SqliteExecResult(
    val changes: Int,
    val lastInsertRowId: Long
)

data class SqliteQueryResult(
    val columns: List<String>,
    val rows: List<List<Any?>>
)

/**
 * Global host bridge registration for WASM runtimes without direct C-interop or Node.js bindings.
 */
object SqliteHostRegistry {
    private val bridgeRef = AtomicReference<SqliteHostBridge?>(null)

    var bridge: SqliteHostBridge?
        get() = bridgeRef.load()
        set(value) {
            bridgeRef.store(value)
        }
}

/**
 * Pure Kotlin Multiplatform SQLite [SqlDriver] implementation.
 *
 * - **Native (Linux, macOS, iOS, Windows)**: Direct C-interop to `libsqlite3`.
 * - **JVM / Android**: Standard SQLite engine.
 * - **JS (Node.js)**: Built-in `node:sqlite` (`DatabaseSync`).
 * - **WasmJS / WasmWasi**: Pluggable [SqliteHostBridge] via [SqliteHostRegistry] or [SqliteDriverConfig.bridge].
 */
expect class SqliteDriver(config: SqliteDriverConfig = SqliteDriverConfig()) : SqlDriver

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

internal fun isSqliteInsertStatement(sql: String): Boolean {
    val trimmed = sql.trimStart()
    return trimmed.startsWith("INSERT", ignoreCase = true) || trimmed.startsWith("REPLACE", ignoreCase = true)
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
