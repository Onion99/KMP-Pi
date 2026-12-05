package pi.cli

import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.ToolFailure
import pi.ai.Usage
import pi.session.CompactionSource
import pi.session.SessionRecord.Kind

class SessionImportTest {
    @Test
    fun resumesEditedContextAcrossProcessesWhileReportingRawUnknownToolOutcomes() = withTempDirectory { workspace ->
        val source = workspace.resolve("context-edit.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-context-edit.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val modified = Files.getLastModifiedTime(source)
        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.toString(), "--new-session", target.toString(),
        )
        assertEquals(0, converted.code, converted.stderr)
        val snapshot = readSnapshot(target)
        assertEquals(Message.User("Original question"), snapshot.activeBranch.single { it.id == "question" }.payload)
        assertEquals("question", snapshot.activeBranch.last().contextEdit?.targetId)
        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            repeat(2) {
                val resumed = runCliProcess(
                    "--mode", "json", "--cwd", workspace.toString(), "--session", target.toString(),
                    "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "read", "Continue",
                )
                assertEquals(0, resumed.code, resumed.stderr)
                val records = resumed.jsonRecords()
                val unknown = records.single { it.string("type") == "session_recovery" }
                    .getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
                assertEquals("pending-call", unknown.string("toolCallId"))
                assertEquals("intent", unknown.string("assistantEntryId"))
                assertEquals("agent_settled", records.last().string("type"))
                assertFalse(records.any { it.string("type") == "tool_execution_start" })
            }
            for (request in fixture.requests) {
                val messages = request.body.messages()
                assertEquals(listOf("system", "user", "user", "user", "user"), messages.take(5).map { it.string("role") })
                assertEquals("Current instructions.", messages[0].string("content"))
                assertEquals("Summary of earlier conversation\n\nCurrent summary.", messages[1].string("content"))
                assertEquals("Edited question.", messages[2].string("content"))
                assertEquals("Edited hidden context.\n字🙂", messages[3].string("content"))
                for (excluded in listOf("Original", "Other branch", "Do not send", "extension-metadata", "pending-call")) {
                    assertFalse(request.body.toString().contains(excluded), excluded)
                }
                assertEquals(listOf("read"), request.body.getValue("tools").jsonArray.map {
                    it.jsonObject.getValue("function").jsonObject.string("name")
                })
            }
        }
        assertContentEquals(original, Files.readAllBytes(source))
        assertEquals(modified, Files.getLastModifiedTime(source))
        assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))
    }

    @Test
    fun resumesOnlyTheLatestOfRepeatedCompactionsAndRetainsRecordedToolResultsAcrossProcesses() = withTempDirectory { workspace ->
        val source = workspace.resolve("repeated-compaction.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-repeated-compaction.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val modified = Files.getLastModifiedTime(source)
        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.toString(), "--new-session", target.toString(),
        )
        assertEquals(0, converted.code, converted.stderr)
        val snapshot = readSnapshot(target)
        assertEquals(listOf("older", "latest"), snapshot.activeBranch.filter { it.kind == Kind.COMPACTION }.map { it.id })
        val feedback = assertIs<Message.ToolResult>(snapshot.activeBranch.single { it.id == "result" }.payload)
        assertEquals(17L, feedback.durationMs)
        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            repeat(2) {
                val resumed = runCliProcess(
                    "--mode", "json", "--cwd", workspace.toString(), "--session", target.toString(),
                    "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "read", "Continue",
                )
                assertEquals(0, resumed.code, resumed.stderr)
                val records = resumed.jsonRecords()
                val unknown = records.single { it.string("type") == "session_recovery" }
                    .getValue("unconfirmedToolCalls").jsonArray.map { it.jsonObject.string("toolCallId") }
                assertEquals(listOf("old-call", "pending-call"), unknown)
                assertEquals("agent_settled", records.last().string("type"))
                assertFalse(records.any { it.string("type") == "tool_execution_start" })
            }
            for (request in fixture.requests) {
                val messages = request.body.messages()
                assertEquals(listOf("system", "user", "assistant", "tool", "tool", "user"), messages.take(6).map { it.string("role") })
                assertEquals("Current instructions\n\nUpdated policy", messages[0].string("content"))
                assertEquals("Summary of earlier conversation\n\nCurrent summary. 字🙂", messages[1].string("content"))
                assertEquals("known-call", messages[3].string("tool_call_id"))
                assertEquals("Recorded notes. 字🙂", messages[3].string("content"))
                assertEquals("pending-call", messages[4].string("tool_call_id"))
                assertEquals("No tool result was recorded. The outcome is unknown.", messages[4].string("content"))
                assertFalse(request.body.toString().contains("Obsolete"))
                assertFalse(request.body.toString().contains("Old question"))
                assertEquals(listOf("read"), request.body.getValue("tools").jsonArray.map {
                    it.jsonObject.getValue("function").jsonObject.string("name")
                })
            }
        }
        assertContentEquals(original, Files.readAllBytes(source))
        assertEquals(modified, Files.getLastModifiedTime(source))
        assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))
    }

    @Test
    fun resumesHiddenAndShownCustomContextAcrossTwoProcessesWithoutExposingMetadataOrExecutingHistory() = withTempDirectory { workspace ->
        val source = workspace.resolve("custom-message.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-custom-message.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val modified = Files.getLastModifiedTime(source)
        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.toString(), "--new-session", target.toString(),
        )
        assertEquals(0, converted.code, converted.stderr)
        val snapshot = readSnapshot(target)
        assertEquals(listOf("base", "question", "intent", "hidden", "shown", "patch"), snapshot.activeBranch.map { it.id })
        assertEquals(false, snapshot.activeBranch.single { it.id == "hidden" }.customMessage?.display)
        assertEquals(true, snapshot.activeBranch.single { it.id == "shown" }.customMessage?.display)
        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            repeat(2) {
                val resumed = runCliProcess(
                    "--mode", "json", "--cwd", workspace.toString(), "--session", target.toString(),
                    "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "read", "Continue",
                )
                assertEquals(0, resumed.code, resumed.stderr)
                val records = resumed.jsonRecords()
                val unknown = records.single { it.string("type") == "session_recovery" }
                    .getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
                assertEquals("pending-call", unknown.string("toolCallId"))
                assertEquals("intent", unknown.string("assistantEntryId"))
                assertEquals("agent_settled", records.last().string("type"))
                assertFalse(records.any { it.string("type") == "tool_execution_start" })
            }
            for (request in fixture.requests) {
                val messages = request.body.messages()
                assertEquals(listOf("system", "user", "assistant", "tool", "user", "user", "user"), messages.take(7).map { it.string("role") })
                assertEquals("Parent instructions.\n\nUpdated policy.", messages[0].string("content"))
                assertEquals("pending-call", messages[3].string("tool_call_id"))
                assertEquals("Hidden context. 字🙂", messages[4].string("content"))
                assertEquals("Shown context.\nSecond block.", messages[5].string("content"))
                for (excluded in listOf("Do not send", "hidden-extension", "shown-extension", "Other branch context.")) {
                    assertFalse(request.body.toString().contains(excluded), excluded)
                }
                assertEquals(listOf("read"), request.body.getValue("tools").jsonArray.map {
                    it.jsonObject.getValue("function").jsonObject.string("name")
                })
            }
        }
        assertContentEquals(original, Files.readAllBytes(source))
        assertEquals(modified, Files.getLastModifiedTime(source))
        assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))
    }

    @Test
    fun resumesBranchSummaryOnItsParentWithToolRecoveryAcrossTwoProcesses() = withTempDirectory { workspace ->
        val source = workspace.resolve("branch-summary.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-branch-summary.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.toString(), "--new-session", target.toString(),
        )
        assertEquals(0, converted.code, converted.stderr)
        val snapshot = readSnapshot(target)
        assertEquals(listOf("base", "question", "parent-intent", "summary", "patch"), snapshot.activeBranch.map { it.id })
        assertEquals("abandoned-intent", snapshot.activeBranch.single { it.kind == Kind.BRANCH_SUMMARY }.branchSummary?.fromId)

        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            repeat(2) {
                val resumed = runCliProcess(
                    "--mode", "json", "--cwd", workspace.toString(), "--session", target.toString(),
                    "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "read", "Continue",
                )
                assertEquals(0, resumed.code, resumed.stderr)
                val records = resumed.jsonRecords()
                val unknown = records.single { it.string("type") == "session_recovery" }
                    .getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
                assertEquals("pending-call", unknown.string("toolCallId"))
                assertEquals("parent-intent", unknown.string("assistantEntryId"))
                assertEquals("agent_settled", records.last().string("type"))
                assertFalse(records.any { it.string("type") == "tool_execution_start" })
            }
            for (request in fixture.requests) {
                val messages = request.body.messages()
                assertEquals(listOf("system", "user", "assistant", "tool", "user", "user"), messages.take(6).map { it.string("role") })
                assertEquals("Parent instructions.\n\nUpdated policy.", messages[0].string("content"))
                assertEquals("pending-call", messages[3].string("tool_call_id"))
                assertEquals(
                    "The following is a summary of a branch that this conversation came back from:\n\n<summary>\nAbandoned branch findings. 字🙂</summary>",
                    messages[4].string("content"),
                )
                assertFalse(request.body.toString().contains("Do not send"))
                assertFalse(request.body.toString().contains("Wrong policy"))
                assertEquals(listOf("read"), request.body.getValue("tools").jsonArray.map {
                    it.jsonObject.getValue("function").jsonObject.string("name")
                })
            }
        }
        assertContentEquals(original, Files.readAllBytes(source))
        assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))
    }

    @Test
    fun resumesImportedCompactionWithItsSnapshotAndFullBranchRecoveryDiagnostics() = withTempDirectory { workspace ->
        val source = workspace.resolve("compacted.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-compaction.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val modified = Files.getLastModifiedTime(source)
        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.toString(), "--new-session", target.toString(),
        )
        assertEquals(0, converted.code, converted.stderr)
        val snapshot = readSnapshot(target)
        assertEquals("patch", snapshot.position.leafId)
        val compaction = snapshot.activeBranch.single { it.kind == Kind.COMPACTION }.compaction
        assertEquals(CompactionSource.PI_V3, compaction?.source)
        assertEquals(null, compaction?.summaryModel)
        assertEquals("intent", compaction?.firstKeptEntryId)

        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            repeat(2) {
                val resumed = runCliProcess(
                    "--mode", "json", "--cwd", workspace.toString(), "--session", target.toString(),
                    "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "read", "Continue",
                )
                assertEquals(0, resumed.code, resumed.stderr)
                val records = resumed.jsonRecords()
                val recovery = records.single { it.string("type") == "session_recovery" }
                val unknown = recovery.getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
                assertEquals("unknown-call", unknown.string("toolCallId"))
                assertEquals("unknown", unknown.string("assistantEntryId"))
                assertEquals("agent_settled", records.last().string("type"))
                assertFalse(records.any { it.string("type") == "tool_execution_start" })
            }
            for (request in fixture.requests) {
                val messages = request.body.messages()
                assertEquals(listOf("system", "user", "assistant", "tool", "user"), messages.take(5).map { it.string("role") })
                assertEquals("Snapshot instructions\n\nUpdated policy", messages[0].string("content"))
                assertEquals("Summary of earlier conversation\n\nEarlier work. 字🙂", messages[1].string("content"))
                assertEquals("known-call", messages[3].string("tool_call_id"))
                assertEquals("Recorded notes. 字🙂", messages[3].string("content"))
                assertEquals(1, messages.count { it.string("role") == "system" })
                assertEquals(listOf("read"), request.body.getValue("tools").jsonArray.map {
                    it.jsonObject.getValue("function").jsonObject.string("name")
                })
            }
        }
        assertContentEquals(original, Files.readAllBytes(source))
        assertEquals(modified, Files.getLastModifiedTime(source))
        assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))
    }

    @Test
    fun resumesSystemSectionPatchesAsOneCheckpointWithoutGrantingHistoricalTools() = withTempDirectory { workspace ->
        val source = workspace.resolve("system-patches.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-system-patches.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.toString(), "--new-session", target.toString(),
        )
        assertEquals(0, converted.code, converted.stderr)
        val snapshot = readSnapshot(target)
        assertEquals(listOf("base", "user", "intent", "patch", "result", "answer"), snapshot.activeBranch.map { it.id })
        assertEquals(Kind.SYSTEM_CHECKPOINT, snapshot.activeBranch[3].kind)
        assertEquals("intent", snapshot.activeBranch[4].intentId)
        val system = "Base instructions.\n\nExtra instructions.\n\nCurrent policy.\n\nKeep the evidence. 字🙂"

        ChatFixture { _, exchange -> exchange.respondSse(delta("Continued"), finish()) }.use { fixture ->
            repeat(2) {
                val resumed = runCliProcess(
                    "--mode", "json", "--cwd", workspace.toString(), "--session", target.toString(),
                    "--endpoint", fixture.endpoint, "--model", "fixture-model", "--tools", "read", "Continue",
                )
                assertEquals(0, resumed.code, resumed.stderr)
                val records = resumed.jsonRecords()
                assertEquals("agent_settled", records.last().string("type"))
                assertFalse(records.any { it.string("type") in setOf("session_recovery", "tool_execution_start") })
            }
            for (request in fixture.requests) {
                val messages = request.body.messages()
                assertEquals(system, messages.first().string("content"))
                assertEquals(1, messages.count { it.string("role") == "system" })
                assertEquals(listOf("system", "user", "assistant", "tool", "assistant", "user"), messages.take(6).map { it.string("role") })
                assertEquals("Recorded notes.", messages[3].string("content"))
                val tools = request.body.getValue("tools").jsonArray
                assertEquals(listOf("read"), tools.map { it.jsonObject.getValue("function").jsonObject.string("name") })
            }
        }
        assertContentEquals(original, Files.readAllBytes(source))
        assertFalse(Files.exists(workspace.resolve("notes.txt")))
    }

    @Test
    fun importsPiV3AndResumesTheSelectedBranchInAnotherProcess() = withTempDirectory { workspace ->
        val source = workspace.resolve("pi 记录.jsonl")
        val target = workspace.resolve("imported.jsonl")
        val original = checkNotNull(javaClass.getResourceAsStream("/pi-v3-branched.jsonl")).use { it.readAllBytes() }
        Files.write(source, original)
        val modified = Files.getLastModifiedTime(source)

        val converted = runCliProcess(
            "--cwd", workspace.toString(), "--import-session", source.fileName.toString(), "--new-session", target.toString(),
        )
        val realWorkspace = workspace.toRealPath()
        assertEquals(ProcessResult(0, "${realWorkspace.resolve(target.fileName)}\n", ""), converted)
        assertContentEquals(original, Files.readAllBytes(source))
        assertEquals(modified, Files.getLastModifiedTime(source))
        assertFalse(Files.exists(source.resolveSibling("${source.fileName}.lock")))

        val snapshot = readSnapshot(target)
        assertEquals("kb-fixture-session", snapshot.header.sessionId)
        assertEquals(realWorkspace.toString(), snapshot.header.workspaceId)
        assertEquals(Instant.parse("2026-01-02T03:04:05.123Z").toEpochMilli(), snapshot.header.createdAtMs)
        assertEquals(
            listOf("abc00001", "abc00002", "abc00003", "abc00004", "abc00005", "abc00006", "abc00008", "abc00009", "abc0000a"),
            snapshot.entries.map { it.id },
        )
        assertEquals(listOf("abc00001", "abc00002", "abc00003", "abc00004", "abc00008", "abc00009"), snapshot.activeBranch.map { it.id })
        assertEquals(Kind.MODEL_CHANGE, snapshot.activeBranch.first().kind)
        assertEquals(ModelId("openai", "previous-model"), snapshot.activeBranch.first().modelChange)
        val intent = snapshot.activeBranch[3]
        val result = snapshot.activeBranch[4]
        assertEquals(Kind.TOOL_INTENT, intent.kind)
        assertEquals(Kind.TOOL_RESULT, result.kind)
        assertEquals(intent.id, result.intentId)
        assertEquals(Instant.parse("2026-01-02T03:04:05.500Z").toEpochMilli(), intent.timestampMs)
        val reply = assertIs<Message.Assistant>(intent.payload)
        assertEquals(Usage(31, 9, 6, 0, 46), reply.usage)
        assertEquals(ContentBlock.Thinking("Check both sources."), reply.content.first())
        val feedback = assertIs<Message.ToolResult>(result.payload)
        assertEquals(ToolFailure.Kind.EXECUTION, feedback.failure?.kind)
        assertEquals(17L, feedback.durationMs)
        assertEquals("fixture", feedback.details?.jsonObject?.string("reason"))

        ChatFixture { _, exchange -> exchange.respondSse(delta("续跑成功"), finish()) }.use { fixture ->
            val resumed = runCliProcess(
                "--mode", "json", "--cwd", workspace.toString(), "--session", target.fileName.toString(),
                "--endpoint", fixture.endpoint, "--model", "fixture-model", "--allow-write", "--tools", "write", "Continue",
            )
            assertEquals(0, resumed.code, resumed.stderr)
            val records = resumed.jsonRecords()
            assertEquals("kb-fixture-session", records.first().string("id"))
            val recovery = records[1]
            assertEquals("session_recovery", recovery.string("type"))
            val unconfirmed = recovery.getValue("unconfirmedToolCalls").jsonArray.single().jsonObject
            assertEquals("call-review", unconfirmed.string("toolCallId"))
            assertEquals(intent.id, unconfirmed.string("assistantEntryId"))
            assertEquals("OUTCOME_UNKNOWN", unconfirmed.string("outcome"))
            assertEquals("agent_settled", records.last().string("type"))
            assertFalse(records.any { it.string("type") == "tool_execution_start" })
            assertFalse(Files.exists(workspace.resolve("should-not-write.txt")))

            val request = fixture.requests.single().body
            assertEquals("fixture-model", request.string("model"))
            val messages = request.messages()
            assertEquals(listOf("system", "user", "assistant", "tool", "tool", "assistant", "user"), messages.map { it.string("role") })
            assertEquals("Help with the fixture.\n\nKeep the original notes.\n\nUse UTF-8.", messages[0].string("content"))
            assertEquals("复核记录🙂\nKeep the evidence.", messages[1].string("content"))
            assertEquals("call-save", messages[3].string("tool_call_id"))
            assertEquals("Recorded write failure.", messages[3].string("content"))
            assertEquals("call-review", messages[4].string("tool_call_id"))
            assertEquals("No tool result was recorded. The outcome is unknown.", messages[4].string("content"))
            assertEquals("Selected answer.", messages[5].string("content"))
        }
    }

    @Test
    fun reportsTheOriginalFileAndLineForAnUnsupportedContextReplacement() = withTempDirectory { workspace ->
        val source = workspace.resolve("unsupported.jsonl")
        val target = workspace.resolve("unpublished.jsonl")
        val original = """
            {"type":"session","version":3,"id":"pi-fixture","timestamp":"2026-01-02T03:04:05Z","cwd":"/original"}
            {"type":"message","id":"user","parentId":null,"timestamp":"2026-01-02T03:04:06Z","message":{"role":"user","content":"Original question","timestamp":1767323046000}}
            {"type":"context_edit","id":"edited","parentId":"user","timestamp":"2026-01-02T03:04:07Z","targetId":"user","replacement":{"content":[{"type":"image","data":"unsupported"}]}}
        """.trimIndent()
        Files.writeString(source, original)
        val failed = runCliProcess(
            "--import-session", source.toString(), "--new-session", target.fileName.toString(), "--cwd", workspace.toString(),
        )
        assertEquals(2, failed.code)
        assertEquals("", failed.stdout)
        assertTrue(failed.stderr.contains("unsupported.jsonl' at line 3."), failed.stderr)
        assertTrue(failed.stderr.contains("Unsupported Pi text content block \"image\""), failed.stderr)
        assertEquals(original, Files.readString(source))
        assertFalse(Files.exists(target))

        val missingTarget = runCliProcess("--import-session", source.toString())
        assertEquals(2, missingTarget.code)
        assertTrue(missingTarget.stderr.contains("requires --new-session"), missingTarget.stderr)
        val mixedMode = runCliProcess("--import-session", source.toString(), "--new-session", target.toString(), "--mode", "rpc")
        assertEquals(2, mixedMode.code)
        assertTrue(mixedMode.stderr.contains("accepts only"), mixedMode.stderr)
        assertFalse(Files.exists(target))
    }
}
