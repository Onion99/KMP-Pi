package pi.tools

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

class ShellToolTest {
    @Test
    fun truncateTailRespectsLineAndByteBudgetsAndPartialLastLine() {
        val empty = truncateTail("", maxLines = 10, maxBytes = 100)
        assertFalse(empty.truncated)
        assertNull(empty.truncatedBy)
        assertEquals(0, empty.totalLines)
        assertEquals(0, empty.totalBytes)
        assertEquals("", empty.content)

        val exact = truncateTail("alpha\nbeta\n", maxLines = 2, maxBytes = 11)
        assertFalse(exact.truncated)
        assertNull(exact.truncatedBy)
        assertEquals("alpha\nbeta\n", exact.content)
        assertEquals(2, exact.totalLines)
        assertEquals(2, exact.outputLines)

        val byLines = truncateTail("one\ntwo\nthree\n", maxLines = 2, maxBytes = 100)
        assertTrue(byLines.truncated)
        assertEquals(TruncatedBy.LINES, byLines.truncatedBy)
        assertEquals("two\nthree", byLines.content)
        assertEquals(3, byLines.totalLines)
        assertEquals(2, byLines.outputLines)
        assertFalse(byLines.lastLinePartial)

        val byBytes = truncateTail("第一行\n界界\n尾", maxLines = 10, maxBytes = 11)
        assertTrue(byBytes.truncated)
        assertEquals(TruncatedBy.BYTES, byBytes.truncatedBy)
        assertEquals("界界\n尾", byBytes.content)
        assertEquals(2, byBytes.outputLines)
        assertEquals(10, byBytes.outputBytes)
        assertFalse(byBytes.lastLinePartial)

        val trailingNewlineOverBudget = truncateTail("one\ntwo\n", maxLines = 2, maxBytes = 7)
        assertTrue(trailingNewlineOverBudget.truncated)
        assertEquals(TruncatedBy.BYTES, trailingNewlineOverBudget.truncatedBy)
        assertEquals("one\ntwo", trailingNewlineOverBudget.content)
        assertEquals(2, trailingNewlineOverBudget.outputLines)
        assertEquals(7, trailingNewlineOverBudget.outputBytes)

        val overlongLastLine = truncateTail("first\n你好abcdef", maxLines = 10, maxBytes = 7)
        assertTrue(overlongLastLine.truncated)
        assertTrue(overlongLastLine.lastLinePartial)
        assertEquals(TruncatedBy.BYTES, overlongLastLine.truncatedBy)
        assertEquals("abcdef", overlongLastLine.content)
        assertEquals(1, overlongLastLine.outputLines)
        assertEquals(6, overlongLastLine.outputBytes)

        val singleHugeEmoji = truncateTail("😀", maxLines = 10, maxBytes = 2)
        assertTrue(singleHugeEmoji.truncated)
        assertTrue(singleHugeEmoji.lastLinePartial)
        assertEquals("", singleHugeEmoji.content)
        assertEquals(0, singleHugeEmoji.outputLines)
        assertEquals(0, singleHugeEmoji.outputBytes)
    }

    @Test
    fun rollingOutputBufferNormalizesSplitCrlfAndBoundsMemory() {
        val buffer = RollingOutputBuffer(maxBufferedBytes = 32)
        assertEquals("alpha", buffer.append("alpha\r"))
        assertEquals("\nbeta\rgamma", buffer.append("\nbeta\rgamma\r"))
        val snapshot = buffer.finish()
        assertEquals(2, snapshot.totalLines)
        assertFalse(snapshot.captureTruncated)
        assertEquals("alpha\nbeta\rgamma\r", snapshot.text)

        val bounded = RollingOutputBuffer(maxBufferedBytes = 10)
        bounded.append("123456\n")
        bounded.append("abcdef\n")
        bounded.append("你好xyz")
        val boundedSnapshot = bounded.finish()
        assertTrue(boundedSnapshot.captureTruncated)
        assertEquals(3, boundedSnapshot.totalLines)
        assertEquals("\n你好xyz", boundedSnapshot.text)
        val sameOutput = RollingOutputBuffer(maxBufferedBytes = 10)
        sameOutput.append("123456\nabcdef\n你好xyz")
        assertEquals(boundedSnapshot, sameOutput.finish())

        val singleOversizedChunk = RollingOutputBuffer(maxBufferedBytes = 10)
        singleOversizedChunk.append("你好abcdef")
        val oversizedSnapshot = singleOversizedChunk.finish()
        assertTrue(oversizedSnapshot.captureTruncated)
        assertEquals(1, oversizedSnapshot.totalLines)
        assertTrue(oversizedSnapshot.text.encodeToByteArray().size <= 10)
        assertEquals("好abcdef", oversizedSnapshot.text)
    }

