package org.jetbrains.exposed.gradle

import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.publish.maven.MavenPom

infix fun <T : Any> Property<T>.by(value: T) {
    set(value)
}

fun MavenPom.configureMavenCentralMetadata(project: Project) {
    name by project.name
    description by (
        project.description?.takeIf { it.isNotBlank() }
            ?: "Exposed KMP (${project.name}), a pure Kotlin Multiplatform SQL & ORM framework"
        )
    url by "https://github.com/Xalitoria/Exposed"

    licenses {
        license {
            name by "The Apache Software License, Version 2.0"
            url by "https://www.apache.org/licenses/LICENSE-2.0.txt"
            distribution by "repo"
        }
    }

    developers {
        developer {
            id by "Xalitoria"
            name by "Xalitoria Team"
            organization by "Xalitoria"
            organizationUrl by "https://github.com/Xalitoria"
        }
        developer {
            id by "JetBrains"
            name by "JetBrains Team"
            organization by "JetBrains"
            organizationUrl by "https://www.jetbrains.com"
        }
    }

    scm {
        url by "https://github.com/Xalitoria/Exposed"
        connection by "scm:git:https://github.com/Xalitoria/Exposed.git"
        developerConnection by "scm:git:ssh://git@github.com/Xalitoria/Exposed.git"
    }
}
