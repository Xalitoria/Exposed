import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    id("exposed-kmp")
    alias(libs.plugins.maven.publish)
}

kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main") {
            cinterops.create("sqlite3") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/sqlite3.def"))
                includeDirs(project.file("src/nativeInterop/cinterop/include"))
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":exposed-core"))
            api(project(":exposed-driver"))
        }
        jvmMain.dependencies {
            implementation(libs.sqlite.jdbc)
        }
        commonTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
