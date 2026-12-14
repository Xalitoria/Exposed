plugins {
    `version-catalog`
    alias(libs.plugins.maven.publish)
}

val excludedFromCatalog = setOf(
    "exposed-version-catalog",
)

catalog {
    versionCatalog {
        version("exposed", project.version.toString())
        rootProject.subprojects
            .map { it.name }
            .filter { it !in excludedFromCatalog }
            .sorted()
            .forEach { moduleName ->
                val alias = moduleName.removePrefix("exposed-")
                library(alias, project.group.toString(), moduleName).versionRef("exposed")
            }
    }
}
