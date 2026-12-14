plugins {
    `kotlin-dsl`
}

repositories {
    mavenCentral()
    gradlePluginPortal()
}

dependencies {
    gradleApi()
    implementation(libs.kotlin.gradle.plugin)
    implementation(libs.maven.publish)
}

gradlePlugin {
    plugins {
        create("exposedKmp") {
            id = "exposed-kmp"
            implementationClass = "org.jetbrains.exposed.gradle.ExposedKmpPlugin"
        }
    }
}
