# CLAUDE.md

This file provides guidance for working with `Xalitoria/Exposed` (branch `kmp`, Maven group `com.xalitoria.exposed`; Kotlin packages remain `org.jetbrains.exposed.v1.*`), a pure Kotlin Multiplatform (KMP) fork of JetBrains Exposed.

## Architecture Overview

Every KMP library module builds via `buildSrc/.../ExposedKmpPlugin.kt`, targeting:
- `jvm()` (JVM 17 / Android compatible)
- `linuxX64()`, `linuxArm64()`, `macosArm64()`, `iosArm64()`, `iosSimulatorArm64()`, `mingwX64()`
- `js { nodejs(); browser() }`
- `wasmJs { nodejs(); browser() }`
- `wasmWasi { nodejs() }`

There is **zero reliance on the JVM** (`java.*`, `javax.*`, JDBC, R2DBC, SLF4J, Spring, or `kotlin-reflect`) in any `commonMain` source set or non-JVM target. (`exposed-bom` uses Gradle's `java-platform` plugin and `exposed-version-catalog` uses `version-catalog`; `exposed-driver-sqlite`'s `jvmMain` target uses `org.xerial:sqlite-jdbc` while Native uses direct `libsqlite3` cinterop, JS uses built-in `node:sqlite`, and Wasm uses `SqliteHostBridge`.)

## Modules

- **`exposed-core`**: SQL DSL, tables, columns, column types, expressions, functions, statements, 9 registered vendor dialects (`H2`, `MySQL`, `MariaDB`, `PostgreSQL`, `PostgreSQLNG`, `Redshift`, `SQLite`, `Oracle`, `SQLServer`), pure-Kotlin `BigDecimal`/`BigInteger`, `OffsetDateTime`, `SqlTypes`, `ExposedBlob`, `ExposedLogger`, OS/runtime CSPRNG `secureRandomBytes`, OS recursive `PlatformLock`, weak-referenced `PlatformThreadLocal`, `ConcurrentMap`, `ConcurrentDeque`, and coroutine-safe `TransactionCoroutineContext` (`ThreadContextElement` on JVM, `ContinuationInterceptor` on Native/JS/Wasm).
- **`exposed-driver`**: Pure-KMP driver SPI (`SqlDriver`, `SqlConnection`, `SqlPreparedStatement`, `SqlResult`, `SqlRow`, `IsolationLevel`, `PooledSqlDriver`) and full suspending DSL execution engine (`KmpDatabase`, `KmpTransaction`, `suspendTransaction`, `Query`, `Queries`, `SchemaUtils`).
- **`exposed-driver-sqlite`**: Multiplatform SQLite driver (Native `libsqlite3` C-interop via `src/nativeInterop/cinterop/sqlite3.def`, JS `node:sqlite` with `readBigInts: true` & `setReturnArrays(true)`, JVM `sqlite-jdbc`, WasmJS/WasmWasi `SqliteHostBridge`).
- **`exposed-driver-postgres`**: Pure-KMP PostgreSQL Wire Protocol v3.0 driver (TLS `SSLRequest` + `PgSslMode`, strict Cleartext/MD5/SCRAM-SHA-256 auth state machine, Simple & Extended Query, `?`→`$N` placeholder rewriter, scalar/bytea/array OID codecs, JDK `Socket`/`SSLSocket` on JVM, Ktor TCP on Native, Node `node:net`+`node:tls` on JS, `PgTransportRegistry` on Wasm).
- **`exposed-dao`**: Reflection-free suspending DAO (`Entity`, `IntEntity`, `UIntEntity`, `LongEntity`, `ULongEntity`, `UuidEntity`, `CompositeEntity`, `EntityClass`, `EntityCache` with automatic pre-commit flush, rollback clearing, and raw-DSL invalidation).
- **`exposed-kotlin-datetime`**: `kotlinx-datetime` & `kotlin.time` column types (UTC-standardized `Instant`) and null-safe SQL functions.
- **`exposed-json`**: `kotlinx-serialization-json` `json` / `jsonb` columns, conditions, and functions (`extract`, `castToJson`).
- **`exposed-crypt`**: Pure-Kotlin NIST SP 800-38D **AES-256-GCM** (`Algorithms.AES_256_PBE_GCM`), domain-separated **ChaCha20-HMAC-SHA256** (`Algorithms.CHACHA20_HMAC_SHA256`), raw-byte encryption (`Encryptor.encryptBytes`/`decryptBytes`), and `Pbkdf2Hasher` with OS CSPRNG nonces/salts.
- **`exposed-migration-core`**: Multiplatform migration engine (`MigrationUtilityApi`, concrete `MigrationUtils`) backed by `exposed-driver` and `kotlinx-io`.
- **`exposed-bom`** & **`exposed-version-catalog`**: Dependency alignment and Gradle catalog (both configured with Maven Central POM metadata and PGP signing).

