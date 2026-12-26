import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    base
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

val allKmpModules = listOf(
    ":pi-schema",
    ":pi-ai",
    ":pi-agent-core",
    ":pi-cli-backend",
    ":pi-mcp",
    ":pi-tui",
    ":pi-coding-agent",
)

tasks.register("testJvm") {
    group = "verification"
    description = "Fast JVM unit & integration tests across all 6 KMP modules."
    dependsOn(allKmpModules.map { "$it:jvmTest" })
}

tasks.register("testAndroid") {
    group = "verification"
    description = "Android host unit tests across all 6 KMP modules."
    dependsOn(allKmpModules.map { "$it:testAndroidHostTest" })
}

tasks.register("testJs") {
    group = "verification"
    description = "Node.js JS tests across all 6 KMP modules."
    dependsOn(allKmpModules.map { "$it:jsNodeTest" })
}

tasks.register("testNative") {
    group = "verification"
    description = "Windows MinGW native tests across all 6 KMP modules."
    dependsOn(allKmpModules.map { "$it:mingwX64Test" })
}

tasks.register("testTui") {
    group = "verification"
    description = "Fast JVM tests for :pi-tui and :pi-coding-agent interactive TUI."
    dependsOn(":pi-tui:jvmTest", ":pi-coding-agent:jvmTest")
}

tasks.register("testMcp") {
    group = "verification"
    description = "Fast JVM tests for :pi-mcp and :pi-coding-agent MCP integration."
    dependsOn(":pi-mcp:jvmTest", ":pi-coding-agent:jvmTest")
}

tasks.register("testCli") {
    group = "verification"
    description = "Fast JVM tests for :pi-cli-backend and :pi-coding-agent CLI backend integration."
    dependsOn(":pi-cli-backend:jvmTest", ":pi-coding-agent:jvmTest")
}

tasks.register("installPi") {
    group = "distribution"
    description = "Builds and installs standalone 'pi' and 'pitest' CLI launchers into ~/.pi/bin."
    dependsOn(":pi-coding-agent:installPi")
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
        filter {
            isFailOnNoMatchingTests = false
        }
    }
}
