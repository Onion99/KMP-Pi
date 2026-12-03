package pi.tools

import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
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

class JvmWorkspaceSearchTest {
    @Test
    fun readOnlyWorkspaceRunsLsFindGrepAndReadWithGitIgnoreSupport() = runBlocking {
        withTempDir("pi-tools-search") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            Files.createDirectories(workspaceDir.resolve(".git")).also { gitDir ->
                Files.writeString(gitDir.resolve("config"), "needle in git\n")
            }
            Files.writeString(
                workspaceDir.resolve(".gitignore"),
                "build/\n*.log\n!important.log\n",
            )
            Files.createDirectories(workspaceDir.resolve("build")).also { buildDir ->
                Files.writeString(buildDir.resolve("output.kt"), "needle in build\n")
            }
            val srcDir = Files.createDirectories(workspaceDir.resolve("src"))
            Files.writeString(srcDir.resolve(".gitignore"), "*.bak\n")
            Files.writeString(srcDir.resolve("App.kt"), "fun greet() = \"needle-utf8-你好\"\n")
            Files.writeString(srcDir.resolve("Utils.kt"), "fun helper() = 42\n")
            Files.writeString(srcDir.resolve("old.bak"), "needle in bak\n")
            Files.writeString(workspaceDir.resolve("debug.log"), "needle in log\n")
            Files.writeString(workspaceDir.resolve("important.log"), "needle in important log\n")
            Files.write(workspaceDir.resolve("binary.bin"), byteArrayOf(0x6E, 0x65, 0x00, 0x64, 0x6C, 0x65))
            Files.write(workspaceDir.resolve("bad-utf8.dat"), byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()))

