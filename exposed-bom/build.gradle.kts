plugins {
    `java-platform`
    alias(libs.plugins.maven.publish)
}

description = "Bill of Materials for version alignment across all published Exposed KMP modules."

val excludedFromBom = setOf(
    "exposed-bom",
    "exposed-version-catalog",
)

dependencies {
    constraints {
        rootProject.subprojects
            .map { it.name }
            .filter { it !in excludedFromBom }
            .sorted()
            .forEach { moduleName ->
                api(project(":$moduleName"))
            }
    }
}
