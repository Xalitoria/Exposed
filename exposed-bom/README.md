# exposed-bom

Bill of Materials (`java-platform`) for version alignment across all published Exposed KMP modules under `com.xalitoria.exposed`.

> Note: Maven coordinates use `com.xalitoria.exposed`, while Kotlin source packages intentionally remain `org.jetbrains.exposed.v1.*` for drop-in compatibility with upstream Exposed imports.

## Gradle (Kotlin Multiplatform)

```kotlin
repositories {
    mavenCentral()
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.platform("com.xalitoria.exposed:exposed-bom:2.0.0-kmp-SNAPSHOT"))
            implementation("com.xalitoria.exposed:exposed-core")
            implementation("com.xalitoria.exposed:exposed-driver")
            implementation("com.xalitoria.exposed:exposed-driver-sqlite")
            implementation("com.xalitoria.exposed:exposed-dao")
        }
    }
}
```

## Included Modules

- `exposed-core`
- `exposed-driver`
- `exposed-driver-sqlite`
- `exposed-driver-postgres`
- `exposed-dao`
- `exposed-kotlin-datetime`
- `exposed-json`
- `exposed-crypt`
- `exposed-migration-core`
