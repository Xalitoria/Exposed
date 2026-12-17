import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.jetbrains.exposed.gradle.configureMavenCentralMetadata

allprojects {
    group = rootProject.group
    version = rootProject.version

    // Keep mavenCentral() on each project because Kotlin Multiplatform registers project-level
    // Node.js/Yarn distribution repositories under Gradle's default PREFER_PROJECT mode.
    repositories {
        mavenCentral()
    }
}

subprojects {
    pluginManager.withPlugin("com.vanniktech.maven.publish") {
        extensions.configure<MavenPublishBaseExtension>("mavenPublishing") {
            publishToMavenCentral()
            pom {
                configureMavenCentralMetadata(this@subprojects)
            }
            signPublicationIfKeyPresent(this@subprojects, this)
        }
    }
}

fun signPublicationIfKeyPresent(project: Project, publication: MavenPublishBaseExtension) {
    val keyId = project.providers.environmentVariable("SIGNING_KEY_ID").orNull?.takeIf { it.isNotBlank() }
    val signingKey = project.providers.environmentVariable("SIGNING_KEY").orNull?.takeIf { it.isNotBlank() }
    val signingKeyPassphrase = project.providers.environmentVariable("SIGNING_PASSWORD").orNull.orEmpty()
    if (signingKey != null) {
        project.pluginManager.apply("signing")
        project.extensions.configure<SigningExtension>("signing") {
            val processedKey = preprocessPrivateGpgKey(signingKey)
            if (keyId != null) {
                useInMemoryPgpKeys(keyId, processedKey, signingKeyPassphrase)
            } else {
                useInMemoryPgpKeys(processedKey, signingKeyPassphrase)
            }
            publication.signAllPublications()
        }
    } else {
        val versionString = project.version.toString()
        if (!versionString.endsWith("-SNAPSHOT")) {
            val projectPath = project.path
            val remoteLifecycleTasks = setOf(
                "$projectPath:publish",
                "$projectPath:publishToMavenCentral",
                "$projectPath:publishAndReleaseToMavenCentral",
            )
            project.gradle.taskGraph.whenReady {
                val hasRemotePublish = allTasks.any { task ->
                    (task is PublishToMavenRepository && task.path.startsWith("$projectPath:")) ||
                        task.path in remoteLifecycleTasks
                }
                if (hasRemotePublish) {
                    throw GradleException(
                        "SIGNING_KEY must be set when publishing non-SNAPSHOT release $versionString for $projectPath."
                    )
                }
            }
        }
    }
}

private fun preprocessPrivateGpgKey(key: String): String {
    val normalized = key.trim().replace("\\r\\n", "\n").replace("\\n", "\n")
    if ('\n' in normalized) {
        return normalized
    }
    val prefix = "-----BEGIN PGP PRIVATE KEY BLOCK-----"
    val suffix = "-----END PGP PRIVATE KEY BLOCK-----"
    if (normalized.startsWith(prefix) && normalized.endsWith(suffix)) {
        val inner = normalized
            .removePrefix(prefix)
            .removeSuffix(suffix)
            .trim()
        require(!inner.contains(':')) {
            "Single-line SIGNING_KEY contains ASCII-armor headers (':'). " +
                "Provide a standard multi-line (or \\n-escaped) ASCII-armored PGP private key."
        }
        val body = inner.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString("\n")
        return "$prefix\n\n$body\n$suffix"
    }
    return normalized
}
