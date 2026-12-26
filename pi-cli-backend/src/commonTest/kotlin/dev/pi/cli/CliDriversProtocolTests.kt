package dev.pi.cli

import dev.pi.agent.AgentEvent
import dev.pi.agent.AgentMessage
import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.toAgentMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.UserMessage
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.cli.config.CliProtocolMode
import dev.pi.cli.config.SingleCliBackendConfig
import dev.pi.cli.driver.AgyCliDriver
import dev.pi.cli.driver.ClaudeStreamJsonDriver
import dev.pi.cli.driver.CliApprovalDecision
import dev.pi.cli.driver.CliApprovalHandler
import dev.pi.cli.driver.CliMcpServerSpec
import dev.pi.cli.driver.CliTurnRequest
import dev.pi.cli.driver.CodexAppServerDriver
import dev.pi.cli.process.CliProcessPool
import dev.pi.cli.process.CommandCaptureResult
import dev.pi.cli.process.LineProcessFactory
import dev.pi.cli.process.OneShotCommandRunner
import dev.pi.cli.session.CliSessionBinding
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliDriversProtocolTests {

    @Test
    fun codexAppServerReplaysSchemaV2ApprovalsReviewerForkAndFallback() = runTest {
        val pool = CliProcessPool()
        val seenRequests = mutableListOf<String>()
        var approvalPrompted = false

        val driver = CodexAppServerDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        seenRequests += line
                        val obj = PiAiJson.parseToJsonElement(line).jsonObject
                        assertNull(obj["jsonrpc"], "Codex app-server wire format omits jsonrpc")
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "thread/fork" -> {
                                val params = obj["params"]!!.jsonObject
                                assertEquals("turn-9", params["lastTurnId"]?.jsonPrimitive?.contentOrNull)
                                assertEquals("user", params["approvalsReviewer"]?.jsonPrimitive?.contentOrNull)
                                assertEquals("workspace-write", params["sandbox"]?.jsonPrimitive?.contentOrNull)
                                emitStdout("""{"id":$id,"result":{"thread":{"id":"th-forked"}}}""")
                            }
                            "turn/start" -> {
                                val params = obj["params"]!!.jsonObject
                                assertEquals("workspaceWrite", params["sandboxPolicy"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                                assertEquals("user", params["approvalsReviewer"]?.jsonPrimitive?.contentOrNull)
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-10"}}}""")
                                emitStdout("""{"method":"turn/started","params":{"threadId":"th-forked","turn":{"id":"turn-10"}}}""")
                                emitStdout("""{"method":"item/reasoning/summaryTextDelta","params":{"delta":"Planning..."}}""")
                                emitStdout("""{"method":"item/started","params":{"item":{"id":"cmd-1","type":"commandExecution","command":"echo hi"}}}""")
                                emitStdout("""{"id":"ap-1","method":"item/commandExecution/requestApproval","params":{"itemId":"cmd-1","command":"echo hi","reason":"Run echo"}}""")
                            }
                            else -> {
                                if (id == "ap-1") {
                                    assertEquals("accept", obj["result"]!!.jsonObject["decision"]!!.jsonPrimitive.content)
                                    emitStdout("""{"method":"item/commandExecution/outputDelta","params":{"itemId":"cmd-1","delta":"hi\n"}}""")
                                    emitStdout("""{"method":"item/completed","params":{"item":{"id":"cmd-1","type":"commandExecution","status":"completed","exitCode":0,"aggregatedOutput":"hi\n"}}}""")
                                    emitStdout("""{"method":"item/agentMessage/delta","params":{"delta":"Done!"}}""")
                                    emitStdout("""{"method":"thread/tokenUsage/updated","params":{"threadId":"th-forked","turnId":"turn-10","tokenUsage":{"last":{"inputTokens":100,"cachedInputTokens":40,"cacheWriteInputTokens":5,"outputTokens":20,"reasoningOutputTokens":8,"totalTokens":120},"total":{"inputTokens":100,"cachedInputTokens":40,"cacheWriteInputTokens":5,"outputTokens":20,"reasoningOutputTokens":8,"totalTokens":120}}}}""")
                                    emitStdout("""{"method":"turn/completed","params":{"threadId":"th-forked","turn":{"id":"turn-10","status":"completed"}}}""")
                                }
                            }
                        }
                    },
                )
            },
        )

        val events = mutableListOf<AgentEvent>()
        val model = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        val promptMsg = UserMessage("Say hi", timestamp = 1L).toAgentMessage()
        val outcome = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(promptMsg),
                promptText = "Say hi",
                forkFromBinding = CliSessionBinding(
                    providerId = KnownProvider.CODEX_CLI,
                    protocol = "codex-app-server",
                    remoteSessionId = "th-orig",
                    lastTurnId = "turn-9",
                    syncedLeafEntryId = "leaf-9",
                    cwd = "/repo",
                    modelId = "default",
                ),
                permissionPolicy = CliPermissionPolicy.ASK,
                approvalHandler = CliApprovalHandler {
                    approvalPrompted = true
                    CliApprovalDecision.AllowOnce()
                },
            ),
            emit = { events += it },
            onLiveSteerSink = {},
        )

        assertTrue(approvalPrompted)
        assertEquals("th-forked", outcome.remoteSessionId)
        assertEquals("turn-10", outcome.lastTurnId)
        assertTrue(events.any { it is AgentEvent.ToolExecutionStart && it.toolName == "bash" })
        assertTrue(events.any { it is AgentEvent.ToolExecutionEnd && !it.isError })
        val finalAsst = outcome.messages.lastOrNull { it.role == "assistant" }?.asAssistantOrNull()
        assertNotNull(finalAsst)
        assertEquals("Done!", finalAsst.textContent())
        assertEquals(100L, finalAsst.usage.input)
        assertEquals(40L, finalAsst.usage.cacheRead)
        assertEquals(5L, finalAsst.usage.cacheWrite)

        // Fallback exec --json test
        val execDriver = CodexAppServerDriver(
            processPool = CliProcessPool(),
            processFactory = LineProcessFactory { opts ->
                assertTrue("exec" in opts.args && "--json" in opts.args)
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = {
                        emitStdout("""{"type":"thread.started","thread_id":"th-exec-1"}""")
                        emitStdout("""{"type":"item.completed","item":{"id":"m1","type":"agent_message","text":"Fallback reply"}}""")
                        emitStdout("""{"type":"turn.completed","usage":{"input_tokens":12,"cached_input_tokens":2,"output_tokens":7}}""")
                        finish(0)
                    },
                )
            },
        )
        val fbOutcome = execDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.MEDIUM,
                initialPrompts = listOf(promptMsg),
                promptText = "Fallback",
                backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.FALLBACK),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals("th-exec-1", fbOutcome.remoteSessionId)
        assertEquals("codex-exec-json", fbOutcome.protocol)
        assertEquals("Fallback reply", fbOutcome.messages.last().asAssistantOrNull()?.textContent())
        pool.closeAll()
    }

    @Test
    fun claudeStreamJsonHandlesBidirectionalControlProtocolNestedApprovalAndSetModel() = runTest {
        val pool = CliProcessPool()
        val capturedArgs = mutableListOf<List<String>>()
        val capturedControlResponses = mutableListOf<String>()

        val driver = ClaudeStreamJsonDriver(
            processPool = pool,
            processFactory = LineProcessFactory { opts ->
                capturedArgs += opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PiAiJson.parseToJsonElement(line).jsonObject
                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "user" -> {
                                emitStdout("""{"type":"system","subtype":"init","session_id":"claude-s1","model":"claude-opus-4-6"}""")
                                emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"Thinking..."}}}""")
                                emitStdout("""{"type":"control_request","request_id":"req-tool-1","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{"command":"pwd"}}}""")
                            }
                            "control_response" -> {
                                capturedControlResponses += line
                                val outerResp = obj["response"]!!.jsonObject
                                assertEquals("success", outerResp["subtype"]!!.jsonPrimitive.content)
                                assertEquals("req-tool-1", outerResp["request_id"]!!.jsonPrimitive.content)
                                assertEquals("allow", outerResp["response"]!!.jsonObject["behavior"]!!.jsonPrimitive.content)
                                emitStdout("""{"type":"assistant","message":{"model":"claude-opus-4-6","content":[{"type":"tool_use","id":"tu-1","name":"Bash","input":{"command":"pwd"}}]}}""")
                                emitStdout("""{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tu-1","content":"/repo","is_error":false}]}}""")
                                emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"Workspace is /repo."}}}""")
                                emitStdout("""{"type":"result","subtype":"success","session_id":"claude-s1","is_error":false,"usage":{"input_tokens":50,"output_tokens":15,"cache_read_input_tokens":10,"cache_creation_input_tokens":4}}""")
                            }
                        }
                    },
                )
            },
        )

        val events = mutableListOf<AgentEvent>()
        val model = Model("default", "Claude CLI", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "", reasoning = true)
        val outcome = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Where am I?", timestamp = 1L).toAgentMessage()),
                promptText = "Where am I?",
                permissionPolicy = CliPermissionPolicy.ASK,
                approvalHandler = CliApprovalHandler { CliApprovalDecision.AllowOnce() },
            ),
            emit = { events += it },
            onLiveSteerSink = {},
        )

        assertTrue("--permission-prompt-tool" in capturedArgs.first())
        assertTrue("stdio" in capturedArgs.first())
        assertEquals(1, capturedControlResponses.size)
        assertEquals("claude-s1", outcome.remoteSessionId)
        assertEquals("claude-opus-4-6", outcome.resolvedModel)
        val finalAsst = outcome.messages.last().asAssistantOrNull()!!
        assertEquals("Workspace is /repo.", finalAsst.textContent())
        assertEquals("claude-opus-4-6", finalAsst.responseModel)
        assertEquals(50L, finalAsst.usage.input)
        assertEquals(10L, finalAsst.usage.cacheRead)
        assertTrue(events.any { it is AgentEvent.ToolExecutionStart && it.toolName == "bash" })
        pool.closeAll()
    }

    @Test
    fun agyAcpDriverHandlesStandardAcpPermissionAutoSandboxAndModelsDiscovery() = runTest {
        val pool = CliProcessPool()
        val seenArgs = mutableListOf<List<String>>()
        var permissionApproved = false
        var promptReqId: String? = null

        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                seenArgs += opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PiAiJson.parseToJsonElement(line).jsonObject
                        assertEquals("2.0", obj["jsonrpc"]?.jsonPrimitive?.contentOrNull)
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""")
                            "session/new" -> {
                                val mcpArr = obj["params"]!!.jsonObject["mcpServers"]!!
                                assertTrue(mcpArr.toString().contains("docs"))
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-sess-1"}}""")
                            }
                            "session/set_model" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            "session/prompt" -> {
                                promptReqId = id
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Inspecting..."}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call","toolCallId":"tc-1","title":"Run tests","kind":"execute","rawInput":{"command":"pitest"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":"perm-1","method":"session/request_permission","params":{"toolCall":{"toolCallId":"tc-1","title":"Run tests","kind":"execute"},"options":[{"optionId":"opt-allow","name":"Allow once","kind":"allow_once"},{"optionId":"opt-deny","name":"Reject","kind":"reject_once"}]}}""")
                            }
                            else -> {
                                if (id == "perm-1") {
                                    val outcomeObj = obj["result"]!!.jsonObject["outcome"]!!.jsonObject
                                    assertEquals("opt-allow", outcomeObj["optionId"]!!.jsonPrimitive.content)
                                    permissionApproved = true
                                    emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call_update","toolCallId":"tc-1","status":"completed","output":"ALL PASS"}}}""")
                                    emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Tests passed."}}}}""")
                                    emitStdout("""{"jsonrpc":"2.0","id":$promptReqId,"result":{"stopReason":"end_turn"}}""")
                                }
                            }
                        }
                    },
                )
            },
            commandRunner = OneShotCommandRunner { _, args, _, _, _, _ ->
                if (args == listOf("models")) {
                    CommandCaptureResult(
                        0,
                        "gemini-4-neon-xhigh\tGemini Neon (XHigh)\nclaude-opus-5-5-high\tClaude Opus 5.5 (High)\n",
                        "",
                    )
                } else {
                    CommandCaptureResult(0, "1.6.4", "")
                }
            },
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
        )

        val discovered = driver.discoverModels(SingleCliBackendConfig())
        assertEquals(2, discovered.size)
        assertEquals("gemini-4-neon-xhigh", discovered[0].id)
        assertEquals(1_048_576, discovered[0].contextWindow)
        assertEquals("xhigh", discovered[0].thinkingLevelMap?.get(ThinkingLevel.XHIGH))
        assertEquals(200_000, discovered[1].contextWindow)

        val model = Model("gemini-4-neon-high", "Gemini Neon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val outcome = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Run tests", timestamp = 1L).toAgentMessage()),
                promptText = "Run tests",
                permissionPolicy = CliPermissionPolicy.ASK,
                mcpMode = dev.pi.cli.config.CliMcpMode.MERGE_PI,
                forwardedMcpServers = listOf(CliMcpServerSpec("docs", "http", url = "https://docs.example.com/mcp")),
                approvalHandler = CliApprovalHandler { CliApprovalDecision.AllowOnce() },
            ),
            emit = {},
            onLiveSteerSink = {},
        )

        assertTrue(permissionApproved)
        assertEquals("agy-sess-1", outcome.remoteSessionId)
        assertEquals("Tests passed.", outcome.messages.last().asAssistantOrNull()?.textContent())
        assertFalse("--dangerously-skip-permissions" in seenArgs.first())

        // Verify AUTO policy keeps --sandbox alongside --dangerously-skip-permissions
        val autoPool = CliProcessPool()
        val autoArgs = mutableListOf<List<String>>()
        val autoDriver = AgyCliDriver(
            processPool = autoPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                autoArgs += opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PiAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""")
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"s2","models":{"currentModelId":"gemini-4-neon-high"}}}""")
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s2","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"OK"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","usage":{"inputTokens":120,"outputTokens":18,"thoughtTokens":7,"totalTokens":138}}}""")
                            }
                        }
                    },
                )
            },
        )
        val autoOut = autoDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = Model("default", "AGY", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, ""),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("hi", timestamp = 1L).toAgentMessage()),
                promptText = "hi",
                permissionPolicy = CliPermissionPolicy.AUTO,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue("--sandbox" in autoArgs.first())
        assertTrue("--dangerously-skip-permissions" in autoArgs.first())
        val autoAsst = autoOut.messages.last().asAssistantOrNull()!!
        assertEquals("gemini-4-neon-high", autoAsst.responseModel)
        assertEquals(120L, autoAsst.usage.input)
        assertEquals(18L, autoAsst.usage.output)
        assertEquals(7L, autoAsst.usage.reasoning)
        pool.closeAll()
        autoPool.closeAll()
    }
}
