import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.fromTarget(libs.versions.jvm.get()))
    }

    sourceSets {
        commonMain.dependencies {
            api(projects.piAi)
            api(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies {
            implementation(projects.piAgentCore)
            implementation(libs.ktor.client.cio)
        }
    }
}
