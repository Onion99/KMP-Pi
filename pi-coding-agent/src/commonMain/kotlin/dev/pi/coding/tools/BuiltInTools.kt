package dev.pi.coding.tools

import dev.pi.agent.AgentTool
import dev.pi.agent.AgentToolResult
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.TextContent
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.PositionedFiles
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.ShellKind
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.directoryScanner
import dev.pi.coding.platform.isWindowsPlatform
import dev.pi.coding.platform.positionedFiles
import dev.pi.coding.platform.runNativeSearchBinary
import dev.pi.coding.platform.streamNativeSearchBinary
import dev.pi.coding.resources.DEFAULT_MAX_IMAGE_READ_BYTES
import dev.pi.coding.resources.ImageSniffResult
import dev.pi.coding.resources.LoadedAttachment
import dev.pi.coding.resources.loadMultimodalFile
import dev.pi.coding.resources.sniffImageFormat
import dev.pi.schema.schemaArray
import dev.pi.schema.schemaBoolean
import dev.pi.schema.schemaInteger
import dev.pi.schema.schemaObject
import dev.pi.schema.schemaString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.TimeSource

private val DEFAULT_IGNORED_DIRS = setOf(
    ".git",
    "node_modules",
    ".gradle",
    ".kotlin",
    "build",
    "target",
    "out",
    ".idea",
    ".next",
    "dist",
    ".venv",
    "venv",
    "__pycache__",
    ".cache",
)
private const val MAX_GREP_FILE_BYTES: Long = 10L * 1024L * 1024L
private const val MAX_READ_IMAGE_BYTES: Long = 10L * 1024L * 1024L
private const val GREP_STREAM_THRESHOLD_BYTES: Long = 256L * 1024L
private const val GREP_PARALLEL_BATCH_SIZE: Int = 64
private const val GREP_PARALLEL_WORKERS: Int = 8
private const val EDIT_LOCK_MAP_MAX_ENTRIES: Int = 128
private const val BASH_LIVE_UPDATE_INTERVAL_MS: Long = 50L

/**
 * Read tool: reads UTF-8 text files (with 1-indexed offset/limit and head truncation) or images as base64.
 */
public class ReadTool(
    private val cwd: String,
    private val fs: FileSystem,
) : AgentTool {
    private val lines = IndexedLineReader(fs)
    override val name: String = "read"
    override val label: String = "read"
    override val description: String =
        "Read the contents of a file. Supports text files and images (jpg, png, gif, webp). " +
            "For text files, output is truncated to $DEFAULT_MAX_LINES lines or ${DEFAULT_MAX_BYTES / 1024}KB. " +
            "Use offset and limit for large files."
    override val parameters: JsonObject = schemaObject {
        required("path", schemaString("Path to the file to read (relative or absolute)"))
        optional("offset", schemaInteger("Line number to start reading from (1-indexed)", minimum = 1))
        optional("limit", schemaInteger("Maximum number of lines to read", minimum = 1))
    }

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: path")
        val offset = params["offset"]?.jsonPrimitive?.intOrNull
        val limit = params["limit"]?.jsonPrimitive?.intOrNull

        val absPath = fs.resolve(cwd, rawPath)
        if (!fs.exists(absPath)) {
            throw IllegalArgumentException("File not found: $rawPath")
        }
        if (fs.isDirectory(absPath)) {
            throw IllegalArgumentException("Path is a directory, not a file: $rawPath")
        }

        val extMime = detectImageMimeType(absPath)
        val shouldCheckImage = if (extMime != null) {
            true
        } else if (offset == null && limit == null && '.' !in fs.fileName(absPath)) {
            val header = runCatching {
                val pos = fs.positionedFiles()
                if (pos != null) {
                    val buf = ByteArray(32)
                    var got = 0
                    pos.readChunks(absPath, 0L, buf) { n ->
                        got = n
                        false
                    }
                    if (got == buf.size) buf else buf.copyOf(got)
                } else {
                    val sz = runCatching { fs.fileSize(absPath) }.getOrDefault(-1L)
                    if (sz in 1L..DEFAULT_MAX_IMAGE_READ_BYTES) {
                        val all = fs.readBytes(absPath)
                        if (all.size <= 32) all else all.copyOf(32)
                    } else {
                        ByteArray(0)
                    }
                }
            }.getOrNull() ?: ByteArray(0)
            sniffImageFormat(header) is ImageSniffResult.Supported
        } else {
            false
        }
        if (shouldCheckImage) {
            when (val loaded = loadMultimodalFile(
                rawPath = absPath,
                cwd = cwd,
                fs = fs,
                maxImageReadBytes = DEFAULT_MAX_IMAGE_READ_BYTES,
                allowExtensionFallback = true,
            )) {
                is LoadedAttachment.Image -> {
                    val dimNote = if (loaded.width != null && loaded.height != null) {
                        val origNote = if (loaded.wasResized && loaded.originalWidth != null && loaded.originalHeight != null) {
                            ", resized from ${loaded.originalWidth}x${loaded.originalHeight}"
                        } else {
                            ""
                        }
                        " ${loaded.width}x${loaded.height}$origNote"
                    } else {
                        ""
                    }
                    return AgentToolResult(
                        content = listOf(
                            TextContent("Read image file [${loaded.imageContent.mimeType}]$dimNote (${formatSize(loaded.byteSize)})"),
                            loaded.imageContent,
                        ),
                        details = buildJsonObject {
                            put("mimeType", loaded.imageContent.mimeType)
                            put("bytes", loaded.byteSize)
                            loaded.width?.let { put("width", it) }
                            loaded.height?.let { put("height", it) }
                            if (loaded.wasResized) put("resized", true)
                        },
                    )
                }
                is LoadedAttachment.Unsupported -> throw IllegalArgumentException(loaded.reason)
                is LoadedAttachment.TextFile -> Unit
            }
        }

        val startIdx = ((offset ?: 1) - 1).coerceAtLeast(0)
        val requestedLimit = limit?.coerceAtLeast(1)
        val effectiveMaxLines = minOf(requestedLimit ?: DEFAULT_MAX_LINES, DEFAULT_MAX_LINES)
        val fileBytes = runCatching { fs.fileSize(absPath) }.getOrDefault(-1L)

        // Stream line-by-line with raw-byte offset skipping & single-line byte cap so huge
        // minified/single-line files or deep offsets never allocate unnecessary Strings or OOM.
        val collected = ArrayList<String>(minOf(effectiveMaxLines, 256))
        var outBytes = 0
        var firstLineExceedsLimit = false
        var hitByteLimit = false
        var hitDefaultLineLimit = false
        var hasMoreLines = false
        var stoppedEarly = false

        val linesEncountered = lines.readPage(
            path = absPath,
            skipLines = startIdx,
            maxLineBytes = DEFAULT_MAX_BYTES,
        ) { line, exceededLimit ->
            if (collected.size >= effectiveMaxLines) {
                hasMoreLines = true
                if (requestedLimit == null || requestedLimit > DEFAULT_MAX_LINES) {
                    hitDefaultLineLimit = true
                }
                stoppedEarly = true
                return@readPage false
            }
            if (exceededLimit) {
                if (collected.isEmpty()) {
                    firstLineExceedsLimit = true
                } else {
                    hitByteLimit = true
                    hasMoreLines = true
                }
                stoppedEarly = true
                return@readPage false
            }
            val lineByteLen = utf8ByteLength(line)
            val addBytes = if (collected.isEmpty()) lineByteLen else lineByteLen + 1
            if (collected.isEmpty() && lineByteLen > DEFAULT_MAX_BYTES) {
                firstLineExceedsLimit = true
                stoppedEarly = true
                return@readPage false
            }
            if (outBytes + addBytes > DEFAULT_MAX_BYTES) {
                hitByteLimit = true
                hasMoreLines = true
                stoppedEarly = true
                return@readPage false
            }
            collected.add(line)
            outBytes += addBytes
            true
        }

        val totalKnownLines = if (stoppedEarly) linesEncountered else linesEncountered.coerceAtLeast(1)
        if (!stoppedEarly && startIdx >= totalKnownLines && !(startIdx == 0 && linesEncountered == 0)) {
            throw IllegalArgumentException("Offset ${offset ?: 1} is beyond end of file ($totalKnownLines lines total)")
        }
        if (stoppedEarly && !firstLineExceedsLimit && collected.isEmpty()) {
            throw IllegalArgumentException("Offset ${offset ?: 1} is beyond end of file ($totalKnownLines lines total)")
        }

        val truncated = firstLineExceedsLimit || hitByteLimit || hitDefaultLineLimit
        val truncatedBy = when {
            firstLineExceedsLimit || hitByteLimit -> "bytes"
            hitDefaultLineLimit -> "lines"
            else -> null
        }
        val contentStr = if (firstLineExceedsLimit) "" else collected.joinToString("\n")
        val truncation = TruncationResult(
            content = contentStr,
            truncated = truncated,
            truncatedBy = truncatedBy,
            totalLines = if (stoppedEarly) collected.size else linesEncountered.coerceAtLeast(1),
            totalBytes = if (fileBytes in 0L..Int.MAX_VALUE.toLong()) fileBytes.toInt() else Int.MAX_VALUE,
            outputLines = collected.size,
            outputBytes = outBytes,
            lastLinePartial = false,
            firstLineExceedsLimit = firstLineExceedsLimit,
            maxLines = DEFAULT_MAX_LINES,
            maxBytes = DEFAULT_MAX_BYTES,
        )

        val outputText = buildString {
            if (firstLineExceedsLimit) {
                append(
                    "[Line ${startIdx + 1} exceeds ${formatSize(DEFAULT_MAX_BYTES)} limit. " +
                        "Use bash to inspect a slice of this line.]",
                )
            } else {
                append(contentStr)
                val startLineNum = startIdx + 1
                val endLineNum = startLineNum + collected.size - 1
                val nextOffset = endLineNum + 1
                if (truncated) {
                    val sizeHint = if (fileBytes >= 0L) " of ${formatSize(fileBytes)}" else ""
                    append(
                        "\n\n[Showing lines $startLineNum-$endLineNum " +
                            "(${formatSize(outBytes)}$sizeHint). Use offset=$nextOffset to continue.]",
                    )
                } else if (hasMoreLines) {
                    val sizeHint = if (fileBytes >= 0L) " (${formatSize(fileBytes)} total)" else ""
                    append("\n\n[More lines remain in file$sizeHint. Use offset=$nextOffset to continue.]")
                }
            }
        }

        return AgentToolResult(
            content = listOf(TextContent(outputText)),
            details = buildJsonObject {
                put("truncation", PiAiJson.encodeToJsonElement(TruncationResult.serializer(), truncation))
            },
        )
    }

    private fun detectImageMimeType(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        else -> null
    }
}