            val workspace = JvmWorkspace(workspaceDir)
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                when (requests.size) {
                    1 -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(
                                    ContentBlock.ToolCall("ls-1", "ls", buildJsonObject {}),
                                    ContentBlock.ToolCall("find-1", "find", buildJsonObject { put("pattern", "**/*.{kt,log}") }),
                                    ContentBlock.ToolCall("grep-1", "grep", buildJsonObject { put("pattern", "needle") }),
                                ),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                    2 -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(ContentBlock.ToolCall("read-1", "read", buildJsonObject { put("path", "src/App.kt") })),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                    else -> flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("Inspected workspace")), StopReason.Stop)))
                }
            }

            val runner = AgentRunner(this, provider, ModelId("test", "model"), workspace.readOnlyRegistry())
            val run = assertIs<PromptResult.Accepted>(runner.prompt("Explore workspace")).run
            val result = run.awaitResult()
            assertEquals(RunStopReason.Completed, result.reason)
            assertEquals(listOf("read", "ls", "find", "grep"), requests.first().tools.map { it.name })

            val turn1Results = requests[1].messages.filterIsInstance<Message.ToolResult>()
            val lsOutput = turn1Results[0].content.single().text
            assertTrue(lsOutput.contains(".git/"))
            assertTrue(lsOutput.contains(".gitignore"))
            assertTrue(lsOutput.contains("src/"))

            val findOutput = turn1Results[1].content.single().text
            assertEquals("important.log\nsrc/App.kt\nsrc/Utils.kt", findOutput)

            val grepOutput = turn1Results[2].content.single().text
            assertEquals(
                "important.log:1: needle in important log\nsrc/App.kt:1: fun greet() = \"needle-utf8-你好\"",
                grepOutput,
            )

            val readResult = requests[2].messages.filterIsInstance<Message.ToolResult>().last()
            assertEquals("fun greet() = \"needle-utf8-你好\"\n", readResult.content.single().text)
        }
    }

    @Test
    fun lsFindAndGrepRespectWorkspaceBoundariesSymlinksAndWindowsJunctions() = runBlocking {
        withTempDir("pi-tools-search-bounds") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val outsideDir = Files.createDirectories(root.resolve("outside"))
            Files.writeString(outsideDir.resolve("secret.txt"), "outside-needle\n")

            val subDir = Files.createDirectories(workspaceDir.resolve("sub"))
            Files.writeString(subDir.resolve("inside.txt"), "inside-needle\n")

            if (isWindows()) {
                val escapeJunction = workspaceDir.resolve("escape-junction")
                createWindowsJunction(escapeJunction, outsideDir)

                val internalJunction = workspaceDir.resolve("internal-junction")
                createWindowsJunction(internalJunction, subDir)

                val tempOutside = Files.createDirectories(root.resolve("temp-outside"))
                val danglingJunction = workspaceDir.resolve("dangling-junction")
                createWindowsJunction(danglingJunction, tempOutside)
                Files.delete(tempOutside)
            }

            val escapeLink = workspaceDir.resolve("escape-link.txt")
            val createdLinks = tryCreateSymbolicLink(escapeLink, outsideDir.resolve("secret.txt"))
            if (createdLinks) {
                tryCreateSymbolicLink(workspaceDir.resolve("escape-dir-link"), outsideDir)
                tryCreateSymbolicLink(workspaceDir.resolve("cycle-link"), workspaceDir)
                tryCreateSymbolicLink(workspaceDir.resolve("internal-file-link.txt"), subDir.resolve("inside.txt"))
            }

            val workspace = JvmWorkspace(workspaceDir)

            assertEquals(ToolErrorCode.POLICY_DENIED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject { put("path", "../outside") })).errorCode)
            assertEquals(ToolErrorCode.POLICY_DENIED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject { put("path", outsideDir.toString()) })).errorCode)
            assertEquals(ToolErrorCode.NOT_FOUND, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject { put("path", "missing-dir") })).errorCode)
            assertEquals(ToolErrorCode.EXECUTION_FAILED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject { put("path", "sub/inside.txt") })).errorCode)

            assertEquals(ToolErrorCode.POLICY_DENIED, findDetails(executeTool(FindTool(workspace), "find", buildJsonObject {
                put("pattern", "*")
                put("path", "../outside")
            })).errorCode)
            assertEquals(ToolErrorCode.EXECUTION_FAILED, findDetails(executeTool(FindTool(workspace), "find", buildJsonObject {
                put("pattern", "*")
                put("path", "sub/inside.txt")
            })).errorCode)

            assertEquals(ToolErrorCode.POLICY_DENIED, grepDetails(executeTool(GrepTool(workspace), "grep", buildJsonObject {
                put("pattern", "needle")
                put("path", "../outside")
            })).errorCode)

            if (isWindows()) {
                val rootDrive = workspace.rootPath.root.toString().substring(0, 1).uppercase(Locale.ROOT)
                val alternateDrive = if (rootDrive == "Z") "Y" else "Z"
                assertEquals(ToolErrorCode.POLICY_DENIED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject {
                    put("path", "$alternateDrive:\\outside")
                })).errorCode)
                assertEquals(ToolErrorCode.POLICY_DENIED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject {
                    put("path", "escape-junction")
                })).errorCode)
                assertEquals(ToolErrorCode.POLICY_DENIED, findDetails(executeTool(FindTool(workspace), "find", buildJsonObject {
                    put("pattern", "*")
                    put("path", "escape-junction")
                })).errorCode)
                assertEquals(ToolErrorCode.POLICY_DENIED, grepDetails(executeTool(GrepTool(workspace), "grep", buildJsonObject {
                    put("pattern", "needle")
                    put("path", "escape-junction")
                })).errorCode)
                assertEquals(ToolErrorCode.POLICY_DENIED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject {
                    put("path", "dangling-junction")
                })).errorCode)

                val internalLs = executeTool(LsTool(workspace), "ls", buildJsonObject { put("path", "internal-junction") })
                assertNull(internalLs.failure)
                assertEquals("inside.txt", internalLs.content.single().text)
            }

            if (createdLinks) {
                assertEquals(ToolErrorCode.POLICY_DENIED, grepDetails(executeTool(GrepTool(workspace), "grep", buildJsonObject {
                    put("pattern", "needle")
                    put("path", "escape-link.txt")
                })).errorCode)
                assertEquals(ToolErrorCode.POLICY_DENIED, lsDetails(executeTool(LsTool(workspace), "ls", buildJsonObject {
                    put("path", "escape-dir-link")
                })).errorCode)
            }

            val rootLs = executeTool(LsTool(workspace), "ls", buildJsonObject {})
            assertNull(rootLs.failure)
            val rootLsText = rootLs.content.single().text
            assertFalse(rootLsText.contains("escape-junction"))
            assertFalse(rootLsText.contains("dangling-junction"))
            assertFalse(rootLsText.contains("escape-link"))
            assertFalse(rootLsText.contains("escape-dir-link"))
            assertTrue(rootLsText.contains("sub/"))

            val findAll = executeTool(FindTool(workspace), "find", buildJsonObject { put("pattern", "**/*.txt") })
            assertNull(findAll.failure)
            assertFalse(findAll.content.single().text.contains("secret.txt"))
            assertFalse(findAll.content.single().text.contains("internal-junction/"))
            assertTrue(findAll.content.single().text.contains("sub/inside.txt"))

            val grepAll = executeTool(GrepTool(workspace), "grep", buildJsonObject { put("pattern", "needle") })
            assertNull(grepAll.failure)
            assertFalse(grepAll.content.single().text.contains("outside-needle"))
            assertTrue(grepAll.content.single().text.contains("sub/inside.txt:1: inside-needle"))
        }
    }

    @Test
    fun grepSupportsSingleFileContextGlobIgnoreCaseLiteralLongLinesAndLimits() = runBlocking {
        withTempDir("pi-tools-grep-opts") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val srcDir = Files.createDirectories(workspaceDir.resolve("src"))
            Files.writeString(
                srcDir.resolve("Sample.kt"),
                "before-line\r\nCALL a+b(c)\r\nafter-line\r\n" + "z".repeat(600) + " call a+b(c)\r\n",
            )
            Files.writeString(srcDir.resolve("Notes.md"), "a+b(c) in markdown\n")
            Files.writeString(srcDir.resolve("Extra.kt"), "CALL a+b(c) extra\n")

            val workspace = JvmWorkspace(workspaceDir)
            val grep = GrepTool(workspace)

            val singleFile = executeTool(
                grep,
                "grep",
                buildJsonObject {
                    put("pattern", "a+b(c)")
                    put("path", "src/Sample.kt")
                    put("literal", true)
                    put("ignoreCase", true)
                    put("context", 1)
                },
            )
            assertNull(singleFile.failure)
            val singleText = singleFile.content.single().text
            assertTrue(singleText.contains("src/Sample.kt-1- before-line"))
            assertTrue(singleText.contains("src/Sample.kt:2: CALL a+b(c)"))
            assertTrue(singleText.contains("src/Sample.kt-3- after-line"))
            assertTrue(singleText.contains("src/Sample.kt:4: ${"z".repeat(MAX_GREP_LINE_CHARS)} ... [truncated]"))
            assertTrue(singleText.contains("[Some lines truncated to $MAX_GREP_LINE_CHARS chars. Use read tool to view full lines]"))
            val singleDetails = grepDetails(singleFile)
            assertEquals(2, singleDetails.matchCount)
            assertEquals(true, singleDetails.linesTruncated)

            val globLimited = executeTool(
                grep,
                "grep",
                buildJsonObject {
                    put("pattern", "a+b(c)")
                    put("path", "src")
                    put("glob", "*.kt")
                    put("literal", true)
                    put("ignoreCase", true)
                    put("limit", 2)
                },
            )
            assertNull(globLimited.failure)
            val limitedText = globLimited.content.single().text
            assertFalse(limitedText.contains("Notes.md"))
            assertTrue(limitedText.contains("Extra.kt:1: CALL a+b(c) extra"))
            assertTrue(limitedText.contains("Sample.kt:2: CALL a+b(c)"))
            assertTrue(limitedText.contains("[2 matches limit reached. Use limit=4 for more, or refine pattern]"))
            assertEquals(2, grepDetails(globLimited).matchLimitReached)
        }
    }

    @Test
    fun grepDoesNotSplitASupplementaryCharacterAtTheLineLimit() = runBlocking {
        withTempDir("pi-tools-grep-unicode") { root ->
            val prefix = "a".repeat(MAX_GREP_LINE_CHARS - 1)
            val emoji = "\uD83D\uDE42"
            Files.writeString(root.resolve("sample.txt"), "$prefix${emoji}needle\n")

            val result = assertIs<GrepResult.Matched>(JvmWorkspace(root).grepFiles(GrepQuery("needle")))

            assertEquals("$prefix ... [truncated]", result.lines.single().text)
            assertEquals(1, result.matchCount)
            assertTrue(result.linesTruncated)
        }
    }

    @Test
    fun findAndGrepReportLimitsOnlyAfterAnAdditionalMatch() = runBlocking {
        withTempDir("pi-tools-search-limits") { root ->
            Files.writeString(root.resolve(".gitignore"), "[z-a]\nignored.txt\n")
            Files.writeString(root.resolve("a.txt"), "needle\n")
            Files.writeString(root.resolve("ignored.txt"), "needle\n")
            val workspace = JvmWorkspace(root)
            val query = GrepQuery(pattern = "needle", glob = "*.txt", limit = 1)

            val exact = assertIs<FindFilesResult.Found>(workspace.findFiles(".", "*.txt", 1))
            assertEquals(listOf("a.txt"), exact.paths)
            assertFalse(exact.limitReached)
            assertFalse(assertIs<GrepResult.Matched>(workspace.grepFiles(query)).limitReached)
            assertEquals(
                ToolErrorCode.INVALID_ARGUMENTS,
                assertIs<FindFilesResult.Rejected>(workspace.findFiles(".", "[z-a]", 1)).code,
            )
            assertEquals(
                ToolErrorCode.INVALID_ARGUMENTS,
                assertIs<GrepResult.Rejected>(workspace.grepFiles(query.copy(glob = "[z-a]"))).code,
            )

            Files.writeString(root.resolve("UPPER.TXT"), "no match\n")
            assertEquals(
                listOf("UPPER.TXT"),
                assertIs<FindFilesResult.Found>(workspace.findFiles(".", "upper.txt", 1)).paths,
            )
            assertTrue(assertIs<FindFilesResult.Found>(workspace.findFiles(".", "Upper.txt", 1)).paths.isEmpty())

            Files.writeString(root.resolve("b.txt"), "needle\n")
            val limited = assertIs<FindFilesResult.Found>(workspace.findFiles(".", "*.txt", 1))
            assertEquals(exact.paths, limited.paths)
            assertTrue(limited.limitReached)
            val grep = assertIs<GrepResult.Matched>(workspace.grepFiles(query))
            assertEquals(listOf(GrepMatchLine("a.txt", 1, "needle", isMatch = true)), grep.lines)
            assertEquals(1, grep.matchCount)
            assertTrue(grep.limitReached)
        }
    }

    @Test
    fun cancellationStopsSearchPromptly() = runBlocking {
        withTempDir("pi-tools-search-cancel") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val realWorkspace = JvmWorkspace(workspaceDir)
            val started = CompletableDeferred<Unit>()
            val blockingOps = object : WorkspaceSearchOperations by realWorkspace {
                override suspend fun grepFiles(query: GrepQuery): GrepResult {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            val runner = AgentRunner(
                scope = this,
                provider = ModelProvider {
                    flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(ContentBlock.ToolCall("g-1", "grep", buildJsonObject { put("pattern", "x") })),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                },
                model = ModelId("test", "model"),
                tools = WorkspaceTools.readOnlyRegistry(realWorkspace, searchOperations = blockingOps),
            )
            val accepted = assertIs<PromptResult.Accepted>(runner.prompt("grep"))
            started.await()
            val result = assertNotNull(runner.abortAndJoin(accepted.run.id))
            assertEquals(RunStopReason.Cancelled, result.reason)
            assertEquals(ToolFailure.Kind.CANCELLED, result.messages.filterIsInstance<Message.ToolResult>().single().failure?.kind)
        }
    }

    private suspend fun CoroutineScope.executeTool(
        tool: pi.agent.core.AgentTool,
        toolName: String,
        arguments: JsonObject,
    ): Message.ToolResult {
        var turn = 0
        val provider = ModelProvider {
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
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("done")), StopReason.Stop)))
            }
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), ToolRegistry(listOf(tool)))
        val run = assertIs<PromptResult.Accepted>(runner.prompt("run $toolName")).run
        return run.awaitResult().messages.filterIsInstance<Message.ToolResult>().single()
    }

    private fun lsDetails(result: Message.ToolResult): LsToolDetails =
        Json.decodeFromJsonElement(result.details!!)

    private fun findDetails(result: Message.ToolResult): FindToolDetails =
        Json.decodeFromJsonElement(result.details!!)

    private fun grepDetails(result: Message.ToolResult): GrepToolDetails =
        Json.decodeFromJsonElement(result.details!!)

    private fun tryCreateSymbolicLink(link: Path, target: Path): Boolean = try {
        Files.createSymbolicLink(link, target)
        true
    } catch (_: UnsupportedOperationException) {
        false
    } catch (_: FileSystemException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun createWindowsJunction(link: Path, target: Path) {
        val process = ProcessBuilder(
            "cmd.exe",
            "/c",
            "mklink",
            "/J",
            link.toAbsolutePath().toString(),
            target.toAbsolutePath().toString(),
        )
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode, "mklink /J failed: $output")
    }

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase(Locale.ROOT).contains("win")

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
