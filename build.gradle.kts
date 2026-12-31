import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

val allKmpModules = listOf(
    ":pik-schema",
    ":pik-ai",
    ":pik-agent-core",
    ":pik-cli-backend",
    ":pik-mcp",
    ":pik-tui",
    ":pik-coding-agent",
)

tasks.register("testJvm") {
    group = "verification"
    description = "Fast JVM unit & integration tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:jvmTest" })
}

tasks.register("testAndroid") {
    group = "verification"
    description = "Android host unit tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:testAndroidHostTest" })
}

tasks.register("testJs") {
    group = "verification"
    description = "Node.js JS tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:jsNodeTest" })
}

tasks.register("testNative") {
    group = "verification"
    description = "Windows MinGW native tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:mingwX64Test" })
}

tasks.register("testMingwX64") {
    group = "verification"
    description = "Windows x64 (MinGW) native tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:mingwX64Test" })
}

tasks.register("testLinuxX64") {
    group = "verification"
    description = "Linux x64 native tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:linuxX64Test" })
}

tasks.register("testMacosArm64") {
    group = "verification"
    description = "macOS arm64 native tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:macosArm64Test" })
}

tasks.register("testMacosX64") {
    group = "verification"
    description = "macOS x64 native tests across all 7 KMP modules."
    dependsOn(allKmpModules.map { "$it:macosX64Test" })
}

tasks.register("testTui") {
    group = "verification"
    description = "Fast JVM tests for :pik-tui and :pik-coding-agent interactive TUI."
    dependsOn(":pik-tui:jvmTest", ":pik-coding-agent:jvmTest")
}

tasks.register("testMcp") {
    group = "verification"
    description = "Fast JVM tests for :pik-mcp and :pik-coding-agent MCP integration."
    dependsOn(":pik-mcp:jvmTest", ":pik-coding-agent:jvmTest")
}

tasks.register("testCli") {
    group = "verification"
    description = "Fast JVM tests for :pik-cli-backend and :pik-coding-agent CLI backend integration."
    dependsOn(":pik-cli-backend:jvmTest", ":pik-coding-agent:jvmTest")
}

tasks.register("installPik") {
    group = "distribution"
    description = "Builds and installs standalone 'pik' and 'piktest' CLI launchers into ~/.pik/bin."
    dependsOn(":pik-coding-agent:installPik")
}

tasks.register("packageDesktopJvm") {
    group = "distribution"
    description = "Packages portable JVM Pik CLI archives (.zip and .tar.gz)."
    dependsOn(":pik-coding-agent:packagePikJvmZip", ":pik-coding-agent:packagePikJvmTar")
}

tasks.register("packageDesktopWindowsX64") {
    group = "distribution"
    description = "Builds and packages the Windows x64 native Pik executable (.zip)."
    dependsOn(":pik-coding-agent:packagePikMingwX64")
}

tasks.register("packageDesktopLinuxX64") {
    group = "distribution"
    description = "Builds and packages the Linux x64 native Pik executable (.tar.gz)."
    dependsOn(":pik-coding-agent:packagePikLinuxX64")
}

tasks.register("packageDesktopLinuxArm64") {
    group = "distribution"
    description = "Builds and packages the Linux arm64 native Pik executable (.tar.gz)."
    dependsOn(":pik-coding-agent:packagePikLinuxArm64")
}

tasks.register("packageDesktopMacosArm64") {
    group = "distribution"
    description = "Builds and packages the macOS arm64 native Pik executable (.tar.gz)."
    dependsOn(":pik-coding-agent:packagePikMacosArm64")
}

tasks.register("packageDesktopMacosX64") {
    group = "distribution"
    description = "Builds and packages the macOS x64 native Pik executable (.tar.gz)."
    dependsOn(":pik-coding-agent:packagePikMacosX64")
}

subprojects {
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(17)
    }
    tasks.withType<Test>().configureEach {
        environment("PIK_LANG", "en")
        systemProperty("user.language", "en")
        systemProperty("user.country", "US")
        filter {
            isFailOnNoMatchingTests = false
        }
    }
    tasks.withType<KotlinNativeTest>().configureEach {
        environment("PIK_LANG", "en")
    }
}
