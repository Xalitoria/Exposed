---
name: fix-bug
description: "End-to-end bug fix workflow for Xalitoria/Exposed (pure KMP fork, default branch `kmp`). Accepts a GitHub issue (`#NUMBER` or URL), fetches details, writes a failing reproducer test on a new branch, implements the fix, verifies across KMP targets and zero-JVM-import rules, and prepares a Conventional Commits PR targeting `kmp`."
user_invocable: true
---

# Fix Bug Skill (`Xalitoria/Exposed`)

Concise bug-fix workflow for **`Xalitoria/Exposed`**, a pure Kotlin Multiplatform fork of JetBrains Exposed:
- **Default branch**: `kmp` (`main` stays at the upstream fork base `3aa064805` for reference — never base PRs on `main`).
- **Coordinates**: Maven group `com.xalitoria.exposed`; Kotlin packages remain `org.jetbrains.exposed.v1.*`.
- **11 modules**:
  - 9 KMP library modules: `exposed-core`, `exposed-driver`, `exposed-driver-sqlite`, `exposed-driver-postgres`, `exposed-dao`, `exposed-kotlin-datetime`, `exposed-json`, `exposed-crypt`, `exposed-migration-core`.
  - 2 Gradle packaging modules: `exposed-bom` (`java-platform`), `exposed-version-catalog` (`version-catalog`).
- **10 KMP targets** (via `buildSrc/.../ExposedKmpPlugin.kt`, Kotlin `2.4.21`, Gradle `9.9.2`):
  - `jvm` (JVM 17 bytecode via `-Xjdk-release=17`, Android-compatible)
  - `linuxX64`, `linuxArm64`, `macosArm64`, `iosArm64`, `iosSimulatorArm64`, `mingwX64`
  - `js` (`nodejs`, `browser` — browser tests disabled)
  - `wasmJs` (`nodejs`, `browser` — browser tests disabled)
  - `wasmWasi` (`nodejs`)

## 1. Parse and Fetch the Issue

Accept `#NUMBER` or `https://github.com/Xalitoria/Exposed/issues/NUMBER` and fetch it with `gh`:

```bash
gh issue view NUMBER --repo Xalitoria/Exposed --comments
```

Optionally save the JSON snapshot to `/issues/github/github-NUMBER.json` (gitignored via `.gitignore`).

Extract:
- Title, description, comments, and reproduction steps
- Expected vs. actual behavior
- Affected module(s), target(s), and database driver(s) (SQLite / PostgreSQL)

## 2. Inspect Context & Create Branch

Read `CLAUDE.md` and the affected module's `src/` files and existing `commonTest` tests before editing.

Create a branch from `kmp`:

```bash
git fetch origin kmp
git checkout -b fix/NUMBER-short-slug origin/kmp
```

## 3. Write a Failing Reproducer Test

- Add the minimal test in `commonTest` (or the relevant platform test set if target-specific) using `kotlin.test` (and `kotlinx.coroutines.test.runTest` for suspending code).
- Run the targeted test first and confirm it fails for the reported reason (e.g., `./gradlew :exposed-core:jvmTest --tests "*MyTest"`).
- Note on prerequisites (Linux): JDK 21, Node.js `>= 22.16` / `>= 24.0` (for `node:sqlite`), and `libsqlite3-dev` (required for linking native test binaries across the 6 SQLite-backed test modules: `exposed-driver-sqlite`, `exposed-dao`, `exposed-crypt`, `exposed-json`, `exposed-kotlin-datetime`, `exposed-migration-core`).

## 4. Implement the Fix

