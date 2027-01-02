package dev.pik.coding.session

import dev.pik.agent.AgentMessage
import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asLlmOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.Usage
import dev.pik.ai.model.UserMessage
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.contentText
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.ai.util.formatIsoUtc
import dev.pik.ai.util.getCurrentSystemMessage
import dev.pik.ai.util.getEnv
import dev.pik.ai.util.shortHexId
import dev.pik.ai.util.uuidv7
import dev.pik.cli.session.CliHandoffBuilder
import dev.pik.coding.messages.BranchSummaryMessage
import dev.pik.coding.messages.CompactionSummaryMessage
import dev.pik.coding.messages.CustomAppMessage
import dev.pik.coding.platform.AppendWriter
import dev.pik.coding.platform.DirectoryScanner
import dev.pik.coding.platform.FileStamp
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.PIK_CODING_AGENT_SESSION_DIR_ENV
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.directoryScanner
import dev.pik.coding.platform.expandHomePath
import dev.pik.coding.platform.needsLineSeparator
import dev.pik.coding.platform.persistentAppendFiles
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.streamingPrivateFiles
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.resolveAgentDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Append-only tree-structured JSONL session manager compatible with TS Pi v3 session files.
 * Supports branching, labels, compaction boundaries, context edits, and in-memory or file persistence.
 */
