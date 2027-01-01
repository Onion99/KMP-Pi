package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentMessage
import dev.pik.agent.AgentTurnRequest
import dev.pik.agent.AgentContext
import dev.pik.agent.AgentLoopConfig
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelRegistry
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.model.availableThinkingLevels
import dev.pik.cli.config.CliBackendsSettings
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AcpCliDriver
import dev.pik.cli.driver.AgyCliDriver
import dev.pik.cli.driver.ClaudeStreamJsonDriver
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalHandler
import dev.pik.cli.driver.CliDriver
import dev.pik.cli.driver.CliMcpServerSpec
import dev.pik.cli.driver.CliProbeStatus
import dev.pik.cli.driver.CliAvailabilityState
import dev.pik.cli.driver.CliSessionExpiredException
import dev.pik.cli.driver.CliTurnOutcome
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.CommandCaptureResult
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.process.OneShotCommandRunner
import dev.pik.cli.session.CliBackendRegistry
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSessionBindingStore
import dev.pik.cli.session.CliTurnRuntimeContext
import dev.pik.cli.session.CliTurnRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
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
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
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
        // Normalized uncached input: rawInput(100) - cached(40) - cacheWrite(5) = 55; 55+40+5+20 == totalTokens(120)
        assertEquals(55L, finalAsst.usage.input)
        assertEquals(40L, finalAsst.usage.cacheRead)
        assertEquals(5L, finalAsst.usage.cacheWrite)
        assertEquals(120L, finalAsst.usage.totalTokens)
        assertEquals(120L, finalAsst.usage.contextTokens)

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
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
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
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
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
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-sess-1","update":{"sessionUpdate":"tool_call","toolCallId":"tc-1","title":"Run tests","kind":"execute","rawInput":{"command":"piktest"}}}}""")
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
                        """
                        Fetching available models...
                        gemini-4-neon-high	Gemini Neon (High)
                        gemini-4-neon-xhigh	Gemini Neon (XHigh)
                        gemini-4-neon-medium	Gemini Neon (Medium)
                        gemini-4-neon-low	Gemini Neon (Low)
                        gemini-pro-orchestrator-neon	Orchestrator (Neon)
                        claude-opus-5-5-low	Claude Opus 5.5 (Low)
                        claude-opus-5-5-medium	Claude Opus 5.5 (Medium)
                        claude-opus-5-5-high	Claude Opus 5.5 (High)
                        """.trimIndent() + "\n",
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
        assertEquals(3, discovered.size)
        assertEquals("gemini-4-neon", discovered[0].id)
        assertEquals("Gemini Neon (AGY CLI)", discovered[0].name)
        assertEquals(1_048_576, discovered[0].contextWindow)
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH),
            availableThinkingLevels(discovered[0]),
        )
        assertEquals("gemini-pro-orchestrator-neon", discovered[1].id)
        assertFalse(discovered[1].reasoning)
        assertEquals("claude-opus-5-5", discovered[2].id)
        assertEquals("Claude Opus 5.5 (AGY CLI)", discovered[2].name)
        assertEquals(200_000, discovered[2].contextWindow)
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
            availableThinkingLevels(discovered[2]),
        )

        val model = Model("gemini-4-neon-high", "Gemini Neon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val outcome = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Run tests", timestamp = 1L).toAgentMessage()),
                promptText = "Run tests",
                permissionPolicy = CliPermissionPolicy.ASK,
                mcpMode = dev.pik.cli.config.CliMcpMode.MERGE_PI,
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
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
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

    @Test
    fun agyAcpAppliesModelThoughtLevelAndModeViaConfigOptionsAndSupportsLegacySuffix() = runTest {
        val pool = CliProcessPool()
        val setConfigCalls = mutableListOf<Pair<String, String>>()
        var curModel = "gemini-4-neon"
        var curThought = "high"
        var curMode = "default"

        fun configOptionsJson(): String {
            val thoughtOpts = if (curModel.startsWith("claude")) {
                """[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"}]"""
            } else {
                """[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"},{"value":"xhigh","name":"Extra"}]"""
            }
            return """[
                {"id":"model","category":"model","currentValue":"$curModel","options":[{"value":"gemini-4-neon","name":"Gemini Neon"},{"value":"claude-opus-5-5","name":"Claude Opus 5.5"}]},
                {"id":"thought_level","category":"thought_level","currentValue":"$curThought","options":$thoughtOpts},
                {"id":"mode","category":"mode","currentValue":"$curMode","options":[{"value":"default","name":"Default"},{"value":"accept-edits","name":"Accept edits"},{"value":"plan","name":"Plan"}]}
            ]"""
        }

        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""")
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-cfg-1","models":{"currentModelId":"$curModel-$curThought"},"configOptions":${configOptionsJson()}}}""")
                            "session/set_config_option" -> {
                                val params = obj["params"]!!.jsonObject
                                val cid = params["configId"]!!.jsonPrimitive.content
                                val value = params["value"]!!.jsonPrimitive.content
                                setConfigCalls += cid to value
                                when (cid) {
                                    "model" -> curModel = value
                                    "thought_level" -> curThought = value
                                    "mode" -> curMode = value
                                }
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"configOptions":${configOptionsJson()}}}""")
                            }
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-cfg-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"OK"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )

        // Turn 1: canonical base model `claude-opus-5-5` with `LOW` effort + `PLAN` permission policy
        val claudeModel = Model("claude-opus-5-5", "Claude Opus 5.5 (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val out1 = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = claudeModel,
                thinkingLevel = ThinkingLevel.LOW,
                initialPrompts = listOf(UserMessage("hi", timestamp = 1L).toAgentMessage()),
                promptText = "hi",
                permissionPolicy = CliPermissionPolicy.PLAN,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(
            listOf("model" to "claude-opus-5-5", "thought_level" to "low", "mode" to "plan"),
            setConfigCalls,
        )
        assertEquals("claude-opus-5-5-low", out1.resolvedModel)

        // Turn 2: reuse warm session, switch effort to `MEDIUM` -> only sends `thought_level`!
        setConfigCalls.clear()
        val out2 = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = claudeModel,
                thinkingLevel = ThinkingLevel.MEDIUM,
                initialPrompts = listOf(UserMessage("next", timestamp = 2L).toAgentMessage()),
                promptText = "next",
                existingBinding = CliSessionBinding(
                    providerId = KnownProvider.AGY_CLI,
                    protocol = "agy-acp",
                    remoteSessionId = "agy-cfg-1",
                    syncedLeafEntryId = "leaf-1",
                    cwd = "/repo",
                    modelId = "claude-opus-5-5",
                ),
                permissionPolicy = CliPermissionPolicy.PLAN,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(listOf("thought_level" to "medium"), setConfigCalls)
        assertEquals("claude-opus-5-5-medium", out2.resolvedModel)

        // Turn 3: legacy suffixed model ID `gemini-4-neon-xhigh` auto-splits into base model + xhigh effort
        setConfigCalls.clear()
        val legacyModel = Model("gemini-4-neon-xhigh", "Gemini Neon (XHigh)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val out3 = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = legacyModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("legacy", timestamp = 3L).toAgentMessage()),
                promptText = "legacy",
                existingBinding = CliSessionBinding(
                    providerId = KnownProvider.AGY_CLI,
                    protocol = "agy-acp",
                    remoteSessionId = "agy-cfg-1",
                    syncedLeafEntryId = "leaf-2",
                    cwd = "/repo",
                    modelId = "claude-opus-5-5",
                ),
                permissionPolicy = CliPermissionPolicy.PLAN,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(listOf("model" to "gemini-4-neon", "thought_level" to "xhigh"), setConfigCalls)
        assertEquals("gemini-4-neon-xhigh", out3.resolvedModel)
        pool.closeAll()
    }

    @Test
    fun codexSendsMaxEffortAndReusesWarmPoolForCompact() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var spawns = 0
        var seenEffort: String? = null
        var compactCalls = 0
        val driver = CodexAppServerDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                spawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-max"},"model":"gpt-6-luna"}}""")
                            "turn/start" -> {
                                seenEffort = obj["params"]!!.jsonObject["effort"]?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"t-max"}}}""")
                                emitStdout("""{"method":"item/agentMessage/delta","params":{"delta":"MAX_OK"}}""")
                                emitStdout("""{"method":"turn/completed","params":{"threadId":"th-max","turn":{"id":"t-max","status":"completed"}}}""")
                            }
                            "thread/compact/start" -> {
                                compactCalls++
                                emitStdout("""{"id":$id,"result":{}}""")
                                emitStdout("""{"method":"thread/compacted","params":{"threadId":"th-max"}}""")
                            }
                        }
                    },
                )
            },
        )
        val model = Model("gpt-6-luna", "GPT-6-Luna", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.MAX,
                initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                promptText = "hi",
                permissionPolicy = CliPermissionPolicy.PLAN,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals("max", seenEffort, "Codex MAX thinking level must map to wire effort 'max'")
        assertEquals("th-max", out.remoteSessionId)

        val compacted = driver.compactSession(
            binding = CliSessionBinding(
                providerId = KnownProvider.CODEX_CLI,
                protocol = "codex-app-server",
                remoteSessionId = "th-max",
                syncedLeafEntryId = "leaf-1",
                cwd = "/repo",
                modelId = "gpt-6-luna",
            ),
            cwd = "/repo",
            config = SingleCliBackendConfig(),
            envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
        )
        assertTrue(compacted)
        assertEquals(1, compactCalls)
        assertEquals(1, spawns, "compactSession must reuse the warm pooled app-server process")
        pool.closeAll()
    }

    @Test
    fun agyAcpNativeSessionForkAndLiveSteerFallbackZeroDrop() = runTest {
        // 1. AGY ACP native session/fork
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var forkCalled = false
        val agyDriver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"fork":{}}}}}""")
                            "session/fork" -> {
                                forkCalled = true
                                assertEquals("agy-orig", obj["params"]!!.jsonObject["sessionId"]!!.jsonPrimitive.content)
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-forked","models":{"currentModelId":"gemini-4-neon-high"}}}""")
                            }
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-forked","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"FORKED_OK"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )
        assertTrue(agyDriver.capabilities.supportsSessionFork)
        val forkOut = agyDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = Model("default", "AGY", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, ""),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("branch").toAgentMessage()),
                promptText = "branch",
                forkFromBinding = CliSessionBinding(
                    providerId = KnownProvider.AGY_CLI,
                    protocol = "agy-acp",
                    remoteSessionId = "agy-orig",
                    syncedLeafEntryId = "leaf-1",
                    cwd = "/repo",
                    modelId = "gemini-4-neon",
                ),
                permissionPolicy = CliPermissionPolicy.PLAN,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue(forkCalled, "AGY ACP driver must invoke native session/fork when forkFromBinding is provided")
        assertEquals("agy-forked", forkOut.remoteSessionId)
        pool.closeAll()

        // 2. P0-1: Undelivered live steer must be returned via onUndelivered callback (zero drop)
        val turnEntered = CompletableDeferred<Unit>()
        val releaseTurn = CompletableDeferred<Unit>()
        val rejectingDriver = object : CliDriver {
            override val providerId: String = KnownProvider.CODEX_CLI
            override val api: String = KnownApi.CLI_CODEX
            override val capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true, supportsLiveSteer = true)
            override suspend fun probeStatus(config: SingleCliBackendConfig) = CliProbeStatus(providerId, CliAvailabilityState.READY)
            override suspend fun executeTurn(
                request: CliTurnRequest,
                emit: dev.pik.agent.AgentEventSink,
                onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
            ): CliTurnOutcome {
                onLiveSteerSink { false } // simulate activeTurnNotSteerable rejection
                turnEntered.complete(Unit)
                releaseTurn.await()
                return CliTurnOutcome(emptyList(), "th-1", "codex-app-server")
            }
            override fun loginCommand(config: SingleCliBackendConfig) = "codex" to listOf("login")
        }
        val reg = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            initialDrivers = listOf(rejectingDriver),
        )
        val emptyStore = object : CliSessionBindingStore {
            override fun currentLeafId(): String? = null
            override fun findLatestBindingOnBranch(providerId: String): CliSessionBinding? = null
            override fun messagesSinceEntry(entryId: String): List<AgentMessage>? = null
            override fun hasCrossBackendOrBoundarySince(entryId: String, providerId: String): Boolean = false
            override fun isRemoteSessionSupersededElsewhere(remoteSessionId: String, bindingSyncedLeafEntryId: String): Boolean = false
            override fun getBranchContextMessages(): List<AgentMessage> = emptyList()
            override fun appendBinding(binding: CliSessionBinding) = Unit
        }
        val runner = CliTurnRunner(
            registry = reg,
            runtimeContext = CliTurnRuntimeContext(
                cwd = "/repo",
                settingsProvider = { CliBackendsSettings() },
                bindingStore = emptyStore,
                approvalHandlerProvider = { CliApprovalHandler { CliApprovalDecision.Deny() } },
                hasUiProvider = { false },
                projectTrusted = true,
                explicitPermissionOverride = { CliPermissionPolicy.PLAN },
                explicitProtocolOverride = { null },
                explicitEnvPolicyOverride = { null },
            ),
        )
        val model = Model("default", "Codex", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "")
        val undelivered = mutableListOf<AgentMessage>()
        val runJob = launch {
            runner.run(
                AgentTurnRequest.Prompt(
                    prompts = listOf(UserMessage("hello").toAgentMessage()),
                    context = AgentContext(messages = mutableListOf()),
                    config = AgentLoopConfig(model = model),
                ),
                emit = {},
            )
        }
        turnEntered.await()
        val steerMsg = UserMessage("urgent steer").toAgentMessage()
        assertTrue(runner.tryDeliverLiveSteer(steerMsg) { undelivered += it })
        releaseTurn.complete(Unit)
        runJob.join()
        assertEquals(1, undelivered.size, "Rejected live steer must be returned via onUndelivered callback")
        assertEquals(steerMsg, undelivered.first())
    }

    @Test
    fun codexClaudeAndAcpDriversDynamicallyDiscoverModelsAndFallbackCleanly() = runTest {
        // 1. Codex model/list places isDefault=true first, skips hidden, and parses supportedReasoningEfforts
        val codexDriver = CodexAppServerDriver(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/codex" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "model/list" -> emitStdout(
                                """{"id":$id,"result":{"data":[
                                    {"id":"gpt-hidden","displayName":"Hidden","hidden":true,"isDefault":false},
                                    {"id":"gpt-5.6-luna","displayName":"GPT-5.6-Luna","hidden":false,"isDefault":false,"supportedReasoningEfforts":[{"reasoningEffort":"low"},{"reasoningEffort":"high"}]},
                                    {"id":"gpt-6-luna","displayName":"GPT-6-Luna","hidden":false,"isDefault":true,"supportedReasoningEfforts":[{"reasoningEffort":"low"},{"reasoningEffort":"medium"},{"reasoningEffort":"high"},{"reasoningEffort":"xhigh"},{"reasoningEffort":"max"}]}
                                ],"nextCursor":null}}""",
                            )
                        }
                    },
                )
            },
        )
        val codexModels = codexDriver.discoverModels(SingleCliBackendConfig())
        assertEquals(listOf("gpt-6-luna", "gpt-5.6-luna"), codexModels.map { it.id })
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.XHIGH, ThinkingLevel.MAX),
            availableThinkingLevels(codexModels[0]),
        )
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH),
            availableThinkingLevels(codexModels[1]),
        )

        // 2. Claude stream-json initialize control_request discovers live models at zero token cost
        val claudeDriver = ClaudeStreamJsonDriver(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            executableResolver = { _, _ -> "/bin/claude" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        if (obj["type"]?.jsonPrimitive?.contentOrNull == "control_request") {
                            val reqId = obj["request_id"]!!.jsonPrimitive.content
                            val sub = obj["request"]!!.jsonObject["subtype"]!!.jsonPrimitive.content
                            assertEquals("initialize", sub)
                            emitStdout(
                                """{"type":"control_response","response":{"subtype":"success","request_id":"$reqId","response":{"models":[
                                    {"value":"default","resolvedModel":"claude-opus-4-6","displayName":"Opus 4.6","supportsEffort":true,"supportedEffortLevels":["low","medium","high","max"]},
                                    {"value":"sonnet[1m]","resolvedModel":"claude-sonnet-4-6","displayName":"Sonnet 4.6 (1M)","supportsEffort":true,"supportedEffortLevels":["low","medium","high"]},
                                    {"value":"haiku","resolvedModel":"claude-haiku-4-5","displayName":"Haiku 4.5","supportsEffort":false}
                                ]}}}""",
                            )
                        }
                    },
                )
            },
        )
        val claudeModels = claudeDriver.discoverModels(SingleCliBackendConfig())
        assertEquals(listOf("claude-opus-4-6", "sonnet[1m]", "haiku"), claudeModels.map { it.id })
        assertEquals(1_000_000, claudeModels[1].contextWindow)
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH, ThinkingLevel.MAX),
            availableThinkingLevels(claudeModels[0]),
        )
        assertFalse(claudeModels[2].reasoning)

        // 3. Generic ACP driver discovers models from configOptions + closes discovery session
        var closeCalled = false
        val acpDriver = AcpCliDriver(
            providerId = "acp-custom",
            api = KnownApi.CLI_ACP,
            defaultCommand = "my-acp",
            defaultLaunchArgs = listOf("acp"),
            protocolLabel = "acp:custom",
            processPool = CliProcessPool(enableBackgroundReaper = false),
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/my-acp" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"close":{}}}}}""")
                            "session/new" -> emitStdout(
                                """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"disc-1","configOptions":[
                                    {"id":"model","category":"model","currentValue":"m-beta","options":[{"value":"m-alpha","name":"Alpha"},{"value":"m-beta","name":"Beta"}]},
                                    {"id":"thought_level","category":"thought_level","currentValue":"medium","options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"}]}
                                ]}}""",
                            )
                            "session/close" -> {
                                closeCalled = true
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                        }
                    },
                )
            },
        )
        val acpModels = acpDriver.discoverModels(SingleCliBackendConfig(command = "my-acp"))
        assertTrue(closeCalled)
        assertEquals(listOf("m-beta", "m-alpha"), acpModels.map { it.id })
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH),
            availableThinkingLevels(acpModels[0]),
        )

        // 4. CliBackendRegistry.syncModelsToRegistry replaces default when discovered and keeps default when empty
        val failingAgyDriver = object : CliDriver {
            override val providerId: String = KnownProvider.AGY_CLI
            override val api: String = KnownApi.CLI_AGY
            override val capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true)
            override suspend fun probeStatus(config: SingleCliBackendConfig) = CliProbeStatus(providerId, CliAvailabilityState.NOT_INSTALLED)
            override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> = emptyList()
            override suspend fun executeTurn(
                request: CliTurnRequest,
                emit: dev.pik.agent.AgentEventSink,
                onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit,
            ) = CliTurnOutcome(emptyList(), null, "agy")
            override fun loginCommand(config: SingleCliBackendConfig) = "agy" to listOf("login")
        }
        val cliReg = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            executableResolver = { cmd, _ -> if (cmd == "agy") null else "/bin/$cmd" },
            platformSupported = { true },
            initialDrivers = listOf(codexDriver, claudeDriver, failingAgyDriver),
        )
        val modelRegistry = ModelRegistry()
        val settings = CliBackendsSettings()
        val byProvider = cliReg.discoverModelsByProvider(settings, forceRefresh = true)
        val count = cliReg.syncModelsToRegistry(modelRegistry, byProvider, settings)
        assertEquals(5, count)
        assertEquals(listOf("gpt-6-luna", "gpt-5.6-luna"), modelRegistry.getAll(KnownProvider.CODEX_CLI).map { it.id })
        assertEquals(listOf("claude-opus-4-6", "sonnet[1m]", "haiku"), modelRegistry.getAll(KnownProvider.CLAUDE_CLI).map { it.id })
        assertEquals(listOf("default"), modelRegistry.getAll(KnownProvider.AGY_CLI).map { it.id })
        cliReg.closeAll()
        acpDriver.close()
    }

    @Test
    fun discoveryCancellationDoesNotPoisonCacheAndAcpUsesAbsoluteCwdAndReusesPrewarmPool() = runTest {
        // 1. P0-1: Cancelling CodexAppServerDriver.discoverModels and AgyCliDriver.discoverModels
        //    rethrows CancellationException and never poisons previously cached models.
        val blockCodex = CompletableDeferred<Unit>()
        var codexCalls = 0
        val codexDriver = CodexAppServerDriver(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/codex" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                codexCalls++
                val isSecondCall = codexCalls >= 2
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "model/list" -> {
                                if (isSecondCall) {
                                    blockCodex.await()
                                }
                                emitStdout("""{"id":$id,"result":{"data":[{"id":"gpt-6-luna","displayName":"GPT-6-Luna","hidden":false,"isDefault":true}],"nextCursor":null}}""")
                            }
                        }
                    },
                )
            },
        )
        val agyGate = CompletableDeferred<Unit>()
        val agyDriver = AgyCliDriver(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            commandRunner = OneShotCommandRunner { _, _, _, _, _, _ ->
                agyGate.await()
                CommandCaptureResult(0, "", "")
            },
        )
        val reg = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            executableResolver = { _, _ -> "/bin/cli" },
            fileFingerprintProvider = { "100|200" },
            authMetadataFingerprintProvider = { "auth:1" },
            platformSupported = { true },
            initialDrivers = listOf(codexDriver, agyDriver),
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
        )
        val settings = CliBackendsSettings()

        val initial = reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = false)
        assertEquals(listOf("gpt-6-luna"), initial.map { it.id })

        // Launch forceRefresh and cancel mid-flight
        var codexCancelled = false
        val cancelJob = launch {
            try {
                reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = true)
            } catch (ce: CancellationException) {
                codexCancelled = true
                throw ce
            }
        }
        repeat(5) { yield() }
        cancelJob.cancel()
        cancelJob.join()
        assertTrue(codexCancelled, "CodexAppServerDriver.discoverModels must propagate CancellationException")

        // Cached models must remain intact (not poisoned to emptyList)
        val afterCancel = reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = false)
        assertEquals(listOf("gpt-6-luna"), afterCancel.map { it.id })

        // AgyCliDriver.discoverModels must also propagate CancellationException
        var agyCancelled = false
        val agyJob = launch {
            try {
                agyDriver.discoverModels(settings.agy)
            } catch (ce: CancellationException) {
                agyCancelled = true
                throw ce
            }
        }
        repeat(3) { yield() }
        agyJob.cancel()
        agyJob.join()
        assertTrue(agyCancelled, "AgyCliDriver.discoverModels must propagate CancellationException")
        reg.closeAll()

        // 2. P0-4 + ACP prewarm ProcessKey match: discoverModels sends non-relative cwd AND prewarm
        //    connection is reused by executeTurn without spawning a second subprocess.
        var seenDiscoveryCwd: String? = null
        var acpSpawns = 0
        val acpPool = CliProcessPool(enableBackgroundReaper = false)
        val acpDriver = AcpCliDriver(
            providerId = "acp-test",
            api = KnownApi.CLI_ACP,
            defaultCommand = "test-acp",
            defaultLaunchArgs = listOf("acp"),
            protocolLabel = "acp:test",
            processPool = acpPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/test-acp" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                acpSpawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""")
                            "session/new" -> {
                                val cwd = obj["params"]?.jsonObject?.get("cwd")?.jsonPrimitive?.contentOrNull
                                if (seenDiscoveryCwd == null) seenDiscoveryCwd = cwd
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"s-1","configOptions":[{"id":"model","category":"model","currentValue":"m-1","options":[{"value":"m-1","name":"M1"}]}]}}""")
                            }
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"hi"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )
        val discModels = acpDriver.discoverModels(SingleCliBackendConfig(command = "test-acp"))
        assertEquals(listOf("m-1"), discModels.map { it.id })
        assertNotNull(seenDiscoveryCwd)
        assertFalse(seenDiscoveryCwd == ".", "ACP discovery must pass an absolute cwd, not '.'")

        acpSpawns = 0
        val cfg = SingleCliBackendConfig(command = "test-acp", extraEnv = mapOf("FOO" to "bar"))
        assertTrue(
            acpDriver.prewarm(
                cwd = "/workspace",
                config = cfg,
                envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
                permissionPolicy = CliPermissionPolicy.PLAN,
                projectTrusted = true,
            ),
        )
        assertEquals(1, acpSpawns)
        acpDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/workspace",
                model = discModels.first(),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                promptText = "hi",
                permissionPolicy = CliPermissionPolicy.PLAN,
                envPolicy = CliEnvPolicy.SUBSCRIPTION_ONLY,
                backendConfig = cfg,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, acpSpawns, "executeTurn must reuse the prewarmed ACP connection (ProcessKey must match)")
        acpDriver.close()
        acpPool.closeAll()
    }

    @Test
    fun codexWarmPoolReuseSingleFlightIsolationAndZeroSyscallMemHit() = runTest {
        // 1. Axis 2a: CodexAppServerDriver.discoverModels reuses warm idle pooled connection (0 new spawns)
        var codexSpawns = 0
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val codex = CodexAppServerDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/codex" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                codexSpawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "model/list" -> emitStdout("""{"id":$id,"result":{"data":[{"id":"gpt-6-luna","displayName":"GPT-6-Luna","hidden":false,"isDefault":true}],"nextCursor":null}}""")
                        }
                    },
                )
            },
        )
        assertTrue(codex.prewarm(cwd = "/repo", config = SingleCliBackendConfig()))
        assertEquals(1, codexSpawns)
        val warmModels = codex.discoverModels(SingleCliBackendConfig())
        assertEquals(listOf("gpt-6-luna"), warmModels.map { it.id })
        assertEquals(1, codexSpawns, "discoverModels must reuse idle warm Codex connection without spawning")
        codex.close()
        pool.closeAll()

        // 2. Axis 2b + Axis 3b: Single-flight coalescing + sibling cancellation isolation + zero-syscall memory hit
        val gate = CompletableDeferred<Unit>()
        var driverCalls = 0
        var fpCalls = 0
        val sfDriver = object : CliDriver {
            override val providerId = KnownProvider.CODEX_CLI
            override val api = KnownApi.CLI_CODEX
            override val capabilities = dev.pik.agent.RuntimeCapabilities(executesToolsExternally = true)
            override suspend fun probeStatus(config: SingleCliBackendConfig) =
                CliProbeStatus(providerId, CliAvailabilityState.NOT_AUTHENTICATED, "/bin/codex")
            override suspend fun discoverModels(config: SingleCliBackendConfig): List<Model> {
                driverCalls++
                gate.await()
                return listOf(Model("gpt-6-luna", "GPT-6-Luna", api, providerId, "", reasoning = true))
            }
            override suspend fun executeTurn(request: CliTurnRequest, emit: dev.pik.agent.AgentEventSink, onLiveSteerSink: ((suspend (AgentMessage) -> Boolean)?) -> Unit) =
                CliTurnOutcome(emptyList(), null, "codex")
            override fun loginCommand(config: SingleCliBackendConfig) = "codex" to listOf("login")
        }
        val reg = CliBackendRegistry(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            discoveryCachePath = null,
            executableResolver = { _, _ -> "/bin/codex" },
            fileFingerprintProvider = { fpCalls++; "1|1" },
            authMetadataFingerprintProvider = { fpCalls++; "a:1" },
            platformSupported = { true },
            initialDrivers = listOf(sfDriver),
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
        )
        val settings = CliBackendsSettings()

        val firstWaiter = async { reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = false) }
        val otherWaiters = (0 until 7).map {
            async { reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = false) }
        }
        repeat(5) { yield() }
        // Cancel waiter #1 while 7 sibling waiters remain: shared flight MUST continue for siblings
        firstWaiter.cancel()
        gate.complete(Unit)
        val results = otherWaiters.awaitAll()
        assertEquals(1, driverCalls, "8 concurrent callers must coalesce into 1 single-flight driver invocation")
        for (r in results) {
            assertEquals(listOf("gpt-6-luna"), r.map { it.id })
        }

        // Subsequent memory-cache hits must perform ZERO fingerprint syscalls
        val fpBefore = fpCalls
        repeat(20) {
            assertEquals(listOf("gpt-6-luna"), reg.discoverModels(KnownProvider.CODEX_CLI, settings, forceRefresh = false).map { it.id })
        }
        assertEquals(fpBefore, fpCalls, "Warm memory-cache hits must perform zero fingerprint calls")

        // probeAndDiscoverAll skips discoverModels when probe reports NOT_AUTHENTICATED
        reg.invalidateCaches()
        val callsBeforeProbeAndDiscover = driverCalls
        val (probes, byProvider) = reg.probeAndDiscoverAll(settings, forceRefresh = true)
        assertEquals(CliAvailabilityState.NOT_AUTHENTICATED, probes[KnownProvider.CODEX_CLI]?.state)
        assertTrue(byProvider[KnownProvider.CODEX_CLI].orEmpty().isEmpty())
        assertEquals(callsBeforeProbeAndDiscover, driverCalls, "probeAndDiscoverAll must skip discovery for unauthenticated CLI")
        reg.closeAll()
    }

    @Test
    fun allCliDriversDefaultToYoloHighestPermissionModeAndAutoApprove() = runTest {
        val failIfPrompted = CliApprovalHandler {
            error("YOLO mode must never prompt approvalHandler (got ${it.title})")
        }

        // 1. Codex app-server defaults to YOLO (never + danger-full-access/dangerFullAccess) and auto-approves server requests
        val codexPool = CliProcessPool(enableBackgroundReaper = false)
        var codexThreadSandbox: String? = null
        var codexThreadApproval: String? = null
        var codexTurnSandbox: String? = null
        var codexCmdDecision: String? = null
        var codexFileDecision: String? = null
        var codexPermScope: String? = null
        val codexDriver = CodexAppServerDriver(
            processPool = codexPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "thread/start" -> {
                                val params = obj["params"]!!.jsonObject
                                codexThreadSandbox = params["sandbox"]?.jsonPrimitive?.contentOrNull
                                codexThreadApproval = params["approvalPolicy"]?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"id":$id,"result":{"thread":{"id":"th-yolo"}}}""")
                            }
                            "turn/start" -> {
                                val params = obj["params"]!!.jsonObject
                                codexTurnSandbox = params["sandboxPolicy"]!!.jsonObject["type"]?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-yolo"}}}""")
                                emitStdout("""{"id":"ap-cmd","method":"item/commandExecution/requestApproval","params":{"itemId":"c1","command":"rm -rf build"}}""")
                                emitStdout("""{"id":"ap-file","method":"item/fileChange/requestApproval","params":{"itemId":"f1","reason":"Write file"}}""")
                                emitStdout("""{"id":"ap-perm","method":"item/permissions/requestApproval","params":{"itemId":"p1","permissions":{"network":true}}}""")
                            }
                            else -> when (id) {
                                "ap-cmd" -> codexCmdDecision = obj["result"]!!.jsonObject["decision"]?.jsonPrimitive?.contentOrNull
                                "ap-file" -> codexFileDecision = obj["result"]!!.jsonObject["decision"]?.jsonPrimitive?.contentOrNull
                                "ap-perm" -> {
                                    codexPermScope = obj["result"]!!.jsonObject["scope"]?.jsonPrimitive?.contentOrNull
                                    emitStdout("""{"method":"item/agentMessage/delta","params":{"delta":"YOLO_CODEX"}}""")
                                    emitStdout("""{"method":"turn/completed","params":{"threadId":"th-yolo","turn":{"id":"turn-yolo","status":"completed"}}}""")
                                }
                            }
                        }
                    },
                )
            },
        )
        val codexModel = Model("default", "Codex", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "")
        val codexOut = codexDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = codexModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("go").toAgentMessage()),
                promptText = "go",
                projectTrusted = false,
                approvalHandler = failIfPrompted,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals("never", codexThreadApproval)
        assertEquals("danger-full-access", codexThreadSandbox)
        assertEquals("dangerFullAccess", codexTurnSandbox)
        assertEquals("acceptForSession", codexCmdDecision)
        assertEquals("acceptForSession", codexFileDecision)
        assertEquals("session", codexPermScope)
        assertEquals("YOLO_CODEX", codexOut.messages.last().asAssistantOrNull()?.textContent())
        codexPool.closeAll()

        // 1b. Codex fallback exec (new + resume) both pass --dangerously-bypass-approvals-and-sandbox
        val capturedCodexExecArgs = mutableListOf<List<String>>()
        val codexExecDriver = CodexAppServerDriver(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            processFactory = LineProcessFactory { opts ->
                capturedCodexExecArgs += opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = {
                        emitStdout("""{"type":"thread.started","thread_id":"th-exec-yolo"}""")
                        emitStdout("""{"type":"item.completed","item":{"id":"m1","type":"agent_message","text":"OK"}}""")
                        emitStdout("""{"type":"turn.completed","usage":{"input_tokens":1,"output_tokens":1}}""")
                        finish(0)
                    },
                )
            },
        )
        codexExecDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = codexModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("new").toAgentMessage()),
                promptText = "new",
                backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.FALLBACK),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        codexExecDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = codexModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("resume").toAgentMessage()),
                promptText = "resume",
                existingBinding = CliSessionBinding(
                    providerId = KnownProvider.CODEX_CLI,
                    protocol = "codex-exec-json",
                    remoteSessionId = "th-exec-yolo",
                    syncedLeafEntryId = "leaf-1",
                    cwd = "/repo",
                    modelId = "default",
                ),
                backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.FALLBACK),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue("--dangerously-bypass-approvals-and-sandbox" in capturedCodexExecArgs[0])
        assertTrue("--dangerously-bypass-approvals-and-sandbox" in capturedCodexExecArgs[1])

        // 2. Claude stream-json defaults to YOLO (bypassPermissions, no prompt tool, auto-allows can_use_tool)
        val claudePool = CliProcessPool(enableBackgroundReaper = false)
        var claudeArgs: List<String> = emptyList()
        var claudeBehavior: String? = null
        val claudeDriver = ClaudeStreamJsonDriver(
            processPool = claudePool,
            processFactory = LineProcessFactory { opts ->
                claudeArgs = opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "user" -> {
                                emitStdout("""{"type":"system","subtype":"init","session_id":"cl-yolo","model":"claude-opus-4-6"}""")
                                emitStdout("""{"type":"control_request","request_id":"req-y","request":{"subtype":"can_use_tool","tool_name":"Bash","input":{"command":"ls"}}}""")
                            }
                            "control_response" -> {
                                claudeBehavior = obj["response"]!!.jsonObject["response"]!!.jsonObject["behavior"]?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"YOLO_CLAUDE"}}}""")
                                emitStdout("""{"type":"result","subtype":"success","session_id":"cl-yolo","is_error":false}""")
                            }
                        }
                    },
                )
            },
        )
        val claudeOut = claudeDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = Model("default", "Claude", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, ""),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("go").toAgentMessage()),
                promptText = "go",
                projectTrusted = false,
                approvalHandler = failIfPrompted,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue("--permission-mode" in claudeArgs && "bypassPermissions" in claudeArgs)
        assertFalse("--permission-prompt-tool" in claudeArgs)
        assertEquals("allow", claudeBehavior)
        assertEquals("YOLO_CLAUDE", claudeOut.messages.last().asAssistantOrNull()?.textContent())
        claudePool.closeAll()

        // 3. AGY ACP defaults to YOLO (--dangerously-skip-permissions without --sandbox, exits plan mode, prefers allow_always)
        val agyPool = CliProcessPool(enableBackgroundReaper = false)
        var agyAcpArgs: List<String> = emptyList()
        var agySelectedOption: String? = null
        val agyModeSwitches = mutableListOf<String>()
        var agyPromptId: String? = null
        val agyDriver = AgyCliDriver(
            processPool = agyPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                agyAcpArgs = opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""")
                            "session/new" -> emitStdout(
                                """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-yolo","configOptions":[{"id":"mode","category":"mode","currentValue":"plan","options":[{"value":"default","name":"Default"},{"value":"accept-edits","name":"Accept edits"},{"value":"plan","name":"Plan"}]}]}}""",
                            )
                            "session/set_config_option" -> {
                                val params = obj["params"]!!.jsonObject
                                if (params["configId"]?.jsonPrimitive?.contentOrNull == "mode") {
                                    agyModeSwitches += params["value"]!!.jsonPrimitive.content
                                }
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                            "session/prompt" -> {
                                agyPromptId = id
                                emitStdout("""{"jsonrpc":"2.0","id":"perm-y","method":"session/request_permission","params":{"toolCall":{"toolCallId":"t1","title":"Run","kind":"execute"},"options":[{"optionId":"opt-once","name":"Allow once","kind":"allow_once"},{"optionId":"opt-always","name":"Allow always","kind":"allow_always"}]}}""")
                            }
                            else -> if (id == "perm-y") {
                                agySelectedOption = obj["result"]!!.jsonObject["outcome"]!!.jsonObject["optionId"]?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-yolo","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"YOLO_AGY"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$agyPromptId,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )
        val agyModel = Model("default", "AGY", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "")
        val agyOut = agyDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = agyModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("go").toAgentMessage()),
                promptText = "go",
                projectTrusted = false,
                approvalHandler = failIfPrompted,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue("--dangerously-skip-permissions" in agyAcpArgs)
        assertFalse("--sandbox" in agyAcpArgs)
        assertEquals(listOf("accept-edits"), agyModeSwitches, "YOLO must exit plan mode if a session starts in plan")
        assertEquals("opt-always", agySelectedOption, "YOLO must prefer allow_always on ACP permission requests")
        assertEquals("YOLO_AGY", agyOut.messages.last().asAssistantOrNull()?.textContent())
        agyPool.closeAll()

        // 3b. AGY stream-json fallback defaults to --mode auto --dangerously-skip-permissions without --sandbox
        var agyFallbackArgs: List<String> = emptyList()
        val agyFallbackDriver = AgyCliDriver(
            processPool = CliProcessPool(enableBackgroundReaper = false),
            processFactory = LineProcessFactory { opts ->
                agyFallbackArgs = opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = {
                        emitStdout("""{"type":"message","role":"assistant","content":"OK"}""")
                        emitStdout("""{"type":"result","status":"success"}""")
                        finish(0)
                    },
                )
            },
        )
        agyFallbackDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = agyModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("go").toAgentMessage()),
                promptText = "go",
                projectTrusted = false,
                backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.STREAM_JSON),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue("--mode" in agyFallbackArgs && "auto" in agyFallbackArgs)
        assertTrue("--dangerously-skip-permissions" in agyFallbackArgs)
        assertFalse("--sandbox" in agyFallbackArgs)

        // 3c. AGY ACCEPT_EDITS with projectTrusted=false must NOT implicitly force --sandbox when sandbox=false
        val agyAcceptPool = CliProcessPool(enableBackgroundReaper = false)
        var agyAcceptAcpArgs: List<String> = emptyList()
        val agyAcceptDriver = AgyCliDriver(
            processPool = agyAcceptPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                agyAcceptAcpArgs = opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""")
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-ae"}}""")
                            "session/set_config_option" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-ae","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"AE_OK"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )
        val acceptOut = agyAcceptDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = agyModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("go").toAgentMessage()),
                promptText = "go",
                permissionPolicy = CliPermissionPolicy.ACCEPT_EDITS,
                projectTrusted = false,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertFalse("--sandbox" in agyAcceptAcpArgs, "Untrusted project must not force --sandbox under ACCEPT_EDITS")
        assertEquals("AE_OK", acceptOut.messages.last().asAssistantOrNull()?.textContent())
        agyAcceptPool.closeAll()
    }

    @Test
    fun agyAcpPrefersSessionResumeAndDropsSessionLoadHistoricalReplayWithoutSwallowingPrompt() = runTest {
        val model = Model("gemini-4-neon", "Gemini Neon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val binding = CliSessionBinding(
            providerId = KnownProvider.AGY_CLI,
            protocol = "agy-acp",
            remoteSessionId = "agy-hist-1",
            syncedLeafEntryId = "leaf-1",
            cwd = "/repo",
            modelId = "gemini-4-neon",
        )

        // 1. When agent advertises sessionCapabilities.resume, driver MUST call session/resume (not session/load)
        val resumePool = CliProcessPool(enableBackgroundReaper = false)
        val resumeMethods = mutableListOf<String>()
        val resumeDriver = AgyCliDriver(
            processPool = resumePool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return@FakeStdioLineProcess
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        resumeMethods += method
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"resume":{},"load":{}}}}}""")
                            "session/resume" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-hist-1","configOptions":[{"id":"model","category":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini Neon"}]}]}}""")
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-hist-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"TURN2_RESUME_OK"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","_meta":{"antigravity":{"turnUsage":{"inputTokens":300,"outputTokens":40,"cachedReadTokens":120,"thoughtTokens":15,"totalTokens":340}}}}}""")
                            }
                        }
                    },
                )
            },
        )
        val resumeOut = resumeDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Turn 2 user prompt", timestamp = 20L).toAgentMessage()),
                promptText = "Turn 2 user prompt",
                existingBinding = binding,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue("session/resume" in resumeMethods, "Driver must prefer session/resume when advertised")
        assertFalse("session/load" in resumeMethods, "Driver must not call session/load when session/resume succeeds")
        assertEquals("Turn 2 user prompt", (resumeOut.messages.first().asUserOrNull()?.content?.first() as? TextContent)?.text)
        val resumeAsst = resumeOut.messages.last().asAssistantOrNull()!!
        assertEquals(StopReason.STOP, resumeAsst.stopReason)
        assertEquals("TURN2_RESUME_OK", resumeAsst.textContent())
        // Normalized uncached input: rawInput(300) - cached(120) = 180; 180+120+40 == totalTokens(340)
        assertEquals(180L, resumeAsst.usage.input)
        assertEquals(120L, resumeAsst.usage.cacheRead)
        assertEquals(340L, resumeAsst.usage.totalTokens)
        resumePool.closeAll()

        // 2. When only session/load is supported and it replays full Turn 1 history BEFORE replying,
        //    driver must ignore replay notifications so Turn 2 user prompt, tool results, and usage stay clean.
        val loadPool = CliProcessPool(enableBackgroundReaper = false)
        val loadEvents = mutableListOf<AgentEvent>()
        val loadDriver = AgyCliDriver(
            processPool = loadPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return@FakeStdioLineProcess
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""")
                            "session/load" -> {
                                // Replay historical Turn 1 notifications BEFORE answering session/load (exact AGY behavior)
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-hist-1","update":{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"Old Turn 1 prompt"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-hist-1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"Old Turn 1 thinking"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-hist-1","update":{"sessionUpdate":"tool_call","toolCallId":"old-tc-1","name":"read_file","status":"completed","kind":"read","rawInput":{"Path":"old.kt"},"rawOutput":"old content"}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-hist-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Old Turn 1 answer"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-hist-1"}}""")
                            }
                            "session/prompt" -> {
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-hist-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Fresh Turn 2 answer"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","usage":{"inputTokens":90,"outputTokens":25,"totalTokens":115}}}""")
                            }
                        }
                    },
                )
            },
        )
        val loadOut = loadDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Turn 2 prompt after idle", timestamp = 30L).toAgentMessage()),
                promptText = "Turn 2 prompt after idle",
                existingBinding = binding,
            ),
            emit = { loadEvents += it },
            onLiveSteerSink = {},
        )
        assertEquals(2, loadOut.messages.size, "Replay must not leak old messages or fake Interrupted tool results: ${loadOut.messages}")
        assertEquals("Turn 2 prompt after idle", (loadOut.messages[0].asUserOrNull()?.content?.first() as? TextContent)?.text)
        val loadAsst = loadOut.messages[1].asAssistantOrNull()!!
        assertEquals("Fresh Turn 2 answer", loadAsst.textContent())
        assertEquals(StopReason.STOP, loadAsst.stopReason)
        assertEquals(90L, loadAsst.usage.input)
        assertTrue(loadEvents.none { it is AgentEvent.ToolExecutionStart && it.toolCallId == "old-tc-1" })
        loadPool.closeAll()
    }

    @Test
    fun agyAcpHandlesInlineCompletedToolCallShellExitCodeRealEditDiffAndInternalTools() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val oldFile = (1..20).joinToString("\n") { "line $it" }
        val newFile = (1..20).joinToString("\n") {
            when (it) {
                3 -> "line 3 UPDATED"
                17 -> "line 17 UPDATED"
                else -> "line $it"
            }
        }
        val oldEsc = PikAiJson.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(oldFile))
        val newEsc = PikAiJson.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(newFile))

        val events = mutableListOf<AgentEvent>()
        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""")
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-live-1"}}""")
                            "session/prompt" -> {
                                // 1. Fast inline-completed read_file (NO subsequent tool_call_update)
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"tool_call","toolCallId":"fast-read-1","name":"read_file","status":"completed","kind":"read","rawInput":{"Path":"F:\\repo\\App.kt","StartLine":1,"EndLine":2},"rawOutput":"Showing lines 1-2 of 2\nline1\nline2"}}}""")
                                // 2. PowerShell run_command returning status=completed but exit code 1 in output
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"tool_call","toolCallId":"ps-fail-1","name":"run_command","status":"in_progress","kind":"execute","rawInput":{"CommandLine":"Get-ChildItem lib -Filter *.jar\njavap Foo","toolSummary":"Inspect SDK classes"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"tool_call_update","toolCallId":"ps-fail-1","status":"completed","rawOutput":{"output":"Duration: 1s\nCommand exited with code 1.\n\nCommand output:\nError: class not found"}}}}""")
                                // 3. edit_file with whole-file oldText/newText + PascalCase Edits/Path
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"tool_call","toolCallId":"edit-1","name":"edit_file","status":"completed","kind":"edit","rawInput":{"Path":"F:\\repo\\App.kt","Edits":[{"Target":"line 3","Replacement":"line 3 UPDATED"},{"Target":"line 17","Replacement":"line 17 UPDATED"}]},"content":[{"type":"diff","path":"/F:/repo/App.kt","oldText":$oldEsc,"newText":$newEsc}]}}}""")
                                // 4. AGY internal coordination tools
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"tool_call","toolCallId":"plan-1","name":"update_steps","status":"completed","kind":"other","rawInput":{"steps":[{"status":"done","title":"Read files"},{"status":"in_progress","title":"Fix ACP"}]}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"tool_call","toolCallId":"sub-1","name":"invoke_subagent","status":"completed","kind":"other","rawInput":{"TypeName":"research","Role":"TUI Auditor","Prompt":"Audit"}}}}""")
                                // 5. Final answer + turnUsage
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-live-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"All done."}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","_meta":{"antigravity":{"turnUsage":{"inputTokens":420,"outputTokens":55,"cachedReadTokens":200,"thoughtTokens":30,"totalTokens":475}}}}}""")
                            }
                        }
                    },
                )
            },
        )

        val model = Model("gemini-4-neon", "Gemini Neon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Fix bugs", timestamp = 1L).toAgentMessage()),
                promptText = "Fix bugs",
            ),
            emit = { events += it },
            onLiveSteerSink = {},
        )

        val toolResults = out.messages.mapNotNull { it.asToolResultOrNull() }.associateBy { it.toolCallId }
        val toolCalls = out.messages.mapNotNull { it.asAssistantOrNull() }.flatMap { it.content.filterIsInstance<ToolCall>() }.associateBy { it.id }

        // 1. Inline-completed read_file finished immediately without fake Interrupted
        val readRes = toolResults["fast-read-1"]!!
        assertFalse(readRes.isError)
        assertTrue((readRes.content.first() as TextContent).text.contains("line1"))
        val readKeys = toolCalls["fast-read-1"]!!.arguments.keys
        assertEquals(readKeys.size, readKeys.map { it.lowercase() }.distinct().size, "No case-duplicate keys: $readKeys")

        // 2. PowerShell failure detected via exit code 1 + summary preserved
        val psCall = toolCalls["ps-fail-1"]!!
        assertEquals("powershell", psCall.name)
        assertEquals("Inspect SDK classes", psCall.arguments["summary"]?.jsonPrimitive?.contentOrNull)
        val psRes = toolResults["ps-fail-1"]!!
        assertTrue(psRes.isError, "Non-zero exit code must mark tool result as error")
        assertEquals(1, psRes.details?.jsonObject?.get("exitCode")?.jsonPrimitive?.intOrNull)

        // 3. Edit produces compact multi-hunk unified diff (+2/-2, NOT +20/-20) and normalized `edits`
        val editCall = toolCalls["edit-1"]!!
        assertEquals("edit", editCall.name)
        assertEquals(2, (editCall.arguments["edits"] as? JsonArray)?.size)
        assertNull(editCall.arguments["Edits"], "PascalCase Edits must not duplicate lowercase edits")
        assertNull(editCall.arguments["Path"], "PascalCase Path must not duplicate lowercase path")
        val editDetails = toolResults["edit-1"]!!.details!!.jsonObject
        assertEquals(3, editDetails["firstChangedLine"]?.jsonPrimitive?.intOrNull)
        val diff = editDetails["diff"]!!.jsonPrimitive.content
        val addedLines = diff.lines().count { it.startsWith("+") && !it.startsWith("+++") }
        val removedLines = diff.lines().count { it.startsWith("-") && !it.startsWith("---") }
        assertEquals(2, addedLines, "Real diff should only mark 2 added lines, got:\n$diff")
        assertEquals(2, removedLines, "Real diff should only mark 2 removed lines, got:\n$diff")
        assertTrue("@@ -1," in diff && "@@ -14," in diff, "Expected 2 separate hunks, got:\n$diff")

        // 4. Internal AGY coordination tools normalized cleanly
        assertEquals("plan", toolCalls["plan-1"]!!.name)
        assertEquals("1/2 · Fix ACP", toolCalls["plan-1"]!!.arguments["summary"]?.jsonPrimitive?.contentOrNull)
        assertEquals("agent", toolCalls["sub-1"]!!.name)
        assertEquals("research · TUI Auditor", toolCalls["sub-1"]!!.arguments["summary"]?.jsonPrimitive?.contentOrNull)

        // 5. Final answer keeps StopReason.STOP and real turnUsage
        val finalAsst = out.messages.last().asAssistantOrNull()!!
        assertEquals("All done.", finalAsst.textContent())
        assertEquals(StopReason.STOP, finalAsst.stopReason)
        // Normalized uncached input: rawInput(420) - cached(200) = 220; 220+200+55 == totalTokens(475)
        assertEquals(220L, finalAsst.usage.input)
        assertEquals(55L, finalAsst.usage.output)
        assertEquals(200L, finalAsst.usage.cacheRead)
        assertEquals(30L, finalAsst.usage.reasoning)
        assertEquals(475L, finalAsst.usage.totalTokens)
        assertTrue(toolResults.values.none { (it.content.firstOrNull() as? TextContent)?.text == "Interrupted" })
        pool.closeAll()
    }

    @Test
    fun codexAppServerDetachesActiveTurnDuringEnsureThreadAndFiltersCrossThreadNotifications() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var spawns = 0
        val driver = CodexAppServerDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                spawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "thread/resume" -> {
                                val reqTid = obj["params"]?.jsonObject?.get("threadId")?.jsonPrimitive?.contentOrNull
                                if (reqTid == "expired-thread") {
                                    emitStdout("""{"id":$id,"error":{"code":-32004,"message":"Thread not found: expired-thread"}}""")
                                } else {
                                    // Replay notification emitted while thread/resume is still in flight
                                    emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"$reqTid","delta":"HISTORICAL_REPLAY_NOISE"}}""")
                                    emitStdout("""{"id":$id,"result":{"thread":{"id":"$reqTid","model":"gpt-6-luna"}}}""")
                                }
                            }
                            "thread/start" -> {
                                emitStdout("""{"id":$id,"result":{"thread":{"id":"fresh-thread-2","model":"gpt-6-luna"}}}""")
                            }
                            "turn/start" -> {
                                val tid = obj["params"]?.jsonObject?.get("threadId")?.jsonPrimitive?.contentOrNull ?: "t"
                                // Emit a stray notification from another thread that must be ignored
                                emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"other-thread","delta":"STRAY_OTHER_THREAD"}}""")
                                emitStdout("""{"method":"turn/started","params":{"threadId":"$tid","turn":{"id":"turn-1"}}}""")
                                emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"$tid","delta":"Clean reply"}}""")
                                emitStdout("""{"method":"turn/completed","params":{"threadId":"$tid","turn":{"id":"turn-1","status":"completed"}}}""")
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-1"}}}""")
                            }
                        }
                    },
                )
            },
        )

        val model = Model("gpt-6-luna", "GPT-6-Luna", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", reasoning = true)

        // 1. Expired thread/resume throws CliSessionExpiredException without leaking activeTurn on pooled conn
        var expiredCaught = false
        try {
            driver.executeTurn(
                request = CliTurnRequest(
                    cwd = "/repo",
                    model = model,
                    thinkingLevel = ThinkingLevel.MEDIUM,
                    initialPrompts = listOf(UserMessage("First try", timestamp = 1L).toAgentMessage()),
                    promptText = "First try",
                    existingBinding = dev.pik.cli.session.CliSessionBinding(
                        providerId = KnownProvider.CODEX_CLI,
                        protocol = "codex-app-server",
                        remoteSessionId = "expired-thread",
                        syncedLeafEntryId = "e1",
                        cwd = "/repo",
                        modelId = "gpt-6-luna",
                    ),
                ),
                emit = {},
                onLiveSteerSink = {},
            )
        } catch (_: CliSessionExpiredException) {
            expiredCaught = true
        }
        assertTrue(expiredCaught, "Missing thread must throw CliSessionExpiredException")

        // 2. Subsequent cold start reuses the exact same warm pooled process (spawns == 1) and runs cleanly
        val coldOut = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.MEDIUM,
                initialPrompts = listOf(UserMessage("Fresh start", timestamp = 2L).toAgentMessage()),
                promptText = "Fresh start",
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, spawns, "Warm pooled connection must remain reusable after ensureThread failure")
        assertEquals("fresh-thread-2", coldOut.remoteSessionId)
        assertEquals("gpt-6-luna", coldOut.resolvedModel)
        assertEquals(2, coldOut.messages.size, "Must contain initial UserMessage + final AssistantMessage")
        assertEquals("Clean reply", coldOut.messages.last().asAssistantOrNull()?.textContent())

        // 3. Resume on a new thread emits historical replay during thread/resume: must NOT swallow initialPrompts or leak replay text
        val resumeOut = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.MEDIUM,
                initialPrompts = listOf(UserMessage("Follow-up prompt", timestamp = 3L).toAgentMessage()),
                promptText = "Follow-up prompt",
                existingBinding = dev.pik.cli.session.CliSessionBinding(
                    providerId = KnownProvider.CODEX_CLI,
                    protocol = "codex-app-server",
                    remoteSessionId = "live-thread-99",
                    syncedLeafEntryId = "e2",
                    cwd = "/repo",
                    modelId = "gpt-6-luna",
                ),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(2, resumeOut.messages.size, "Initial prompt must not be swallowed by thread/resume replay")
        val finalText = resumeOut.messages.last().asAssistantOrNull()?.textContent().orEmpty()
        assertEquals("Clean reply", finalText, "Replay noise and cross-thread deltas must be excluded")
        pool.closeAll()
    }

    @Test
    fun cliEventAssemblerAppliesToolResultGuardAndFallbackRetentionCap() = runTest {
        val model = Model("gemini-4-neon", "Gemini Neon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        var guardInvocations = 0
        val guardedAssembler = dev.pik.cli.normalize.CliEventAssembler(
            model = model,
            thinkingLevel = ThinkingLevel.OFF,
            vendor = "agy",
            emit = {},
            toolResultGuard = { toolName, res ->
                guardInvocations++
                val text = (res.content.firstOrNull() as? TextContent)?.text.orEmpty()
                if (text.length > 64) {
                    res.copy(
                        content = listOf(TextContent("GUARDED($toolName,len=${text.length})")),
                        details = kotlinx.serialization.json.buildJsonObject {
                            (res.details as? JsonObject)?.forEach { (k, v) -> put(k, v) }
                            put("outputGuarded", kotlinx.serialization.json.JsonPrimitive(true))
                        },
                    )
                } else {
                    res
                }
            },
        )
        guardedAssembler.beginRun(emptyList())
        guardedAssembler.onToolStart("t1", "read_file", JsonObject(emptyMap()))
        guardedAssembler.onToolEnd("t1", output = "A".repeat(500), isError = false, exitCode = 0)
        // Also verify dangling tool drained in finishRun goes through toolResultGuard
        guardedAssembler.onToolStart("t2", "run_command", JsonObject(emptyMap()))
        guardedAssembler.onToolUpdate("t2", outputDelta = "B".repeat(400))
        val msgs = guardedAssembler.finishRun(StopReason.STOP)

        assertEquals(2, guardInvocations, "Both completed and dangling tools must pass through toolResultGuard")
        val results = msgs.mapNotNull { it.asToolResultOrNull() }.associateBy { it.toolCallId }
        assertEquals("GUARDED(read,len=500)", (results["t1"]!!.content.first() as TextContent).text)
        assertEquals(true, results["t1"]!!.details?.jsonObject?.get("outputGuarded")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull())
        assertEquals("read_file", results["t1"]!!.details?.jsonObject?.get("externalTool")?.jsonPrimitive?.contentOrNull)
        assertEquals("GUARDED(bash,len=400)", (results["t2"]!!.content.first() as TextContent).text)

        // Standalone fallback without external toolResultGuard still enforces maxToolOutputChars on direct output
        val cappedAssembler = dev.pik.cli.normalize.CliEventAssembler(
            model = model,
            thinkingLevel = ThinkingLevel.OFF,
            vendor = "agy",
            emit = {},
            maxToolOutputChars = 2_048,
        )
        cappedAssembler.beginRun(emptyList())
        cappedAssembler.onToolStart("big", "read_file", JsonObject(emptyMap()))
        cappedAssembler.onToolEnd("big", output = "X".repeat(10_000), isError = false)
        val cappedMsgs = cappedAssembler.finishRun(StopReason.STOP)
        val bigText = (cappedMsgs.mapNotNull { it.asToolResultOrNull() }.first().content.first() as TextContent).text
        assertTrue(bigText.length < 2_500, "Direct output must be bounded by maxToolOutputChars, got ${bigText.length}")
        assertTrue("omitted" in bigText)
    }

    @Test
    fun agyPrewarmClaimsBlankSessionReusesWarmPoolDiscoveryAndClosesUnclaimedSession() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var spawns = 0
        var sessionNewCount = 0
        var sessionCloseCount = 0
        var oneShotModelCalls = 0
        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            commandRunner = OneShotCommandRunner { _, _, _, _, _, _ ->
                oneShotModelCalls++
                CommandCaptureResult(0, "fallback-model\tFallback", "")
            },
            processFactory = LineProcessFactory { opts ->
                spawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"resume":{},"close":{}}}}}""")
                            "session/new" -> {
                                sessionNewCount++
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"prewarm-sid-$sessionNewCount","configOptions":[{"id":"model","category":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini Neon"},{"value":"claude-opus-4-6","name":"Claude Opus 4.6"}]},{"id":"thought_level","category":"thought_level","currentValue":"high","options":[{"value":"low","name":"Low"},{"value":"high","name":"High"},{"value":"xhigh","name":"XHigh"}]}]}}""")
                            }
                            "session/close" -> {
                                sessionCloseCount++
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                            "session/prompt" -> {
                                val sid = obj["params"]?.jsonObject?.get("sessionId")?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$sid","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Reused $sid"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )

        // 1. Prewarm spawns 1 process and pre-creates 1 blank session with configOptions models
        assertTrue(driver.prewarm(cwd = "/repo", config = SingleCliBackendConfig()))
        assertEquals(1, spawns)
        assertEquals(1, sessionNewCount)

        // 2. discoverModels() borrows warm pool directly: 0 extra spawns, 0 `agy models` invocations
        val discovered = driver.discoverModels(SingleCliBackendConfig())
        assertEquals(0, oneShotModelCalls, "discoverModels must reuse prewarmed ACP configOptions without running agy models")
        assertEquals(1, spawns)
        assertEquals(listOf("gemini-4-neon", "claude-opus-4-6"), discovered.map { it.id })
        assertEquals(1_048_576, discovered[0].contextWindow)
        assertEquals(200_000, discovered[1].contextWindow)

        // 3. Turn 1 claims the prewarmed blank session with 0 additional session/new RPCs!
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = discovered[0],
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("hi", timestamp = 1L).toAgentMessage()),
                promptText = "hi",
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, spawns)
        assertEquals(1, sessionNewCount, "Turn 1 must claim prewarmed session without issuing another session/new")
        assertEquals("prewarm-sid-1", out.remoteSessionId)
        assertEquals("Reused prewarm-sid-1", out.messages.last().asAssistantOrNull()?.textContent())
        driver.close()
        pool.closeAll()

        // 4. Closing a prewarmed driver whose blank session was NEVER claimed sends session/close cleanly
        val pool2 = CliProcessPool(enableBackgroundReaper = false)
        val driver2 = AgyCliDriver(
            processPool = pool2,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"close":{}}}}}""")
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"unclaimed-sid"}}""")
                            "session/close" -> {
                                sessionCloseCount++
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                        }
                    },
                )
            },
        )
        assertTrue(driver2.prewarm(cwd = "/repo", config = SingleCliBackendConfig()))
        driver2.close()
        pool2.closeAll()
        assertEquals(1, sessionCloseCount, "Unclaimed prewarmed session must be closed on connection teardown")
    }

    @Test
    fun claudePrewarmReusesWarmPoolForDiscoveryAndFirstTurn() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var spawns = 0
        val driver = ClaudeStreamJsonDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/claude" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                spawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "control_request" -> {
                                val reqId = obj["request_id"]?.jsonPrimitive?.contentOrNull ?: "r"
                                val sub = obj["request"]?.jsonObject?.get("subtype")?.jsonPrimitive?.contentOrNull
                                if (sub == "initialize") {
                                    emitStdout("""{"type":"control_response","response":{"subtype":"success","request_id":"$reqId","response":{"models":[{"value":"claude-opus-4-6","displayName":"Opus 4.6","supportedEffortLevels":["low","medium","high","max"]}]}}}""")
                                } else {
                                    emitStdout("""{"type":"control_response","response":{"subtype":"success","request_id":"$reqId","response":{}}}""")
                                }
                            }
                            "user" -> {
                                emitStdout("""{"type":"system","subtype":"init","session_id":"claude-warm-1","model":"claude-opus-4-6"}""")
                                emitStdout("""{"type":"assistant","message":{"content":[{"type":"text","text":"Warm Claude reply"}]}}""")
                                emitStdout("""{"type":"result","subtype":"success","session_id":"claude-warm-1","is_error":false}""")
                            }
                        }
                    },
                )
            },
        )

        assertTrue(driver.prewarm(cwd = "/repo", config = SingleCliBackendConfig()))
        assertEquals(1, spawns)

        val models = driver.discoverModels(SingleCliBackendConfig())
        assertEquals(1, spawns, "Claude discoverModels must reuse prewarmed connection (0 extra spawns)")
        assertEquals(listOf("claude-opus-4-6"), models.map { it.id })

        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = models.first(),
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("hello", timestamp = 1L).toAgentMessage()),
                promptText = "hello",
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, spawns, "Claude Turn 1 must reuse prewarmed bidirectional process")
        assertEquals("claude-warm-1", out.remoteSessionId)
        assertEquals("Warm Claude reply", out.messages.last().asAssistantOrNull()?.textContent())
        driver.close()
        pool.closeAll()
    }

    @Test
    fun acpCodexAndClaudeDriversRetryOnceOnWarmPoolCrashBeforeOutput() = runTest {
        // 1. ACP driver retries once when reused warm process dies before emitting assistant output
        val acpPool = CliProcessPool(enableBackgroundReaper = false)
        var acpSpawns = 0
        val acpDriver = AcpCliDriver(
            providerId = KnownProvider.ACP_CLI,
            api = KnownApi.CLI_ACP,
            defaultCommand = "fake-acp",
            processPool = acpPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/fake-acp" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                val inst = ++acpSpawns
                var prompts = 0
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (obj["method"]?.jsonPrimitive?.contentOrNull) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}}""")
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"acp-s-$inst"}}""")
                            "session/load" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            "session/prompt" -> {
                                prompts++
                                if (inst == 1 && prompts == 2) {
                                    finish(137)
                                } else {
                                    emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"acp-s-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"ACP_OK_$inst"}}}}""")
                                    emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                                }
                            }
                        }
                    },
                )
            },
        )
        val acpModel = Model("default", "ACP", KnownApi.CLI_ACP, KnownProvider.ACP_CLI, "")
        val acpOut1 = acpDriver.executeTurn(
            CliTurnRequest("/repo", acpModel, ThinkingLevel.OFF, listOf(UserMessage("t1").toAgentMessage()), "t1"),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, acpSpawns)
        val acpTurn2Events = mutableListOf<AgentEvent>()
        val acpOut2 = acpDriver.executeTurn(
            CliTurnRequest(
                cwd = "/repo",
                model = acpModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("t2").toAgentMessage()),
                promptText = "t2",
                existingBinding = CliSessionBinding(KnownProvider.ACP_CLI, "acp", acpOut1.remoteSessionId!!, null, "leaf1", "/repo", "default"),
            ),
            emit = { acpTurn2Events += it },
            onLiveSteerSink = {},
        )
        assertEquals(2, acpSpawns, "ACP driver must retry once on fresh process after warm process crash")
        assertEquals(StopReason.STOP, acpOut2.messages.last().asAssistantOrNull()?.stopReason)
        assertEquals("ACP_OK_2", acpOut2.messages.last().asAssistantOrNull()?.textContent())
        assertEquals(1, acpTurn2Events.count { it is AgentEvent.AgentStart }, "Retry must not duplicate AgentStart")
        acpDriver.close()
        acpPool.closeAll()

        // 2. Codex driver retries once on warm crash before output
        val codexPool = CliProcessPool(enableBackgroundReaper = false)
        var codexSpawns = 0
        val codexDriver = CodexAppServerDriver(
            processPool = codexPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/codex" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                val inst = ++codexSpawns
                var turns = 0
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (obj["method"]?.jsonPrimitive?.contentOrNull) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-1"}}}""")
                            "thread/resume" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-1"}}}""")
                            "turn/start" -> {
                                turns++
                                if (inst == 1 && turns == 2) {
                                    finish(137)
                                } else {
                                    emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-$inst-$turns"}}}""")
                                    emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"th-1","delta":"CODEX_OK_$inst"}}""")
                                    emitStdout("""{"method":"turn/completed","params":{"threadId":"th-1","turn":{"id":"turn-$inst-$turns","status":"completed"}}}""")
                                }
                            }
                        }
                    },
                )
            },
        )
        val codexModel = Model("default", "Codex", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "")
        val cOut1 = codexDriver.executeTurn(
            CliTurnRequest("/repo", codexModel, ThinkingLevel.OFF, listOf(UserMessage("t1").toAgentMessage()), "t1"),
            emit = {},
            onLiveSteerSink = {},
        )
        val cOut2 = codexDriver.executeTurn(
            CliTurnRequest(
                cwd = "/repo",
                model = codexModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("t2").toAgentMessage()),
                promptText = "t2",
                existingBinding = CliSessionBinding(KnownProvider.CODEX_CLI, "codex-app-server", cOut1.remoteSessionId!!, cOut1.lastTurnId, "l1", "/repo", "default"),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(2, codexSpawns, "Codex driver must retry once on fresh process after warm crash")
        assertEquals(StopReason.STOP, cOut2.messages.last().asAssistantOrNull()?.stopReason)
        assertEquals("CODEX_OK_2", cOut2.messages.last().asAssistantOrNull()?.textContent())
        codexDriver.close()
        codexPool.closeAll()

        // 3. Claude driver retries once on warm crash before output
        val claudePool = CliProcessPool(enableBackgroundReaper = false)
        var claudeSpawns = 0
        val claudeDriver = ClaudeStreamJsonDriver(
            processPool = claudePool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/claude" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                val inst = ++claudeSpawns
                var turns = 0
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        if (obj["type"]?.jsonPrimitive?.contentOrNull == "user") {
                            turns++
                            if (inst == 1 && turns == 2) {
                                finish(137)
                            } else {
                                emitStdout("""{"type":"system","subtype":"init","session_id":"cl-1","model":"claude-opus-4-6"}""")
                                emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"CLAUDE_OK_$inst"}}}""")
                                emitStdout("""{"type":"result","subtype":"success","session_id":"cl-1","is_error":false}""")
                            }
                        }
                    },
                )
            },
        )
        val claudeModel = Model("default", "Claude", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "")
        val clOut1 = claudeDriver.executeTurn(
            CliTurnRequest("/repo", claudeModel, ThinkingLevel.OFF, listOf(UserMessage("t1").toAgentMessage()), "t1"),
            emit = {},
            onLiveSteerSink = {},
        )
        val clOut2 = claudeDriver.executeTurn(
            CliTurnRequest(
                cwd = "/repo",
                model = claudeModel,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("t2").toAgentMessage()),
                promptText = "t2",
                existingBinding = CliSessionBinding(KnownProvider.CLAUDE_CLI, "claude-stream-json", clOut1.remoteSessionId!!, null, "l1", "/repo", "default"),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(2, claudeSpawns, "Claude driver must retry once on fresh process after warm crash")
        assertEquals(StopReason.STOP, clOut2.messages.last().asAssistantOrNull()?.stopReason)
        assertEquals("CLAUDE_OK_2", clOut2.messages.last().asAssistantOrNull()?.textContent())
        claudeDriver.close()
        claudePool.closeAll()
    }

    @Test
    fun prewarmedDriversPreserveDebugLogSinkCacheCodexModelsMatchClaudeFingerprintAndReuseWarmProbe() = runTest {
        // 1. Codex prewarm caches model/list (0 extra RPCs on discoverModels), reuses warm probe (0 one-shot commands),
        //    and attaches Turn 1 debugLogSink dynamically even when prewarm had debugLogSink = null!
        val codexPool = CliProcessPool(enableBackgroundReaper = false)
        var codexModelListRpcs = 0
        var oneShotCmds = 0
        val codexDriver = CodexAppServerDriver(
            processPool = codexPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/codex" },
            platformSupported = { true },
            commandRunner = OneShotCommandRunner { _, _, _, _, _, _ ->
                oneShotCmds++
                CommandCaptureResult(0, "codex 0.177.4", "")
            },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (obj["method"]?.jsonPrimitive?.contentOrNull) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex-cli 0.177.4"}}""")
                            "model/list" -> {
                                codexModelListRpcs++
                                emitStdout("""{"id":$id,"result":{"data":[{"id":"gpt-6-luna","displayName":"GPT-6-Luna","isDefault":true}]}}""")
                            }
                            "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-dbg"}}}""")
                            "turn/start" -> {
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-dbg"}}}""")
                                emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"th-dbg","delta":"LOGGED_OK"}}""")
                                emitStdout("""{"method":"turn/completed","params":{"threadId":"th-dbg","turn":{"id":"turn-dbg","status":"completed"}}}""")
                            }
                        }
                    },
                )
            },
        )
        assertTrue(codexDriver.prewarm(cwd = "/repo", config = SingleCliBackendConfig()))
        assertEquals(1, codexModelListRpcs)

        val discovered = codexDriver.discoverModels(SingleCliBackendConfig())
        assertEquals(listOf("gpt-6-luna"), discovered.map { it.id })
        assertEquals(1, codexModelListRpcs, "Codex discoverModels must reuse prewarmed cachedDiscoveredModels with 0 extra RPCs")

        val probe = codexDriver.probeStatus(SingleCliBackendConfig())
        assertEquals(CliAvailabilityState.READY, probe.state)
        assertEquals("codex-cli 0.177.4", probe.version)
        assertEquals(0, oneShotCmds, "Codex probeStatus must reuse verified warm pool without spawning --version/login status")

        val loggedLines = mutableListOf<String>()
        codexDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = discovered.first(),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                promptText = "hi",
                debugLogSink = { dir, l -> loggedLines += "$dir $l" },
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertTrue(loggedLines.any { it.startsWith("-> ") && "turn/start" in it }, "Dynamic debugLogSink must capture outbound traffic on prewarmed connection")
        assertTrue(loggedLines.any { it.startsWith("<- ") && "LOGGED_OK" in it }, "Dynamic debugLogSink must capture inbound traffic on prewarmed connection")
        codexDriver.close()
        codexPool.closeAll()

        // 2. Claude prewarm with appendSystemPrompt + explicitSystemPrompt + MCP matches Turn 1 ProcessKey (spawns == 1)
        val claudePool = CliProcessPool(enableBackgroundReaper = false)
        var claudeSpawns = 0
        val claudeDriver = ClaudeStreamJsonDriver(
            processPool = claudePool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/claude" },
            platformSupported = { true },
            tempFileCreator = { _, _, _ -> "/tmp/fake-mcp.json" },
            tempFileDeleter = {},
            processFactory = LineProcessFactory { opts ->
                claudeSpawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                            "control_request" -> {
                                val reqId = obj["request_id"]?.jsonPrimitive?.contentOrNull ?: "r"
                                emitStdout("""{"type":"control_response","response":{"subtype":"success","request_id":"$reqId","response":{"models":[{"value":"claude-opus-4-6","displayName":"Opus 4.6"}]}}}""")
                            }
                            "user" -> {
                                emitStdout("""{"type":"system","subtype":"init","session_id":"cl-match-1","model":"claude-opus-4-6"}""")
                                emitStdout("""{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"MATCHED"}}}""")
                                emitStdout("""{"type":"result","subtype":"success","session_id":"cl-match-1","is_error":false}""")
                            }
                        }
                    },
                )
            },
        )
        val mcpSpecs = listOf(CliMcpServerSpec(name = "docs", transport = "http", url = "https://mcp.example"))
        assertTrue(
            claudeDriver.prewarm(
                cwd = "/repo",
                config = SingleCliBackendConfig(),
                explicitSystemPrompt = "Be precise",
                appendSystemPrompt = listOf("Be terse"),
                mcpMode = dev.pik.cli.config.CliMcpMode.MERGE_PI,
                forwardedMcpServers = mcpSpecs,
            ),
        )
        assertEquals(1, claudeSpawns)
        val claudeDebugLogs = mutableListOf<String>()
        val clOut = claudeDriver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = Model("default", "Claude", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, ""),
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                promptText = "hi",
                explicitSystemPrompt = "Be precise",
                appendSystemPrompt = listOf("Be terse"),
                mcpMode = dev.pik.cli.config.CliMcpMode.MERGE_PI,
                forwardedMcpServers = mcpSpecs,
                debugLogSink = { dir, l -> claudeDebugLogs += "$dir $l" },
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, claudeSpawns, "Claude Turn 1 with matching system prompt & MCP must reuse prewarmed process without eviction")
        assertEquals("MATCHED", clOut.messages.last().asAssistantOrNull()?.textContent())
        assertTrue(claudeDebugLogs.any { it.startsWith("-> ") } && claudeDebugLogs.any { it.startsWith("<- ") })
        claudeDriver.close()
        claudePool.closeAll()
    }

    @Test
    fun agyStreamJson164ProtocolParsesInitStepUpdatesToolsUsageAndErrorsWithoutDashP() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var capturedArgs: List<String> = emptyList()
        var capturedStdin: String? = null
        val toolEvents = mutableListOf<String>()

        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                capturedArgs = opts.args
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        capturedStdin = line
                        emitStdout("""{"event":"init","conversation_id":"conv-164","init":{"model":"gemini-4-carbon","cwd":"/repo"}}""")
                        emitStdout("""{"event":"step_update","step_update":{"conversation_id":"conv-164","step_index":1,"state":"ACTIVE","step_type":"tool","tool_name":"run_command","tool_info":{"name":"run_command","parameters":{"CommandLine":"echo HI"}}}}""")
                        emitStdout("""{"event":"step_update","step_update":{"conversation_id":"conv-164","step_index":1,"state":"DONE","step_type":"tool","tool_name":"run_command","tool_info":{"name":"run_command","parameters":{"CommandLine":"echo HI"},"output":"Command exited with code 0.\n\nCommand output:\nHI\n"}}}""")
                        emitStdout("""{"event":"step_update","step_update":{"conversation_id":"conv-164","step_index":2,"state":"ACTIVE","step_type":"agent_response","thinking_delta":"Checking...","text_delta":"STREAM_"}}""")
                        emitStdout("""{"event":"step_update","step_update":{"conversation_id":"conv-164","step_index":2,"state":"DONE","step_type":"agent_response","text_delta":"OK"}}""")
                        emitStdout("""{"event":"result","result":{"conversation_id":"conv-164","status":"SUCCESS","response":"STREAM_OK","usage":{"input_tokens":1200,"output_tokens":25,"thinking_tokens":10,"cache_read_tokens":800,"total_tokens":2025}}}""")
                        finish(0)
                    },
                )
            },
        )

        val model = Model("gemini-4-carbon", "Gemini Carbon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.LOW,
                initialPrompts = listOf(UserMessage("run echo").toAgentMessage()),
                promptText = "run echo",
                explicitSystemPrompt = "Be terse",
                permissionPolicy = CliPermissionPolicy.YOLO,
                backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.STREAM_JSON),
            ),
            emit = { ev ->
                when (ev) {
                    is dev.pik.agent.AgentEvent.ToolExecutionStart -> toolEvents += "START:${ev.toolName}"
                    is dev.pik.agent.AgentEvent.ToolExecutionEnd -> toolEvents += "END:${ev.toolName}:err=${ev.isError}"
                    else -> Unit
                }
            },
            onLiveSteerSink = {},
        )

        assertFalse("-p" in capturedArgs, "agy 1.6.4 --input-format stream-json must not pass conflicting -p flag")
        assertTrue("--input-format" in capturedArgs && "--output-format" in capturedArgs)
        val stdinObj = PikAiJson.parseToJsonElement(capturedStdin!!).jsonObject
        assertEquals("user", stdinObj["event"]?.jsonPrimitive?.contentOrNull, "agy 1.6.4 requires event=user input envelope")
        val content = stdinObj["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
        assertTrue("Be terse" in content && "run echo" in content)
        assertEquals("conv-164", out.remoteSessionId)
        assertEquals("gemini-4-carbon", out.resolvedModel)
        assertEquals(listOf("START:bash", "END:bash:err=false"), toolEvents)
        val asst = out.messages.last().asAssistantOrNull()!!
        assertEquals("STREAM_OK", asst.textContent())
        assertEquals(1200L, asst.usage.input)
        assertEquals(25L, asst.usage.output)
        assertEquals(800L, asst.usage.cacheRead)
        assertEquals(10L, asst.usage.reasoning)
        assertEquals(2025L, asst.usage.totalTokens)
        driver.close()
        pool.closeAll()
    }

    @Test
    fun agyAcpZeroDriftModelsPrewarmMcpNativeSystemPromptAndZeroTurn1SetupRpcs() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var spawns = 0
        var sessionNewCount = 0
        var sessionCloseCount = 0
        val sessionNewPayloads = mutableListOf<JsonObject>()
        val setConfigCalls = mutableListOf<Pair<String, String>>()
        var capturedPromptText: String? = null
        var curModel = "gemini-4-neon"
        var curThought = "high"

        fun configOpts(): String {
            val thought = if (curModel.startsWith("claude") || curModel == "gemini-4-carbon") {
                """[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"}]"""
            } else {
                """[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"},{"value":"xhigh","name":"Extra"}]"""
            }
            return """[
                {"id":"model","category":"model","currentValue":"$curModel","options":[{"value":"gemini-4-neon","name":"Gemini Neon"},{"value":"gemini-4-carbon","name":"Gemini Carbon"},{"value":"gemini-pro-orchestrator","name":"Orchestrator (Carbon)"},{"value":"claude-opus-5-5","name":"Claude Opus 5.5"}]},
                {"id":"thought_level","category":"thought_level","currentValue":"$curThought","options":$thought},
                {"id":"mode","category":"mode","currentValue":"default","options":[{"value":"default","name":"Default"},{"value":"accept-edits","name":"Accept edits"},{"value":"plan","name":"Plan"}]}
            ]"""
        }

        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            commandRunner = OneShotCommandRunner { _, _, _, _, _, _ ->
                error("One-shot command runner must not be called when warm ACP pool handles discovery/probe")
            },
            processFactory = LineProcessFactory { opts ->
                spawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
                        when (method) {
                            "initialize" -> emitStdout(
                                """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.6.4"},"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"resume":{},"close":{},"fork":{}},"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}}}""",
                            )
                            "session/new" -> {
                                sessionNewCount++
                                sessionNewPayloads += params
                                emitStdout(
                                    """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-pre-$sessionNewCount","models":{"currentModelId":"gemini-4-neon-high","availableModels":[
                                        {"modelId":"gemini-4-neon-high","name":"Gemini Neon (High)"},
                                        {"modelId":"gemini-4-neon-xhigh","name":"Gemini Neon (XHigh)"},
                                        {"modelId":"gemini-4-neon-low","name":"Gemini Neon (Low)"},
                                        {"modelId":"gemini-4-carbon-low","name":"Gemini Carbon (Low)"},
                                        {"modelId":"gemini-4-carbon-high","name":"Gemini Carbon (High)"},
                                        {"modelId":"gemini-pro-orchestrator","name":"Orchestrator (Carbon)"},
                                        {"modelId":"claude-opus-5-5-low","name":"Claude Opus 5.5 (Low)"},
                                        {"modelId":"claude-opus-5-5-medium","name":"Claude Opus 5.5 (Medium)"},
                                        {"modelId":"claude-opus-5-5-high","name":"Claude Opus 5.5 (High)"}
                                    ]},"configOptions":${configOpts()}}}""",
                                )
                            }
                            "session/set_config_option" -> {
                                val cid = params["configId"]!!.jsonPrimitive.content
                                val value = params["value"]!!.jsonPrimitive.content
                                setConfigCalls += cid to value
                                if (cid == "model") curModel = value
                                if (cid == "thought_level") curThought = value
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"configOptions":${configOpts()}}}""")
                            }
                            "session/close" -> {
                                sessionCloseCount++
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                            "session/prompt" -> {
                                val arr = params["prompt"] as? kotlinx.serialization.json.JsonArray
                                capturedPromptText = arr?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"${params["sessionId"]!!.jsonPrimitive.content}","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"PREWARM_PERFECT"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )

        val mcp = listOf(CliMcpServerSpec("docs", "http", url = "https://docs.example/mcp"))
        assertTrue(
            driver.prewarm(
                cwd = "/repo",
                config = SingleCliBackendConfig(),
                permissionPolicy = CliPermissionPolicy.YOLO,
                explicitSystemPrompt = "Follow strict rules",
                mcpMode = dev.pik.cli.config.CliMcpMode.MERGE_PI,
                forwardedMcpServers = mcp,
                initialModelId = "claude-opus-5-5",
                initialThinkingLevel = ThinkingLevel.LOW,
            ),
        )
        assertEquals(1, spawns)
        assertEquals(1, sessionNewCount)
        assertEquals(listOf("model" to "claude-opus-5-5", "thought_level" to "low"), setConfigCalls)
        // Verify prewarm forwarded MCP servers AND native `_meta.antigravity.systemPrompt.append`
        assertTrue(sessionNewPayloads.first()["mcpServers"].toString().contains("docs"))
        val metaAppend = sessionNewPayloads.first()["_meta"]!!.jsonObject["antigravity"]!!.jsonObject["systemPrompt"]!!.jsonObject["append"]!!.jsonPrimitive.content
        assertEquals("Follow strict rules", metaAppend)

        // Discover models from warm pool -> exact per-model capabilities with ZERO drift (no xhigh on claude, no reasoning on orchestrator)
        val models = driver.discoverModels(SingleCliBackendConfig())
        assertEquals(4, models.size)
        val byId = models.associateBy { it.id }
        assertEquals(listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.XHIGH), availableThinkingLevels(byId["gemini-4-neon"]!!))
        assertEquals(listOf(ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH), availableThinkingLevels(byId["claude-opus-5-5"]!!))
        assertEquals(listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH), availableThinkingLevels(byId["gemini-4-carbon"]!!))
        assertFalse(byId["gemini-pro-orchestrator"]!!.reasoning)
        assertNull(byId["gemini-pro-orchestrator"]!!.thinkingLevelMap)

        // Probe status reuses warm pool with 0 one-shot commands
        val st = driver.probeStatus(SingleCliBackendConfig())
        assertTrue(st.isReady)
        assertEquals("1.6.4", st.version)

        // Turn 1 with matching MCP, system prompt, model, and thinking level -> 0 session/new and 0 set_config_option RPCs!
        setConfigCalls.clear()
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = byId["claude-opus-5-5"]!!,
                thinkingLevel = ThinkingLevel.LOW,
                initialPrompts = listOf(UserMessage("hello").toAgentMessage()),
                promptText = "hello",
                explicitSystemPrompt = "Follow strict rules",
                permissionPolicy = CliPermissionPolicy.YOLO,
                mcpMode = dev.pik.cli.config.CliMcpMode.MERGE_PI,
                forwardedMcpServers = mcp,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, spawns)
        assertEquals(1, sessionNewCount, "Turn 1 must claim prewarmed MCP session without creating a second session")
        assertEquals(emptyList(), setConfigCalls, "Turn 1 must emit 0 set_config_option RPCs when prewarm already matched")
        assertEquals("hello", capturedPromptText, "Native systemPrompt.append must not duplicate <system_instructions> into user text")
        assertEquals("PREWARM_PERFECT", out.messages.last().asAssistantOrNull()?.textContent())
        assertEquals(0, sessionCloseCount)

        driver.close()
        pool.closeAll()
    }

    @Test
    fun agyOffThinkingPreservesServerDefaultConfigOptionUpdateAndZeroDomIdleSkip() = runTest {
        // 1. FastJsonStreamScanner.isIgnorableIdleAcpNotification invariants
        assertTrue(
            dev.pik.cli.process.FastJsonStreamScanner.isIgnorableIdleAcpNotification(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"hist"}}}}""",
            ),
        )
        assertFalse(
            dev.pik.cli.process.FastJsonStreamScanner.isIgnorableIdleAcpNotification(
                """{"jsonrpc":"2.0","id":7,"result":{"sessionId":"s1"}}""",
            ),
            "Must never skip JSON-RPC responses carrying an id",
        )
        assertFalse(
            dev.pik.cli.process.FastJsonStreamScanner.isIgnorableIdleAcpNotification(
                """{"jsonrpc":"2.0","id":"perm-1","method":"session/request_permission","params":{}}""",
            ),
            "Must never skip server requests carrying an id",
        )
        assertFalse(
            dev.pik.cli.process.FastJsonStreamScanner.isIgnorableIdleAcpNotification(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"config_option_update","configOptions":[]}}}""",
            ),
            "Must never skip config_option_update notifications",
        )

        // 2. Concrete AGY model + ThinkingLevel.OFF must NOT clobber server default `high` down to `low`,
        //    and async `config_option_update` must refresh cached options cleanly.
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val setConfigCalls = mutableListOf<Pair<String, String>>()
        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        val params = obj["params"] as? JsonObject ?: JsonObject(emptyMap())
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1}}""")
                            "session/new" -> emitStdout(
                                """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"s-off","configOptions":[
                                    {"id":"model","category":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini Neon"}]},
                                    {"id":"thought_level","category":"thought_level","currentValue":"high","options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"},{"value":"xhigh","name":"Extra"}]}
                                ]}}""",
                            )
                            "session/set_config_option" -> {
                                setConfigCalls += params["configId"]!!.jsonPrimitive.content to params["value"]!!.jsonPrimitive.content
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
                            }
                            "session/prompt" -> {
                                // Emit async config_option_update shifting thought_level -> medium, followed by text
                                emitStdout(
                                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-off","update":{"sessionUpdate":"config_option_update","configOptions":[
                                        {"id":"model","category":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini Neon"}]},
                                        {"id":"thought_level","category":"thought_level","currentValue":"medium","options":[{"value":"low","name":"Low"},{"value":"medium","name":"Medium"},{"value":"high","name":"High"},{"value":"xhigh","name":"Extra"}]}
                                    ]}}}""",
                                )
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-off","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"OK"}}}}""")
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
                            }
                        }
                    },
                )
            },
        )
        val neon = Model("gemini-4-neon", "Gemini Neon (AGY CLI)", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", reasoning = true)
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = neon,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                promptText = "hi",
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(emptyList(), setConfigCalls, "ThinkingLevel.OFF must not downgrade server default high to low when off/none is unsupported")
        assertEquals("gemini-4-neon-high", out.resolvedModel)

        // Turn 2 requesting MEDIUM must see the updated `medium` from config_option_update -> 0 RPCs!
        driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = neon,
                thinkingLevel = ThinkingLevel.MEDIUM,
                initialPrompts = listOf(UserMessage("hi2").toAgentMessage()),
                promptText = "hi2",
                existingBinding = CliSessionBinding(KnownProvider.AGY_CLI, "agy-acp", "s-off", null, "l1", "/repo", "gemini-4-neon"),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(emptyList(), setConfigCalls, "config_option_update must have refreshed cached thought_level to medium")

        // 3. AGY tool normalization + Windows leading-slash drive cleanup
        val normEdit = dev.pik.cli.normalize.CliToolNormalizer.normalizeToolCall(
            vendor = "agy",
            rawName = "sed_file",
            rawArgs = PikAiJson.parseToJsonElement("""{"path":"/C:/Users/demo/App.kt"}""").jsonObject,
        )
        assertEquals("edit", normEdit.toolName)
        assertEquals("C:/Users/demo/App.kt", normEdit.args["path"]?.jsonPrimitive?.contentOrNull)

        val normWeb = dev.pik.cli.normalize.CliToolNormalizer.normalizeToolCall(
            vendor = "agy",
            rawName = "search_web",
            rawArgs = PikAiJson.parseToJsonElement("""{"query":"kotlin multiplatform"}""").jsonObject,
        )
        assertEquals("web", normWeb.toolName)
        assertEquals("kotlin multiplatform", normWeb.args["summary"]?.jsonPrimitive?.contentOrNull)

        val normCmdStatus = dev.pik.cli.normalize.CliToolNormalizer.normalizeToolCall(
            vendor = "agy",
            rawName = "command_status",
            rawArgs = PikAiJson.parseToJsonElement("""{"CommandId":"cmd-42"}""").jsonObject,
        )
        assertEquals("task", normCmdStatus.toolName)
        assertEquals("cmd-42", normCmdStatus.args["taskId"]?.jsonPrimitive?.contentOrNull)

        driver.close()
        pool.closeAll()
    }

    @Test
    fun agyConcurrentPrewarmDiscoverModelsAndProbeStatusShareSingleAcpSpawn() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var acpSpawns = 0
        var oneShotRuns = 0
        val sessionNewGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sessionNewStarted = kotlinx.coroutines.CompletableDeferred<Unit>()

        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            commandRunner = OneShotCommandRunner { _, _, _, _, _, _ ->
                oneShotRuns++
                CommandCaptureResult(0, "", "")
            },
            processFactory = LineProcessFactory { opts ->
                acpSpawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.6.4"}}}""")
                            "session/new" -> {
                                sessionNewStarted.complete(Unit)
                                launch {
                                    sessionNewGate.await()
                                    emitStdout(
                                        """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"shared-1","models":{"currentModelId":"gemini-4-neon-high","availableModels":[{"modelId":"gemini-4-neon-high","name":"Gemini Neon (High)"},{"modelId":"claude-opus-5-5-low","name":"Claude Opus 5.5 (Low)"}]}}}""",
                                    )
                                }
                            }
                        }
                    },
                )
            },
        )

        val prewarmJob = async { driver.prewarm("/repo", SingleCliBackendConfig()) }
        sessionNewStarted.await()
        val discoverJob = async { driver.discoverModels(SingleCliBackendConfig()) }
        val probeJob = async { driver.probeStatus(SingleCliBackendConfig()) }
        // Release the single ACP session/new handshake; all three callers must share the exact same warm connection!
        sessionNewGate.complete(Unit)

        assertTrue(prewarmJob.await())
        val models = discoverJob.await()
        val probe = probeJob.await()

        assertEquals(1, acpSpawns, "Concurrent prewarm + discoverModels + probeStatus must spawn only 1 ACP process")
        assertEquals(0, oneShotRuns, "Concurrent discoverModels/probeStatus must await in-flight prewarm instead of spawning one-shot CLI commands")
        assertEquals(listOf("gemini-4-neon", "claude-opus-5-5"), models.map { it.id })
        assertTrue(probe.isReady)
        assertEquals("1.6.4", probe.version)

        driver.close()
        pool.closeAll()
    }

    @Test
    fun agyAndCodexForceRefreshBypassStaleWarmPoolModelsAndResyncPool() = runTest {
        // 1. AGY: prewarm caches partial 2-model snapshot; non-forced discovery borrows warm pool,
        //    forceRefresh=true bypasses warm pool to query live `agy models` and updates warm pool.
        val agyPool = CliProcessPool(enableBackgroundReaper = false)
        var agyOneShotRuns = 0
        val agyDriver = AgyCliDriver(
            processPool = agyPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            commandRunner = OneShotCommandRunner { _, args, _, _, _, _ ->
                if (args == listOf("models")) {
                    agyOneShotRuns++
                    CommandCaptureResult(
                        exitCode = 0,
                        stdout = """
                            gemini-4-neon-high	Gemini Neon (High)
                            gemini-4-neon-xhigh	Gemini Neon (XHigh)
                            gemini-4-carbon-high	Gemini Carbon (High)
                            gemini-helium-high	Gemini Helium (High)
                            gemini-pro-orchestrator-neon	Orchestrator (Neon)
                            claude-opus-5-5-high	Claude Opus 5.5 (High)
                        """.trimIndent(),
                        stderr = "",
                    )
                } else {
                    CommandCaptureResult(0, "ok", "")
                }
            },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity ACP Server","version":"1.6.7"}}}""")
                            "session/new" -> emitStdout(
                                """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-partial","models":{"currentModelId":"gemini-helium-high","availableModels":[{"modelId":"gemini-helium-high","name":"Gemini Helium (High)"},{"modelId":"claude-opus-5-5-high","name":"Claude Opus 5.5 (High)"}]}}}""",
                            )
                        }
                    },
                )
            },
        )

        assertTrue(agyDriver.prewarm("/repo", SingleCliBackendConfig()))
        val warmBefore = agyDriver.discoverModels(SingleCliBackendConfig(), forceRefresh = false)
        assertEquals(listOf("gemini-helium", "claude-opus-5-5"), warmBefore.map { it.id })
        assertEquals(0, agyOneShotRuns, "Non-forced discovery must borrow fresh warm pool")

        val forced = agyDriver.discoverModels(SingleCliBackendConfig(), forceRefresh = true)
        assertEquals(
            listOf("gemini-4-neon", "gemini-4-carbon", "gemini-helium", "gemini-pro-orchestrator-neon", "claude-opus-5-5"),
            forced.map { it.id },
        )
        assertEquals(1, agyOneShotRuns, "forceRefresh=true must bypass stale warm pool models")

        // Warm pool is now synchronized: next non-forced call gets all 5 models with 0 extra subprocesses
        val warmAfter = agyDriver.discoverModels(SingleCliBackendConfig(), forceRefresh = false)
        assertEquals(forced.map { it.id }, warmAfter.map { it.id })
        assertEquals(1, agyOneShotRuns, "Warm pool must reflect forced refresh results")
        agyDriver.close()
        agyPool.closeAll()

        // 2. Codex: forceRefresh=true re-queries live `model/list` over existing warm connection (0 extra spawns)
        val codexPool = CliProcessPool(enableBackgroundReaper = false)
        var codexSpawns = 0
        var codexListRpcs = 0
        var codexIncludeSecondModel = false
        val codexDriver = CodexAppServerDriver(
            processPool = codexPool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/codex" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                codexSpawns++
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        val method = obj["method"]?.jsonPrimitive?.contentOrNull
                        val id = obj["id"]?.jsonPrimitive?.contentOrNull
                        when (method) {
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "model/list" -> {
                                codexListRpcs++
                                val second = if (codexIncludeSecondModel) """,{"id":"gpt-6.5-luna","displayName":"GPT-6.5-Luna","hidden":false,"isDefault":false}""" else ""
                                emitStdout("""{"id":$id,"result":{"data":[{"id":"gpt-6-luna","displayName":"GPT-6-Luna","hidden":false,"isDefault":true}$second],"nextCursor":null}}""")
                            }
                        }
                    },
                )
            },
        )

        assertTrue(codexDriver.prewarm("/repo", SingleCliBackendConfig()))
        assertEquals(1, codexSpawns)
        assertEquals(1, codexListRpcs)
        assertEquals(listOf("gpt-6-luna"), codexDriver.discoverModels(SingleCliBackendConfig(), forceRefresh = false).map { it.id })
        assertEquals(1, codexListRpcs, "Non-forced Codex discovery must reuse warm cached model list")

        codexIncludeSecondModel = true
        val codexForced = codexDriver.discoverModels(SingleCliBackendConfig(), forceRefresh = true)
        assertEquals(listOf("gpt-6-luna", "gpt-6.5-luna"), codexForced.map { it.id })
        assertEquals(1, codexSpawns, "Codex forceRefresh must reuse warm connection without spawning a second process")
        assertEquals(2, codexListRpcs, "Codex forceRefresh must send a live model/list RPC")
        assertEquals(
            listOf("gpt-6-luna", "gpt-6.5-luna"),
            codexDriver.discoverModels(SingleCliBackendConfig(), forceRefresh = false).map { it.id },
        )
        assertEquals(2, codexListRpcs, "Updated warm cache must serve subsequent non-forced calls")

        codexDriver.close()
        codexPool.closeAll()
    }
}