Keep the change minimal, idiomatic, and compliant with repository conventions:
- **Zero JVM imports in non-JVM source sets** (every `*Main` and `*Test` except `jvmMain`/`jvmTest`): never import `java.*`, `javax.*`, `org.slf4j.*`, `kotlin.reflect.full.*`, `org.springframework.*`, `io.r2dbc.*`, or `org.bouncycastle.*`.
- Use `kotlin.uuid.Uuid`, `kotlinx.datetime.*`, `kotlin.time.Instant`/`Duration`, and `org.jetbrains.exposed.v1.core.decimal.BigDecimal`.
- Avoid `KClass.qualifiedName` in `commonMain` (unsupported on Kotlin/JS); use `KClass.simpleName`.
- Use `import kotlin.jvm.JvmName` explicitly when needed in `commonMain`.
- Use `@InternalApi` `secureRandomBytes()` from `exposed-core` for cryptographic nonces, IVs, and salts — never `kotlin.random.Random`.
- On non-JVM targets, use `withTransactionContext(dispatcher) { ... }` when hopping dispatchers inside `suspendTransaction`.
- Preserve reflection-free patterns (`IColumnType.clone()`, `EntityClass(table, ::MyEntity)`, `enumValues<T>()`).
- Update `README.md`, `CLAUDE.md`, or `CHANGELOG.md` only if public behavior, defaults, or docs are affected.

## 5. Verify (Matching `.github/workflows/ci.yml`)

### Zero-JVM-import check

```bash
set -euo pipefail
mapfile -t DIRS < <(find . -maxdepth 3 \( -path './*/src/*Main' -o -path './*/src/*Test' \) \
  -not -path './buildSrc/*' -not -path './.*/*' -not -name 'jvmMain' -not -name 'jvmTest' -type d | sort)
set +e
grep -rnE --include='*.kt' \
  '^[[:space:]]*import[[:space:]]+(java|javax|org\.slf4j|kotlin\.reflect\.full|org\.springframework|io\.r2dbc|org\.bouncycastle)\.' \
  "${DIRS[@]}"
rc=$?
set -e
[[ "$rc" -eq 1 ]] || { echo "Import check failed (rc=$rc)"; exit 1; }
```

### Runtime tests, cross-compilation & publication

Run tests for the affected module(s) — and before opening the PR, run the relevant CI tasks (5 runtime targets for `exposed-core`, `exposed-driver`, `exposed-driver-postgres`; 3 runtime targets for the 6 SQLite-backed modules, because Wasm SQLite requires a host `SqliteHostBridge`):

```bash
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

When touching multiplatform/native/wasm code or build files, also verify cross-compilation, metadata/POM/catalog generation, and local publishing (matching `.github/workflows/ci.yml`):

```bash
./gradlew \
  :exposed-core:compileKotlinLinuxArm64 :exposed-core:compileKotlinMingwX64 :exposed-core:compileKotlinMacosArm64 :exposed-core:compileKotlinIosArm64 :exposed-core:compileKotlinIosSimulatorArm64 \
  :exposed-driver-sqlite:compileKotlinLinuxArm64 :exposed-driver-sqlite:compileKotlinMingwX64 :exposed-driver-sqlite:compileKotlinWasmJs :exposed-driver-sqlite:compileKotlinWasmWasi \
  :exposed-version-catalog:generateCatalogAsToml \
  publishToMavenLocal \
  --console=plain
```

(Expand cross-compilation tasks to the full list in `.github/workflows/ci.yml` for any other modified module. Note that Linux CI does not execute macOS/Windows native tests or compile `exposed-driver-sqlite` Apple cinterop targets.)

## 6. Commit & Open PR

Both commit subjects and PR titles are enforced by CI (`.github/workflows/commit-message-validation.yml` and `.github/workflows/pull-request-title-validation.yml`) using Conventional Commits:

- Format: `<type>(<optional scope>)[!]: <subject>` (e.g., `fix(driver-sqlite): reject query strings when allowUri is false`)
- Allowed types: `build`, `chore`, `ci`, `deprecate`, `docs`, `feat`, `fix`, `perf`, `refactor`, `revert`, `style`, `test`
- Scope cannot be empty or contain whitespace; subject cannot be blank.

```bash
git add <files>
git commit -m "fix(<scope>): <concise subject>"
git push -u origin HEAD
gh pr create --repo Xalitoria/Exposed --base kmp --title "fix(<scope>): <concise subject>" --body "Fixes #NUMBER"
```

Fill out `.github/PULL_REQUEST_TEMPLATE.md` sections cleanly and confirm all CI checks pass.
