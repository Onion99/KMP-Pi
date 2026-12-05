package pi.session

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.ai.Usage
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class SessionContextEditTest {
    @Test
    fun latestEditChangesOnlyProjectedContentAndBranchSelectionRestoresRawMessages() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val raw = Message.Assistant(listOf(ContentBlock.Text("Original")), StopReason.Stop, Usage(totalTokens = 700))
        log.append(log.snapshot().position, "answer", 2, raw)
        log.appendContextEdit(log.snapshot().position, "first", 3, "answer", "First")
        log.appendContextEdit(log.snapshot().position, "omit", 4, "answer", null)
        assertTrue(log.project().messages.isEmpty())
        log.appendContextEdit(log.snapshot().position, "restore", 5, "answer", "Restored 字🙂")
        assertEquals(listOf(raw.copy(content = listOf(ContentBlock.Text("Restored 字🙂")))), log.project().messages)
        assertEquals(raw, log.snapshot().entries.first().payload)
        log.appendContextEdit(log.snapshot().position, "empty", 6, "answer", "")
        assertEquals(listOf(raw.copy(content = listOf(ContentBlock.Text("")))), log.project().messages)
        val saved = log.snapshot().position
        val bytes = storage.bytes.copyOf()
        assertEquals(log.project(), assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
        assertContentEquals(bytes, storage.bytes)
        val selected = log.setLeaf(saved, "answer")
        assertEquals(listOf(raw), log.project().messages)
        log.setLeaf(selected, "restore")
        assertEquals("Restored 字🙂", assertIs<Message.Assistant>(log.project().messages.single()).content.filterIsInstance<ContentBlock.Text>().single().text)
    }

    @Test
    fun editsDoNotCloseRawToolIntentsAndRecoveryDiagnosticsIgnoreModelOmissions() = runTest {
        val log = SessionLog.create(MemorySessionStorage(), "session", "workspace", 1)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        log.appendToolIntent(log.snapshot().position, "intent", 2, Message.Assistant(listOf(call), StopReason.ToolUse))
        log.appendContextEdit(log.snapshot().position, "edit", 3, "intent", null)
        assertTrue(log.project().messages.isEmpty())
        assertEquals(listOf(UnconfirmedToolCall("intent", call)), log.project().unconfirmedToolCalls)
        log.setLeaf(log.snapshot().position, "intent")
        log.setLeaf(log.snapshot().position, "edit")
        val result = Message.ToolResult(
            "call", "read", listOf(ContentBlock.Text("Raw")),
            details = JsonObject(emptyMap()), failure = ToolFailure(ToolFailure.Kind.EXECUTION, "Recorded error"), durationMs = 17,
        )
        log.appendToolResult(log.snapshot().position, "result", 4, "intent", result)
        assertTrue(log.project().unconfirmedToolCalls.isEmpty())
        assertTrue(log.project().messages.isEmpty()) // The now-orphan result is filtered.
        log.setLeaf(log.snapshot().position, "result")
        log.appendContextEdit(log.snapshot().position, "restore", 5, "intent", "No calls")
        assertEquals(listOf(Message.Assistant(listOf(ContentBlock.Text("No calls")), StopReason.ToolUse)), log.project().messages)
        log.setLeaf(log.snapshot().position, "intent")
        log.appendToolResult(log.snapshot().position, "other-result", 6, "intent", result)
        log.appendContextEdit(log.snapshot().position, "shorten", 7, "other-result", "Short")
        assertEquals(result.copy(content = listOf(ContentBlock.Text("Short"))), log.project().messages.last())
        log.appendContextEdit(log.snapshot().position, "hide-result", 8, "other-result", null)
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(log.project().messages.last()).failure?.kind)
        assertTrue(log.project().unconfirmedToolCalls.isEmpty()) // The actual result is persisted.
    }

    @Test
    fun omittedAssistantKeepsReusedLegacyCallIdsInTheirOriginalBatches() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val call = ContentBlock.ToolCall("reused", "read", JsonObject(emptyMap()))
        val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
        log.append(log.snapshot().position, "earlier", 2, assistant)
        log.append(log.snapshot().position, "later", 3, assistant)
        val result = Message.ToolResult("reused", "read", listOf(ContentBlock.Text("Later batch only")), durationMs = 17)
        log.append(log.snapshot().position, "result", 4, result)
        val original = log.project()
        log.appendContextEdit(log.snapshot().position, "omit", 5, "later", null)
        val projection = log.project()
        assertEquals(listOf(UnconfirmedToolCall("earlier", call)), projection.unconfirmedToolCalls)
        assertEquals(2, projection.messages.size)
        assertEquals(assistant, projection.messages.first())
        assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(projection.messages.last()).failure?.kind)
        assertEquals(projection, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
        assertEquals(result, log.snapshot().entries.first { it.id == "result" }.payload)
        log.setLeaf(log.snapshot().position, "result")
        assertEquals(original, log.project())
    }

    @Test
    fun omittedUserAndCustomMessagesKeepLegacyOrphanResultsOutOfRetainedBatches() = runTest {
        for (kind in listOf(Kind.MESSAGE, Kind.CUSTOM_MESSAGE)) {
            val storage = MemorySessionStorage()
            val initial = SessionLog.create(storage, "session", "workspace", 1)
            val call = ContentBlock.ToolCall("reused", "read", JsonObject(emptyMap()))
            val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
            initial.append(initial.snapshot().position, "assistant", 2, assistant)
            storage.bytes += encodeLine(SessionRecord.Entry(
                2, "boundary", "assistant", 3, kind, Message.User("Hidden boundary"),
                customMessage = if (kind == Kind.CUSTOM_MESSAGE) CustomMessageMetadata("fixture", false) else null,
            ))
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
            log.append(log.snapshot().position, "orphan", 4, Message.ToolResult(
                "reused", "read", listOf(ContentBlock.Text("Orphan result")),
            ))
            log.appendContextEdit(log.snapshot().position, "omit", 5, "boundary", null)
            val projection = log.project()
            assertEquals(listOf(UnconfirmedToolCall("assistant", call)), projection.unconfirmedToolCalls)
            assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(projection.messages.last()).failure?.kind)
            assertEquals(2, projection.messages.size)
            storage.bytes += encodeLine(SessionRecord.Entry(
                log.snapshot().position.seq + 1, "compact", "omit", 6, Kind.COMPACTION, Message.User("Summary"),
                compaction = CompactionMetadata("assistant", 0, source = CompactionSource.PI_V3),
            ))
            val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
            assertEquals(
                projection.copy(messages = listOf(Message.User("Summary of earlier conversation\n\nSummary")) + projection.messages),
                restored.project(),
            )
        }
    }

    @Test
    fun omittingLegacyResultsDoesNotPromoteDuplicatesOrLetWrongNamesConsumeCalls() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        val call = ContentBlock.ToolCall("call", "read", JsonObject(emptyMap()))
        val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
        val result = Message.ToolResult("call", "read", listOf(ContentBlock.Text("First result")), durationMs = 17)
        log.append(log.snapshot().position, "assistant", 2, assistant)
        log.append(log.snapshot().position, "wrong-name", 3, result.copy(toolName = "other"))
        log.append(log.snapshot().position, "first", 4, result)
        log.append(log.snapshot().position, "duplicate", 5, result.copy(content = listOf(ContentBlock.Text("Duplicate"))))
        for (target in listOf("first", "wrong-name", "duplicate")) {
            log.setLeaf(log.snapshot().position, "duplicate")
            log.appendContextEdit(log.snapshot().position, "omit-$target", 6, target, null)
            val projection = log.project()
            assertEquals(2, projection.messages.size, target)
            assertEquals(assistant, projection.messages.first())
            if (target == "first") {
                assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, assertIs<Message.ToolResult>(projection.messages.last()).failure?.kind)
            } else {
                assertEquals(result, projection.messages.last())
            }
            assertTrue(projection.unconfirmedToolCalls.isEmpty())
            assertEquals(projection, assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log.project())
        }
    }

    @Test
    fun compactionSelectsEditsByRetainedRangeAndPlanningUsesOnlyVisibleTurnsAndFreshUsage() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.append(log.snapshot().position, "old", 1, Message.User("Old ".repeat(300)))
        log.append(log.snapshot().position, "kept", 2, Message.User("Original"))
        log.appendContextEdit(log.snapshot().position, "before", 3, "kept", "Edited")
        // A cut at the edit keeps the edit but omits its target, so it contributes no text.
        storage.bytes += encodeLine(SessionRecord.Entry(
            4, "compact", "before", 4, Kind.COMPACTION, Message.User("Summary"),
            compaction = CompactionMetadata("before", 0, source = CompactionSource.PI_V3),
        ))
        val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nSummary")), reopened.project().messages)
        reopened.setLeaf(reopened.snapshot().position, "before")
        reopened.appendContextEdit(reopened.snapshot().position, "hide-old", 5, "old", null)
        val budget = ContextBudget(100, 10, 0)
        val initial = SessionPosition(0, null)
        reopened.append(reopened.snapshot().position, "answer", 6, Message.Assistant(
            listOf(ContentBlock.Text("Answer")), StopReason.Stop, Usage(inputTokens = 4000, outputTokens = 1),
        ))
        assertNotNull(reopened.planContext(budget, usageAfter = initial).estimate.providerTokens)
        reopened.appendContextEdit(reopened.snapshot().position, "short", 7, "kept", "Short")
        val plan = reopened.planContext(budget, usageAfter = initial)
        assertNull(plan.estimate.providerTokens)
        assertNull(plan.cut)
        assertEquals(plan.estimate.contextTokens, reopened.project().messages.sumOf { it.estimateTokens() })
        val forged = plan.copy(cut = CompactionCut("kept", emptyList(), emptyList()))
        assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
            reopened.appendCompaction(forged, "invalid", 8, "Invalid", ModelId("fixture", "summary"))
        }.code)
        reopened.append(reopened.snapshot().position, "next", 9, Message.User("Next ".repeat(100)))
        val retained = Message.User("Edited next ".repeat(100))
        reopened.appendContextEdit(reopened.snapshot().position, "edit-next", 10, "next", retained.text)
        val finalPlan = reopened.planContext(budget)
        val cut = assertNotNull(finalPlan.cut)
        assertEquals("next", cut.firstKeptEntryId)
        assertEquals(Message.User("Short"), cut.messagesToSummarize.first())
        assertTrue(cut.messagesToSummarize.none { it is Message.User && it.text.contains("Old") })
        assertEquals(listOf(retained), cut.retainedMessages)
        reopened.appendCompaction(finalPlan, "native", 11, "Updated summary", ModelId("fixture", "summary"))
        val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(storage)).log
        assertEquals(listOf(Message.User("Summary of earlier conversation\n\nUpdated summary"), retained), restored.project().messages)
    }

    @Test
    fun rejectsInvalidTargetsAndMalformedEditsWithoutChangingBytesOrPosition() = runTest {
        val storage = MemorySessionStorage()
        val log = SessionLog.create(storage, "session", "workspace", 1)
        log.appendSystemCheckpoint(log.snapshot().position, "system", 1, Message.System("System"))
        log.append(log.snapshot().position, "sibling", 2, Message.User("Sibling"))
        log.setLeaf(log.snapshot().position, "system")
        log.append(log.snapshot().position, "user", 3, Message.User("User"))
        log.appendContextEdit(log.snapshot().position, "edit", 4, "user", "Edited")
        val prefix = log.snapshot()
        val bytes = storage.bytes.copyOf()
        for (target in listOf("missing", "sibling", "system", "edit", " ")) {
            assertEquals(Code.INVALID_RECORD, assertFailsWith<SessionLogException> {
                log.appendContextEdit(prefix.position, "invalid", 5, target, null)
            }.code)
            assertEquals(prefix, log.snapshot())
            assertContentEquals(bytes, storage.bytes)
        }
        val valid = SessionRecord.Entry(
            prefix.position.seq + 1, "invalid", "edit", 5, Kind.CONTEXT_EDIT, Message.User(""),
            contextEdit = ContextEditMetadata("user", omit = true),
        )
        for (record in listOf(
            valid.copy(contextEdit = null),
            valid.copy(payload = Message.System("Wrong role")),
            valid.copy(payload = Message.User("Must be empty")),
            valid.copy(kind = Kind.MESSAGE),
            valid.copy(customMessage = CustomMessageMetadata("fixture", false)),
        )) {
            val damaged = bytes + encodeLine(record) + "partial".encodeToByteArray()
            storage.bytes = damaged
            val corrupt = assertIs<SessionOpenResult.Corrupt>(SessionLog.open(storage))
            assertEquals(prefix, corrupt.validPrefix)
            assertContentEquals(damaged, storage.bytes)
        }
    }
}
