package org.jetbrains.exposed.gradle

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

class ExposedKmpPlugin : Plugin<Project> {
    @OptIn(ExperimentalWasmDsl::class)
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("org.jetbrains.kotlin.multiplatform")

        extensions.configure<KotlinMultiplatformExtension> {
            applyDefaultHierarchyTemplate()

            jvm {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_17)
                    freeCompilerArgs.add("-Xjdk-release=17")
                }
            }

            linuxX64()
            linuxArm64()
            macosArm64()
            iosArm64()
            iosSimulatorArm64()
            mingwX64()

            js {
                nodejs {
                    testTask {
                        useMocha {
                            timeout = "60s"
                        }
                    }
                }
                browser {
                    testTask {
                        enabled = false
                    }
                }
            }

            wasmJs {
                nodejs()
                browser {
                    testTask {
                        enabled = false
                    }
                }
            }

            wasmWasi {
                nodejs()
            }

            compilerOptions {
                freeCompilerArgs.addAll(
                    "-Xexpect-actual-classes",
                    "-opt-in=kotlin.time.ExperimentalTime",
                    "-opt-in=kotlin.uuid.ExperimentalUuidApi",
                    "-opt-in=kotlin.concurrent.atomics.ExperimentalAtomicApi",
                )
            }

            sourceSets.commonTest.dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}
