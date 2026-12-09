package pi.session

import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.SessionRecord.Kind

data class SessionProjection(
    val messages: List<Message>,
    val unconfirmedToolCalls: List<UnconfirmedToolCall>,
    /** Latest explicit selection on the full active branch, independent of compaction and text edits. */
    val lastModelChange: ModelId? = null,
    /** Full-branch diagnostics, including runs whose terminal outcome was never recorded. */
    val runDiagnostics: List<SessionRunDiagnostic> = emptyList(),
)

/** A missing termination means OUTCOME_UNKNOWN, not proof that the process or model failed. */
data class SessionRunDiagnostic(
    val startEntryId: String,
    val runId: Long,
    val endEntryId: String?,
    val termination: RunEndMetadata?,
)

data class UnconfirmedToolCall(val assistantEntryId: String, val call: ContentBlock.ToolCall)

/** Projects request history and recovery diagnostics from a [SessionLog] snapshot. */
object SessionProjector {
    fun project(snapshot: SessionSnapshot): SessionProjection = project(snapshot.activeBranch)

    internal fun project(
        activeBranch: List<SessionRecord.Entry>,
        compactionEntry: SessionRecord.Entry? = activeBranch.latestCompaction(),
        onProjectedEntry: ((SessionRecord.Entry, Int) -> Unit)? = null,
    ): SessionProjection {
        val checkpoint = activeBranch.lastOrNull { it.isSystemBoundary() }
        val firstKeptIndex = compactionEntry?.compaction?.firstKeptEntryId?.let { id ->
            activeBranch.indexOfFirst { it.id == id }.also { check(it >= 0) }
        } ?: 0
        val history = buildList {
            for ((index, entry) in activeBranch.withIndex()) {
                if (index == firstKeptIndex && compactionEntry != null) add(compactionEntry)
                // A Pi cut may retain older compaction entries. Only the selected summary
                // contributes context; older summaries must not split a retained tool batch.
                if (entry.kind == Kind.COMPACTION || entry.kind == Kind.SYSTEM_CHECKPOINT) continue
                if (entry.payload is Message.System) {
                    if (checkpoint == null || entry.seq > checkpoint.seq) add(entry)
                } else if (index >= firstKeptIndex) {
                    add(entry)
                }
            }
        }
        // Edits participate only when selected by the latest compaction's retained range.
        val edits = history.filter { it.kind == Kind.CONTEXT_EDIT }.associateBy { checkNotNull(it.contextEdit).targetId }
        val projected = projectTranscript(history, checkpoint, onProjectedEntry, edits = edits)
        // A cut can start within a tool batch. Match visible results only to visible calls,
        // while recovery diagnostics still inspect every accepted call on the full branch.
        return projected.copy(
            runDiagnostics = runDiagnostics(activeBranch),
            lastModelChange = activeBranch.lastOrNull { it.kind == Kind.MODEL_CHANGE }?.modelChange,
            unconfirmedToolCalls = if (compactionEntry == null && edits.isEmpty()) projected.unconfirmedToolCalls else {
                projectTranscript(activeBranch, includeSummaries = false).unconfirmedToolCalls
            },
        )
    }

    private fun runDiagnostics(branch: List<SessionRecord.Entry>): List<SessionRunDiagnostic> {
        val runs = linkedMapOf<String, SessionRunDiagnostic>()
        for (entry in branch) {
            entry.runStart?.let { runs[entry.id] = SessionRunDiagnostic(entry.id, it.runId, null, null) }
            entry.runEnd?.let { end ->
                val start = checkNotNull(runs[end.startEntryId])
                runs[end.startEntryId] = start.copy(endEntryId = entry.id, termination = end)
            }
        }
        return buildList {
            for (run in runs.values) {
                val end = run.termination
                if (end == null || end.outcome != RunOutcome.COMPLETED ||
                    end.pendingSteering.isNotEmpty() || end.pendingFollowUp.isNotEmpty()
                ) add(run)
            }
        }
    }

