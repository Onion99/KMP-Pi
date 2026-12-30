import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    applyDefaultHierarchyTemplate()

    jvm {
        mainRun {
            mainClass.set("dev.pik.coding.cli.MainKt")
        }
    }
    androidLibrary {
        namespace = "dev.pik.coding"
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
            api(projects.pikAgentCore)
            api(projects.pikAi)
            api(projects.pikCliBackend)
            api(projects.pikSchema)
            api(projects.pikMcp)
            api(projects.pikTui)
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

val pikCliDistDir = layout.buildDirectory.dir("pik-cli")

val installPikCli = tasks.register<Sync>("installPikCli") {
    group = "distribution"
    description = "Assembles a standalone runnable Pik CLI distribution under build/pik-cli."
    dependsOn("jvmJar")

    val jarFiles = files(
        tasks.named("jvmJar"),
        configurations.named("jvmRuntimeClasspath"),
    )
    from(jarFiles) {
        into("lib")
    }
    into(pikCliDistDir)

    val distDirProvider = pikCliDistDir
    doLast {
        val binDir = distDirProvider.get().dir("bin").asFile
        binDir.mkdirs()

        val cmdFile = binDir.resolve("pik.cmd")
        cmdFile.writeText(
            """
            @echo off
            setlocal
            set "PIK_HOME=%~dp0.."
            set "JAVA_EXE=java"
            if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
            chcp 65001 >nul 2>nul
            "%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%PIK_HOME%\lib\*" dev.pik.coding.cli.MainKt %*
            exit /b %ERRORLEVEL%
            """.trimIndent() + "\r\n",
            Charsets.UTF_8,
        )

        val shFile = binDir.resolve("pik")
        shFile.writeText(
            """
            #!/usr/bin/env sh
            set -e
            SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
            PIK_HOME="$(CDPATH= cd -- "${'$'}SCRIPT_DIR/.." && pwd)"
            if [ -n "${'$'}JAVA_HOME" ] && [ -x "${'$'}JAVA_HOME/bin/java" ]; then
              JAVA_EXE="${'$'}JAVA_HOME/bin/java"
            else
              JAVA_EXE="java"
            fi
            exec "${'$'}JAVA_EXE" -Dfile.encoding=UTF-8 -cp "${'$'}PIK_HOME/lib/*" dev.pik.coding.cli.MainKt "$@"
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        shFile.setExecutable(true)
    }
}

tasks.register("installPik") {
    group = "distribution"
    description = "Installs standalone 'pik' and 'piktest' commands into ~/.pik/bin (add ~/.pik/bin to PATH)."
    dependsOn(installPikCli)

    val srcLibDir = pikCliDistDir.map { it.dir("lib") }
    val userHomeProp = providers.systemProperty("user.home")
    val repoRootPath = rootProject.projectDir.absolutePath

    doLast {
        val home = File(userHomeProp.get())
        val pikCliRoot = File(home, ".pik/cli")
        val releasesRoot = File(pikCliRoot, "releases")
        val pikBin = File(home, ".pik/bin")
        releasesRoot.mkdirs()
        pikBin.mkdirs()

        val srcFiles = srcLibDir.get().asFile.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.name }
            .orEmpty()

        // Compute deterministic content hash across all JARs so installs write into an immutable
        // versioned release dir (avoids Windows file-lock failures when an older `pik` JVM is open).
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        for (src in srcFiles) {
            digest.update(src.name.toByteArray(Charsets.UTF_8))
            digest.update(0)
            src.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.update(0)
        }
        val releaseId = digest.digest().take(6).joinToString("") { "%02x".format(it) }
        val releaseDir = File(releasesRoot, releaseId)
        val releaseLib = File(releaseDir, "lib")
        releaseLib.mkdirs()

        val expectedNames = srcFiles.map { it.name }.toSet()
        releaseLib.listFiles()?.filter { it.isFile && it.name !in expectedNames }?.forEach {
            runCatching { it.delete() }
        }
        for (src in srcFiles) {
            val dst = File(releaseLib, src.name)
            if (!dst.exists() || dst.length() != src.length()) {
                src.copyTo(dst, overwrite = true)
            }
        }

        // Write global ~/.pik/bin/pik.cmd and ~/.pik/bin/pik pointing atomically at this release's lib
        File(pikBin, "pik.cmd").writeText(
            """
            @echo off
            setlocal
            set "PIK_LIB=%~dp0..\cli\releases\$releaseId\lib"
            set "JAVA_EXE=java"
            if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
            chcp 65001 >nul 2>nul
            "%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%PIK_LIB%\*" dev.pik.coding.cli.MainKt %*
            exit /b %ERRORLEVEL%
            """.trimIndent() + "\r\n",
            Charsets.UTF_8,
        )

        val pikSh = File(pikBin, "pik")
        pikSh.writeText(
            """
            #!/usr/bin/env sh
            set -e
            SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
            PIK_LIB="$(CDPATH= cd -- "${'$'}SCRIPT_DIR/../cli/releases/$releaseId/lib" && pwd)"
            if [ -n "${'$'}JAVA_HOME" ] && [ -x "${'$'}JAVA_HOME/bin/java" ]; then
              JAVA_EXE="${'$'}JAVA_HOME/bin/java"
            else
              JAVA_EXE="java"
            fi
            exec "${'$'}JAVA_EXE" -Dfile.encoding=UTF-8 -cp "${'$'}PIK_LIB/*" dev.pik.coding.cli.MainKt "$@"
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        pikSh.setExecutable(true)

        // Write global ~/.pik/bin/piktest.cmd pointing to this workspace's piktest.cmd
        File(pikBin, "piktest.cmd").writeText(
            """
            @echo off
            call "$repoRootPath\piktest.cmd" %*
            exit /b %ERRORLEVEL%
            """.trimIndent() + "\r\n",
            Charsets.UTF_8,
        )

        // Best-effort cleanup of old unlocked releases and legacy ~/.pik/cli/lib
        releasesRoot.listFiles()?.filter { it.isDirectory && it.name != releaseId }?.forEach { old ->
            runCatching { old.deleteRecursively() }
        }
        val legacyLib = File(pikCliRoot, "lib")
        if (legacyLib.exists()) {
            runCatching { legacyLib.deleteRecursively() }
        }

        println("Installed 'pik' (release $releaseId) and 'piktest' to ${pikBin.absolutePath}")
    }
}

tasks.register<JavaExec>("benchCliSync") {
    group = "verification"
    description = "Run vetted JVM benchmark for Axis 3 multi-branch SessionManager CLI binding sync"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pik.coding.CliSessionSyncBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("run"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
    )
}

tasks.register<JavaExec>("benchCliDiscoveryE2e") {
    group = "verification"
    description = "Run vetted JVM E2E benchmark for RPC CLI discovery startup & ModelSelectorModal updates"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pik.coding.CliDiscoveryE2eBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("run"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
    )
}
