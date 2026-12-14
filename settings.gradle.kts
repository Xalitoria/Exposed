rootProject.name = "exposed"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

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
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
