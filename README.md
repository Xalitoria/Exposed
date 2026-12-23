# Exposed KMP (`Xalitoria/Exposed`)

A pure **Kotlin Multiplatform** fork of [JetBrains/Exposed](https://github.com/JetBrains/Exposed) with **zero reliance on the JVM** (`java.*`, `javax.*`, JDBC, R2DBC, SLF4J, Spring, BouncyCastle, or `kotlin-reflect`) in any non-JVM source set or target.

- **Default branch**: `kmp` (`git clone` checks out `kmp` directly). The `main` branch remains pinned at the upstream `JetBrains/Exposed` fork base (`3aa064805`) for reference.
- **Maven coordinates**: `com.xalitoria.exposed` (Kotlin imports intentionally remain `org.jetbrains.exposed.v1.*` for source compatibility with upstream Exposed).

## Installation

> **Snapshot status:** This repository is currently at `2.0.0-kmp-SNAPSHOT`. Maven Central does **not** host `-SNAPSHOT` artifacts, so configure the Sonatype Central Portal snapshots repository and/or publish locally with `./gradlew publishToMavenLocal` and enable `mavenLocal()`.

```kotlin
repositories {
    mavenCentral()
    maven("https://central.sonatype.com/repository/maven-snapshots/")
    // Or resolve a local build after running `./gradlew publishToMavenLocal`:
    // mavenLocal()
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("com.xalitoria.exposed:exposed-bom:2.0.0-kmp-SNAPSHOT"))
            implementation("com.xalitoria.exposed:exposed-core")
            implementation("com.xalitoria.exposed:exposed-driver-sqlite") // or exposed-driver-postgres (exposes exposed-driver transitively)
        }
    }
}
```

Both `exposed-driver-sqlite` and `exposed-driver-postgres` expose `exposed-driver` (and `exposed-core`) transitively via `api`; only add `com.xalitoria.exposed:exposed-driver` directly if your module is driver-agnostic. See [exposed-bom/README.md](exposed-bom/README.md) and [exposed-version-catalog/README.md](exposed-version-catalog/README.md) for BOM and Gradle version catalog usage.

## Supported Targets

Every KMP library module builds with the `exposed-kmp` Gradle convention plugin (Kotlin `2.5.0`, Gradle `9.9.4`) targeting 10 KMP targets:

- **Native**: `linuxX64`, `linuxArm64`, `macosArm64`, `iosArm64`, `iosSimulatorArm64`, `mingwX64`
- **WebAssembly**: `wasmWasi` (for standalone/embedded WASM runtimes such as Chasm), `wasmJs`
- **JavaScript**: `js` (Node.js & Browser; see driver caveats below)
- **JVM / Android**: `jvm` (JVM 17 bytecode, directly consumable on JVM & Android)

## Modules

| Module                    | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
|---------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `exposed-core`            | SQL DSL, Tables, Columns, ColumnTypes, Expressions, Functions, Window Functions, Statements, 9 registered vendor dialects (`H2`, `MySQL`, `MariaDB`, `PostgreSQL`, `PostgreSQLNG`, `Redshift`, `SQLite`, `Oracle`, `SQLServer`), pure-Kotlin `BigDecimal`/`BigInteger`, `OffsetDateTime`, `SqlTypes`, `ExposedBlob`, `ExposedLogger`, OS CSPRNG (`@InternalApi` `secureRandomBytes`), OS recursive locks, and coroutine-safe transaction context propagation. Zero `java.*`, zero `kotlin-reflect`. |
| `exposed-driver`          | Pure-KMP Driver SPI (`SqlDriver`, `SqlConnection`, `SqlPreparedStatement`, `SqlResult`, `SqlRow`, `IsolationLevel`, `PooledSqlDriver`) and full suspending DSL execution engine (`KmpDatabase`, `KmpTransaction`, `suspendTransaction`, `Query`, `Queries`, `SchemaUtils`).                                                                                                                                                                                                                         |
| `exposed-driver-sqlite`   | Multiplatform SQLite driver: direct `libsqlite3` C-interop on Native (`linux*`, `macos*`, `ios*`, `mingw*`), built-in `node:sqlite` (Node.js `>= 22.16` / `>= 24.0`, with 64-bit `BigInt` & positional row arrays) on JS, pluggable `SqliteHostBridge` on `wasmJs` / `wasmWasi`, and `org.xerial:sqlite-jdbc` on the `jvm` target.                                                                                                                                                                  |
| `exposed-driver-postgres` | Pure-KMP PostgreSQL Wire Protocol v3.0 driver (SSL/TLS `SSLRequest` negotiation via `PgSslMode`, strict SCRAM-SHA-256 / opt-in-non-TLS MD5 & Cleartext auth state machine, Simple & Extended Query, `?` → `$1..$N` rewriter, scalar/bytea/array OID codecs, transactions, savepoints) over JDK `Socket`/`SSLSocket` (JVM), Ktor TCP sockets (Native), Node `node:net` + `node:tls` (JS), and pluggable `PgTransportFactory` (WasmJS / WasmWasi / custom JS runtimes).                               |
| `exposed-dao`             | Pure-KMP, reflection-free suspending DAO (`Entity`, `IntEntity`, `UIntEntity`, `LongEntity`, `ULongEntity`, `UuidEntity`, `CompositeEntity`, `EntityClass`, `EntityCache` with automatic pre-commit flush, rollback clearing, and raw-DSL invalidation).                                                                                                                                                                                                                                            |
| `exposed-kotlin-datetime` | Multiplatform `kotlinx-datetime` & `kotlin.time.Instant`/`Duration` column types (UTC-standardized `Instant`) and null-safe SQL date/time functions.                                                                                                                                                                                                                                                                                                                                                |
| `exposed-json`            | Multiplatform `kotlinx-serialization-json` `json` and `jsonb` column types, conditions, and functions (`extract`, `castToJson`).                                                                                                                                                                                                                                                                                                                                                                    |
| `exposed-crypt`           | Pure-KMP authenticated encryption with OS CSPRNG nonces: NIST SP 800-38D **AES-256-GCM** (`Algorithms.AES_256_PBE_GCM`), domain-separated **ChaCha20-HMAC-SHA256** (`Algorithms.CHACHA20_HMAC_SHA256`), raw-byte encryption for `encryptedBinary`, and hardened `Pbkdf2Hasher`.                                                                                                                                                                                                                     |
| `exposed-migration-core`  | Multiplatform migration utilities (`MigrationUtilityApi` and concrete `MigrationUtils`) backed by `exposed-driver` and `kotlinx-io`.                                                                                                                                                                                                                                                                                                                                                                |
| `exposed-bom`             | Bill of Materials (`java-platform`) for version alignment across all modules.                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `exposed-version-catalog` | Gradle Version Catalog (`version-catalog`) publishing all modules.                                                                                                                                                                                                                                                                                                                                                                                                                                  |

## Platform & Security Defaults

- **PostgreSQL TLS default (`PgSslMode.DISABLE`)**: Unlike `libpq` (which defaults to `prefer`), `PgConfig.sslMode` defaults to `PgSslMode.DISABLE`. Always pass `?sslmode=verify-full` (or `PgSslMode.VERIFY_FULL`) for remote connections. Note that `allow` maps to `PREFER`, `PREFER`/`REQUIRE` encrypt without verifying server certificates or hostnames, and unsupported client-cert parameters (`sslrootcert`, `sslcert`, `sslkey`, `sslcrl`, `sslpassword`) fail closed.
- **PostgreSQL password auth defaults**: Both `allowCleartextAuth` and `allowMd5Auth` default to `false`. `PostgresDriver` refuses `AuthenticationCleartextPassword` and `AuthenticationMD5Password` over non-TLS connections (MD5 is permitted over TLS; opt in over non-TLS only on trusted local networks, and prefer `SCRAM-SHA-256`).
- **Native PostgreSQL TLS**: Ktor TCP sockets on Native do not yet support in-place `SSLRequest` TLS upgrade. Requesting TLS fails closed unless a TLS-capable `PgTransportFactory` is registered via `PgTransportRegistry.factory`.
- **SQLite URI & pragma restrictions (`SqliteDriverConfig.allowUri = false`)**: `file:` URIs and `?` query parameters in `path` (as well as `:resource:` paths) are rejected by default. On JVM, dangerous `org.xerial:sqlite-jdbc` pragma query keys (`enable_load_extension`, `open_mode`, `temp_store_directory`) are rejected even when `allowUri = true`.
- **JavaScript (Browser vs. Node.js) drivers**: `exposed-driver-sqlite` depends on Node.js's built-in `node:sqlite` module (requires **Node.js `>= 22.16` / `>= 24.0`** for `setReturnArrays(true)` and `columns()`) and `exposed-driver-postgres` defaults to `node:net` / `node:tls`. Neither built-in module is available in web browsers, and browser test tasks are disabled in `ExposedKmpPlugin`. On browser/JS (for PostgreSQL) or Wasm, supply a custom `PgTransportFactory` via `PgTransportRegistry.factory`; on Wasm (for SQLite), supply a `SqliteHostBridge`.
- **Non-JVM coroutine dispatcher hops**: On JVM, `TransactionCoroutineContext` uses `ThreadContextElement`, so `withContext(Dispatchers.IO)` preserves the active transaction. On Native, JS, and Wasm, it uses a `ContinuationInterceptor`, so a plain `withContext(otherDispatcher)` replaces the interceptor and detaches the active transaction — use `withTransactionContext(otherDispatcher) { ... }` when switching dispatchers inside `suspendTransaction` on non-JVM targets.
- **Internal CSPRNG helper**: `secureRandomBytes()` in `exposed-core` is annotated `@InternalApi` for internal framework use (e.g., `exposed-crypt`, `exposed-driver-postgres`) rather than as a stable public API.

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

**Prerequisites:**
- **JDK 21** (bytecode targets JVM 17 via `-Xjdk-release=17`).
- **Node.js `>= 22.16` / `>= 24.0`** when running JS tests against `exposed-driver-sqlite` (`node:sqlite` `setReturnArrays(true)` / `columns()`).
- **`libsqlite3-dev`** on Linux for **linking** native `linuxX64Test` executables across all 6 SQLite-test modules (`exposed-driver-sqlite`, `exposed-dao`, `exposed-crypt`, `exposed-json`, `exposed-kotlin-datetime`, `exposed-migration-core`). (The SQLite C header is vendored in `exposed-driver-sqlite/src/nativeInterop/cinterop/include/sqlite3_exposed.h`, so `libsqlite3-dev` is needed for linking rather than cinterop generation.)

> Note: `wasmJsNodeTest` and `wasmWasiNodeTest` are run on `exposed-core`, `exposed-driver`, and `exposed-driver-postgres`. The remaining 6 modules rely on `exposed-driver-sqlite` integration tests, which require a host-provided `SqliteHostBridge` at runtime on WebAssembly; their Wasm targets are still verified via compilation.
>
> Automated CI (`.github/workflows/ci.yml`) currently runs on `ubuntu-latest` only: `linuxArm64`, `mingwX64`, `macosArm64`, `iosArm64`, and `iosSimulatorArm64` are cross-compiled where supported on Linux, while macOS/Windows native test execution and `exposed-driver-sqlite` Apple cinterop compilation are not yet covered by CI. Dokka API documentation generation and an automated Maven Central release workflow are not yet configured.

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

# Publish all modules locally (for mavenLocal() consumption)
./gradlew publishToMavenLocal
```

## License

Apache License 2.0 — see [LICENSE.txt](LICENSE.txt).
