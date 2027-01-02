import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.bundling.Compression
import org.gradle.api.tasks.bundling.Tar
import org.gradle.api.tasks.bundling.Zip
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
}

abstract class GeneratePikVersionTask : DefaultTask() {
    @get:Input
    abstract val pikVersion: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val ver = pikVersion.get().trim()
        require(ver.matches(Regex("[0-9A-Za-z._+-]+"))) {
            "Invalid pikVersion '$ver': only [0-9A-Za-z._+-] characters are permitted."
        }
        val targetFile = outputDir.file("dev/pik/coding/cli/PikVersion.kt").get().asFile
        targetFile.parentFile.mkdirs()
        targetFile.writeText(
            "package dev.pik.coding.cli\n\npublic const val PIK_VERSION: String = \"$ver\"\n",
            Charsets.UTF_8,
        )
    }
}

val pikVersionProvider = providers.gradleProperty("pikVersion")
    .orElse(providers.gradleProperty("pik.version"))
    .orElse("1.0.0")
    .map { raw ->
        val trimmed = raw.trim()
        if (trimmed.length >= 2 && trimmed[0] == 'v' && trimmed[1].isDigit()) {
            trimmed.substring(1)
        } else {
            trimmed
        }
    }

val generatePikVersion = tasks.register<GeneratePikVersionTask>("generatePikVersion") {
    pikVersion.set(pikVersionProvider)
    outputDir.set(layout.buildDirectory.dir("generated/pik-version"))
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

    val macosArm64Target = macosArm64()
    @Suppress("DEPRECATION")
    val macosX64Target = macosX64()
    val linuxX64Target = linuxX64()
    val linuxArm64Target = linuxArm64()
    val mingwX64Target = mingwX64()

    listOf(
        macosArm64Target,
        macosX64Target,
        linuxX64Target,
        linuxArm64Target,
        mingwX64Target,
    ).forEach { target ->
        target.binaries {
            executable {
                baseName = "pik"
                entryPoint = "dev.pik.coding.cli.main"
            }
        }
    }

    js {
        nodejs()
    }

    sourceSets {
        commonMain {
            kotlin.srcDir(generatePikVersion.flatMap { it.outputDir })
        }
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
            exec "${'$'}JAVA_EXE" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "${'$'}PIK_HOME/lib/*" dev.pik.coding.cli.MainKt "$@"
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
    val osNameProp = providers.systemProperty("os.name")
    val shellEnvProp = providers.environmentVariable("SHELL")
    val noModifyPathProp = providers.environmentVariable("PIK_NO_MODIFY_PATH")
    val repoRootPath = rootProject.projectDir.absolutePath

    doLast {
        val home = File(userHomeProp.get())
        val osName = osNameProp.get().lowercase()
        val isWindows = "win" in osName
        val isMac = "mac" in osName || "darwin" in osName
        val pikCliRoot = File(home, ".pik/cli")
        val releasesRoot = File(pikCliRoot, "releases")
        val pikBin = File(home, ".pik/bin")
        releasesRoot.mkdirs()
        pikBin.mkdirs()

        // Remove stale native pik.exe if present so PATHEXT (.EXE before .CMD) never shadows pik.cmd
        val staleNativeExe = File(pikBin, "pik.exe")
        if (staleNativeExe.exists()) {
            runCatching { staleNativeExe.delete() }
        }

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
            exec "${'$'}JAVA_EXE" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "${'$'}PIK_LIB/*" dev.pik.coding.cli.MainKt "$@"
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

        // Automatically configure PATH in shell profile files on macOS/Linux (idempotent).
        if (!isWindows && noModifyPathProp.orNull != "1") {
            val markerStart = "# >>> pik path >>>"
            val markerEnd = "# <<< pik path <<<"
            val binPath = pikBin.absolutePath
            val updated = mutableListOf<String>()

            fun appendPosixBlock(rcFile: File) {
                if (rcFile.exists() && rcFile.readText(Charsets.UTF_8).contains(markerStart)) return
                rcFile.parentFile?.mkdirs()
                rcFile.appendText(
                    "\n$markerStart\ncase \":\$PATH:\" in\n  *:\"$binPath\":*) ;;\n  *) export PATH=\"$binPath:\$PATH\" ;;\nesac\n$markerEnd\n",
                    Charsets.UTF_8,
                )
                updated += rcFile.absolutePath
            }

            fun appendFishBlock(rcFile: File) {
                if (rcFile.exists() && rcFile.readText(Charsets.UTF_8).contains(markerStart)) return
                rcFile.parentFile?.mkdirs()
                rcFile.appendText(
                    "\n$markerStart\nif not contains -- \"$binPath\" \$PATH\n    set -gx PATH \"$binPath\" \$PATH\nend\n$markerEnd\n",
                    Charsets.UTF_8,
                )
                updated += rcFile.absolutePath
            }

            when (shellEnvProp.orNull?.substringAfterLast('/')?.lowercase()) {
                "zsh" -> appendPosixBlock(File(home, ".zshrc"))
                "bash" -> {
                    appendPosixBlock(File(home, ".bashrc"))
                    if (isMac || File(home, ".bash_profile").exists()) {
                        appendPosixBlock(File(home, ".bash_profile"))
                    } else {
                        appendPosixBlock(File(home, ".profile"))
                    }
                }
                "fish" -> appendFishBlock(File(home, ".config/fish/config.fish"))
                else -> {
                    appendPosixBlock(File(home, ".profile"))
                    File(home, ".zshrc").takeIf { it.exists() }?.let(::appendPosixBlock)
                    File(home, ".bashrc").takeIf { it.exists() }?.let(::appendPosixBlock)
                }
            }
            if (updated.isNotEmpty()) {
                println("Updated PATH in: ${updated.joinToString(", ")}")
            }
        }

        println("Installed 'pik' (release $releaseId) and 'piktest' to ${pikBin.absolutePath}")
    }
}

val distributionsDir = layout.buildDirectory.dir("distributions")
val resolvedPikVersion = pikVersionProvider.get()
val rootLicenseFile = rootProject.layout.projectDirectory.file("LICENSE")
val rootReadmeFile = rootProject.layout.projectDirectory.file("README.md")
val nativeUnixInstallScript = rootProject.layout.projectDirectory.file("scripts/dist/native-unix-install.sh")
val nativeWindowsInstallPs1 = rootProject.layout.projectDirectory.file("scripts/dist/native-windows-install.ps1")
val jvmUnixInstallScript = rootProject.layout.projectDirectory.file("scripts/dist/jvm-unix-install.sh")
val jvmWindowsInstallPs1 = rootProject.layout.projectDirectory.file("scripts/dist/jvm-windows-install.ps1")
val windowsInstallCmd = rootProject.layout.projectDirectory.file("scripts/dist/windows-install.cmd")

tasks.register<Zip>("packagePikJvmZip") {
    group = "distribution"
    description = "Packages the portable JVM Pik CLI distribution as a .zip archive."
    dependsOn(installPikCli)
    destinationDirectory.set(distributionsDir)
    archiveFileName.set("pik-$resolvedPikVersion-jvm.zip")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true

    into("pik-$resolvedPikVersion-jvm") {
        from(pikCliDistDir) {
            filesMatching("bin/pik") {
                permissions {
                    unix("0755")
                }
            }
        }
        from(jvmWindowsInstallPs1) {
            rename { "install.ps1" }
        }
        from(windowsInstallCmd) {
            rename { "install.cmd" }
        }
        from(jvmUnixInstallScript) {
            rename { "install.sh" }
            filePermissions {
                unix("0755")
            }
        }
        from(rootLicenseFile, rootReadmeFile)
    }
}

tasks.register<Tar>("packagePikJvmTar") {
    group = "distribution"
    description = "Packages the portable JVM Pik CLI distribution as a .tar.gz archive."
    dependsOn(installPikCli)
    destinationDirectory.set(distributionsDir)
    archiveFileName.set("pik-$resolvedPikVersion-jvm.tar.gz")
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true

    into("pik-$resolvedPikVersion-jvm") {
        from(pikCliDistDir) {
            filesMatching("bin/pik") {
                permissions {
                    unix("0755")
                }
            }
        }
        from(jvmUnixInstallScript) {
            rename { "install.sh" }
            filePermissions {
                unix("0755")
            }
        }
        from(jvmWindowsInstallPs1) {
            rename { "install.ps1" }
        }
        from(windowsInstallCmd) {
            rename { "install.cmd" }
        }
        from(rootLicenseFile, rootReadmeFile)
    }
}

fun registerNativeZipPackage(
    taskName: String,
    targetName: String,
    platformLabel: String,
    executableName: String,
) {
    val nativeTarget = kotlin.targets.getByName(targetName) as KotlinNativeTarget
    val releaseExecutable = nativeTarget.binaries.getExecutable("RELEASE")
    tasks.register<Zip>(taskName) {
        group = "distribution"
        description = "Packages the $platformLabel native Pik executable as a .zip archive."
        dependsOn(releaseExecutable.linkTaskProvider)
        destinationDirectory.set(distributionsDir)
        archiveFileName.set("pik-$resolvedPikVersion-$platformLabel.zip")
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true

        into("pik-$resolvedPikVersion-$platformLabel") {
            from(releaseExecutable.linkTaskProvider.flatMap { it.outputFile }) {
                rename { executableName }
            }
            from(nativeWindowsInstallPs1) {
                rename { "install.ps1" }
            }
            from(windowsInstallCmd) {
                rename { "install.cmd" }
            }
            from(rootLicenseFile, rootReadmeFile)
        }
    }
}

fun registerNativeTarGzPackage(
    taskName: String,
    targetName: String,
    platformLabel: String,
    executableName: String,
) {
    val nativeTarget = kotlin.targets.getByName(targetName) as KotlinNativeTarget
    val releaseExecutable = nativeTarget.binaries.getExecutable("RELEASE")
    tasks.register<Tar>(taskName) {
        group = "distribution"
        description = "Packages the $platformLabel native Pik executable as a .tar.gz archive."
        dependsOn(releaseExecutable.linkTaskProvider)
        destinationDirectory.set(distributionsDir)
        archiveFileName.set("pik-$resolvedPikVersion-$platformLabel.tar.gz")
        compression = Compression.GZIP
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true

        into("pik-$resolvedPikVersion-$platformLabel") {
            from(releaseExecutable.linkTaskProvider.flatMap { it.outputFile }) {
                rename { executableName }
                filePermissions {
                    unix("0755")
                }
            }
            from(nativeUnixInstallScript) {
                rename { "install.sh" }
                filePermissions {
                    unix("0755")
                }
            }
            from(rootLicenseFile, rootReadmeFile)
        }
    }
}

registerNativeZipPackage(
    taskName = "packagePikMingwX64",
    targetName = "mingwX64",
    platformLabel = "windows-x64",
    executableName = "pik.exe",
)
registerNativeTarGzPackage(
    taskName = "packagePikLinuxX64",
    targetName = "linuxX64",
    platformLabel = "linux-x64",
    executableName = "pik",
)
registerNativeTarGzPackage(
    taskName = "packagePikLinuxArm64",
    targetName = "linuxArm64",
    platformLabel = "linux-arm64",
    executableName = "pik",
)
registerNativeTarGzPackage(
    taskName = "packagePikMacosArm64",
    targetName = "macosArm64",
    platformLabel = "macos-arm64",
    executableName = "pik",
)
registerNativeTarGzPackage(
    taskName = "packagePikMacosX64",
    targetName = "macosX64",
    platformLabel = "macos-x64",
    executableName = "pik",
)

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

tasks.register<JavaExec>("benchCliContext") {
    group = "verification"
    description = "Run vetted JVM benchmark for CLI-mode Context calculation & Path C ColdStart handoff"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pik.coding.CliContextBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("run"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
    )
}

tasks.register<JavaExec>("benchAudit") {
    group = "verification"
    description = "Run vetted JVM benchmark suite across all 5 KMP-Pi audit performance axes"
    dependsOn("jvmTestClasses")
    val jvmTestComp = kotlin.jvm().compilations.getByName("test")
    classpath = files(jvmTestComp.output.allOutputs, jvmTestComp.runtimeDependencyFiles)
    mainClass.set("dev.pik.coding.AuditPerformanceBenchmark")
    args = listOf(
        providers.gradleProperty("benchLabel").getOrElse("baseline"),
        providers.gradleProperty("benchRuns").getOrElse("7"),
        providers.gradleProperty("benchWarmup").getOrElse("2"),
        providers.gradleProperty("benchFilter").getOrElse("all"),
    )
}