## Common Commands

Prerequisites on Linux: JDK 21 (compiling to JVM 17 via `-Xjdk-release=17`) and `libsqlite3-dev` for `:linuxX64Test` cinterop. (`wasmJsNodeTest`/`wasmWasiNodeTest` are omitted for the 6 modules whose tests execute against SQLite, which requires a host `SqliteHostBridge` on Wasm; those targets are still cross-compiled.)

```bash
# Run core, driver, and postgres tests across all 5 runtime targets
./gradlew \
  :exposed-core:jvmTest :exposed-core:linuxX64Test :exposed-core:jsNodeTest :exposed-core:wasmJsNodeTest :exposed-core:wasmWasiNodeTest \
  :exposed-driver:jvmTest :exposed-driver:linuxX64Test :exposed-driver:jsNodeTest :exposed-driver:wasmJsNodeTest :exposed-driver:wasmWasiNodeTest \
  :exposed-driver-postgres:jvmTest :exposed-driver-postgres:linuxX64Test :exposed-driver-postgres:jsNodeTest :exposed-driver-postgres:wasmJsNodeTest :exposed-driver-postgres:wasmWasiNodeTest

# Run end-to-end SQLite, DAO, Crypt, JSON, DateTime, and Migration tests on JVM, Linux Native, and Node.js
./gradlew \
  :exposed-driver-sqlite:jvmTest :exposed-driver-sqlite:linuxX64Test :exposed-driver-sqlite:jsNodeTest \
  :exposed-dao:jvmTest :exposed-dao:linuxX64Test :exposed-dao:jsNodeTest \
  :exposed-crypt:jvmTest :exposed-crypt:linuxX64Test :exposed-crypt:jsNodeTest \
  :exposed-json:jvmTest :exposed-json:linuxX64Test :exposed-json:jsNodeTest \
  :exposed-kotlin-datetime:jvmTest :exposed-kotlin-datetime:linuxX64Test :exposed-kotlin-datetime:jsNodeTest \
  :exposed-migration-core:jvmTest :exposed-migration-core:linuxX64Test :exposed-migration-core:jsNodeTest
```

## Key Conventions

- Keep `commonMain` 100% free of JVM imports (`java.*`, `javax.*`, `kotlin.reflect.full.*`, `org.slf4j.*`).
- Use `kotlin.uuid.Uuid`, `kotlinx.datetime.*`, `kotlin.time.Instant`/`Duration`, and `org.jetbrains.exposed.v1.core.decimal.BigDecimal`.
- Use `secureRandomBytes()` from `exposed-core` for all cryptographic nonces, IVs, and salts — never `kotlin.random.Random`.
- Avoid `KClass.qualifiedName` in `commonMain` (unsupported on Kotlin/JS); use `KClass.simpleName`.
- Use explicit `import kotlin.jvm.JvmName` whenever `@JvmName` is needed in `commonMain`.
- Reflection-free patterns: override `IColumnType.clone()` on every concrete `ColumnType`, pass `EntityClass(table, ::MyEntity)`, and use `enumValues<T>()` in `inline reified` helpers.
