# CLAUDE.md

This file provides guidance for working with `Xalitoria/Exposed`, a pure Kotlin Multiplatform (KMP) fork of JetBrains Exposed.

## Architecture Overview

Every module in this repository is pure Kotlin Multiplatform (`buildSrc/.../ExposedKmpPlugin.kt`), targeting:
- `jvm()` (JVM 17 / Android compatible)
- `linuxX64()`, `linuxArm64()`, `macosArm64()`, `iosArm64()`, `iosSimulatorArm64()`, `mingwX64()`
- `js { nodejs(); browser() }`
- `wasmJs { nodejs(); browser() }`
- `wasmWasi { nodejs() }`

There is **zero reliance on the JVM** (`java.*`, `javax.*`, JDBC, R2DBC, SLF4J, Spring, or `kotlin-reflect`) in any `commonMain` source set.

## Modules

- **`exposed-core`**: SQL DSL, tables, columns, column types, expressions, functions, statements, 7 dialects, pure-Kotlin `BigDecimal`/`BigInteger`, `OffsetDateTime`, `SqlTypes`, `ExposedBlob`, `ExposedLogger`, and minimal platform concurrency primitives (`ConcurrentMap`, `ConcurrentDeque`, `PlatformThreadLocal`, `PlatformLock`, `TransactionContextElement`).
- **`exposed-driver`**: Pure-KMP driver SPI (`SqlDriver`, `SqlConnection`, `SqlPreparedStatement`, `SqlResult`, `SqlRow`, `IsolationLevel`, `PooledSqlDriver`) and full suspending DSL execution engine (`KmpDatabase`, `KmpTransaction`, `suspendTransaction`, `Query`, `Queries`, `SchemaUtils`).
- **`exposed-driver-sqlite`**: Pure-KMP SQLite driver (Native `libsqlite3` C-interop via `src/nativeInterop/cinterop/sqlite3.def`, JS `node:sqlite`, JVM `sqlite-jdbc`, WasmJS/WasmWasi `SqliteHostBridge`).
- **`exposed-driver-postgres`**: Pure-KMP PostgreSQL Wire Protocol v3.0 driver (pure-Kotlin MD5/SHA-256/HMAC/PBKDF2/SCRAM-SHA-256, Simple & Extended Query, `?`→`$N` placeholder rewriting, OID codecs, Ktor TCP transport on JVM/Native, Node `net` on JS, `PgTransportRegistry` on Wasm).
- **`exposed-dao`**: Reflection-free suspending DAO (`Entity`, `IntEntity`, `LongEntity`, `UuidEntity`, `EntityClass`, `EntityCache`).
- **`exposed-kotlin-datetime`**: `kotlinx-datetime` & `kotlin.time` column types and SQL functions.
- **`exposed-json`**: `kotlinx-serialization-json` `json` / `jsonb` columns and functions.
- **`exposed-crypt`**: Pure-Kotlin ChaCha20 + HMAC-SHA256 authenticated encryption and PBKDF2-HMAC-SHA256 hashing.
- **`exposed-migration-core`**: Multiplatform migration helpers using `kotlinx-io`.
- **`exposed-bom`** & **`exposed-version-catalog`**: Dependency alignment and Gradle catalog.

## Common Commands

```bash
# Run core, driver, postgres, crypt, and migration tests across all 5 runtime targets
./gradlew :exposed-core:jvmTest :exposed-core:linuxX64Test :exposed-core:jsNodeTest :exposed-core:wasmJsNodeTest :exposed-core:wasmWasiNodeTest
./gradlew :exposed-driver:jvmTest :exposed-driver:linuxX64Test :exposed-driver:jsNodeTest :exposed-driver:wasmJsNodeTest :exposed-driver:wasmWasiNodeTest
./gradlew :exposed-driver-postgres:jvmTest :exposed-driver-postgres:linuxX64Test :exposed-driver-postgres:jsNodeTest :exposed-driver-postgres:wasmJsNodeTest :exposed-driver-postgres:wasmWasiNodeTest

# Run end-to-end SQLite & DAO tests on JVM, Native Linux, and Node.js
./gradlew :exposed-driver-sqlite:jvmTest :exposed-driver-sqlite:linuxX64Test :exposed-driver-sqlite:jsNodeTest
./gradlew :exposed-dao:jvmTest :exposed-dao:linuxX64Test :exposed-dao:jsNodeTest
```

## Key Conventions

- Keep `commonMain` 100% free of JVM imports (`java.*`, `javax.*`, `kotlin.reflect.full.*`, `org.slf4j.*`).
- Use `kotlin.uuid.Uuid`, `kotlinx.datetime.*`, `kotlin.time.Instant`/`Duration`, and `org.jetbrains.exposed.v1.core.decimal.BigDecimal`.
- Avoid `KClass.qualifiedName` in `commonMain` (unsupported on Kotlin/JS); use `KClass.simpleName`.
- Use explicit `import kotlin.jvm.JvmName` whenever `@JvmName` is needed in `commonMain`.
- Reflection-free patterns: `IColumnType.clone()`, `EntityClass(table, ::MyEntity)`, and `enumValues<T>()` in `inline reified` helpers.
