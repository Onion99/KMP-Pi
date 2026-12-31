plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    applyDefaultHierarchyTemplate()

    jvm()
    androidLibrary {
        namespace = "dev.pik.cli"
        compileSdk = 35
        minSdk = 24
        withHostTest {}
    }

    iosArm64()
    iosSimulatorArm64()
    iosX64()
    macosArm64()
    @Suppress("DEPRECATION")
    macosX64()
    linuxX64()
    linuxArm64()
    mingwX64()

    js {
        nodejs {
            testTask {
                useMocha {
                    timeout = "15000"
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(projects.pikAgentCore)
            api(projects.pikAi)
            api(projects.pikSchema)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

tasks.register<JavaExec>("benchCli") {
    group = "verification"
    description = "Run vetted JVM benchmarks for :pik-cli-backend"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pik.cli.CliBackendBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("run"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
    )
}

tasks.register<JavaExec>("benchCliDiscovery") {
    group = "verification"
    description = "Run vetted JVM benchmarks for dynamic CLI model discovery optimizations"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pik.cli.CliDiscoveryBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("run"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
    )
}