    @Test
    fun bashAndPowerShellToolsValidateParametersAndSchemas() {
        val dummy = WorkspaceProcessOperations { _, _, _, _ -> error("unused") }
        val bash = BashTool(dummy)
        val powerShell = PowerShellTool(dummy)

        assertEquals("bash", bash.definition.name)
        assertEquals("powershell", powerShell.definition.name)
        for (tool in listOf(bash, powerShell)) {
            val params = tool.definition.parameters
            assertEquals(listOf("command"), params.getValue("required").jsonArray.map { it.jsonPrimitive.content })
            assertEquals("false", params.getValue("additionalProperties").jsonPrimitive.content)
            val timeoutSchema = params.getValue("properties").jsonObject.getValue("timeout").jsonObject
            assertEquals(
                listOf("number", "null"),
                timeoutSchema.getValue("type").jsonArray.map { it.jsonPrimitive.content },
            )

            assertNotNull(tool.validate(buildJsonObject {}))
            assertNotNull(tool.validate(buildJsonObject { put("command", "   ") }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo\u0000hi") }))
            assertNotNull(tool.validate(buildJsonObject { put("command", 123) }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("extra", true) }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", 0) }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", -5) }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", "5") }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", true) }))
            assertNotNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", 90_000) }))

            assertNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", JsonNull) }))
            assertNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", 0.5) }))
            assertNull(tool.validate(buildJsonObject { put("command", "echo hi"); put("timeout", 30) }))
        }

        assertFailsWith<IllegalArgumentException> { BashTool(dummy, maxLines = 0) }
        assertFailsWith<IllegalArgumentException> { BashTool(dummy, maxBytes = 0) }
        assertFailsWith<IllegalArgumentException> { BashTool(dummy, defaultTimeoutSeconds = 0.0) }
        assertFailsWith<IllegalArgumentException> { BashTool(dummy, defaultTimeoutSeconds = Double.NaN) }
    }

    @Test
    fun streamsProgressFormatsNonZeroExitTimeoutsAndTruncatedOutputs() = runTest {
        val noOutputOps = WorkspaceProcessOperations { shell, command, timeout, _ ->
            assertEquals(ShellKind.BASH, shell)
            assertEquals("true", command)
            assertEquals(12.0, timeout)
            ProcessExecutionResult.Completed(exitCode = 0, output = "", totalOutputLines = 0, totalOutputBytes = 0)
        }
        val noOutputResult = runSingleTool(
            BashTool(noOutputOps, defaultTimeoutSeconds = 12.0),
            "bash",
            buildJsonObject { put("command", "true") },
        )
        assertNull(noOutputResult.failure)
        assertEquals("(no output)", noOutputResult.content.single().text)
        val okDetails = decodeShellDetails(noOutputResult)
        assertEquals(ShellKind.BASH, okDetails.shell)
        assertEquals(0, okDetails.exitCode)

        val failingOps = WorkspaceProcessOperations { _, _, _, onOutput ->
            onOutput("step 1\r")
            onOutput("\nstep 2\nstep 3\nerror line\n")
            ProcessExecutionResult.Completed(
                exitCode = 7,
                output = "step 1\nstep 2\nstep 3\nerror line\n",
                totalOutputLines = 4,
                totalOutputBytes = 32,
            )
        }
        val failingEvents = collectToolEvents(
            BashTool(failingOps, maxLines = 2, maxBytes = 1024),
            "bash",
            buildJsonObject { put("command", "build") },
        )
        val updates = failingEvents.filterIsInstance<AgentEvent.ToolUpdated>()
        assertEquals(listOf("step 1", "step 3\nerror line"), updates.map { it.progress.content.single().text })
        val endedFail = failingEvents.filterIsInstance<AgentEvent.ToolEnded>().single().result
        assertEquals(ToolFailure.Kind.EXECUTION, endedFail.failure?.kind)
        assertEquals("Command exited with code 7", endedFail.failure?.message)
        assertEquals(
            "step 3\nerror line\n\n[Showing lines 3-4 of 4 (2 line limit).]\n\nCommand exited with code 7",
            endedFail.content.single().text,
        )
        val failDetails = Json.decodeFromJsonElement<ShellToolDetails>(endedFail.details!!)
        assertEquals(7, failDetails.exitCode)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, failDetails.errorCode)
        assertEquals(TruncatedBy.LINES, failDetails.truncation?.truncatedBy)

        val timeoutOps = WorkspaceProcessOperations { shell, _, timeout, _ ->
            assertEquals(ShellKind.POWERSHELL, shell)
            assertEquals(1.5, timeout)
            ProcessExecutionResult.TimedOut(
                timeoutSeconds = 1.5,
                output = "partial line",
                totalOutputLines = 1,
                totalOutputBytes = 12,
            )
        }
        val timedOutResult = runSingleTool(
            PowerShellTool(timeoutOps),
            "powershell",
            buildJsonObject {
                put("command", "Start-Sleep 10")
                put("timeout", 1.5)
            },
        )
        assertEquals(ToolFailure.Kind.EXECUTION, timedOutResult.failure?.kind)
        assertEquals("Command timed out after 1.5 seconds", timedOutResult.failure?.message)
        assertEquals(
            "partial line\n\nCommand timed out after 1.5 seconds",
            timedOutResult.content.single().text,
        )
        val timeoutDetails = decodeShellDetails(timedOutResult)
        assertEquals(true, timeoutDetails.timedOut)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, timeoutDetails.errorCode)

        val captureTruncatedOps = WorkspaceProcessOperations { _, _, _, _ ->
            ProcessExecutionResult.Completed(
                exitCode = 0,
                output = "line-99\nline-100\n",
                totalOutputLines = 100,
                totalOutputBytes = 900,
                captureTruncated = true,
            )
        }
        val captureResult = runSingleTool(
            BashTool(captureTruncatedOps, maxLines = 200, maxBytes = 4096),
            "bash",
            buildJsonObject { put("command", "seq 100") },
        )
        assertNull(captureResult.failure)
        assertEquals(
            "line-99\nline-100\n\n[Showing lines 99-100 of 100 (output capture limit).]",
            captureResult.content.single().text,
        )
        val captureDetails = decodeShellDetails(captureResult)
        assertEquals(true, captureDetails.captureTruncated)
        assertEquals(100, captureDetails.truncation?.totalLines)
        assertEquals(900, captureDetails.truncation?.totalBytes)
    }

    @Test
    fun propagatesCancellationAndHonorsWorkspaceToolsRegistration() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancellingOps = WorkspaceProcessOperations { _, _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        val registry = WorkspaceTools.registry(
            readOperations = WorkspaceReadOperations { error("unused") },
            processOperations = cancellingOps,
            shellKind = ShellKind.POWERSHELL,
            defaultProcessTimeoutSeconds = 5.0,
        )
        assertEquals(listOf("read", "powershell"), registry.definitions.map { it.name })

        val runner = AgentRunner(
            scope = this,
            provider = ModelProvider {
                flowOf(
                    ModelEvent.Finished(
                        Message.Assistant(
                            listOf(
                                ContentBlock.ToolCall(
                                    id = "sh-cancel",
                                    name = "powershell",
                                    arguments = buildJsonObject { put("command", "Start-Sleep 30") },
                                ),
                            ),
                            StopReason.ToolUse,
                        ),
                    ),
                )
            },
            model = testModel,
            tools = registry,
        )

        val accepted = assertIs<PromptResult.Accepted>(runner.prompt("Run sleeping command"))
        started.await()
        val result = assertNotNull(runner.abortAndJoin(accepted.run.id))
        assertEquals(RunStopReason.Cancelled, result.reason)
        val toolResult = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals(ToolFailure.Kind.CANCELLED, toolResult.failure?.kind)
    }

    private suspend fun CoroutineScope.collectToolEvents(
        tool: ShellTool,
        toolName: String,
        arguments: JsonObject,
    ): List<AgentEvent> {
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
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))
        val accepted = assertIs<PromptResult.Accepted>(runner.prompt("run"))
        return accepted.run.events.toList()
    }

    private suspend fun CoroutineScope.runSingleTool(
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
        val runner = AgentRunner(this, provider, testModel, ToolRegistry(listOf(tool)))
        val accepted = assertIs<PromptResult.Accepted>(runner.prompt("run"))
        assertEquals(RunStopReason.Completed, accepted.run.awaitResult().reason)
        return requireNotNull(captured)
    }

    private fun decodeShellDetails(result: Message.ToolResult): ShellToolDetails =
        Json.decodeFromJsonElement(requireNotNull(result.details))

    private companion object {
        val testModel = ModelId("synthetic", "shell-test")
    }
}
