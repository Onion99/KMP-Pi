package pi.session

import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.time.DateTimeException
import java.time.Instant
import kotlin.text.CharacterCodingException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.ModelId
import pi.ai.StopReason
import pi.ai.hasValidJsonLiterals
import pi.session.SessionLogException.Code
import pi.session.SessionRecord.Kind

class PiSessionImportException(val source: Path, val line: Long, val reason: String) :
    Exception("Cannot import '$source' at line $line. $reason")

/** Converts a Pi JSONL v3 transcript into a new KMP log and returns the published path. */
suspend fun importPiSessionV3(source: Path, target: Path, workspaceId: String): Path = withContext(Dispatchers.IO) {
    val inputPath = source.toAbsolutePath()
    val outputPath = target.toAbsolutePath()
    try {
        if (!Files.readAttributes(inputPath, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
            throw PiSessionImportException(inputPath, 1, "The source must be a regular file.")
        }
        val name = outputPath.fileName
        if (name == null || name.toString() in setOf(".", "..")) {
            throw SessionLogException(Code.INVALID_RECORD, "The import target path must name a new file.")
        }
        val directory = outputPath.parent.toRealPath()
        val destination = directory.resolve(name)
        if (Files.exists(destination, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(destination.toString())

        val staged = Files.createTempFile(directory, ".kmp-pi-import-", ".tmp")
        try {
            Files.newInputStream(inputPath, READ, NOFOLLOW_LINKS).use { input ->
                FileChannel.open(staged, WRITE, NOFOLLOW_LINKS).use { channel ->
                    val lines = SessionLineReader(input::read) { ensureActive() }
                    val output = Channels.newOutputStream(channel).buffered()
                    PiV3Reader(inputPath, lines).convert(workspaceId, output::write)
                    output.flush()
                    channel.force(true)
                }
            }
            ensureActive()
            // Publish the synced file in one operation that fails if the target already exists.
            Files.createLink(destination, staged)
        } finally {
            Files.deleteIfExists(staged)
        }
    } catch (exists: FileAlreadyExistsException) {
        throw SessionLogException(Code.ALREADY_EXISTS, "The import target '$outputPath' already exists.", exists)
    } catch (missing: NoSuchFileException) {
        throw SessionLogException(Code.NOT_FOUND, "The Pi source '$inputPath' or target directory does not exist.", missing)
    } catch (failed: IOException) {
        throw SessionLogException(Code.IO, "Could not read '$inputPath' or publish the session at '$outputPath'.", failed)
    } catch (unsupported: UnsupportedOperationException) {
        throw SessionLogException(Code.IO, "The filesystem does not support publishing '$outputPath' with a hard link.", unsupported)
    } catch (denied: SecurityException) {
        throw SessionLogException(Code.IO, "Could not access '$inputPath' or '$outputPath'.", denied)
    }
}

private class PiV3Reader(private val source: Path, private val lines: SessionLineReader) {
    fun convert(workspaceId: String, write: (ByteArray) -> Unit) {
        val first = nextLine() ?: throw PiSessionImportException(source, 1, "The Pi session header is missing.")
        val header = checked {
            val record = first.piObject()
            if (record["type"] != JsonPrimitive("session") || record["version"] != JsonPrimitive(3)) {
                invalidPiRecord("Expected a Pi JSONL v3 session header.")
            }
            record.nonBlankPiString("cwd")
            SessionRecord.Header(SessionRecord.SCHEMA_VERSION, record.nonBlankPiString("id"), workspaceId, record.timestampMs())
        }
        headerProblem(header)?.let { throw SessionLogException(Code.INVALID_RECORD, it) }
        write(encoded(header))

        val state = SessionState(header)
        // For an omitted Pi entry, retain the closest materialized ancestor, including a possible null root.
        val mappedIds = mutableMapOf<String, ImportedEntry>()
        var lastLeaf: String? = null

        fun commit(record: SessionRecord) {
            state.problemWith(record)?.let(::fail)
            write(encoded(record))
            state.apply(record)
        }

        fun select(leafId: String?) {
            if (state.position.leafId != leafId) commit(SessionRecord.SetLeaf(state.position.seq + 1, leafId))
        }

        while (true) {
            val line = nextLine() ?: break
            if (line.isBlank()) continue
            checked {
                val record = line.piObject()
                val id = record.nonBlankPiString("id")
                if (id in mappedIds) invalidPiRecord("The entry ID already exists.")
                val sourceParentId = record.piParentId()
                val parent = sourceParentId?.let { parent ->
                    if (parent !in mappedIds) invalidPiRecord("The parent ID does not identify an earlier entry.")
                    mappedIds.getValue(parent)
                }
                val parentId = parent?.leafId
                var systemPrompt = parent?.systemPrompt
                val timestamp = record.timestampMs()
                val type = record.piString("type")
                if (type == "model_change") {
                    select(parentId)
                    commit(SessionRecord.Entry(
                        seq = state.position.seq + 1,
                        id = id,
                        parentId = state.position.leafId,
                        timestampMs = timestamp,
                        kind = Kind.MODEL_CHANGE,
                        payload = Message.User(""),
                        modelChange = ModelId(record.nonBlankPiString("provider"), record.nonBlankPiString("modelId")),
                    ))
                    lastLeaf = id
                    mappedIds[id] = ImportedEntry(id, systemPrompt, sourceParentId)
                    return@checked
                }
                if (type == "context_edit") {
                    val targetId = record.nonBlankPiString("targetId")
                    if (mappedIds[targetId]?.leafId != targetId) invalidPiRecord("The context edit target must be a materialized entry.")
                    val replacement = record["replacement"] ?: invalidPiRecord("Expected 'replacement'.")
                    val text = if (replacement == JsonNull) "" else {
                        val body = replacement as? JsonObject ?: invalidPiRecord("Expected a replacement object or null.")
                        body.textContent()
                    }
                    select(parentId)
                    commit(SessionRecord.Entry(
                        seq = state.position.seq + 1,
                        id = id,
                        parentId = state.position.leafId,
                        timestampMs = timestamp,
                        kind = Kind.CONTEXT_EDIT,
                        payload = Message.User(text),
                        contextEdit = ContextEditMetadata(targetId, omit = replacement == JsonNull),
                    ))
                    lastLeaf = id
                    mappedIds[id] = ImportedEntry(id, systemPrompt, sourceParentId)
                    return@checked
                }
                if (type == "custom_message") {
                    select(parentId)
                    commit(SessionRecord.Entry(
                        seq = state.position.seq + 1,
                        id = id,
                        parentId = state.position.leafId,
                        timestampMs = timestamp,
                        kind = Kind.CUSTOM_MESSAGE,
                        // Upstream treats missing/null content as an empty array, still visible to the model.
                        payload = Message.User(if (record["content"] == null || record["content"] == JsonNull) "" else record.textContent()),
                        customMessage = CustomMessageMetadata(
                            record.nonBlankPiString("customType"), record.piBoolean("display"), record["details"],
                        ),
                    ))
                    lastLeaf = id
                    mappedIds[id] = ImportedEntry(id, systemPrompt, sourceParentId)
                    return@checked
                }
                if (type == "branch_summary") {
                    select(parentId)
                    commit(SessionRecord.Entry(
                        seq = state.position.seq + 1,
                        id = id,
                        parentId = state.position.leafId,
                        timestampMs = timestamp,
                        kind = Kind.BRANCH_SUMMARY,
                        payload = Message.User(record.nonBlankPiString("summary")),
                        // Origin is attribution, not a parent or a requirement to include the abandoned path.
                        branchSummary = BranchSummaryMetadata(record.nonBlankPiString("fromId")),
                    ))
                    lastLeaf = id
                    mappedIds[id] = ImportedEntry(id, systemPrompt, sourceParentId)
                    return@checked
                }
                if (type == "compaction") {
                    // Pi stores a complete checkpoint here, rather than a patch on the preceding prompt.
                    systemPrompt = record["systemMessage"]?.let { value ->
                        val body = value as? JsonObject ?: invalidPiRecord("Expected a systemMessage object.")
                        if (body.piString("role") != "system") invalidPiRecord("Expected a systemMessage with the system role.")
                        body.toPiSystemPrompt(null) ?: PiSystemPrompt(emptyList(), emptyMap())
                    }
                    val cut = importedCut(record.nonBlankPiString("firstKeptEntryId"), id, sourceParentId, mappedIds)
                    val tokens = record.nonNegativePiLong("tokensBefore") ?: invalidPiRecord("Expected 'tokensBefore'.")
                    select(parentId)
                    commit(SessionRecord.Entry(
                        seq = state.position.seq + 1,
                        id = id,
                        parentId = state.position.leafId,
                        timestampMs = timestamp,
                        kind = Kind.COMPACTION,
                        payload = Message.User(record.nonBlankPiString("summary")),
                        compaction = CompactionMetadata(
                            firstKeptEntryId = cut,
                            tokensBefore = tokens,
                            source = CompactionSource.PI_V3,
                            systemPrompt = systemPrompt?.render(),
                        ),
                    ))
                    lastLeaf = id
                    mappedIds[id] = ImportedEntry(id, systemPrompt, sourceParentId)
                    return@checked
                }
                val message = when (type) {
                    "message" -> {
                        val body = record["message"] as? JsonObject ?: invalidPiRecord("Expected a message object.")
                        if (body.piString("role") == "system") {
                            val previous = systemPrompt
                            systemPrompt = body.toPiSystemPrompt(systemPrompt)
                            if (systemPrompt === previous) null else checkNotNull(systemPrompt).render()
                        } else {
                            body.toPiMessage()
                        }
                    }
                    in metadataTypes -> null
                    else -> invalidPiRecord("Unsupported Pi entry type ${JsonPrimitive(type)}.")
                }
                lastLeaf = if (message == null) parentId else {
                    select(parentId)
                    commit(state.entryFor(id, timestamp, message))
                    id
                }
                mappedIds[id] = ImportedEntry(lastLeaf, systemPrompt, sourceParentId)
            }
        }
        select(lastLeaf)
    }

    private fun nextLine(): String? = try {
        lines.nextLine(acceptUnterminatedLine = true)
    } catch (_: CharacterCodingException) {
        fail("Invalid UTF-8 in the Pi log.")
    }

    private inline fun <T> checked(read: () -> T): T = try {
        read()
    } catch (invalid: InvalidPiRecord) {
        fail(invalid.message.orEmpty())
    }

    private fun encoded(record: SessionRecord): ByteArray = try {
        encodeLine(record)
    } catch (invalid: SessionLogException) {
        fail(invalid.message.orEmpty())
    }

    private fun fail(reason: String): Nothing = throw PiSessionImportException(source, lines.lineNumber, reason)

    private fun importedCut(
        sourceCut: String,
        id: String,
        parentId: String?,
        mappedIds: Map<String, ImportedEntry>,
    ): String {
        if (sourceCut == id) return id
        var ancestorId = parentId
        var firstMaterialized = id
        while (ancestorId != null) {
            val ancestor = mappedIds.getValue(ancestorId)
            if (ancestor.leafId == ancestorId) firstMaterialized = ancestorId
            if (ancestorId == sourceCut) return firstMaterialized
            ancestorId = ancestor.parentId
        }
        invalidPiRecord("The firstKeptEntryId must identify an ancestor or the compaction itself.")
    }

    private data class ImportedEntry(val leafId: String?, val systemPrompt: PiSystemPrompt?, val parentId: String?)

    private companion object {
        // Thinking level and tool declarations are not materialized; next-request configuration stays host-owned.
        val metadataTypes = setOf("label", "session_info", "custom", "usage", "thinking_level_change")
    }
}

private fun SessionState.entryFor(id: String, timestampMs: Long, message: Message): SessionRecord.Entry {
    val kind = when {
        message is Message.System -> Kind.SYSTEM_CHECKPOINT
        message is Message.ToolResult -> Kind.TOOL_RESULT
        message is Message.Assistant && (message.stopReason == StopReason.Stop || message.stopReason == StopReason.ToolUse) &&
            message.content.any { it is ContentBlock.ToolCall } -> Kind.TOOL_INTENT
        else -> Kind.MESSAGE
    }
    return SessionRecord.Entry(
        seq = position.seq + 1,
        id = id,
        parentId = position.leafId,
        timestampMs = timestampMs,
        kind = kind,
        payload = message,
        intentId = if (kind == Kind.TOOL_RESULT) activeToolIntentId else null,
    )
}

private fun String.piObject(): JsonObject {
    val parsed = try {
        Json.parseToJsonElement(this) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }
    if (parsed == null || !parsed.hasValidJsonLiterals()) invalidPiRecord("Expected a valid JSON object.")
    return parsed
}

private fun JsonObject.timestampMs(): Long = try {
    Instant.parse(piString("timestamp")).toEpochMilli()
} catch (_: DateTimeException) {
    invalidPiRecord("Expected an ISO 8601 timestamp.")
} catch (_: ArithmeticException) {
    invalidPiRecord("The timestamp is outside the millisecond range.")
}

private fun JsonObject.piParentId(): String? = if (this["parentId"] == JsonNull) null else nonBlankPiString("parentId")
