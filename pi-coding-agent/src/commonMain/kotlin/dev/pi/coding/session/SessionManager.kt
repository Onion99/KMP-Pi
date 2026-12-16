package dev.pi.coding.session

import dev.pi.agent.AgentMessage
import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asLlmOrNull
import dev.pi.agent.asUserOrNull
import dev.pi.agent.toAgentMessage
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.SystemMessage
import dev.pi.ai.model.ToolResultMessage
import dev.pi.ai.model.Usage
import dev.pi.ai.model.UserMessage
import dev.pi.ai.util.contentText
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.formatIsoUtc
import dev.pi.ai.util.getCurrentSystemMessage
import dev.pi.ai.util.shortHexId
import dev.pi.ai.util.uuidv7
import dev.pi.coding.messages.BranchSummaryMessage
import dev.pi.coding.messages.CompactionSummaryMessage
import dev.pi.coding.messages.CustomAppMessage
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement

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
    private var header: SessionHeader? = null
    private val entries = mutableListOf<SessionEntry>()
    private val byId = LinkedHashMap<String, SessionEntry>()
    private val labelsById = LinkedHashMap<String, Pair<String, String>>() // targetId -> (label, timestamp)
    private var leafId: String? = null
    private var flushedToDisk: Boolean = false

    public fun getCwd(): String = cwd
    public fun getSessionDir(): String = sessionDir
    public fun getSessionFile(): String? = sessionFile
    public fun getHeader(): SessionHeader? = header
    public fun getSessionId(): String = header?.id ?: ""
    public fun getLeafId(): String? = leafId
    public fun getEntries(): List<SessionEntry> = entries.toList()
    public fun getEntry(id: String): SessionEntry? = byId[id]
    public fun getLabel(id: String): String? = labelsById[id]?.first

    public fun getSessionName(): String? =
        entries.filterIsInstance<SessionInfoEntry>().lastOrNull()?.name

    public fun newSession(id: String = uuidv7(), parentSession: String? = null): String? {
        val now = currentTimeMillis()
        val iso = formatIsoUtc(now)
        header = SessionHeader(
            version = CURRENT_SESSION_VERSION,
            id = id,
            timestamp = iso,
            cwd = cwd,
            parentSession = parentSession,
        )
        entries.clear()
        byId.clear()
        labelsById.clear()
        leafId = null
        flushedToDisk = false

        if (persist) {
            val safeTs = iso.replace(":", "-").replace(".", "-")
            sessionFile = fs.resolve(sessionDir, "${safeTs}_$id.jsonl")
        } else {
            sessionFile = null
        }
        return sessionFile
    }

    public fun appendMessage(message: AgentMessage): String {
        val entry = SessionMessageEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            message = message,
        )
        appendEntry(entry)
        return entry.id
    }

    public fun appendModelChange(provider: String, modelId: String): String {
        val entry = ModelChangeEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            provider = provider,
            modelId = modelId,
        )
        appendEntry(entry)
        return entry.id
    }

    public fun appendThinkingLevelChange(thinkingLevel: String): String {
        val entry = ThinkingLevelChangeEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            thinkingLevel = thinkingLevel,
        )
        appendEntry(entry)
        return entry.id
    }

    public fun appendUsage(kind: String, provider: String, model: String, usage: Usage, note: String? = null): String {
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
        return entry.id
    }

    public fun appendCompaction(
        summary: String,
        firstKeptEntryId: String,
        tokensBefore: Long,
        details: JsonElement? = null,
        usage: Usage? = null,
        fromHook: Boolean? = null,
        systemMessage: SystemMessage? = null,
    ): String {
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
        return entry.id
    }

    public fun appendBranchSummary(
        fromId: String,
        summary: String,
        details: JsonElement? = null,
        usage: Usage? = null,
        fromHook: Boolean? = null,
    ): String {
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
        return entry.id
    }

    public fun appendCustomEntry(customType: String, data: JsonElement? = null): String {
        val entry = CustomEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            customType = customType,
            data = data,
        )
        appendEntry(entry)
        return entry.id
    }

    public fun appendCustomMessageEntry(
        customType: String,
        content: List<dev.pi.ai.model.ContentBlock>,
        display: Boolean = true,
        details: JsonElement? = null,
    ): String {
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
        return entry.id
    }

    public fun appendLabel(targetId: String, label: String?): String {
        require(targetId in byId) { "Target entry $targetId not found" }
        val ts = formatIsoUtc(currentTimeMillis())
        val entry = LabelEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = ts,
            targetId = targetId,
            label = label,
        )
        appendEntry(entry)
        if (label != null) labelsById[targetId] = label to ts else labelsById.remove(targetId)
        return entry.id
    }

    public fun appendSessionInfo(name: String): String {
        val entry = SessionInfoEntry(
            id = nextId(),
            parentId = leafId,
            timestamp = formatIsoUtc(currentTimeMillis()),
            name = name.trim(),
        )
        appendEntry(entry)
        return entry.id
    }

    /** Move the active leaf pointer to [entryId] so subsequent appends branch from there. */
    public fun branch(entryId: String?) {
        if (entryId != null) {
            require(entryId in byId) { "Entry $entryId not found" }
        }
        leafId = entryId
    }

    /** Create a new branched session file containing entries from root up to [leafEntryId]. */
    public fun createBranchedSession(leafEntryId: String): SessionManager {
        val path = getBranch(leafEntryId)
        val child = SessionManager(cwd, sessionDir, null, persist, fs)
        child.newSession(parentSession = sessionFile)
        for (entry in path) {
            child.entries += entry
            child.byId[entry.id] = entry
            if (entry is LabelEntry) {
                if (entry.label != null) child.labelsById[entry.targetId] = entry.label to entry.timestamp
                else child.labelsById.remove(entry.targetId)
            }
            child.leafId = entry.id
        }
        if (persist && child.entries.isNotEmpty()) {
            child.rewriteFile()
        }
        return child
    }

    /** Walk parent pointers from [fromId] (default: current leaf) back to root, returning root-to-leaf order. */
    public fun getBranch(fromId: String? = leafId): List<SessionEntry> {
        val result = ArrayDeque<SessionEntry>()
        var current = fromId?.let { byId[it] }
        val visited = HashSet<String>()
        while (current != null && visited.add(current.id)) {
            result.addFirst(current)
            current = current.parentId?.let { byId[it] }
        }
        return result.toList()
    }

    /** Build a tree view of all entries in this session (iterative + cycle-safe). */
    public fun getTree(): List<SessionTreeNode> {
        val childrenMap = LinkedHashMap<String?, MutableList<SessionEntry>>()
        for (entry in entries) {
            childrenMap.getOrPut(entry.parentId) { mutableListOf() }.add(entry)
        }
        val roots = entries.filter { it.parentId == null || it.parentId !in byId }
        val visited = HashSet<String>(entries.size * 2)
        val built = HashMap<String, SessionTreeNode>(entries.size * 2)
        val stack = ArrayDeque<Pair<SessionEntry, Boolean>>()

        for (i in roots.lastIndex downTo 0) {
            val root = roots[i]
            if (visited.add(root.id)) {
                stack.addLast(root to false)
            }
        }
        while (stack.isNotEmpty()) {
            val (entry, expanded) = stack.removeLast()
            if (!expanded) {
                stack.addLast(entry to true)
                val kids = childrenMap[entry.id]
                if (kids != null) {
                    for (i in kids.lastIndex downTo 0) {
                        val child = kids[i]
                        if (visited.add(child.id)) {
                            stack.addLast(child to false)
                        }
                    }
                }
            } else {
                val lbl = labelsById[entry.id]
                val kidNodes = childrenMap[entry.id].orEmpty().mapNotNull { built[it.id] }
                built[entry.id] = SessionTreeNode(
                    entry = entry,
                    children = kidNodes,
                    label = lbl?.first,
                    labelTimestamp = lbl?.second,
                )
            }
        }
        return roots.mapNotNull { built[it.id] }
    }

    /** Reconstruct model-visible [SessionContext] from root to [targetLeafId]. */
    public fun buildSessionContext(targetLeafId: String? = leafId): SessionContext =
        buildSessionContext(entries, targetLeafId, byId)

    private fun appendEntry(entry: SessionEntry) {
        entries += entry
        byId[entry.id] = entry
        leafId = entry.id
        persistEntry(entry)
    }

    private fun persistEntry(entry: SessionEntry) {
        if (!persist) return
        val file = sessionFile ?: return
        if (!flushedToDisk) {
            val hasAssistant = entries.any { it is SessionMessageEntry && it.message.role == "assistant" }
            // Defer creating file on disk until at least one assistant response or explicit message exists
            if (!hasAssistant && entries.size < 2) return
            rewriteFile()
        } else {
            val line = PiAiJson.encodeToString<FileEntry>(entry) + "\n"
            fs.appendText(file, line)
        }
    }

    /** Force-flush header and all entries to disk immediately when persistence is enabled. */
    public fun flush() {
        if (!persist) return
        rewriteFile()
    }

    private fun rewriteFile() {
        val file = sessionFile ?: return
        val hdr = header ?: return
        val sb = StringBuilder()
        sb.appendLine(PiAiJson.encodeToString<FileEntry>(hdr))
        for (e in entries) {
            sb.appendLine(PiAiJson.encodeToString<FileEntry>(e))
        }
        fs.writeText(file, sb.toString())
        flushedToDisk = true
    }

    private fun loadFromFile(path: String) {
        entries.clear()
        byId.clear()
        labelsById.clear()
        leafId = null
        header = null

        fs.forEachLine(path) { line ->
            if (line.isBlank()) return@forEachLine true
            val parsed = runCatching { PiAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                ?: return@forEachLine true
            when (parsed) {
                is SessionHeader -> header = parsed
                is SessionEntry -> {
                    entries += parsed
                    byId[parsed.id] = parsed
                    if (parsed is LabelEntry) {
                        if (parsed.label != null) labelsById[parsed.targetId] = parsed.label to parsed.timestamp
                        else labelsById.remove(parsed.targetId)
                    }
                    leafId = parsed.id
                }
            }
            true
        }
        if (header == null) {
            header = SessionHeader(
                version = CURRENT_SESSION_VERSION,
                id = uuidv7(),
                timestamp = formatIsoUtc(currentTimeMillis()),
                cwd = cwd,
            )
        }
        flushedToDisk = true
    }

    private fun nextId(): String {
        var id = shortHexId(4)
        while (id in byId) {
            id = shortHexId(4)
        }
        return id
    }

    public companion object {
        public fun defaultSessionDir(cwd: String, fs: FileSystem = defaultFileSystem()): String {
            val safeCwd = "--" + cwd.replace('\\', '-').replace('/', '-').replace(':', '-').trim('-') + "--"
            return fs.resolve(userHomeDir(), ".pi/agent/sessions/$safeCwd")
        }

        public fun inMemory(cwd: String, fs: FileSystem = defaultFileSystem()): SessionManager =
            SessionManager(cwd, "", null, persist = false, fs = fs).apply { newSession() }

        public fun create(
            cwd: String,
            sessionDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
        ): SessionManager {
            val dir = sessionDir ?: defaultSessionDir(cwd, fs)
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

        public fun continueRecent(
            cwd: String,
            sessionDir: String? = null,
            fs: FileSystem = defaultFileSystem(),
        ): SessionManager {
            val dir = sessionDir ?: defaultSessionDir(cwd, fs)
            if (fs.exists(dir) && fs.isDirectory(dir)) {
                val candidates = fs.listDir(dir)
                    .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
                    .sortedByDescending { runCatching { fs.lastModifiedMs(it.path) }.getOrDefault(0L) }
                for (cand in candidates) {
                    val firstLine = runCatching {
                        fs.readFirstLine(cand.path, skipBlank = true)
                    }.getOrNull() ?: continue
                    val isHeader = runCatching {
                        PiAiJson.decodeFromString(FileEntry.serializer(), firstLine) is SessionHeader
                    }.getOrDefault(false)
                    if (isHeader) {
                        return open(cand.path, cwd, dir, fs)
                    }
                }
            }
            return create(cwd, dir, fs)
        }

        public fun list(sessionDir: String, fs: FileSystem = defaultFileSystem()): List<SessionInfo> {
            if (!fs.exists(sessionDir) || !fs.isDirectory(sessionDir)) return emptyList()
            return fs.listDir(sessionDir)
                .filter { !it.isDirectory && it.name.endsWith(".jsonl") }
                .mapNotNull { entry -> readSessionInfo(entry.path, fs) }
                .sortedByDescending { it.modifiedMs }
        }

        private fun readSessionInfo(path: String, fs: FileSystem): SessionInfo? {
            var header: SessionHeader? = null
            var name: String? = null
            var msgCount = 0
            var firstMsg = ""
            var sawNonBlank = false
            val ok = runCatching {
                fs.forEachLine(path) { line ->
                    if (line.isBlank()) return@forEachLine true
                    val isFirstLine = !sawNonBlank
                    sawNonBlank = true
                    val typeTag = extractJsonStringField(line, "type")
                    when (typeTag) {
                        "session" -> {
                            val parsed = runCatching { PiAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                            if (parsed is SessionHeader) header = parsed
                        }
                        "session_info" -> {
                            val parsed = runCatching { PiAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                            if (parsed is SessionInfoEntry) name = parsed.name
                        }
                        "message" -> {
                            msgCount++
                            if (firstMsg.isEmpty() && extractJsonStringField(line, "role") == "user") {
                                val parsed = runCatching { PiAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                                if (parsed is SessionMessageEntry && parsed.message.role == "user") {
                                    firstMsg = parsed.message.asUserOrNull()?.let { contentText(it.content) }.orEmpty()
                                }
                            }
                        }
                        null -> {
                            if (header == null) {
                                val parsed = runCatching { PiAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                                if (parsed is SessionHeader) header = parsed
                            }
                        }
                    }
                    // Valid Pi session JSONL always begins with SessionHeader; bail immediately on non-session files.
                    if (isFirstLine && header == null) return@forEachLine false
                    true
                }
            }.isSuccess
            if (!ok) return null
            val hdr = header ?: return null
            val mod = fs.lastModifiedMs(path)
            return SessionInfo(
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

        /**
         * Fast allocation-light scanner for simple top-level/shallow string fields like `"type":"message"`
         * in JSONL session lines, avoiding full deserialization of megabyte tool-result/image payloads.
         */
        private fun extractJsonStringField(line: String, key: String): String? {
            val needle = "\"$key\""
            var searchFrom = 0
            while (searchFrom < line.length) {
                val idx = line.indexOf(needle, searchFrom)
                if (idx < 0) return null
                var i = idx + needle.length
                while (i < line.length && line[i].isWhitespace()) i++
                if (i < line.length && line[i] == ':') {
                    i++
                    while (i < line.length && line[i].isWhitespace()) i++
                    if (i < line.length && line[i] == '"') {
                        val start = i + 1
                        var end = start
                        while (end < line.length) {
                            val ch = line[end]
                            if (ch == '\\') {
                                end += 2
                                continue
                            }
                            if (ch == '"') {
                                return line.substring(start, end)
                            }
                            end++
                        }
                        return null
                    }
                }
                searchFrom = idx + needle.length
            }
            return null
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
            var model: SessionModelRef? = null
            var lastCompactionIdx = -1
            val contextEdits = LinkedHashMap<String, ContextEditEntry>()

            branch.forEachIndexed { idx, entry ->
                when (entry) {
                    is ThinkingLevelChangeEntry -> thinkingLevel = entry.thinkingLevel
                    is ModelChangeEntry -> model = SessionModelRef(entry.provider, entry.modelId)
                    is SessionMessageEntry -> {
                        entry.message.asAssistantOrNull()?.let { asst ->
                            if (model == null) model = SessionModelRef(asst.provider, asst.model)
                        }
                    }
                    is CompactionEntry -> lastCompactionIdx = idx
                    is ContextEditEntry -> contextEdits[entry.targetId] = entry
                    else -> Unit
                }
            }

            val messages = mutableListOf<AgentMessage>()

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
                // Entries after compaction
                for (i in (lastCompactionIdx + 1) until branch.size) {
                    appendEntryMessages(branch[i])
                }
            } else {
                for (entry in branch) {
                    appendEntryMessages(entry)
                }
            }

            return SessionContext(
                messages = messages,
                thinkingLevel = thinkingLevel,
                model = model,
            )
        }

        private fun replaceMessageContent(
            msg: AgentMessage,
            newContent: List<dev.pi.ai.model.ContentBlock>,
        ): AgentMessage = when (val llm = msg.asLlmOrNull()) {
            is UserMessage -> llm.copy(content = newContent).toAgentMessage()
            is AssistantMessage -> llm.copy(content = newContent).toAgentMessage()
            is ToolResultMessage -> llm.copy(content = newContent).toAgentMessage()
            else -> msg
        }
    }
}
