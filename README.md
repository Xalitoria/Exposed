# Exposed KMP (`Xalitoria/Exposed`)

A pure **Kotlin Multiplatform** fork of [JetBrains/Exposed](https://github.com/JetBrains/Exposed) with **zero reliance on the JVM** (`java.*`, `javax.*`, JDBC, R2DBC, SLF4J, or `kotlin-reflect`) in any `commonMain` source set or non-JVM target.

Maven group: `com.xalitoria.exposed` (Kotlin imports intentionally remain `org.jetbrains.exposed.v1.*` for source compatibility with upstream Exposed).

## Installation

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("com.xalitoria.exposed:exposed-bom:2.0.0-kmp-SNAPSHOT"))
            implementation("com.xalitoria.exposed:exposed-core")
            implementation("com.xalitoria.exposed:exposed-driver")
            implementation("com.xalitoria.exposed:exposed-driver-sqlite") // or exposed-driver-postgres
        }
    }
}
```

See [exposed-bom/README.md](exposed-bom/README.md) and [exposed-version-catalog/README.md](exposed-version-catalog/README.md) for BOM and Gradle version catalog usage.

## Supported Targets

Every KMP library module builds with the `exposed-kmp` Gradle convention plugin (Kotlin `2.4.21`, Gradle `9.9.2`) targeting:

- **Native**: `linuxX64`, `linuxArm64`, `macosArm64`, `iosArm64`, `iosSimulatorArm64`, `mingwX64`
- **WebAssembly**: `wasmWasi` (for standalone/embedded WASM runtimes such as Chasm), `wasmJs`
- **JavaScript**: `js` (Node.js & Browser)
- **JVM / Android**: `jvm` (JVM 17 bytecode, directly consumable on JVM & Android)

## Modules

| Module | Description |
| --- | --- |
| `exposed-core` | SQL DSL, Tables, Columns, ColumnTypes, Expressions, Functions, Window Functions, Statements, 9 registered vendor dialects (`H2`, `MySQL`, `MariaDB`, `PostgreSQL`, `PostgreSQLNG`, `Redshift`, `SQLite`, `Oracle`, `SQLServer`), pure-Kotlin `BigDecimal`/`BigInteger`, `OffsetDateTime`, `SqlTypes`, `ExposedBlob`, `ExposedLogger`, OS CSPRNG (`secureRandomBytes`), OS recursive locks, and coroutine-safe transaction context propagation. Zero `java.*`, zero `kotlin-reflect`. |
| `exposed-driver` | Pure-KMP Driver SPI (`SqlDriver`, `SqlConnection`, `SqlPreparedStatement`, `SqlResult`, `SqlRow`, `IsolationLevel`, `PooledSqlDriver`) and full suspending DSL execution engine (`KmpDatabase`, `KmpTransaction`, `suspendTransaction`, `Query`, `Queries`, `SchemaUtils`). |
| `exposed-driver-sqlite` | Multiplatform SQLite driver: direct `libsqlite3` C-interop on Native (`linux*`, `macos*`, `ios*`, `mingw*`), built-in `node:sqlite` (with 64-bit `BigInt` & positional row arrays) on JS, pluggable `SqliteHostBridge` on `wasmJs` / `wasmWasi`, and `org.xerial:sqlite-jdbc` on the `jvm` target. |
| `exposed-driver-postgres` | Pure-KMP PostgreSQL Wire Protocol v3.0 driver (SSL/TLS `SSLRequest` negotiation via `PgSslMode`, strict Cleartext / MD5 / SCRAM-SHA-256 auth state machine, Simple & Extended Query, `?` → `$1..$N` rewriter, scalar/bytea/array OID codecs, transactions, savepoints) over JDK `Socket`/`SSLSocket` (JVM), Ktor TCP sockets (Native), Node `node:net` + `node:tls` (JS), and pluggable `PgTransportFactory` (WasmJS / WasmWasi). |
| `exposed-dao` | Pure-KMP, reflection-free suspending DAO (`Entity`, `IntEntity`, `UIntEntity`, `LongEntity`, `ULongEntity`, `UuidEntity`, `CompositeEntity`, `EntityClass`, `EntityCache` with automatic pre-commit flush, rollback clearing, and raw-DSL invalidation). |
| `exposed-kotlin-datetime` | Multiplatform `kotlinx-datetime` & `kotlin.time.Instant`/`Duration` column types (UTC-standardized `Instant`) and null-safe SQL date/time functions. |
| `exposed-json` | Multiplatform `kotlinx-serialization-json` `json` and `jsonb` column types, conditions, and functions (`extract`, `castToJson`). |
| `exposed-crypt` | Pure-KMP authenticated encryption with OS CSPRNG nonces: NIST SP 800-38D **AES-256-GCM** (`Algorithms.AES_256_PBE_GCM`), domain-separated **ChaCha20-HMAC-SHA256** (`Algorithms.CHACHA20_HMAC_SHA256`), raw-byte encryption for `encryptedBinary`, and hardened `Pbkdf2Hasher`. |
| `exposed-migration-core` | Multiplatform migration utilities (`MigrationUtilityApi` and concrete `MigrationUtils`) backed by `exposed-driver` and `kotlinx-io`. |
| `exposed-bom` | Bill of Materials (`java-platform`) for version alignment across all modules. |
| `exposed-version-catalog` | Gradle Version Catalog (`version-catalog`) publishing all modules. |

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

### Pure-KMP PostgreSQL Wire Protocol v3.0 (with TLS)

```kotlin
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.postgres.PostgresDriver
import org.jetbrains.exposed.v1.driver.spi.PooledSqlDriver

