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
        jvmMain.dependencies {
            implementation(libs.ktor.network)
        }
        nativeMain.dependencies {
            implementation(libs.ktor.network)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
