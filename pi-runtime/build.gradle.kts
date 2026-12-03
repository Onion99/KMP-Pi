import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

kotlin {
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvm.get()))
    }

    sourceSets {
        commonMain.dependencies {
            api(projects.piAgentCore)
            api(projects.piSession)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

tasks.named<Test>("jvmTest") {
    val testClasspath = classpath
    jvmArgumentProviders.add(CommandLineArgumentProvider {
        listOf("-Dpi.runtime.testClasspath=${testClasspath.asPath}")
    })
}
