package pi.session

import kotlin.text.CharacterCodingException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.ToolDefinition
import pi.ai.hasValidJsonLiterals
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

sealed interface SessionOpenResult {
    data class Ready(val log: SessionLog, val discardedTailBytes: Long) : SessionOpenResult

    data class Corrupt(val line: Long, val reason: String, val validPrefix: SessionSnapshot?) : SessionOpenResult

    data class UnsupportedVersion(val schemaVersion: Int) : SessionOpenResult

    data object WorkspaceMismatch : SessionOpenResult
}

/** An open writer and its last known persisted state. Open again after a disk conflict or uncertain write. */
class SessionLog private constructor(
    private val storage: SessionStorage,
    private val state: SessionState,
    private var persistedBytes: Long,
) {
    private val mutex = Mutex()

    val header: SessionRecord.Header get() = state.header

    suspend fun snapshot(): SessionSnapshot = mutex.withLock { state.snapshot() }

    /** Returns the committed entry at the active leaf, or null for an empty branch. */
    suspend fun activeLeaf(): SessionRecord.Entry? = mutex.withLock { state.activeLeaf() }

    /** Projects the current branch without copying entries from other branches. */
    suspend fun project(): SessionProjection = SessionProjector.project(mutex.withLock { state.activeBranch() })

    /**
     * Evaluates the model history using the tools effective for the next request.
     * Supply [usageAfter] when subsequent replies used the same model, tools, and projected prefix.
     */
    suspend fun planContext(
        budget: ContextBudget,
        tools: List<ToolDefinition> = emptyList(),
        usageAfter: SessionPosition? = null,
    ): ContextPlan = planContext(budget, tools, usageAfter, requireOverLimit = true)

    /**
     * Evaluates the model history and selects a cut even within [budget] when [requireOverLimit] is false,
     * for provider-reported overflow recovery.
     */
    suspend fun planContext(
        budget: ContextBudget,
        tools: List<ToolDefinition> = emptyList(),
        usageAfter: SessionPosition? = null,
        requireOverLimit: Boolean,
    ): ContextPlan {
        val (position, branch) = mutex.withLock { state.position to state.activeBranch() }
        return ContextCompactor.plan(position, branch, budget, tools, usageAfter, requireOverLimit)
    }

    /** Appends a transcript message. Use [appendToolIntent] and [appendToolResult] for new tool batches. */
    suspend fun append(expected: SessionPosition, id: String, timestampMs: Long, message: Message): SessionPosition =
        appendEntry(expected, id, timestampMs, Kind.MESSAGE, message)

    /** Persists the run marker together with its first user message, before any model or tool work. */
    suspend fun appendRunStart(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        message: Message.User,
        runId: Long,
    ): SessionPosition = appendEntry(expected, id, timestampMs, Kind.MESSAGE, message, runStart = RunStartMetadata(runId))

    /** Persists a diagnostic only; pending inputs are never replayed automatically. */
    suspend fun appendRunEnd(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        termination: RunEndMetadata,
    ): SessionPosition = appendEntry(
        expected, id, timestampMs, Kind.RUN_END, Message.User(""), runEnd = termination.immutableCopy(),
    )

    /** Replaces earlier system instructions with a complete prompt, including an empty prompt to clear them. */
    suspend fun appendSystemCheckpoint(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        message: Message.System,
    ): SessionPosition = appendEntry(expected, id, timestampMs, Kind.SYSTEM_CHECKPOINT, message)

    /** Changes only an ancestor's model-visible text. Null omits it; raw history is retained. */
    suspend fun appendContextEdit(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        targetId: String,
        replacement: String?,
    ): SessionPosition = appendEntry(
        expected, id, timestampMs, Kind.CONTEXT_EDIT, Message.User(replacement.orEmpty()),
        contextEdit = ContextEditMetadata(targetId, omit = replacement == null),
    )

    /** Records a branch's explicit model selection without changing the host's provider. */
    suspend fun appendModelChange(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        model: ModelId,
    ): SessionPosition = appendEntry(expected, id, timestampMs, Kind.MODEL_CHANGE, Message.User(""), modelChange = model)

    /** Commits the assistant reply and all its accepted calls before the host invokes any tools in the batch. */
    suspend fun appendToolIntent(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        assistant: Message.Assistant,
    ): SessionPosition = appendEntry(expected, id, timestampMs, Kind.TOOL_INTENT, assistant)

    /** Commits one result for a call from the identified intent on the active branch. */
    suspend fun appendToolResult(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        intentId: String,
        result: Message.ToolResult,
    ): SessionPosition = appendEntry(expected, id, timestampMs, Kind.TOOL_RESULT, result, intentId)

    /** Commits a summary if the plan still identifies the current log position. */
    suspend fun appendCompaction(
        plan: ContextPlan,
        id: String,
        timestampMs: Long,
        summary: String,
        summaryModel: ModelId,
    ): SessionPosition {
        val cut = plan.cut ?: throw SessionLogException(Code.INVALID_RECORD, "The context plan has no compaction cut.")
        return appendEntry(
            plan.position,
            id,
            timestampMs,
            Kind.COMPACTION,
            Message.User(summary),
            compaction = CompactionMetadata(cut.firstKeptEntryId, plan.estimate.contextTokens, summaryModel),
        )
    }

    private suspend fun appendEntry(
        expected: SessionPosition,
        id: String,
        timestampMs: Long,
        kind: Kind,
        payload: Message,
        intentId: String? = null,
        compaction: CompactionMetadata? = null,
        contextEdit: ContextEditMetadata? = null,
        modelChange: ModelId? = null,
        runStart: RunStartMetadata? = null,
        runEnd: RunEndMetadata? = null,
    ): SessionPosition =
        write(expected) {
            SessionRecord.Entry(
                seq = expected.seq + 1,
                id = id,
                parentId = expected.leafId,
                timestampMs = timestampMs,
                kind = kind,
                payload = payload.immutableCopy(),
                intentId = intentId,
                compaction = compaction,
                contextEdit = contextEdit,
                modelChange = modelChange,
                runStart = runStart,
                runEnd = runEnd,
            )
        }

    /** Selects an existing entry, or resets the leaf to allow a new root. */
    suspend fun setLeaf(expected: SessionPosition, leafId: String?): SessionPosition =
        write(expected) { SessionRecord.SetLeaf(expected.seq + 1, leafId) }

    private suspend fun write(expected: SessionPosition, recordFor: () -> SessionRecord): SessionPosition {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (!mutex.tryLock()) throw SessionLogException(Code.CONFLICT, "The session log is busy.")
        try {
            if (expected != state.position) {
                throw SessionLogException(Code.CONFLICT, "The expected sequence or active leaf has changed.")
            }
            val record = recordFor()
            state.problemWith(record)?.let { throw SessionLogException(Code.INVALID_RECORD, it) }
            val bytes = encodeLine(record)
            caller.ensureActive()
            return withContext(NonCancellable) {
                storage.withExclusiveFile(create = false) { file ->
                    // Under the storage lock, complete appends only increase the committed length.
                    if (file.size != persistedBytes) {
                        throw SessionLogException(Code.CONFLICT, "The session file has changed. Open it again.")
                    }
                    file.append(bytes)
                    state.apply(record)
                    persistedBytes += bytes.size
                    state.position
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    companion object {
        suspend fun create(
            storage: SessionStorage,
            sessionId: String,
            workspaceId: String,
            createdAtMs: Long,
        ): SessionLog {
            val header = SessionRecord.Header(SessionRecord.SCHEMA_VERSION, sessionId, workspaceId, createdAtMs)
            headerProblem(header)?.let { throw SessionLogException(Code.INVALID_RECORD, it) }
            val bytes = encodeLine(header)
            currentCoroutineContext().ensureActive()
            return withContext(NonCancellable) {
                storage.withExclusiveFile(create = true) { file ->
                    file.append(bytes)
                    SessionLog(storage, SessionState(header), bytes.size.toLong())
                }
            }
        }

        suspend fun open(storage: SessionStorage): SessionOpenResult = open(storage, expectedWorkspaceId = null)

        /** Checks the workspace identity under the file lock, before repairing an incomplete tail. */
        suspend fun open(storage: SessionStorage, expectedWorkspaceId: String?): SessionOpenResult {
            val caller = currentCoroutineContext()
            return storage.withExclusiveFile(create = false) { file ->
                recover(storage, file, SessionLineReader(file::read) { caller.ensureActive() }, expectedWorkspaceId)
            }
        }

        private fun recover(
            storage: SessionStorage,
            file: SessionFile,
            lines: SessionLineReader,
            expectedWorkspaceId: String?,
        ): SessionOpenResult {
            var recovered: SessionState? = null
            try {
                val first = lines.nextLine()
                    ?: return SessionOpenResult.Corrupt(1, "The session header is incomplete or missing.", null)
                val envelope = Json.parseToJsonElement(first) as? JsonObject
                if (envelope == null || !envelope.hasValidJsonLiterals() || envelope["type"] != JsonPrimitive("header")) {
                    return SessionOpenResult.Corrupt(1, "The first record must be a session header.", null)
                }
                val version = (envelope["schemaVersion"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                if (version != null && version > SessionRecord.SCHEMA_VERSION) {
                    return SessionOpenResult.UnsupportedVersion(version)
                }
                if (version != SessionRecord.SCHEMA_VERSION) {
                    return SessionOpenResult.Corrupt(1, "Invalid session schema version.", null)
                }
                val header = Json.decodeFromJsonElement<SessionRecord>(envelope) as SessionRecord.Header
                headerProblem(header)?.let { return SessionOpenResult.Corrupt(1, it, null) }
                if (expectedWorkspaceId != null && header.workspaceId != expectedWorkspaceId) {
                    return SessionOpenResult.WorkspaceMismatch
                }
                recovered = SessionState(header)
                while (true) {
                    val line = lines.nextLine() ?: break
                    val body = Json.parseToJsonElement(line) as? JsonObject
                    require(body != null && body.hasValidJsonLiterals()) { "Invalid JSON record." }
                    val record = Json.decodeFromJsonElement<SessionRecord>(body)
                    recovered.problemWith(record)?.let {
                        return SessionOpenResult.Corrupt(lines.lineNumber, it, recovered.snapshot())
                    }
                    val retained = if (record is SessionRecord.Entry) {
                        record.copy(payload = record.payload.immutableCopy(), runEnd = record.runEnd?.immutableCopy())
                    } else {
                        record
                    }
                    recovered.apply(retained)
                }
            } catch (_: CharacterCodingException) {
                return SessionOpenResult.Corrupt(
                    lines.lineNumber,
                    "Invalid UTF-8 in a complete record.",
                    recovered?.snapshot(),
                )
            } catch (_: IllegalArgumentException) {
                return SessionOpenResult.Corrupt(lines.lineNumber, "Invalid JSON record or fields.", recovered?.snapshot())
            }

            val tailBytes = file.size - lines.completeBytes
            if (tailBytes > 0) file.truncate(lines.completeBytes)
            return SessionOpenResult.Ready(SessionLog(storage, recovered, lines.completeBytes), tailBytes)
        }
    }
}

internal fun headerProblem(header: SessionRecord.Header): String? = when {
    header.sessionId.isBlank() -> "The session ID is blank."
    header.workspaceId.isBlank() -> "The workspace ID is blank."
    else -> null
}

internal fun encodeLine(record: SessionRecord): ByteArray = try {
    if (record is SessionRecord.Entry) {
        require(record.payload.hasValidStructuredJson()) { "The record contains invalid JSON literals." }
        require(record.customMessage?.details?.hasValidJsonLiterals() != false) { "The custom details contain invalid JSON literals." }
    }
    (Json.encodeToString<SessionRecord>(record) + '\n').encodeToByteArray(throwOnInvalidSequence = true)
} catch (invalid: CharacterCodingException) {
    throw SessionLogException(Code.INVALID_RECORD, "The record contains invalid Unicode.", invalid)
} catch (invalid: IllegalArgumentException) {
    throw SessionLogException(Code.INVALID_RECORD, "The record cannot be encoded as JSON.", invalid)
}

private fun Message.hasValidStructuredJson(): Boolean = when (this) {
    is Message.Assistant -> content.all { it !is ContentBlock.ToolCall || it.arguments.hasValidJsonLiterals() }
    is Message.ToolResult -> details?.hasValidJsonLiterals() != false
    is Message.System, is Message.User -> true
}
