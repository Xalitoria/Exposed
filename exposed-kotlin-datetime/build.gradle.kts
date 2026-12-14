plugins {
    id("exposed-kmp")
    alias(libs.plugins.serialization)
    alias(libs.plugins.maven.publish)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":exposed-core"))
            api(libs.kotlinx.datetime)
        }
        commonTest.dependencies {
            implementation(project(":exposed-driver"))
            implementation(project(":exposed-driver-sqlite"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