/**
 * Shared per-file coroutine [Mutex] registry so concurrent [WriteTool] and [EditTool] calls
 * targeting the same path serialize cleanly instead of racing on read-modify-write.
 * Reference-counted waiter tracking guarantees a lock with active waiters is never evicted.
 */
public class FileLockRegistry(
    private val maxEntries: Int = EDIT_LOCK_MAP_MAX_ENTRIES,
    private val caseInsensitivePaths: Boolean = isWindowsPlatform(),
) {
    private class LockEntry {
        val mutex: Mutex = Mutex()
        var waiters: Int = 0
    }

    private val mapLock: PiLock = createPiLock()
    private val locks = LinkedHashMap<String, LockEntry>()

    public suspend fun <T> withFileLock(path: String, block: suspend () -> T): T {
        val key = if (caseInsensitivePaths) path.replace('\\', '/').lowercase() else path
        val entry = mapLock.withLock {
            if (locks.size >= maxEntries) {
                val iter = locks.entries.iterator()
                while (iter.hasNext()) {
                    val existing = iter.next()
                    if (existing.key != key && existing.value.waiters == 0 && !existing.value.mutex.isLocked) {
                        iter.remove()
                    }
                }
            }
            val target = locks.getOrPut(key) { LockEntry() }
            target.waiters++
            target
        }
        return try {
            entry.mutex.withLock { block() }
        } finally {
            // Non-suspending synchronous lock ensures waiter refcount is always decremented even on cancellation.
            mapLock.withLock {
                entry.waiters--
                if (entry.waiters <= 0 && !entry.mutex.isLocked && locks.size > maxEntries) {
                    locks.remove(key)
                }
            }
        }
    }
}

/**
 * Write tool: creates parent directories and writes UTF-8 content to a file.
 */
