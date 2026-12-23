# exposed-version-catalog

A [Gradle version catalog](https://docs.gradle.org/current/userguide/version_catalogs.html#sec:importing-published-catalog) for all published Exposed KMP modules under `com.xalitoria.exposed`.

> **Snapshot status:** `2.0.0-kmp-SNAPSHOT` is not hosted on Maven Central. Add the Sonatype Central Portal snapshots repository and/or run `./gradlew publishToMavenLocal` and enable `mavenLocal()`.

## Usage

Import the catalog in `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://central.sonatype.com/repository/maven-snapshots/")
        // Or resolve a local build after running `./gradlew publishToMavenLocal`:
        // mavenLocal()
    }
    versionCatalogs {
        create("exposedLibs") {
            from("com.xalitoria.exposed:exposed-version-catalog:2.0.0-kmp-SNAPSHOT")
        }
    }
}
```

Reference modules in a Kotlin Multiplatform `build.gradle.kts`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(exposedLibs.core)
            implementation(exposedLibs.driver.sqlite) // exposes exposed-driver transitively
            implementation(exposedLibs.kotlin.datetime)
        }
    }
}
```

> **Note on `exposedLibs.driver` subgroup:** Because `driver` is also the prefix for `driver-postgres` and `driver-sqlite`, Gradle generates `exposedLibs.driver` as a subgroup accessor implementing `ProviderConvertible`. You can pass `exposedLibs.driver` directly to `implementation(...)` (or call `exposedLibs.driver.asProvider()` where an explicit `Provider` is required). Concrete drivers (`exposedLibs.driver.sqlite`, `exposedLibs.driver.postgres`) already expose `exposed-driver` and `exposed-core` transitively via `api`.

## Available Accessors

| Module                    | Accessor                       |
|---------------------------|--------------------------------|
| `exposed-bom`             | `exposedLibs.bom`              |
| `exposed-core`            | `exposedLibs.core`             |
| `exposed-crypt`           | `exposedLibs.crypt`            |
| `exposed-dao`             | `exposedLibs.dao`              |
| `exposed-driver`          | `exposedLibs.driver`           |
| `exposed-driver-postgres` | `exposedLibs.driver.postgres`  |
| `exposed-driver-sqlite`   | `exposedLibs.driver.sqlite`    |
| `exposed-json`            | `exposedLibs.json`             |
| `exposed-kotlin-datetime` | `exposedLibs.kotlin.datetime`  |
| `exposed-migration-core`  | `exposedLibs.migration.core`   |

Override the shared `exposed` version in one place:

```kotlin
versionCatalogs {
    create("exposedLibs") {
        from("com.xalitoria.exposed:exposed-version-catalog:2.0.0-kmp-SNAPSHOT")
        version("exposed", "2.0.0-kmp-SNAPSHOT")
    }
}
```
