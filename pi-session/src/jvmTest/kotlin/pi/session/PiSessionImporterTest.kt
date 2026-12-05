package pi.session

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import pi.ai.Message
import pi.ai.ModelId
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class PiSessionImporterTest {
    @Test
    fun importsModelChangesAsBranchEntriesWithoutClosingToolsOrLosingSystemState() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                modelChange("first", null, "fixture", "first-model"),
                message("system", "first", """{"role":"system","content":"Current instructions"}"""),
                message("question", "system", """{"role":"user","content":"A question"}"""),
                message("intent", "question", toolCall),
                modelChange("next", "intent", "other", "next-字🙂"),
                message("result", "next", toolResult),
                modelChange("sibling", "question", "fixture", "sibling-model"),
                record("label", "selected", "result"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            val entries = snapshot.entries.associateBy { it.id }
            assertEquals(listOf("first", "next", "sibling"), snapshot.entries.filter { it.kind == Kind.MODEL_CHANGE }.map { it.id })
            assertEquals(ModelId("other", "next-字🙂"), log.project().lastModelChange)
            assertEquals(
                listOf(Message.System("Current instructions"), Message.User("A question"),
                    entries.getValue("intent").payload, entries.getValue("result").payload),
                log.project().messages,
            )
            assertTrue(log.project().unconfirmedToolCalls.isEmpty())
            assertEquals("next", entries.getValue("result").parentId)
            assertEquals("intent", entries.getValue("result").intentId)
            log.setLeaf(snapshot.position, "sibling")
            assertEquals(ModelId("fixture", "sibling-model"), log.project().lastModelChange)
            assertEquals(listOf(Message.System("Current instructions"), Message.User("A question")), log.project().messages)
            log.setLeaf(log.snapshot().position, "result")
            assertEquals(ModelId("other", "next-字🙂"), log.project().lastModelChange)
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun compactionMayKeepAModelChangeAndRetainsSelectionBeforeASelfReferentialCut() = runBlocking {
        withImportPaths { source, target ->
            Files.writeString(source, listOf(
                header, user(), message("intent", "question", toolCall),
                modelChange("model", "intent", "fixture", "selected-model"),
                message("result", "model", toolResult),
                compaction("cut-at-model", "result", "model"),
                compaction("self-cut", "cut-at-model", "self-cut"),
            ).joinToString("\n"))
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            assertEquals(ModelId("fixture", "selected-model"), log.project().lastModelChange)
            assertEquals(listOf(summary()), log.project().messages)
            assertTrue(log.project().unconfirmedToolCalls.isEmpty())
            log.setLeaf(log.snapshot().position, "cut-at-model")
            assertEquals("model", log.snapshot().activeBranch.last().compaction?.firstKeptEntryId)
            assertEquals(listOf(summary()), log.project().messages)
            assertEquals(ModelId("fixture", "selected-model"), log.project().lastModelChange)
            assertEquals(summary().estimateTokens(), log.planContext(ContextBudget(1000, 0, 0)).estimate.contextTokens)
            log.setLeaf(log.snapshot().position, "question")
            assertNull(log.project().lastModelChange)
        }
    }

    @Test
    fun invalidModelFieldsAndEditsOfModelEntriesFailAtTheirSourceLineWithoutPublishing() = runBlocking {
        withImportPaths { source, target ->
            val valid = modelChange("model", "question", "fixture", "selected")
            val cases = listOf(
                valid.replace(",\"provider\":\"fixture\"", ""),
                valid.replace("\"provider\":\"fixture\"", "\"provider\":null"),
                valid.replace("\"provider\":\"fixture\"", "\"provider\":42"),
                valid.replace("\"fixture\"", "\" \""),
                valid.replace(",\"modelId\":\"selected\"", ""),
                valid.replace("\"modelId\":\"selected\"", "\"modelId\":null"),
                valid.replace("\"modelId\":\"selected\"", "\"modelId\":[]"),
                valid.replace("\"selected\"", "\"\""),
            ).map { listOf(header, user(), "", it) } + listOf(listOf(
                header, user(), valid, contextEdit("edit", "model", "model", """{"content":"Invalid"}"""),
            ))
            for (lines in cases) {
                val original = lines.joinToString("\n")
                Files.writeString(source, original)
                val failure = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
                assertEquals(4, failure.line)
                assertEquals(source, failure.source)
                assertEquals(original, Files.readString(source))
                assertFalse(Files.exists(target))
                assertOnlySourceExists(source)
            }
        }
    }

    @Test
    fun importsTextEditsWithBranchScopeToolMetadataAndCompactionSelection() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header, user(),
                message("intent", "question", toolCall),
                contextEdit("omit-intent", "intent", "intent", "null"),
                message("result", "omit-intent", toolResult.replace("\"content\":[]", "\"content\":[{\"type\":\"text\",\"text\":\"Raw result\"}]")
                    .dropLast(1) + ",\"durationMs\":17}"),
                contextEdit("short", "result", "result", """{"content":"Short result"}"""),
                contextEdit("question-edit", "short", "question", """{"content":[{"type":"text","text":"Edited"},{"type":"text","text":"字🙂"}]}"""),
                customMessage("custom", "question-edit", "\"Hidden\""),
                contextEdit("custom-edit", "custom", "custom", """{"content":"Edited custom"}"""),
                compaction("compact", "custom-edit", "question"),
                contextEdit("post", "compact", "question", """{"content":"After compaction"}"""),
                contextEdit("sibling", "result", "question", """{"content":"Sibling"}"""),
                record("label", "selected", "post"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            assertEquals(listOf(summary(), Message.User("After compaction"), Message.User("Edited custom")), log.project().messages)
            assertTrue(log.project().unconfirmedToolCalls.isEmpty())
            val snapshot = log.snapshot()
            assertEquals(17L, assertIs<Message.ToolResult>(snapshot.entries.single { it.id == "result" }.payload).durationMs)
            val selected = log.setLeaf(snapshot.position, "question-edit")
            assertEquals(listOf(Message.User("Edited\n字🙂")), log.project().messages)
            log.setLeaf(selected, "sibling")
            assertEquals(listOf(Message.User("Sibling")), log.project().messages)
            log.setLeaf(log.snapshot().position, "result")
            assertEquals(listOf(Message.User("A question")), log.project().messages)
            log.setLeaf(log.snapshot().position, "intent")
            assertEquals(listOf("call"), log.project().unconfirmedToolCalls.map { it.call.id })
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun postCompactionEditCannotRestoreAnOmittedTarget() = runBlocking {
        withImportPaths { source, target ->
            Files.writeString(source, listOf(
                header, user(),
                contextEdit("before", "question", "question", """{"content":"Discarded edit"}"""),
                message("answer", "before", """{"role":"assistant","content":[{"type":"text","text":"Raw answer"}],"stopReason":"stop"}"""),
                compaction("first", "answer", "answer"),
                contextEdit("after", "first", "question", """{"content":"No visible target"}"""),
            ).joinToString("\n"))
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            assertEquals(listOf(summary(), Message.Assistant(listOf(pi.ai.ContentBlock.Text("Raw answer")), pi.ai.StopReason.Stop)), log.project().messages)
            val state = log.snapshot()
            assertEquals(Message.User("A question"), state.entries.single { it.id == "question" }.payload)
            log.setLeaf(state.position, "before")
            assertEquals(listOf(Message.User("Discarded edit")), log.project().messages)
        }
    }

    @Test
    fun rejectsInvalidEditTargetsAndNonTextReplacementsWithoutPublishing() = runBlocking {
        withImportPaths { source, target ->
            val valid = contextEdit("edit", "intent", "question", """{"content":"Replacement"}""")
            val cases = listOf(
                valid.replace(",\"replacement\":{\"content\":\"Replacement\"}", ""),
                valid.replace("{\"content\":\"Replacement\"}", "17"),
                valid.replace("{\"content\":\"Replacement\"}", "{}"),
                valid.replace("\"content\":\"Replacement\"", "\"content\":null"),
                valid.replace("\"content\":\"Replacement\"", "\"content\":[{\"type\":\"image\",\"data\":\"x\"}]"),
                valid.replace("\"targetId\":\"question\"", "\"targetId\":\"missing\""),
                valid.replace("\"targetId\":\"question\"", "\"targetId\":\"metadata\""),
                valid.replace("\"parentId\":\"intent\"", "\"parentId\":null"),
            )
            for (invalid in cases) {
                val original = listOf(header, user(), record("custom", "metadata", "question"), message("intent", "metadata", toolCall), invalid).joinToString("\n")
                Files.writeString(source, original)
                val failure = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
                assertEquals(5, failure.line)
                assertEquals(source, failure.source)
                assertFalse(Files.exists(target))
                assertEquals(original, Files.readString(source))
            }
            assertOnlySourceExists(source)
        }
    }

    @Test
    fun importsNestedCompactionsWithoutReplayingRetainedSummariesOrLosingToolResults() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                user(),
                message("intent", "question", toolCall),
                compaction("older", "intent", "question", system = """{"role":"system","content":"Obsolete system"}""", summary = "Obsolete summary"),
                message("result", "older", toolResult),
                compaction("latest", "result", "intent", system = """{"role":"system","content":"Current system","sections":{"policy":"A"}}"""),
                message("patch", "latest", """{"role":"system","content":"","sections":{"policy":"B"}}"""),
                compaction("cut-at-summary", "result", "older", summary = "Sibling summary"),
                record("label", "selected", "patch"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val bytes = Files.readAllBytes(target)
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            val entries = snapshot.entries.associateBy { it.id }
            val expected = listOf(Message.System("Current system\n\nB"), summary(), entries.getValue("intent").payload, entries.getValue("result").payload)
            assertEquals(expected, log.project().messages)
            assertTrue(log.project().unconfirmedToolCalls.isEmpty())
            assertEquals(3, snapshot.entries.count { it.kind == Kind.COMPACTION })
            assertEquals("older", entries.getValue("cut-at-summary").compaction?.firstKeptEntryId)
            assertEquals(expected.sumOf { it.estimateTokens() }, log.planContext(ContextBudget(1000, 0, 0)).estimate.contextTokens)
            assertContentEquals(bytes, Files.readAllBytes(target))
            val atSummary = log.setLeaf(snapshot.position, "cut-at-summary")
            assertEquals(listOf(summary("Sibling summary")), log.project().messages)
            assertTrue(log.project().unconfirmedToolCalls.isEmpty())
            val previous = log.setLeaf(atSummary, "result")
            assertEquals(
                listOf(Message.System("Obsolete system"), summary("Obsolete summary"), Message.User("A question"),
                    entries.getValue("intent").payload, entries.getValue("result").payload),
                log.project().messages,
            )
            log.setLeaf(previous, "patch")
            assertEquals(expected, assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log.project().messages)
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun importsCustomContextRegardlessOfDisplayAndKeepsItsParentSystemAndEmptyContent() = runBlocking {
        withImportPaths { source, target ->
            val details = """[{"source":"extension","nested":[true,null,17]}]"""
            val original = listOf(
                header,
                message("base", null, """{"role":"system","content":"Base","sections":{"policy":"Parent"}}"""),
                message("question", "base", """{"role":"user","content":"Question"}"""),
                message("intent", "question", toolCall),
                customMessage("hidden", "intent", """"Hidden context 字🙂"""", details = details),
                customMessage("shown", "hidden", """[{"type":"text","text":"A"},{"type":"text","text":"B"}]""", display = true),
                customMessage("empty", "shown", "[]"),
                customMessage("missing", "empty", null),
                customMessage("null", "missing", "null", details = "null"),
                message("patch", "null", """{"role":"system","content":"","sections":{"policy":"Updated"}}"""),
                customMessage("sibling", "question", """"Other branch"""", display = true),
                record("label", "selection", "patch"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val projection = log.project()
            assertEquals(Message.System("Base\n\nUpdated"), projection.messages.first())
            assertEquals(listOf("call"), projection.unconfirmedToolCalls.map { it.call.id })
            assertEquals(
                listOf(Message.User("Hidden context 字🙂"), Message.User("A\nB"), Message.User(""), Message.User(""), Message.User("")),
                projection.messages.takeLast(5),
            )
            val snapshot = log.snapshot()
            val hidden = snapshot.entries.single { it.id == "hidden" }
            assertEquals(CustomMessageMetadata("fixture", false, Json.parseToJsonElement(details)), hidden.customMessage)
            assertEquals(Kind.CUSTOM_MESSAGE, hidden.kind)
            assertEquals(true, snapshot.entries.single { it.id == "shown" }.customMessage?.display)
            val sibling = log.setLeaf(snapshot.position, "sibling")
            assertEquals(listOf(Message.System("Base\n\nParent"), Message.User("Question"), Message.User("Other branch")), log.project().messages)
            log.setLeaf(sibling, "patch")
            assertEquals(projection, log.project())
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun retainsCustomContextAtDirectAndMetadataCompactionCuts() = runBlocking {
        withImportPaths { source, target ->
            Files.writeString(source, listOf(
                header,
                user(),
                record("custom", "metadata", "question"),
                customMessage("injected", "metadata", """"Context""""),
                message("kept", "injected", """{"role":"user","content":"Kept"}"""),
                compaction("direct", "kept", "injected"),
                compaction("mapped", "kept", "metadata"),
            ).joinToString("\n"))
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            assertEquals("injected", snapshot.entries.last().compaction?.firstKeptEntryId)
            val expected = listOf(summary(), Message.User("Context"), Message.User("Kept"))
            assertEquals(expected, log.project().messages)
            log.setLeaf(snapshot.position, "direct")
            assertEquals(expected, log.project().messages)
        }
    }

    @Test
    fun rejectsMalformedCustomContextAndLateResultsWithoutPublishingOrChangingTheSource() = runBlocking {
        withImportPaths { source, target ->
            val valid = customMessage("injected", "intent", """"Context"""")
            val cases = listOf(
                "customType" to valid.replace(",\"customType\":\"fixture\"", ""),
                "customType" to valid.replace("\"customType\":\"fixture\"", "\"customType\":null"),
                "customType" to valid.replace("\"customType\":\"fixture\"", "\"customType\":17"),
                "customType" to valid.replace("\"customType\":\"fixture\"", "\"customType\":\" \""),
                "display" to valid.replace(",\"display\":false", ""),
                "display" to valid.replace("\"display\":false", "\"display\":null"),
                "display" to valid.replace("\"display\":false", "\"display\":\"false\""),
                "display" to valid.replace("\"display\":false", "\"display\":0"),
                "content" to customMessage("injected", "intent", "17"),
                "content" to customMessage("injected", "intent", "{}"),
                "content" to customMessage("injected", "intent", "[null]"),
                "image" to customMessage("injected", "intent", """[{"type":"text","text":"Keep"},{"type":"image","data":"AA==","mimeType":"image/png"}]"""),
                "thinking" to customMessage("injected", "intent", """[{"type":"thinking","thinking":"Hidden"}]"""),
                "JSON" to customMessage("injected", "intent", "\"Context\"", details = "{\"value\":invalid}"),
                "active intent" to (valid + "\n" + message("late", "injected", toolResult)),
            )
            for ((diagnostic, invalid) in cases) {
                val original = listOf(header, user(), message("intent", "question", toolCall), "", invalid).joinToString("\n")
                Files.writeString(source, original)
                val failure = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
                assertEquals(source.toAbsolutePath(), failure.source)
                assertEquals(if (diagnostic == "active intent") 6L else 5L, failure.line)
                assertTrue(failure.reason.contains(diagnostic), failure.reason)
                assertEquals(original, Files.readString(source))
                assertFalse(Files.exists(target))
            }
            assertOnlySourceExists(source)
        }
    }

    @Test
    fun importsBranchSummariesOnTheirParentChainWithoutInheritingTheAbandonedSystem() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                message("base", null, """{"role":"system","content":"Base","sections":{"policy":"Parent policy"}}"""),
                message("question", "base", """{"role":"user","content":"Question"}"""),
                message("abandoned", "question", """{"role":"system","content":"Abandoned","sections":{"policy":"Wrong policy"}}"""),
                branchSummary("summary", "question", "abandoned"),
                message("patch", "summary", """{"role":"system","content":"","sections":{"policy":"Updated"}}"""),
                branchSummary("root", null, "root"),
                record("label", "selection", "patch"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            assertEquals(listOf("base", "question", "summary", "patch"), snapshot.activeBranch.map { it.id })
            assertEquals("abandoned", snapshot.entries.single { it.id == "summary" }.branchSummary?.fromId)
            assertEquals(listOf(Message.System("Base\n\nUpdated"), Message.User("Question"), branchMessage()), log.project().messages)
            val root = log.setLeaf(snapshot.position, "root")
            assertEquals(listOf(branchMessage()), log.project().messages)
            log.setLeaf(root, "abandoned")
            assertEquals(Message.System("Base\n\nAbandoned\n\nWrong policy"), log.project().messages.first())
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun acceptsExtractedBranchOriginsAndUsesSummariesAsCompactionCuts() = runBlocking {
        withImportPaths { source, target ->
            Files.writeString(source, listOf(
                header,
                user(),
                branchSummary("summary", "question", "origin-not-in-export"),
                record("custom", "metadata", "summary"),
                message("kept", "metadata", """{"role":"user","content":"Kept"}"""),
                compaction("compacted", "kept", "summary"),
                compaction("metadata-cut", "kept", "metadata"),
            ).joinToString("\n"))
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            assertEquals(listOf(summary(), Message.User("Kept")), log.project().messages)
            log.setLeaf(snapshot.position, "compacted")
            assertEquals(listOf(summary(), branchMessage(), Message.User("Kept")), log.project().messages)
            assertEquals("origin-not-in-export", snapshot.entries.single { it.id == "summary" }.branchSummary?.fromId)
        }
    }

    @Test
    fun rejectsMalformedBranchSummariesAndResultsCrossingTheirBoundaryWithoutPublishing() = runBlocking {
        withImportPaths { source, target ->
            val valid = branchSummary("summary", "intent", "root")
            val cases = listOf(
                "fromId" to valid.replace(",\"fromId\":\"root\"", ""),
                "fromId" to valid.replace("\"fromId\":\"root\"", "\"fromId\":null"),
                "fromId" to valid.replace("\"fromId\":\"root\"", "\"fromId\":17"),
                "fromId" to valid.replace("\"fromId\":\"root\"", "\"fromId\":\" \""),
                "summary" to valid.replace("Earlier branch", " "),
                "summary" to valid.replace("\"summary\":\"Earlier branch\"", "\"summary\":{}"),
                "active intent" to (valid + "\n" + message("late-result", "summary", toolResult)),
            )
            for ((diagnostic, invalid) in cases) {
                val original = listOf(header, user(), message("intent", "question", toolCall), "", invalid).joinToString("\n")
                Files.writeString(source, original)
                val failure = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
                assertEquals(if (diagnostic == "active intent") 6L else 5L, failure.line)
                assertTrue(failure.reason.contains(diagnostic), failure.reason)
                assertEquals(original, Files.readString(source))
                assertFalse(Files.exists(target))
            }
            assertOnlySourceExists(source)
        }
    }

    @Test
    fun importsCompactionSnapshotsAndContinuesSectionPatchesOnTheirBranch() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                message("base", null, """{"role":"system","content":"Old base","sections":{"old":"Old policy"}}"""),
                message("old", "base", """{"role":"user","content":"Old question"}"""),
                message("kept", "old", """{"role":"user","content":"Kept question"}"""),
                message("instructions", "kept", """{"role":"system","content":"Do not replay"}"""),
                compaction("summary", "instructions", "kept", system = """{"role":"system","content":"Snapshot","sections":{"policy":"A","extra":"B"},"toolsAdded":[{"name":"write"}]}"""),
                message("patch", "summary", """{"role":"system","content":"","sections":{"policy":"Updated","extra":null}}"""),
                compaction("sibling", "instructions", "sibling"),
                record("label", "selection", "patch"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            assertEquals(
                listOf(Message.System("Snapshot\n\nUpdated"), summary(), Message.User("Kept question")),
                log.project().messages,
            )
            val saved = log.snapshot()
            val metadata = assertNotNull(saved.entries.single { it.id == "summary" }.compaction)
            assertEquals(CompactionSource.PI_V3, metadata.source)
            assertNull(metadata.summaryModel)
            assertEquals(Message.System("Snapshot\n\nA\n\nB"), metadata.systemPrompt)
            assertEquals(0L, metadata.tokensBefore)
            val sibling = log.setLeaf(saved.position, "sibling")
            assertEquals(listOf(summary()), log.project().messages)
            log.setLeaf(sibling, "instructions")
            assertEquals(Message.System("Old base\n\nDo not replay\n\nOld policy"), log.project().messages.first())
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun mapsMetadataCutsForwardAndRetainsToolCallsAtNonUserBoundaries() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                user(),
                record("custom", "metadata", "question"),
                message("intent", "metadata", toolCall),
                compaction("summary", "intent", "metadata"),
                message("result", "summary", toolResult),
                compaction("result-cut", "result", "result"),
                record("custom", "empty-metadata", "result"),
                compaction("empty-range", "empty-metadata", "empty-metadata"),
            )
            Files.writeString(source, original.joinToString("\n"))
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            var snapshot = log.snapshot()
            assertEquals("empty-range", snapshot.entries.last().compaction?.firstKeptEntryId)
            assertEquals(listOf(summary()), log.project().messages)
            val resultCut = log.setLeaf(snapshot.position, "result-cut")
            assertEquals(listOf(summary()), log.project().messages) // No orphan result is sent to a model.
            val result = log.setLeaf(resultCut, "result")
            val projected = log.project()
            val entries = log.snapshot().entries.associateBy { it.id }
            assertEquals("intent", entries.getValue("summary").compaction?.firstKeptEntryId)
            assertEquals(listOf(summary(), entries.getValue("intent").payload, entries.getValue("result").payload), projected.messages)
            assertTrue(projected.unconfirmedToolCalls.isEmpty())
            log.setLeaf(result, "summary")
            assertEquals(listOf("call"), log.project().unconfirmedToolCalls.map { it.call.id })
            snapshot = log.snapshot()
            assertEquals("intent", snapshot.activeBranch.last().parentId)
        }
    }

    @Test
    fun replansAndNativelyCompactsImportedSummariesWithoutInventingUserTurnsOrUsage() = runBlocking {
        withImportPaths { source, target ->
            Files.writeString(source, listOf(
                header,
                user(),
                message("answer", "question", """{"role":"assistant","content":[{"type":"text","text":"Answer"}],"stopReason":"stop","usage":{"totalTokens":9999}}"""),
                compaction("summary", "answer", "summary", summary = "Large summary ".repeat(80)),
            ).joinToString("\n"))
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val start = log.snapshot().position
            val first = log.append(start, "first", 7, Message.User("First turn".repeat(60)))
            val budget = ContextBudget(70, 10, 0)
            val oneTurn = log.planContext(budget, usageAfter = SessionPosition(0, null))
            assertTrue(oneTurn.estimate.exceedsInputLimit)
            assertNull(oneTurn.cut)
            assertNull(oneTurn.estimate.providerTokens)
            log.append(first, "second", 8, Message.User("Second turn"))
            val plan = log.planContext(budget)
            assertEquals("second", assertNotNull(plan.cut).firstKeptEntryId)
            val committed = log.appendCompaction(plan, "native", 9, "Updated summary", ModelId("fixture", "summarizer"))
            assertEquals(CompactionSource.NATIVE, log.snapshot().entries.last().compaction?.source)
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            assertEquals(committed, reopened.snapshot().position)
            assertEquals(listOf(summary("Updated summary"), Message.User("Second turn")), reopened.project().messages)
        }
    }

    @Test
    fun rejectsInvalidCompactionFieldsAndCrossBranchCutsAtTheOriginalLine() = runBlocking {
        withImportPaths { source, target ->
            val valid = compaction("summary", "question", "question")
            val cases = listOf(
                "firstKeptEntryId" to valid.replace("\"firstKeptEntryId\":\"question\"", "\"firstKeptEntryId\":\"sibling\""),
                "firstKeptEntryId" to valid.replace("\"firstKeptEntryId\":\"question\"", "\"firstKeptEntryId\":\"future\""),
                "tokensBefore" to valid.replace("\"tokensBefore\":0", "\"tokensBefore\":-1"),
                "tokensBefore" to valid.replace("\"tokensBefore\":0", "\"tokensBefore\":1.5"),
                "tokensBefore" to valid.replace("\"tokensBefore\":0", "\"tokensBefore\":null"),
                "tokensBefore" to valid.replace("\"tokensBefore\":0", "\"tokensBefore\":\"0\""),
                "tokensBefore" to valid.replace("\"tokensBefore\":0", "\"tokensBefore\":9223372036854775808"),
                "summary" to valid.replace("Earlier work", " "),
                "systemMessage" to compaction("summary", "question", "question", system = "null"),
                "systemMessage" to compaction("summary", "question", "question", system = """{"role":"user","content":"Wrong"}"""),
                "system section" to compaction("summary", "question", "question", system = """{"role":"system","content":"","sections":{"policy":17}}"""),
            )
            for ((diagnostic, invalid) in cases) {
                val original = listOf(header, user(), user("sibling"), "", invalid).joinToString("\n")
                Files.writeString(source, original)
                val failure = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
                assertEquals(5L, failure.line)
                assertTrue(failure.reason.contains(diagnostic), failure.reason)
                assertEquals(original, Files.readString(source))
                assertFalse(Files.exists(target))
            }
            assertOnlySourceExists(source)
        }
    }

    @Test
    fun replaysNamedSectionsOnTheirOwnBranchAndKeepsMetadataParents() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                message("base", null, """{"role":"system","content":"Base","sections":{"a":"A1","b":"B1","c":"C1"}}"""),
                message("question", "base", """{"role":"user","content":"Question"}"""),
                message("patch", "question", """{"role":"system","content":[{"type":"text","text":"Extra"},{"type":"text","text":"instructions"}],"sections":{"a":"A2","b":null,"d":"D1"}}"""),
                record("custom", "metadata", "patch"),
                message("readded", "metadata", """{"role":"system","content":"","sections":{"b":"B2","c":""}}"""),
                message("sibling", "question", """{"role":"system","content":"Sibling","sections":{"a":"AX"}}"""),
                record("label", "selection", "readded"),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            assertEquals(listOf("base", "question", "patch", "readded"), snapshot.activeBranch.map { it.id })
            assertEquals(listOf(Kind.SYSTEM_CHECKPOINT, Kind.MESSAGE, Kind.SYSTEM_CHECKPOINT, Kind.SYSTEM_CHECKPOINT), snapshot.activeBranch.map { it.kind })
            assertEquals(
                listOf(Message.System("Base\n\nExtra\ninstructions\n\nA2\n\nD1\n\nB2"), Message.User("Question")),
                log.project().messages,
            )
            val sibling = log.setLeaf(snapshot.position, "sibling")
            assertEquals(listOf(Message.System("Base\n\nSibling\n\nAX\n\nB1\n\nC1"), Message.User("Question")), log.project().messages)
            log.setLeaf(sibling, "question")
            assertEquals(listOf(Message.System("Base\n\nA1\n\nB1\n\nC1"), Message.User("Question")), log.project().messages)
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun importsLatePatchesAndEmptyCheckpointsInsideAToolBatch() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                user(),
                message("late", "question", """{"role":"system","content":"","sections":{"policy":"Only policy"}}"""),
                message("intent", "late", toolCall),
                message("cleared", "intent", """{"role":"system","content":"","sections":{"policy":null}}"""),
                message("tools-only", "cleared", """{"role":"system","content":"","toolsAdded":[{"name":"write"}]}"""),
                message("result", "tools-only", toolResult),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val snapshot = log.snapshot()
            assertEquals("cleared", snapshot.activeBranch.last().parentId)
            assertEquals("intent", snapshot.activeBranch.last().intentId)
            val projected = log.project()
            assertEquals(3, projected.messages.size)
            assertTrue(projected.messages.none { it is Message.System })
            assertTrue(projected.unconfirmedToolCalls.isEmpty())
            log.setLeaf(snapshot.position, "late")
            assertEquals(listOf(Message.System("Only policy"), Message.User("A question")), log.project().messages)
        }
    }

    @Test
    fun preservesOptionalToolDurationsIncludingZero() = runBlocking {
        withImportPaths { source, target ->
            val original = listOf(
                header,
                user(),
                message("intent", "question", toolCall),
                message("result", "intent", toolResult.dropLast(1) + ",\"durationMs\":17}"),
                message("zero", "intent", toolResult.dropLast(1) + ",\"durationMs\":0}"),
                message("legacy", "intent", toolResult),
            ).joinToString("\n")
            Files.writeString(source, original)
            importPiSessionV3(source, target, "workspace")
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            val results = log.snapshot().entries.mapNotNull { it.payload as? Message.ToolResult }
            assertEquals(listOf(17L, 0L, null), results.map { it.durationMs })
            assertEquals(original, Files.readString(source))
        }
    }

    @Test
    fun decodesCrLfAndAnUnterminatedRecordAndCanSelectAPreviousRoot() = runBlocking {
        withImportPaths { source, target ->
            val text = "字🙂".repeat(4300)
            val original = listOf(header, user(text = text), record("label", "selection", null)).joinToString("\r\n")
            Files.writeString(source, original)

            importPiSessionV3(source, target, "workspace")
            assertEquals(original, Files.readString(source))
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target), "workspace")).log
            val snapshot = log.snapshot()
            assertNull(snapshot.position.leafId)
            assertEquals(emptyList(), snapshot.activeBranch)
            assertEquals(Message.User(text), snapshot.entries.single().payload)
            log.setLeaf(snapshot.position, "question")
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target))).log
            assertEquals(listOf(Message.User(text)), reopened.project().messages)
        }
    }

    @Test
    fun rejectsAnInvalidOrUnsupportedRecordWithoutPublishingThePrefix() = runBlocking {
        withImportPaths { source, target ->
            val cases = listOf(
                "parent" to record("label", "forward", "later"),
                "already exists" to user("question"),
                "valid JSON object" to "{\"type\":",
                "valid JSON object" to message(
                    "invalid-arguments", "question", toolCall.replace("{}", """{"key":unquoted}"""),
                ),
                "firstKeptEntryId" to record("compaction", "summary", "question"),
                "customType" to record("custom_message", "extension", "question"),
                "sections object" to message("patch", "question", """{"role":"system","content":"","sections":[]}"""),
                "system section" to message("patch", "question", """{"role":"system","content":"","sections":{"policy":17}}"""),
                "system section" to message("patch", "question", """{"role":"system","content":"","sections":{"policy":{}}}"""),
                "image" to message("image", "question", """{"role":"user","content":[{"type":"image","data":"AAAA"}]}"""),
                "active intent" to message("orphan", "question", toolResult),
                "tool name" to message("wrong-name", "intent", toolResult.replace("read", "write")),
                "durationMs" to message("negative-duration", "intent", toolResult.dropLast(1) + ",\"durationMs\":-1}"),
                "durationMs" to message("fractional-duration", "intent", toolResult.dropLast(1) + ",\"durationMs\":1.5}"),
                "durationMs" to message("string-duration", "intent", toolResult.dropLast(1) + ",\"durationMs\":\"17\"}"),
                "durationMs" to message("null-duration", "intent", toolResult.dropLast(1) + ",\"durationMs\":null}"),
                "durationMs" to message("overflow-duration", "intent", toolResult.dropLast(1) + ",\"durationMs\":9223372036854775808}"),
                "deferred" to message("deferred", "question", """{"role":"assistant","stopReason":"deferred","content":[]}"""),
            )
            for ((diagnostic, invalidRecord) in cases) {
                val original = listOf(header, user(), message("intent", "question", toolCall), "", invalidRecord).joinToString("\n")
                Files.writeString(source, original)
                val failure = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
                assertEquals(source, failure.source)
                assertEquals(5, failure.line)
                assertTrue(failure.reason.contains(diagnostic), failure.reason)
                assertEquals(original, Files.readString(source))
                assertFalse(Files.exists(target))
            }
            assertOnlySourceExists(source)
        }
    }

    @Test
    fun reportsPhysicalLinesForInvalidUtf8AndUnsupportedVersions() = runBlocking {
        withImportPaths { source, target ->
            val future = header.replace("\"version\":3", "\"version\":4")
            Files.writeString(source, future)
            val unsupported = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
            assertEquals(1, unsupported.line)
            assertTrue(unsupported.reason.contains("JSONL v3"))

            val malformed = "$header\n${user()}\n\n".encodeToByteArray() + 0xc3.toByte()
            Files.write(source, malformed)
            val invalid = assertFailsWith<PiSessionImportException> { importPiSessionV3(source, target, "workspace") }
            assertEquals(4, invalid.line)
            assertTrue(invalid.reason.contains("UTF-8"))
            assertContentEquals(malformed, Files.readAllBytes(source))
            assertOnlySourceExists(source)
        }
    }

    @Test
    fun concurrentImportsAndAnExistingSourcePathNeverReplaceAFile() = runBlocking {
        withImportPaths { source, target ->
            val original = "$header\n${user()}\n"
            Files.writeString(source, original)

            val results = List(2) {
                async { runCatching { importPiSessionV3(source, target, "workspace") } }
            }.awaitAll()
            assertEquals(1, results.count { it.isSuccess })
            val conflict = results.single { it.isFailure }.exceptionOrNull()
            assertEquals(Code.ALREADY_EXISTS, assertIs<SessionLogException>(conflict).code)

            val bytes = Files.readAllBytes(target)
            assertEquals(Code.ALREADY_EXISTS, assertFailsWith<SessionLogException> {
                importPiSessionV3(source, target, "other workspace")
            }.code)
            assertEquals(Code.ALREADY_EXISTS, assertFailsWith<SessionLogException> {
                importPiSessionV3(source, source, "workspace")
            }.code)
            assertContentEquals(bytes, Files.readAllBytes(target))
            assertEquals(original, Files.readString(source))
            val log = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(target), "workspace")).log
            assertEquals(listOf(Message.User("A question")), log.project().messages)
        }
    }

    private fun assertOnlySourceExists(source: Path) {
        Files.list(source.parent).use { files -> assertEquals(listOf(source), files.iterator().asSequence().toList()) }
    }

    private suspend fun withImportPaths(action: suspend (source: Path, target: Path) -> Unit) {
        val directory = Files.createTempDirectory("pi-session-import-")
        try {
            action(directory.resolve("source.jsonl"), directory.resolve("target.jsonl"))
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private fun user(id: String = "question", text: String = "A question") =
        message(id, null, """{"role":"user","content":"$text"}""")

    private fun contextEdit(id: String, parent: String, target: String, replacement: String): String =
        record("context_edit", id, parent).dropLast(1) + ",\"targetId\":\"$target\",\"replacement\":$replacement}"

    private fun modelChange(id: String, parent: String?, provider: String, model: String): String =
        record("model_change", id, parent).dropLast(1) + ",\"provider\":\"$provider\",\"modelId\":\"$model\"}"

    private fun message(id: String, parent: String?, body: String): String =
        record("message", id, parent).dropLast(1) + ",\"message\":$body}"

    private fun compaction(
        id: String,
        parent: String,
        cut: String,
        system: String? = null,
        summary: String = "Earlier work",
    ): String {
        val snapshot = system?.let { ",\"systemMessage\":$it" }.orEmpty()
        return record("compaction", id, parent).dropLast(1) +
            ",\"summary\":\"$summary\",\"firstKeptEntryId\":\"$cut\",\"tokensBefore\":0$snapshot}"
    }

    private fun summary(text: String = "Earlier work") = Message.User("Summary of earlier conversation\n\n$text")

    private fun branchSummary(id: String, parent: String?, fromId: String): String =
        record("branch_summary", id, parent).dropLast(1) + ",\"summary\":\"Earlier branch\",\"fromId\":\"$fromId\"}"

    private fun customMessage(id: String, parent: String?, content: String?, display: Boolean = false, details: String? = null): String {
        val body = content?.let { ",\"content\":$it" }.orEmpty()
        val metadata = details?.let { ",\"details\":$it" }.orEmpty()
        return record("custom_message", id, parent).dropLast(1) + ",\"customType\":\"fixture\",\"display\":$display$body$metadata}"
    }

    private fun branchMessage() = Message.User(
        "The following is a summary of a branch that this conversation came back from:\n\n<summary>\nEarlier branch</summary>",
    )

    private fun record(type: String, id: String, parent: String?): String {
        val parentId = parent?.let { "\"$it\"" } ?: "null"
        return """{"type":"$type","id":"$id","parentId":$parentId,"timestamp":"2026-01-02T03:04:06Z"}"""
    }

    private companion object {
        const val header = """{"type":"session","version":3,"id":"fixture","timestamp":"2026-01-02T03:04:05Z","cwd":"/project"}"""
        const val toolCall = """{"role":"assistant","content":[{"type":"toolCall","id":"call","name":"read","arguments":{}}],"stopReason":"toolUse"}"""
        const val toolResult = """{"role":"toolResult","toolCallId":"call","toolName":"read","content":[],"isError":false}"""
    }
}
