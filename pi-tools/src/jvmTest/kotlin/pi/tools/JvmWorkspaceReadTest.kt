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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import pi.agent.core.AgentRunner
import pi.agent.core.PromptResult
import pi.agent.core.RunStopReason
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelEvent
import pi.ai.ModelId
import pi.ai.ModelProvider
import pi.ai.ModelRequest
import pi.ai.StopReason

class JvmWorkspaceReadTest {
    @Test
    fun readsWorkspaceFilesWithOffsetsAndFeedbackLoopInTempWorkspace() = runBlocking {
        withTempDir("pi-tools-read") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("workspace"))
            val nested = Files.createDirectories(workspaceDir.resolve("src"))
            Files.writeString(nested.resolve("notes.txt"), "line-1\nline-2\nline-3\nline-4\n")

            val workspace = JvmWorkspace(workspaceDir)
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                when (requests.size) {
                    1 -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(
                                    ContentBlock.ToolCall(
                                        id = "read-1",
                                        name = "read",
                                        arguments = buildJsonObject {
                                            put("path", "src/../src/notes.txt")
                                            put("limit", 2)
                                        },
                                    ),
                                ),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                    2 -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(
                                    ContentBlock.ToolCall(
                                        id = "read-2",
                                        name = "read",
                                        arguments = buildJsonObject {
                                            put("path", workspaceDir.resolve("src/notes.txt").toString())
                                            put("offset", 3)
                                        },
                                    ),
                                ),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                    else -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(listOf(ContentBlock.Text("Read 4 lines")), StopReason.Stop),
                        ),
                    )
                }
            }

            val runner = AgentRunner(this, provider, ModelId("test", "model"), workspace.readOnlyRegistry())
            val run = assertIs<PromptResult.Accepted>(runner.prompt("Inspect notes")).run
            val result = run.awaitResult()

            assertEquals(RunStopReason.Completed, result.reason)
            assertEquals(3, requests.size)
            assertEquals(listOf("read", "ls", "find", "grep"), requests.first().tools.map { it.name })

            val firstFeedback = requests[1].messages.filterIsInstance<Message.ToolResult>().single()
            assertEquals("read-1", firstFeedback.toolCallId)
            assertFalse(firstFeedback.isError)
            assertEquals("line-1\nline-2\n\n[2 more lines in file. Use offset=3 to continue.]", firstFeedback.content.single().text)

            val secondFeedback = requests[2].messages.filterIsInstance<Message.ToolResult>().last()
            assertEquals("read-2", secondFeedback.toolCallId)
            assertFalse(secondFeedback.isError)
            assertEquals("line-3\nline-4", secondFeedback.content.single().text)
        }
    }

    @Test
    fun enforcesWorkspaceBoundariesAndTruncatesLargeFiles() = runBlocking {
        withTempDir("pi-tools-bounds") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val outsideDir = Files.createDirectories(root.resolve("outside"))
            val outsideFile = outsideDir.resolve("secret.txt")
            Files.writeString(outsideFile, "top-secret")
            val subDir = Files.createDirectories(workspaceDir.resolve("sub"))
            Files.writeString(subDir.resolve("ok.txt"), "safe\n")

            val largeContent = (1..2100).joinToString("\n", postfix = "\n") { "entry-$it" }
            Files.writeString(workspaceDir.resolve("large.txt"), largeContent)

            val workspace = JvmWorkspace(workspaceDir)

            val traversal = executeRead(workspace, "../outside/secret.txt")
            assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(traversal).errorCode)
            assertNotNull(traversal.failure)

            val absoluteOutside = executeRead(workspace, outsideFile.toString())
            assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(absoluteOutside).errorCode)

            val directoryTarget = executeRead(workspace, "sub")
            assertEquals(ToolErrorCode.EXECUTION_FAILED, decodeDetails(directoryTarget).errorCode)

            val missing = executeRead(workspace, "sub/missing.txt")
            assertEquals(ToolErrorCode.NOT_FOUND, decodeDetails(missing).errorCode)

            val largeResult = executeRead(workspace, "large.txt")
            assertNull(largeResult.failure)
            val largeText = largeResult.content.single().text
            assertTrue(largeText.contains("[Showing lines 1-2000 of 2100. Use offset=2001 to continue.]"))
            val largeDetails = decodeDetails(largeResult)
            assertEquals(2000, largeDetails.truncation?.outputLines)
            assertEquals(TruncatedBy.LINES, largeDetails.truncation?.truncatedBy)

            val byteHeavyContent = (1..700).joinToString("\n", postfix = "\n") { idx ->
                "line-$idx-" + "x".repeat(100)
            }
            Files.writeString(workspaceDir.resolve("byte-heavy.txt"), byteHeavyContent)
            val byteResult = executeRead(workspace, "byte-heavy.txt")
            assertNull(byteResult.failure)
            val byteDetails = decodeDetails(byteResult)
            assertEquals(TruncatedBy.BYTES, byteDetails.truncation?.truncatedBy)
            assertTrue((byteDetails.truncation?.outputBytes ?: Int.MAX_VALUE) <= DEFAULT_MAX_BYTES)
            assertTrue(byteResult.content.single().text.contains("(50.0KB limit). Use offset="))
        }
    }

    @Test
    fun rejectsCrossVolumePathsAndHandlesSymlinksAndWindowsJunctions() = runBlocking {
        withTempDir("pi-tools-links") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val subDir = Files.createDirectories(workspaceDir.resolve("sub"))
            Files.writeString(subDir.resolve("inside.txt"), "inside-content")

            val outsideDir = Files.createDirectories(root.resolve("outside"))
            Files.writeString(outsideDir.resolve("secret.txt"), "outside-secret")

            val workspace = JvmWorkspace(workspaceDir)

            if (isWindows()) {
                val rootDrive = workspace.rootPath.root.toString().substring(0, 1).uppercase(Locale.ROOT)
                val alternateDrive = if (rootDrive == "Z") "Y" else "Z"
                val crossVolumeAbsolute = executeRead(workspace, "$alternateDrive:\\outside\\secret.txt")
                assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(crossVolumeAbsolute).errorCode)

                val driveRelative = executeRead(workspace, "$alternateDrive:secret.txt")
                assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(driveRelative).errorCode)

                val rootedPath = executeRead(workspace, "\\outside\\secret.txt")
                assertEquals(ToolErrorCode.POLICY_DENIED, decodeDetails(rootedPath).errorCode)

                val escapeJunction = workspaceDir.resolve("escape-junction")
                createWindowsJunction(escapeJunction, outsideDir)
                assertEquals(
                    ToolErrorCode.POLICY_DENIED,
                    decodeDetails(executeRead(workspace, "escape-junction/secret.txt")).errorCode,
                )
                assertEquals(
                    ToolErrorCode.POLICY_DENIED,
                    decodeDetails(executeRead(workspace, "escape-junction/missing.txt")).errorCode,
                )

                val internalJunction = workspaceDir.resolve("internal-junction")
                createWindowsJunction(internalJunction, subDir)
                val internalResult = executeRead(workspace, "internal-junction/inside.txt")
                assertNull(internalResult.failure)
                assertEquals("inside-content", internalResult.content.single().text)

                val temporaryOutside = Files.createDirectories(root.resolve("temp-outside"))
                val danglingJunction = workspaceDir.resolve("dangling-junction")
                createWindowsJunction(danglingJunction, temporaryOutside)
                Files.delete(temporaryOutside)
                assertEquals(
                    ToolErrorCode.POLICY_DENIED,
                    decodeDetails(executeRead(workspace, "dangling-junction/any.txt")).errorCode,
                )
            }

            val escapeLink = workspaceDir.resolve("escape-link.txt")
            if (tryCreateSymbolicLink(escapeLink, outsideDir.resolve("secret.txt"))) {
                assertEquals(
                    ToolErrorCode.POLICY_DENIED,
                    decodeDetails(executeRead(workspace, "escape-link.txt")).errorCode,
                )

                val escapeDirLink = workspaceDir.resolve("escape-dir-link")
                assertTrue(tryCreateSymbolicLink(escapeDirLink, outsideDir))
                assertEquals(
                    ToolErrorCode.POLICY_DENIED,
                    decodeDetails(executeRead(workspace, "escape-dir-link/missing.txt")).errorCode,
                )

                val brokenOutsideLink = workspaceDir.resolve("broken-outside.txt")
                assertTrue(tryCreateSymbolicLink(brokenOutsideLink, outsideDir.resolve("never-existed.txt")))
                assertEquals(
                    ToolErrorCode.POLICY_DENIED,
                    decodeDetails(executeRead(workspace, "broken-outside.txt")).errorCode,
                )

                val internalLink = workspaceDir.resolve("internal-link.txt")
                assertTrue(tryCreateSymbolicLink(internalLink, subDir.resolve("inside.txt")))
                val internalLinkResult = executeRead(workspace, "internal-link.txt")
                assertNull(internalLinkResult.failure)
                assertEquals("inside-content", internalLinkResult.content.single().text)
            }
        }
    }

    private suspend fun CoroutineScope.executeRead(workspace: JvmWorkspace, path: String): Message.ToolResult {
        var turn = 0
        val provider = ModelProvider {
            turn++
            if (turn == 1) {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(ContentBlock.ToolCall("call-1", "read", buildJsonObject { put("path", path) })),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            } else {
                flowOf(ModelEvent.Finished(Message.Assistant(listOf(ContentBlock.Text("done")), StopReason.Stop)))
            }
        }
        val runner = AgentRunner(this, provider, ModelId("test", "model"), workspace.readOnlyRegistry())
        val run = assertIs<PromptResult.Accepted>(runner.prompt("read $path")).run
        return run.awaitResult().messages.filterIsInstance<Message.ToolResult>().single()
    }

    private fun decodeDetails(result: Message.ToolResult): ReadToolDetails =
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
        // Do not recurse into symlinks or Windows NTFS junctions (reported as isOther).
        if (attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther) {
            Files.list(root).use { entries ->
                entries.forEach { deleteRecursively(it) }
            }
        }
        Files.deleteIfExists(root)
    }
}