public class SessionManager private constructor(
    private val cwd: String,
    private val sessionDir: String,
    private var sessionFile: String?,
    private val persist: Boolean,
    private val fs: FileSystem,
) {
    private class EntrySlot(
        val id: String,
        val parentId: String?,
        val type: String,
        val timestamp: String = "",
        val customType: String? = null,
        val messageRole: String? = null,
        val rawLine: String? = null,
        val statsFastPathSafe: Boolean = false,
        val hasUsageField: Boolean = false,
        var decoded: SessionEntry? = null,
        var invalid: Boolean = false,
        var parentSlot: EntrySlot? = null,
    )

    private val lock: PikLock = createPikLock()
    private var header: SessionHeader? = null
    private val slots = mutableListOf<EntrySlot>()
    private val slotById = LinkedHashMap<String, EntrySlot>()
    private val labelsById = LinkedHashMap<String, Pair<String, String>>() // targetId -> (label, timestamp)
    private var leafId: String? = null
    private var flushedToDisk: Boolean = false
    private var dirtyOnDisk: Boolean = false
    private var separateFirstAppend = false
    private val opaqueLines = mutableMapOf<Int, MutableList<String>>()
    private var hasAssistantEntry: Boolean = false
    private var hasCompactionSlot: Boolean = false
    private var hasContextEditSlot: Boolean = false
    private var isLinearSlots: Boolean = true
    private var cachedSessionName: String? = null
    private var appendWriter: AppendWriter? = null
    private var appendWriterPath: String? = null

    private fun registerSlotLocked(slot: EntrySlot) {
        val prevLast = if (slots.isNotEmpty()) slots[slots.size - 1] else null
        slot.parentSlot = slot.parentId?.let { slotById[it] }
        if (isLinearSlots) {
            val expectedParentId = prevLast?.id
            if (slot.parentId != expectedParentId) {
                isLinearSlots = false
            }
        }
        if (slot.type == "compaction") hasCompactionSlot = true
        else if (slot.type == "context_edit") hasContextEditSlot = true
        slots += slot
        slotById[slot.id] = slot
    }

    private fun slotForDecoded(entry: SessionEntry): EntrySlot = EntrySlot(
        id = entry.id,
        parentId = entry.parentId,
        type = when (entry) {
            is SessionMessageEntry -> "message"
            is ThinkingLevelChangeEntry -> "thinking_level_change"
            is ModelChangeEntry -> "model_change"
            is UsageEntry -> "usage"
            is CompactionEntry -> "compaction"
            is BranchSummaryEntry -> "branch_summary"
            is CustomEntry -> "custom"
            is CustomMessageEntry -> "custom_message"
            is ContextEditEntry -> "context_edit"
            is LabelEntry -> "label"
            is SessionInfoEntry -> "session_info"
        },
        timestamp = entry.timestamp,
        customType = (entry as? CustomEntry)?.customType,
        messageRole = (entry as? SessionMessageEntry)?.message?.role,
        rawLine = null,
        decoded = entry,
    )

    private fun decodeSlotOrNullLocked(slot: EntrySlot): SessionEntry? {
        slot.decoded?.let { return it }
        if (slot.invalid) return null
        val raw = slot.rawLine ?: run {
            slot.invalid = true
            return null
        }
        val parsed = runCatching {
            when (slot.type) {
                "message" -> PikAiJson.decodeFromString(SessionMessageEntry.serializer(), raw)
                "custom" -> PikAiJson.decodeFromString(CustomEntry.serializer(), raw)
                "usage" -> PikAiJson.decodeFromString(UsageEntry.serializer(), raw)
                else -> PikAiJson.decodeFromString(FileEntry.serializer(), raw) as? SessionEntry
            }
        }.getOrNull()
        if (parsed == null) {
            slot.invalid = true
            return null
        }
        slot.decoded = parsed
        return parsed
    }

    private fun closeAppendWriterLocked() {
        val w = appendWriter
        appendWriter = null
        appendWriterPath = null
        if (w != null) runCatching { w.close() }
    }

    public fun getCwd(): String = cwd
    public fun getSessionDir(): String = sessionDir
    public fun getSessionFile(): String? = lock.withLock { sessionFile }
    public fun getHeader(): SessionHeader? = lock.withLock { header }
    public fun getSessionId(): String = lock.withLock { header?.id ?: "" }
    public fun getLeafId(): String? = lock.withLock { leafId }
    public fun getEntries(): List<SessionEntry> = lock.withLock {
        val out = ArrayList<SessionEntry>(slots.size)
        for (slot in slots) decodeSlotOrNullLocked(slot)?.let(out::add)
        out
    }
    internal fun getEntryCountAndLastId(): Pair<Int, String?> = lock.withLock {
        val sz = slots.size
        sz to (if (sz > 0) slots[sz - 1].id else null)
    }
    internal fun getEntriesSlice(fromIndex: Int, expectedPrevId: String?): Pair<Int, List<SessionEntry>> = lock.withLock {
        val sz = slots.size
        if (sz == 0) return@withLock 0 to emptyList()
        val canIncrement = fromIndex in 1..sz && expectedPrevId != null && slots[fromIndex - 1].id == expectedPrevId
        val start = if (canIncrement) fromIndex else 0
        val out = ArrayList<SessionEntry>(sz - start)
        for (i in start until sz) decodeSlotOrNullLocked(slots[i])?.let(out::add)
        start to out
    }
    /**
     * Single-lock backward ancestor scan starting at [startId] via direct [EntrySlot.parentSlot]
     * pointers, stopping at the first ID matching [matchId] (when non-null), [matchSet], or
     * [stopPredicate]. Avoids per-step lock acquisition and HashMap lookups during binding indexing.
     */
    internal fun findAncestorMatch(
        startId: String?,
        matchId: String?,
        matchSet: Set<String>?,
        stopPredicate: (String) -> Boolean,
    ): String? = lock.withLock {
        var cur = startId?.let { slotById[it] }
        var steps = 0
        val maxSteps = slots.size + 1
        while (cur != null && steps <= maxSteps) {
            val cid = cur.id
            if (matchId != null && cid == matchId) return@withLock cid
            if (matchSet != null && cid in matchSet) return@withLock cid
            if (stopPredicate(cid)) return@withLock null
            cur = cur.parentSlot ?: cur.parentId?.let { slotById[it] }
            steps++
        }
        null
    }

    internal class CliDeltaResult(
        val foundSyncedAnchor: Boolean,
        val crossOrBoundary: Boolean,
        val overflowed: Boolean,
        val deltaReversed: List<AgentMessage>,
    ) {
        companion object {
            val EMPTY_FOUND: CliDeltaResult = CliDeltaResult(
                foundSyncedAnchor = true,
                crossOrBoundary = false,
                overflowed = false,
                deltaReversed = emptyList(),
            )
            val NOT_FOUND: CliDeltaResult = CliDeltaResult(
                foundSyncedAnchor = false,
                crossOrBoundary = false,
                overflowed = false,
                deltaReversed = emptyList(),
            )
            val BOUNDARY_HIT: CliDeltaResult = CliDeltaResult(
                foundSyncedAnchor = false,
                crossOrBoundary = true,
                overflowed = false,
                deltaReversed = emptyList(),
            )
            val OVERFLOWED: CliDeltaResult = CliDeltaResult(
                foundSyncedAnchor = false,
                crossOrBoundary = false,
                overflowed = true,
                deltaReversed = emptyList(),
            )
        }
    }

    /**
     * Single-lock bounded backward walk collecting message entries strictly between
     * [syncedLeafEntryId] and [leafId] via direct [EntrySlot.parentSlot] pointers.
     * Immediately halts when a compaction/branch_summary boundary, foreign-provider assistant
     * message, or [maxMessages] overflow is encountered without decoding older entries.
     */
    internal fun collectCliDeltaLocked(
        leafId: String,
        syncedLeafEntryId: String,
        providerId: String,
        maxMessages: Int,
        stopOnBoundary: Boolean,
    ): CliDeltaResult = lock.withLock {
        var deltaReversed: ArrayList<AgentMessage>? = null
        var crossOrBoundary = false
        var cur: EntrySlot? = slotById[leafId]
        var steps = 0
        val maxSteps = slots.size + 1
        while (cur != null && steps <= maxSteps) {
            if (cur.id == syncedLeafEntryId) {
                val list = deltaReversed
                return@withLock if (list == null && !crossOrBoundary) {
                    CliDeltaResult.EMPTY_FOUND
                } else {
                    CliDeltaResult(
                        foundSyncedAnchor = true,
                        crossOrBoundary = crossOrBoundary,
                        overflowed = false,
                        deltaReversed = list ?: emptyList(),
                    )
                }
            }
            if (cur.invalid) {
                return@withLock if (!crossOrBoundary && deltaReversed == null) {
                    CliDeltaResult.NOT_FOUND
                } else {
                    CliDeltaResult(false, crossOrBoundary, false, deltaReversed ?: emptyList())
                }
            }
            when (cur.type) {
                "compaction", "branch_summary" -> {
                    crossOrBoundary = true
                    if (stopOnBoundary) {
                        return@withLock if (deltaReversed == null) {
                            CliDeltaResult.BOUNDARY_HIT
                        } else {
                            CliDeltaResult(false, crossOrBoundary = true, overflowed = false, deltaReversed)
                        }
                    }
                }
                "message" -> {
                    val currentSize = deltaReversed?.size ?: 0
                    if (currentSize >= maxMessages) {
                        return@withLock if (!crossOrBoundary && deltaReversed == null) {
                            CliDeltaResult.OVERFLOWED
                        } else {
                            CliDeltaResult(false, crossOrBoundary, overflowed = true, deltaReversed ?: emptyList())
                        }
                    }
                    val entry = decodeSlotOrNullLocked(cur) as? SessionMessageEntry
                        ?: return@withLock if (!crossOrBoundary && deltaReversed == null) {
                            CliDeltaResult.NOT_FOUND
                        } else {
                            CliDeltaResult(false, crossOrBoundary, false, deltaReversed ?: emptyList())
                        }
                    val list = deltaReversed ?: ArrayList<AgentMessage>(minOf(maxMessages + 1, 17)).also {
                        deltaReversed = it
                    }
                    list.add(entry.message)
                    val asst = entry.message.asAssistantOrNull()
                    if (asst != null && !asst.provider.equals(providerId, ignoreCase = true)) {
                        crossOrBoundary = true
                        if (stopOnBoundary) {
                            return@withLock CliDeltaResult(false, crossOrBoundary = true, overflowed = false, list)
                        }
                    }
                }
                else -> Unit
            }
            cur = cur.parentSlot ?: cur.parentId?.let { slotById[it] }
            steps++
        }
        if (!crossOrBoundary && deltaReversed == null) {
            CliDeltaResult.NOT_FOUND
        } else {
            CliDeltaResult(false, crossOrBoundary, false, deltaReversed ?: emptyList())
        }
    }

    internal fun getCustomEntriesSlice(
        customType: String,
        fromIndex: Int,
        expectedPrevId: String?,
    ): Pair<Int, List<CustomEntry>> = lock.withLock {
        val sz = slots.size
        if (sz == 0) return@withLock 0 to emptyList()
        val canIncrement = fromIndex in 1..sz && expectedPrevId != null && slots[fromIndex - 1].id == expectedPrevId
        val start = if (canIncrement) fromIndex else 0
        val out = ArrayList<CustomEntry>()
        for (i in start until sz) {
            val slot = slots[i]
            if (slot.type == "custom" && slot.customType == customType) {
                val entry = decodeSlotOrNullLocked(slot) as? CustomEntry
                if (entry != null) out.add(entry)
            }
        }
        start to out
    }
    internal fun accumulateStatsSlice(
        fromIndex: Int,
        expectedPrevId: String?,
        onReset: () -> Unit,
        onUser: () -> Unit,
        onToolResultNoUsage: () -> Unit,
        onDecodedEntry: (SessionEntry) -> Unit,
    ): Int = lock.withLock {
        val sz = slots.size
        if (sz == 0) {
            onReset()
            return@withLock 0
        }
        val canIncrement = fromIndex in 1..sz && expectedPrevId != null && slots[fromIndex - 1].id == expectedPrevId
        val start = if (canIncrement) fromIndex else 0
        if (start == 0) onReset()
        for (i in start until sz) {
            val slot = slots[i]
            val already = slot.decoded
            if (already != null) {
                onDecodedEntry(already)
                continue
            }
            if (slot.invalid) continue
            when (slot.type) {
                "message" -> when (slot.messageRole) {
                    "user" -> {
                        if (slot.statsFastPathSafe) {
                            onUser()
                        } else {
                            decodeSlotOrNullLocked(slot)?.let(onDecodedEntry)
                        }
                    }
                    "toolResult" -> {
                        if (slot.statsFastPathSafe && !slot.hasUsageField) {
                            onToolResultNoUsage()
                        } else {
                            decodeSlotOrNullLocked(slot)?.let(onDecodedEntry)
                        }
                    }
                    "assistant" -> decodeSlotOrNullLocked(slot)?.let(onDecodedEntry)
                    else -> decodeSlotOrNullLocked(slot)?.let(onDecodedEntry)
                }
                "usage" -> decodeSlotOrNullLocked(slot)?.let(onDecodedEntry)
                "compaction", "branch_summary" -> {
                    val raw = slot.rawLine
                    if (raw == null || raw.contains("\"usage\"")) {
                        decodeSlotOrNullLocked(slot)?.let(onDecodedEntry)
                    }
                }
                // Other entry types (custom, label, model_change, thinking_level_change, session_info, etc.)
                // do not affect session message/token/cost statistics; leave them lazy!
            }
        }
        start
    }

    internal fun hasEntryTypeOnBranch(type: String, fromId: String? = leafId): Boolean = lock.withLock {
        var current = fromId?.let { slotById[it] }
        val visited = HashSet<String>()
        while (current != null && visited.add(current.id)) {
            if (!current.invalid && current.type == type) return@withLock true
            current = current.parentId?.let { slotById[it] }
        }
        false
    }

    internal fun getUserEntriesOnBranch(fromId: String? = leafId): List<SessionMessageEntry> = lock.withLock {
        val result = ArrayDeque<SessionMessageEntry>()
        var current = fromId?.let { slotById[it] }
        val visited = HashSet<String>()
        while (current != null && visited.add(current.id)) {
            if (!current.invalid && current.type == "message" && current.messageRole == "user") {
                val decoded = decodeSlotOrNullLocked(current) as? SessionMessageEntry
                if (decoded != null && decoded.message.role == "user") {
                    result.addFirst(decoded)
                }
            }
            current = current.parentId?.let { slotById[it] }
        }
        result.toList()
    }

    internal fun collectBranchEntriesBackToCommonAncestor(
        oldLeafId: String,
        newLeafId: String?,
    ): Pair<String?, List<SessionEntry>> = lock.withLock {
        val oldPathIds = HashSet<String>()
        var cursor: EntrySlot? = slotById[oldLeafId]
        while (cursor != null && oldPathIds.add(cursor.id)) {
            cursor = cursor.parentId?.let { slotById[it] }
        }

        var commonAncestorId: String? = null
        if (newLeafId != null) {
            val visitedNew = HashSet<String>()
            var newCursor: EntrySlot? = slotById[newLeafId]
            while (newCursor != null && visitedNew.add(newCursor.id)) {
                if (newCursor.id in oldPathIds) {
                    commonAncestorId = newCursor.id
                    break
                }
                newCursor = newCursor.parentId?.let { slotById[it] }
            }
        }

        val collected = ArrayList<SessionEntry>()
        val visited = HashSet<String>()
        var walk: EntrySlot? = slotById[oldLeafId]
        while (walk != null && walk.id != commonAncestorId && visited.add(walk.id)) {
            val entry = decodeSlotOrNullLocked(walk) ?: break
            collected.add(entry)
            walk = walk.parentId?.let { slotById[it] }
        }
        collected.reverse()
        commonAncestorId to collected
    }

    internal fun getEntryParentId(id: String): String? = lock.withLock { slotById[id]?.parentId }
    public fun getEntry(id: String): SessionEntry? = lock.withLock { slotById[id]?.let { decodeSlotOrNullLocked(it) } }
    public fun getLabel(id: String): String? = lock.withLock { labelsById[id]?.first }

    public fun getSessionName(): String? = lock.withLock { cachedSessionName }

    public fun newSession(id: String = uuidv7(), parentSession: String? = null): String? = lock.withLock {
        if (dirtyOnDisk) rewriteFile()
        closeAppendWriterLocked()
        opaqueLines.clear()
        separateFirstAppend = false
        val now = currentTimeMillis()
        val iso = formatIsoUtc(now)
        header = SessionHeader(
            version = CURRENT_SESSION_VERSION,
            id = id,
            timestamp = iso,
            cwd = cwd,
            parentSession = parentSession,
        )
        slots.clear()
        slotById.clear()
        labelsById.clear()
        leafId = null
        flushedToDisk = false
        dirtyOnDisk = false
        hasAssistantEntry = false
        hasCompactionSlot = false
        hasContextEditSlot = false
        isLinearSlots = true
        cachedSessionName = null

        if (persist) {
            val safeTs = iso.replace(":", "-").replace(".", "-")
            sessionFile = fs.resolve(sessionDir, "${safeTs}_$id.jsonl")
        } else {
            sessionFile = null
        }
        sessionFile
    }

    public fun appendMessage(message: AgentMessage): String = lock.withLock {
        val entry = SessionMessageEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            message = message,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendModelChange(provider: String, modelId: String): String = lock.withLock {
        val entry = ModelChangeEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            provider = provider,
            modelId = modelId,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendThinkingLevelChange(thinkingLevel: String): String = lock.withLock {
        val entry = ThinkingLevelChangeEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            thinkingLevel = thinkingLevel,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendUsage(kind: String, provider: String, model: String, usage: Usage, note: String? = null): String = lock.withLock {
        val entry = UsageEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            kind = kind,
            provider = provider,
            model = model,
            usage = usage,
            note = note,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendCompaction(
        summary: String,
        firstKeptEntryId: String,
        tokensBefore: Long,
        details: JsonElement? = null,
        usage: Usage? = null,
        fromHook: Boolean? = null,
        systemMessage: SystemMessage? = null,
    ): String = lock.withLock {
        val entry = CompactionEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            summary = summary,
            firstKeptEntryId = firstKeptEntryId,
            tokensBefore = tokensBefore,
            details = details,
            usage = usage,
            fromHook = fromHook,
            systemMessage = systemMessage,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendBranchSummary(
        fromId: String,
        summary: String,
        details: JsonElement? = null,
        usage: Usage? = null,
        fromHook: Boolean? = null,
    ): String = lock.withLock {
        val entry = BranchSummaryEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            fromId = fromId,
            summary = summary,
            details = details,
            usage = usage,
            fromHook = fromHook,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendCustomEntry(customType: String, data: JsonElement? = null): String = lock.withLock {
        val entry = CustomEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            customType = customType,
            data = data,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendCustomMessageEntry(
        customType: String,
        content: List<dev.pik.ai.model.ContentBlock>,
        display: Boolean = true,
        details: JsonElement? = null,
    ): String = lock.withLock {
        val entry = CustomMessageEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            customType = customType,
            content = content,
            details = details,
            display = display,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendLabel(targetId: String, label: String?): String = lock.withLock {
        require(targetId in slotById) { "Target entry $targetId not found" }
        val ts = formatIsoUtc(currentTimeMillis())
        val entry = LabelEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = ts,
            targetId = targetId,
            label = label,
        )
        if (label != null) labelsById[targetId] = label to ts else labelsById.remove(targetId)
        appendEntry(entry)
        entry.id
    }

    public fun appendContextEdit(
        targetId: String,
        replacement: ContextEditReplacement? = null,
    ): String = lock.withLock {
        require(targetId in slotById) { "Target entry $targetId not found" }
        val entry = ContextEditEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            targetId = targetId,
            replacement = replacement,
        )
        appendEntry(entry)
        entry.id
    }

    public fun appendSessionInfo(name: String): String = lock.withLock {
        val trimmed = name.trim()
        val entry = SessionInfoEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            name = trimmed,
        )
        cachedSessionName = trimmed
        appendEntry(entry)
        entry.id
    }

    /** Move the active leaf pointer to [entryId] so subsequent appends branch from there. */
    public fun branch(entryId: String?) = lock.withLock {
        if (entryId != null) {
            require(entryId in slotById) { "Entry $entryId not found" }
        }
        leafId = entryId
    }

    /** Create an empty child session preserving [persist], [cwd], [sessionDir], and `parentSession`. */
    public fun createEmptyBranchedSession(): SessionManager = lock.withLock {
        val child = SessionManager(cwd, sessionDir, null, persist, fs)
        child.newSession(parentSession = sessionFile)
        child
    }

    /** Create a new branched session file containing entries from root up to [leafEntryId]. */
    public fun createBranchedSession(leafEntryId: String): SessionManager = lock.withLock {
        val pathSlots = ArrayDeque<EntrySlot>()
        var current = slotById[leafEntryId]
        val visited = HashSet<String>()
        while (current != null && visited.add(current.id)) {
            if (!current.invalid) {
                pathSlots.addFirst(current)
            }
            current = current.parentId?.let { slotById[it] }
        }
        val child = SessionManager(cwd, sessionDir, null, persist, fs)
        child.newSession(parentSession = sessionFile)
        for (src in pathSlots) {
            val copied = EntrySlot(
                id = src.id,
                parentId = src.parentId,
                type = src.type,
                timestamp = src.timestamp,
                customType = src.customType,
                messageRole = src.messageRole,
                rawLine = src.rawLine,
                statsFastPathSafe = src.statsFastPathSafe,
                hasUsageField = src.hasUsageField,
                decoded = src.decoded,
                invalid = src.invalid,
            )
            child.registerSlotLocked(copied)
            when (copied.type) {
                "label" -> {
                    val entry = decodeSlotOrNullLocked(copied) as? LabelEntry
                    if (entry != null) {
                        if (entry.label != null) child.labelsById[entry.targetId] = entry.label to entry.timestamp
                        else child.labelsById.remove(entry.targetId)
                    }
                }
                "session_info" -> {
                    val entry = decodeSlotOrNullLocked(copied) as? SessionInfoEntry
                    if (entry != null) child.cachedSessionName = entry.name
                }
                "message" -> {
                    if (copied.messageRole == "assistant") child.hasAssistantEntry = true
                }
            }
            child.leafId = copied.id
        }
        if (persist && child.slots.isNotEmpty()) {
            child.rewriteFile()
        }
        child
    }

    /** Walk parent pointers from [fromId] (default: current leaf) back to root, returning root-to-leaf order. */
    public fun getBranch(fromId: String? = leafId): List<SessionEntry> = lock.withLock {
        val result = ArrayDeque<SessionEntry>()
        var current = fromId?.let { slotById[it] }
        val visited = HashSet<String>()
        while (current != null && visited.add(current.id)) {
            decodeSlotOrNullLocked(current)?.let(result::addFirst)
            current = current.parentId?.let { slotById[it] }
        }
        result.toList()
    }

    /** Build a tree view of all entries in this session (iterative + cycle-safe). */
    public fun getTree(): List<SessionTreeNode> = lock.withLock {
        val n = slots.size
        if (n == 0) return@withLock emptyList()
        if (isLinearSlots) {
            var childNode: SessionTreeNode? = null
            for (i in n - 1 downTo 0) {
                val slot = slots[i]
                val decodedEntry = decodeSlotOrNullLocked(slot) ?: continue
                val lbl = labelsById[slot.id]
                childNode = SessionTreeNode(
                    entry = decodedEntry,
                    children = if (childNode != null) listOf(childNode) else emptyList(),
                    label = lbl?.first,
                    labelTimestamp = lbl?.second,
                )
            }
            return@withLock if (childNode != null) listOf(childNode) else emptyList()
        }

        val indexById = HashMap<String, Int>(n * 2)
        for (i in 0 until n) indexById[slots[i].id] = i
        val childrenIdx = arrayOfNulls<MutableList<Int>>(n)
        val rootIndices = ArrayList<Int>(4)
        for (i in 0 until n) {
            val pid = slots[i].parentId
            val pIdx = if (pid != null) indexById[pid] else null
            if (pIdx == null) {
                rootIndices.add(i)
            } else {
                val list = childrenIdx[pIdx] ?: ArrayList<Int>(2).also { childrenIdx[pIdx] = it }
                list.add(i)
            }
        }

        val visited = BooleanArray(n)
        val built = arrayOfNulls<List<SessionTreeNode>>(n)
        val stackIdx = IntArray(n * 2)
        val stackExp = BooleanArray(n * 2)
        var sp = 0
        for (i in rootIndices.lastIndex downTo 0) {
            val r = rootIndices[i]
            if (!visited[r]) {
                visited[r] = true
                stackIdx[sp] = r
                stackExp[sp] = false
                sp++
            }
        }
        while (sp > 0) {
            sp--
            val idx = stackIdx[sp]
            if (!stackExp[sp]) {
                stackIdx[sp] = idx
                stackExp[sp] = true
                sp++
                val kids = childrenIdx[idx]
                if (kids != null) {
                    for (k in kids.lastIndex downTo 0) {
                        val c = kids[k]
                        if (!visited[c]) {
                            visited[c] = true
                            stackIdx[sp] = c
                            stackExp[sp] = false
                            sp++
                        }
                    }
                }
            } else {
                val slot = slots[idx]
                val kids = childrenIdx[idx]
                val kidNodes: List<SessionTreeNode> = if (kids == null || kids.isEmpty()) {
                    emptyList()
                } else if (kids.size == 1) {
                    built[kids[0]] ?: emptyList()
                } else {
                    val out = ArrayList<SessionTreeNode>(kids.size)
                    for (k in kids) {
                        built[k]?.let(out::addAll)
                    }
                    out
                }
                val decodedEntry = decodeSlotOrNullLocked(slot)
                built[idx] = if (decodedEntry != null) {
                    val lbl = labelsById[slot.id]
                    listOf(
                        SessionTreeNode(
                            entry = decodedEntry,
                            children = kidNodes,
                            label = lbl?.first,
                            labelTimestamp = lbl?.second,
                        ),
                    )
                } else {
                    kidNodes
                }
            }
        }
        if (rootIndices.size == 1) {
            built[rootIndices[0]] ?: emptyList()
        } else {
            val res = ArrayList<SessionTreeNode>(rootIndices.size)
            for (r in rootIndices) built[r]?.let(res::addAll)
            res
        }
    }

    /**
     * Builds a lightweight metadata-only tree for interactive `/tree` navigation without decoding
     * full JSON payloads on lazy slots. Extracts bounded previews directly from raw JSONL lines.
     */
    public fun getTreeSummaries(previewLimit: Int = 160): List<SessionTreeSummaryNode> = lock.withLock {
        val n = slots.size
        if (n == 0) return@withLock emptyList()

        fun buildSummary(slot: EntrySlot, kids: List<SessionTreeSummaryNode>): SessionTreeSummaryNode? {
            if (slot.invalid) return null
            val lbl = labelsById[slot.id]
            val decoded = slot.decoded
            val preview = if (decoded != null) {
                buildDecodedEntryPreview(decoded, previewLimit)
            } else {
                buildLazySlotPreview(slot, previewLimit)
            }
            val ts = decoded?.timestamp ?: slot.timestamp
            return SessionTreeSummaryNode(
                id = slot.id,
                parentId = slot.parentId,
                timestamp = ts,
                preview = preview,
                children = kids,
                label = lbl?.first,
                labelTimestamp = lbl?.second,
            )
        }

        if (isLinearSlots) {
            var childNode: SessionTreeSummaryNode? = null
            for (i in n - 1 downTo 0) {
                val node = buildSummary(slots[i], if (childNode != null) listOf(childNode) else emptyList())
                if (node != null) childNode = node
            }
            return@withLock if (childNode != null) listOf(childNode) else emptyList()
        }

        val indexById = HashMap<String, Int>(n * 2)
        for (i in 0 until n) indexById[slots[i].id] = i
        val childrenIdx = arrayOfNulls<MutableList<Int>>(n)
        val rootIndices = ArrayList<Int>(4)
        for (i in 0 until n) {
            val pid = slots[i].parentId
            val pIdx = if (pid != null) indexById[pid] else null
            if (pIdx == null) {
                rootIndices.add(i)
            } else {
                val list = childrenIdx[pIdx] ?: ArrayList<Int>(2).also { childrenIdx[pIdx] = it }
                list.add(i)
            }
        }
        val visited = BooleanArray(n)
        val built = arrayOfNulls<List<SessionTreeSummaryNode>>(n)
        val stackIdx = IntArray(n * 2)
        val stackExp = BooleanArray(n * 2)
        var sp = 0
        for (i in rootIndices.lastIndex downTo 0) {
            val r = rootIndices[i]
            if (!visited[r]) {
                visited[r] = true
                stackIdx[sp] = r
                stackExp[sp] = false
                sp++
            }
        }
        while (sp > 0) {
            sp--
            val idx = stackIdx[sp]
            if (!stackExp[sp]) {
                stackIdx[sp] = idx
                stackExp[sp] = true
                sp++
                val kids = childrenIdx[idx]
                if (kids != null) {
                    for (k in kids.lastIndex downTo 0) {
                        val c = kids[k]
                        if (!visited[c]) {
                            visited[c] = true
                            stackIdx[sp] = c
                            stackExp[sp] = false
                            sp++
                        }
                    }
                }
            } else {
                val kids = childrenIdx[idx]
                val kidNodes: List<SessionTreeSummaryNode> = if (kids == null || kids.isEmpty()) {
                    emptyList()
                } else if (kids.size == 1) {
                    built[kids[0]] ?: emptyList()
                } else {
                    val out = ArrayList<SessionTreeSummaryNode>(kids.size)
                    for (k in kids) built[k]?.let(out::addAll)
                    out
                }
                val node = buildSummary(slots[idx], kidNodes)
                built[idx] = if (node != null) listOf(node) else kidNodes
            }
        }
        if (rootIndices.size == 1) {
            built[rootIndices[0]] ?: emptyList()
        } else {
            val res = ArrayList<SessionTreeSummaryNode>(rootIndices.size)
            for (r in rootIndices) built[r]?.let(res::addAll)
            res
        }
    }

    private fun buildDecodedEntryPreview(entry: SessionEntry, limit: Int): String = when (entry) {
        is CustomEntry -> entry.customType.take(limit)
        is CustomMessageEntry -> "${entry.customType}: ${extractBlocksPreview(entry.content, limit)}".take(limit)
        is CompactionEntry -> "compaction (${entry.tokensBefore} tok): ${entry.summary}".take(limit)
        is BranchSummaryEntry -> "branch summary: ${entry.summary}".take(limit)
        is ModelChangeEntry -> "model ${entry.provider}/${entry.modelId}".take(limit)
        is ThinkingLevelChangeEntry -> "thinking ${entry.thinkingLevel}".take(limit)
        is SessionMessageEntry -> {
            val message = entry.message
            val user = message.asUserOrNull()
            val asst = message.asAssistantOrNull()
            val tr = message.asToolResultOrNull()
            val body = when {
                user != null -> extractBlocksPreview(user.content, limit)
                asst != null -> {
                    val txt = extractBlocksPreview(asst.content, limit)
                    if (txt.isNotEmpty()) txt else {
                        val toolNames = asst.content.filterIsInstance<ToolCall>().joinToString(",") { it.name }
                        if (toolNames.isNotEmpty()) "[tools: $toolNames]" else ""
                    }
                }
                tr != null -> {
                    val status = if (tr.isError) "ERR" else "OK"
                    val txt = extractBlocksPreview(tr.content, limit)
                    "${tr.toolName}($status) $txt"
                }
                else -> ""
            }
            "${message.role} $body".take(limit)
        }
        else -> entry::class.simpleName?.removeSuffix("Entry").orEmpty()
    }

    private fun extractBlocksPreview(blocks: List<dev.pik.ai.model.ContentBlock>, limit: Int): String {
        val sb = StringBuilder()
        for (block in blocks) {
            if (block is TextContent) {
                val room = limit - sb.length
                if (room <= 0) break
                sb.append(block.text, 0, minOf(block.text.length, room))
            }
        }
        return sb.toString()
    }

    private fun buildLazySlotPreview(slot: EntrySlot, limit: Int): String {
        when (slot.type) {
            "custom" -> return (slot.customType ?: "custom").take(limit)
            "usage" -> return "Usage"
            "message" -> {
                val raw = slot.rawLine ?: return (slot.messageRole ?: "message")
                val role = slot.messageRole ?: "message"
                if (role == "toolResult") {
                    val toolName = extractBoundedJsonStringField(raw, "\"toolName\":\"", 64) ?: "tool"
                    val isErr = raw.contains("\"isError\":true")
                    val txt = extractBoundedJsonStringField(raw, "\"text\":\"", limit).orEmpty()
                    return "$role $toolName(${if (isErr) "ERR" else "OK"}) $txt".take(limit)
                }
                val text = extractBoundedJsonStringField(raw, "\"text\":\"", limit)
                    ?: extractBoundedJsonStringField(raw, "\"content\":\"", limit)
                if (!text.isNullOrEmpty()) return "$role $text".take(limit)
                if (role == "assistant") {
                    val toolName = extractBoundedJsonStringField(raw, "\"name\":\"", 64)
                    if (!toolName.isNullOrEmpty()) return "$role [tools: $toolName]".take(limit)
                }
                return role
            }
            else -> {
                val decoded = decodeSlotOrNullLocked(slot)
                return if (decoded != null) buildDecodedEntryPreview(decoded, limit) else slot.type
            }
        }
    }

    private fun extractBoundedJsonStringField(raw: String, marker: String, limit: Int): String? {
        val start = raw.indexOf(marker)
        if (start < 0) return null
        var i = start + marker.length
        val len = raw.length
        val sb = StringBuilder(minOf(limit, 160))
        while (i < len && sb.length < limit) {
            val c = raw[i++]
            if (c == '"') break
            if (c == '\\' && i < len) {
                when (val esc = raw[i++]) {
                    'n' -> sb.append(' ')
                    'r' -> Unit
                    't' -> sb.append(' ')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'u' -> {
                        if (i + 4 <= len) {
                            val code = raw.substring(i, i + 4).toIntOrNull(16)
                            if (code != null) sb.append(code.toChar())
                            i += 4
                        }
                    }
                    else -> sb.append(esc)
                }
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Reconstruct model-visible [SessionContext] from root to [targetLeafId], decoding only active entries. */
    public fun buildSessionContext(targetLeafId: String? = leafId): SessionContext = lock.withLock {
        buildSessionContextFromSlotsLocked(targetLeafId)
    }

    private fun buildSessionContextFromSlotsLocked(targetLeafId: String?): SessionContext {
        if (targetLeafId == null || targetLeafId !in slotById) {
            return SessionContext(emptyList(), thinkingLevel = "off", model = null, hasThinkingLevelChange = false)
        }
        val path = ArrayDeque<EntrySlot>()
        var cur: EntrySlot? = slotById[targetLeafId]
        val seen = HashSet<String>()
        while (cur != null && seen.add(cur.id)) {
            path.addFirst(cur)
            cur = cur.parentId?.let { slotById[it] }
        }
        val branch = path.toList()

        var thinkingLevel = "off"
        var hasThinkingLevelChange = false
        var model: SessionModelRef? = null
        var lastCompactionIdx = -1
        var lastContextEditIdx = -1
        var firstAssistantSlotIdx = -1
        val contextEdits = LinkedHashMap<String, ContextEditEntry>()

        for (idx in branch.indices) {
            val slot = branch[idx]
            when (slot.type) {
                "thinking_level_change" -> {
                    val e = decodeSlotOrNullLocked(slot) as? ThinkingLevelChangeEntry ?: continue
                    thinkingLevel = e.thinkingLevel
                    hasThinkingLevelChange = true
                }
                "model_change" -> {
                    val e = decodeSlotOrNullLocked(slot) as? ModelChangeEntry ?: continue
                    model = SessionModelRef(e.provider, e.modelId)
                }
                "message" -> {
                    if (firstAssistantSlotIdx < 0 && slot.messageRole == "assistant") {
                        firstAssistantSlotIdx = idx
                    }
                }
                "compaction" -> {
                    if (decodeSlotOrNullLocked(slot) is CompactionEntry) {
                        lastCompactionIdx = idx
                    }
                }
                "context_edit" -> {
                    val e = decodeSlotOrNullLocked(slot) as? ContextEditEntry ?: continue
                    contextEdits[e.targetId] = e
                    lastContextEditIdx = idx
                }
            }
        }
        if (model == null && firstAssistantSlotIdx >= 0) {
            val e = decodeSlotOrNullLocked(branch[firstAssistantSlotIdx]) as? SessionMessageEntry
            e?.message?.asAssistantOrNull()?.let { asst ->
                model = SessionModelRef(asst.provider, asst.model)
            }
        }

        val messages = mutableListOf<AgentMessage>()
        var minValidUsageMsgIdx = 0

        fun appendSlotMessages(slot: EntrySlot) {
            if (slot.type != "message" && slot.type != "branch_summary" && slot.type != "custom_message") return
            val edit = contextEdits[slot.id]
            if (edit != null && edit.replacement == null) return
            val entry = decodeSlotOrNullLocked(slot) ?: return
            when (entry) {
                is SessionMessageEntry -> {
                    val msg = if (edit?.replacement != null) {
                        replaceMessageContent(entry.message, edit.replacement.content)
                    } else {
                        entry.message
                    }
                    messages += msg
                }
                is BranchSummaryEntry -> {
                    messages += BranchSummaryMessage(summary = entry.summary, fromId = entry.fromId).toAgentMessage()
                }
                is CustomMessageEntry -> {
                    val content = edit?.replacement?.content ?: entry.content
                    messages += CustomAppMessage(
                        customType = entry.customType,
                        content = content,
                        display = entry.display,
                        details = entry.details,
                    ).toAgentMessage()
                }
                else -> Unit
            }
        }

        if (lastCompactionIdx >= 0) {
            val compaction = decodeSlotOrNullLocked(branch[lastCompactionIdx]) as? CompactionEntry
            if (compaction != null) {
                val boundarySys = compaction.systemMessage ?: run {
                    val sysMsgs = ArrayList<dev.pik.ai.model.Message>(2)
                    for (i in 0 until lastCompactionIdx) {
                        val s = branch[i]
                        if (s.type == "message" && s.messageRole == "system") {
                            val entry = decodeSlotOrNullLocked(s) as? SessionMessageEntry
                            entry?.message?.asLlmOrNull()?.let { sysMsgs += it }
                        }
                    }
                    getCurrentSystemMessage(sysMsgs)
                }
                if (boundarySys != null) {
                    messages += boundarySys.toAgentMessage()
                }
                messages += CompactionSummaryMessage(
                    summary = compaction.summary,
                    tokensBefore = compaction.tokensBefore,
                ).toAgentMessage()

                val keptStartIdx = branch.indexOfFirst { it.id == compaction.firstKeptEntryId }
                if (keptStartIdx in 0 until lastCompactionIdx) {
                    for (i in keptStartIdx until lastCompactionIdx) {
                        val s = branch[i]
                        if (s.type == "message" && s.messageRole == "system") continue
                        appendSlotMessages(s)
                    }
                }
                // Any assistant message emitted above predates the compaction boundary.
                minValidUsageMsgIdx = messages.size
                for (i in (lastCompactionIdx + 1) until branch.size) {
                    appendSlotMessages(branch[i])
                    if (i == lastContextEditIdx) {
                        minValidUsageMsgIdx = messages.size
                    }
                }
            }
        } else {
            for (i in branch.indices) {
                appendSlotMessages(branch[i])
                if (i == lastContextEditIdx) {
                    minValidUsageMsgIdx = messages.size
                }
            }
        }

        return SessionContext(
            messages = messages,
            thinkingLevel = thinkingLevel,
            model = model,
            hasThinkingLevelChange = hasThinkingLevelChange,
            minValidUsageMessageIndex = minValidUsageMsgIdx,
        )
    }

    /**
     * Result of [buildRecentHandoffSlice]: chronological tail messages, exact omitted prior
     * non-system count, and single-pass preformatted `<pik_session_handoff>` string.
     */
    public data class RecentHandoffSlice(
        val messages: List<AgentMessage>,
        val omittedPriorMessages: Int,
        val preformattedPrefix: String?,
        val maxChars: Int,
    )

    public fun buildRecentHandoffMessages(
        maxChars: Int = 24_000,
        targetLeafId: String? = leafId,
    ): Pair<List<AgentMessage>, Int> {
        val slice = buildRecentHandoffSlice(maxChars, targetLeafId)
        return slice.messages to slice.omittedPriorMessages
    }

    /**
     * Axis 3: Backward bounded lazy handoff message loader for CLI Path C (`ColdStart`).
     *
     * Walks parent pointers backward from [targetLeafId] without decoding historical JSONL entries,
     * decodes and formats ONLY the newest tail entries needed to fill [maxChars] in a single pass,
     * and counts all remaining omitted non-system entries purely from `EntrySlot` metadata.
     */
    public fun buildRecentHandoffSlice(
        maxChars: Int = 24_000,
        targetLeafId: String? = leafId,
    ): RecentHandoffSlice = lock.withLock {
        val clampedMax = maxChars.coerceAtLeast(1_024)
        if (targetLeafId == null || targetLeafId !in slotById) {
            return@withLock RecentHandoffSlice(emptyList(), 0, null, clampedMax)
        }

        // Fast path for linear sessions without compaction or context_edit (the 99% common case):
        // zero HashSet, zero ArrayList copy, zero HashMap lookups — walks contiguous `slots` backward.
        val isLinearTip = isLinearSlots &&
            !hasCompactionSlot &&
            !hasContextEditSlot &&
            slots.isNotEmpty() &&
            slots[slots.size - 1].id == targetLeafId
        if (isLinearTip) {
            val budget = CliHandoffBuilder.handoffBodyBudget(clampedMax)
            val halfBudget = budget / 2
            val collectedRev = ArrayList<AgentMessage>(32)
            val formattedRev = ArrayList<String>(32)
            var used = 0
            var budgetExceeded = false
            var omitted = 0

            var i = slots.size - 1
            while (i >= 0) {
                val slot = slots[i]
                if (!slot.invalid) {
                    val t = slot.type
                    if (t == "message" || t == "branch_summary" || t == "custom_message") {
                        if (!budgetExceeded) {
                            if (!(t == "message" && slot.messageRole == "system")) {
                                val entry = decodeSlotOrNullLocked(slot)
                                val msg = when (entry) {
                                    is SessionMessageEntry -> entry.message.takeUnless { it.role == "system" }
                                    is BranchSummaryEntry -> BranchSummaryMessage(summary = entry.summary, fromId = entry.fromId).toAgentMessage()
                                    is CustomMessageEntry -> CustomAppMessage(
                                        customType = entry.customType,
                                        content = entry.content,
                                        display = entry.display,
                                        details = entry.details,
                                    ).toAgentMessage()
                                    else -> null
                                }
                                if (msg != null) {
                                    val formatted = CliHandoffBuilder.formatHandoffEntry(msg, halfBudget)
                                    if (formatted != null) {
                                        val addLen = formatted.length + if (formattedRev.isEmpty()) 0 else 2
                                        if (used + addLen <= budget) {
                                            collectedRev.add(msg)
                                            formattedRev.add(formatted)
                                            used += addLen
                                        } else {
                                            budgetExceeded = true
                                            omitted += 1
                                        }
                                    }
                                }
                            }
                        } else {
                            if (t == "message") {
                                val role = slot.messageRole
                                if (role != "system") {
                                    if (role != null) {
                                        omitted++
                                    } else {
                                        val decoded = decodeSlotOrNullLocked(slot) as? SessionMessageEntry
                                        if (decoded != null && decoded.message.role != "system") omitted++
                                    }
                                }
                            } else {
                                omitted++
                            }
                        }
                    }
                }
                i--
            }
            collectedRev.reverse()
            formattedRev.reverse()
            val prefix = CliHandoffBuilder.assembleHandoffPrefix(formattedRev, omitted)
            return@withLock RecentHandoffSlice(collectedRev, omitted, prefix, clampedMax)
        }

        // 1. General branched/compacted/edited backward pointer walk via direct parentSlot pointers.
        val branchRev = ArrayList<EntrySlot>()
        var cur: EntrySlot? = slotById[targetLeafId]
        val maxSteps = slots.size + 1
        var walkSteps = 0
        var lastCompactionRevIdx = -1
        var lastCompaction: CompactionEntry? = null
        var contextEdits: HashMap<String, ContextEditEntry>? = null

        while (cur != null && walkSteps <= maxSteps) {
            val revIdx = branchRev.size
            branchRev.add(cur)
            when (cur.type) {
                "compaction" -> if (lastCompactionRevIdx < 0) {
                    val decoded = decodeSlotOrNullLocked(cur) as? CompactionEntry
                    if (decoded != null) {
                        lastCompactionRevIdx = revIdx
                        lastCompaction = decoded
                    }
                }
                "context_edit" -> {
                    val decoded = decodeSlotOrNullLocked(cur) as? ContextEditEntry
                    if (decoded != null) {
                        val map = contextEdits ?: HashMap<String, ContextEditEntry>().also { contextEdits = it }
                        // Walking newest -> oldest: first edit seen for targetId wins.
                        if (decoded.targetId !in map) {
                            map[decoded.targetId] = decoded
                        }
                    }
                }
            }
            cur = cur.parentSlot ?: cur.parentId?.let { slotById[it] }
            walkSteps++
        }

        // 2. Determine the exact reverse active slot ranges matching `buildSessionContextFromSlotsLocked`:
        //    - Range A (post-compaction or full branch): 0 .. rangeAEnd (inclusive)
        //    - Range B (kept pre-compaction, if compaction exists & firstKeptEntryId precedes it): rangeBStart .. rangeBEnd
        //    - Synthetic CompactionSummaryMessage after Range B (if compaction exists)
        val rangeAEnd: Int
        val rangeBStart: Int
        val rangeBEnd: Int
        if (lastCompactionRevIdx >= 0 && lastCompaction != null) {
            rangeAEnd = lastCompactionRevIdx - 1
            var keptRevIdx = -1
            val firstKeptId = lastCompaction.firstKeptEntryId
            for (i in (lastCompactionRevIdx + 1) until branchRev.size) {
                if (branchRev[i].id == firstKeptId) {
                    keptRevIdx = i
                    break
                }
            }
            if (keptRevIdx > lastCompactionRevIdx) {
                rangeBStart = lastCompactionRevIdx + 1
                rangeBEnd = keptRevIdx
            } else {
                rangeBStart = 0
                rangeBEnd = -1
            }
        } else {
            rangeAEnd = branchRev.lastIndex
            rangeBStart = 0
            rangeBEnd = -1
        }

        val budget = CliHandoffBuilder.handoffBodyBudget(clampedMax)
        val halfBudget = budget / 2
        val collectedRev = ArrayList<AgentMessage>(32)
        val formattedRev = ArrayList<String>(32)
        var used = 0
        var budgetExceeded = false
        var omitted = 0

        fun isNonSystemMessageSlot(slot: EntrySlot): Boolean {
            if (slot.invalid) return false
            val t = slot.type
            if (t != "message" && t != "branch_summary" && t != "custom_message") return false
            val edit = contextEdits?.get(slot.id)
            if (edit != null && edit.replacement == null) return false
            if (t == "message") {
                val role = slot.messageRole
                if (role == "system") return false
                if (role == null) {
                    // Legacy non-indexed line: decode to verify validity & role.
                    val decoded = decodeSlotOrNullLocked(slot) as? SessionMessageEntry ?: return false
                    if (decoded.message.role == "system") return false
                }
            }
            return true
        }

        fun decodeActiveSlotMessage(slot: EntrySlot): AgentMessage? {
            if (slot.invalid) return null
            val t = slot.type
            if (t != "message" && t != "branch_summary" && t != "custom_message") return null
            val edit = contextEdits?.get(slot.id)
            if (edit != null && edit.replacement == null) return null
            if (t == "message" && slot.messageRole == "system") return null
            val entry = decodeSlotOrNullLocked(slot) ?: return null
            return when (entry) {
                is SessionMessageEntry -> {
                    val baseMsg = entry.message
                    if (baseMsg.role == "system") return null
                    if (edit?.replacement != null) replaceMessageContent(baseMsg, edit.replacement.content) else baseMsg
                }
                is BranchSummaryEntry -> BranchSummaryMessage(summary = entry.summary, fromId = entry.fromId).toAgentMessage()
                is CustomMessageEntry -> CustomAppMessage(
                    customType = entry.customType,
                    content = edit?.replacement?.content ?: entry.content,
                    display = entry.display,
                    details = entry.details,
                ).toAgentMessage()
                else -> null
            }
        }

        fun offerMessage(msg: AgentMessage): Boolean {
            val formatted = CliHandoffBuilder.formatHandoffEntry(msg, halfBudget) ?: return true
            val addLen = formatted.length + if (formattedRev.isEmpty()) 0 else 2
            if (used + addLen <= budget) {
                collectedRev.add(msg)
                formattedRev.add(formatted)
                used += addLen
                return true
            }
            budgetExceeded = true
            omitted += 1
            return false
        }

        fun processRange(startRev: Int, endRev: Int) {
            var i = startRev
            while (i <= endRev) {
                val slot = branchRev[i]
                if (!budgetExceeded) {
                    val msg = decodeActiveSlotMessage(slot)
                    if (msg != null) {
                        offerMessage(msg)
                    }
                } else {
                    if (isNonSystemMessageSlot(slot)) {
                        omitted++
                    }
                }
                i++
            }
        }

        if (rangeAEnd >= 0) {
            processRange(0, rangeAEnd)
        }
        if (rangeBEnd >= rangeBStart) {
            processRange(rangeBStart, rangeBEnd)
        }
        if (lastCompaction != null) {
            if (!budgetExceeded) {
                val summaryMsg = CompactionSummaryMessage(
                    summary = lastCompaction.summary,
                    tokensBefore = lastCompaction.tokensBefore,
                ).toAgentMessage()
                offerMessage(summaryMsg)
            } else {
                omitted++
            }
        }

        collectedRev.reverse()
        formattedRev.reverse()
        val prefix = CliHandoffBuilder.assembleHandoffPrefix(formattedRev, omitted)
        RecentHandoffSlice(collectedRev, omitted, prefix, clampedMax)
    }

    private fun appendEntry(entry: SessionEntry) {
        val slot = slotForDecoded(entry)
        registerSlotLocked(slot)
        if (entry is SessionMessageEntry && entry.message.role == "assistant") {
            hasAssistantEntry = true
        } else if (entry is SessionInfoEntry) {
            cachedSessionName = entry.name
        }
        leafId = entry.id
        // Intentionally retain in-memory state with dirtyOnDisk = true on transient append failure
        // so a subsequent flush() or append recovers the complete log atomically without losing entries.
        persistEntry(entry)
    }

    private fun persistEntry(entry: SessionEntry) {
        if (!persist) return
        val file = sessionFile ?: return
        if (!flushedToDisk) {
            // Defer creating file on disk until at least one assistant response or 2+ entries exist
            if (!hasAssistantEntry && slots.size < 2) {
                dirtyOnDisk = true
                return
            }
            rewriteFile()
        } else if (dirtyOnDisk) {
            // Full rewrite required (e.g. after v1/v2 legacy migration allocated v3 entry IDs)
            rewriteFile()
        } else {
            // An append can fail after writing a prefix. Retry by replacing the complete log.
            dirtyOnDisk = true
            val separator = if (separateFirstAppend) "\n" else ""
            val payload = separator + PikAiJson.encodeToString<FileEntry>(entry) + "\n"
            val persistent = fs.persistentAppendFiles()
            if (persistent != null) {
                try {
                    val writer = if (appendWriter != null && appendWriterPath == file) {
                        appendWriter!!
                    } else {
                        closeAppendWriterLocked()
                        persistent.openAppendWriter(file).also {
                            appendWriter = it
                            appendWriterPath = file
                        }
                    }
                    writer.append(payload)
                } catch (t: Throwable) {
                    closeAppendWriterLocked()
                    throw t
                }
            } else {
                fs.appendText(file, payload)
            }
            separateFirstAppend = false
            dirtyOnDisk = false
        }
    }

    /** Force-flush header and all entries to disk immediately when persistence is enabled and unflushed changes exist. */
    public fun flush() = lock.withLock {
        if (!persist) return@withLock
        if (flushedToDisk && !dirtyOnDisk) {
            closeAppendWriterLocked()
            return@withLock
        }
        rewriteFile()
    }

    internal fun flushPending() = lock.withLock {
        if (persist && (dirtyOnDisk || !flushedToDisk && slots.isNotEmpty())) {
            rewriteFile()
        } else {
            closeAppendWriterLocked()
        }
    }

    private fun rewriteFile() {
        closeAppendWriterLocked()
        val file = sessionFile ?: return
        val hdr = header ?: return
        val streaming = fs.streamingPrivateFiles()
        if (streaming != null) {
            streaming.writePrivateStreaming(file) { emitLine ->
                emitLine(PikAiJson.encodeToString<FileEntry>(hdr))
                for (index in 0..slots.size) {
                    opaqueLines[index]?.forEach(emitLine)
                    if (index < slots.size) {
                        val slot = slots[index]
                        val raw = slot.rawLine
                        if (raw != null && slot.decoded == null) {
                            emitLine(raw)
                        } else {
                            decodeSlotOrNullLocked(slot)?.let { decodedEntry ->
                                emitLine(PikAiJson.encodeToString<FileEntry>(decodedEntry))
                            }
                        }
                    }
                }
            }
        } else {
            val sb = StringBuilder(slots.size * 256 + 256)
            sb.appendLine(PikAiJson.encodeToString<FileEntry>(hdr))
            for (index in 0..slots.size) {
                opaqueLines[index]?.forEach { sb.appendLine(it) }
                if (index < slots.size) {
                    val slot = slots[index]
                    val raw = slot.rawLine
                    if (raw != null && slot.decoded == null) {
                        sb.appendLine(raw)
                    } else {
                        decodeSlotOrNullLocked(slot)?.let { decodedEntry ->
                            sb.appendLine(PikAiJson.encodeToString<FileEntry>(decodedEntry))
                        }
                    }
                }
            }
            fs.writePrivateText(file, sb.toString())
        }
        separateFirstAppend = false
        flushedToDisk = true
        dirtyOnDisk = false
    }

    private fun loadFromFile(path: String) {
        closeAppendWriterLocked()
        slots.clear()
        slotById.clear()
        labelsById.clear()
        leafId = null
        header = null
        hasAssistantEntry = false
        hasCompactionSlot = false
        hasContextEditSlot = false
        isLinearSlots = true
        cachedSessionName = null

        var needsVersionUpgrade = false
        val lazyScanner = LazyV3LineScanner()
        fs.forEachLine(path) { raw ->
            val line = if (header == null) raw.removePrefix("\uFEFF") else raw
            if (line.isBlank()) return@forEachLine true
            if (header == null) {
                val first = requireNotNull(decodeHeader(line)) { "Invalid or unsupported session header: $path" }
                needsVersionUpgrade = first.version < CURRENT_SESSION_VERSION
                header = first.copy(version = CURRENT_SESSION_VERSION)
                return@forEachLine true
            }
            val lazySlot = lazyScanner.scan(line)
            if (lazySlot != null) {
                registerSlotLocked(lazySlot)
                if (lazySlot.type == "message" && lazySlot.messageRole == "assistant") {
                    hasAssistantEntry = true
                }
                leafId = lazySlot.id
                return@forEachLine true
            }
            val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                ?: migrateLegacyEntryLine(line, defaultParentId = leafId) { nextId() }
                    ?.also { needsVersionUpgrade = true }
            when (parsed) {
                null -> {
                    // Keep unknown JSON verbatim. A torn write is isolated as a valid JSON
                    // record so independent JSONL readers can still read subsequent entries.
                    val preserved = if (runCatching { PikAiJson.parseToJsonElement(line) }.isSuccess) {
                        line
                    } else {
                        needsVersionUpgrade = true
                        JsonObject(mapOf("type" to JsonPrimitive("unparsed"), "raw" to JsonPrimitive(line))).toString()
                    }
                    opaqueLines.getOrPut(slots.size) { mutableListOf() }.add(preserved)
                }
                is SessionHeader -> throw IllegalArgumentException("Duplicate session header: $path")
                is SessionEntry -> {
                    val slot = slotForDecoded(parsed)
                    registerSlotLocked(slot)
                    if (parsed is LabelEntry) {
                        if (parsed.label != null) labelsById[parsed.targetId] = parsed.label to parsed.timestamp
                        else labelsById.remove(parsed.targetId)
                    } else if (parsed is SessionInfoEntry) {
                        cachedSessionName = parsed.name
                    } else if (parsed is SessionMessageEntry && parsed.message.role == "assistant") {
                        hasAssistantEntry = true
                    }
                    leafId = parsed.id
                }
            }
            true
        }
        requireNotNull(header) { "Missing session header: $path" }
        separateFirstAppend = fs.needsLineSeparator(path)
        flushedToDisk = true
        dirtyOnDisk = needsVersionUpgrade
    }

    /**
     * Reusable zero-closure RFC 8259 scanner that indexes bulky v3 `message`, `custom`, and `usage`
     * entries without eagerly allocating decoded Kotlin/JSON object graphs or `Ref.IntRef` closures.
     * Returns `null` on any non-lazy entry type, legacy v1/v2 line missing `id`/`parentId`/`timestamp`,
     * malformed JSON, or escaped keys so [loadFromFile] falls back to full deserialization / migration / torn-line isolation.
     */
    private class LazyV3LineScanner {
        private var line: String = ""
        private var len: Int = 0
        private var pos: Int = 0
        private var strStart: Int = 0
        private var strEnd: Int = 0
        private var strEscaped: Boolean = false

        private fun skipWs() {
            val s = line
            val l = len
            var p = pos
            while (p < l) {
                val c = s[p]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') p++ else break
            }
            pos = p
        }

        private fun readStringSpan(): Boolean {
            val s = line
            val l = len
            var p = pos
            while (p < l) {
                val c = s[p]
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') p++ else break
            }
            if (p >= l || s[p] != '"') {
                pos = p
                return false
            }
            p++
            strStart = p
            var esc = false
            while (p < l) {
                val c = s[p]
                if (c == '"') {
                    strEnd = p
                    strEscaped = esc
                    pos = p + 1
                    return true
                }
                if (c == '\\') {
                    esc = true
                    p += 2
                    if (p > l) {
                        pos = p
                        return false
                    }
                } else if (c.code < 0x20) {
                    pos = p
                    return false
                } else {
                    p++
                }
            }
            pos = p
            return false
        }

        private fun spanEq(s: Int, e: Int, expected: String): Boolean =
            (e - s) == expected.length && line.regionMatches(s, expected, 0, expected.length)

        private fun spanEqExact(s: Int, expected: String): Boolean =
            line.regionMatches(s, expected, 0, expected.length)

        private fun skipNumber(): Boolean {
            val s = line
            val l = len
            var p = pos
            val start = p
            if (p < l && s[p] == '-') p++
            if (p >= l || s[p] !in '0'..'9') { pos = p; return false }
            if (s[p] == '0') p++ else while (p < l && s[p] in '0'..'9') p++
            if (p < l && s[p] == '.') {
                p++
                if (p >= l || s[p] !in '0'..'9') { pos = p; return false }
                while (p < l && s[p] in '0'..'9') p++
            }
            if (p < l && (s[p] == 'e' || s[p] == 'E')) {
                p++
                if (p < l && (s[p] == '+' || s[p] == '-')) p++
                if (p >= l || s[p] !in '0'..'9') { pos = p; return false }
                while (p < l && s[p] in '0'..'9') p++
            }
            pos = p
            return p > start
        }

        private fun skipValue(depth: Int): Boolean {
            if (depth > 48) return false
            skipWs()
            if (pos >= len) return false
            when (line[pos]) {
                '"' -> return readStringSpan()
                '{' -> {
                    pos++
                    var first = true
                    while (true) {
                        skipWs()
                        if (pos < len && line[pos] == '}') { pos++; return true }
                        if (!first) {
                            if (pos >= len || line[pos] != ',') return false
                            pos++
                        }
                        first = false
                        if (!readStringSpan()) return false
                        skipWs()
                        if (pos >= len || line[pos] != ':') return false
                        pos++
                        if (!skipValue(depth + 1)) return false
                    }
                }
                '[' -> {
                    pos++
                    var first = true
                    while (true) {
                        skipWs()
                        if (pos < len && line[pos] == ']') { pos++; return true }
                        if (!first) {
                            if (pos >= len || line[pos] != ',') return false
                            pos++
                        }
                        first = false
                        if (!skipValue(depth + 1)) return false
                    }
                }
                't' -> return if (pos + 4 <= len && line.regionMatches(pos, "true", 0, 4)) { pos += 4; true } else false
                'f' -> return if (pos + 5 <= len && line.regionMatches(pos, "false", 0, 5)) { pos += 5; true } else false
                'n' -> return if (pos + 4 <= len && line.regionMatches(pos, "null", 0, 4)) { pos += 4; true } else false
                '-', in '0'..'9' -> return skipNumber()
                else -> return false
            }
        }

        private fun scanSimpleContentArrayValid(): Boolean {
            if (pos >= len || line[pos] != '[') return false
            pos++
            var first = true
            while (true) {
                skipWs()
                if (pos < len && line[pos] == ']') { pos++; return true }
                if (!first) {
                    if (pos >= len || line[pos] != ',') return false
                    pos++
                }
                first = false
                skipWs()
                if (pos >= len || line[pos] != '{') return false
                pos++
                var blockType: String? = null
                var hasText = false
                var hasImageData = false
                var hasImageMime = false
                var bFirst = true
                while (true) {
                    skipWs()
                    if (pos < len && line[pos] == '}') { pos++; break }
                    if (!bFirst) {
                        if (pos >= len || line[pos] != ',') return false
                        pos++
                    }
                    bFirst = false
                    if (!readStringSpan() || strEscaped) return false
                    val bkStart = strStart
                    val bkEnd = strEnd
                    skipWs()
                    if (pos >= len || line[pos] != ':') return false
                    pos++
                    when (bkEnd - bkStart) {
                        4 -> when {
                            spanEqExact(bkStart, "type") -> {
                                if (!readStringSpan() || strEscaped) return false
                                blockType = when {
                                    spanEq(strStart, strEnd, "text") -> "text"
                                    spanEq(strStart, strEnd, "image") -> "image"
                                    else -> return false
                                }
                            }
                            spanEqExact(bkStart, "text") -> {
                                if (!readStringSpan()) return false
                                hasText = true
                            }
                            spanEqExact(bkStart, "data") -> {
                                if (!readStringSpan()) return false
                                hasImageData = true
                            }
                            else -> if (!skipValue(2)) return false
                        }
                        8 -> if (spanEqExact(bkStart, "mimeType")) {
                            if (!readStringSpan()) return false
                            hasImageMime = true
                        } else if (!skipValue(2)) return false
                        else -> if (!skipValue(2)) return false
                    }
                }
                val okBlock = when (blockType) {
                    "text" -> hasText
                    "image" -> hasImageData && hasImageMime
                    else -> false
                }
                if (!okBlock) return false
            }
        }

        fun scan(rawLine: String): EntrySlot? {
            line = rawLine
            len = rawLine.length
            pos = 0
            skipWs()
            if (pos >= len || rawLine[pos] != '{') return null
            pos++

            var entryType: String? = null
            var id: String? = null
            var parentId: String? = null
            var hasParentId = false
            var timestampStr: String? = null
            var customType: String? = null
            var messageRole: String? = null
            var hasValidContent = false
            var contentIsString = false
            var contentBlocksStrictlyValid = false
            var msgTimestampValid = true
            var msgIsErrorValid = true
            var msgHasUsage = false
            var hasPayload = false
            var hasMsgApi = false
            var hasMsgProvider = false
            var hasMsgModel = false
            var hasMsgStopReason = false
            var hasMsgToolCallId = false
            var hasMsgToolName = false
            var hasUsageObj = false
            var hasUsageKind = false
            var hasUsageProvider = false
            var hasUsageModel = false

            var first = true
            while (true) {
                skipWs()
                if (pos < len && rawLine[pos] == '}') { pos++; break }
                if (!first) {
                    if (pos >= len || rawLine[pos] != ',') return null
                    pos++
                }
                first = false
                if (!readStringSpan() || strEscaped) return null
                val kStart = strStart
                val kEnd = strEnd
                skipWs()
                if (pos >= len || rawLine[pos] != ':') return null
                pos++

                when (kEnd - kStart) {
                    2 -> if (spanEqExact(kStart, "id")) {
                        if (!readStringSpan() || strEscaped || strEnd == strStart) return null
                        id = rawLine.substring(strStart, strEnd)
                    } else if (!skipValue(0)) return null
                    4 -> when {
                        spanEqExact(kStart, "type") -> {
                            if (!readStringSpan() || strEscaped) return null
                            entryType = when (strEnd - strStart) {
                                7 -> if (spanEqExact(strStart, "message")) "message" else return null
                                6 -> if (spanEqExact(strStart, "custom")) "custom" else return null
                                5 -> if (spanEqExact(strStart, "usage")) "usage" else return null
                                else -> return null
                            }
                        }
                        spanEqExact(kStart, "kind") -> {
                            if (!readStringSpan() || strEnd == strStart) return null
                            hasUsageKind = true
                        }
                        else -> if (!skipValue(0)) return null
                    }
                    5 -> when {
                        spanEqExact(kStart, "usage") -> {
                            skipWs()
                            if (pos >= len || rawLine[pos] != '{') return null
                            if (!skipValue(0)) return null
                            hasUsageObj = true
                        }
                        spanEqExact(kStart, "model") -> {
                            if (!readStringSpan() || strEnd == strStart) return null
                            hasUsageModel = true
                        }
                        else -> if (!skipValue(0)) return null
                    }
                    7 -> if (spanEqExact(kStart, "message")) {
                        skipWs()
                        if (pos >= len || rawLine[pos] != '{') return null
                        pos++
                        var mFirst = true
                        while (true) {
                            skipWs()
                            if (pos < len && rawLine[pos] == '}') { pos++; break }
                            if (!mFirst) {
                                if (pos >= len || rawLine[pos] != ',') return null
                                pos++
                            }
                            mFirst = false
                            if (!readStringSpan()) return null
                            val mkStart = strStart
                            val mkEnd = strEnd
                            val mkEsc = strEscaped
                            skipWs()
                            if (pos >= len || rawLine[pos] != ':') return null
                            pos++
                            val mkLen = mkEnd - mkStart
                            if (!mkEsc && mkLen == 4 && spanEqExact(mkStart, "role")) {
                                if (!readStringSpan() || strEscaped) return null
                                messageRole = when {
                                    spanEq(strStart, strEnd, "user") -> "user"
                                    spanEq(strStart, strEnd, "assistant") -> "assistant"
                                    spanEq(strStart, strEnd, "toolResult") -> "toolResult"
                                    spanEq(strStart, strEnd, "system") -> "system"
                                    else -> rawLine.substring(strStart, strEnd)
                                }
                            } else if (!mkEsc && mkLen == 7 && spanEqExact(mkStart, "content")) {
                                skipWs()
                                if (pos >= len) return null
                                val c = rawLine[pos]
                                if (c == '"') {
                                    hasValidContent = true
                                    contentIsString = true
                                    if (!readStringSpan()) return null
                                } else if (c == '[') {
                                    hasValidContent = true
                                    val savedPos = pos
                                    if (scanSimpleContentArrayValid()) {
                                        contentBlocksStrictlyValid = true
                                    } else {
                                        pos = savedPos
                                        if (!skipValue(1)) return null
                                    }
                                } else {
                                    return null
                                }
                            } else if (!mkEsc && mkLen == 9 && spanEqExact(mkStart, "timestamp")) {
                                skipWs()
                                val tsStart = pos
                                if (!skipValue(1)) return null
                                if (tsStart >= pos || (rawLine[tsStart] != '-' && rawLine[tsStart] !in '0'..'9')) {
                                    msgTimestampValid = false
                                }
                            } else if (!mkEsc && mkLen == 7 && spanEqExact(mkStart, "isError")) {
                                skipWs()
                                val errStart = pos
                                if (!skipValue(1)) return null
                                val bLen = pos - errStart
                                if (!((bLen == 4 && rawLine.regionMatches(errStart, "true", 0, 4)) ||
                                        (bLen == 5 && rawLine.regionMatches(errStart, "false", 0, 5)))
                                ) {
                                    msgIsErrorValid = false
                                }
                            } else if (!mkEsc && mkLen == 7 && spanEqExact(mkStart, "payload")) {
                                hasPayload = true
                                if (!skipValue(1)) return null
                            } else if (!mkEsc && mkLen == 3 && spanEqExact(mkStart, "api")) {
                                if (!readStringSpan()) return null
                                hasMsgApi = true
                            } else if (!mkEsc && mkLen == 8 && spanEqExact(mkStart, "provider")) {
                                if (!readStringSpan()) return null
                                hasMsgProvider = true
                            } else if (!mkEsc && mkLen == 5 && spanEqExact(mkStart, "usage")) {
                                msgHasUsage = true
                                if (!skipValue(1)) return null
                            } else if (!mkEsc && mkLen == 5 && spanEqExact(mkStart, "model")) {
                                if (!readStringSpan()) return null
                                hasMsgModel = true
                            } else if (!mkEsc && mkLen == 10 && spanEqExact(mkStart, "stopReason")) {
                                if (!readStringSpan()) return null
                                hasMsgStopReason = true
                            } else if (!mkEsc && mkLen == 10 && spanEqExact(mkStart, "toolCallId")) {
                                if (!readStringSpan()) return null
                                hasMsgToolCallId = true
                            } else if (!mkEsc && mkLen == 8 && spanEqExact(mkStart, "toolName")) {
                                if (!readStringSpan()) return null
                                hasMsgToolName = true
                            } else {
                                if (!skipValue(1)) return null
                            }
                        }
                    } else if (!skipValue(0)) return null
                    8 -> when {
                        spanEqExact(kStart, "parentId") -> {
                            skipWs()
                            if (pos + 4 <= len && rawLine.regionMatches(pos, "null", 0, 4)) {
                                pos += 4
                                parentId = null
                                hasParentId = true
                            } else if (readStringSpan() && !strEscaped) {
                                parentId = rawLine.substring(strStart, strEnd)
                                hasParentId = true
                            } else {
                                return null
                            }
                        }
                        spanEqExact(kStart, "provider") -> {
                            if (!readStringSpan() || strEnd == strStart) return null
                            hasUsageProvider = true
                        }
                        else -> if (!skipValue(0)) return null
                    }
                    9 -> if (spanEqExact(kStart, "timestamp")) {
                        if (!readStringSpan() || strEnd == strStart) return null
                        timestampStr = if (!strEscaped) rawLine.substring(strStart, strEnd) else ""
                    } else if (!skipValue(0)) return null
                    10 -> if (spanEqExact(kStart, "customType")) {
                        if (!readStringSpan() || strEscaped || strEnd == strStart) return null
                        customType = rawLine.substring(strStart, strEnd)
                    } else if (!skipValue(0)) return null
                    else -> if (!skipValue(0)) return null
                }
            }
            skipWs()
            if (pos != len) return null
            val type = entryType ?: return null
            val entryId = id ?: return null
            val ts = timestampStr ?: return null
            if (!hasParentId) return null
            return when (type) {
                "message" -> {
                    val role = messageRole ?: return null
                    val schemaOk = when (role) {
                        "user", "system" -> hasValidContent
                        "assistant" -> hasValidContent && hasMsgApi && hasMsgProvider && hasMsgModel && hasMsgStopReason
                        "toolResult" -> hasValidContent && hasMsgToolCallId && hasMsgToolName
                        else -> hasPayload || hasValidContent
                    }
                    if (!schemaOk) return null
                    val statsSafe = msgTimestampValid && msgIsErrorValid && when (role) {
                        "user" -> contentIsString || contentBlocksStrictlyValid
                        "toolResult" -> !contentIsString && contentBlocksStrictlyValid
                        else -> false
                    }
                    EntrySlot(
                        id = entryId,
                        parentId = parentId,
                        type = type,
                        timestamp = ts,
                        messageRole = role,
                        rawLine = rawLine,
                        statsFastPathSafe = statsSafe,
                        hasUsageField = msgHasUsage,
                    )
                }
                "custom" -> {
                    if (customType == null) return null
                    EntrySlot(id = entryId, parentId = parentId, type = type, timestamp = ts, customType = customType, rawLine = rawLine)
                }
                "usage" -> {
                    if (!hasUsageObj || !hasUsageKind || !hasUsageProvider || !hasUsageModel) return null
                    EntrySlot(id = entryId, parentId = parentId, type = type, timestamp = ts, rawLine = rawLine)
                }
                else -> null
            }
        }
    }

    /**
     * Transparently upgrades v1/v2 session JSONL lines (missing `id`/`parentId`, legacy `hookMessage`
     * entries) into v3 [FileEntry] records.
     */
    private fun migrateLegacyEntryLine(
        line: String,
        defaultParentId: String?,
        allocateId: () -> String,
    ): FileEntry? {
        val obj = runCatching { PikAiJson.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull ?: return null
        val migratedMap = LinkedHashMap<String, JsonElement>(obj.size + 3)
        for ((k, v) in obj) migratedMap[k] = v

        if (type == "session") return null

        // Legacy v1/v2 renames
        if (type == "hookMessage" || type == "hook_message") {
            migratedMap["type"] = JsonPrimitive("custom_message")
            if ("customType" !in migratedMap) {
                migratedMap["customType"] = migratedMap["hookType"] ?: JsonPrimitive("hook")
            }
        }
        if ("id" !in migratedMap) {
            migratedMap["id"] = JsonPrimitive(allocateId())
        }
        if ("parentId" !in migratedMap) {
            migratedMap["parentId"] = if (defaultParentId != null) JsonPrimitive(defaultParentId) else kotlinx.serialization.json.JsonNull
        }
        if ("timestamp" !in migratedMap) {
            migratedMap["timestamp"] = JsonPrimitive(formatIsoUtc(currentTimeMillis()))
        }
        return runCatching {
            PikAiJson.decodeFromJsonElement(FileEntry.serializer(), JsonObject(migratedMap))
        }.getOrNull()
    }

    private fun nextId(): String {
        var id = shortHexId(4)
        while (id in slotById) {
            id = shortHexId(4)
        }
        return id
    }

    public companion object {
        public fun defaultSessionDir(
            cwd: String,
            fs: FileSystem = defaultFileSystem(),
            agentDir: String? = null,
            envLookup: (String) -> String? = ::getEnv,
        ): String {
            val envSessionDir = envLookup(PIK_CODING_AGENT_SESSION_DIR_ENV)?.trim()?.takeIf { it.isNotEmpty() }
            if (envSessionDir != null) {
                return expandHomePath(envSessionDir, fs)
            }
            val safeCwd = "--" + cwd.replace('\\', '-').replace('/', '-').replace(':', '-').trim('-') + "--"
            return fs.resolve(resolveAgentDir(agentDir, fs, envLookup), "sessions/$safeCwd")
        }

        public fun inMemory(cwd: String, fs: FileSystem = defaultFileSystem()): SessionManager =
            SessionManager(cwd, "", null, persist = false, fs = fs).apply { newSession() }

        public fun create(
            cwd: String,
            sessionDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
            agentDir: String? = null,
        ): SessionManager {
            val dir = sessionDir ?: defaultSessionDir(cwd, fs, agentDir = agentDir)
            return SessionManager(cwd, dir, null, persist = true, fs = fs).apply { newSession() }
        }

        public fun open(
            path: String,
            cwd: String = "",
            sessionDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
        ): SessionManager {
            val resolvedPath = if (cwd.isNotEmpty()) fs.resolve(cwd, path) else fs.normalize(path)
            val resolvedDir = sessionDir ?: fs.parent(resolvedPath) ?: ""
            val mgr = SessionManager(cwd, resolvedDir, resolvedPath, persist = true, fs = fs)
            if (fs.exists(resolvedPath)) {
                mgr.loadFromFile(resolvedPath)
            } else {
                mgr.newSession()
                mgr.sessionFile = resolvedPath
            }
            return mgr
        }

        private fun decodeHeader(line: String): SessionHeader? = runCatching {
            PikAiJson.decodeFromString(FileEntry.serializer(), line.removePrefix("\uFEFF")) as? SessionHeader
        }.getOrNull()?.takeIf {
            it.id.isNotBlank() && it.timestamp.isNotBlank() && it.version in 1..CURRENT_SESSION_VERSION
        }

        public fun continueRecent(
            cwd: String,
            sessionDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
            agentDir: String? = null,
        ): SessionManager {
            val dir = sessionDir ?: defaultSessionDir(cwd, fs, agentDir = agentDir)
            if (fs.exists(dir) && fs.isDirectory(dir)) {
                val scanner = fs.directoryScanner()
                val candidates: List<Pair<String, Long>> = if (scanner != null) {
                    scanner.listDirWithMetadata(dir)
                        .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
                        .map { entry ->
                            val mod = if (entry.modifiedMs >= 0L) {
                                entry.modifiedMs
                            } else {
                                runCatching { fs.lastModifiedMs(entry.path) }.getOrDefault(0L)
                            }
                            entry.path to mod
                        }
                        .sortedByDescending { it.second }
                } else {
                    fs.listDir(dir)
                        .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
                        .map { it.path to runCatching { fs.lastModifiedMs(it.path) }.getOrDefault(0L) }
                        .sortedByDescending { it.second }
                }
                for ((candPath, _) in candidates) {
                    val firstLine = runCatching {
                        fs.readFirstLine(candPath, skipBlank = true)
                    }.getOrNull() ?: continue
                    if (decodeHeader(firstLine) == null) continue
                    try {
                        return open(candPath, cwd, dir, fs)
                    } catch (_: IllegalArgumentException) {
                        // A malformed log must not prevent resuming the next valid candidate.
                    }
                }
            }
            return create(cwd, dir, fs)
        }

        private class CachedSessionInfo(
            val stamp: FileStamp,
            val info: SessionInfo,
            val tailFingerprint: Long = 0L,
            val tailVerifyLen: Int = 0,
            val endsWithNewline: Boolean = false,
        ) {
            val characters: Int get() = info.path.length + info.id.length + info.cwd.length +
                info.firstMessage.length + (info.name?.length ?: 0) + (info.parentSessionPath?.length ?: 0)
        }

        private class ScannedSessionInfoResult(
            val info: SessionInfo,
            val tailFingerprint: Long,
            val tailVerifyLen: Int,
            val endsWithNewline: Boolean,
        )

        private const val TAIL_FINGERPRINT_WINDOW = 64

        private fun stableStampIdentityKey(identity: Any?): String? = when (identity) {
            null -> null
            is Pair<*, *> -> identity.first?.toString()
            else -> identity.toString()
        }

        private fun fnv1a64(bytes: ByteArray, start: Int, len: Int): Long {
            var h = -3750763034362895579L // 0xcbf29ce484222325
            val end = start + len
            for (k in start until end) {
                h = (h xor (bytes[k].toLong() and 0xFFL)) * 1099511628211L
            }
            return h
        }

        private val sessionInfoCacheLock: PikLock = createPikLock()
        private val defaultFsSessionInfoCache = LinkedHashMap<String, CachedSessionInfo>()
        private var defaultFsSessionInfoCacheChars: Int = 0
        private const val MAX_SESSION_INFO_CACHE = 512
        private const val MAX_SINGLE_CACHED_SESSION_INFO_CHARS = 256 * 1024
        // A stable snapshot of one large directory prevents sequential scans from evicting
        // the very next lookup. Bound both the entry count and retained preview text.
        private var lastDirectoryIndex: Map<String, CachedSessionInfo> = emptyMap()
        private const val MAX_INDEX_ENTRIES = 8192
        private const val MAX_INDEX_CHARS = 4 * 1024 * 1024
        private const val SESSION_INDEX_FILENAME = ".pik-sessions-index.v1.json"
        private const val SESSION_INDEX_VERSION = 1
        private const val SESSION_INDEX_MIN_FILES = 4
        private const val SESSION_INDEX_MIN_BYTES = 64L * 1024L
        private const val SESSION_INDEX_MAX_FIRST_MSG_CHARS = 8192

        internal fun clearSessionInfoCacheForTesting() {
            sessionInfoCacheLock.withLock {
                defaultFsSessionInfoCache.clear()
                defaultFsSessionInfoCacheChars = 0
                lastDirectoryIndex = emptyMap()
            }
        }

        internal fun sessionInfoCacheSizeForTesting(): Int =
            sessionInfoCacheLock.withLock { defaultFsSessionInfoCache.size }

        public fun list(sessionDir: String, fs: FileSystem = defaultFileSystem()): List<SessionInfo> {
            val scanner = fs.directoryScanner()
            val metaFiles = if (scanner != null) {
                scanner.listDirWithMetadata(sessionDir)
                    .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
            } else {
                if (!fs.exists(sessionDir) || !fs.isDirectory(sessionDir)) return emptyList()
                null
            }
            if (metaFiles != null && metaFiles.isEmpty()) return emptyList()

            val isDefaultFs = fs === defaultFileSystem()
            val positioned = fs.positionedFiles()
            if (!isDefaultFs || positioned == null) {
                val rawBuf = if (positioned != null) ByteArray(65536) else null
                return if (metaFiles != null) {
                    metaFiles.mapNotNull { m ->
                        val mod = if (m.modifiedMs >= 0L) m.modifiedMs else -1L
                        readSessionInfo(m.path, fs, mod, positioned, rawBuf)
                    }.sortedByDescending { it.modifiedMs }
                } else {
                    fs.listDir(sessionDir)
                        .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
                        .mapNotNull { readSessionInfo(it.path, fs, -1L, positioned, rawBuf) }
                        .sortedByDescending { it.modifiedMs }
                }
            }

            val entriesList: List<Pair<String, dev.pik.coding.platform.DirEntryMeta?>> = if (metaFiles != null) {
                metaFiles.map { it.name to it }
            } else {
                fs.listDir(sessionDir)
                    .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
                    .map { it.name to null }
            }
            if (entriesList.isEmpty()) return emptyList()

            val previous = sessionInfoCacheLock.withLock { lastDirectoryIndex }
            val next = if (entriesList.size > MAX_SESSION_INFO_CACHE) HashMap<String, CachedSessionInfo>() else null
            var budget = MAX_INDEX_CHARS
            val results = ArrayList<SessionInfo>(entriesList.size)
            val resultFileNames = ArrayList<String>(entriesList.size)
            val resultStamps = ArrayList<FileStamp?>(entriesList.size)
            val resultRecords = ArrayList<CachedSessionInfo?>(entriesList.size)
            val indexPath = fs.resolve(sessionDir, SESSION_INDEX_FILENAME)
            var diskIndexLoaded = false
            var diskIndexByName: Map<String, PersistedSessionIndexEntry> = emptyMap()
            var diskIndexDirty = false
            var diskMisses = 0
            var inMemoryHits = 0
            var totalScannedBytes = 0L
            var sharedScanBuf: ByteArray? = null

            fun ensureDiskIndexLoaded() {
                if (diskIndexLoaded) return
                diskIndexLoaded = true
                val loaded = loadPersistedSessionIndex(indexPath, fs)
                if (loaded != null) {
                    val map = HashMap<String, PersistedSessionIndexEntry>(loaded.entries.size * 2)
                    for (item in loaded.entries) map[item.fileName] = item
                    diskIndexByName = map
                }
            }

            for ((fileName, meta) in entriesList) {
                val path = meta?.path ?: fs.resolve(sessionDir, fileName)
                val stamp = meta?.stamp ?: runCatching { positioned.stamp(path) }.getOrNull()
                if (stamp == null || stamp.size < 0 || stamp.modifiedMs < 0) {
                    val buf = sharedScanBuf ?: ByteArray(65536).also { sharedScanBuf = it }
                    readSessionInfo(path, fs, -1L, positioned, buf)?.let { info ->
                        results.add(info)
                        resultFileNames.add(fileName)
                        resultStamps.add(null)
                        resultRecords.add(null)
                    }
                    continue
                }
                val prevDirRecord = previous[path]
                var staleInMemory: CachedSessionInfo? = prevDirRecord
                val cached = prevDirRecord?.takeIf { it.stamp == stamp } ?: sessionInfoCacheLock.withLock {
                    val existing = defaultFsSessionInfoCache.remove(path)
                    if (existing != null) {
                        defaultFsSessionInfoCacheChars = (defaultFsSessionInfoCacheChars - existing.characters).coerceAtLeast(0)
                        if (staleInMemory == null) staleInMemory = existing
                    }
                    existing?.takeIf { it.stamp == stamp }?.also {
                        defaultFsSessionInfoCache[path] = it
                        defaultFsSessionInfoCacheChars += it.characters
                    }
                }
                val record = if (cached != null) {
                    inMemoryHits++
                    cached
                } else {
                    val hadStaleInMemory = staleInMemory != null
                    val indexed = if (!hadStaleInMemory) {
                        ensureDiskIndexLoaded()
                        val stampIdStr = stamp.identity?.toString()
                        diskIndexByName[fileName]?.takeIf {
                            it.size == stamp.size &&
                                it.modifiedMs == stamp.modifiedMs &&
                                it.stampIdentity == stampIdStr
                        }
                    } else {
                        null
                    }
                    if (indexed != null) {
                        CachedSessionInfo(
                            stamp = stamp,
                            info = SessionInfo(
                                path = path,
                                id = indexed.id,
                                cwd = indexed.cwd,
                                name = indexed.name,
                                parentSessionPath = indexed.parentSessionPath,
                                createdMs = indexed.createdMs,
                                modifiedMs = stamp.modifiedMs,
                                messageCount = indexed.messageCount,
                                firstMessage = indexed.firstMessage,
                            ),
                            tailFingerprint = indexed.tailFingerprint ?: 0L,
                            tailVerifyLen = indexed.tailVerifyLen,
                            endsWithNewline = indexed.endsWithNewline,
                        )
                    } else {
                        diskIndexDirty = true
                        diskMisses++
                        val buf = sharedScanBuf ?: ByteArray(65536).also { sharedScanBuf = it }
                        val curStableId = stableStampIdentityKey(stamp.identity)
                        // Attempt O(delta) incremental tail scan when file grew monotonically with matching
                        // stable identity and verified 64-byte boundary fingerprint ending in '\n'.
                        var incrementalRes: ScannedSessionInfoResult? = null
                        val staleMem = staleInMemory
                        if (staleMem != null &&
                            staleMem.endsWithNewline &&
                            staleMem.tailVerifyLen > 0 &&
                            stamp.size > staleMem.stamp.size &&
                            staleMem.stamp.size > 0L &&
                            stableStampIdentityKey(staleMem.stamp.identity) == curStableId
                        ) {
                            incrementalRes = readSessionInfoIncrementalFromBytes(
                                path = path,
                                fs = fs,
                                source = positioned,
                                statMod = stamp.modifiedMs,
                                buf = buf,
                                prevInfo = staleMem.info,
                                prevSize = staleMem.stamp.size,
                                prevTailFingerprint = staleMem.tailFingerprint,
                                prevTailVerifyLen = staleMem.tailVerifyLen,
                            )
                        } else if (staleMem == null) {
                            ensureDiskIndexLoaded()
                            val staleDisk = diskIndexByName[fileName]
                            if (staleDisk != null &&
                                staleDisk.endsWithNewline &&
                                staleDisk.tailFingerprint != null &&
                                staleDisk.tailVerifyLen > 0 &&
                                stamp.size > staleDisk.size &&
                                staleDisk.size > 0L &&
                                staleDisk.stableIdentity == curStableId
                            ) {
                                val prevInfo = SessionInfo(
                                    path = path,
                                    id = staleDisk.id,
                                    cwd = staleDisk.cwd,
                                    name = staleDisk.name,
                                    parentSessionPath = staleDisk.parentSessionPath,
                                    createdMs = staleDisk.createdMs,
                                    modifiedMs = staleDisk.modifiedMs,
                                    messageCount = staleDisk.messageCount,
                                    firstMessage = staleDisk.firstMessage,
                                )
                                incrementalRes = readSessionInfoIncrementalFromBytes(
                                    path = path,
                                    fs = fs,
                                    source = positioned,
                                    statMod = stamp.modifiedMs,
                                    buf = buf,
                                    prevInfo = prevInfo,
                                    prevSize = staleDisk.size,
                                    prevTailFingerprint = staleDisk.tailFingerprint,
                                    prevTailVerifyLen = staleDisk.tailVerifyLen,
                                )
                            }
                        }

                        val scanned = if (incrementalRes != null) {
                            totalScannedBytes += (stamp.size - (staleInMemory?.stamp?.size ?: diskIndexByName[fileName]?.size ?: 0L)).coerceAtLeast(0L)
                            incrementalRes
                        } else {
                            totalScannedBytes += stamp.size
                            readSessionInfoFromBytesWithTail(path, fs, positioned, stamp.modifiedMs, buf) ?: continue
                        }
                        CachedSessionInfo(
                            stamp = stamp,
                            info = scanned.info,
                            tailFingerprint = scanned.tailFingerprint,
                            tailVerifyLen = scanned.tailVerifyLen,
                            endsWithNewline = scanned.endsWithNewline,
                        )
                    }
                }
                results.add(record.info)
                resultFileNames.add(fileName)
                resultStamps.add(stamp)
                resultRecords.add(record)
                val cost = record.characters
                if (cached == null && cost <= MAX_SINGLE_CACHED_SESSION_INFO_CHARS) {
                    sessionInfoCacheLock.withLock {
                        defaultFsSessionInfoCache.remove(path)?.let { prev ->
                            defaultFsSessionInfoCacheChars = (defaultFsSessionInfoCacheChars - prev.characters).coerceAtLeast(0)
                        }
                        while (defaultFsSessionInfoCache.isNotEmpty() &&
                            (defaultFsSessionInfoCache.size >= MAX_SESSION_INFO_CACHE ||
                                defaultFsSessionInfoCacheChars + cost > MAX_INDEX_CHARS)
                        ) {
                            val oldestKey = defaultFsSessionInfoCache.keys.first()
                            defaultFsSessionInfoCache.remove(oldestKey)?.let { evicted ->
                                defaultFsSessionInfoCacheChars = (defaultFsSessionInfoCacheChars - evicted.characters).coerceAtLeast(0)
                            }
                        }
                        defaultFsSessionInfoCache[path] = record
                        defaultFsSessionInfoCacheChars += cost
                    }
                }
                if (next != null && next.size < MAX_INDEX_ENTRIES && cost <= budget) {
                    next[path] = record
                    budget -= cost
                }
            }
            if (next != null) sessionInfoCacheLock.withLock { lastDirectoryIndex = next }
            val prevDirSize = previous.size
            val hadPossibleDeletion = prevDirSize > 0 && entriesList.size < prevDirSize
            if ((diskIndexDirty || hadPossibleDeletion) && !diskIndexLoaded && results.size <= MAX_INDEX_ENTRIES) {
                ensureDiskIndexLoaded()
            }
            if (diskIndexLoaded && results.size <= MAX_INDEX_ENTRIES) {
                val indexExisted = diskIndexByName.isNotEmpty()
                val hasRemovals = indexExisted && diskIndexByName.size != results.size
                val worthPersisting = if (!indexExisted) {
                    entriesList.size >= SESSION_INDEX_MIN_FILES || totalScannedBytes >= SESSION_INDEX_MIN_BYTES
                } else {
                    diskIndexDirty || hasRemovals
                }
                if ((diskIndexDirty || hasRemovals) && worthPersisting) {
                    val toPersist = ArrayList<PersistedSessionIndexEntry>(results.size)
                    for (idx in results.indices) {
                        val st = resultStamps[idx] ?: continue
                        val info = results[idx]
                        val rec = resultRecords[idx]
                        if (info.firstMessage.length > SESSION_INDEX_MAX_FIRST_MSG_CHARS) continue
                        toPersist.add(
                            PersistedSessionIndexEntry(
                                fileName = resultFileNames[idx],
                                size = st.size,
                                modifiedMs = st.modifiedMs,
                                stampIdentity = st.identity?.toString(),
                                stableIdentity = stableStampIdentityKey(st.identity),
                                tailFingerprint = if (rec != null && rec.tailVerifyLen > 0) rec.tailFingerprint else null,
                                tailVerifyLen = rec?.tailVerifyLen ?: 0,
                                endsWithNewline = rec?.endsWithNewline ?: false,
                                id = info.id,
                                cwd = info.cwd,
                                name = info.name,
                                parentSessionPath = info.parentSessionPath,
                                createdMs = info.createdMs,
                                messageCount = info.messageCount,
                                firstMessage = info.firstMessage,
                            ),
                        )
                    }
                    val indexChanged = toPersist.size != diskIndexByName.size ||
                        toPersist.any { diskIndexByName[it.fileName] != it }
                    if (indexChanged) {
                        savePersistedSessionIndex(indexPath, toPersist, fs)
                    }
                }
            }
            return results.sortedByDescending { it.modifiedMs }
        }

        private fun loadPersistedSessionIndex(indexPath: String, fs: FileSystem): PersistedSessionIndex? {
            if (!fs.exists(indexPath) || !fs.isFile(indexPath)) return null
            val text = runCatching { fs.readText(indexPath) }.getOrNull() ?: return null
            val parsed = runCatching { PikAiJson.decodeFromString(PersistedSessionIndex.serializer(), text) }.getOrNull()
                ?: return null
            return parsed.takeIf { it.version == SESSION_INDEX_VERSION }
        }

        private fun savePersistedSessionIndex(
            indexPath: String,
            entries: List<PersistedSessionIndexEntry>,
            fs: FileSystem,
        ) {
            runCatching {
                val encoded = PikAiJson.encodeToString(
                    PersistedSessionIndex.serializer(),
                    PersistedSessionIndex(version = SESSION_INDEX_VERSION, entries = entries),
                )
                fs.writePrivateText(indexPath, encoded)
            }
        }

        private fun readSessionInfo(
            path: String,
            fs: FileSystem,
            statMod: Long = -1L,
            positioned: PositionedFiles? = fs.positionedFiles(),
            sharedBuf: ByteArray? = null,
        ): SessionInfo? {
            if (positioned != null) {
                return readSessionInfoFromBytes(
                    path = path,
                    fs = fs,
                    source = positioned,
                    statMod = statMod,
                    buf = sharedBuf ?: ByteArray(65536),
                )
            }
            var header: SessionHeader? = null
            var name: String? = null
            var msgCount = 0
            var firstMsg = ""
            var sawNonBlank = false
            val ok = runCatching {
                fs.forEachLine(path) { line ->
                    if (line.isBlank()) return@forEachLine true
                    if (!sawNonBlank) {
                        sawNonBlank = true
                        header = decodeHeader(line)
                        return@forEachLine header != null
                    }
                    val meta = scanJsonLineMetadata(line)
                    if (meta.needsFullDecode) {
                        val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                        when (parsed) {
                            is SessionHeader -> {
                                header = null
                                return@forEachLine false
                            }
                            is SessionInfoEntry -> name = parsed.name
                            is SessionMessageEntry -> {
                                msgCount++
                                if (firstMsg.isEmpty() && parsed.message.role == "user") {
                                    firstMsg = parsed.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                                }
                            }
                            else -> Unit
                        }
                        return@forEachLine true
                    }
                    when (meta.topType) {
                        TYPE_SESSION -> {
                            header = null
                            return@forEachLine false
                        }
                        TYPE_SESSION_INFO -> {
                            val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                            if (parsed is SessionInfoEntry) name = parsed.name
                        }
                        TYPE_MESSAGE -> {
                            msgCount++
                            if (firstMsg.isEmpty() && meta.messageRoleIsUser == ROLE_USER) {
                                val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                                if (parsed is SessionMessageEntry && parsed.message.role == "user") {
                                    firstMsg = parsed.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                                }
                            }
                        }
                    }
                    true
                }
            }.isSuccess
            val hdr = if (ok) header else null
            return if (hdr == null) {
                null
            } else {
                val mod = if (statMod >= 0L) statMod else fs.lastModifiedMs(path)
                SessionInfo(
                    path = path,
                    id = hdr.id,
                    cwd = hdr.cwd,
                    name = name,
                    parentSessionPath = hdr.parentSession,
                    createdMs = mod,
                    modifiedMs = mod,
                    messageCount = msgCount,
                    firstMessage = firstMsg,
                )
            }
        }

        private const val TYPE_UNKNOWN = 0
        private const val TYPE_MESSAGE = 1
        private const val TYPE_SESSION_INFO = 2
        private const val TYPE_SESSION = 3
        private const val TYPE_OTHER = 4

        private const val ROLE_UNKNOWN = 0
        private const val ROLE_USER = 1
        private const val ROLE_OTHER = 2

        private const val S_EXPECT_KEY = 0
        private const val S_AFTER_KEY = 1
        private const val S_EXPECT_VAL = 2
        private const val S_SKIP_VAL = 3

        private const val K1_NONE = 0
        private const val K1_TYPE = 1
        private const val K1_MESSAGE = 2

        private const val STR_SKIP = 0
        private const val STR_KEY1 = 1
        private const val STR_VAL1_TYPE = 2
        private const val STR_KEY2 = 3
        private const val STR_VAL2_ROLE = 4

        private data class ScannedLineMeta(
            val topType: Int,
            val messageRoleIsUser: Int,
            val needsFullDecode: Boolean,
        )

        private fun matchAscii(buf: ByteArray, len: Int, expected: String): Boolean {
            if (len != expected.length) return false
            for (k in 0 until len) {
                if (buf[k].toInt() != expected[k].code) return false
            }
            return true
        }

        private fun classifyTypeToken(buf: ByteArray, len: Int, overflow: Boolean): Int {
            if (overflow) return TYPE_OTHER
            return when {
                matchAscii(buf, len, "message") -> TYPE_MESSAGE
                matchAscii(buf, len, "session_info") -> TYPE_SESSION_INFO
                matchAscii(buf, len, "session") -> TYPE_SESSION
                else -> TYPE_OTHER
            }
        }

        private fun readExactLineString(
            path: String,
            source: PositionedFiles,
            buf: ByteArray,
            lineStartFileOffset: Long,
            lineEndFileOffset: Long,
            lineStartInBuf: Int,
            lineEndInBuf: Int,
        ): String {
            if (lineStartInBuf >= 0 && lineEndInBuf >= lineStartInBuf) {
                val trimmedEnd = if (lineEndInBuf > lineStartInBuf && buf[lineEndInBuf - 1] == 13.toByte()) {
                    lineEndInBuf - 1
                } else {
                    lineEndInBuf
                }
                return if (trimmedEnd <= lineStartInBuf) "" else buf.decodeToString(lineStartInBuf, trimmedEnd)
            }
            val rawLen = (lineEndFileOffset - lineStartFileOffset).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            if (rawLen == 0) return ""
            val out = ByteArray(rawLen)
            var filled = 0
            val tmp = ByteArray(minOf(rawLen, 16384))
            source.readChunks(path, lineStartFileOffset, tmp) { n ->
                val take = minOf(n, rawLen - filled)
                if (take > 0) {
                    tmp.copyInto(out, destinationOffset = filled, startIndex = 0, endIndex = take)
                    filled += take
                }
                filled < rawLen
            }
            val trimmedEnd = if (filled > 0 && out[filled - 1] == 13.toByte()) filled - 1 else filled
            return if (trimmedEnd <= 0) "" else out.decodeToString(0, trimmedEnd)
        }

        private fun readSessionInfoFromBytes(
            path: String,
            fs: FileSystem,
            source: PositionedFiles,
            statMod: Long,
            buf: ByteArray,
        ): SessionInfo? = readSessionInfoFromBytesWithTail(path, fs, source, statMod, buf)?.info

        /**
         * O(delta) incremental tail scanner for monotonically appended session files.
         * Verifies the final [prevTailVerifyLen] bytes ending at [prevSize] match [prevTailFingerprint]
         * and terminate with `\n`, then scans strictly `[prevSize .. EOF)` in one `readChunks` pass.
         * Returns `null` on any mismatch or duplicate session header so callers fall back to a full scan.
         */
        private fun readSessionInfoIncrementalFromBytes(
            path: String,
            fs: FileSystem,
            source: PositionedFiles,
            statMod: Long,
            buf: ByteArray,
            prevInfo: SessionInfo,
            prevSize: Long,
            prevTailFingerprint: Long,
            prevTailVerifyLen: Int,
        ): ScannedSessionInfoResult? {
            val verifyLen = prevTailVerifyLen.coerceIn(1, TAIL_FINGERPRINT_WINDOW)
            val verifyStart = prevSize - verifyLen.toLong()
            if (verifyStart < 0L) return null
            return scanSessionInfoBytesCore(
                path = path,
                fs = fs,
                source = source,
                statMod = statMod,
                buf = buf,
                startOffset = verifyStart,
                initialHeader = SessionHeader(
                    id = prevInfo.id,
                    timestamp = "",
                    cwd = prevInfo.cwd,
                    parentSession = prevInfo.parentSessionPath,
                ),
                initialName = prevInfo.name,
                initialMsgCount = prevInfo.messageCount,
                initialFirstMsg = prevInfo.firstMessage,
                initialCreatedMs = prevInfo.createdMs,
                verifyPrefixLen = verifyLen,
                expectedPrefixHash = prevTailFingerprint,
            )
        }

        private fun readSessionInfoFromBytesWithTail(
            path: String,
            fs: FileSystem,
            source: PositionedFiles,
            statMod: Long,
            buf: ByteArray,
        ): ScannedSessionInfoResult? = scanSessionInfoBytesCore(
            path = path,
            fs = fs,
            source = source,
            statMod = statMod,
            buf = buf,
            startOffset = 0L,
            initialHeader = null,
            initialName = null,
            initialMsgCount = 0,
            initialFirstMsg = "",
            initialCreatedMs = -1L,
            verifyPrefixLen = 0,
            expectedPrefixHash = 0L,
        )

        /**
         * Allocation-light streaming raw-byte JSONL scanner for [SessionInfo].
         * Parses only JSON depth-1 `"type"` and depth-2 `"message"."role"` fields in raw UTF-8 bytes
         * (immune to nested `"type"`/`"role"` keys and arbitrary key orderings), skips multi-megabyte
         * tool-result/image payloads at memory bandwidth, and decodes only Line 1, `session_info` lines,
         * and the single first user message line. Also tracks a 64-byte tail fingerprint for O(delta)
         * incremental rescans on subsequent appends.
         */
        private fun scanSessionInfoBytesCore(
            path: String,
            fs: FileSystem,
            source: PositionedFiles,
            statMod: Long,
            buf: ByteArray,
            startOffset: Long,
            initialHeader: SessionHeader?,
            initialName: String?,
            initialMsgCount: Int,
            initialFirstMsg: String,
            initialCreatedMs: Long,
            verifyPrefixLen: Int,
            expectedPrefixHash: Long,
        ): ScannedSessionInfoResult? {
            var header: SessionHeader? = initialHeader
            var name: String? = initialName
            var msgCount = initialMsgCount
            var firstMsg = initialFirstMsg
            var sawHeader = initialHeader != null
            var abortInvalid = false

            val tailWindow = ByteArray(TAIL_FINGERPRINT_WINDOW)
            var tailLen = 0
            var verifyRemaining = verifyPrefixLen
            val verifyBuf = if (verifyPrefixLen > 0) ByteArray(verifyPrefixLen) else null
            var verifyFilled = 0

            fun updateTailWindow(src: ByteArray, from: Int, count: Int) {
                if (count <= 0) return
                if (count >= TAIL_FINGERPRINT_WINDOW) {
                    src.copyInto(tailWindow, 0, from + count - TAIL_FINGERPRINT_WINDOW, from + count)
                    tailLen = TAIL_FINGERPRINT_WINDOW
                } else if (tailLen + count <= TAIL_FINGERPRINT_WINDOW) {
                    src.copyInto(tailWindow, tailLen, from, from + count)
                    tailLen += count
                } else {
                    val keep = TAIL_FINGERPRINT_WINDOW - count
                    tailWindow.copyInto(tailWindow, 0, tailLen - keep, tailLen)
                    src.copyInto(tailWindow, keep, from, from + count)
                    tailLen = TAIL_FINGERPRINT_WINDOW
                }
            }

            var headerBytes = ByteArray(512)
            var headerLen = 0
            var headerHasNonWs = false

            var filePos = startOffset
            var lineStartOffset = startOffset + verifyPrefixLen
            var lineStartInBuf = verifyPrefixLen
            var lineHasContent = false
            var skipToNewline = false
            var lineNeedsFullDecode = false

            var depth = 0
            var inString = false
            var escaped = false
            var strMode = STR_SKIP
            var state1 = S_EXPECT_KEY
            var key1Kind = K1_NONE
            var inMessageObj = false
            var state2 = S_EXPECT_KEY
            var key2IsRole = false
            var topType = TYPE_UNKNOWN
            var msgRoleIsUser = ROLE_UNKNOWN
            val tokBuf = ByteArray(16)
            var tokLen = 0
            var tokOverflow = false

            fun resetLineState(nextOffset: Long, nextInBuf: Int) {
                lineStartOffset = nextOffset
                lineStartInBuf = nextInBuf
                lineHasContent = false
                skipToNewline = false
                lineNeedsFullDecode = false
                depth = 0
                inString = false
                escaped = false
                strMode = STR_SKIP
                state1 = S_EXPECT_KEY
                key1Kind = K1_NONE
                inMessageObj = false
                state2 = S_EXPECT_KEY
                key2IsRole = false
                topType = TYPE_UNKNOWN
                msgRoleIsUser = ROLE_UNKNOWN
                tokLen = 0
                tokOverflow = false
            }

            fun finalizeHeaderLine(): Boolean {
                if (!headerHasNonWs) {
                    headerLen = 0
                    return true
                }
                sawHeader = true
                val end = if (headerLen > 0 && headerBytes[headerLen - 1] == 13.toByte()) headerLen - 1 else headerLen
                val line = headerBytes.decodeToString(0, end)
                header = decodeHeader(line)
                headerLen = 0
                headerHasNonWs = false
                if (header == null) {
                    abortInvalid = true
                    return false
                }
                return true
            }

            fun finalizeBodyLine(lineEndOffset: Long, lineEndInBuf: Int): Boolean {
                if (!lineHasContent) return true
                if (lineNeedsFullDecode) {
                    val line = readExactLineString(path, source, buf, lineStartOffset, lineEndOffset, lineStartInBuf, lineEndInBuf)
                    val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                    when (parsed) {
                        is SessionHeader -> {
                            abortInvalid = true
                            return false
                        }
                        is SessionInfoEntry -> name = parsed.name
                        is SessionMessageEntry -> {
                            msgCount++
                            if (firstMsg.isEmpty() && parsed.message.role == "user") {
                                firstMsg = parsed.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                            }
                        }
                        else -> Unit
                    }
                    return true
                }
                when (topType) {
                    TYPE_SESSION -> {
                        abortInvalid = true
                        return false
                    }
                    TYPE_SESSION_INFO -> {
                        val line = readExactLineString(path, source, buf, lineStartOffset, lineEndOffset, lineStartInBuf, lineEndInBuf)
                        val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                        if (parsed is SessionInfoEntry) name = parsed.name
                    }
                    TYPE_MESSAGE -> {
                        msgCount++
                        if (firstMsg.isEmpty() && msgRoleIsUser == ROLE_USER) {
                            val line = readExactLineString(path, source, buf, lineStartOffset, lineEndOffset, lineStartInBuf, lineEndInBuf)
                            val parsed = runCatching { PikAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                            if (parsed is SessionMessageEntry && parsed.message.role == "user") {
                                firstMsg = parsed.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                            }
                        }
                    }
                }
                return true
            }

            val ok = runCatching {
                source.readChunks(path, startOffset, buf) { n ->
                    updateTailWindow(buf, 0, n)
                    var i = 0
                    if (verifyRemaining > 0) {
                        val take = minOf(verifyRemaining, n)
                        buf.copyInto(verifyBuf!!, verifyFilled, 0, take)
                        verifyFilled += take
                        verifyRemaining -= take
                        i = take
                        if (verifyRemaining == 0) {
                            val lastByte = verifyBuf[verifyPrefixLen - 1]
                            if (lastByte != 10.toByte() || fnv1a64(verifyBuf, 0, verifyPrefixLen) != expectedPrefixHash) {
                                abortInvalid = true
                                return@readChunks false
                            }
                            resetLineState(filePos + i, i)
                        } else {
                            filePos += n.toLong()
                            return@readChunks true
                        }
                    }
                    lineStartInBuf = if (lineStartOffset < filePos) {
                        -1
                    } else {
                        (lineStartOffset - filePos).toInt()
                    }
                    while (i < n) {
                        if (!sawHeader) {
                            val nlStart = i
                            while (i < n && buf[i] != 10.toByte()) {
                                val b = buf[i]
                                if (!headerHasNonWs && b != 32.toByte() && b != 9.toByte() && b != 13.toByte()) {
                                    // Skip UTF-8 BOM bytes when checking blankness; decodeHeader strips \uFEFF too
                                    headerHasNonWs = true
                                }
                                i++
                            }
                            val chunkLen = i - nlStart
                            if (chunkLen > 0) {
                                val needed = headerLen + chunkLen
                                if (needed > headerBytes.size) {
                                    var cap = headerBytes.size * 2
                                    while (cap < needed) cap *= 2
                                    headerBytes = headerBytes.copyOf(cap)
                                }
                                buf.copyInto(headerBytes, destinationOffset = headerLen, startIndex = nlStart, endIndex = i)
                                headerLen = needed
                            }
                            if (i < n) {
                                // Hit '\n'
                                if (!finalizeHeaderLine()) return@readChunks false
                                i++
                                resetLineState(filePos + i, i)
                            }
                            continue
                        }

                        if (skipToNewline) {
                            while (i < n && buf[i] != 10.toByte()) i++
                            if (i < n) {
                                if (!finalizeBodyLine(filePos + i, i)) return@readChunks false
                                i++
                                resetLineState(filePos + i, i)
                            }
                            continue
                        }

                        val b = buf[i]
                        if (b == 10.toByte()) {
                            if (!finalizeBodyLine(filePos + i, i)) return@readChunks false
                            i++
                            resetLineState(filePos + i, i)
                            continue
                        }

                        if (inString) {
                            if (escaped) {
                                escaped = false
                                if (strMode != STR_SKIP) {
                                    lineNeedsFullDecode = true
                                    skipToNewline = true
                                }
                            } else if (b == 92.toByte()) { // '\\'
                                escaped = true
                                if (strMode != STR_SKIP) {
                                    lineNeedsFullDecode = true
                                    skipToNewline = true
                                }
                            } else if (b == 34.toByte()) { // '"'
                                inString = false
                                when (strMode) {
                                    STR_KEY1 -> {
                                        key1Kind = when {
                                            tokOverflow -> K1_NONE
                                            matchAscii(tokBuf, tokLen, "type") -> K1_TYPE
                                            matchAscii(tokBuf, tokLen, "message") -> K1_MESSAGE
                                            else -> K1_NONE
                                        }
                                        state1 = S_AFTER_KEY
                                    }
                                    STR_VAL1_TYPE -> {
                                        topType = classifyTypeToken(tokBuf, tokLen, tokOverflow)
                                        state1 = S_SKIP_VAL
                                        when (topType) {
                                            TYPE_SESSION -> {
                                                abortInvalid = true
                                                return@readChunks false
                                            }
                                            TYPE_OTHER, TYPE_SESSION_INFO -> skipToNewline = true
                                            TYPE_MESSAGE -> {
                                                if (firstMsg.isNotEmpty() || msgRoleIsUser != ROLE_UNKNOWN) {
                                                    skipToNewline = true
                                                }
                                            }
                                        }
                                    }
                                    STR_KEY2 -> {
                                        key2IsRole = !tokOverflow && matchAscii(tokBuf, tokLen, "role")
                                        state2 = S_AFTER_KEY
                                    }
                                    STR_VAL2_ROLE -> {
                                        msgRoleIsUser = if (!tokOverflow && matchAscii(tokBuf, tokLen, "user")) ROLE_USER else ROLE_OTHER
                                        state2 = S_SKIP_VAL
                                        if (topType == TYPE_MESSAGE) {
                                            skipToNewline = true
                                        }
                                    }
                                }
                                strMode = STR_SKIP
                            } else if (strMode != STR_SKIP) {
                                if (tokLen < tokBuf.size) tokBuf[tokLen++] = b else tokOverflow = true
                            }
                            i++
                            continue
                        }

                        // Outside string
                        if (b == 32.toByte() || b == 9.toByte() || b == 13.toByte()) {
                            i++
                            continue
                        }
                        if (!lineHasContent) {
                            lineHasContent = true
                            if (b != 123.toByte()) { // '{'
                                skipToNewline = true
                                i++
                                continue
                            }
                            depth = 1
                            state1 = S_EXPECT_KEY
                            i++
                            continue
                        }

                        when {
                            depth == 1 -> when (state1) {
                                S_EXPECT_KEY -> when (b) {
                                    34.toByte() -> { // '"'
                                        inString = true
                                        strMode = STR_KEY1
                                        tokLen = 0
                                        tokOverflow = false
                                    }
                                    125.toByte() -> { // '}'
                                        depth = 0
                                        skipToNewline = true
                                    }
                                }
                                S_AFTER_KEY -> if (b == 58.toByte()) { // ':'
                                    state1 = S_EXPECT_VAL
                                }
                                S_EXPECT_VAL -> when (b) {
                                    34.toByte() -> { // '"'
                                        inString = true
                                        if (key1Kind == K1_TYPE && topType == TYPE_UNKNOWN) {
                                            strMode = STR_VAL1_TYPE
                                            tokLen = 0
                                            tokOverflow = false
                                        } else {
                                            strMode = STR_SKIP
                                            state1 = S_SKIP_VAL
                                        }
                                    }
                                    123.toByte() -> { // '{'
                                        depth = 2
                                        if (key1Kind == K1_MESSAGE && firstMsg.isEmpty() && msgRoleIsUser == ROLE_UNKNOWN) {
                                            inMessageObj = true
                                            state2 = S_EXPECT_KEY
                                            key2IsRole = false
                                        } else {
                                            inMessageObj = false
                                            state1 = S_SKIP_VAL
                                        }
                                    }
                                    91.toByte() -> { // '['
                                        depth = 2
                                        inMessageObj = false
                                        state1 = S_SKIP_VAL
                                    }
                                    44.toByte() -> state1 = S_EXPECT_KEY // ','
                                    125.toByte() -> { // '}'
                                        depth = 0
                                        skipToNewline = true
                                    }
                                    else -> state1 = S_SKIP_VAL
                                }
                                S_SKIP_VAL -> when (b) {
                                    44.toByte() -> state1 = S_EXPECT_KEY // ','
                                    125.toByte() -> { // '}'
                                        depth = 0
                                        skipToNewline = true
                                    }
                                    34.toByte() -> {
                                        inString = true
                                        strMode = STR_SKIP
                                    }
                                    123.toByte(), 91.toByte() -> {
                                        depth = 2
                                        inMessageObj = false
                                    }
                                }
                            }
                            depth == 2 && inMessageObj -> when (state2) {
                                S_EXPECT_KEY -> when (b) {
                                    34.toByte() -> {
                                        inString = true
                                        strMode = STR_KEY2
                                        tokLen = 0
                                        tokOverflow = false
                                    }
                                    125.toByte() -> {
                                        depth = 1
                                        inMessageObj = false
                                        state1 = S_SKIP_VAL
                                    }
                                }
                                S_AFTER_KEY -> if (b == 58.toByte()) {
                                    state2 = S_EXPECT_VAL
                                }
                                S_EXPECT_VAL -> when (b) {
                                    34.toByte() -> {
                                        inString = true
                                        if (key2IsRole && msgRoleIsUser == ROLE_UNKNOWN) {
                                            strMode = STR_VAL2_ROLE
                                            tokLen = 0
                                            tokOverflow = false
                                        } else {
                                            strMode = STR_SKIP
                                            state2 = S_SKIP_VAL
                                        }
                                    }
                                    123.toByte(), 91.toByte() -> {
                                        depth = 3
                                        state2 = S_SKIP_VAL
                                    }
                                    44.toByte() -> state2 = S_EXPECT_KEY
                                    125.toByte() -> {
                                        depth = 1
                                        inMessageObj = false
                                        state1 = S_SKIP_VAL
                                    }
                                    else -> state2 = S_SKIP_VAL
                                }
                                S_SKIP_VAL -> when (b) {
                                    44.toByte() -> state2 = S_EXPECT_KEY
                                    125.toByte() -> {
                                        depth = 1
                                        inMessageObj = false
                                        state1 = S_SKIP_VAL
                                    }
                                    34.toByte() -> {
                                        inString = true
                                        strMode = STR_SKIP
                                    }
                                    123.toByte(), 91.toByte() -> depth = 3
                                }
                            }
                            else -> when (b) {
                                34.toByte() -> {
                                    inString = true
                                    strMode = STR_SKIP
                                }
                                123.toByte(), 91.toByte() -> depth++
                                125.toByte(), 93.toByte() -> {
                                    depth--
                                    if (depth == 1) {
                                        inMessageObj = false
                                        state1 = S_SKIP_VAL
                                    } else if (depth == 2 && inMessageObj) {
                                        state2 = S_SKIP_VAL
                                    }
                                }
                            }
                        }
                        i++
                    }
                    filePos += n.toLong()
                    true
                }
                if (!abortInvalid) {
                    if (verifyRemaining > 0) {
                        abortInvalid = true
                    } else if (!sawHeader && headerLen > 0) {
                        finalizeHeaderLine()
                    } else if (sawHeader && lineHasContent) {
                        finalizeBodyLine(filePos, -1)
                    }
                }
            }.isSuccess

            val hdr = if (ok && !abortInvalid) header else null
            return if (hdr == null) {
                null
            } else {
                val mod = if (statMod >= 0L) statMod else fs.lastModifiedMs(path)
                val info = SessionInfo(
                    path = path,
                    id = hdr.id,
                    cwd = hdr.cwd,
                    name = name,
                    parentSessionPath = hdr.parentSession,
                    createdMs = if (initialCreatedMs >= 0L) initialCreatedMs else mod,
                    modifiedMs = mod,
                    messageCount = msgCount,
                    firstMessage = firstMsg,
                )
                ScannedSessionInfoResult(
                    info = info,
                    tailFingerprint = if (tailLen > 0) fnv1a64(tailWindow, 0, tailLen) else 0L,
                    tailVerifyLen = tailLen,
                    endsWithNewline = tailLen > 0 && tailWindow[tailLen - 1] == 10.toByte(),
                )
            }
        }

        /**
         * JSON-depth-aware String fallback scanner for non-[PositionedFiles] filesystems,
         * extracting strictly depth-1 `"type"` and depth-2 `"message"."role"` without raw substring bugs.
         */
        private fun scanJsonLineMetadata(line: String): ScannedLineMeta {
            val len = line.length
            var i = 0
            while (i < len && line[i].isWhitespace()) i++
            if (i >= len || line[i] != '{') return ScannedLineMeta(TYPE_UNKNOWN, ROLE_UNKNOWN, needsFullDecode = false)
            i++

            var depth = 1
            var inString = false
            var escaped = false
            var strMode = STR_SKIP
            var state1 = S_EXPECT_KEY
            var key1Kind = K1_NONE
            var inMessageObj = false
            var state2 = S_EXPECT_KEY
            var key2IsRole = false
            var topType = TYPE_UNKNOWN
            var msgRoleIsUser = ROLE_UNKNOWN
            var strStart = 0

            while (i < len) {
                val c = line[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                        if (strMode != STR_SKIP) return ScannedLineMeta(TYPE_UNKNOWN, ROLE_UNKNOWN, needsFullDecode = true)
                    } else if (c == '\\') {
                        escaped = true
                        if (strMode != STR_SKIP) return ScannedLineMeta(TYPE_UNKNOWN, ROLE_UNKNOWN, needsFullDecode = true)
                    } else if (c == '"') {
                        inString = false
                        when (strMode) {
                            STR_KEY1 -> {
                                key1Kind = when {
                                    i - strStart == 4 && line.regionMatches(strStart, "type", 0, 4) -> K1_TYPE
                                    i - strStart == 7 && line.regionMatches(strStart, "message", 0, 7) -> K1_MESSAGE
                                    else -> K1_NONE
                                }
                                state1 = S_AFTER_KEY
                            }
                            STR_VAL1_TYPE -> {
                                val vLen = i - strStart
                                topType = when {
                                    vLen == 7 && line.regionMatches(strStart, "message", 0, 7) -> TYPE_MESSAGE
                                    vLen == 12 && line.regionMatches(strStart, "session_info", 0, 12) -> TYPE_SESSION_INFO
                                    vLen == 7 && line.regionMatches(strStart, "session", 0, 7) -> TYPE_SESSION
                                    else -> TYPE_OTHER
                                }
                                state1 = S_SKIP_VAL
                                if (topType == TYPE_SESSION || topType == TYPE_OTHER || topType == TYPE_SESSION_INFO) {
                                    return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
                                }
                                if (topType == TYPE_MESSAGE && msgRoleIsUser != ROLE_UNKNOWN) {
                                    return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
                                }
                            }
                            STR_KEY2 -> {
                                key2IsRole = i - strStart == 4 && line.regionMatches(strStart, "role", 0, 4)
                                state2 = S_AFTER_KEY
                            }
                            STR_VAL2_ROLE -> {
                                msgRoleIsUser = if (i - strStart == 4 && line.regionMatches(strStart, "user", 0, 4)) ROLE_USER else ROLE_OTHER
                                state2 = S_SKIP_VAL
                                if (topType == TYPE_MESSAGE) {
                                    return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
                                }
                            }
                        }
                        strMode = STR_SKIP
                    }
                    i++
                    continue
                }

                if (c.isWhitespace()) {
                    i++
                    continue
                }

                when {
                    depth == 1 -> when (state1) {
                        S_EXPECT_KEY -> when (c) {
                            '"' -> {
                                inString = true
                                strMode = STR_KEY1
                                strStart = i + 1
                            }
                            '}' -> return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
                        }
                        S_AFTER_KEY -> if (c == ':') state1 = S_EXPECT_VAL
                        S_EXPECT_VAL -> when (c) {
                            '"' -> {
                                inString = true
                                if (key1Kind == K1_TYPE && topType == TYPE_UNKNOWN) {
                                    strMode = STR_VAL1_TYPE
                                    strStart = i + 1
                                } else {
                                    strMode = STR_SKIP
                                    state1 = S_SKIP_VAL
                                }
                            }
                            '{' -> {
                                depth = 2
                                if (key1Kind == K1_MESSAGE && msgRoleIsUser == ROLE_UNKNOWN) {
                                    inMessageObj = true
                                    state2 = S_EXPECT_KEY
                                    key2IsRole = false
                                } else {
                                    inMessageObj = false
                                    state1 = S_SKIP_VAL
                                }
                            }
                            '[' -> {
                                depth = 2
                                inMessageObj = false
                                state1 = S_SKIP_VAL
                            }
                            ',' -> state1 = S_EXPECT_KEY
                            '}' -> return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
                            else -> state1 = S_SKIP_VAL
                        }
                        S_SKIP_VAL -> when (c) {
                            ',' -> state1 = S_EXPECT_KEY
                            '}' -> return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
                            '"' -> {
                                inString = true
                                strMode = STR_SKIP
                            }
                            '{', '[' -> {
                                depth = 2
                                inMessageObj = false
                            }
                        }
                    }
                    depth == 2 && inMessageObj -> when (state2) {
                        S_EXPECT_KEY -> when (c) {
                            '"' -> {
                                inString = true
                                strMode = STR_KEY2
                                strStart = i + 1
                            }
                            '}' -> {
                                depth = 1
                                inMessageObj = false
                                state1 = S_SKIP_VAL
                            }
                        }
                        S_AFTER_KEY -> if (c == ':') state2 = S_EXPECT_VAL
                        S_EXPECT_VAL -> when (c) {
                            '"' -> {
                                inString = true
                                if (key2IsRole && msgRoleIsUser == ROLE_UNKNOWN) {
                                    strMode = STR_VAL2_ROLE
                                    strStart = i + 1
                                } else {
                                    strMode = STR_SKIP
                                    state2 = S_SKIP_VAL
                                }
                            }
                            '{', '[' -> {
                                depth = 3
                                state2 = S_SKIP_VAL
                            }
                            ',' -> state2 = S_EXPECT_KEY
                            '}' -> {
                                depth = 1
                                inMessageObj = false
                                state1 = S_SKIP_VAL
                            }
                            else -> state2 = S_SKIP_VAL
                        }
                        S_SKIP_VAL -> when (c) {
                            ',' -> state2 = S_EXPECT_KEY
                            '}' -> {
                                depth = 1
                                inMessageObj = false
                                state1 = S_SKIP_VAL
                            }
                            '"' -> {
                                inString = true
                                strMode = STR_SKIP
                            }
                            '{', '[' -> depth = 3
                        }
                    }
                    else -> when (c) {
                        '"' -> {
                            inString = true
                            strMode = STR_SKIP
                        }
                        '{', '[' -> depth++
                        '}', ']' -> {
                            depth--
                            if (depth == 1) {
                                inMessageObj = false
                                state1 = S_SKIP_VAL
                            } else if (depth == 2 && inMessageObj) {
                                state2 = S_SKIP_VAL
                            }
                        }
                    }
                }
                i++
            }
            return ScannedLineMeta(topType, msgRoleIsUser, needsFullDecode = false)
        }

        /**
         * Pure function building model-visible [SessionContext] from an entry list and target leaf.
         * Handles compaction boundaries, branch summaries, custom messages, context edits, model & thinking state.
         */
        public fun buildSessionContext(
            allEntries: List<SessionEntry>,
            leafId: String? = allEntries.lastOrNull()?.id,
            byIdMap: Map<String, SessionEntry> = allEntries.associateBy { it.id },
        ): SessionContext {
            if (leafId == null || leafId !in byIdMap) {
                return SessionContext(emptyList(), thinkingLevel = "off", model = null)
            }

            // Walk root -> leaf
            val path = ArrayDeque<SessionEntry>()
            var cur: SessionEntry? = byIdMap[leafId]
            val seen = HashSet<String>()
            while (cur != null && seen.add(cur.id)) {
                path.addFirst(cur)
                cur = cur.parentId?.let { byIdMap[it] }
            }
            val branch = path.toList()

            var thinkingLevel = "off"
            var hasThinkingLevelChange = false
            var model: SessionModelRef? = null
            var lastCompactionIdx = -1
            var lastContextEditIdx = -1
            val contextEdits = LinkedHashMap<String, ContextEditEntry>()

            branch.forEachIndexed { idx, entry ->
                when (entry) {
                    is ThinkingLevelChangeEntry -> {
                        thinkingLevel = entry.thinkingLevel
                        hasThinkingLevelChange = true
                    }
                    is ModelChangeEntry -> model = SessionModelRef(entry.provider, entry.modelId)
                    is SessionMessageEntry -> {
                        entry.message.asAssistantOrNull()?.let { asst ->
                            if (model == null) model = SessionModelRef(asst.provider, asst.model)
                        }
                    }
                    is CompactionEntry -> lastCompactionIdx = idx
                    is ContextEditEntry -> {
                        contextEdits[entry.targetId] = entry
                        lastContextEditIdx = idx
                    }
                    else -> Unit
                }
            }

            val messages = mutableListOf<AgentMessage>()
            var minValidUsageMsgIdx = 0

            fun appendEntryMessages(entry: SessionEntry) {
                val edit = contextEdits[entry.id]
                if (edit != null && edit.replacement == null) return // omitted by context_edit

                val produced: List<AgentMessage> = when (entry) {
                    is SessionMessageEntry -> {
                        val msg = if (edit?.replacement != null) {
                            replaceMessageContent(entry.message, edit.replacement.content)
                        } else {
                            entry.message
                        }
                        listOf(msg)
                    }
                    is BranchSummaryEntry -> listOf(
                        BranchSummaryMessage(summary = entry.summary, fromId = entry.fromId).toAgentMessage(),
                    )
                    is CustomMessageEntry -> {
                        val content = edit?.replacement?.content ?: entry.content
                        listOf(
                            CustomAppMessage(
                                customType = entry.customType,
                                content = content,
                                display = entry.display,
                                details = entry.details,
                            ).toAgentMessage(),
                        )
                    }
                    else -> emptyList()
                }
                messages.addAll(produced)
            }

            if (lastCompactionIdx >= 0) {
                val compaction = branch[lastCompactionIdx] as CompactionEntry
                // Preserve system prompt state at compaction boundary
                val boundarySys = compaction.systemMessage ?: getCurrentSystemMessage(
                    branch.subList(0, lastCompactionIdx)
                        .filterIsInstance<SessionMessageEntry>()
                        .mapNotNull { it.message.asLlmOrNull() },
                )
                if (boundarySys != null) {
                    messages += boundarySys.toAgentMessage()
                }

                // Compaction summary message
                messages += CompactionSummaryMessage(
                    summary = compaction.summary,
                    tokensBefore = compaction.tokensBefore,
                ).toAgentMessage()

                // Kept entries from firstKeptEntryId up to compaction (excluding earlier system messages already replayed)
                val keptStartIdx = branch.indexOfFirst { it.id == compaction.firstKeptEntryId }
                if (keptStartIdx in 0 until lastCompactionIdx) {
                    for (i in keptStartIdx until lastCompactionIdx) {
                        val entry = branch[i]
                        if (entry is SessionMessageEntry && entry.message.role == "system") continue
                        appendEntryMessages(entry)
                    }
                }
                // Any assistant message emitted above predates the compaction boundary.
                minValidUsageMsgIdx = messages.size
                // Entries after compaction
                for (i in (lastCompactionIdx + 1) until branch.size) {
                    appendEntryMessages(branch[i])
                    if (i == lastContextEditIdx) {
                        minValidUsageMsgIdx = messages.size
                    }
                }
            } else {
                for (i in branch.indices) {
                    appendEntryMessages(branch[i])
                    if (i == lastContextEditIdx) {
                        minValidUsageMsgIdx = messages.size
                    }
                }
            }

            return SessionContext(
                messages = messages,
                thinkingLevel = thinkingLevel,
                model = model,
                hasThinkingLevelChange = hasThinkingLevelChange,
                minValidUsageMessageIndex = minValidUsageMsgIdx,
            )
        }

        private fun replaceMessageContent(
            msg: AgentMessage,
            newContent: List<dev.pik.ai.model.ContentBlock>,
        ): AgentMessage = when (val llm = msg.asLlmOrNull()) {
            is UserMessage -> llm.copy(content = newContent).toAgentMessage()
            is AssistantMessage -> llm.copy(content = newContent).toAgentMessage()
            is ToolResultMessage -> llm.copy(content = newContent).toAgentMessage()
            else -> msg
        }
    }
}

@Serializable
private data class PersistedSessionIndex(
    val version: Int = 1,
    val entries: List<PersistedSessionIndexEntry> = emptyList(),
)

@Serializable
private data class PersistedSessionIndexEntry(
    val fileName: String,
    val size: Long,
    val modifiedMs: Long,
    val stampIdentity: String? = null,
    val stableIdentity: String? = null,
    val tailFingerprint: Long? = null,
    val tailVerifyLen: Int = 0,
    val endsWithNewline: Boolean = false,
    val id: String,
    val cwd: String,
    val name: String? = null,
    val parentSessionPath: String? = null,
    val createdMs: Long,
    val messageCount: Int,
    val firstMessage: String,
)
