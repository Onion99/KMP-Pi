package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.UserMessage
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.CliProtocolMode
import dev.pik.cli.config.SingleCliBackendConfig
import dev.pik.cli.driver.AcpProtocol
import dev.pik.cli.driver.AgyCliDriver
import dev.pik.cli.driver.ClaudeStreamJsonDriver
import dev.pik.cli.driver.CliTurnRequest
import dev.pik.cli.driver.CodexAppServerDriver
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.LineProcessFactory
import dev.pik.cli.session.CliSessionBinding
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Contract tests for Axis 2: decoupling point-in-time context window occupancy (`contextTokens` +
 * runtime `contextWindow`) from cumulative turn billing usage across Claude, Codex, AGY, and ACP
 * drivers, plus zero-text tool-ending turn usage retention and cache double-counting prevention.
 */
class CliContextAccuracyTests {

    @Test
    fun claude20ToolTurnDecouplesPerStepOccupancyFromCumulativeResultAndCapturesModelUsageWindow() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val liveUpdates = mutableListOf<Pair<Long?, Int?>>()

        val driver = ClaudeStreamJsonDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        if (obj["type"]?.jsonPrimitive?.contentOrNull == "user") {
                            emitStdout("""{"type":"system","subtype":"init","session_id":"cl-20","model":"claude-opus-5-6"}""")
                            // 20 internal tool steps: real context occupancy grows smoothly from 31k to 50k.
                            for (step in 1..20) {
                                val stepCacheRead = 30_000L + step * 900L
                                val stepIn = 500L
                                val stepOut = 500L
                                emitStdout(
                                    """{"type":"assistant","message":{"model":"claude-opus-5-6","usage":{"input_tokens":$stepIn,"output_tokens":$stepOut,"cache_read_input_tokens":$stepCacheRead,"cache_creation_input_tokens":0},"content":[{"type":"tool_use","id":"t-$step","name":"Read","input":{"file_path":"f$step.kt"}}]}}""",
                                )
                                emitStdout(
                                    """{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t-$step","content":"ok $step","is_error":false}]}}""",
                                )
                            }
                            // Final step: actual context occupancy is 52,000 tokens.
                            emitStdout(
                                """{"type":"assistant","message":{"model":"claude-opus-5-6","usage":{"input_tokens":1000,"output_tokens":1000,"cache_read_input_tokens":50000,"cache_creation_input_tokens":0},"content":[{"type":"text","text":"All 20 files checked."}]}}""",
                            )
                            // Final result reports 20-step cumulative billing usage (~1,000,000 tokens) + 1M contextWindow.
                            emitStdout(
                                """{"type":"result","subtype":"success","session_id":"cl-20","is_error":false,"usage":{"input_tokens":11000,"output_tokens":11000,"cache_read_input_tokens":978000,"cache_creation_input_tokens":0},"modelUsage":{"claude-opus-5-6":{"contextWindow":1000000,"maxOutputTokens":64000}}}""",
                            )
                        }
                    },
                )
            },
        )

        val defaultModel = Model("default", "Claude CLI", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "", contextWindow = 200_000)
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = defaultModel,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("Audit 20 files").toAgentMessage()),
                promptText = "Audit 20 files",
                permissionPolicy = CliPermissionPolicy.YOLO,
                onContextUpdate = { tok, win -> liveUpdates += tok to win },
            ),
            emit = {},
            onLiveSteerSink = {},
        )

        val finalAsst = out.messages.last().asAssistantOrNull()
        assertNotNull(finalAsst)
        assertEquals("All 20 files checked.", finalAsst.textContent())
        // Context occupancy MUST be latest single-step (52k), NOT cumulative 1,000k!
        assertEquals(52_000L, finalAsst.usage.contextTokens)
        // Runtime authoritative window from modelUsage MUST override default 200k!
        assertEquals(1_000_000, finalAsst.usage.contextWindow)
        assertEquals(1_000_000, out.resolvedContextWindow)
        // Cumulative billing totals MUST still be preserved for SessionStats!
        assertEquals(1_000_000L, finalAsst.usage.totalTokens)
        assertEquals(11_000L, finalAsst.usage.input)
        assertEquals(978_000L, finalAsst.usage.cacheRead)
        // Live updates streamed mid-turn before result arrived.
        assertTrue(liveUpdates.size >= 20, "Expected live per-step context updates, got ${liveUpdates.size}")
        assertEquals(31_900L, liveUpdates.first().first)
        assertEquals(52_000L to 1_000_000, liveUpdates.last())
        driver.close()
        pool.closeAll()
    }

    @Test
    fun claudeToolEndingTurnWithoutTrailingTextNeverDropsUsage() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val driver = ClaudeStreamJsonDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = { line ->
                        val obj = PikAiJson.parseToJsonElement(line).jsonObject
                        if (obj["type"]?.jsonPrimitive?.contentOrNull == "user") {
                            emitStdout("""{"type":"system","subtype":"init","session_id":"cl-tool-end","model":"claude-opus-5-6"}""")
                            emitStdout(
                                """{"type":"assistant","message":{"model":"claude-opus-5-6","usage":{"input_tokens":200,"output_tokens":100,"cache_read_input_tokens":10000},"content":[{"type":"tool_use","id":"tu-end","name":"Bash","input":{"command":"true"}}]}}""",
                            )
                            emitStdout(
                                """{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tu-end","content":"ok","is_error":false}]}}""",
                            )
                            // Turn ends right after tool_result with NO trailing assistant text block!
                            emitStdout(
                                """{"type":"result","subtype":"success","session_id":"cl-tool-end","is_error":false,"usage":{"input_tokens":200,"output_tokens":100,"cache_read_input_tokens":10000}}""",
                            )
                        }
                    },
                )
            },
        )

        val model = Model("default", "Claude CLI", KnownApi.CLI_CLAUDE, KnownProvider.CLAUDE_CLI, "")
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.OFF,
                initialPrompts = listOf(UserMessage("run").toAgentMessage()),
                promptText = "run",
                permissionPolicy = CliPermissionPolicy.YOLO,
            ),
            emit = {},
            onLiveSteerSink = {},
        )

        val finalAsst = out.messages.lastOrNull { it.role == "assistant" }?.asAssistantOrNull()
        assertNotNull(finalAsst, "Tool-ending turn with usage must still persist final AssistantMessage with usage")
        assertEquals(StopReason.STOP, finalAsst.stopReason)
        assertEquals(10_300L, finalAsst.usage.contextTokens)
        assertEquals(10_300L, finalAsst.usage.totalTokens)
        driver.close()
        pool.closeAll()
    }

    @Test
    fun codexAppServerTracksPerTurnBillingDeltaModelContextWindowAndMidTurnCompaction() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        var turnNum = 0
        var remoteCompactedCalls = 0
        val liveUpdates = mutableListOf<Pair<Long?, Int?>>()

        val driver = CodexAppServerDriver(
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
                            "initialize" -> emitStdout("""{"id":$id,"result":{"userAgent":"codex/0.177.4"}}""")
                            "thread/start" -> emitStdout("""{"id":$id,"result":{"thread":{"id":"th-ctx-1"},"model":"gpt-6-luna"}}""")
                            "turn/start" -> {
                                turnNum++
                                emitStdout("""{"id":$id,"result":{"turn":{"id":"turn-$turnNum"}}}""")
                                when (turnNum) {
                                    1 -> {
                                        // Turn 1: 2 tool steps + final answer.
                                        // Step 1: last=40k (rawIn=39k, cached=30k, out=1k), total=40k
                                        emitStdout("""{"method":"thread/tokenUsage/updated","params":{"threadId":"th-ctx-1","turnId":"turn-1","tokenUsage":{"modelContextWindow":400000,"last":{"inputTokens":39000,"cachedInputTokens":30000,"outputTokens":1000,"totalTokens":40000},"total":{"inputTokens":39000,"cachedInputTokens":30000,"outputTokens":1000,"totalTokens":40000}}}}""")
                                        // Step 2: last=55k (rawIn=53k, cached=45k, out=2k), total=95k
                                        emitStdout("""{"method":"thread/tokenUsage/updated","params":{"threadId":"th-ctx-1","turnId":"turn-1","tokenUsage":{"modelContextWindow":400000,"last":{"inputTokens":53000,"cachedInputTokens":45000,"outputTokens":2000,"totalTokens":55000},"total":{"inputTokens":92000,"cachedInputTokens":75000,"outputTokens":3000,"totalTokens":95000}}}}""")
                                        emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"th-ctx-1","delta":"Turn 1 done"}}""")
                                        emitStdout("""{"method":"turn/completed","params":{"threadId":"th-ctx-1","turn":{"id":"turn-1","status":"completed"}}}""")
                                    }
                                    2 -> {
                                        // Turn 2 on same thread: single step last=65k (rawIn=62k, cached=50k, out=3k), thread total=160k.
                                        // Per-turn delta MUST be 160k - 95k = 65k (NOT 160k!).
                                        emitStdout("""{"method":"thread/tokenUsage/updated","params":{"threadId":"th-ctx-1","turnId":"turn-2","tokenUsage":{"modelContextWindow":400000,"last":{"inputTokens":62000,"cachedInputTokens":50000,"outputTokens":3000,"totalTokens":65000},"total":{"inputTokens":154000,"cachedInputTokens":125000,"outputTokens":6000,"totalTokens":160000}}}}""")
                                        emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"th-ctx-1","delta":"Turn 2 done"}}""")
                                        emitStdout("""{"method":"turn/completed","params":{"threadId":"th-ctx-1","turn":{"id":"turn-2","status":"completed"}}}""")
                                    }
                                    3 -> {
                                        // Turn 3: mid-turn remote compaction then post-compaction usage (18k).
                                        emitStdout("""{"method":"thread/compacted","params":{"threadId":"th-ctx-1"}}""")
                                        emitStdout("""{"method":"thread/tokenUsage/updated","params":{"threadId":"th-ctx-1","turnId":"turn-3","tokenUsage":{"modelContextWindow":400000,"last":{"inputTokens":17000,"cachedInputTokens":5000,"outputTokens":1000,"totalTokens":18000},"total":{"inputTokens":17000,"cachedInputTokens":5000,"outputTokens":1000,"totalTokens":18000}}}}""")
                                        emitStdout("""{"method":"item/agentMessage/delta","params":{"threadId":"th-ctx-1","delta":"Turn 3 compacted"}}""")
                                        emitStdout("""{"method":"turn/completed","params":{"threadId":"th-ctx-1","turn":{"id":"turn-3","status":"completed"}}}""")
                                    }
                                }
                            }
                        }
                    },
                )
            },
        )

        val model = Model("default", "Codex CLI", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "", contextWindow = 272_000)

        // Turn 1
        val out1 = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("T1").toAgentMessage()),
                promptText = "T1",
                permissionPolicy = CliPermissionPolicy.YOLO,
                onContextUpdate = { tok, win -> liveUpdates += tok to win },
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        val u1 = out1.messages.last().asAssistantOrNull()!!.usage
        assertEquals(55_000L, u1.contextTokens, "Turn 1 context occupancy must come from last")
        assertEquals(400_000, u1.contextWindow, "Authoritative modelContextWindow must override fallback 272k")
        assertEquals(400_000, out1.resolvedContextWindow)
        assertEquals(95_000L, u1.totalTokens, "Turn 1 billing total must capture multi-step sum")
        assertEquals(17_000L, u1.input, "Uncached input = 92k - 75k = 17k (no cacheRead double-counting)")
        assertEquals(75_000L, u1.cacheRead)
        assertEquals(3_000L, u1.output)
        assertEquals(u1.totalTokens, u1.input + u1.cacheRead + u1.cacheWrite + u1.output)
        assertTrue(liveUpdates.contains(40_000L to 400_000))
        assertTrue(liveUpdates.contains(55_000L to 400_000))

        val binding1 = CliSessionBinding(
            providerId = KnownProvider.CODEX_CLI,
            protocol = "codex-app-server",
            remoteSessionId = "th-ctx-1",
            lastTurnId = "turn-1",
            syncedLeafEntryId = "leaf-1",
            cwd = "/repo",
            modelId = "gpt-6-luna",
        )

        // Turn 2: verify per-turn billing delta (65k, not thread cumulative 160k!)
        val out2 = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("T2").toAgentMessage()),
                promptText = "T2",
                existingBinding = binding1,
                permissionPolicy = CliPermissionPolicy.YOLO,
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        val u2 = out2.messages.last().asAssistantOrNull()!!.usage
        assertEquals(65_000L, u2.contextTokens)
        assertEquals(65_000L, u2.totalTokens, "Turn 2 billing must be per-turn delta (160k - 95k = 65k)")
        assertEquals(12_000L, u2.input)
        assertEquals(50_000L, u2.cacheRead)
        assertEquals(3_000L, u2.output)

        // Turn 3: mid-turn thread/compacted callback + rebase
        val out3 = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("T3").toAgentMessage()),
                promptText = "T3",
                existingBinding = binding1.copy(lastTurnId = "turn-2"),
                permissionPolicy = CliPermissionPolicy.YOLO,
                onRemoteCompacted = { remoteCompactedCalls++ },
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        assertEquals(1, remoteCompactedCalls)
        val u3 = out3.messages.last().asAssistantOrNull()!!.usage
        assertEquals(18_000L, u3.contextTokens)
        assertEquals(18_000L, u3.totalTokens)
        assertEquals(12_000L, u3.input)
        assertEquals(5_000L, u3.cacheRead)

        driver.close()
        pool.closeAll()
    }

    @Test
    fun acpUsageUpdateUsedAndSizeAreNeverOverwrittenByCumulativeTurnUsage() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val liveUpdates = mutableListOf<Pair<Long?, Int?>>()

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
                            "session/new" -> emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"agy-u1","models":{"currentModelId":"claude-opus-5-6","availableModels":[{"modelId":"claude-opus-5-6","name":"Claude Opus 5.6","contextWindow":1000000}]}}}""")
                            "session/prompt" -> {
                                // Authoritative ACP usage_update: 45k used of 200k window.
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-u1","update":{"sessionUpdate":"usage_update","used":45000,"size":200000}}}""")
                                emitStdout("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"agy-u1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done"}}}}""")
                                // Cumulative multi-step turnUsage (610k total across tool calls) arrives in prompt result.
                                emitStdout("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn","_meta":{"antigravity":{"turnUsage":{"inputTokens":600000,"cachedReadTokens":500000,"outputTokens":10000,"totalTokens":610000}}}}}""")
                            }
                        }
                    },
                )
            },
        )

        val model = Model("default", "AGY", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "", contextWindow = 1_048_576)
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("hi").toAgentMessage()),
                promptText = "hi",
                permissionPolicy = CliPermissionPolicy.YOLO,
                onContextUpdate = { tok, win -> liveUpdates += tok to win },
            ),
            emit = {},
            onLiveSteerSink = {},
        )

        val usage = out.messages.last().asAssistantOrNull()!!.usage
        // Point-in-time occupancy from usage_update MUST survive cumulative turnUsage!
        assertEquals(45_000L, usage.contextTokens)
        assertEquals(200_000, usage.contextWindow)
        assertEquals(200_000, out.resolvedContextWindow)
        // Cumulative billing MUST be normalized (uncached input = 600k - 500k = 100k)!
        assertEquals(100_000L, usage.input)
        assertEquals(500_000L, usage.cacheRead)
        assertEquals(10_000L, usage.output)
        assertEquals(610_000L, usage.totalTokens)
        assertEquals(usage.totalTokens, usage.input + usage.cacheRead + usage.cacheWrite + usage.output)
        assertTrue(liveUpdates.contains(45_000L to 200_000))

        // Verify custom ACP model discovery parses explicit contextWindow instead of hardcoding 128k.
        val payload = PikAiJson.parseToJsonElement(
            """{"models":{"currentModelId":"custom-256k","availableModels":[{"modelId":"custom-256k","name":"Custom 256K","contextWindow":256000},{"modelId":"custom-default","name":"Custom Default"}]}}""",
        ).jsonObject
        val discovered = AcpProtocol.parseDiscoveredModels(payload, "acp-demo", KnownApi.CLI_ACP, "Demo")
        assertEquals(256_000, discovered[0].contextWindow)
        assertEquals(128_000, discovered[1].contextWindow)

        driver.close()
        pool.closeAll()
    }

    @Test
    fun agyStreamJsonAvoidsCacheDoubleCountAndCapturesPerStepOccupancy() = runTest {
        val pool = CliProcessPool(enableBackgroundReaper = false)
        val driver = AgyCliDriver(
            processPool = pool,
            backgroundDispatcher = StandardTestDispatcher(testScheduler),
            executableResolver = { _, _ -> "/bin/agy" },
            platformSupported = { true },
            processFactory = LineProcessFactory { opts ->
                FakeStdioLineProcess(
                    options = opts,
                    onStdinLine = {
                        emitStdout("""{"event":"init","conversation_id":"conv-ctx","init":{"model":"gemini-4-neon","cwd":"/repo"}}""")
                        // Step 1 usage (inclusive format without total_tokens -> must NOT double-count cached!)
                        emitStdout("""{"event":"step_update","step_update":{"conversation_id":"conv-ctx","step_index":1,"state":"DONE","step_type":"agent_response","text_delta":"Part 1 ","usage":{"inputTokens":40000,"cachedReadTokens":30000,"outputTokens":1000}}}""")
                        // Step 2 usage (latest single-step context occupancy = 52,000)
                        emitStdout("""{"event":"step_update","step_update":{"conversation_id":"conv-ctx","step_index":2,"state":"DONE","step_type":"agent_response","text_delta":"Part 2","usage":{"inputTokens":50000,"cachedReadTokens":40000,"outputTokens":2000,"totalTokens":52000}}}""")
                        // Cumulative result usage (93,000 across both steps)
                        emitStdout("""{"event":"result","result":{"conversation_id":"conv-ctx","status":"SUCCESS","response":"Part 1 Part 2","usage":{"inputTokens":90000,"cachedReadTokens":70000,"outputTokens":3000,"totalTokens":93000}}}""")
                        finish(0)
                    },
                )
            },
        )

        val model = Model("gemini-4-neon", "Gemini Neon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "")
        val out = driver.executeTurn(
            request = CliTurnRequest(
                cwd = "/repo",
                model = model,
                thinkingLevel = ThinkingLevel.HIGH,
                initialPrompts = listOf(UserMessage("go").toAgentMessage()),
                promptText = "go",
                permissionPolicy = CliPermissionPolicy.YOLO,
                backendConfig = SingleCliBackendConfig(protocol = CliProtocolMode.STREAM_JSON),
            ),
            emit = {},
            onLiveSteerSink = {},
        )
        val u = out.messages.last().asAssistantOrNull()!!.usage
        assertEquals(52_000L, u.contextTokens, "Per-step context occupancy must be 52k, not cumulative 93k")
        assertEquals(20_000L, u.input, "Uncached input = 90k - 70k = 20k")
        assertEquals(70_000L, u.cacheRead)
        assertEquals(3_000L, u.output)
        assertEquals(93_000L, u.totalTokens)
        driver.close()
        pool.closeAll()
    }
}
