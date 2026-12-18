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
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.contentText
import dev.pi.ai.util.createPiLock
import dev.pi.ai.util.currentTimeMillis
import dev.pi.ai.util.formatIsoUtc
import dev.pi.ai.util.getCurrentSystemMessage
import dev.pi.ai.util.shortHexId
import dev.pi.ai.util.uuidv7
import dev.pi.coding.messages.BranchSummaryMessage
import dev.pi.coding.messages.CompactionSummaryMessage
import dev.pi.coding.messages.CustomAppMessage
import dev.pi.coding.platform.FileStamp
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.needsLineSeparator
import dev.pi.coding.platform.positionedFiles
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.userHomeDir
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
    private val lock: PiLock = createPiLock()
    private var header: SessionHeader? = null
    private val entries = mutableListOf<SessionEntry>()
    private val byId = LinkedHashMap<String, SessionEntry>()
    private val labelsById = LinkedHashMap<String, Pair<String, String>>() // targetId -> (label, timestamp)
    private var leafId: String? = null
    private var flushedToDisk: Boolean = false
    private var dirtyOnDisk: Boolean = false
    private var separateFirstAppend = false
    private val opaqueLines = mutableMapOf<Int, MutableList<String>>()
    private var hasAssistantEntry: Boolean = false
    private var cachedSessionName: String? = null

    public fun getCwd(): String = cwd
    public fun getSessionDir(): String = sessionDir
    public fun getSessionFile(): String? = lock.withLock { sessionFile }
    public fun getHeader(): SessionHeader? = lock.withLock { header }
    public fun getSessionId(): String = lock.withLock { header?.id ?: "" }
    public fun getLeafId(): String? = lock.withLock { leafId }
    public fun getEntries(): List<SessionEntry> = lock.withLock { entries.toList() }
    public fun getEntry(id: String): SessionEntry? = lock.withLock { byId[id] }
    public fun getLabel(id: String): String? = lock.withLock { labelsById[id]?.first }

    public fun getSessionName(): String? = lock.withLock { cachedSessionName }

    public fun newSession(id: String = uuidv7(), parentSession: String? = null): String? = lock.withLock {
        if (dirtyOnDisk) rewriteFile()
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
        entries.clear()
        byId.clear()
        labelsById.clear()
        leafId = null
        flushedToDisk = false
        dirtyOnDisk = false
        hasAssistantEntry = false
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
        content: List<dev.pi.ai.model.ContentBlock>,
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
        require(targetId in byId) { "Target entry $targetId not found" }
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
        require(targetId in byId) { "Target entry $targetId not found" }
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
            require(entryId in byId) { "Entry $entryId not found" }
        }
        leafId = entryId
    }

    /** Create a new branched session file containing entries from root up to [leafEntryId]. */
    public fun createBranchedSession(leafEntryId: String): SessionManager = lock.withLock {
        val path = getBranch(leafEntryId)
        val child = SessionManager(cwd, sessionDir, null, persist, fs)
        child.newSession(parentSession = sessionFile)
        for (entry in path) {
            child.entries += entry
            child.byId[entry.id] = entry
            if (entry is LabelEntry) {
                if (entry.label != null) child.labelsById[entry.targetId] = entry.label to entry.timestamp
                else child.labelsById.remove(entry.targetId)
            } else if (entry is SessionInfoEntry) {
                child.cachedSessionName = entry.name
            } else if (entry is SessionMessageEntry && entry.message.role == "assistant") {
                child.hasAssistantEntry = true
            }
            child.leafId = entry.id
        }
        if (persist && child.entries.isNotEmpty()) {
            child.rewriteFile()
        }
        child
    }

    /** Walk parent pointers from [fromId] (default: current leaf) back to root, returning root-to-leaf order. */
    public fun getBranch(fromId: String? = leafId): List<SessionEntry> = lock.withLock {
        val result = ArrayDeque<SessionEntry>()
        var current = fromId?.let { byId[it] }
        val visited = HashSet<String>()
        while (current != null && visited.add(current.id)) {
            result.addFirst(current)
            current = current.parentId?.let { byId[it] }
        }
        result.toList()
    }

    /** Build a tree view of all entries in this session (iterative + cycle-safe). */
    public fun getTree(): List<SessionTreeNode> = lock.withLock {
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
        roots.mapNotNull { built[it.id] }
    }

    /** Reconstruct model-visible [SessionContext] from root to [targetLeafId]. */
    public fun buildSessionContext(targetLeafId: String? = leafId): SessionContext = lock.withLock {
        buildSessionContext(entries, targetLeafId, byId)
    }

    private fun appendEntry(entry: SessionEntry) {
        entries += entry
        byId[entry.id] = entry
        if (entry is SessionMessageEntry && entry.message.role == "assistant") {
            hasAssistantEntry = true
        } else if (entry is SessionInfoEntry) {
            cachedSessionName = entry.name
        }
        leafId = entry.id
        persistEntry(entry)
    }

    private fun persistEntry(entry: SessionEntry) {
        if (!persist) return
        val file = sessionFile ?: return
        if (!flushedToDisk) {
            // Defer creating file on disk until at least one assistant response or 2+ entries exist
            if (!hasAssistantEntry && entries.size < 2) {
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
            fs.appendText(file, separator + PiAiJson.encodeToString<FileEntry>(entry) + "\n")
            separateFirstAppend = false
            dirtyOnDisk = false
        }
    }

    /** Force-flush header and all entries to disk immediately when persistence is enabled and unflushed changes exist. */
    public fun flush() = lock.withLock {
        if (!persist) return@withLock
        if (flushedToDisk && !dirtyOnDisk) return@withLock
        rewriteFile()
    }

    internal fun flushPending() = lock.withLock {
        if (persist && (dirtyOnDisk || !flushedToDisk && entries.isNotEmpty())) rewriteFile()
    }

    private fun rewriteFile() {
        val file = sessionFile ?: return
        val hdr = header ?: return
        val sb = StringBuilder()
        sb.appendLine(PiAiJson.encodeToString<FileEntry>(hdr))
        for (index in 0..entries.size) {
            opaqueLines[index]?.forEach { sb.appendLine(it) }
            if (index < entries.size) sb.appendLine(PiAiJson.encodeToString<FileEntry>(entries[index]))
        }
        fs.writePrivateText(file, sb.toString())
        separateFirstAppend = false
        flushedToDisk = true
        dirtyOnDisk = false
    }

    private fun loadFromFile(path: String) {
        entries.clear()
        byId.clear()
        labelsById.clear()
        leafId = null
        header = null
        hasAssistantEntry = false
        cachedSessionName = null

        var needsVersionUpgrade = false
        fs.forEachLine(path) { raw ->
            val line = if (header == null) raw.removePrefix("\uFEFF") else raw
            if (line.isBlank()) return@forEachLine true
            if (header == null) {
                val first = requireNotNull(decodeHeader(line)) { "Invalid or unsupported session header: $path" }
                needsVersionUpgrade = first.version < CURRENT_SESSION_VERSION
                header = first.copy(version = CURRENT_SESSION_VERSION)
                return@forEachLine true
            }
            val parsed = runCatching { PiAiJson.decodeFromString(FileEntry.serializer(), line) }.getOrNull()
                ?: migrateLegacyEntryLine(line, defaultParentId = leafId) { nextId() }
                    ?.also { needsVersionUpgrade = true }
            when (parsed) {
                null -> {
                    // Keep unknown JSON verbatim. A torn write is isolated as a valid JSON
                    // record so independent JSONL readers can still read subsequent entries.
                    val preserved = if (runCatching { PiAiJson.parseToJsonElement(line) }.isSuccess) {
                        line
                    } else {
                        needsVersionUpgrade = true
                        JsonObject(mapOf("type" to JsonPrimitive("unparsed"), "raw" to JsonPrimitive(line))).toString()
                    }
                    opaqueLines.getOrPut(entries.size) { mutableListOf() }.add(preserved)
                }
                is SessionHeader -> throw IllegalArgumentException("Duplicate session header: $path")
                is SessionEntry -> {
                    entries += parsed
                    byId[parsed.id] = parsed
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
     * Transparently upgrades v1/v2 session JSONL lines (missing `id`/`parentId`, legacy `hookMessage`
     * entries) into v3 [FileEntry] records.
     */
    private fun migrateLegacyEntryLine(
        line: String,
        defaultParentId: String?,
        allocateId: () -> String,
    ): FileEntry? {
        val obj = runCatching { PiAiJson.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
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
            PiAiJson.decodeFromJsonElement(FileEntry.serializer(), JsonObject(migratedMap))
        }.getOrNull()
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

        private fun decodeHeader(line: String): SessionHeader? = runCatching {
            PiAiJson.decodeFromString(FileEntry.serializer(), line.removePrefix("\uFEFF")) as? SessionHeader
        }.getOrNull()?.takeIf {
            it.id.isNotBlank() && it.timestamp.isNotBlank() && it.version in 1..CURRENT_SESSION_VERSION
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
                    .map { it to runCatching { fs.lastModifiedMs(it.path) }.getOrDefault(0L) }
                    .sortedByDescending { it.second }
                for ((cand, _) in candidates) {
                    val firstLine = runCatching {
                        fs.readFirstLine(cand.path, skipBlank = true)
                    }.getOrNull() ?: continue
                    if (decodeHeader(firstLine) == null) continue
                    try {
                        return open(cand.path, cwd, dir, fs)
                    } catch (_: IllegalArgumentException) {
                        // A malformed log must not prevent resuming the next valid candidate.
                    }
                }
            }
            return create(cwd, dir, fs)
        }

        private class CachedSessionInfo(val stamp: FileStamp, val info: SessionInfo) {
            val characters: Int get() = info.path.length + info.id.length + info.cwd.length +
                info.firstMessage.length + (info.name?.length ?: 0) + (info.parentSessionPath?.length ?: 0)
        }

        private val sessionInfoCacheLock: PiLock = createPiLock()
        private val defaultFsSessionInfoCache = LinkedHashMap<String, CachedSessionInfo>()
        private const val MAX_SESSION_INFO_CACHE = 512
        // A stable snapshot of one large directory prevents sequential scans from evicting
        // the very next lookup. Bound both the entry count and retained preview text.
        private var lastDirectoryIndex: Map<String, CachedSessionInfo> = emptyMap()
        private const val MAX_INDEX_ENTRIES = 8192
        private const val MAX_INDEX_CHARS = 4 * 1024 * 1024

        internal fun clearSessionInfoCacheForTesting() {
            sessionInfoCacheLock.withLock {
                defaultFsSessionInfoCache.clear()
                lastDirectoryIndex = emptyMap()
            }
        }

        internal fun sessionInfoCacheSizeForTesting(): Int =
            sessionInfoCacheLock.withLock { defaultFsSessionInfoCache.size }

        public fun list(sessionDir: String, fs: FileSystem = defaultFileSystem()): List<SessionInfo> {
            if (!fs.exists(sessionDir) || !fs.isDirectory(sessionDir)) return emptyList()
            val files = fs.listDir(sessionDir).filter { !it.isDirectory && it.name.endsWith(".jsonl") }
            val source = if (fs === defaultFileSystem()) fs.positionedFiles() else null
            if (source == null) {
                return files.mapNotNull { readSessionInfo(it.path, fs) }.sortedByDescending { it.modifiedMs }
            }

            val previous = sessionInfoCacheLock.withLock { lastDirectoryIndex }
            val next = if (files.size > MAX_SESSION_INFO_CACHE) HashMap<String, CachedSessionInfo>() else null
            var budget = MAX_INDEX_CHARS
            val results = ArrayList<SessionInfo>(files.size)
            for (entry in files) {
                val path = entry.path
                val stamp = runCatching { source.stamp(path) }.getOrNull()
                if (stamp == null || stamp.size < 0 || stamp.modifiedMs < 0) {
                    readSessionInfo(path, fs)?.let(results::add)
                    continue
                }
                val cached = previous[path]?.takeIf { it.stamp == stamp } ?: sessionInfoCacheLock.withLock {
                    defaultFsSessionInfoCache.remove(path)?.takeIf { it.stamp == stamp }?.also {
                        defaultFsSessionInfoCache[path] = it
                    }
                }
                val record = if (cached != null) cached else {
                    val info = readSessionInfo(path, fs, stamp.modifiedMs) ?: continue
                    CachedSessionInfo(stamp, info)
                }
                results.add(record.info)
                val cost = record.characters
                if (cached == null && cost <= MAX_INDEX_CHARS / MAX_SESSION_INFO_CACHE) {
                    sessionInfoCacheLock.withLock {
                        defaultFsSessionInfoCache.remove(path)
                        if (defaultFsSessionInfoCache.size >= MAX_SESSION_INFO_CACHE) {
                            defaultFsSessionInfoCache.remove(defaultFsSessionInfoCache.keys.first())
                        }
                        defaultFsSessionInfoCache[path] = record
                    }
                }
                if (next != null && next.size < MAX_INDEX_ENTRIES && cost <= budget) {
                    next[path] = record
                    budget -= cost
                }
            }
            if (next != null) sessionInfoCacheLock.withLock { lastDirectoryIndex = next }
            return results.sortedByDescending { it.modifiedMs }
        }

        private fun readSessionInfo(path: String, fs: FileSystem, statMod: Long = -1L): SessionInfo? {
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
                    val typeTag = extractJsonStringField(line, "type")
                    when (typeTag) {
                        "session" -> {
                            header = null
                            return@forEachLine false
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
                    }
                    true
                }
            }.isSuccess
            val hdr = if (ok) header else null
            val result = if (hdr == null) {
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
            return result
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
