package pi.tools

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import pi.agent.core.AgentEvent
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.agent.core.ToolRegistry
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason
import pi.ai.ToolFailure

class JvmShellRunnerTest {
    @Test
    fun defaultWorkspaceDisablesShellAndDeniesDirectInvocation() = runBlocking {
        withTempDir("pi-tools-shell-disabled") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val workspace = JvmWorkspace(workspaceDir)

            assertFalse(workspace.allowShell)
            assertEquals(listOf("read", "ls", "find", "grep"), workspace.tools().map { it.definition.name })
            assertEquals(listOf("read", "ls", "find", "grep"), workspace.registry().definitions.map { it.name })

            val bashDenied = executeSingleTool(
                BashTool(workspace),
                "bash",
                buildJsonObject { put("command", "echo forbidden") },
            )
            assertEquals(ToolFailure.Kind.EXECUTION, bashDenied.failure?.kind)
            assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(bashDenied).errorCode)

            val psDenied = executeSingleTool(
                PowerShellTool(workspace),
                "powershell",
                buildJsonObject { put("command", "Write-Output forbidden") },
            )
            assertEquals(ToolFailure.Kind.EXECUTION, psDenied.failure?.kind)
            assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(psDenied).errorCode)
        }
    }

    @Test
    fun buildFilteredEnvironmentStripsSecretsAndInjectionVars() {
        val sourceEnv = linkedMapOf(
            "Path" to "C:\\Windows\\System32",
            "SystemRoot" to "C:\\Windows",
            "TEMP" to "C:\\Temp",
            "HOME" to "/home/tester",
            "KMP_PI_API_KEY" to "sk-secret",
            "OPENAI_API_KEY" to "sk-openai",
            "AWS_SECRET_ACCESS_KEY" to "aws-secret",
            "GITHUB_TOKEN" to "ghp_secret",
            "DB_PASSWORD" to "hunter2",
            "BASH_ENV" to "/tmp/evil.sh",
            "ENV" to "/tmp/evil2.sh",
            "LD_PRELOAD" to "/tmp/hook.so",
            "DYLD_INSERT_LIBRARIES" to "/tmp/hook.dylib",
            "JAVA_TOOL_OPTIONS" to "-javaagent:bad.jar",
            "_JAVA_OPTIONS" to "-Xmx1m",
            "NODE_OPTIONS" to "--require=bad",
            "PWD" to "/some/parent/dir",
            "SAFE_CUSTOM" to "keep-when-allowed",
            "UNLISTED_VAR" to "drop-me",
        )
        val config = JvmShellConfig(
            allowedEnvVars = setOf("safe_custom", "KMP_PI_API_KEY", "GITHUB_TOKEN", "BASH_ENV"),
            extraEnvironment = mapOf("PATH" to "C:\\Override", "HOST_PROVIDED" to "ok"),
        )

        val windowsFiltered = buildFilteredEnvironment(sourceEnv, config, isWindows = true)
        assertEquals("C:\\Override", windowsFiltered["PATH"])
        assertFalse(windowsFiltered.containsKey("Path"))
        assertEquals("C:\\Windows", windowsFiltered["SystemRoot"])
        assertEquals("C:\\Temp", windowsFiltered["TEMP"])
        assertEquals("keep-when-allowed", windowsFiltered["SAFE_CUSTOM"])
        assertEquals("ok", windowsFiltered["HOST_PROVIDED"])
        for (blocked in listOf(
            "KMP_PI_API_KEY",
            "OPENAI_API_KEY",
            "AWS_SECRET_ACCESS_KEY",
            "GITHUB_TOKEN",
            "DB_PASSWORD",
            "BASH_ENV",
            "ENV",
            "LD_PRELOAD",
            "DYLD_INSERT_LIBRARIES",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "NODE_OPTIONS",
            "PWD",
            "UNLISTED_VAR",
        )) {
            assertFalse(windowsFiltered.containsKey(blocked), "Expected $blocked to be stripped")
        }

        val unixFiltered = buildFilteredEnvironment(
            sourceEnv,
            JvmShellConfig(allowedEnvVars = setOf("SAFE_CUSTOM")),
            isWindows = false,
        )
        assertEquals("/home/tester", unixFiltered["HOME"])
        assertEquals("keep-when-allowed", unixFiltered["SAFE_CUSTOM"])
        assertFalse(unixFiltered.containsKey("Path"))
        assertFalse(unixFiltered.containsKey("KMP_PI_API_KEY"))
    }

    @Test
    fun executesPlatformShellInWorkspaceCwdWithFilteredEnvUtf8AndExitCodes() = runBlocking {
        withTempDir("pi-tools-shell-exec") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            Files.writeString(workspaceDir.resolve("marker.txt"), "hello-marker\n")

            val fakeEnv = System.getenv().toMutableMap().apply {
                put("KMP_PI_API_KEY", "must-not-leak")
                put("MY_CUSTOM_SECRET", "must-not-leak-2")
            }
            val config = JvmShellConfig(
                extraEnvironment = mapOf("KMP_PI_VISIBLE" to "filtered-ok"),
            )
            val runner = JvmShellRunner(
                workspaceRoot = workspaceDir.toRealPath(),
                config = config,
                sourceEnvironmentProvider = { fakeEnv },
            )
            val workspace = JvmWorkspace(workspaceDir, allowWrite = true, allowShell = true, shellConfig = config)
            val defaultShell = workspace.defaultShellKind()
            assertEquals(
                listOf("read", "ls", "find", "grep", "write", "edit", defaultShell.toolName),
                workspace.tools().map { it.definition.name },
            )

            val inspectCommand = if (defaultShell == ShellKind.POWERSHELL) {
                """
                Write-Output "CWD:${'$'}((Get-Location).Path)"
                Write-Output "UTF8:你好 KMP-Pi"
                Write-Output "SECRET:${'$'}env:KMP_PI_API_KEY|${'$'}env:MY_CUSTOM_SECRET"
                Write-Output "VISIBLE:${'$'}env:KMP_PI_VISIBLE"
                [Console]::Error.WriteLine("ERR:stderr-line")
                """.trimIndent()
            } else {
                """
                printf 'CWD:%s\n' "${'$'}(pwd -P)"
                printf 'UTF8:你好 KMP-Pi\n'
                printf 'SECRET:%s|%s\n' "${'$'}KMP_PI_API_KEY" "${'$'}MY_CUSTOM_SECRET"
                printf 'VISIBLE:%s\n' "${'$'}KMP_PI_VISIBLE"
                printf 'ERR:stderr-line\n' >&2
                """.trimIndent()
            }

            val inspected = executeSingleTool(
                WorkspaceTools.shellTool(defaultShell, runner),
                defaultShell.toolName,
                buildJsonObject { put("command", inspectCommand) },
            )
            assertNull(inspected.failure)
            val output = inspected.content.single().text
            assertTrue(output.contains("CWD:${workspaceDir.toRealPath()}"), "Unexpected cwd output: $output")
            assertTrue(output.contains("UTF8:你好 KMP-Pi"), "Missing UTF-8 output: $output")
            assertTrue(output.contains("SECRET:|"), "Secret leaked into child env: $output")
            assertTrue(output.contains("VISIBLE:filtered-ok"), "Extra env missing: $output")
            assertTrue(output.contains("ERR:stderr-line"), "Stderr missing: $output")

            val failCommand = if (defaultShell == ShellKind.POWERSHELL) {
                "Write-Output 'before-fail'; exit 4"
            } else {
                "printf 'before-fail\n'; exit 4"
            }
            val failed = executeSingleTool(
                WorkspaceTools.shellTool(defaultShell, workspace),
                defaultShell.toolName,
                buildJsonObject { put("command", failCommand) },
            )
            assertEquals(ToolFailure.Kind.EXECUTION, failed.failure?.kind)
            assertEquals("Command exited with code 4", failed.failure?.message)
            assertTrue(failed.content.single().text.contains("before-fail"))
            assertEquals(4, decodeDetails(failed).exitCode)
        }
    }

    @Test
    fun enforcesTimeoutAndReclaimsDescendantProcesses() = runBlocking {
        withTempDir("pi-tools-shell-timeout") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val workspace = JvmWorkspace(workspaceDir, allowShell = true)
            val shell = workspace.defaultShellKind()

            val sleepCommand = if (shell == ShellKind.POWERSHELL) {
                """
                ${'$'}child = Start-Process -FilePath powershell.exe -ArgumentList @('-NoLogo','-NoProfile','-NonInteractive','-Command','Start-Sleep -Seconds 30') -PassThru -NoNewWindow
                Write-Output "PIDS:${'$'}PID,${'$'}(${'$'}child.Id)"
                [Console]::Out.Flush()
                Start-Sleep -Seconds 30
                """.trimIndent()
            } else {
                """
                sleep 30 &
                CHILD=${'$'}!
                echo "PIDS:${'$'}$,${'$'}CHILD"
                wait
                """.trimIndent()
            }

            val result = withTimeout(10_000L) {
                executeSingleTool(
                    WorkspaceTools.shellTool(shell, workspace),
                    shell.toolName,
                    buildJsonObject {
                        put("command", sleepCommand)
                        put("timeout", 0.5)
                    },
                )
            }

            assertEquals(ToolFailure.Kind.EXECUTION, result.failure?.kind)
            val details = decodeDetails(result)
            assertEquals(true, details.timedOut)
            val text = result.content.single().text
            assertTrue(text.contains("Command timed out after 0.5 seconds"), "Missing timeout notice: $text")
            val pids = extractPids(text)
            assertEquals(2, pids.size, "Expected parent and child PIDs in output: $text")
            for (pid in pids) {
                assertProcessDead(pid)
            }
        }
    }

    @Test
    fun propagatesCoroutineCancellationAndReclaimsProcessTree() = runBlocking {
        withTempDir("pi-tools-shell-cancel") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val workspace = JvmWorkspace(workspaceDir, allowShell = true)
            val shell = workspace.defaultShellKind()

            val sleepCommand = if (shell == ShellKind.POWERSHELL) {
                """
                ${'$'}child = Start-Process -FilePath powershell.exe -ArgumentList @('-NoLogo','-NoProfile','-NonInteractive','-Command','Start-Sleep -Seconds 30') -PassThru -NoNewWindow
                Write-Output "PIDS:${'$'}PID,${'$'}(${'$'}child.Id)"
                [Console]::Out.Flush()
                Start-Sleep -Seconds 30
                """.trimIndent()
            } else {
                """
                sleep 30 &
                CHILD=${'$'}!
                echo "PIDS:${'$'}$,${'$'}CHILD"
                wait
                """.trimIndent()
            }

            val runner = AgentRunner(
                scope = this,
                provider = ModelProvider {
                    flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(
                                    ContentBlock.ToolCall(
                                        id = "shell-cancel-1",
                                        name = shell.toolName,
                                        arguments = buildJsonObject { put("command", sleepCommand) },
                                    ),
                                ),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                },
                model = ModelId("synthetic", "shell-cancel"),
                tools = workspace.registry(),
            )

            val accepted = assertIs<PromptResult.Accepted>(runner.prompt("Start slow command"))
            val readyPids = CompletableDeferred<List<Long>>()
            val collector = launch {
                accepted.run.events.collect { event ->
                    if (event is AgentEvent.ToolUpdated && !readyPids.isCompleted) {
                        val text = event.progress.content.joinToString("\n") { it.text }
                        val parsed = extractPids(text)
                        if (parsed.size == 2) {
                            readyPids.complete(parsed)
                        }
                    }
                }
            }

            val pids = withTimeout(10_000L) { readyPids.await() }
            val runResult = assertNotNull(withTimeout(10_000L) { runner.abortAndJoin(accepted.run.id) })
            collector.join()

            assertEquals(RunStopReason.Cancelled, runResult.reason)
            val toolResult = runResult.messages.filterIsInstance<Message.ToolResult>().single()
            assertEquals(ToolFailure.Kind.CANCELLED, toolResult.failure?.kind)
            for (pid in pids) {
                assertProcessDead(pid)
            }
        }
    }

    @Test
    fun reclaimsProcessWhenCancellationDiscardsTheLaunchResult() = runBlocking {
        withTempDir("pi-tools-shell-handoff") { root ->
            val started = AtomicReference<Process?>()
            try {
                val execution = async {
                    val owner = currentCoroutineContext().job
                    val runner = JvmShellRunner(root, startProcess = { builder ->
                        builder.start().also {
                            started.set(it)
                            owner.cancel()
                        }
                    })
                    val shell = runner.defaultShellKind()
                    val command = if (shell == ShellKind.POWERSHELL) "Start-Sleep -Seconds 30" else "read -r -t 30"
                    runner.executeCommand(shell, command, 5.0) {}
                }
                withTimeout(10_000L) { execution.join() }
                assertTrue(execution.isCancelled)
                assertProcessDead(assertNotNull(started.get()).pid())
            } finally {
                started.get()?.takeIf { it.isAlive }?.destroyForcibly()
            }
        }
    }

    @Test
    fun boundsCaptureMemoryAndReportsRejectionForMissingExecutables() = runBlocking {
        withTempDir("pi-tools-shell-bounded") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val smallBufferWorkspace = JvmWorkspace(
                root = workspaceDir,
                allowShell = true,
                shellConfig = JvmShellConfig(maxCaptureBytes = 256),
            )
            val shell = smallBufferWorkspace.defaultShellKind()
            val manyLinesCommand = if (shell == ShellKind.POWERSHELL) {
                "1..80 | ForEach-Object { Write-Output \"line-\$_\" }"
            } else {
                "i=1; while [ \$i -le 80 ]; do echo \"line-\$i\"; i=\$((i+1)); done"
            }

            val boundedResult = executeSingleTool(
                WorkspaceTools.shellTool(shell, smallBufferWorkspace, maxLines = 200, maxBytes = 4096),
                shell.toolName,
                buildJsonObject { put("command", manyLinesCommand) },
            )
            assertNull(boundedResult.failure)
            val text = boundedResult.content.single().text
            assertTrue(text.contains("line-80"), "Expected trailing line-80 in output: $text")
            assertFalse(text.contains("line-1\n"), "Expected earlier lines to be evicted: $text")
            assertTrue(text.contains("output capture limit"), "Expected capture limit notice: $text")
            val details = decodeDetails(boundedResult)
            assertEquals(true, details.captureTruncated)
            assertEquals(80, details.truncation?.totalLines)

            val missingExeWorkspace = JvmWorkspace(
                root = workspaceDir,
                allowShell = true,
                shellConfig = JvmShellConfig(
                    bashExecutable = root.resolve("missing-bash"),
                    powerShellExecutable = root.resolve("missing-pwsh"),
                ),
            )
            val bashMissing = executeSingleTool(
                BashTool(missingExeWorkspace),
                "bash",
                buildJsonObject { put("command", "echo hi") },
            )
            assertEquals(ToolFailure.Kind.EXECUTION, bashMissing.failure?.kind)
            assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeDetails(bashMissing).errorCode)

            val psMissing = executeSingleTool(
                PowerShellTool(missingExeWorkspace),
                "powershell",
                buildJsonObject { put("command", "Write-Output hi") },
            )
            assertEquals(ToolFailure.Kind.EXECUTION, psMissing.failure?.kind)
            assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeDetails(psMissing).errorCode)

            val longPadding = "x".repeat(20_000)
            val longCommand = if (shell == ShellKind.POWERSHELL) {
                "# $longPadding\nWrite-Output 'long-ok'"
            } else {
                "# $longPadding\necho 'long-ok'"
            }
            val longResult = executeSingleTool(
                WorkspaceTools.shellTool(shell, smallBufferWorkspace),
                shell.toolName,
                buildJsonObject { put("command", longCommand) },
            )
            assertNull(longResult.failure)
            assertEquals("long-ok", longResult.content.single().text.trim())
        }
    }

    @Test
    fun resolvesShellPreferencesAndRejectsUnavailablePlatformShells() = runBlocking {
        withTempDir("pi-tools-shell-resolve") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val dummyBash = root.resolve("git-bash.exe")

            assertEquals(
                ShellKind.POWERSHELL,
                JvmShellRunner(workspaceDir, JvmShellConfig(), isWindows = true).defaultShellKind(),
            )
            assertEquals(
                ShellKind.BASH,
                JvmShellRunner(workspaceDir, JvmShellConfig(bashExecutable = dummyBash), isWindows = true).defaultShellKind(),
            )
            assertEquals(
                ShellKind.BASH,
                JvmShellRunner(
                    workspaceDir,
                    JvmShellConfig(preference = JvmShellPreference.GIT_BASH),
                    isWindows = true,
                ).defaultShellKind(),
            )
            assertEquals(
                ShellKind.BASH,
                JvmShellRunner(workspaceDir, JvmShellConfig(), isWindows = false).defaultShellKind(),
            )
            assertEquals(
                ShellKind.POWERSHELL,
                JvmShellRunner(
                    workspaceDir,
                    JvmShellConfig(preference = JvmShellPreference.POWERSHELL),
                    isWindows = false,
                ).defaultShellKind(),
            )

            val noGitBash = JvmShellRunner(
                workspaceRoot = workspaceDir,
                config = JvmShellConfig(preference = JvmShellPreference.GIT_BASH),
                sourceEnvironmentProvider = { emptyMap() },
                isWindows = true,
            ).executeCommand(ShellKind.BASH, "echo hi", null) {}
            val bashRejected = assertIs<ProcessExecutionResult.Rejected>(noGitBash)
            assertEquals(ToolErrorCode.EXECUTION_FAILED, bashRejected.code)

            val noPwshOnUnix = JvmShellRunner(
                workspaceRoot = workspaceDir,
                config = JvmShellConfig(preference = JvmShellPreference.POWERSHELL),
                sourceEnvironmentProvider = { emptyMap() },
                isWindows = false,
            ).executeCommand(ShellKind.POWERSHELL, "Write-Output hi", null) {}
            val pwshRejected = assertIs<ProcessExecutionResult.Rejected>(noPwshOnUnix)
            assertEquals(ToolErrorCode.EXECUTION_FAILED, pwshRejected.code)
        }
    }

    private suspend fun CoroutineScope.executeSingleTool(
        tool: ShellTool,
        toolName: String,
        arguments: JsonObject,
    ): Message.ToolResult {
        var captured: Message.ToolResult? = null
        var turn = 0
        val provider = ModelProvider { request ->
            turn++
            if (turn == 1) {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(ContentBlock.ToolCall("call-1", toolName, arguments)),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            } else {
                captured = request.messages.filterIsInstance<Message.ToolResult>().single()
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("done")), StopReason.Stop)))
            }
        }
        val runner = AgentRunner(this, provider, ModelId("synthetic", "jvm-shell"), ToolRegistry(listOf(tool)))
        val accepted = assertIs<PromptResult.Accepted>(runner.prompt("run"))
        assertEquals(RunStopReason.Completed, accepted.run.awaitResult().reason)
        return requireNotNull(captured)
    }

    private fun extractPids(text: String): List<Long> {
        val match = Regex("""PIDS:(\d+),(\d+)""").find(text) ?: return emptyList()
        return listOf(match.groupValues[1].toLong(), match.groupValues[2].toLong())
    }

    private fun assertProcessDead(pid: Long) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            val alive = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
            if (!alive) return
            Thread.sleep(50)
        }
        val stillAlive = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        assertFalse(stillAlive, "Expected descendant process $pid to be terminated")
    }

    private fun decodeDetails(result: Message.ToolResult): ShellToolDetails =
        Json.decodeFromJsonElement(requireNotNull(result.details))

    private inline fun withTempDir(prefix: String, block: (Path) -> Unit) {
        val dir = Files.createTempDirectory(prefix)
        try {
            block(dir)
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        val attrs = Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther) {
            Files.list(root).use { entries ->
                entries.forEach { deleteRecursively(it) }
            }
        }
        Files.deleteIfExists(root)
    }
}
