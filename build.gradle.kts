import org.jetbrains.kotlin.gradle.dsl.JvmTarget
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
}
