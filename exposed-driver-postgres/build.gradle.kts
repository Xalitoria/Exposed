plugins {
    id("exposed-kmp")
    alias(libs.plugins.maven.publish)
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":exposed-core"))
            api(project(":exposed-driver"))
            implementation(libs.kotlinx.io.core)
        }
        nativeMain.dependencies {
            implementation(libs.ktor.network)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