    private fun projectTranscript(
        entries: List<SessionRecord.Entry>,
        checkpoint: SessionRecord.Entry? = null,
        onProjectedEntry: ((SessionRecord.Entry, Int) -> Unit)? = null,
        includeSummaries: Boolean = true,
        edits: Map<String, SessionRecord.Entry> = emptyMap(),
    ): SessionProjection {
        val unconfirmed = mutableListOf<UnconfirmedToolCall>()
        val messages = buildList {
            val system = checkpoint?.systemPrompt()
            if (system != null && system.text.isNotEmpty()) {
                onProjectedEntry?.invoke(checkNotNull(checkpoint), size)
                add(system)
            }
            var assistantEntry: SessionRecord.Entry? = null
            val pendingCalls = linkedMapOf<String, ContentBlock.ToolCall>()
            val omittedResults = mutableSetOf<String>()
            val heldSystemEntries = mutableListOf<SessionRecord.Entry>()

            fun addEntry(entry: SessionRecord.Entry, message: Message = entry.payload) {
                onProjectedEntry?.invoke(entry, size)
                add(message)
            }

            fun matchesPendingResult(entry: SessionRecord.Entry, message: Message.ToolResult): Boolean {
                val intentId = assistantEntry?.takeIf { it.kind == Kind.TOOL_INTENT }?.id
                return entry.intentId == intentId && pendingCalls[message.toolCallId]?.name == message.toolName &&
                    message.toolCallId !in omittedResults
            }

            fun closeToolBatch() {
                if (pendingCalls.isNotEmpty()) {
                    val source = checkNotNull(assistantEntry)
                    val truncated = (source.payload as Message.Assistant).stopReason == StopReason.Length
                    val failure = if (truncated) truncatedArguments else unknownOutcome
                    for (call in pendingCalls.values) {
                        if (!truncated) unconfirmed.add(UnconfirmedToolCall(source.id, call))
                        add(Message.ToolResult(
                            toolCallId = call.id,
                            toolName = call.name,
                            content = listOf(ContentBlock.Text(failure.message)),
                            failure = failure,
                        ))
                    }
                    pendingCalls.clear()
                }
                assistantEntry = null
                omittedResults.clear()
                for (entry in heldSystemEntries) addEntry(entry)
                heldSystemEntries.clear()
            }

            for (source in entries) {
                if (source.kind == Kind.SYSTEM_CHECKPOINT || source.kind == Kind.CONTEXT_EDIT ||
                    source.kind == Kind.MODEL_CHANGE || source.kind == Kind.RUN_END
                ) continue
                val edit = edits[source.id]
                if (edit != null && checkNotNull(edit.contextEdit).omit) {
                    // Hidden messages still separate the original tool batches. Otherwise a
                    // later legacy result with a reused call ID could confirm an earlier call.
                    when (val message = source.payload) {
                        is Message.User, is Message.Assistant -> closeToolBatch()
                        is Message.ToolResult -> if (matchesPendingResult(source, message)) {
                            // The first recorded result still owns this call; do not promote
                            // a later legacy duplicate when its model-visible text is omitted.
                            omittedResults.add(message.toolCallId)
                        }
                        is Message.System -> Unit
                    }
                    continue
                }
                val entry = if (edit == null) source else {
                    val text = (edit.payload as Message.User).text
                    val replacement = when (val message = source.payload) {
                        is Message.User -> message.copy(text = text)
                        is Message.Assistant -> message.copy(content = listOf(ContentBlock.Text(text)))
                        is Message.ToolResult -> message.copy(content = listOf(ContentBlock.Text(text)))
                        is Message.System -> message
                    }
                    source.copy(payload = replacement)
                }
                if (entry.kind == Kind.BRANCH_SUMMARY) {
                    closeToolBatch()
                    if (includeSummaries) {
                        val summary = entry.payload as Message.User
                        addEntry(entry, Message.User(
                            "The following is a summary of a branch that this conversation came back from:\n\n" +
                                "<summary>\n${summary.text}</summary>",
                        ))
                    }
                    continue
                }
                if (entry.kind == Kind.COMPACTION) {
                    if (includeSummaries) {
                        closeToolBatch()
                        val summary = entry.payload as Message.User
                        // A summary is context, not the start of a user turn for future cuts.
                        add(Message.User("Summary of earlier conversation\n\n${summary.text}"))
                    }
                    continue
                }
                when (val message = entry.payload) {
                    is Message.Assistant -> {
                        closeToolBatch()
                        if (message.stopReason == StopReason.Aborted || message.stopReason is StopReason.Error) continue
                        val content = buildList(message.content.size) {
                            for (block in message.content) {
                                if (block is ContentBlock.ToolCall) {
                                    // Legacy message records can contain malformed calls.
                                    if (block.id.isBlank() || block.name.isBlank() || block.id in pendingCalls) continue
                                    pendingCalls[block.id] = block
                                }
                                add(block)
                            }
                        }
                        assistantEntry = entry
                        addEntry(entry, if (content.size == message.content.size) message else message.copy(content = content))
                    }
                    is Message.ToolResult -> {
                        if (matchesPendingResult(entry, message)) {
                            pendingCalls.remove(message.toolCallId)
                            addEntry(entry)
                            if (pendingCalls.isEmpty()) closeToolBatch()
                        }
                    }
                    is Message.System -> {
                        if (pendingCalls.isEmpty()) addEntry(entry) else heldSystemEntries.add(entry)
                    }
                    is Message.User -> {
                        closeToolBatch()
                        addEntry(entry)
                    }
                }
            }
            closeToolBatch()
        }
        return SessionProjection(messages, buildList(unconfirmed.size) { addAll(unconfirmed) })
    }

    private val truncatedArguments = ToolFailure(
        ToolFailure.Kind.TRUNCATED_ARGUMENTS,
        "The response reached the output limit and tool arguments may be incomplete.",
    )
    private val unknownOutcome = ToolFailure(
        ToolFailure.Kind.OUTCOME_UNKNOWN,
        "No tool result was recorded. The outcome is unknown.",
    )
}
