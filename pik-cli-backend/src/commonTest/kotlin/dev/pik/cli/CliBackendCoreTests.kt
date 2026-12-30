package dev.pik.cli

import dev.pik.agent.AgentEvent
import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingLevel
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.cli.config.CliEnvPolicy
import dev.pik.cli.config.CliEnvSanitizer
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.cli.config.resolveEffectivePermissionPolicy
import dev.pik.cli.normalize.CliEventAssembler
import dev.pik.cli.normalize.CliToolNormalizer
import dev.pik.cli.process.CliProcessExitedException
import dev.pik.cli.process.CliProcessPool
import dev.pik.cli.process.JsonRpcStdioClient
import dev.pik.cli.process.NdjsonLineReader
import dev.pik.cli.process.PooledCliResource
import dev.pik.cli.process.ProcessKey
import dev.pik.cli.session.CliHandoffBuilder
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSessionBindingStore
import dev.pik.cli.session.CliSyncPlan
import dev.pik.cli.session.planCliSessionSync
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
        assertEquals(CliPermissionPolicy.YOLO, dev.pik.cli.config.CliBackendsSettings().permissionPolicy)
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
                val obj = dev.pik.ai.model.PikAiJson.parseToJsonElement(line).jsonObject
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
    fun toolNormalizerMapsVendorToolsAndDiffsToPikCanonicalNames() {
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
        assertTrue("<pik_context_sync>" in syncXml && "ls" in syncXml)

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

    @Test
    fun eventAssemblerPreservesFinalStopReasonAndUsageEvenWithStaleDanglingTool() = runTest {
        val events = mutableListOf<AgentEvent>()
        val model = Model("gemini-4-neon", "Gemini Neon", KnownApi.CLI_AGY, KnownProvider.AGY_CLI, "")
        val asm = CliEventAssembler(
            model = model,
            thinkingLevel = ThinkingLevel.HIGH,
            vendor = "agy",
            emit = { events += it },
        )
        asm.beginRun(listOf(UserMessage("audit").toAgentMessage()))
        asm.onToolStart("tc-stale", "read_file", buildJsonObject { put("Path", "A.kt") })
        asm.onToolStart("tc-ok", "read_file", buildJsonObject { put("Path", "B.kt") })
        asm.onToolEnd("tc-ok", output = "ok")
        // Next step produces the final response while tc-stale was never ended by a buggy backend
        asm.onTextDelta("Final comprehensive report.")
        asm.updateUsage(Usage(input = 500, output = 80, cacheRead = 100, totalTokens = 580))

        val msgs = asm.finishRun(StopReason.STOP)
        val reportAsst = msgs.mapNotNull { it.asAssistantOrNull() }.firstOrNull { it.textContent() == "Final comprehensive report." }
        assertNotNull(reportAsst)
        assertEquals(StopReason.STOP, reportAsst.stopReason, "Final response must keep StopReason.STOP, not TOOL_USE")
        assertEquals(500L, reportAsst.usage.input, "Final response must preserve token usage")
        assertEquals(80L, reportAsst.usage.output)
        assertTrue(events.any { it is AgentEvent.ToolExecutionEnd && it.toolCallId == "tc-stale" })
    }

    @Test
    fun computeUnifiedDiffMyersPropertyTestReconstructsNewTextAcrossMultiHunkAndEdgeCases() {
        fun applyUnifiedDiff(oldText: String, diff: String): String {
            val normOld = oldText.replace("\r\n", "\n").replace('\r', '\n')
            if (diff.isEmpty()) return normOld
            val oldLines = if (normOld.isEmpty()) emptyList() else normOld.split('\n')
            val out = mutableListOf<String>()
            var oldCursor = 0
            val diffLines = diff.split('\n')
            var i = 0
            while (i < diffLines.size) {
                val hdr = diffLines[i++]
                assertTrue(hdr.startsWith("@@ -"), "Expected hunk header at line ${i - 1}: $hdr")
                val oldRange = hdr.substringAfter("@@ -").substringBefore(" +")
                val oldStart = oldRange.substringBefore(',').toInt()
                val oldCount = oldRange.substringAfter(',').toInt()
                val targetStartIdx = if (oldStart == 0 && oldCount == 0) 0 else oldStart - 1
                while (oldCursor < targetStartIdx) {
                    out += oldLines[oldCursor++]
                }
                while (i < diffLines.size && !diffLines[i].startsWith("@@ ")) {
                    val dl = diffLines[i++]
                    when (dl.firstOrNull()) {
                        ' ' -> {
                            assertEquals(oldLines[oldCursor], dl.substring(1), "Context line mismatch at $oldCursor")
                            out += oldLines[oldCursor++]
                        }
                        '-' -> {
                            assertEquals(oldLines[oldCursor], dl.substring(1), "Removed line mismatch at $oldCursor")
                            oldCursor++
                        }
                        '+' -> out += dl.substring(1)
                        else -> error("Unexpected diff prefix: $dl")
                    }
                }
            }
            while (oldCursor < oldLines.size) {
                out += oldLines[oldCursor++]
            }
            return out.joinToString("\n")
        }

        // 1. Edge cases: empty, trailing newline, CRLF, pure insert/delete, single-line
        val edgePairs = listOf(
            "" to "hello",
            "hello" to "",
            "a\n" to "a\nb",
            "a\nb" to "a\n",
            "a\n" to "a\nb\n",
            "a\nb\n" to "a\n",
            "a\r\nb\r\nc\r\n" to "a\nB\nc\n",
            "a\nb" to "a\nb\nc",
            "a\nb\nc" to "a\nb",
            "a\nc" to "a\nb\nc",
            "a\nb\nc" to "a\nc",
            "\n\nX" to "\n\nY",
            "same\nfile" to "same\nfile",
        )
        for ((oldStr, newStr) in edgePairs) {
            val (diff, firstLine) = CliToolNormalizer.computeUnifiedDiff(oldStr, newStr)
            val normOld = oldStr.replace("\r\n", "\n").replace('\r', '\n')
            val normNew = newStr.replace("\r\n", "\n").replace('\r', '\n')
            if (normOld == normNew) {
                assertEquals("", diff)
                assertEquals(null, firstLine)
            } else {
                assertNotNull(firstLine)
                assertEquals(normNew, applyUnifiedDiff(oldStr, diff), "Reconstruction failed for old='$oldStr' new='$newStr'\ndiff:\n$diff")
            }
        }

        // 2. Large 2,000-line file with 2 hunks separated by 650 lines (previously collapsed to 1,309-line dump!)
        val baseLines = (1..2000).map { "    val item_$it = \"val_$it\"" }
        val bigOld = baseLines.joinToString("\n") + "\n"
        val bigNewLines = baseLines.toMutableList().apply {
            this[399] = "    val item_400 = \"UPDATED_400\""
            this[1049] = "    val item_1050 = \"UPDATED_1050\""
        }
        val bigNew = bigNewLines.joinToString("\n") + "\n"
        val (bigDiff, bigFirstLine) = CliToolNormalizer.computeUnifiedDiff(bigOld, bigNew)
        assertEquals(400, bigFirstLine)
        val hunkHeaders = bigDiff.lines().filter { it.startsWith("@@ ") }
        assertEquals(2, hunkHeaders.size, "650-line gap must emit 2 minimal hunks, not whole-region dump")
        assertTrue(bigDiff.lines().size <= 22, "Compact 2-hunk diff must stay <=22 lines, got ${bigDiff.lines().size}")
        assertEquals(bigNew, applyUnifiedDiff(bigOld, bigDiff))

        // 3. Deterministic randomized multi-hunk property test (80 cases)
        val rng = kotlin.random.Random(20261226)
        repeat(80) { caseIdx ->
            val len = rng.nextInt(1, 120)
            val orig = (0 until len).map { "L$it:${rng.nextInt(1000)}" }.toMutableList()
            val mod = orig.toMutableList()
            val edits = rng.nextInt(1, 8)
            repeat(edits) {
                if (mod.isEmpty() || rng.nextInt(3) == 0) {
                    val pos = rng.nextInt(0, mod.size + 1)
                    mod.add(pos, "INS_${caseIdx}_${rng.nextInt(999)}")
                } else if (rng.nextInt(2) == 0) {
                    val pos = rng.nextInt(0, mod.size)
                    mod.removeAt(pos)
                } else {
                    val pos = rng.nextInt(0, mod.size)
                    mod[pos] = "MOD_${caseIdx}_${rng.nextInt(999)}"
                }
            }
            val trailingOld = if (rng.nextBoolean()) "\n" else ""
            val trailingNew = if (rng.nextBoolean()) "\n" else ""
            val o = orig.joinToString("\n") + trailingOld
            val n = mod.joinToString("\n") + trailingNew
            val (d, _) = CliToolNormalizer.computeUnifiedDiff(o, n, contextLines = rng.nextInt(0, 4))
            assertEquals(n, applyUnifiedDiff(o, d), "Randomized case $caseIdx failed to reconstruct")
        }
    }

    @Test
    fun fastJsonStreamScannerMatchesDomEquivalenceAcrossKeyOrdersEscapesAndEdgeCases() {
        // 1. ACP text & thought chunks with arbitrary key ordering, escapes, CJK, surrogate emoji, extra fields
        val acpTextReordered = """{ "params": { "update": { "content": { "text": "Hello \"quoted\" \\ \n\t\u4e2d\u6587\uD83D\uDE80", "type": "text" }, "sessionUpdate": "agent_message_chunk", "_meta": {"n": 42, "arr": [true, null, -1.5e2]} }, "sessionId": "s-1" }, "method": "session/update", "jsonrpc": "2.0" }"""
        val acpRes = dev.pik.cli.process.FastJsonStreamScanner.parseAcpDeltaNotification(acpTextReordered, "s-1")
        assertNotNull(acpRes)
        assertEquals(dev.pik.cli.process.FastJsonStreamScanner.KIND_TEXT, acpRes.kind)
        assertEquals("Hello \"quoted\" \\ \n\t中文🚀", acpRes.text)

        val acpThought = """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"agent_thought_chunk","content":"thinking..."}}}"""
        val thoughtRes = dev.pik.cli.process.FastJsonStreamScanner.parseAcpDeltaNotification(acpThought, "s-1")
        assertNotNull(thoughtRes)
        assertEquals(dev.pik.cli.process.FastJsonStreamScanner.KIND_THINKING, thoughtRes.kind)
        assertEquals("thinking...", thoughtRes.text)

        // Wrong sessionId -> dropped cleanly with kind == 0 (no DOM fallback needed)
        val wrongSid = dev.pik.cli.process.FastJsonStreamScanner.parseAcpDeltaNotification(acpThought, "s-other")
        assertNotNull(wrongSid)
        assertEquals(0, wrongSid.kind)

        // Presence of JSON-RPC "id" -> MUST bail to null so JsonRpcStdioClient handles request/response via DOM
        val acpWithId = """{"jsonrpc":"2.0","id":7,"method":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"x"}}}}"""
        assertNull(dev.pik.cli.process.FastJsonStreamScanner.parseAcpDeltaNotification(acpWithId, "s-1"))

        // Escaped key -> MUST bail to null for DOM fallback
        val acpEscapedKey = """{"jsonrpc":"2.0","\u006dethod":"session/update","params":{"sessionId":"s-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"x"}}}}"""
        assertNull(dev.pik.cli.process.FastJsonStreamScanner.parseAcpDeltaNotification(acpEscapedKey, "s-1"))

        // Truncated/malformed JSON -> MUST return null
        assertNull(dev.pik.cli.process.FastJsonStreamScanner.parseAcpDeltaNotification("""{"method":"session/update","params":{"update":{"sessionUpdate":"agent_message_chunk","content":{"text":"cut""", "s-1"))

        // 2. Codex streaming deltas (text + reasoning + cross-thread filter + id bailout)
        val codexText = """{"params":{"delta":"line1\nline2","threadId":"th-1","itemId":"i1"},"method":"item/agentMessage/delta"}"""
        val cRes = dev.pik.cli.process.FastJsonStreamScanner.parseCodexDeltaNotification(codexText, "th-1")
        assertNotNull(cRes)
        assertEquals(dev.pik.cli.process.FastJsonStreamScanner.KIND_TEXT, cRes.kind)
        assertEquals("line1\nline2", cRes.text)

        val codexOtherThread = dev.pik.cli.process.FastJsonStreamScanner.parseCodexDeltaNotification(codexText, "th-2")
        assertNotNull(codexOtherThread)
        assertEquals(0, codexOtherThread.kind)

        val codexReasoning = """{"method":"item/reasoning/summaryTextDelta","params":{"threadId":"th-1","delta":"plan"}}"""
        val crRes = dev.pik.cli.process.FastJsonStreamScanner.parseCodexDeltaNotification(codexReasoning, "th-1")
        assertNotNull(crRes)
        assertEquals(dev.pik.cli.process.FastJsonStreamScanner.KIND_THINKING, crRes.kind)
        assertEquals("plan", crRes.text)

        assertNull(dev.pik.cli.process.FastJsonStreamScanner.parseCodexDeltaNotification("""{"id":1,"method":"item/agentMessage/delta","params":{"delta":"x"}}""", "th-1"))

        // 3. Claude stream_event content_block_delta
        val claudeText = """{"event":{"delta":{"text":"hi \"claude\"","type":"text_delta"},"type":"content_block_delta","index":0},"type":"stream_event"}"""
        val clRes = dev.pik.cli.process.FastJsonStreamScanner.parseClaudeStreamDelta(claudeText)
        assertNotNull(clRes)
        assertEquals(dev.pik.cli.process.FastJsonStreamScanner.KIND_TEXT, clRes.kind)
        assertEquals("hi \"claude\"", clRes.text)

        val claudeThink = """{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"deep"}}}"""
        val cltRes = dev.pik.cli.process.FastJsonStreamScanner.parseClaudeStreamDelta(claudeThink)
        assertNotNull(cltRes)
        assertEquals(dev.pik.cli.process.FastJsonStreamScanner.KIND_THINKING, cltRes.kind)
        assertEquals("deep", cltRes.text)

        assertNull(dev.pik.cli.process.FastJsonStreamScanner.parseClaudeStreamDelta("""{"type":"assistant","message":{"content":[{"type":"text","text":"full"}]}}"""))
    }

    @Test
    fun ndjsonLineReaderFiresOverflowImmediatelyWithoutWaitingForNewline() {
        val lines = mutableListOf<String>()
        val overflows = mutableListOf<Int>()
        val reader = NdjsonLineReader(
            maxLineChars = 32,
            onLine = { lines += it },
            onOverflowLine = { overflows += it },
        )
        // Feed an unterminated oversized chunk (no '\n') -> must fire immediately, never hang waiting for '\n'
        reader.feedStdout("A".repeat(40))
        assertEquals(1, overflows.size, "Overflow callback must fire immediately when line exceeds cap")
        assertTrue(overflows[0] > 32)
        // More bytes on the same overflow line + newline must not double-fire; next valid line succeeds
        reader.feedStdout("B".repeat(20) + "\n{\"ok\":true}\n")
        assertEquals(1, overflows.size)
        assertEquals(listOf("{\"ok\":true}"), lines)
    }
}
