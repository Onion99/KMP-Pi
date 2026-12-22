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
        val piCliLib = File(home, ".pi/cli/lib")
        val piBin = File(home, ".pi/bin")
        piCliLib.mkdirs()
        piBin.mkdirs()

        // Sync JARs cleanly into ~/.pi/cli/lib
        val srcFiles = srcLibDir.get().asFile.listFiles()?.filter { it.isFile }.orEmpty()
        val expectedNames = srcFiles.map { it.name }.toSet()
        piCliLib.listFiles()?.filter { it.isFile && it.name !in expectedNames }?.forEach { it.delete() }
        for (src in srcFiles) {
            val dst = File(piCliLib, src.name)
            if (!dst.exists() || dst.length() != src.length() || dst.lastModified() < src.lastModified()) {
                src.copyTo(dst, overwrite = true)
            }
        }

        // Write global ~/.pi/bin/pi.cmd and ~/.pi/bin/pi
        File(piBin, "pi.cmd").writeText(
            """
            @echo off
            setlocal
            set "PI_LIB=%~dp0..\cli\lib"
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
            PI_LIB="$(CDPATH= cd -- "${'$'}SCRIPT_DIR/../cli/lib" && pwd)"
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

        println("Installed 'pi' and 'pitest' to ${piBin.absolutePath}")
    }
}
