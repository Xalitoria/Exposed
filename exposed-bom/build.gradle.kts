plugins {
    `java-platform`
    alias(libs.plugins.maven.publish)
}

javaPlatform.allowDependencies()

dependencies {
    constraints {
        rootProject.subprojects.forEach { sub ->
            if (sub.name != name && sub.name != "exposed-version-catalog") {
                api(project(":${sub.name}"))
            }
        }
    }
}
