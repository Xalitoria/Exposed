rootProject.name = "exposed"

include("exposed-core")
include("exposed-driver")
include("exposed-driver-sqlite")
include("exposed-driver-postgres")
include("exposed-dao")
include("exposed-kotlin-datetime")
include("exposed-json")
include("exposed-crypt")
include("exposed-migration-core")
include("exposed-bom")
include("exposed-version-catalog")

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

// Repositories are declared per project in build.gradle.kts because Kotlin Multiplatform
// registers project-level Node.js/Yarn distribution repositories under Gradle's default PREFER_PROJECT mode.