public class WriteTool(
    private val cwd: String,
    private val fs: FileSystem,
    private val fileLocks: FileLockRegistry = FileLockRegistry(),
) : AgentTool {
    override val name: String = "write"
    override val label: String = "write"
    override val description: String =
        "Write content to a file. Creates the file if it doesn't exist, overwrites if it does. " +
            "Automatically creates parent directories."
    override val parameters: JsonObject = schemaObject {
        required("path", schemaString("Path to the file to write (relative or absolute)"))
        required("content", schemaString("Content to write to the file"))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: path")
        val content = params["content"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: content")

        val absPath = fs.resolve(cwd, rawPath)
        val lockKey = fs.realPath(absPath)
        return fileLocks.withFileLock(lockKey) {
            if (fs.exists(absPath) && fs.isDirectory(absPath)) {
                throw IllegalArgumentException("Path is a directory, not a file: $rawPath")
            }
            fs.writeText(absPath, content)
            val byteLen = utf8ByteLength(content)
            AgentToolResult(
                content = listOf(TextContent("Successfully wrote $byteLen bytes to $rawPath")),
                details = buildJsonObject {
                    put("path", absPath)
                    put("bytes", byteLen)
                },
            )
        }
    }
}

/**
 * Edit tool: applies one or more unique, non-overlapping text replacements to a file.
 * Supports both TS Pi's `edits: [{oldText, newText}]` array and legacy `{oldText, newText}` args.
 */
public class EditTool(
    private val cwd: String,
    private val fs: FileSystem,
    private val fileLocks: FileLockRegistry = FileLockRegistry(),
) : AgentTool {

    override val name: String = "edit"
    override val label: String = "edit"
    override val description: String =
        "Edit a single file using exact text replacement. Every edits[].oldText must match a unique, " +
            "non-overlapping region of the original file."
    override val parameters: JsonObject = schemaObject {
        required("path", schemaString("Path to the file to edit (relative or absolute)"))
        required(
            "edits",
            schemaArray(
                items = schemaObject {
                    required("oldText", schemaString("Exact text to find and replace (must be unique)"))
                    required("newText", schemaString("Replacement text"))
                },
                description = "One or more targeted non-overlapping replacements.",
                minItems = 1,
            ),
        )
    }

    override fun prepareArguments(rawArgs: JsonObject): JsonObject {
        val mutable = rawArgs.toMutableMap()

        // Normalize stringified JSON or single-object `edits`
        val rawEdits = mutable["edits"]
        if (rawEdits is JsonPrimitive && rawEdits.isString) {
            try {
                val parsed = PiAiJson.parseToJsonElement(rawEdits.content)
                if (parsed is JsonArray) mutable["edits"] = parsed
                else if (parsed is JsonObject && "oldText" in parsed && "newText" in parsed) {
                    mutable["edits"] = JsonArray(listOf(parsed))
                }
            } catch (_: Exception) {
            }
        } else if (rawEdits is JsonObject && "oldText" in rawEdits && "newText" in rawEdits) {
            mutable["edits"] = JsonArray(listOf(rawEdits))
        }

        // Support legacy top-level oldText / newText
        val oldText = mutable["oldText"] as? JsonPrimitive
        val newText = mutable["newText"] as? JsonPrimitive
        if (oldText != null && oldText.isString && newText != null && newText.isString) {
            val existing = (mutable["edits"] as? JsonArray)?.toMutableList() ?: mutableListOf()
            existing += buildJsonObject {
                put("oldText", oldText.content)
                put("newText", newText.content)
            }
            mutable.remove("oldText")
            mutable.remove("newText")
            mutable["edits"] = JsonArray(existing)
        }

        return JsonObject(mutable)
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: path")
        val editsArr = params["edits"]?.jsonArray
            ?: throw IllegalArgumentException("Missing required parameter: edits")
        val edits = editsArr.map { elem ->
            val obj = elem.jsonObject
            TextEdit(
                oldText = obj["oldText"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("Edit missing oldText"),
                newText = obj["newText"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalArgumentException("Edit missing newText"),
            )
        }

        val absPath = fs.resolve(cwd, rawPath)
        val lockKey = fs.realPath(absPath)

        return fileLocks.withFileLock(lockKey) {
            if (!fs.exists(absPath) || fs.isDirectory(absPath)) {
                throw IllegalArgumentException("Could not edit file: $rawPath (not found or is a directory)")
            }
            val sizeBytes = fs.fileSize(absPath)
            if (sizeBytes > MAX_EDIT_FILE_BYTES) {
                throw IllegalArgumentException(
                    "File too large to edit in-memory: $rawPath ($sizeBytes bytes exceeds limit of $MAX_EDIT_FILE_BYTES bytes)",
                )
            }
            val raw = fs.readText(absPath)
            val (bom, content) = splitBom(raw)
            val normalized = normalizeToLF(content)
            val isLfOnly = content === normalized
            val applied = applyEditsToNormalizedContent(normalized, edits, rawPath, buildNewContent = isLfOnly)
            val finalContent = bom + if (isLfOnly) {
                applied.newContent
            } else {
                applyReplacementsToOriginal(content, applied.replacements)
            }
            fs.writeAtomicText(absPath, finalContent)

            AgentToolResult(
                content = listOf(TextContent("Successfully replaced ${edits.size} block(s) in $rawPath.\n\n${applied.diff}")),
                details = buildJsonObject {
                    put("diff", applied.diff)
                    applied.firstChangedLine?.let { put("firstChangedLine", it) }
                },
            )
        }
    }

    public companion object {
        public const val MAX_EDIT_FILE_BYTES: Long = 16L * 1024L * 1024L
    }
}

/**
 * Bash / Shell tool: executes commands in [cwd], streams live output updates, and tail-truncates output.
 */
public class BashTool(
    private val cwd: String,
    private val fs: FileSystem,
    private val executor: ProcessExecutor,
) : AgentTool {
    override val name: String = "bash"
    override val label: String = "bash"
    override val description: String =
        "Execute a shell command in the working directory. Output is tail-truncated to " +
            "$DEFAULT_MAX_LINES lines or ${DEFAULT_MAX_BYTES / 1024}KB (full output saved to a temp file if truncated)."
    override val parameters: JsonObject = schemaObject {
        required("command", schemaString("Shell command to execute"))
        optional("timeout", schemaInteger("Timeout in seconds", minimum = 1))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val command = params["command"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: command")
        val timeoutSec = params["timeout"]?.jsonPrimitive?.intOrNull
        if (timeoutSec != null && timeoutSec <= 0) {
            throw IllegalArgumentException("timeout must be a positive integer (got $timeoutSec)")
        }
        val timeoutMs = timeoutSec?.let { it.toLong() * 1000L }

        val tailBuffer = RollingTailBuffer()
        var lastEmitMark: TimeSource.Monotonic.ValueTimeMark? = null
        var dirtyAfterLastEmit = false
        val res = executor.executeWithSpill(
            command = command,
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxTailBytes = DEFAULT_MAX_BYTES,
            createSpillFile = { fs.createTempFile("pi-bash-", ".log") },
            shell = ShellKind.BASH,
        ) { chunk ->
            tailBuffer.append(chunk)
            val prev = lastEmitMark
            if (prev == null || prev.elapsedNow().inWholeMilliseconds >= BASH_LIVE_UPDATE_INTERVAL_MS) {
                lastEmitMark = TimeSource.Monotonic.markNow()
                dirtyAfterLastEmit = false
                onUpdate(AgentToolResult(content = listOf(TextContent(tailBuffer.renderTail()))))
            } else {
                dirtyAfterLastEmit = true
            }
        }
        if (dirtyAfterLastEmit) {
            onUpdate(AgentToolResult(content = listOf(TextContent(tailBuffer.renderTail()))))
        }

        val trunc = truncateTail(res.output)
        var fullOutputPath: String? = res.fullOutputPath
        val wasTruncated = trunc.truncated || fullOutputPath != null
        if (trunc.truncated && fullOutputPath == null) {
            fullOutputPath = fs.createTempFile("pi-bash-", ".log")
            fs.writePrivateText(fullOutputPath, res.output)
        }
        val reportedTotalLines = if (res.totalLines >= 0) res.totalLines else trunc.totalLines
        val reportedTotalBytes = if (res.totalBytes >= 0L) res.totalBytes else trunc.totalBytes.toLong()

        val body = buildString {
            append(trunc.content.ifEmpty { "(no output)" })
            if (wasTruncated && fullOutputPath != null) {
                append(
                    "\n\n[Showing last ${trunc.outputLines} of $reportedTotalLines lines " +
                        "(${formatSize(trunc.outputBytes)} of ${formatSize(reportedTotalBytes)}). " +
                        "Full output saved to: $fullOutputPath]",
                )
            }
            if (res.timedOut) {
                append("\n\nCommand timed out after ${timeoutSec}s")
            } else if (res.cancelled) {
                append("\n\nCommand was cancelled.")
            } else if (res.exitCode != null && res.exitCode != 0) {
                append("\n\nCommand exited with code ${res.exitCode}")
            }
        }

        val isErr = res.timedOut || res.cancelled || (res.exitCode != null && res.exitCode != 0)
        return AgentToolResult(
            content = listOf(TextContent(body)),
            details = buildJsonObject {
                res.exitCode?.let { put("exitCode", it) }
                put("truncated", wasTruncated)
                fullOutputPath?.let { put("fullOutputPath", it) }
            },
            isError = isErr,
        )
    }
}

/**
 * Dedicated PowerShell tool (`pwsh` / `powershell.exe -NoProfile -NonInteractive -Command`)
 * for Windows-native scripting alongside POSIX [BashTool].
 */
public class PowerShellTool(
    private val cwd: String,
    private val fs: FileSystem,
    private val executor: ProcessExecutor,
) : AgentTool {
    override val name: String = "powershell"
    override val label: String = "powershell"
    override val description: String =
        "Execute a PowerShell command in the working directory using pwsh or Windows PowerShell. " +
            "Output is tail-truncated to $DEFAULT_MAX_LINES lines or ${DEFAULT_MAX_BYTES / 1024}KB."
    override val parameters: JsonObject = schemaObject {
        required("command", schemaString("PowerShell command or script block to execute"))
        optional("timeout", schemaInteger("Timeout in seconds", minimum = 1))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val command = params["command"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: command")
        val timeoutSec = params["timeout"]?.jsonPrimitive?.intOrNull
        if (timeoutSec != null && timeoutSec <= 0) {
            throw IllegalArgumentException("timeout must be a positive integer (got $timeoutSec)")
        }
        val timeoutMs = timeoutSec?.let { it.toLong() * 1000L }

        val tailBuffer = RollingTailBuffer()
        var lastEmitMark: TimeSource.Monotonic.ValueTimeMark? = null
        var dirtyAfterLastEmit = false
        val res = executor.executeWithSpill(
            command = command,
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxTailBytes = DEFAULT_MAX_BYTES,
            createSpillFile = { fs.createTempFile("pi-pwsh-", ".log") },
            shell = ShellKind.POWERSHELL,
        ) { chunk ->
            tailBuffer.append(chunk)
            val prev = lastEmitMark
            if (prev == null || prev.elapsedNow().inWholeMilliseconds >= BASH_LIVE_UPDATE_INTERVAL_MS) {
                lastEmitMark = TimeSource.Monotonic.markNow()
                dirtyAfterLastEmit = false
                onUpdate(AgentToolResult(content = listOf(TextContent(tailBuffer.renderTail()))))
            } else {
                dirtyAfterLastEmit = true
            }
        }
        if (dirtyAfterLastEmit) {
            onUpdate(AgentToolResult(content = listOf(TextContent(tailBuffer.renderTail()))))
        }

        val trunc = truncateTail(res.output)
        var fullOutputPath: String? = res.fullOutputPath
        val wasTruncated = trunc.truncated || fullOutputPath != null
        if (trunc.truncated && fullOutputPath == null) {
            fullOutputPath = fs.createTempFile("pi-pwsh-", ".log")
            fs.writePrivateText(fullOutputPath, res.output)
        }
        val reportedTotalLines = if (res.totalLines >= 0) res.totalLines else trunc.totalLines
        val reportedTotalBytes = if (res.totalBytes >= 0L) res.totalBytes else trunc.totalBytes.toLong()

        val body = buildString {
            append(trunc.content.ifEmpty { "(no output)" })
            if (wasTruncated && fullOutputPath != null) {
                append(
                    "\n\n[Showing last ${trunc.outputLines} of $reportedTotalLines lines " +
                        "(${formatSize(trunc.outputBytes)} of ${formatSize(reportedTotalBytes)}). " +
                        "Full output saved to: $fullOutputPath]",
                )
            }
            if (res.timedOut) {
                append("\n\nCommand timed out after ${timeoutSec}s")
            } else if (res.cancelled) {
                append("\n\nCommand was cancelled.")
            } else if (res.exitCode != null && res.exitCode != 0) {
                append("\n\nCommand exited with code ${res.exitCode}")
            }
        }

        val isErr = res.timedOut || res.cancelled || (res.exitCode != null && res.exitCode != 0)
        return AgentToolResult(
            content = listOf(TextContent(body)),
            details = buildJsonObject {
                put("shell", "powershell")
                res.exitCode?.let { put("exitCode", it) }
                put("truncated", wasTruncated)
                fullOutputPath?.let { put("fullOutputPath", it) }
            },
            isError = isErr,
        )
    }
}

/**
 * Grep tool: searches file contents recursively using regex or literal matching.
 */
public class GrepTool(
    private val cwd: String,
    private val fs: FileSystem,
) : AgentTool {
    override val name: String = "grep"
    override val label: String = "grep"
    override val description: String =
        "Search file contents for a pattern. Returns matching lines with file paths and line numbers."
    override val parameters: JsonObject = schemaObject {
        required("pattern", schemaString("Search pattern (regex or literal string)"))
        optional("path", schemaString("Directory or file to search (default: current directory)"))
        optional("glob", schemaString("Filter files by glob pattern, e.g. '*.kt' or '**/*.ts'"))
        optional("ignoreCase", schemaBoolean("Case-insensitive search (default: false)"))
        optional("literal", schemaBoolean("Treat pattern as literal string instead of regex (default: false)"))
        optional("context", schemaInteger("Number of context lines before and after each match", minimum = 0))
        optional("limit", schemaInteger("Maximum number of matches to return (default: 100)", minimum = 1))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val pattern = params["pattern"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: pattern")
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull ?: "."
        val glob = params["glob"]?.jsonPrimitive?.contentOrNull
        val ignoreCase = params["ignoreCase"]?.jsonPrimitive?.booleanOrNull == true
        val literal = params["literal"]?.jsonPrimitive?.booleanOrNull == true
        val context = (params["context"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
        val limit = (params["limit"]?.jsonPrimitive?.intOrNull ?: 100).coerceAtLeast(1)

        val targetPath = fs.resolve(cwd, rawPath)
        if (!fs.exists(targetPath)) {
            throw IllegalArgumentException("Path not found: $rawPath")
        }

        // Fast path: delegate to native ripgrep (`rg --json`) on real OS filesystems when installed
        if (fs === defaultFileSystem()) {
            tryRipgrep(targetPath, pattern, glob, ignoreCase, literal, context, limit)?.let { return it }
        }

        val regexOptions = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val lineRegex = if (literal) null else Regex(pattern, regexOptions)
        val prefilterRegex = if (literal) null else Regex(pattern, regexOptions + RegexOption.MULTILINE)
        val globRegex = glob?.let(::globToRegex)
        val positioned = fs.positionedFiles()
        // Raw UTF-8 byte prefilter for literal searches (exact UTF-8 bytes for case-sensitive,
        // ASCII-lowercased bytes for ASCII case-insensitive): skips UTF-8 decoding & String alloc on non-matching files.
        val rawLiteralNeedle: ByteArray? = if (literal && positioned != null && pattern.isNotEmpty()) {
            if (!ignoreCase) {
                pattern.encodeToByteArray()
            } else if (pattern.all { it.code < 0x80 }) {
                ByteArray(pattern.length) { idx ->
                    val c = pattern[idx].code
                    (if (c in 'A'.code..'Z'.code) c + 32 else c).toByte()
                }
            } else {
                null
            }
        } else {
            null
        }
        val rawAsciiIgnoreCase = ignoreCase && rawLiteralNeedle != null
        // Lazily allocated per-worker scratch buffers reused across all 64-file batches
        val workerHolders: Array<Array<ByteArray>?>? = if (rawLiteralNeedle != null) {
            arrayOfNulls(GREP_PARALLEL_WORKERS)
        } else {
            null
        }

        val outputLines = mutableListOf<String>()
        var matchCount = 0
        var hitLimit = false
        val batch = ArrayList<CandidateFile>(GREP_PARALLEL_BATCH_SIZE)

        suspend fun flushBatch() {
            if (batch.isEmpty() || hitLimit) {
                batch.clear()
                return
            }
            val remaining = (limit - matchCount).coerceAtLeast(1)
            val batchSize = batch.size
            val batchResults: List<FileScanResult> = if (batchSize == 1) {
                val cand = batch[0]
                val holder = if (workerHolders != null) {
                    workerHolders[0] ?: arrayOf(ByteArray(16_384), ByteArray(16_384)).also { workerHolders[0] = it }
                } else {
                    null
                }
                listOf(
                    scanFileForMatches(
                        absFile = cand.absPath,
                        relFile = cand.relPath,
                        fileSize = cand.size,
                        pattern = pattern,
                        literal = literal,
                        ignoreCase = ignoreCase,
                        lineRegex = lineRegex,
                        prefilterRegex = prefilterRegex,
                        context = context,
                        remainingLimit = remaining,
                        positioned = positioned,
                        rawLiteralNeedle = rawLiteralNeedle,
                        rawAsciiIgnoreCase = rawAsciiIgnoreCase,
                        scratchHolder = holder,
                    ),
                )
            } else {
                val snapshot = batch.toList()
                val workerCount = minOf(GREP_PARALLEL_WORKERS, batchSize)
                val shardResults = coroutineScope {
                    (0 until workerCount).map { shard ->
                        val from = (shard * batchSize) / workerCount
                        val to = ((shard + 1) * batchSize) / workerCount
                        async(Dispatchers.Default) {
                            val holder = if (workerHolders != null) {
                                workerHolders[shard] ?: arrayOf(ByteArray(16_384), ByteArray(16_384)).also { workerHolders[shard] = it }
                            } else {
                                null
                            }
                            val shardOut = ArrayList<FileScanResult>(to - from)
                            for (idx in from until to) {
                                val cand = snapshot[idx]
                                shardOut.add(
                                    scanFileForMatches(
                                        absFile = cand.absPath,
                                        relFile = cand.relPath,
                                        fileSize = cand.size,
                                        pattern = pattern,
                                        literal = literal,
                                        ignoreCase = ignoreCase,
                                        lineRegex = lineRegex,
                                        prefilterRegex = prefilterRegex,
                                        context = context,
                                        remainingLimit = remaining,
                                        positioned = positioned,
                                        rawLiteralNeedle = rawLiteralNeedle,
                                        rawAsciiIgnoreCase = rawAsciiIgnoreCase,
                                        scratchHolder = holder,
                                    ),
                                )
                            }
                            shardOut
                        }
                    }.awaitAll()
                }
                ArrayList<FileScanResult>(batchSize).apply {
                    for (part in shardResults) addAll(part)
                }
            }
            batch.clear()

            for (res in batchResults) {
                if (res.matches == 0) continue
                val room = limit - matchCount
                if (res.matches <= room) {
                    for (e in res.entries) outputLines += e.line
                    matchCount += res.matches
                    if (matchCount >= limit) {
                        hitLimit = true
                        break
                    }
                } else {
                    var keptMatches = 0
                    val pendingBefore = ArrayList<String>(context)
                    for (e in res.entries) {
                        if (e.isMatch) {
                            if (keptMatches >= room) break
                            for (b in pendingBefore) outputLines += b
                            pendingBefore.clear()
                            outputLines += e.line
                            keptMatches++
                        } else if (e.isAfterContext) {
                            if (keptMatches <= room) outputLines += e.line
                        } else {
                            if (keptMatches < room) pendingBefore += e.line
                        }
                    }
                    matchCount = limit
                    hitLimit = true
                    break
                }
            }
        }

        // Stream candidates in small parallel batches and terminate directory walk immediately when limit is hit
        walkFiles(fs, targetPath) { absFile, relFile, knownSize ->
            if (globRegex != null && !globRegex.matches(relFile) && !globRegex.matches(fs.fileName(absFile))) {
                return@walkFiles true
            }
            val size = if (knownSize >= 0L) knownSize else runCatching { fs.fileSize(absFile) }.getOrDefault(0L)
            if (size <= MAX_GREP_FILE_BYTES) {
                batch.add(CandidateFile(absFile, relFile, size))
                if (batch.size >= GREP_PARALLEL_BATCH_SIZE) {
                    flushBatch()
                    if (hitLimit) return@walkFiles false
                }
            }
            true
        }
        if (!hitLimit && batch.isNotEmpty()) {
            flushBatch()
        }

        return buildGrepResult(outputLines, matchCount, hitLimit, limit)
    }

    private data class CandidateFile(val absPath: String, val relPath: String, val size: Long)
    private data class GrepEntry(val isMatch: Boolean, val line: String, val isAfterContext: Boolean = false)
    private data class FileScanResult(val entries: List<GrepEntry>, val matches: Int)

    private suspend fun tryRipgrep(
        targetPath: String,
        pattern: String,
        glob: String?,
        ignoreCase: Boolean,
        literal: Boolean,
        context: Int,
        limit: Int,
    ): AgentToolResult? {
        val isSingleFile = fs.isFile(targetPath)
        val runDir = if (isSingleFile) (fs.parent(targetPath) ?: cwd) else targetPath
        val targetArg = if (isSingleFile) fs.fileName(targetPath) else "."
        val args = buildList {
            add("--no-config")
            add("--hidden")
            add("--glob=!.git")
            add("--glob=!.git/**")
            add("--json")
            add("--max-filesize")
            add(MAX_GREP_FILE_BYTES.toString())
            if (ignoreCase) add("-i")
            if (literal) add("-F")
            if (context > 0) {
                add("-C")
                add(context.toString())
            }
            val cleanGlob = glob?.trim()?.replace('\\', '/')?.removePrefix("./")?.takeIf { it.isNotEmpty() }
            if (cleanGlob != null) {
                add("--glob=$cleanGlob")
            }
            add("--max-count")
            add(limit.toString())
            add("--")
            add(pattern)
            add(targetArg)
        }

        val outputLines = mutableListOf<String>()
        var matchCount = 0
        var hitLimit = false
        var sawSummary = false
        var lastMatchFile: String? = null
        var lastEmittedFile: String? = null
        var lastEmittedLine = -1

        fun processRgLine(rawLine: String): Boolean {
            val trimmedStart = rawLine.indexOfFirst { !it.isWhitespace() }
            if (trimmedStart < 0) return true
            if (rawLine.startsWith("{\"type\":\"summary\"", trimmedStart)) {
                sawSummary = true
                return true
            }
            val isMatch = rawLine.startsWith("{\"type\":\"match\"", trimmedStart)
            val isContext = !isMatch && rawLine.startsWith("{\"type\":\"context\"", trimmedStart)
            if (!isMatch && !isContext) return true

            val obj = runCatching { PiAiJson.parseToJsonElement(rawLine).jsonObject }.getOrNull() ?: return true
            val data = obj["data"]?.jsonObject ?: return true
            val rawFile = data["path"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull ?: return true
            val relFile = rawFile.replace('\\', '/').removePrefix("./")
            val lineNum = data["line_number"]?.jsonPrimitive?.intOrNull ?: return true
            val lineText = data["lines"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                ?.trimEnd('\r', '\n')
                ?: return true

            if (isMatch) {
                if (matchCount >= limit) {
                    hitLimit = true
                    return false
                }
                matchCount++
                lastMatchFile = relFile
                if (matchCount >= limit) hitLimit = true
            } else if (hitLimit && relFile != lastMatchFile) {
                return false
            }

            if (relFile == lastEmittedFile && lineNum <= lastEmittedLine) return true
            lastEmittedFile = relFile
            lastEmittedLine = lineNum
            val sep = if (isMatch) ":" else "-"
            val clipped = clipGrepLine(lineText)
            outputLines += "$relFile$sep$lineNum$sep $clipped"
            return !(hitLimit && context == 0)
        }

        val streamExit = streamNativeSearchBinary("rg", args, runDir, ::processRgLine)
        if (streamExit != null) {
            if (!isAcceptableRgExitCode(streamExit, matchCount, sawSummary)) return null
            return buildGrepResult(outputLines, matchCount, hitLimit, limit)
        }

        val nativeRes = runNativeSearchBinary("rg", args, runDir) ?: return null
        for (rawLine in nativeRes.stdout.lineSequence()) {
            if (!processRgLine(rawLine)) break
        }
        if (!isAcceptableRgExitCode(nativeRes.exitCode, matchCount, sawSummary)) return null
        return buildGrepResult(outputLines, matchCount, hitLimit, limit)
    }

    private fun scanFileForMatches(
        absFile: String,
        relFile: String,
        fileSize: Long,
        pattern: String,
        literal: Boolean,
        ignoreCase: Boolean,
        lineRegex: Regex?,
        prefilterRegex: Regex?,
        context: Int,
        remainingLimit: Int,
        positioned: PositionedFiles? = null,
        rawLiteralNeedle: ByteArray? = null,
        rawAsciiIgnoreCase: Boolean = false,
        scratchHolder: Array<ByteArray>? = null,
    ): FileScanResult {
        if (fileSize > GREP_STREAM_THRESHOLD_BYTES) {
            return scanFileStreaming(absFile, relFile, pattern, literal, ignoreCase, lineRegex, context, remainingLimit)
        }
        val rawContent: String = if (positioned != null && rawLiteralNeedle != null && scratchHolder != null) {
            when (
                val loaded = readRawBytesAndPrefilter(
                    positioned = positioned,
                    absFile = absFile,
                    hintSize = fileSize,
                    needle = rawLiteralNeedle,
                    asciiIgnoreCase = rawAsciiIgnoreCase,
                    scratchHolder = scratchHolder,
                )
            ) {
                is String -> loaded
                RAW_PREFILTER_TOO_LARGE -> {
                    return scanFileStreaming(absFile, relFile, pattern, literal, ignoreCase, lineRegex, context, remainingLimit)
                }
                else -> return EMPTY_FILE_SCAN
            }
        } else {
            val text = try {
                fs.readText(absFile)
            } catch (_: Throwable) {
                return EMPTY_FILE_SCAN
            }
            if (hasBinaryNulPrefix(text)) return EMPTY_FILE_SCAN
            text
        }
        // Normalize CRLF only when the regex pattern can observe line-end anchors or CR escapes,
        // avoiding two full-file copies on every Windows CRLF file for ordinary regex searches.
        val needsCrlfNorm = !literal && ('$' in pattern || "\\r" in pattern || "\\z" in pattern || "\\Z" in pattern)
        val content = if (needsCrlfNorm && '\r' in rawContent) {
            normalizeToLF(rawContent)
        } else {
            rawContent
        }

        val len = content.length
        fun findNextMatchPos(from: Int): Int {
            if (from >= len) return -1
            return if (literal) {
                content.indexOf(pattern, from, ignoreCase = ignoreCase)
            } else {
                prefilterRegex!!.find(content, from)?.range?.first ?: -1
            }
        }

        // Jump directly from match to match instead of splitting & scanning non-matching lines
        var matchPos = findNextMatchPos(0)
        if (matchPos < 0) return FileScanResult(emptyList(), 0)

        val out = mutableListOf<GrepEntry>()
        var matches = 0
        var lastEmittedLine = -1
        var countedPos = 0
        var countedLine = 1

        fun lineNumberAt(offset: Int): Int {
            var p = countedPos
            var ln = countedLine
            while (p < offset) {
                if (content[p] == '\n') ln++
                p++
            }
            countedPos = offset
            countedLine = ln
            return ln
        }

        var pendingAfterStartLine = 0
        var pendingAfterEndLine = 0
        var pendingAfterOffset = 0

        fun flushAfterContext(stopBeforeLine: Int) {
            if (pendingAfterEndLine <= 0 || pendingAfterOffset >= len) {
                pendingAfterEndLine = 0
                return
            }
            var curLine = pendingAfterStartLine
            var off = pendingAfterOffset
            val cap = minOf(pendingAfterEndLine, stopBeforeLine - 1)
            while (curLine <= cap && off < len) {
                val nl = content.indexOf('\n', off)
                val end = if (nl < 0) len else nl
                val trimEnd = if (end > off && content[end - 1] == '\r') end - 1 else end
                if (curLine > lastEmittedLine) {
                    out += GrepEntry(false, "$relFile-$curLine- ${clipGrepLine(content.substring(off, trimEnd))}", isAfterContext = true)
                    lastEmittedLine = curLine
                }
                if (nl < 0) {
                    off = len
                    break
                }
                off = nl + 1
                curLine++
            }
            pendingAfterEndLine = 0
        }

        while (matchPos >= 0 && matches < remainingLimit) {
            val prevNl = if (matchPos > 0) content.lastIndexOf('\n', matchPos - 1) else -1
            val lineStart = prevNl + 1
            val nl = content.indexOf('\n', matchPos)
            val lineEnd = if (nl < 0) len else nl
            val trimmedEnd = if (lineEnd > lineStart && content[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
            val lineNum = lineNumberAt(lineStart)
            val line = content.substring(lineStart, trimmedEnd)

            // Verify regex matches strictly within this line (guards multiline `\s` or `\r\n` `$` edge cases)
            val verified = literal || lineRegex!!.containsMatchIn(line)
            if (!verified) {
                matchPos = if (nl < 0) -1 else findNextMatchPos(nl + 1)
                continue
            }

            if (pendingAfterEndLine > 0) {
                flushAfterContext(stopBeforeLine = lineNum)
            }

            if (context > 0 && lineStart > 0) {
                // Walk backward up to `context` lines before `lineStart`
                val starts = IntArray(context)
                val ends = IntArray(context)
                var count = 0
                var curStart = lineStart
                var curNum = lineNum
                while (count < context && curStart > 0 && curNum - 1 > lastEmittedLine) {
                    val prevEnd = curStart - 1 // '\n'
                    val prevPrevNl = if (prevEnd > 0) content.lastIndexOf('\n', prevEnd - 1) else -1
                    val pStart = prevPrevNl + 1
                    val pTrimEnd = if (prevEnd > pStart && content[prevEnd - 1] == '\r') prevEnd - 1 else prevEnd
                    starts[count] = pStart
                    ends[count] = pTrimEnd
                    count++
                    curStart = pStart
                    curNum--
                }
                for (k in count - 1 downTo 0) {
                    val ctxLineNum = lineNum - 1 - k
                    if (ctxLineNum > lastEmittedLine) {
                        out += GrepEntry(false, "$relFile-$ctxLineNum- ${clipGrepLine(content.substring(starts[k], ends[k]))}")
                        lastEmittedLine = ctxLineNum
                    }
                }
            }

            if (lineNum > lastEmittedLine) {
                out += GrepEntry(true, "$relFile:$lineNum: ${clipGrepLine(line)}")
                lastEmittedLine = lineNum
                matches++
            }

            if (context > 0 && nl >= 0 && nl + 1 < len) {
                pendingAfterStartLine = lineNum + 1
                pendingAfterEndLine = lineNum + context
                pendingAfterOffset = nl + 1
            } else {
                pendingAfterEndLine = 0
            }

            matchPos = if (nl < 0 || matches >= remainingLimit) -1 else findNextMatchPos(nl + 1)
        }

        if (pendingAfterEndLine > 0) {
            flushAfterContext(stopBeforeLine = Int.MAX_VALUE)
        }

        return FileScanResult(out, matches)
    }

    private fun scanFileStreaming(
        absFile: String,
        relFile: String,
        pattern: String,
        literal: Boolean,
        ignoreCase: Boolean,
        lineRegex: Regex?,
        context: Int,
        remainingLimit: Int,
    ): FileScanResult {
        val out = mutableListOf<GrepEntry>()
        var matches = 0
        val beforeWindow = if (context > 0) ArrayDeque<Pair<Int, String>>(context + 1) else null
        var afterRemaining = 0
        var lastEmittedLine = -1
        var lineNumber = 0
        var checkedBinary = false

        runCatching {
            fs.forEachLine(absFile) { line ->
                lineNumber++
                if (!checkedBinary) {
                    checkedBinary = true
                    if (hasBinaryNulPrefix(line)) return@forEachLine false
                }
                val matched = if (literal) {
                    line.indexOf(pattern, ignoreCase = ignoreCase) >= 0
                } else {
                    lineRegex!!.containsMatchIn(line)
                }
                if (matched && matches < remainingLimit) {
                    matches++
                    if (beforeWindow != null) {
                        for ((prevNum, prevText) in beforeWindow) {
                            if (prevNum > lastEmittedLine) {
                                out += GrepEntry(false, "$relFile-$prevNum- ${clipGrepLine(prevText)}")
                                lastEmittedLine = prevNum
                            }
                        }
                        beforeWindow.clear()
                    }
                    if (lineNumber > lastEmittedLine) {
                        out += GrepEntry(true, "$relFile:$lineNumber: ${clipGrepLine(line)}")
                        lastEmittedLine = lineNumber
                    }
                    afterRemaining = context
                    if (matches >= remainingLimit && afterRemaining == 0) return@forEachLine false
                } else if (afterRemaining > 0) {
                    if (lineNumber > lastEmittedLine) {
                        out += GrepEntry(false, "$relFile-$lineNumber- ${clipGrepLine(line)}", isAfterContext = true)
                        lastEmittedLine = lineNumber
                    }
                    afterRemaining--
                    if (matches >= remainingLimit && afterRemaining == 0) return@forEachLine false
                } else if (beforeWindow != null) {
                    if (beforeWindow.size >= context) beforeWindow.removeFirst()
                    beforeWindow.addLast(lineNumber to line)
                }
                true
            }
        }
        return FileScanResult(out, matches)
    }

    private fun clipGrepLine(rawLine: String): String =
        if (rawLine.length > GREP_MAX_LINE_LENGTH) {
            rawLine.substring(0, GREP_MAX_LINE_LENGTH) + "... [truncated]"
        } else {
            rawLine
        }

    private fun readRawBytesAndPrefilter(
        positioned: PositionedFiles,
        absFile: String,
        hintSize: Long,
        needle: ByteArray,
        asciiIgnoreCase: Boolean,
        scratchHolder: Array<ByteArray>,
    ): Any? {
        val maxCap = GREP_STREAM_THRESHOLD_BYTES.toInt()
        val readBuf = scratchHolder[0]
        var accBuf = scratchHolder[1]
        if (hintSize > accBuf.size && hintSize <= maxCap) {
            var nextCap = accBuf.size
            while (nextCap < hintSize) nextCap = minOf(maxCap, nextCap * 2)
            accBuf = ByteArray(nextCap)
            scratchHolder[1] = accBuf
        }
        var total = 0
        var exceeded = false
        try {
            positioned.readChunks(absFile, 0L, readBuf) { n ->
                val nextTotal = total + n
                if (nextTotal > maxCap) {
                    exceeded = true
                    return@readChunks false
                }
                if (nextTotal > accBuf.size) {
                    var nextCap = accBuf.size
                    while (nextCap < nextTotal) nextCap = minOf(maxCap, nextCap * 2)
                    accBuf = accBuf.copyOf(nextCap)
                    scratchHolder[1] = accBuf
                }
                readBuf.copyInto(accBuf, destinationOffset = total, startIndex = 0, endIndex = n)
                total = nextTotal
                true
            }
        } catch (_: Throwable) {
            return null
        }
        if (exceeded) return RAW_PREFILTER_TOO_LARGE
        if (total == 0) return RAW_PREFILTER_NO_MATCH

        val nulLimit = minOf(total, 8192)
        for (i in 0 until nulLimit) {
            if (accBuf[i] == 0.toByte()) return RAW_PREFILTER_NO_MATCH
        }
        if (!containsRawBytes(accBuf, total, needle, asciiIgnoreCase)) {
            return RAW_PREFILTER_NO_MATCH
        }
        return accBuf.decodeToString(0, total)
    }

    private fun containsRawBytes(
        haystack: ByteArray,
        hayLen: Int,
        needle: ByteArray,
        asciiIgnoreCase: Boolean,
    ): Boolean {
        val nLen = needle.size
        if (nLen == 0) return true
        if (nLen > hayLen) return false
        val limit = hayLen - nLen
        if (!asciiIgnoreCase) {
            val first = needle[0]
            val last = needle[nLen - 1]
            val lastOff = nLen - 1
            var i = 0
            while (i <= limit) {
                if (haystack[i] == first && haystack[i + lastOff] == last) {
                    var j = 1
                    while (j < lastOff && haystack[i + j] == needle[j]) j++
                    if (j >= lastOff) return true
                }
                i++
            }
            return false
        }
        val firstLower = needle[0].toInt()
        val firstUpper = if (firstLower in 'a'.code..'z'.code) firstLower - 32 else firstLower
        var i = 0
        while (i <= limit) {
            val b0 = haystack[i].toInt()
            if (b0 == firstLower || b0 == firstUpper) {
                var j = 1
                while (j < nLen) {
                    var hb = haystack[i + j].toInt()
                    if (hb in 'A'.code..'Z'.code) hb += 32
                    if (hb != needle[j].toInt()) break
                    j++
                }
                if (j == nLen) return true
            }
            i++
        }
        return false
    }

    private companion object {
        val EMPTY_FILE_SCAN = FileScanResult(emptyList(), 0)
        val RAW_PREFILTER_NO_MATCH = Any()
        val RAW_PREFILTER_TOO_LARGE = Any()
    }

    private fun buildGrepResult(
        outputLines: List<String>,
        matchCount: Int,
        hitLimit: Boolean,
        limit: Int,
    ): AgentToolResult {
        val resultText = if (outputLines.isEmpty()) {
            "No matches found."
        } else {
            val truncated = truncateHead(outputLines.joinToString("\n"))
            buildString {
                append(truncated.content)
                if (hitLimit) append("\n\n[$limit matches limit reached. Refine pattern or path.]")
                else if (truncated.truncated) append("\n\n[Output truncated at ${formatSize(DEFAULT_MAX_BYTES)}.]")
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(resultText)),
            details = buildJsonObject {
                put("matches", matchCount)
                put("limitReached", hitLimit)
            },
        )
    }
}

/**
 * Find tool: finds files matching a glob pattern under a directory.
 */
public class FindTool(
    private val cwd: String,
    private val fs: FileSystem,
) : AgentTool {
    override val name: String = "find"
    override val label: String = "find"
    override val description: String =
        "Search for files by glob pattern. Returns matching relative file paths."
    override val parameters: JsonObject = schemaObject {
        required("pattern", schemaString("Glob pattern to match files, e.g. '*.kt', '**/*.json'"))
        optional("path", schemaString("Directory to search in (default: current directory)"))
        optional("limit", schemaInteger("Maximum number of results (default: 1000)", minimum = 1))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val pattern = params["pattern"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Missing required parameter: pattern")
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull ?: "."
        val limit = (params["limit"]?.jsonPrimitive?.intOrNull ?: 1000).coerceAtLeast(1)

        val targetPath = fs.resolve(cwd, rawPath)
        if (!fs.exists(targetPath)) {
            throw IllegalArgumentException("Path not found: $rawPath")
        }

        // Fast path: delegate to native `fd` on real OS filesystems when installed
        if (fs === defaultFileSystem() && fs.isDirectory(targetPath)) {
            tryFd(targetPath, pattern, limit)?.let { return it }
        }

        val regex = globToRegex(pattern)
        val matched = mutableListOf<String>()
        var hitLimit = false
        walkFiles(fs, targetPath) { abs, rel, _ ->
            if (regex.matches(rel) || regex.matches(fs.fileName(abs))) {
                matched += rel
                if (matched.size >= limit) {
                    hitLimit = true
                    return@walkFiles false
                }
            }
            true
        }

        return buildFindResult(matched, pattern, hitLimit, limit)
    }

    private suspend fun tryFd(targetPath: String, pattern: String, limit: Int): AgentToolResult? {
        val normPattern = pattern.replace('\\', '/').removePrefix("./")
        val isPathPattern = '/' in normPattern
        val clientSideMatcher = if (isWindowsPlatform() && isPathPattern) globToRegex(normPattern) else null
        val args = buildList {
            add("--type")
            add("f")
            add("--color=never")
            if (clientSideMatcher != null) {
                // fd < 10.5.1 on Windows has a known bug with --glob --full-path (sharkdp/fd#2067);
                // stream all files from fd and match path globs client-side.
                add("--")
                add("")
            } else {
                add("--glob")
                if (isPathPattern) {
                    add("--full-path")
                }
                add("--max-results")
                add((limit + 1).toString())
                add("--")
                add(normPattern)
            }
        }
        for (binary in FD_BINARIES) {
            val matched = ArrayList<String>(minOf(limit, 256))
            var hitLimit = false
            val streamExit = streamNativeSearchBinary(binary, args, targetPath) { raw ->
                val clean = raw.trim().replace('\\', '/').removePrefix("./")
                if (clean.isNotEmpty() && (clientSideMatcher == null || clientSideMatcher.matches(clean))) {
                    if (matched.size >= limit) {
                        hitLimit = true
                        return@streamNativeSearchBinary false
                    }
                    matched.add(clean)
                }
                true
            }
            if (streamExit != null) {
                if (streamExit != 0 && !(streamExit == 1 && matched.isNotEmpty())) return null
                return buildFindResult(matched, pattern, hitLimit = hitLimit, limit = limit)
            }
            val nativeRes = runNativeSearchBinary(binary, args, targetPath)
            if (nativeRes != null) {
                for (raw in nativeRes.stdout.lineSequence()) {
                    val clean = raw.trim().replace('\\', '/').removePrefix("./")
                    if (clean.isNotEmpty() && (clientSideMatcher == null || clientSideMatcher.matches(clean))) {
                        if (matched.size >= limit) {
                            hitLimit = true
                            break
                        }
                        matched.add(clean)
                    }
                }
                if (nativeRes.exitCode != 0 && !(nativeRes.exitCode == 1 && matched.isNotEmpty())) return null
                return buildFindResult(matched, pattern, hitLimit = hitLimit, limit = limit)
            }
        }
        return null
    }

    private companion object {
        val FD_BINARIES = listOf("fd", "fdfind")
    }

    private fun buildFindResult(
        matched: List<String>,
        pattern: String,
        hitLimit: Boolean,
        limit: Int,
    ): AgentToolResult {
        val text = if (matched.isEmpty()) {
            "No files found matching pattern: $pattern"
        } else {
            buildString {
                append(truncateHead(matched.joinToString("\n")).content)
                if (hitLimit) append("\n\n[$limit results limit reached.]")
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(text)),
            details = buildJsonObject {
                put("count", matched.size)
                put("limitReached", hitLimit)
            },
        )
    }
}

/**
 * Ls tool: lists directory contents sorted alphabetically with `/` suffix for directories.
 */
public class LsTool(
    private val cwd: String,
    private val fs: FileSystem,
) : AgentTool {
    override val name: String = "ls"
    override val label: String = "ls"
    override val description: String =
        "List directory contents. Entries are sorted alphabetically with '/' suffix for directories."
    override val parameters: JsonObject = schemaObject {
        optional("path", schemaString("Directory to list (default: current directory)"))
        optional("limit", schemaInteger("Maximum number of entries to return (default: 500)", minimum = 1))
    }

    override suspend fun execute(
        toolCallId: String,
        params: JsonObject,
        onUpdate: suspend (AgentToolResult) -> Unit,
    ): AgentToolResult {
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull ?: "."
        val limit = (params["limit"]?.jsonPrimitive?.intOrNull ?: 500).coerceAtLeast(1)
        val absPath = fs.resolve(cwd, rawPath)
        if (!fs.exists(absPath)) throw IllegalArgumentException("Path not found: $rawPath")
        if (!fs.isDirectory(absPath)) throw IllegalArgumentException("Not a directory: $rawPath")

        val entries = fs.listDir(absPath)
            .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
        val takeCount = minOf(entries.size, limit)
        var shownCount = 0
        val rawText = if (takeCount == 0) {
            "(empty directory)"
        } else {
            val joined = buildString(minOf(takeCount * 32, DEFAULT_MAX_BYTES)) {
                for (idx in 0 until takeCount) {
                    if (idx > 0) append('\n')
                    val e = entries[idx]
                    append(e.name)
                    if (e.isDirectory) append('/')
                }
            }
            val trunc = truncateHead(joined, maxLines = takeCount, maxBytes = DEFAULT_MAX_BYTES)
            shownCount = trunc.outputLines
            buildString {
                append(trunc.content)
                if (trunc.truncated) {
                    append("\n\n[Output truncated at ${formatSize(DEFAULT_MAX_BYTES)} (${trunc.outputLines} of ${entries.size} entries shown).]")
                } else if (entries.size > limit) {
                    append("\n\n[$limit entries limit reached (${entries.size} total).]")
                }
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(rawText)),
            details = buildJsonObject {
                put("count", shownCount)
                put("total", entries.size)
            },
        )
    }
}

public fun createCodingTools(
    cwd: String,
    fs: FileSystem,
    executor: ProcessExecutor,
): List<AgentTool> {
    val sharedLocks = FileLockRegistry()
    return listOf(
        ReadTool(cwd, fs),
        BashTool(cwd, fs, executor),
        EditTool(cwd, fs, sharedLocks),
        WriteTool(cwd, fs, sharedLocks),
    )
}

public fun createReadOnlyTools(
    cwd: String,
    fs: FileSystem,
): List<AgentTool> = listOf(
    ReadTool(cwd, fs),
    GrepTool(cwd, fs),
    FindTool(cwd, fs),
    LsTool(cwd, fs),
)

public fun createBuiltInTools(
    toolNames: Iterable<String>,
    cwd: String,
    fs: FileSystem,
    executor: ProcessExecutor,
): List<AgentTool> {
    var sharedLocks: FileLockRegistry? = null
    fun locks(): FileLockRegistry = sharedLocks ?: FileLockRegistry().also { sharedLocks = it }
    val seen = LinkedHashSet<String>()
    val result = ArrayList<AgentTool>()
    for (name in toolNames) {
        if (!seen.add(name)) continue
        val tool: AgentTool = when (name) {
            "read" -> ReadTool(cwd, fs)
            "bash" -> BashTool(cwd, fs, executor)
            "powershell" -> PowerShellTool(cwd, fs, executor)
            "edit" -> EditTool(cwd, fs, locks())
            "write" -> WriteTool(cwd, fs, locks())
            "grep" -> GrepTool(cwd, fs)
            "find" -> FindTool(cwd, fs)
            "ls" -> LsTool(cwd, fs)
            else -> continue
        }
        result.add(tool)
    }
    return result
}

public fun createAllBuiltInTools(
    cwd: String,
    fs: FileSystem,
    executor: ProcessExecutor,
): Map<String, AgentTool> {
    val sharedLocks = FileLockRegistry()
    return linkedMapOf(
        "read" to ReadTool(cwd, fs),
        "bash" to BashTool(cwd, fs, executor),
        "powershell" to PowerShellTool(cwd, fs, executor),
        "edit" to EditTool(cwd, fs, sharedLocks),
        "write" to WriteTool(cwd, fs, sharedLocks),
        "grep" to GrepTool(cwd, fs),
        "find" to FindTool(cwd, fs),
        "ls" to LsTool(cwd, fs),
    )
}

public val builtInToolSnippets: Map<String, String> = mapOf(
    "read" to "Read file contents",
    "bash" to "Execute shell commands",
    "powershell" to "Execute PowerShell commands (pwsh / Windows PowerShell)",
    "edit" to "Make precise file edits with exact text replacement",
    "write" to "Create or overwrite files",
    "grep" to "Search file contents for patterns",
    "find" to "Find files by glob pattern",
    "ls" to "List directory contents",
)

public val builtInToolGuidelines: Map<String, List<String>> = mapOf(
    "read" to listOf("Use read to examine files instead of cat or sed."),
    "powershell" to listOf("Use powershell for Windows-native cmdlets, registry, or PowerShell pipelines."),
    "edit" to listOf("Use edit for targeted changes. Each edits[].oldText must uniquely match the file."),
    "write" to listOf("Use write only for new files or complete rewrites."),
    "grep" to listOf("Prefer grep over bash for searching file contents."),
    "find" to listOf("Prefer find over bash for locating files by pattern."),
    "ls" to listOf("Prefer ls over bash for listing directory contents."),
)

private fun hasBinaryNulPrefix(content: String, prefixChars: Int = 8192): Boolean {
    val limit = content.length.coerceAtMost(prefixChars)
    for (i in 0 until limit) {
        if (content[i] == '\u0000') return true
    }
    return false
}

private class GitIgnoreBlock(
    val negated: Boolean,
    val exactAnyNames: Set<String>?,
    val exactDirNames: Set<String>?,
    val extAnySuffixes: Set<String>?,
    val combinedAnyName: Regex?,
    val combinedDirName: Regex?,
    val combinedAnyPath: Regex?,
    val combinedDirPath: Regex?,
) {
    fun matches(name: String, relPath: String, isDir: Boolean): Boolean {
        if (exactAnyNames != null && name in exactAnyNames) return true
        if (isDir && exactDirNames != null && name in exactDirNames) return true
        if (extAnySuffixes != null) {
            val dot = name.lastIndexOf('.')
            if (dot >= 0 && dot + 1 < name.length && name.substring(dot + 1) in extAnySuffixes) return true
        }
        if (combinedAnyName != null && combinedAnyName.matches(name)) return true
        if (isDir && combinedDirName != null && combinedDirName.matches(name)) return true
        if (combinedAnyPath != null && combinedAnyPath.matches(relPath)) return true
        if (isDir && combinedDirPath != null && combinedDirPath.matches(relPath)) return true
        return false
    }
}

private class CompiledGitIgnore(
    private val blocks: List<GitIgnoreBlock>,
) {
    fun isIgnored(name: String, relPath: String, isDir: Boolean): Boolean {
        if (blocks.isEmpty()) return false
        if (blocks.size == 1 && !blocks[0].negated) {
            return blocks[0].matches(name, relPath, isDir)
        }
        var ignored = false
        for (i in blocks.indices) {
            val block = blocks[i]
            // Skip positive block if already ignored, or negated block if not currently ignored
            if (block.negated == !ignored) continue
            if (block.matches(name, relPath, isDir)) {
                ignored = !block.negated
            }
        }
        return ignored
    }

    companion object {
        val EMPTY = CompiledGitIgnore(emptyList())
    }
}

private fun loadRootGitIgnore(fs: FileSystem, rootDir: String): CompiledGitIgnore {
    val giPath = fs.resolve(rootDir, ".gitignore")
    if (!fs.exists(giPath) || !fs.isFile(giPath)) return CompiledGitIgnore.EMPTY
    val text = runCatching { fs.readText(giPath) }.getOrNull() ?: return CompiledGitIgnore.EMPTY

    val blocks = ArrayList<GitIgnoreBlock>(4)
    var curNegated = false
    var hasCur = false
    var exactAny = HashSet<String>()
    var exactDir = HashSet<String>()
    var extAny = HashSet<String>()
    var anyNameParts = ArrayList<String>()
    var dirNameParts = ArrayList<String>()
    var anyPathParts = ArrayList<String>()
    var dirPathParts = ArrayList<String>()

    fun combine(parts: List<String>): Regex? =
        if (parts.isEmpty()) null else runCatching { Regex("^(?:${parts.joinToString("|")})$") }.getOrNull()

    fun flushBlock() {
        if (!hasCur) return
        if (exactAny.isNotEmpty() || exactDir.isNotEmpty() || extAny.isNotEmpty() ||
            anyNameParts.isNotEmpty() || dirNameParts.isNotEmpty() ||
            anyPathParts.isNotEmpty() || dirPathParts.isNotEmpty()
        ) {
            blocks.add(
                GitIgnoreBlock(
                    negated = curNegated,
                    exactAnyNames = exactAny.ifEmpty { null },
                    exactDirNames = exactDir.ifEmpty { null },
                    extAnySuffixes = extAny.ifEmpty { null },
                    combinedAnyName = combine(anyNameParts),
                    combinedDirName = combine(dirNameParts),
                    combinedAnyPath = combine(anyPathParts),
                    combinedDirPath = combine(dirPathParts),
                ),
            )
        }
        exactAny = HashSet()
        exactDir = HashSet()
        extAny = HashSet()
        anyNameParts = ArrayList()
        dirNameParts = ArrayList()
        anyPathParts = ArrayList()
        dirPathParts = ArrayList()
        hasCur = false
    }

    for (rawLine in text.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith('#')) continue
        val negated = line.startsWith('!')
        val body = if (negated) line.substring(1).trim() else line
        if (body.isEmpty()) continue
        val dirOnly = body.endsWith('/')
        val rootAnchored = body.startsWith('/')
        val clean = body.trimStart('/').trimEnd('/')
        if (clean.isEmpty()) continue

        if (hasCur && negated != curNegated) {
            flushBlock()
        }
        curNegated = negated
        hasCur = true

        val hasSlash = rootAnchored || '/' in clean
        val hasWildcard = '*' in clean || '?' in clean || '[' in clean
        when {
            !hasSlash && !hasWildcard && !dirOnly -> exactAny.add(clean)
            !hasSlash && !hasWildcard && dirOnly -> exactDir.add(clean)
            !hasSlash && !dirOnly && clean.startsWith("*.") &&
                clean.length > 2 &&
                clean.indexOf('*', 2) < 0 &&
                clean.indexOf('?', 2) < 0 &&
                clean.indexOf('[', 2) < 0 &&
                clean.indexOf('.', 2) < 0 -> extAny.add(clean.substring(2))
            else -> {
                val patternStr = globToRegexPattern(clean)
                when {
                    !hasSlash && !dirOnly -> anyNameParts.add("(?:$patternStr)")
                    !hasSlash && dirOnly -> dirNameParts.add("(?:$patternStr)")
                    hasSlash && !dirOnly -> anyPathParts.add("(?:$patternStr)")
                    else -> dirPathParts.add("(?:$patternStr)")
                }
            }
        }
    }
    flushBlock()
    return if (blocks.isEmpty()) CompiledGitIgnore.EMPTY else CompiledGitIgnore(blocks)
}

/**
 * Ripgrep exit codes:
 * - 0: matches found
 * - 1: no matches found
 * - 2: either a fatal CLI/regex syntax error (no matches and no `summary` JSON event emitted) OR
 *      a completed search that encountered a partial I/O / permission / broken-symlink error
 *      (`matchCount > 0 || sawSummary`). Only the former should fall back to Kotlin search.
 */
internal fun isAcceptableRgExitCode(exitCode: Int, matchCount: Int, sawSummary: Boolean): Boolean =
    exitCode == 0 || exitCode == 1 || (exitCode == 2 && (matchCount > 0 || sawSummary))

private fun joinCanonicalChild(parentCanonical: String, sep: Char, childName: String): String = when {
    parentCanonical.isEmpty() -> childName
    parentCanonical.endsWith(sep) -> "$parentCanonical$childName"
    else -> "$parentCanonical$sep$childName"
}

/**
 * Lazy iterative DFS traversal with early-stop callback, symlink cycle guard, default ignored directories,
 * and compiled root `.gitignore` filtering. Uses [DirectoryScanner] when available to avoid per-directory
 * `realPath()` syscalls on regular directories and per-file `fileSize()` stats in [GrepTool].
 * Marked `inline` so suspending callers (e.g. batched parallel grep) can suspend and halt traversal immediately.
 */
private inline fun walkFiles(
    fs: FileSystem,
    root: String,
    onFile: (absPath: String, relPath: String, fileSize: Long) -> Boolean,
) {
    if (fs.isFile(root)) {
        onFile(root, fs.fileName(root), -1L)
        return
    }
    val gitIgnore = loadRootGitIgnore(fs, root)
    val rootCanonical = fs.realPath(root)
    val visitedDirs = HashSet<String>()
    visitedDirs.add(rootCanonical)
    val scanner = fs.directoryScanner()

    if (scanner != null) {
        val canonicalSep = if ('\\' in rootCanonical) '\\' else '/'
        val dirStack = ArrayDeque<Triple<String, String, String>>()
        dirStack.addLast(Triple(root, "", rootCanonical))

        while (dirStack.isNotEmpty()) {
            val (dirPath, relPrefix, canonicalParent) = dirStack.removeLast()
            val entries = runCatching { scanner.listDirForWalk(dirPath) }.getOrDefault(emptyList())
                .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }

            val subFrames = ArrayList<Triple<String, String, String>>(entries.size)
            for (entry in entries) {
                val rel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
                if (entry.isDirectory) {
                    if (entry.name in DEFAULT_IGNORED_DIRS) continue
                    if (gitIgnore.isIgnored(entry.name, rel, isDir = true)) continue
                    val canonical = if (entry.isSymbolicLink) {
                        fs.realPath(entry.path)
                    } else {
                        joinCanonicalChild(canonicalParent, canonicalSep, entry.name)
                    }
                    if (!visitedDirs.add(canonical)) continue
                    subFrames.add(Triple(entry.path, rel, canonical))
                } else {
                    if (gitIgnore.isIgnored(entry.name, rel, isDir = false)) continue
                    if (!onFile(entry.path, rel, entry.size)) return
                }
            }
            for (i in subFrames.lastIndex downTo 0) {
                dirStack.addLast(subFrames[i])
            }
        }
        return
    }

    val dirStack = ArrayDeque<Pair<String, String>>()
    dirStack.addLast(root to "")

    while (dirStack.isNotEmpty()) {
        val (dirPath, relPrefix) = dirStack.removeLast()
        val entries = runCatching { fs.listDir(dirPath) }.getOrDefault(emptyList())
            .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }

        val subFrames = ArrayList<Pair<dev.pi.coding.platform.DirEntry, String>>(entries.size)
        for (entry in entries) {
            val rel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
            if (entry.isDirectory) {
                if (entry.name in DEFAULT_IGNORED_DIRS) continue
                if (gitIgnore.isIgnored(entry.name, rel, isDir = true)) continue
                val canonical = fs.realPath(entry.path)
                if (!visitedDirs.add(canonical)) continue
                subFrames.add(entry to rel)
            } else {
                if (gitIgnore.isIgnored(entry.name, rel, isDir = false)) continue
                if (!onFile(entry.path, rel, -1L)) return
            }
        }
        for (i in subFrames.lastIndex downTo 0) {
            val (entry, rel) = subFrames[i]
            dirStack.addLast(entry.path to rel)
        }
    }
}

internal fun globToRegex(glob: String): Regex = Regex("^${globToRegexPattern(glob)}$")

private fun globToRegexPattern(glob: String): String {
    val norm = glob.replace('\\', '/')
    val sb = StringBuilder()
    var i = 0
    while (i < norm.length) {
        val c = norm[i]
        when {
            c == '*' && i + 1 < norm.length && norm[i + 1] == '*' -> {
                if (i + 2 < norm.length && norm[i + 2] == '/') {
                    sb.append("(?:.*/)?")
                    i += 3
                } else {
                    sb.append(".*")
                    i += 2
                }
            }
            c == '*' -> {
                sb.append("[^/]*")
                i++
            }
            c == '?' -> {
                sb.append("[^/]")
                i++
            }
            c == '[' -> {
                val close = norm.indexOf(']', i + 1)
                if (close > i + 1) {
                    val inner = norm.substring(i + 1, close)
                    sb.append('[')
                    var k = 0
                    if (inner.startsWith('!') || inner.startsWith('^')) {
                        sb.append('^')
                        k = 1
                    }
                    while (k < inner.length) {
                        val ch = inner[k]
                        if (ch == '\\' || ch == '[') sb.append('\\')
                        sb.append(ch)
                        k++
                    }
                    sb.append(']')
                    i = close + 1
                } else {
                    sb.append("\\[")
                    i++
                }
            }
            c == '{' -> {
                val close = norm.indexOf('}', i + 1)
                if (close > i + 1 && ',' in norm.substring(i + 1, close)) {
                    val alts = norm.substring(i + 1, close).split(',')
                    sb.append("(?:")
                    alts.forEachIndexed { idx, alt ->
                        if (idx > 0) sb.append('|')
                        sb.append(globToRegexPattern(alt))
                    }
                    sb.append(')')
                    i = close + 1
                } else {
                    sb.append("\\{")
                    i++
                }
            }
            c in ".^$+{}[]()|\\" -> {
                sb.append('\\').append(c)
                i++
            }
            else -> {
                sb.append(c)
                i++
            }
        }
    }
    return sb.toString()
}
