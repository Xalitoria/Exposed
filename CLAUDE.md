# CLAUDE.md

This file provides guidance for working with `Xalitoria/Exposed` (default branch `kmp`; `main` remains pinned at the upstream `JetBrains/Exposed` fork base `3aa064805` for reference; Maven group `com.xalitoria.exposed`; Kotlin packages remain `org.jetbrains.exposed.v1.*`), a pure Kotlin Multiplatform (KMP) fork of JetBrains Exposed.

## Architecture Overview

Every KMP library module builds via `buildSrc/.../ExposedKmpPlugin.kt`, targeting 10 KMP targets:
- `jvm()` (JVM 17 / Android compatible via `-Xjdk-release=17`)
- `linuxX64()`, `linuxArm64()`, `macosArm64()`, `iosArm64()`, `iosSimulatorArm64()`, `mingwX64()`
- `js { nodejs(); browser() }` (browser test task disabled)
- `wasmJs { nodejs(); browser() }` (browser test task disabled)
- `wasmWasi { nodejs() }`

There is **zero reliance on the JVM** (`java.*`, `javax.*`, JDBC, R2DBC, SLF4J, Spring, BouncyCastle, or `kotlin-reflect`) in any non-JVM source set or target. (`exposed-bom` uses Gradle's `java-platform` plugin and `exposed-version-catalog` uses `version-catalog`; `exposed-driver-sqlite`'s `jvmMain` target uses `org.xerial:sqlite-jdbc` while Native uses direct `libsqlite3` cinterop, JS uses built-in `node:sqlite`, and Wasm uses `SqliteHostBridge`.)

## Modules

- **`exposed-core`**: SQL DSL, tables, columns, column types, expressions, functions, statements, 9 registered vendor dialects (`H2`, `MySQL`, `MariaDB`, `PostgreSQL`, `PostgreSQLNG`, `Redshift`, `SQLite`, `Oracle`, `SQLServer`), pure-Kotlin `BigDecimal`/`BigInteger`, `OffsetDateTime`, `SqlTypes`, `ExposedBlob`, `ExposedLogger`, OS/runtime CSPRNG (`@InternalApi` `secureRandomBytes`), OS recursive `PlatformLock`, weak-referenced `PlatformThreadLocal`, `ConcurrentMap`, `ConcurrentDeque`, and coroutine-safe `TransactionCoroutineContext` (`ThreadContextElement` on JVM, `ContinuationInterceptor` on Native/JS/Wasm).
- **`exposed-driver`**: Pure-KMP driver SPI (`SqlDriver`, `SqlConnection`, `SqlPreparedStatement`, `SqlResult`, `SqlRow`, `IsolationLevel`, `PooledSqlDriver`) and full suspending DSL execution engine (`KmpDatabase`, `KmpTransaction`, `suspendTransaction`, `Query`, `Queries`, `SchemaUtils`).
- **`exposed-driver-sqlite`**: Multiplatform SQLite driver (Native `libsqlite3` C-interop via `src/nativeInterop/cinterop/sqlite3.def` with vendored `include/sqlite3_exposed.h`, JS `node:sqlite` requiring Node.js `>= 22.16` / `>= 24.0` with `readBigInts: true` & `setReturnArrays(true)`, JVM `sqlite-jdbc`, WasmJS/WasmWasi `SqliteHostBridge`).
- **`exposed-driver-postgres`**: Pure-KMP PostgreSQL Wire Protocol v3.0 driver (TLS `SSLRequest` + `PgSslMode`, strict SCRAM-SHA-256 / opt-in-non-TLS MD5 & Cleartext auth state machine, Simple & Extended Query, `?`→`$N` placeholder rewriter, scalar/bytea/array OID codecs, JDK `Socket`/`SSLSocket` on JVM, Ktor TCP on Native, Node `node:net`+`node:tls` on JS, `PgTransportRegistry` on Wasm/custom JS runtimes).
- **`exposed-dao`**: Reflection-free suspending DAO (`Entity`, `IntEntity`, `UIntEntity`, `LongEntity`, `ULongEntity`, `UuidEntity`, `CompositeEntity`, `EntityClass`, `EntityCache` with automatic pre-commit flush, rollback clearing, and raw-DSL invalidation).
- **`exposed-kotlin-datetime`**: `kotlinx-datetime` & `kotlin.time` column types (UTC-standardized `Instant`) and null-safe SQL functions.
- **`exposed-json`**: `kotlinx-serialization-json` `json` / `jsonb` columns, conditions, and functions (`extract`, `castToJson`).
- **`exposed-crypt`**: Pure-Kotlin NIST SP 800-38D **AES-256-GCM** (`Algorithms.AES_256_PBE_GCM`), domain-separated **ChaCha20-HMAC-SHA256** (`Algorithms.CHACHA20_HMAC_SHA256`), raw-byte encryption (`Encryptor.encryptBytes`/`decryptBytes`), and `Pbkdf2Hasher` with OS CSPRNG nonces/salts.
- **`exposed-migration-core`**: Multiplatform migration engine (`MigrationUtilityApi`, concrete `MigrationUtils`) backed by `exposed-driver` and `kotlinx-io`.
- **`exposed-bom`** & **`exposed-version-catalog`**: Dependency alignment and Gradle catalog (both configured with Maven Central POM metadata and PGP signing).

