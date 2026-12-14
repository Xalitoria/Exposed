# Exposed KMP (`Xalitoria/Exposed`)

A pure **Kotlin Multiplatform** fork of [JetBrains/Exposed](https://github.com/JetBrains/Exposed) with **zero reliance on the JVM**, JDBC, R2DBC, SLF4J, or `kotlin-reflect`.

## Supported Targets

Every library module builds with the `exposed-kmp` Gradle convention plugin (Kotlin `2.4.21`, Gradle `9.9.2`) targeting:

- **Native**: `linuxX64`, `linuxArm64`, `macosArm64`, `iosArm64`, `iosSimulatorArm64`, `mingwX64`
- **WebAssembly**: `wasmWasi` (for standalone/embedded WASM runtimes such as Chasm), `wasmJs`
- **JavaScript**: `js` (Node.js & Browser)
- **JVM / Android**: `jvm` (JVM 17 bytecode, directly consumable on JVM & Android)

## Modules

| Module | Description |
| --- | --- |
| `exposed-core` | SQL DSL, Tables, Columns, ColumnTypes, Expressions, Functions, Window Functions, Statements, 7 Vendor Dialects, pure-Kotlin `BigDecimal`/`BigInteger`, `OffsetDateTime`, `SqlTypes`, `ExposedBlob`, `ExposedLogger`. Zero `java.*`, zero `kotlin-reflect`. |
| `exposed-driver` | Pure-KMP Driver SPI (`SqlDriver`, `SqlConnection`, `SqlPreparedStatement`, `SqlResult`, `SqlRow`, `IsolationLevel`, `PooledSqlDriver`) and full suspending DSL execution engine (`KmpDatabase`, `KmpTransaction`, `suspendTransaction`, `Query`, `SchemaUtils`). |
| `exposed-driver-sqlite` | Pure-KMP SQLite driver: direct `libsqlite3` C-interop on Native (`linux*`, `macos*`, `ios*`, `mingw*`), built-in `node:sqlite` on JS, `sqlite-jdbc` on JVM, and pluggable `SqliteHostBridge` on `wasmJs` / `wasmWasi`. |
| `exposed-driver-postgres` | Pure-KMP PostgreSQL Wire Protocol v3.0 driver (Startup, Cleartext, MD5, SCRAM-SHA-256, Simple & Extended Query, `?` → `$1..$N` rewriter, OID codecs, transactions, savepoints) over Ktor TCP sockets (JVM & Native), Node `net` (JS), and pluggable `PgTransportFactory` (WasmJS / WasmWasi). |
| `exposed-dao` | Pure-KMP, reflection-free suspending DAO (`Entity`, `IntEntity`, `LongEntity`, `UuidEntity`, `EntityClass`, `EntityCache`, column delegates, relationships). |
| `exposed-kotlin-datetime` | Multiplatform `kotlinx-datetime` & `kotlin.time.Instant`/`Duration` column types and SQL date/time functions. |
| `exposed-json` | Multiplatform `kotlinx-serialization-json` `json` and `jsonb` column types, conditions, and functions. |
| `exposed-crypt` | Pure-KMP authenticated encryption (`ChaCha20 + HMAC-SHA256`, PBKDF2-HMAC-SHA256 key derivation) and `Pbkdf2Hasher` password hashing with zero external crypto dependencies. |
| `exposed-migration-core` | Multiplatform migration utilities backed by `kotlinx-io`. |
| `exposed-bom` | Bill of Materials for version alignment across modules. |
| `exposed-version-catalog` | Gradle Version Catalog publishing all modules. |

## Quick Start

```kotlin
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver

object Players : IntIdTable("players") {
    val name = varchar("name", 64)
    val balance = decimal("balance", 12, 2)
}

suspend fun main() {
    val db = KmpDatabase.connect(SqliteDriver(":memory:"))
    try {
        suspendTransaction(db) {
            SchemaUtils.create(Players)
            Players.insert {
                it[name] = "Steve"
                it[balance] = BigDecimal("250.50")
            }
            val rows = Players.selectAll()
                .where { Players.name eq "Steve" }
                .toList()
            println(rows.single()[Players.balance])
        }
    } finally {
        db.close()
    }
}
```

### Pure-KMP PostgreSQL Wire Protocol v3.0

```kotlin
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.postgres.PostgresDriver
import org.jetbrains.exposed.v1.driver.spi.PooledSqlDriver

val driver = PooledSqlDriver(
    PostgresDriver("postgresql://user:password@localhost:5432/mydb"),
    maxConnections = 10
)
val db = KmpDatabase.connect(driver)
```

### WebAssembly (`wasmWasi` / `wasmJs`) Host Bridge

WASM modules can plug in a host-provided SQLite bridge or TCP socket transport:

```kotlin
// SQLite host bridge
SqliteHostRegistry.bridge = myHostSqliteBridge

// PostgreSQL host transport
PgTransportRegistry.factory = myHostSocketTransportFactory
```

## Building & Testing

```bash
# Run tests across JVM, Linux Native, JS, WasmJS, and WasmWasi
./gradlew :exposed-core:jvmTest :exposed-core:linuxX64Test :exposed-core:jsNodeTest :exposed-core:wasmJsNodeTest :exposed-core:wasmWasiNodeTest
./gradlew :exposed-driver-sqlite:jvmTest :exposed-driver-sqlite:linuxX64Test :exposed-driver-sqlite:jsNodeTest
./gradlew :exposed-driver-postgres:jvmTest :exposed-driver-postgres:linuxX64Test :exposed-driver-postgres:jsNodeTest :exposed-driver-postgres:wasmJsNodeTest :exposed-driver-postgres:wasmWasiNodeTest
./gradlew :exposed-dao:jvmTest :exposed-dao:linuxX64Test :exposed-dao:jsNodeTest
```

## License

Apache License 2.0 — see [LICENSE.txt](LICENSE.txt).
