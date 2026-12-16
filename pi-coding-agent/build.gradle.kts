plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    applyDefaultHierarchyTemplate()

    jvm {
        mainRun {
            mainClass.set("dev.pi.coding.cli.MainKt")
        }
    }
    androidLibrary {
        namespace = "dev.pi.coding"
        compileSdk = 35
        minSdk = 24
        withHostTest {}
    }

    iosArm64()
    iosSimulatorArm64()
    iosX64()
    macosArm64()
    linuxX64()
    mingwX64()

    js {
        nodejs()
    }

    sourceSets {
        commonMain.dependencies {
            api(projects.piAgentCore)
            api(projects.piAi)
            api(projects.piSchema)
            api(projects.piMcp)
            api(projects.piTui)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

tasks.withType<JavaExec>().configureEach {
    standardInput = System.`in`
}
