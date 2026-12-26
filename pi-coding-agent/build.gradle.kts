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
            api(projects.piCliBackend)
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

val piCliDistDir = layout.buildDirectory.dir("pi-cli")

val installPiCli = tasks.register<Sync>("installPiCli") {
    group = "distribution"
    description = "Assembles a standalone runnable Pi CLI distribution under build/pi-cli."
    dependsOn("jvmJar")

    val jarFiles = files(
        tasks.named("jvmJar"),
        configurations.named("jvmRuntimeClasspath"),
    )
    from(jarFiles) {
        into("lib")
    }
    into(piCliDistDir)

    val distDirProvider = piCliDistDir
    doLast {
        val binDir = distDirProvider.get().dir("bin").asFile
        binDir.mkdirs()

        val cmdFile = binDir.resolve("pi.cmd")
        cmdFile.writeText(
            """
            @echo off
            setlocal
            set "PI_HOME=%~dp0.."
            set "JAVA_EXE=java"
            if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
            chcp 65001 >nul 2>nul
            "%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%PI_HOME%\lib\*" dev.pi.coding.cli.MainKt %*
            exit /b %ERRORLEVEL%
            """.trimIndent() + "\r\n",
            Charsets.UTF_8,
        )

        val shFile = binDir.resolve("pi")
        shFile.writeText(
            """
            #!/usr/bin/env sh
            set -e
            SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
            PI_HOME="$(CDPATH= cd -- "${'$'}SCRIPT_DIR/.." && pwd)"
            if [ -n "${'$'}JAVA_HOME" ] && [ -x "${'$'}JAVA_HOME/bin/java" ]; then
              JAVA_EXE="${'$'}JAVA_HOME/bin/java"
            else
              JAVA_EXE="java"
            fi
            exec "${'$'}JAVA_EXE" -Dfile.encoding=UTF-8 -cp "${'$'}PI_HOME/lib/*" dev.pi.coding.cli.MainKt "$@"
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        shFile.setExecutable(true)
    }
}

tasks.register("installPi") {
    group = "distribution"
    description = "Installs standalone 'pi' and 'pitest' commands into ~/.pi/bin (add ~/.pi/bin to PATH)."
    dependsOn(installPiCli)

    val srcLibDir = piCliDistDir.map { it.dir("lib") }
    val userHomeProp = providers.systemProperty("user.home")
    val repoRootPath = rootProject.projectDir.absolutePath

    doLast {
        val home = File(userHomeProp.get())
        val piCliRoot = File(home, ".pi/cli")
        val releasesRoot = File(piCliRoot, "releases")
        val piBin = File(home, ".pi/bin")
        releasesRoot.mkdirs()
        piBin.mkdirs()

        val srcFiles = srcLibDir.get().asFile.listFiles()
            ?.filter { it.isFile }
            ?.sortedBy { it.name }
            .orEmpty()

        // Compute deterministic content hash across all JARs so installs write into an immutable
        // versioned release dir (avoids Windows file-lock failures when an older `pi` JVM is open).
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

        // Write global ~/.pi/bin/pi.cmd and ~/.pi/bin/pi pointing atomically at this release's lib
        File(piBin, "pi.cmd").writeText(
            """
            @echo off
            setlocal
            set "PI_LIB=%~dp0..\cli\releases\$releaseId\lib"
            set "JAVA_EXE=java"
            if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
            chcp 65001 >nul 2>nul
            "%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "%PI_LIB%\*" dev.pi.coding.cli.MainKt %*
            exit /b %ERRORLEVEL%
            """.trimIndent() + "\r\n",
            Charsets.UTF_8,
        )

        val piSh = File(piBin, "pi")
        piSh.writeText(
            """
            #!/usr/bin/env sh
            set -e
            SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
            PI_LIB="$(CDPATH= cd -- "${'$'}SCRIPT_DIR/../cli/releases/$releaseId/lib" && pwd)"
            if [ -n "${'$'}JAVA_HOME" ] && [ -x "${'$'}JAVA_HOME/bin/java" ]; then
              JAVA_EXE="${'$'}JAVA_HOME/bin/java"
            else
              JAVA_EXE="java"
            fi
            exec "${'$'}JAVA_EXE" -Dfile.encoding=UTF-8 -cp "${'$'}PI_LIB/*" dev.pi.coding.cli.MainKt "$@"
            """.trimIndent() + "\n",
            Charsets.UTF_8,
        )
        piSh.setExecutable(true)

        // Write global ~/.pi/bin/pitest.cmd pointing to this workspace's pitest.cmd
        File(piBin, "pitest.cmd").writeText(
            """
            @echo off
            call "$repoRootPath\pitest.cmd" %*
            exit /b %ERRORLEVEL%
            """.trimIndent() + "\r\n",
            Charsets.UTF_8,
        )

        // Best-effort cleanup of old unlocked releases and legacy ~/.pi/cli/lib
        releasesRoot.listFiles()?.filter { it.isDirectory && it.name != releaseId }?.forEach { old ->
            runCatching { old.deleteRecursively() }
        }
        val legacyLib = File(piCliRoot, "lib")
        if (legacyLib.exists()) {
            runCatching { legacyLib.deleteRecursively() }
        }

        println("Installed 'pi' (release $releaseId) and 'pitest' to ${piBin.absolutePath}")
    }
}

tasks.register<JavaExec>("benchCliSync") {
    group = "verification"
    description = "Run vetted JVM benchmark for Axis 3 multi-branch SessionManager CLI binding sync"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pi.coding.CliSessionSyncBenchmark")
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
    mainClass.set("dev.pi.coding.CliDiscoveryE2eBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("run"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
    )
}
