package pi.tools

import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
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

class JvmWorkspaceWriteEditTest {
    @Test
    fun defaultReadOnlyWorkspaceExposesOnlyReadAndDeniesExplicitWriteOrEdit() = runBlocking {
        withTempDir("pi-tools-ro") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val existing = workspaceDir.resolve("keep.txt")
            Files.writeString(existing, "original\n")

            val workspace = JvmWorkspace(workspaceDir)
            assertFalse(workspace.allowWrite)
            assertEquals(listOf("read", "ls", "find", "grep"), workspace.readOnlyRegistry().definitions.map { it.name })
            assertEquals(listOf("read", "ls", "find", "grep"), workspace.registry().definitions.map { it.name })

            val writeDenied = executeSingleTool(
                WriteTool(workspace),
                "write",
                buildJsonObject {
                    put("path", "created.txt")
                    put("content", "should-fail")
                },
            )
            assertEquals(ToolErrorCode.POLICY_DENIED, Json.decodeFromJsonElement<WriteToolDetails>(writeDenied.details!!).errorCode)
            assertFalse(Files.exists(workspaceDir.resolve("created.txt")))

            val editDenied = executeSingleTool(
                EditTool(workspace),
                "edit",
                buildJsonObject {
                    put("path", "keep.txt")
                    put("oldText", "original")
                    put("newText", "changed")
                },
            )
            assertEquals(ToolErrorCode.POLICY_DENIED, Json.decodeFromJsonElement<EditToolDetails>(editDenied.details!!).errorCode)
            assertEquals("original\n", Files.readString(existing))
        }
    }

    @Test
    fun readsEditsAndWritesInsideTempWorkspacePreservingBomAndCrlf() = runBlocking {
        withTempDir("pi-tools-rw") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("workspace"))
            val srcDir = Files.createDirectories(workspaceDir.resolve("src"))
            val targetFile = srcDir.resolve("App.kt")
            val initialBytes = "\uFEFFfun greet(): String {\r\n    return \"hello\"\r\n}\r\n".toByteArray(Charsets.UTF_8)
            Files.write(targetFile, initialBytes)

            val workspace = JvmWorkspace(workspaceDir, allowWrite = true)
            val requests = mutableListOf<ModelRequest>()
            val provider = ModelProvider { request ->
                requests.add(request)
                when (requests.size) {
                    1 -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(
                                listOf(
                                    ContentBlock.ToolCall("read-1", "read", buildJsonObject { put("path", "src/App.kt") }),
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
                                        "edit-1",
                                        "edit",
                                        buildJsonObject {
                                            put("path", "src/App.kt")
                                            put("oldText", "    return \"hello\"")
                                            put("newText", "    return \"你好 KMP\"")
                                        },
                                    ),
                                    ContentBlock.ToolCall(
                                        "write-1",
                                        "write",
                                        buildJsonObject {
                                            put("path", "docs/generated/summary.txt")
                                            put("content", "Updated App.kt\n")
                                        },
                                    ),
                                ),
                                StopReason.ToolUse,
                            ),
                        ),
                    )
                    else -> flowOf(
                        ModelEvent.Finished(
                            Message.Assistant(listOf(ContentBlock.Text("Updated files")), StopReason.Stop),
                        ),
                    )
                }
            }

            val runner = AgentRunner(this, provider, ModelId("test", "model"), workspace.registry())
            val run = assertIs<PromptResult.Accepted>(runner.prompt("Update App.kt")).run
            val result = run.awaitResult()

            assertEquals(RunStopReason.Completed, result.reason)
            assertEquals(listOf("read", "ls", "find", "grep", "write", "edit"), requests.first().tools.map { it.name })

            val turn2Feedback = requests[2].messages.filterIsInstance<Message.ToolResult>().takeLast(2)
            val editFeedback = turn2Feedback[0]
            assertEquals("edit-1", editFeedback.toolCallId)
            assertFalse(editFeedback.isError)
            val editDetails = Json.decodeFromJsonElement<EditToolDetails>(editFeedback.details!!)
            assertEquals("src/App.kt", editDetails.path)
            assertEquals(2, editDetails.firstChangedLine)
            assertTrue(editDetails.diff!!.contains("-    return \"hello\"\n+    return \"你好 KMP\""))

            val writeFeedback = turn2Feedback[1]
            assertEquals("write-1", writeFeedback.toolCallId)
            assertFalse(writeFeedback.isError)
            val writeDetails = Json.decodeFromJsonElement<WriteToolDetails>(writeFeedback.details!!)
            assertEquals("docs/generated/summary.txt", writeDetails.path)
            assertEquals(true, writeDetails.created)

            val expectedAfterEdit = "\uFEFFfun greet(): String {\r\n    return \"你好 KMP\"\r\n}\r\n"
            assertEquals(expectedAfterEdit, Files.readString(targetFile, Charsets.UTF_8))
            assertEquals("Updated App.kt\n", Files.readString(workspaceDir.resolve("docs/generated/summary.txt")))
            assertNoTempFiles(workspaceDir)
        }
    }

    @Test
    fun enforcesWorkspaceBoundariesAndValidationForWriteAndEdit() = runBlocking {
        withTempDir("pi-tools-write-bounds") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val outsideDir = Files.createDirectories(root.resolve("outside"))
            val outsideFile = outsideDir.resolve("secret.txt")
            Files.writeString(outsideFile, "outside-secret")

            val subDir = Files.createDirectories(workspaceDir.resolve("sub"))
            Files.writeString(subDir.resolve("inside.txt"), "inside-initial\n")
            Files.writeString(workspaceDir.resolve("regular.txt"), "not-a-dir\n")
            Files.write(workspaceDir.resolve("binary.dat"), byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00))

            val readonlyFile = workspaceDir.resolve("readonly.txt")
            Files.writeString(readonlyFile, "locked\n")
            readonlyFile.toFile().setReadOnly()

            val workspace = JvmWorkspace(workspaceDir, allowWrite = true)

            try {
                assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "../outside/new.txt", "x"))
                assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, outsideFile.toString(), "x"))
                assertEquals(ToolErrorCode.POLICY_DENIED, editErrorCode(workspace, "../outside/secret.txt", "outside", "pwned"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, "sub", "x"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, ".", "x"))
                assertEquals(ToolErrorCode.INVALID_ARGUMENTS, writeErrorCode(workspace, "sub/", "x"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, "sub/.", "x"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, "missing/.", "x"))
                assertFalse(Files.exists(workspaceDir.resolve("missing")))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, "regular.txt/.", "x"))
                assertEquals("not-a-dir\n", Files.readString(workspaceDir.resolve("regular.txt")))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, "sub/nested/..", "x"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, writeErrorCode(workspace, "regular.txt/child.txt", "x"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, editErrorCode(workspace, "sub", "a", "b"))
                assertEquals(ToolErrorCode.NOT_FOUND, editErrorCode(workspace, "missing.txt", "a", "b"))
                assertEquals(ToolErrorCode.EXECUTION_FAILED, editErrorCode(workspace, "binary.dat", "a", "b"))
                assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "readonly.txt", "overwrite"))
                assertEquals(ToolErrorCode.POLICY_DENIED, editErrorCode(workspace, "readonly.txt", "locked", "unlocked"))
                assertEquals("outside-secret", Files.readString(outsideFile))

                if (isWindows()) {
                    val rootDrive = workspace.rootPath.root.toString().substring(0, 1).uppercase(Locale.ROOT)
                    val alternateDrive = if (rootDrive == "Z") "Y" else "Z"
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "$alternateDrive:\\outside\\x.txt", "x"))
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "$alternateDrive:x.txt", "x"))
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "\\outside\\x.txt", "x"))

                    val escapeJunction = workspaceDir.resolve("escape-junction")
                    createWindowsJunction(escapeJunction, outsideDir)
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "escape-junction/secret.txt", "pwned"))
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "escape-junction/new.txt", "pwned"))
                    assertEquals(ToolErrorCode.POLICY_DENIED, editErrorCode(workspace, "escape-junction/secret.txt", "outside", "pwned"))

                    val tempOutside = Files.createDirectories(root.resolve("temp-outside"))
                    val danglingJunction = workspaceDir.resolve("dangling-junction")
                    createWindowsJunction(danglingJunction, tempOutside)
                    Files.delete(tempOutside)
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "dangling-junction/x.txt", "x"))

                    val internalJunction = workspaceDir.resolve("internal-junction")
                    createWindowsJunction(internalJunction, subDir)
                    val editViaJunction = executeSingleTool(
                        EditTool(workspace),
                        "edit",
                        buildJsonObject {
                            put("path", "internal-junction/inside.txt")
                            put("oldText", "inside-initial")
                            put("newText", "inside-junction-updated")
                        },
                    )
                    assertNull(editViaJunction.failure)
                    assertEquals("inside-junction-updated\n", Files.readString(subDir.resolve("inside.txt")))
                }

                val escapeLink = workspaceDir.resolve("escape-link.txt")
                if (tryCreateSymbolicLink(escapeLink, outsideFile)) {
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "escape-link.txt", "pwned"))
                    assertEquals(ToolErrorCode.POLICY_DENIED, editErrorCode(workspace, "escape-link.txt", "outside", "pwned"))

                    val brokenInternal = workspaceDir.resolve("broken-internal.txt")
                    assertTrue(tryCreateSymbolicLink(brokenInternal, subDir.resolve("does-not-exist.txt")))
                    assertEquals(ToolErrorCode.POLICY_DENIED, writeErrorCode(workspace, "broken-internal.txt", "x"))

                    val internalLink = workspaceDir.resolve("internal-link.txt")
                    assertTrue(tryCreateSymbolicLink(internalLink, subDir.resolve("inside.txt")))
                    val writeViaInternalLink = executeSingleTool(
                        WriteTool(workspace),
                        "write",
                        buildJsonObject {
                            put("path", "internal-link.txt")
                            put("content", "via-symlink\n")
                        },
                    )
                    assertNull(writeViaInternalLink.failure)
                    assertTrue(Files.isSymbolicLink(internalLink))
                    assertEquals("via-symlink\n", Files.readString(subDir.resolve("inside.txt")))
                }
            } finally {
                readonlyFile.toFile().setWritable(true)
            }
            assertNoTempFiles(workspaceDir)
        }
    }

    @Test
    fun serializesConcurrentModificationsAndDetectsExternalConflictsAndCancellation() = runBlocking {
        withTempDir("pi-tools-concurrency") { root ->
            val workspaceDir = Files.createDirectories(root.resolve("ws"))
            val subDir = Files.createDirectories(workspaceDir.resolve("sub"))
            val shared = workspaceDir.resolve("shared.txt")
            val slots = (1..8).joinToString("\n", postfix = "\n") { "slot-$it=pending" }
            Files.writeString(shared, slots)

            val workspace = JvmWorkspace(workspaceDir, allowWrite = true)
            val editTool = EditTool(workspace)

            val aliases = buildList {
                add("shared.txt")
                add("sub/../shared.txt")
                if (isWindows()) add("SHARED.txt")
                val internalLink = workspaceDir.resolve("shared-link.txt")
                if (tryCreateSymbolicLink(internalLink, shared)) {
                    add("shared-link.txt")
                }
                if (isWindows()) {
                    val internalJunction = workspaceDir.resolve("ws-junction")
                    createWindowsJunction(internalJunction, workspaceDir)
                    add("ws-junction/shared.txt")
                }
            }

            // Launch 8 concurrent edits using different path aliases to the same canonical file.
            coroutineScope {
                val results = (1..8).map { idx ->
                    async(Dispatchers.Default) {
                        val pathAlias = aliases[(idx - 1) % aliases.size]
                        executeSingleTool(
                            editTool,
                            "edit",
                            buildJsonObject {
                                put("path", pathAlias)
                                put("oldText", "slot-$idx=pending")
                                put("newText", "slot-$idx=done")
                            },
                        )
                    }
                }.awaitAll()
                assertTrue(results.all { it.failure == null }, "Unexpected edit failures: $results")
            }

            val expectedAfterConcurrent = (1..8).joinToString("\n", postfix = "\n") { "slot-$it=done" }
            assertEquals(expectedAfterConcurrent, Files.readString(shared))

            // Same-length external modification between edit read and commit returns FILE_CONFLICT.
            val conflictFile = workspaceDir.resolve("conflict.txt")
            Files.writeString(conflictFile, "value=1111\n")
            workspace.beforeCommitHook = { target ->
                if (target.fileName.toString() == "conflict.txt") {
                    Files.writeString(target, "value=2222\n")
                }
            }
            val editConflict = executeSingleTool(
                editTool,
                "edit",
                buildJsonObject {
                    put("path", "conflict.txt")
                    put("oldText", "value=1111")
                    put("newText", "value=3333")
                },
            )
            assertEquals(ToolErrorCode.FILE_CONFLICT, Json.decodeFromJsonElement<EditToolDetails>(editConflict.details!!).errorCode)
            assertEquals(ToolFailure.Kind.EXECUTION, editConflict.failure?.kind)
            assertEquals("value=2222\n", Files.readString(conflictFile))

            // External creation of a brand-new file before write commit returns FILE_CONFLICT.
            workspace.beforeCommitHook = { target ->
                if (target.fileName.toString() == "race-new.txt") {
                    Files.writeString(target, "external-owner\n")
                }
            }
            val writeCreateConflict = executeSingleTool(
                WriteTool(workspace),
                "write",
                buildJsonObject {
                    put("path", "race-new.txt")
                    put("content", "agent-write\n")
                },
            )
            assertEquals(ToolErrorCode.FILE_CONFLICT, Json.decodeFromJsonElement<WriteToolDetails>(writeCreateConflict.details!!).errorCode)
            assertEquals("external-owner\n", Files.readString(workspaceDir.resolve("race-new.txt")))

            // External overwrite of an existing file before write commit returns FILE_CONFLICT.
            val existingRace = workspaceDir.resolve("race-existing.txt")
            Files.writeString(existingRace, "v1\n")
            workspace.beforeCommitHook = { target ->
                if (target.fileName.toString() == "race-existing.txt") {
                    Files.writeString(target, "v2\n")
                }
            }
            val writeOverwriteConflict = executeSingleTool(
                WriteTool(workspace),
                "write",
                buildJsonObject {
                    put("path", "race-existing.txt")
                    put("content", "v3\n")
                },
            )
            assertEquals(ToolErrorCode.FILE_CONFLICT, Json.decodeFromJsonElement<WriteToolDetails>(writeOverwriteConflict.details!!).errorCode)
            assertEquals("v2\n", Files.readString(existingRace))

            // Cancellation during staged write cleans up temporary files and releases path lock.
            val hookEntered = CompletableDeferred<Unit>()
            workspace.beforeCommitHook = { target ->
                if (target.fileName.toString() == "cancel.txt") {
                    hookEntered.complete(Unit)
                    awaitCancellation()
                }
            }
            val provider = ModelProvider {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(
                                ContentBlock.ToolCall(
                                    "call-cancel",
                                    "write",
                                    buildJsonObject {
                                        put("path", "cancel.txt")
                                        put("content", "never-committed\n")
                                    },
                                ),
                            ),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            }
            val runner = AgentRunner(this, provider, ModelId("test", "model"), workspace.registry())
            val run = assertIs<PromptResult.Accepted>(runner.prompt("cancel staged write")).run
            hookEntered.await()
            val cancelledResult = assertNotNull(runner.abortAndJoin(run.id))
            assertEquals(RunStopReason.Cancelled, cancelledResult.reason)
            assertFalse(Files.exists(workspaceDir.resolve("cancel.txt")))

            // Lock was released cleanly on cancellation, so a subsequent write to the same path succeeds.
            workspace.beforeCommitHook = {}
            val afterCancel = executeSingleTool(
                WriteTool(workspace),
                "write",
                buildJsonObject {
                    put("path", "cancel.txt")
                    put("content", "committed-after-cancel\n")
                },
            )
            assertNull(afterCancel.failure)
            assertEquals("committed-after-cancel\n", Files.readString(workspaceDir.resolve("cancel.txt")))
            assertNoTempFiles(workspaceDir)
            assertTrue(subDir.toFile().isDirectory)
        }
    }

    @Test
    fun removesStagedFileWhenCancellationDiscardsTheIoResult() = runBlocking {
        withTempDir("pi-tools-write-handoff") { root ->
            val workspace = JvmWorkspace(root, allowWrite = true)
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    val staged = Files.newDirectoryStream(root, ".kmp-pi-*.tmp").use { it.iterator().hasNext() }
                    if (staged) context[Job]?.cancel()
                    Dispatchers.Default.dispatch(context, block)
                }
            }

            val write = async(dispatcher) { workspace.writeFile("cancel.txt", "uncommitted") }
            write.join()
            assertTrue(write.isCancelled)
            assertFalse(Files.exists(root.resolve("cancel.txt")))
            assertNoTempFiles(root)
        }
    }

    private suspend fun writeErrorCode(workspace: JvmWorkspace, path: String, content: String): ToolErrorCode? {
        val result = coroutineScope {
            executeSingleTool(
                WriteTool(workspace),
                "write",
                buildJsonObject {
                    put("path", path)
                    put("content", content)
                },
            )
        }
        return Json.decodeFromJsonElement<WriteToolDetails>(result.details!!).errorCode
    }

    private suspend fun editErrorCode(
        workspace: JvmWorkspace,
        path: String,
        oldText: String,
        newText: String,
    ): ToolErrorCode? {
        val result = coroutineScope {
            executeSingleTool(
                EditTool(workspace),
                "edit",
                buildJsonObject {
                    put("path", path)
                    put("oldText", oldText)
                    put("newText", newText)
                },
            )
        }
        return Json.decodeFromJsonElement<EditToolDetails>(result.details!!).errorCode
    }

    private suspend fun CoroutineScope.executeSingleTool(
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

    private fun assertNoTempFiles(workspaceDir: Path) {
        val leftovers = mutableListOf<Path>()
        fun scan(dir: Path) {
            Files.list(dir).use { entries ->
                entries.forEach { entry ->
                    val attrs = Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther) {
                        scan(entry)
                    } else if (attrs.isRegularFile) {
                        val name = entry.fileName.toString()
                        if (name.startsWith(".kmp-pi-") && name.endsWith(".tmp")) {
                            leftovers.add(entry)
                        }
                    }
                }
            }
        }
        scan(workspaceDir)
        assertTrue(leftovers.isEmpty(), "Found leftover temporary files: $leftovers")
    }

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