## Platform & Security Defaults

- **PostgreSQL TLS & auth**: `PgConfig.sslMode` defaults to `PgSslMode.DISABLE` (unlike `libpq`'s `prefer`); pass `PgSslMode.VERIFY_FULL` / `?sslmode=verify-full` for remote connections. Both `allowCleartextAuth` and `allowMd5Auth` default to `false` (cleartext and MD5 are rejected over non-TLS; MD5 is allowed over TLS). On Native, Ktor TCP sockets do not support in-place `SSLRequest` TLS upgrade and fail closed unless a TLS-capable `PgTransportFactory` is registered via `PgTransportRegistry.factory`.
- **SQLite paths & pragmas**: `SqliteDriverConfig.allowUri` defaults to `false` (rejecting `file:` URIs, `?` query strings, and `:resource:`). On JVM, `enable_load_extension`, `open_mode`, and `temp_store_directory` query keys are rejected even when `allowUri = true`.
- **JS browser caveats**: `exposed-driver-sqlite` requires Node.js `node:sqlite` (`>= 22.16` / `>= 24.0` for `setReturnArrays(true)` / `columns()`), and `exposed-driver-postgres` defaults to `node:net` / `node:tls`. Neither is available in browsers (use `PgTransportRegistry.factory` for PostgreSQL or `SqliteHostBridge` for SQLite on Wasm).
- **Non-JVM dispatcher hops**: On Native/JS/Wasm, `TransactionCoroutineContext` is a `ContinuationInterceptor`, so plain `withContext(otherDispatcher)` replaces it and detaches the transaction; use `withTransactionContext(otherDispatcher) { ... }` when hopping dispatchers inside `suspendTransaction`.
- **Signing & snapshots**: Version is `2.0.0-kmp-SNAPSHOT` (resolve via Central Portal snapshots or `mavenLocal()` after `./gradlew publishToMavenLocal`). Remote publishing of non-SNAPSHOT releases fails fast if `SIGNING_KEY` is unset (`publishToMavenLocal` and `-SNAPSHOT` versions are unaffected).

## Common Commands

Prerequisites on Linux: JDK 21 (compiling to JVM 17 via `-Xjdk-release=17`), Node.js `>= 22.16` / `>= 24.0` (for `node:sqlite`), and `libsqlite3-dev` for **linking** native `linuxX64Test` binaries across all 6 SQLite-test modules (not cinterop — `sqlite3_exposed.h` is vendored). (`wasmJsNodeTest`/`wasmWasiNodeTest` are omitted for the 6 modules whose tests execute against SQLite, which requires a host `SqliteHostBridge` on Wasm; those targets are still cross-compiled.)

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

# Refresh KGP-managed Yarn lockfiles (kotlin-js-store/**/yarn.lock) after Kotlin/JS dependency updates
./gradlew kotlinUpgradeYarnLock kotlinWasmUpgradeYarnLock
```

## Key Conventions

- Keep **all non-JVM source sets** (every `*Main` and `*Test` except `jvmMain`/`jvmTest`) 100% free of JVM imports (`java.*`, `javax.*`, `kotlin.reflect.full.*`, `org.slf4j.*`, `org.springframework.*`, `io.r2dbc.*`, `org.bouncycastle.*`).
- Use `kotlin.uuid.Uuid`, `kotlinx.datetime.*`, `kotlin.time.Instant`/`Duration`, and `org.jetbrains.exposed.v1.core.decimal.BigDecimal`.
- Use `secureRandomBytes()` (`@InternalApi`, from `exposed-core`) for all internal cryptographic nonces, IVs, and salts — never `kotlin.random.Random`.
- Avoid `KClass.qualifiedName` in `commonMain` (unsupported on Kotlin/JS); use `KClass.simpleName`.
- Use explicit `import kotlin.jvm.JvmName` whenever `@JvmName` is needed in `commonMain`.
- Reflection-free patterns: override `IColumnType.clone()` on every concrete `ColumnType`, pass `EntityClass(table, ::MyEntity)`, and use `enumValues<T>()` in `inline reified` helpers.
- Note: `kotlin.mpp.enableCInteropCommonization=true` in `gradle.properties` is still required on Kotlin 2.4.21 (defaults to `false` unless experimental `separateKmpCompilation` is enabled) so `exposed-driver-sqlite`'s `nativeMain` can use commonized `sqlite3` bindings.