val driver = PooledSqlDriver(
    PostgresDriver("postgresql://user:password@db.example.com:5432/mydb?sslmode=verify-full"),
    maxConnections = 10
)
val db = KmpDatabase.connect(driver)
```

### WebAssembly (`wasmWasi` / `wasmJs`) Host Bridge

WASM modules can plug in a host-provided SQLite bridge or TCP/TLS socket transport:

```kotlin
import org.jetbrains.exposed.v1.driver.postgres.PgTransportRegistry
import org.jetbrains.exposed.v1.driver.sqlite.SqliteHostRegistry

// SQLite host bridge (global registry or per-driver via SqliteDriverConfig(bridge = ...))
SqliteHostRegistry.bridge = myHostSqliteBridge

// PostgreSQL host transport (implement PgTransport.upgradeToTls for TLS support)
PgTransportRegistry.factory = myHostSocketTransportFactory
```

## Building & Testing

**Prerequisites:** JDK 21 (bytecode targets JVM 17 via `-Xjdk-release=17`), and `libsqlite3-dev` on Linux for `:exposed-driver-sqlite:linuxX64Test`.

> Note: `wasmJsNodeTest` and `wasmWasiNodeTest` are run on `exposed-core`, `exposed-driver`, and `exposed-driver-postgres`. The remaining 6 modules rely on `exposed-driver-sqlite` integration tests, which require a host-provided `SqliteHostBridge` at runtime on WebAssembly; their Wasm targets are still verified via compilation.

```bash
# Run tests across JVM, Linux Native, Node.js JS, WasmJS, and WasmWasi
./gradlew \
  :exposed-core:jvmTest :exposed-core:linuxX64Test :exposed-core:jsNodeTest :exposed-core:wasmJsNodeTest :exposed-core:wasmWasiNodeTest \
  :exposed-driver:jvmTest :exposed-driver:linuxX64Test :exposed-driver:jsNodeTest :exposed-driver:wasmJsNodeTest :exposed-driver:wasmWasiNodeTest \
  :exposed-driver-sqlite:jvmTest :exposed-driver-sqlite:linuxX64Test :exposed-driver-sqlite:jsNodeTest \
  :exposed-driver-postgres:jvmTest :exposed-driver-postgres:linuxX64Test :exposed-driver-postgres:jsNodeTest :exposed-driver-postgres:wasmJsNodeTest :exposed-driver-postgres:wasmWasiNodeTest \
  :exposed-dao:jvmTest :exposed-dao:linuxX64Test :exposed-dao:jsNodeTest \
  :exposed-crypt:jvmTest :exposed-crypt:linuxX64Test :exposed-crypt:jsNodeTest \
  :exposed-json:jvmTest :exposed-json:linuxX64Test :exposed-json:jsNodeTest \
  :exposed-kotlin-datetime:jvmTest :exposed-kotlin-datetime:linuxX64Test :exposed-kotlin-datetime:jsNodeTest \
  :exposed-migration-core:jvmTest :exposed-migration-core:linuxX64Test :exposed-migration-core:jsNodeTest
```

## License

Apache License 2.0 — see [LICENSE.txt](LICENSE.txt).
