package dev.pi.cli

import dev.pi.agent.AgentEvent
import dev.pi.agent.AgentMessage
import dev.pi.agent.RuntimeCapabilities
import dev.pi.agent.asToolResultOrNull
import dev.pi.agent.toAgentMessage
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.KnownApi
import dev.pi.ai.model.KnownProvider
import dev.pi.ai.model.Model
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingLevel
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.UserMessage
import dev.pi.cli.config.CliEnvPolicy
import dev.pi.cli.config.CliEnvSanitizer
import dev.pi.cli.config.CliPermissionPolicy
import dev.pi.cli.config.resolveEffectivePermissionPolicy
import dev.pi.cli.normalize.CliEventAssembler
import dev.pi.cli.normalize.CliToolNormalizer
import dev.pi.cli.process.CliProcessExitedException
import dev.pi.cli.process.CliProcessPool
import dev.pi.cli.process.JsonRpcStdioClient
import dev.pi.cli.process.NdjsonLineReader
import dev.pi.cli.process.PooledCliResource
import dev.pi.cli.process.ProcessKey
import dev.pi.cli.session.CliHandoffBuilder
import dev.pi.cli.session.CliSessionBinding
import dev.pi.cli.session.CliSessionBindingStore
import dev.pi.cli.session.CliSyncPlan
import dev.pi.cli.session.planCliSessionSync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliBackendCoreTests {

    @Test
    fun envSanitizerStripsVendorKeysByDefaultAndRespectsInheritAndExtraEnv() {
        val ambient = mapOf(
            "PATH" to "/usr/bin",
            "OPENAI_API_KEY" to "sk-live",
            "CODEX_API_KEY" to "cx-live",
            "ANTHROPIC_API_KEY" to "sk-ant",
            "CLAUDE_API_KEY" to "cl-live",
            "GEMINI_API_KEY" to "gm-live",
            "GOOGLE_CLOUD_API_KEY" to "gc-live",
            "CLAUDECODE" to "1",
            "CLAUDE_CODE_ENTRYPOINT" to "cli",
        )

        val codexPlan = CliEnvSanitizer.buildPlan(KnownProvider.CODEX_CLI, CliEnvPolicy.SUBSCRIPTION_ONLY)
        val codexEnv = CliEnvSanitizer.applyToMap(ambient, codexPlan)
        assertNull(codexEnv["OPENAI_API_KEY"])
        assertNull(codexEnv["CODEX_API_KEY"])
        assertNull(codexEnv["CLAUDECODE"])
        assertEquals("1", codexEnv["NO_COLOR"])
        assertEquals("1", codexEnv["PYTHONUTF8"])
        assertEquals("/usr/bin", codexEnv["PATH"])

        val claudePlan = CliEnvSanitizer.buildPlan(KnownProvider.CLAUDE_CLI, CliEnvPolicy.SUBSCRIPTION_ONLY)
        val claudeEnv = CliEnvSanitizer.applyToMap(ambient, claudePlan)
        assertNull(claudeEnv["ANTHROPIC_API_KEY"])
        assertNull(claudeEnv["CLAUDE_API_KEY"])
        assertNull(claudeEnv["CLAUDECODE"])
        assertNull(claudeEnv["CLAUDE_CODE_ENTRYPOINT"])

        val agyPlan = CliEnvSanitizer.buildPlan(KnownProvider.AGY_CLI, CliEnvPolicy.SUBSCRIPTION_ONLY)
        val agyEnv = CliEnvSanitizer.applyToMap(ambient, agyPlan)
        assertNull(agyEnv["GEMINI_API_KEY"])
        assertNull(agyEnv["GOOGLE_CLOUD_API_KEY"])

        // INHERIT keeps vendor API keys while still stripping CLAUDECODE nesting guard
        val inheritPlan = CliEnvSanitizer.buildPlan(KnownProvider.CODEX_CLI, CliEnvPolicy.INHERIT)
        val inheritEnv = CliEnvSanitizer.applyToMap(ambient, inheritPlan)
        assertEquals("sk-live", inheritEnv["OPENAI_API_KEY"])
        assertNull(inheritEnv["CLAUDECODE"])

        // extraEnv takes precedence even over stripped keys
        val extraPlan = CliEnvSanitizer.buildPlan(
            KnownProvider.CODEX_CLI,
            CliEnvPolicy.SUBSCRIPTION_ONLY,
            extraEnv = mapOf("OPENAI_API_KEY" to "explicit-override", "CODEX_HOME" to "/custom"),
        )
        val extraEnv = CliEnvSanitizer.applyToMap(ambient, extraPlan)
        assertEquals("explicit-override", extraEnv["OPENAI_API_KEY"])
        assertEquals("/custom", extraEnv["CODEX_HOME"])
    }

    @Test
    fun permissionPolicyResolutionDefaultsToYoloAndRespectsOverrides() {
        assertEquals(CliPermissionPolicy.YOLO, dev.pi.cli.config.CliBackendsSettings().permissionPolicy)
        assertEquals(
            CliPermissionPolicy.YOLO,
            resolveEffectivePermissionPolicy(null, null, hasUi = true, projectTrusted = false),
        )
        assertEquals(
            CliPermissionPolicy.YOLO,
            resolveEffectivePermissionPolicy(null, null, hasUi = false, projectTrusted = false),
        )
        assertEquals(
            CliPermissionPolicy.YOLO,
            resolveEffectivePermissionPolicy(null, null, hasUi = true, projectTrusted = true),
        )
        assertEquals(
            CliPermissionPolicy.YOLO,
            resolveEffectivePermissionPolicy(null, null, hasUi = false, projectTrusted = true),
        )
        assertEquals(
            CliPermissionPolicy.AUTO,
            resolveEffectivePermissionPolicy(null, CliPermissionPolicy.AUTO, hasUi = true, projectTrusted = false),
        )
        assertEquals(
            CliPermissionPolicy.PLAN,
            resolveEffectivePermissionPolicy(CliPermissionPolicy.PLAN, CliPermissionPolicy.YOLO, hasUi = true, projectTrusted = true),
        )
        assertEquals(
            CliPermissionPolicy.YOLO,
            resolveEffectivePermissionPolicy(CliPermissionPolicy.YOLO, CliPermissionPolicy.PLAN, hasUi = false, projectTrusted = false),
        )
    }

    @Test
    fun jsonRpcClientSupportsNoVersionFieldAndConcurrentServerRequestsWithoutDeadlock() = runTest {
        val approvalReplied = CompletableDeferred<String>()
        val proc = FakeStdioLineProcess(
            onStdinLine = { line ->
                val obj = dev.pi.ai.model.PiAiJson.parseToJsonElement(line).jsonObject
                assertNull(obj["jsonrpc"], "Codex mode must omit jsonrpc version field")
                val method = obj["method"]?.jsonPrimitive?.contentOrNull
                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                when {
                    method == "turn/start" && id != null -> {
                        // Server sends inbound approval request BEFORE answering turn/start
                        emitStdout("""{"id":"srv-1","method":"item/commandExecution/requestApproval","params":{"command":"ls"}}""")
                    }
                    id == "srv-1" -> {
                        approvalReplied.complete(line)
                        // After client replies to approval, server finishes original turn/start request
                        emitStdout("""{"id":1,"result":{"turn":{"id":"t1"}}}""")
                    }
                }
            },
        )
        val client = JsonRpcStdioClient(
            process = proc,
            scope = backgroundScope,
            includeJsonRpcVersion = false,
            onServerRequest = { _, method, _ ->
                assertEquals("item/commandExecution/requestApproval", method)
                delay(10)
                buildJsonObject { put("decision", "accept") }
            },
        )
        val res = client.request("turn/start", buildJsonObject { put("threadId", "th-1") })
        assertEquals("t1", res.jsonObject["turn"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertTrue(approvalReplied.await().contains("accept"))
        client.close()
    }

    @Test
    fun jsonRpcClientFailsPendingRequestsImmediatelyOnProcessEof() = runTest {
        val proc = FakeStdioLineProcess(
            onStdinLine = {
                appendStderr("fatal crash stderr")
                finish(code = 137)
            },
        )
        val client = JsonRpcStdioClient(process = proc, scope = backgroundScope, includeJsonRpcVersion = true)
        val ex = assertFailsWith<CliProcessExitedException> {
            client.request("initialize")
        }
        assertEquals(137, ex.exitCode)
        assertTrue(ex.stderrTail.contains("fatal crash stderr"))
        client.close()
    }

    @Test
    fun toolNormalizerMapsVendorToolsAndDiffsToPiCanonicalNames() {
        val codexBash = CliToolNormalizer.normalizeToolCall(
            vendor = "codex",
            rawName = "commandExecution",
            rawArgs = buildJsonObject { put("command", "git status") },
        )
        assertEquals("bash", codexBash.toolName)
        assertEquals("git status", codexBash.args["command"]?.jsonPrimitive?.content)

        val claudeRead = CliToolNormalizer.normalizeToolCall(
            vendor = "claude",
            rawName = "Read",
            rawArgs = buildJsonObject { put("file_path", "README.md") },
        )
        assertEquals("read", claudeRead.toolName)
        assertEquals("README.md", claudeRead.args["path"]?.jsonPrimitive?.content)

        val acpEdit = CliToolNormalizer.normalizeToolCall(
            vendor = "agy",
            rawName = "edit_file",
            rawArgs = buildJsonObject { put("TargetFile", "src/App.kt"); put("oldText", "a"); put("newText", "b") },
            acpKind = "edit",
        )
        assertEquals("edit", acpEdit.toolName)
        assertEquals("src/App.kt", acpEdit.args["path"]?.jsonPrimitive?.content)
        val diff = CliToolNormalizer.extractUnifiedDiff(acpEdit.args)
        assertNotNull(diff)
        assertTrue("-a" in diff && "+b" in diff)

        val mcp = CliToolNormalizer.normalizeToolCall(
            vendor = "codex",
            rawName = "mcpToolCall",
            rawArgs = buildJsonObject { put("server", "docs"); put("tool", "search") },
        )
        assertEquals("mcp__docs__search", mcp.toolName)
    }

    @Test
    fun sessionSyncPlannerCoversPathsAA2BCAndHandoffTruncation() {
        val codexCaps = RuntimeCapabilities(
            executesToolsExternally = true,
            supportsSessionResume = true,
            supportsSessionFork = true,
            supportsTurnLevelFork = true,
        )
        val binding = CliSessionBinding(
            providerId = KnownProvider.CODEX_CLI,
            protocol = "codex-app-server",
            remoteSessionId = "th-1",
            lastTurnId = "turn-2",
            syncedLeafEntryId = "e2",
            cwd = "/work",
            modelId = "gpt-5.4",
        )

        class StubStore(
            var latest: CliSessionBinding? = binding,
            var delta: List<AgentMessage>? = emptyList(),
            var cross: Boolean = false,
            var superseded: Boolean = false,
            var history: List<AgentMessage> = emptyList(),
        ) : CliSessionBindingStore {
            override fun currentLeafId(): String? = "e2"
            override fun findLatestBindingOnBranch(providerId: String): CliSessionBinding? = latest
            override fun messagesSinceEntry(entryId: String): List<AgentMessage>? = delta
            override fun hasCrossBackendOrBoundarySince(entryId: String, providerId: String): Boolean = cross
            override fun isRemoteSessionSupersededElsewhere(remoteSessionId: String, bindingSyncedLeafEntryId: String): Boolean = superseded
            override fun getBranchContextMessages(): List<AgentMessage> = history
            override fun appendBinding(binding: CliSessionBinding) {}
        }

        // Path A: Exact resume
        val planA = planCliSessionSync(KnownProvider.CODEX_CLI, "/work", StubStore(), codexCaps)
        assertTrue(planA is CliSyncPlan.ExactResume)

        // Path A2: Local !bash delta preserves KV cache
        val bashMsg = AgentMessage.Custom(
            role = "bashExecution",
            payload = buildJsonObject { put("command", "ls"); put("output", "README.md"); put("exitCode", 0) },
            timestamp = 1L,
        )
        val planA2 = planCliSessionSync(KnownProvider.CODEX_CLI, "/work", StubStore(delta = listOf(bashMsg)), codexCaps)
        assertTrue(planA2 is CliSyncPlan.DeltaResume)
        val syncXml = CliHandoffBuilder.buildDeltaSyncPrefix(planA2.deltaMessages)
        assertNotNull(syncXml)
        assertTrue("<pi_context_sync>" in syncXml && "ls" in syncXml)

        // Path B: /tree jumped back while remote session continued on another branch -> NativeFork with lastTurnId
        val planB = planCliSessionSync(KnownProvider.CODEX_CLI, "/work", StubStore(superseded = true), codexCaps)
        assertTrue(planB is CliSyncPlan.NativeFork)
        assertEquals("turn-2", planB.binding.lastTurnId)

        // Path C: Cross-backend message -> ColdStart + bounded handoff
        val longHistory = (1..20).map { i ->
            UserMessage("Turn $i " + "x".repeat(400), timestamp = i.toLong()).toAgentMessage()
        }
        val planC = planCliSessionSync(
            KnownProvider.CODEX_CLI,
            "/work",
            StubStore(delta = listOf(longHistory.last()), cross = true, history = longHistory),
            codexCaps,
        )
        assertTrue(planC is CliSyncPlan.ColdStart)
        val handoff = CliHandoffBuilder.buildHandoffPrefix(planC.handoffMessages, maxChars = 2_000)
        assertNotNull(handoff)
        assertTrue(handoff.length <= 2_100)
        assertTrue("omitted" in handoff)
        assertTrue("Turn 20" in handoff)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun processPoolBackgroundReaperEvictsIdleResourcesAutomatically() = runTest {
        var now = 1_000L
        var closedCount = 0
        val pool = CliProcessPool(
            idleTimeoutMs = 100L,
            clockMs = { now },
            reaperDispatcher = StandardTestDispatcher(testScheduler),
            enableBackgroundReaper = true,
        )
        val res = object : PooledCliResource {
            override var isAlive: Boolean = true
            override suspend fun close() {
                if (isAlive) {
                    isAlive = false
                    closedCount++
                }
            }
        }
        val key = ProcessKey("codex-cli", "/repo", "fp")
        pool.withResource(key = key, create = { res }, block = { _, _ -> Unit })
        assertEquals(1, pool.activeCount())
        assertEquals(0, closedCount)

        // Advance logical clock + virtual scheduler without calling withResource again
        now += 250L
        advanceTimeBy(150L)
        runCurrent()

        assertEquals(0, pool.activeCount(), "Background reaper must evict idle resources proactively")
        assertEquals(1, closedCount)
        pool.closeAll()
    }

    @Test
    fun ndjsonCharArrayOverloadAndToolUpdateThrottlingAreLossless() = runTest {
        // 1. CharArray framing matches String overload including split chunks & overflow
        val lines = mutableListOf<String>()
        var overflows = 0
        val reader = NdjsonLineReader(
            maxLineChars = 32,
            onLine = { lines += it },
            onOverflowLine = { overflows++ },
        )
        val raw = "{\"a\":1}\r\n" + "x".repeat(40) + "\n{\"b\":2}\n{\"c\":3}"
        val chars = raw.toCharArray()
        reader.feedStdout(chars, 0, 5)
        reader.feedStdout(chars, 5, chars.size - 5)
        reader.finishStdout()
        assertEquals(listOf("{\"a\":1}", "{\"b\":2}", "{\"c\":3}"), lines)
        assertEquals(1, overflows)

        // 2. Rapid tool updates throttle UI emissions while keeping ToolResultMessage 100% lossless
        var clock = 1_000L
        val updates = mutableListOf<AgentEvent.ToolExecutionUpdate>()
        val model = Model("default", "Codex", KnownApi.CLI_CODEX, KnownProvider.CODEX_CLI, "")
        val asm = CliEventAssembler(
            model = model,
            thinkingLevel = ThinkingLevel.OFF,
            vendor = "codex",
            emit = { if (it is AgentEvent.ToolExecutionUpdate) updates += it },
            toolUpdateThrottleMs = 16L,
            clockMs = { clock },
        )
        asm.beginRun(listOf(UserMessage("build").toAgentMessage()))
        asm.onToolStart("c1", "commandExecution", buildJsonObject { put("command", "build") })
        repeat(500) { i ->
            asm.onToolUpdate("c1", outputDelta = "line-$i\n")
        }
        assertEquals(1, updates.size, "500 updates within same ms must coalesce to 1 emission")
        clock += 20L
        asm.onToolUpdate("c1", outputDelta = "line-500\n")
        assertEquals(2, updates.size, "Update after throttle interval must emit")
        asm.onToolEnd("c1", exitCode = 0)
        val msgs = asm.finishRun(StopReason.STOP)
        val finalText = msgs.firstNotNullOf { it.asToolResultOrNull() }.content.first().let { (it as TextContent).text }
        assertTrue(finalText.startsWith("line-0\n"))
        assertTrue(finalText.endsWith("line-500\n"))
        assertEquals(501, finalText.lines().count { it.isNotEmpty() })
    }
}
