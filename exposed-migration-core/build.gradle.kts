plugins {
    id("exposed-kmp")
    alias(libs.plugins.maven.publish)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":exposed-core"))
            api(project(":exposed-driver"))
            api(libs.kotlinx.io.core)
        }
        commonTest.dependencies {
            implementation(project(":exposed-driver-sqlite"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
