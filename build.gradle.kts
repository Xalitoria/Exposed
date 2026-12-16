import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.jetbrains.exposed.gradle.configureMavenCentralMetadata

plugins {
    alias(libs.plugins.maven.publish) apply false
}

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
    val keyId = project.providers.environmentVariable("SIGNING_KEY_ID").orNull
    val signingKey = project.providers.environmentVariable("SIGNING_KEY").orNull
    val signingKeyPassphrase = project.providers.environmentVariable("SIGNING_PASSWORD").orNull
    if (!signingKey.isNullOrBlank()) {
        project.pluginManager.apply("signing")
        project.extensions.configure<SigningExtension>("signing") {
            useInMemoryPgpKeys(keyId, preprocessPrivateGpgKey(signingKey), signingKeyPassphrase)
            publication.signAllPublications()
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
        val body = inner.split(' ').filter { it.isNotEmpty() }.joinToString("\n")
        return "$prefix\n\n$body\n$suffix"
    }
    return normalized
}
