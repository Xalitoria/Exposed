# exposed-bom

Bill of Materials (`java-platform`) for version alignment across all published Exposed KMP modules under `com.xalitoria.exposed`.

> Note: Maven coordinates use `com.xalitoria.exposed`, while Kotlin source packages intentionally remain `org.jetbrains.exposed.v1.*` for drop-in compatibility with upstream Exposed imports.
>
> **Snapshot status:** `2.0.0-kmp-SNAPSHOT` is not hosted on Maven Central. Add the Sonatype Central Portal snapshots repository and/or run `./gradlew publishToMavenLocal` and enable `mavenLocal()`.

## Gradle (Kotlin Multiplatform)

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
            implementation("com.xalitoria.exposed:exposed-driver-sqlite") // exposes exposed-driver transitively
            implementation("com.xalitoria.exposed:exposed-dao")
        }
    }
}
```

## Included Modules

- `exposed-core`
- `exposed-crypt`
- `exposed-dao`
- `exposed-driver`
- `exposed-driver-postgres`
- `exposed-driver-sqlite`
- `exposed-json`
- `exposed-kotlin-datetime`
- `exposed-migration-core`
