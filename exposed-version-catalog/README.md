# exposed-version-catalog

A [Gradle version catalog](https://docs.gradle.org/current/userguide/version_catalogs.html#sec:importing-published-catalog) for all published Exposed KMP modules under `com.xalitoria.exposed`.

## Usage

Import the catalog in `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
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
            implementation(exposedLibs.driver)
            implementation(exposedLibs.driver.sqlite)
            implementation(exposedLibs.kotlin.datetime)
        }
    }
}
```

## Available Accessors

| Module | Accessor |
| --- | --- |
| `exposed-bom` | `exposedLibs.bom` |
| `exposed-core` | `exposedLibs.core` |
| `exposed-crypt` | `exposedLibs.crypt` |
| `exposed-dao` | `exposedLibs.dao` |
| `exposed-driver` | `exposedLibs.driver` |
| `exposed-driver-postgres` | `exposedLibs.driver.postgres` |
| `exposed-driver-sqlite` | `exposedLibs.driver.sqlite` |
| `exposed-json` | `exposedLibs.json` |
| `exposed-kotlin-datetime` | `exposedLibs.kotlin.datetime` |
| `exposed-migration-core` | `exposedLibs.migration.core` |

Override the shared `exposed` version in one place:

```kotlin
versionCatalogs {
    create("exposedLibs") {
        from("com.xalitoria.exposed:exposed-version-catalog:2.0.0-kmp-SNAPSHOT")
        version("exposed", "2.0.0-kmp-SNAPSHOT")
    }
}
```
