package dev.pik.coding.tools

import dev.pik.agent.AgentTool
import dev.pik.agent.AgentToolResult
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.TextContent
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.PositionedFiles
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.ShellKind
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.directoryScanner
import dev.pik.coding.platform.ioDispatcher
import dev.pik.coding.platform.isWindowsPlatform
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.runNativeSearchBinary
import dev.pik.coding.platform.streamNativeSearchBinary
import dev.pik.coding.resources.DEFAULT_MAX_IMAGE_READ_BYTES
import dev.pik.coding.resources.ImageSniffResult
import dev.pik.coding.resources.LoadedAttachment
import dev.pik.coding.resources.loadMultimodalFile
import dev.pik.coding.resources.sniffImageFormat
import dev.pik.schema.schemaArray
import dev.pik.schema.schemaBoolean
import dev.pik.schema.schemaInteger
import dev.pik.schema.schemaObject
import dev.pik.schema.schemaString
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
                put("truncation", PikAiJson.encodeToJsonElement(TruncationResult.serializer(), truncation))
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

    private val mapLock: PikLock = createPikLock()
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
            fs.writeAtomicText(absPath, content)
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
                val parsed = PikAiJson.parseToJsonElement(rawEdits.content)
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
            createSpillFile = { fs.createTempFile("pik-bash-", ".log") },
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
            fullOutputPath = fs.createTempFile("pik-bash-", ".log")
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
            createSpillFile = { fs.createTempFile("pik-pwsh-", ".log") },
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
            fullOutputPath = fs.createTempFile("pik-pwsh-", ".log")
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

        // Promote literal-only regex patterns (when literal=false, the default) to the raw-byte
        // ByteNeedleMatcher & substring fast path, preserving exact regex semantics.
        val promotedLiteral: String? = if (literal) pattern else extractExactLiteralFromRegex(pattern)
        val effectiveLiteral = promotedLiteral != null
        val effectivePattern = promotedLiteral ?: pattern
        val regexOptions = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val lineRegex = if (effectiveLiteral) null else Regex(pattern, regexOptions)
        val prefilterRegex = if (effectiveLiteral) null else Regex(pattern, regexOptions + RegexOption.MULTILINE)
        val globMatcher = glob?.let(::compileGlobMatcher)
        val walkHint = glob?.let(::extractGlobWalkHint)
        val positioned = fs.positionedFiles()
        // Raw UTF-8 byte prefilter for literal searches (exact UTF-8 bytes for case-sensitive,
        // ASCII-lowercased bytes for ASCII case-insensitive): skips UTF-8 decoding & String alloc on non-matching files.
        val rawLiteralNeedle: ByteArray? = if (effectiveLiteral && positioned != null && effectivePattern.isNotEmpty()) {
            if (!ignoreCase) {
                effectivePattern.encodeToByteArray()
            } else if (effectivePattern.all { it.code < 0x80 }) {
                ByteArray(effectivePattern.length) { idx ->
                    val c = effectivePattern[idx].code
                    (if (c in 'A'.code..'Z'.code) c + 32 else c).toByte()
                }
            } else {
                null
            }
        } else {
            null
        }
        val rawAsciiIgnoreCase = ignoreCase && rawLiteralNeedle != null
        val regexPrefilterStrings: List<String>? = if (!effectiveLiteral) {
            extractRegexPrefilterNeedles(pattern)
        } else {
            null
        }
        val rawPrefilterMatcher: BytePrefilter? = if (rawLiteralNeedle != null) {
            SingleBytePrefilter(ByteNeedleMatcher(rawLiteralNeedle, rawAsciiIgnoreCase))
        } else if (positioned != null && regexPrefilterStrings != null && regexPrefilterStrings.isNotEmpty()) {
            val matchers = ArrayList<ByteNeedleMatcher>(regexPrefilterStrings.size)
            var allValid = true
            for (s in regexPrefilterStrings) {
                val bytes = if (!ignoreCase) {
                    s.encodeToByteArray()
                } else if (s.all { it.code < 0x80 }) {
                    ByteArray(s.length) { idx ->
                        val c = s[idx].code
                        (if (c in 'A'.code..'Z'.code) c + 32 else c).toByte()
                    }
                } else {
                    allValid = false
                    break
                }
                matchers.add(ByteNeedleMatcher(bytes, ignoreCase))
            }
            if (allValid && matchers.size == 1) {
                SingleBytePrefilter(matchers[0])
            } else if (allValid && matchers.size > 1) {
                MultiBytePrefilter(matchers.toTypedArray())
            } else {
                null
            }
        } else {
            null
        }
        // Lazily allocated per-worker scratch buffers reused across all 64-file batches
        val workerHolders: Array<Array<ByteArray>?>? = if (rawPrefilterMatcher != null) {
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
                        pattern = effectivePattern,
                        literal = effectiveLiteral,
                        ignoreCase = ignoreCase,
                        lineRegex = lineRegex,
                        prefilterRegex = prefilterRegex,
                        context = context,
                        remainingLimit = remaining,
                        positioned = positioned,
                        rawNeedleMatcher = rawPrefilterMatcher,
                        regexPrefilterStrings = regexPrefilterStrings,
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
                        async(ioDispatcher()) {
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
                                        pattern = effectivePattern,
                                        literal = effectiveLiteral,
                                        ignoreCase = ignoreCase,
                                        lineRegex = lineRegex,
                                        prefilterRegex = prefilterRegex,
                                        context = context,
                                        remainingLimit = remaining,
                                        positioned = positioned,
                                        rawNeedleMatcher = rawPrefilterMatcher,
                                        regexPrefilterStrings = regexPrefilterStrings,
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
        walkFiles(fs, targetPath, walkHint) { absFile, relFile, knownSize ->
            if (globMatcher != null && !globMatcher.matches(relFile) && !globMatcher.matches(fs.fileName(absFile))) {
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

            val obj = runCatching { PikAiJson.parseToJsonElement(rawLine).jsonObject }.getOrNull() ?: return true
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
        rawNeedleMatcher: BytePrefilter? = null,
        regexPrefilterStrings: List<String>? = null,
        scratchHolder: Array<ByteArray>? = null,
    ): FileScanResult {
        if (fileSize > GREP_STREAM_THRESHOLD_BYTES) {
            var binaryChecked = false
            if (positioned != null && rawNeedleMatcher != null && scratchHolder != null) {
                val mayMatch = streamingRawBytesPrefilter(positioned, absFile, rawNeedleMatcher, scratchHolder)
                if (mayMatch == false) return EMPTY_FILE_SCAN
                if (mayMatch == true) binaryChecked = true
            }
            return scanFileStreaming(
                absFile, relFile, pattern, literal, ignoreCase, lineRegex, context, remainingLimit,
                positioned = positioned,
                binaryAlreadyChecked = binaryChecked,
            )
        }
        val rawContent: String = if (positioned != null && rawNeedleMatcher != null && scratchHolder != null) {
            when (
                val loaded = readRawBytesAndPrefilter(
                    positioned = positioned,
                    absFile = absFile,
                    hintSize = fileSize,
                    matcher = rawNeedleMatcher,
                    scratchHolder = scratchHolder,
                )
            ) {
                is String -> loaded
                RAW_PREFILTER_TOO_LARGE -> {
                    val mayMatch = streamingRawBytesPrefilter(positioned, absFile, rawNeedleMatcher, scratchHolder)
                    if (mayMatch == false) return EMPTY_FILE_SCAN
                    return scanFileStreaming(
                        absFile, relFile, pattern, literal, ignoreCase, lineRegex, context, remainingLimit,
                        positioned = positioned,
                        binaryAlreadyChecked = (mayMatch == true),
                    )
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
            if (regexPrefilterStrings != null && regexPrefilterStrings.isNotEmpty()) {
                var anyHit = false
                for (needle in regexPrefilterStrings) {
                    if (text.indexOf(needle, ignoreCase = ignoreCase) >= 0) {
                        anyHit = true
                        break
                    }
                }
                if (!anyHit) return EMPTY_FILE_SCAN
            }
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

    private fun extractExactLiteralFromRegex(pattern: String): String? {
        if (pattern.isEmpty()) return ""
        var sb: StringBuilder? = null
        var i = 0
        val len = pattern.length
        while (i < len) {
            val ch = pattern[i]
            when (ch) {
                '.', '^', '$', '*', '+', '?', '(', ')', '[', ']', '{', '}', '|', '\r', '\n' -> return null
                '\\' -> {
                    if (i + 1 >= len) return null
                    val next = pattern[i + 1]
                    // Only unescape literal punctuation; reject character classes (\d, \w, \s), anchors (\b, \A),
                    // backreferences (\1), unicode/hex escapes, and control sequences (\n, \r, \t).
                    val isSafeEscapedLiteral = when (next) {
                        '.', '^', '$', '*', '+', '?', '(', ')', '[', ']', '{', '}', '|', '\\', '/', '-', ':', '_', ' ' -> true
                        else -> false
                    }
                    if (!isSafeEscapedLiteral) return null
                    if (sb == null) {
                        sb = StringBuilder(len)
                        sb.append(pattern, 0, i)
                    }
                    sb.append(next)
                    i += 2
                }
                else -> {
                    sb?.append(ch)
                    i++
                }
            }
        }
        return sb?.toString() ?: pattern
    }

    /**
     * Sound necessary-condition literal prefilter extractor for regex patterns (e.g.,
     * `TODO|FIXME` -> `["TODO", "FIXME"]`, `fun\s+create\w+` -> `["create"]`).
     * Every match of [pattern] MUST contain at least one returned literal; returns `null`
     * conservatively whenever inline flags, backreferences, or unanchored branches are present.
     */
    private fun extractRegexPrefilterNeedles(pattern: String): List<String>? {
        if (pattern.isEmpty() || "\\Q" in pattern) return null
        var pIdx = pattern.indexOf("(?")
        while (pIdx >= 0) {
            if (pIdx + 2 >= pattern.length || pattern[pIdx + 2] != ':') return null
            pIdx = pattern.indexOf("(?", pIdx + 2)
        }

        var core = pattern
        while (core.length >= 2 && core.startsWith('(') && core.endsWith(')')) {
            var depth = 0
            var inClass = false
            var escaped = false
            var closesAtEnd = true
            for (i in 0 until core.length - 1) {
                val c = core[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (c == '\\') {
                    escaped = true
                    continue
                }
                if (inClass) {
                    if (c == ']') inClass = false
                    continue
                }
                when (c) {
                    '[' -> inClass = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) {
                            closesAtEnd = false
                            break
                        }
                    }
                }
            }
            if (!closesAtEnd || depth != 1) break
            core = if (core.startsWith("(?:")) core.substring(3, core.length - 1) else core.substring(1, core.length - 1)
        }

        val branches = ArrayList<String>(4)
        var depth = 0
        var inClass = false
        var escaped = false
        var branchStart = 0
        for (i in core.indices) {
            val c = core[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\') {
                escaped = true
                continue
            }
            if (inClass) {
                if (c == ']') inClass = false
                continue
            }
            when (c) {
                '[' -> inClass = true
                '(' -> depth++
                ')' -> if (depth > 0) depth--
                '|' -> if (depth == 0) {
                    branches.add(core.substring(branchStart, i))
                    branchStart = i + 1
                    if (branches.size > 8) return null
                }
            }
        }
        branches.add(core.substring(branchStart))
        if (branches.size > 8) return null

        val needles = ArrayList<String>(branches.size)
        for (br in branches) {
            val best = extractLongestRequiredLiteral(br) ?: return null
            if (best !in needles) needles.add(best)
        }
        return needles.ifEmpty { null }
    }

    private fun extractLongestRequiredLiteral(branch: String): String? {
        var best = ""
        val cur = StringBuilder()
        fun flush() {
            if (cur.length > best.length) best = cur.toString()
            cur.setLength(0)
        }
        fun isOptionalQuantifierAt(pos: Int): Boolean {
            if (pos >= branch.length) return false
            return when (branch[pos]) {
                '*', '?' -> true
                '{' -> pos + 1 < branch.length && branch[pos + 1] == '0'
                else -> false
            }
        }

        var i = 0
        val len = branch.length
        while (i < len) {
            val c = branch[i]
            when (c) {
                '[' -> {
                    flush()
                    i++
                    if (i < len && branch[i] == '^') i++
                    if (i < len && branch[i] == ']') i++
                    while (i < len && branch[i] != ']') {
                        if (branch[i] == '\\') i += 2 else i++
                    }
                    if (i < len) i++
                }
                '(' -> {
                    flush()
                    var d = 1
                    var inC = false
                    i++
                    while (i < len && d > 0) {
                        val ch = branch[i]
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (inC) {
                            if (ch == ']') inC = false
                        } else when (ch) {
                            '[' -> inC = true
                            '(' -> d++
                            ')' -> d--
                        }
                        i++
                    }
                }
                '.', '^', '$', '*', '+', '?', '{', '}', ')', ']', '|' -> {
                    flush()
                    i++
                }
                '\\' -> {
                    if (i + 1 >= len) {
                        flush()
                        break
                    }
                    val next = branch[i + 1]
                    val isSafeLit = when (next) {
                        '.', '^', '$', '*', '+', '?', '(', ')', '[', ']', '{', '}', '|', '\\', '/', '-', ':', '_', ' ' -> true
                        else -> false
                    }
                    if (isSafeLit) {
                        if (isOptionalQuantifierAt(i + 2)) {
                            flush()
                        } else {
                            cur.append(next)
                        }
                        i += 2
                    } else {
                        flush()
                        i += when (next) {
                            'u' -> if (i + 5 < len) 6 else 2
                            'x' -> if (i + 3 < len) 4 else 2
                            'p', 'P' -> {
                                val close = branch.indexOf('}', i + 2)
                                if (close > i + 2) close - i + 1 else 2
                            }
                            else -> 2
                        }
                    }
                }
                else -> {
                    if (isOptionalQuantifierAt(i + 1)) {
                        flush()
                    } else {
                        cur.append(c)
                    }
                    i++
                }
            }
        }
        flush()
        return best.takeIf { it.length >= 2 }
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
        positioned: PositionedFiles? = null,
        binaryAlreadyChecked: Boolean = false,
    ): FileScanResult {
        if (positioned != null && !binaryAlreadyChecked) {
            val binaryProbe = ByteArray(8192)
            var probed = 0
            var isBinary = false
            runCatching {
                positioned.readChunks(absFile, 0L, binaryProbe) { n ->
                    val limitCheck = minOf(n, 8192 - probed)
                    for (i in 0 until limitCheck) {
                        if (binaryProbe[i] == 0.toByte()) {
                            isBinary = true
                            return@readChunks false
                        }
                    }
                    probed += limitCheck
                    probed < 8192
                }
            }
            if (isBinary) return EMPTY_FILE_SCAN
        }
        val out = mutableListOf<GrepEntry>()
        var matches = 0
        val beforeWindow = if (context > 0) ArrayDeque<Pair<Int, String>>(context + 1) else null
        var afterRemaining = 0
        var lastEmittedLine = -1
        var lineNumber = 0
        var binaryPrefixCheckedChars = if (positioned != null || binaryAlreadyChecked) 8192 else 0

        runCatching {
            fs.forEachLine(absFile) { line ->
                lineNumber++
                if (binaryPrefixCheckedChars < 8192) {
                    val remain = 8192 - binaryPrefixCheckedChars
                    if (hasBinaryNulPrefix(line, remain)) return@forEachLine false
                    binaryPrefixCheckedChars += line.length + 1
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
        matcher: BytePrefilter,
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
        if (!matcher.contains(accBuf, total)) {
            return RAW_PREFILTER_NO_MATCH
        }
        return accBuf.decodeToString(0, total)
    }

    /**
     * Streams a large (>256 KB) file in fixed raw chunks with needle-1 overlap so non-matching or
     * binary files are rejected without UTF-8 decoding or per-line String allocation.
     * Returns `true` if a match was found (caller proceeds to line scan), `false` if definitively
     * no match or binary, or `null` if an I/O error occurred (caller falls back).
     */
    private fun streamingRawBytesPrefilter(
        positioned: PositionedFiles,
        absFile: String,
        matcher: BytePrefilter,
        scratchHolder: Array<ByteArray>,
    ): Boolean? {
        val readBuf = scratchHolder[0]
        val overlap = (matcher.maxLength - 1).coerceAtLeast(0)
        val neededWindow = overlap + readBuf.size
        var winBuf = scratchHolder[1]
        if (winBuf.size < neededWindow) {
            winBuf = ByteArray(neededWindow)
            scratchHolder[1] = winBuf
        }
        var carry = 0
        var totalScanned = 0L
        var foundBinary = false
        var foundMatch = false
        try {
            positioned.readChunks(absFile, 0L, readBuf) { n ->
                if (totalScanned < 8192L) {
                    val nulEnd = minOf(n.toLong(), 8192L - totalScanned).toInt()
                    for (i in 0 until nulEnd) {
                        if (readBuf[i] == 0.toByte()) {
                            foundBinary = true
                            return@readChunks false
                        }
                    }
                }
                totalScanned += n.toLong()
                if (!foundMatch) {
                    readBuf.copyInto(winBuf, destinationOffset = carry, startIndex = 0, endIndex = n)
                    val validLen = carry + n
                    if (matcher.contains(winBuf, validLen)) {
                        foundMatch = true
                        if (totalScanned >= 8192L) return@readChunks false
                    } else if (overlap > 0) {
                        val keep = minOf(overlap, validLen)
                        winBuf.copyInto(winBuf, destinationOffset = 0, startIndex = validLen - keep, endIndex = validLen)
                        carry = keep
                    } else {
                        carry = 0
                    }
                } else if (totalScanned >= 8192L) {
                    return@readChunks false
                }
                true
            }
        } catch (_: Throwable) {
            return null
        }
        if (foundBinary) return false
        return foundMatch
    }

    private sealed interface BytePrefilter {
        val maxLength: Int
        fun contains(haystack: ByteArray, hayLen: Int): Boolean
    }

    private class SingleBytePrefilter(private val matcher: ByteNeedleMatcher) : BytePrefilter {
        override val maxLength: Int get() = matcher.length
        override fun contains(haystack: ByteArray, hayLen: Int): Boolean = matcher.contains(haystack, hayLen)
    }

    private class MultiBytePrefilter(private val matchers: Array<ByteNeedleMatcher>) : BytePrefilter {
        override val maxLength: Int = matchers.maxOfOrNull { it.length } ?: 0
        override fun contains(haystack: ByteArray, hayLen: Int): Boolean {
            for (i in matchers.indices) {
                if (matchers[i].contains(haystack, hayLen)) return true
            }
            return false
        }
    }

    /**
     * Linear-time raw byte substring matcher: Boyer-Moore-Horspool with a mismatch-guard byte
     * for high-throughput skipping on typical text and an automatic KMP fallback guaranteeing
     * strict O(N) worst-case time on periodic adversarial needles.
     */
    private class ByteNeedleMatcher(
        private val needle: ByteArray,
        private val asciiIgnoreCase: Boolean,
    ) {
        val length: Int get() = needle.size
        private val shift = IntArray(256) { needle.size }
        private val guardIdx: Int
        private val lps: IntArray by lazy(LazyThreadSafetyMode.PUBLICATION) { buildKmpLps() }

        init {
            val nLen = needle.size
            for (k in 0 until nLen - 1) {
                val dist = nLen - 1 - k
                val b = needle[k].toInt() and 0xFF
                shift[b] = dist
                if (asciiIgnoreCase && b in 'a'.code..'z'.code) {
                    shift[b - 32] = dist
                }
            }
            var g = 0
            if (nLen >= 2) {
                val lastB = needle[nLen - 1]
                for (k in nLen - 2 downTo 0) {
                    if (needle[k] != lastB) {
                        g = k
                        break
                    }
                }
            }
            guardIdx = g
        }

        private fun buildKmpLps(): IntArray {
            val nLen = needle.size
            val table = IntArray(nLen)
            var len = 0
            var i = 1
            while (i < nLen) {
                if (needle[i] == needle[len]) {
                    len++
                    table[i] = len
                    i++
                } else if (len != 0) {
                    len = table[len - 1]
                } else {
                    table[i] = 0
                    i++
                }
            }
            return table
        }

        private fun containsKmpFrom(haystack: ByteArray, hayLen: Int, startPos: Int): Boolean {
            val nLen = needle.size
            val table = lps
            var i = startPos
            var j = 0
            if (!asciiIgnoreCase) {
                while (i < hayLen) {
                    if (haystack[i] == needle[j]) {
                        i++
                        j++
                        if (j == nLen) return true
                    } else if (j != 0) {
                        j = table[j - 1]
                    } else {
                        i++
                    }
                }
                return false
            }
            while (i < hayLen) {
                var hb = haystack[i].toInt() and 0xFF
                if (hb in 'A'.code..'Z'.code) hb += 32
                if (hb == (needle[j].toInt() and 0xFF)) {
                    i++
                    j++
                    if (j == nLen) return true
                } else if (j != 0) {
                    j = table[j - 1]
                } else {
                    i++
                }
            }
            return false
        }

        fun contains(haystack: ByteArray, hayLen: Int): Boolean {
            val nLen = needle.size
            if (nLen == 0) return true
            if (nLen > hayLen) return false
            if (nLen == 1) {
                val b0 = needle[0]
                if (!asciiIgnoreCase) {
                    for (i in 0 until hayLen) if (haystack[i] == b0) return true
                    return false
                }
                val lo = b0.toInt() and 0xFF
                val hi = if (lo in 'a'.code..'z'.code) lo - 32 else lo
                for (i in 0 until hayLen) {
                    val c = haystack[i].toInt() and 0xFF
                    if (c == lo || c == hi) return true
                }
                return false
            }

            val limit = hayLen - nLen
            val lastOff = nLen - 1
            val gIdx = guardIdx
            val kmpBudget = hayLen.toLong() * 2L
            var innerWork = 0L
            var i = 0
            if (!asciiIgnoreCase) {
                val lastB = needle[lastOff]
                val guardB = needle[gIdx]
                while (i <= limit) {
                    val hbLast = haystack[i + lastOff]
                    if (hbLast == lastB && haystack[i + gIdx] == guardB) {
                        var j = 0
                        while (j < lastOff && haystack[i + j] == needle[j]) j++
                        innerWork += j + 1
                        if (j == lastOff) return true
                        if (innerWork > kmpBudget) return containsKmpFrom(haystack, hayLen, i)
                    }
                    i += shift[hbLast.toInt() and 0xFF]
                }
                return false
            }

            val lastLo = needle[lastOff].toInt() and 0xFF
            val lastHi = if (lastLo in 'a'.code..'z'.code) lastLo - 32 else lastLo
            val guardLo = needle[gIdx].toInt() and 0xFF
            val guardHi = if (guardLo in 'a'.code..'z'.code) guardLo - 32 else guardLo
            while (i <= limit) {
                val rawLast = haystack[i + lastOff].toInt() and 0xFF
                if (rawLast == lastLo || rawLast == lastHi) {
                    val rawGuard = haystack[i + gIdx].toInt() and 0xFF
                    if (rawGuard == guardLo || rawGuard == guardHi) {
                        var j = 0
                        while (j < lastOff) {
                            var hb = haystack[i + j].toInt() and 0xFF
                            if (hb in 'A'.code..'Z'.code) hb += 32
                            if (hb != (needle[j].toInt() and 0xFF)) break
                            j++
                        }
                        innerWork += j + 1
                        if (j == lastOff) return true
                        if (innerWork > kmpBudget) return containsKmpFrom(haystack, hayLen, i)
                    }
                }
                i += shift[rawLast]
            }
            return false
        }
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

        val matcher = compileGlobMatcher(pattern)
        val walkHint = extractGlobWalkHint(pattern)
        val matched = mutableListOf<String>()
        var hitLimit = false
        walkFiles(fs, targetPath, walkHint) { abs, rel, _ ->
            if (matcher.matches(rel) || matcher.matches(fs.fileName(abs))) {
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
        val clientSideMatcher = if (isWindowsPlatform() && isPathPattern) compileGlobMatcher(normPattern) else null
        val walkHint = if (clientSideMatcher != null) extractGlobWalkHint(normPattern) else null
        val fdDirPrefix = walkHint?.literalDirSegments?.takeIf { it.isNotEmpty() }?.joinToString("/")
        val args = buildList {
            add("--type")
            add("f")
            add("--color=never")
            if (clientSideMatcher != null) {
                // fd < 10.5.1 on Windows has a known bug with --glob --full-path (sharkdp/fd#2067);
                // stream files from fd (narrowed to literal dir prefix and leaf extension when possible) and match client-side.
                if (walkHint?.maxDepth != null) {
                    add("--max-depth")
                    add((walkHint.maxDepth + 1).toString())
                }
                val lastSlash = normPattern.lastIndexOf('/')
                val leafPat = if (lastSlash >= 0) normPattern.substring(lastSlash + 1) else normPattern
                if (leafPat.startsWith("*.") && leafPat.length > 2 &&
                    '*' !in leafPat.substring(2) && '?' !in leafPat && '[' !in leafPat && '{' !in leafPat
                ) {
                    add("--extension")
                    add(leafPat.substring(2))
                }
                add("--")
                add("")
                if (fdDirPrefix != null) {
                    add(fdDirPrefix)
                }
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
    val anyNameMatchers: List<CompiledGlob>?,
    val dirNameMatchers: List<CompiledGlob>?,
    val anyPathMatchers: List<CompiledGlob>?,
    val dirPathMatchers: List<CompiledGlob>?,
) {
    fun matches(name: String, relPath: String, isDir: Boolean): Boolean {
        if (exactAnyNames != null && name in exactAnyNames) return true
        if (isDir && exactDirNames != null && name in exactDirNames) return true
        if (extAnySuffixes != null) {
            val dot = name.lastIndexOf('.')
            if (dot >= 0 && dot + 1 < name.length && name.substring(dot + 1) in extAnySuffixes) return true
        }
        if (anyNameMatchers != null) {
            for (m in anyNameMatchers) if (m.matches(name)) return true
        }
        if (isDir && dirNameMatchers != null) {
            for (m in dirNameMatchers) if (m.matches(name)) return true
        }
        if (anyPathMatchers != null) {
            for (m in anyPathMatchers) if (m.matches(relPath)) return true
        }
        if (isDir && dirPathMatchers != null) {
            for (m in dirPathMatchers) if (m.matches(relPath)) return true
        }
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
    var anyNameMatchers = ArrayList<CompiledGlob>()
    var dirNameMatchers = ArrayList<CompiledGlob>()
    var anyPathMatchers = ArrayList<CompiledGlob>()
    var dirPathMatchers = ArrayList<CompiledGlob>()

    fun flushBlock() {
        if (!hasCur) return
        if (exactAny.isNotEmpty() || exactDir.isNotEmpty() || extAny.isNotEmpty() ||
            anyNameMatchers.isNotEmpty() || dirNameMatchers.isNotEmpty() ||
            anyPathMatchers.isNotEmpty() || dirPathMatchers.isNotEmpty()
        ) {
            blocks.add(
                GitIgnoreBlock(
                    negated = curNegated,
                    exactAnyNames = exactAny.ifEmpty { null },
                    exactDirNames = exactDir.ifEmpty { null },
                    extAnySuffixes = extAny.ifEmpty { null },
                    anyNameMatchers = anyNameMatchers.ifEmpty { null },
                    dirNameMatchers = dirNameMatchers.ifEmpty { null },
                    anyPathMatchers = anyPathMatchers.ifEmpty { null },
                    dirPathMatchers = dirPathMatchers.ifEmpty { null },
                ),
            )
        }
        exactAny = HashSet()
        exactDir = HashSet()
        extAny = HashSet()
        anyNameMatchers = ArrayList()
        dirNameMatchers = ArrayList()
        anyPathMatchers = ArrayList()
        dirPathMatchers = ArrayList()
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
                val compiled = compileGlobMatcher(clean)
                when {
                    !hasSlash && !dirOnly -> anyNameMatchers.add(compiled)
                    !hasSlash && dirOnly -> dirNameMatchers.add(compiled)
                    hasSlash && !dirOnly -> anyPathMatchers.add(compiled)
                    else -> dirPathMatchers.add(compiled)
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
private data class GlobWalkHint(
    val literalDirSegments: List<String>,
    val maxDepth: Int?, // max directory recursion depth BELOW the narrowed start directory (0 = files directly in startDir only)
)

/**
 * Extracts safe leading literal directory segments and optional max recursion depth from a path
 * glob (e.g. `packages/pkg25/src/File?.kt` or `packages/pkg25/src` with wildcard leaf -> prefix
 * `["packages","pkg25","src"]`, maxDepth `0`).
 * Never narrows bare filename globs or segments containing wildcards, braces, or `..`.
 */
private fun extractGlobWalkHint(glob: String): GlobWalkHint? {
    val norm = glob.replace('\\', '/').removePrefix("./")
    if ('/' !in norm) return null
    val segments = norm.split('/')
    if (segments.size < 2) return null
    val literalDirs = ArrayList<String>()
    var i = 0
    while (i < segments.lastIndex) {
        val seg = segments[i]
        if (seg.isEmpty() || seg == "." || seg == ".." ||
            '*' in seg || '?' in seg || '[' in seg || '{' in seg || '}' in seg
        ) {
            break
        }
        literalDirs.add(seg)
        i++
    }
    val remainingHasDoubleStar = (i until segments.size).any { "**" in segments[it] }
    val remainingHasBraceSlash = run {
        val tail = segments.subList(i, segments.size).joinToString("/")
        '{' in tail && '/' in tail
    }
    val maxDepth = if (!remainingHasDoubleStar && !remainingHasBraceSlash) {
        (segments.lastIndex - i).coerceAtLeast(0)
    } else {
        null
    }
    if (literalDirs.isEmpty() && maxDepth == null) return null
    return GlobWalkHint(literalDirs, maxDepth)
}

private inline fun walkFiles(
    fs: FileSystem,
    root: String,
    walkHint: GlobWalkHint? = null,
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

    var startDir = root
    var startRelPrefix = ""
    var startCanonical = rootCanonical
    if (walkHint != null && walkHint.literalDirSegments.isNotEmpty()) {
        for (seg in walkHint.literalDirSegments) {
            val relSoFar = if (startRelPrefix.isEmpty()) seg else "$startRelPrefix/$seg"
            if (seg in DEFAULT_IGNORED_DIRS) return
            if (gitIgnore.isIgnored(seg, relSoFar, isDir = true)) return
            val nextDir = fs.resolve(startDir, seg)
            if (!fs.exists(nextDir) || !fs.isDirectory(nextDir)) return
            val nextCanonical = fs.realPath(nextDir)
            if (!visitedDirs.add(nextCanonical)) return
            startDir = nextDir
            startRelPrefix = relSoFar
            startCanonical = nextCanonical
        }
    }
    val maxDepth = walkHint?.maxDepth ?: Int.MAX_VALUE
    val scanner = fs.directoryScanner()

    if (scanner != null) {
        val canonicalSep = if ('\\' in startCanonical) '\\' else '/'
        val dirPaths = ArrayDeque<String>()
        val relPrefixes = ArrayDeque<String>()
        val canonicals = ArrayDeque<String>()
        val depths = ArrayDeque<Int>()
        dirPaths.addLast(startDir)
        relPrefixes.addLast(startRelPrefix)
        canonicals.addLast(startCanonical)
        depths.addLast(0)

        while (dirPaths.isNotEmpty()) {
            val dirPath = dirPaths.removeLast()
            val relPrefix = relPrefixes.removeLast()
            val canonicalParent = canonicals.removeLast()
            val depth = depths.removeLast()
            val entries = runCatching { scanner.listDirForWalk(dirPath) }.getOrDefault(emptyList())
                .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }

            val subPaths = ArrayList<String>(entries.size)
            val subRels = ArrayList<String>(entries.size)
            val subCanonicals = ArrayList<String>(entries.size)
            for (entry in entries) {
                val rel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
                if (entry.isDirectory) {
                    if (depth >= maxDepth) continue
                    if (entry.name in DEFAULT_IGNORED_DIRS) continue
                    if (gitIgnore.isIgnored(entry.name, rel, isDir = true)) continue
                    val canonical = if (entry.isSymbolicLink) {
                        fs.realPath(entry.path)
                    } else {
                        joinCanonicalChild(canonicalParent, canonicalSep, entry.name)
                    }
                    if (!visitedDirs.add(canonical)) continue
                    subPaths.add(entry.path)
                    subRels.add(rel)
                    subCanonicals.add(canonical)
                } else {
                    if (gitIgnore.isIgnored(entry.name, rel, isDir = false)) continue
                    if (!onFile(entry.path, rel, entry.size)) return
                }
            }
            for (i in subPaths.lastIndex downTo 0) {
                dirPaths.addLast(subPaths[i])
                relPrefixes.addLast(subRels[i])
                canonicals.addLast(subCanonicals[i])
                depths.addLast(depth + 1)
            }
        }
        return
    }

    val dirPaths = ArrayDeque<String>()
    val relPrefixes = ArrayDeque<String>()
    val depths = ArrayDeque<Int>()
    dirPaths.addLast(startDir)
    relPrefixes.addLast(startRelPrefix)
    depths.addLast(0)

    while (dirPaths.isNotEmpty()) {
        val dirPath = dirPaths.removeLast()
        val relPrefix = relPrefixes.removeLast()
        val depth = depths.removeLast()
        val entries = runCatching { fs.listDir(dirPath) }.getOrDefault(emptyList())
            .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }

        val subPaths = ArrayList<String>(entries.size)
        val subRels = ArrayList<String>(entries.size)
        for (entry in entries) {
            val rel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
            if (entry.isDirectory) {
                if (depth >= maxDepth) continue
                if (entry.name in DEFAULT_IGNORED_DIRS) continue
                if (gitIgnore.isIgnored(entry.name, rel, isDir = true)) continue
                val canonical = fs.realPath(entry.path)
                if (!visitedDirs.add(canonical)) continue
                subPaths.add(entry.path)
                subRels.add(rel)
            } else {
                if (gitIgnore.isIgnored(entry.name, rel, isDir = false)) continue
                if (!onFile(entry.path, rel, -1L)) return
            }
        }
        for (i in subPaths.lastIndex downTo 0) {
            dirPaths.addLast(subPaths[i])
            relPrefixes.addLast(subRels[i])
            depths.addLast(depth + 1)
        }
    }
}

/**
 * Linear-time O(P * T) Thompson NFA glob matcher immune to regex ReDoS and malformed character classes.
 */
internal class CompiledGlob private constructor(
    private val branches: List<CompiledGlobBranch>,
) {
    fun matches(text: String): Boolean {
        for (i in branches.indices) {
            if (branches[i].matches(text)) return true
        }
        return false
    }

    private class CharClassSpec(
        val negated: Boolean,
        val singles: CharArray,
        val rangeStarts: CharArray,
        val rangeEnds: CharArray,
    ) {
        fun matches(ch: Char): Boolean {
            var hit = false
            for (c in singles) {
                if (ch == c) {
                    hit = true
                    break
                }
            }
            if (!hit) {
                for (i in rangeStarts.indices) {
                    if (ch >= rangeStarts[i] && ch <= rangeEnds[i]) {
                        hit = true
                        break
                    }
                }
            }
            return if (negated) !hit else hit
        }
    }

    private class CompiledGlobBranch(
        private val fastKind: Int,
        private val fastA: String,
        private val fastB: String,
        private val ops: IntArray,
        private val arg: IntArray,
        private val classes: Array<CharClassSpec>,
    ) {
        fun matches(text: String): Boolean {
            when (fastKind) {
                FAST_ANY_ALL -> return true
                FAST_EXACT -> return text == fastA
                FAST_STAR_SUFFIX_NOSLASH -> return text.endsWith(fastA) && text.indexOf('/') < 0
                FAST_GLOBSTAR_STAR_SUFFIX -> return text.endsWith(fastA)
                FAST_GLOBSTAR_EXACT_NAME -> {
                    val len = fastA.length
                    return text.endsWith(fastA) && (text.length == len || text[text.length - len - 1] == '/')
                }
                FAST_PREFIX_STAR_SUFFIX_NOSLASH -> {
                    val minLen = fastA.length + fastB.length
                    return text.length >= minLen &&
                        text.startsWith(fastA) &&
                        text.endsWith(fastB) &&
                        text.indexOf('/', fastA.length) < 0
                }
            }
            val numStates = ops.size + 1
            var cur = BooleanArray(numStates)
            var next = BooleanArray(numStates)
            cur[0] = true
            closeEps(cur)

            for (ti in 0 until text.length) {
                val ch = text[ti]
                var anyActive = false
                for (s in 0 until ops.size) {
                    if (!cur[s]) continue
                    when (ops[s]) {
                        OP_LITERAL -> if (ch.code == arg[s]) {
                            next[s + 1] = true
                            anyActive = true
                        }
                        OP_ANY_NO_SLASH -> if (ch != '/') {
                            next[s + 1] = true
                            anyActive = true
                        }
                        OP_CHAR_CLASS -> if (classes[arg[s]].matches(ch)) {
                            next[s + 1] = true
                            anyActive = true
                        }
                        OP_STAR_NO_SLASH -> if (ch != '/') {
                            next[s] = true
                            anyActive = true
                        }
                        OP_STAR_STAR -> {
                            next[s] = true
                            anyActive = true
                        }
                    }
                }
                if (!anyActive) return false
                closeEps(next)
                val tmp = cur
                cur = next
                next = tmp
                next.fill(false)
            }
            return cur[ops.size]
        }

        private fun closeEps(states: BooleanArray) {
            for (s in 0 until ops.size) {
                if (!states[s]) continue
                when (ops[s]) {
                    OP_STAR_NO_SLASH, OP_STAR_STAR -> states[s + 1] = true
                    OP_EPS_SPLIT_SKIP -> {
                        states[s + 1] = true
                        states[arg[s]] = true
                    }
                }
            }
        }
    }

    companion object {
        private const val FAST_NONE = 0
        private const val FAST_ANY_ALL = 1
        private const val FAST_EXACT = 2
        private const val FAST_STAR_SUFFIX_NOSLASH = 3
        private const val FAST_GLOBSTAR_STAR_SUFFIX = 4
        private const val FAST_GLOBSTAR_EXACT_NAME = 5
        private const val FAST_PREFIX_STAR_SUFFIX_NOSLASH = 6

        private const val OP_LITERAL = 1
        private const val OP_ANY_NO_SLASH = 2
        private const val OP_CHAR_CLASS = 3
        private const val OP_STAR_NO_SLASH = 4
        private const val OP_STAR_STAR = 5
        private const val OP_EPS_SPLIT_SKIP = 6
        private const val MAX_BRACE_BRANCHES = 64

        private val EMPTY_INTS = IntArray(0)
        private val EMPTY_CLASSES = emptyArray<CharClassSpec>()

        private fun isPlainLiteralNoMeta(s: String): Boolean {
            for (i in s.indices) {
                val c = s[i]
                if (c == '*' || c == '?' || c == '[') return false
            }
            return true
        }

        private fun tryCompileFastBranch(pat: String): CompiledGlobBranch? {
            if (pat == "**" || pat == "**/*") {
                return CompiledGlobBranch(FAST_ANY_ALL, "", "", EMPTY_INTS, EMPTY_INTS, EMPTY_CLASSES)
            }
            if (isPlainLiteralNoMeta(pat)) {
                return CompiledGlobBranch(FAST_EXACT, pat, "", EMPTY_INTS, EMPTY_INTS, EMPTY_CLASSES)
            }
            if (pat.startsWith("**/*")) {
                val suffix = pat.substring(4)
                if ('/' !in suffix && isPlainLiteralNoMeta(suffix)) {
                    return CompiledGlobBranch(FAST_GLOBSTAR_STAR_SUFFIX, suffix, "", EMPTY_INTS, EMPTY_INTS, EMPTY_CLASSES)
                }
            }
            if (pat.startsWith("**/")) {
                val name = pat.substring(3)
                if (name.isNotEmpty() && '/' !in name && isPlainLiteralNoMeta(name)) {
                    return CompiledGlobBranch(FAST_GLOBSTAR_EXACT_NAME, name, "", EMPTY_INTS, EMPTY_INTS, EMPTY_CLASSES)
                }
            }
            if ('?' !in pat && '[' !in pat && '/' !in pat) {
                val star = pat.indexOf('*')
                if (star >= 0 && pat.indexOf('*', star + 1) < 0) {
                    val prefix = pat.substring(0, star)
                    val suffix = pat.substring(star + 1)
                    return if (prefix.isEmpty()) {
                        CompiledGlobBranch(FAST_STAR_SUFFIX_NOSLASH, suffix, "", EMPTY_INTS, EMPTY_INTS, EMPTY_CLASSES)
                    } else {
                        CompiledGlobBranch(FAST_PREFIX_STAR_SUFFIX_NOSLASH, prefix, suffix, EMPTY_INTS, EMPTY_INTS, EMPTY_CLASSES)
                    }
                }
            }
            return null
        }

        fun compile(glob: String): CompiledGlob {
            val norm = glob.replace('\\', '/')
            val expanded = expandBraces(norm)
            val branches = ArrayList<CompiledGlobBranch>(expanded.size)
            for (pat in expanded) {
                branches.add(compileBranch(pat))
            }
            return CompiledGlob(branches)
        }

        private fun expandBraces(pattern: String): List<String> {
            var current = listOf(pattern)
            while (true) {
                var expandedAny = false
                val next = ArrayList<String>(current.size)
                for (p in current) {
                    val open = p.indexOf('{')
                    val close = if (open >= 0) p.indexOf('}', open + 1) else -1
                    val inner = if (open >= 0 && close > open + 1) p.substring(open + 1, close) else null
                    if (inner != null && ',' in inner) {
                        val alts = inner.split(',')
                        if (next.size + alts.size <= MAX_BRACE_BRANCHES) {
                            val prefix = p.substring(0, open)
                            val suffix = p.substring(close + 1)
                            for (alt in alts) next.add(prefix + alt + suffix)
                            expandedAny = true
                            continue
                        }
                    }
                    next.add(p)
                }
                current = next
                if (!expandedAny) break
            }
            return current
        }

        private fun compileBranch(pat: String): CompiledGlobBranch {
            tryCompileFastBranch(pat)?.let { return it }
            val ops = ArrayList<Int>(pat.length + 4)
            val args = ArrayList<Int>(pat.length + 4)
            val classes = ArrayList<CharClassSpec>()
            var i = 0
            while (i < pat.length) {
                val c = pat[i]
                when {
                    c == '*' && i + 1 < pat.length && pat[i + 1] == '*' -> {
                        if (i + 2 < pat.length && pat[i + 2] == '/') {
                            // (?:.*/)? -> split(s+1, s+3), star_star, literal('/')
                            val splitIdx = ops.size
                            ops.add(OP_EPS_SPLIT_SKIP)
                            args.add(splitIdx + 3)
                            ops.add(OP_STAR_STAR)
                            args.add(0)
                            ops.add(OP_LITERAL)
                            args.add('/'.code)
                            i += 3
                        } else {
                            if (ops.isEmpty() || ops.last() != OP_STAR_STAR) {
                                ops.add(OP_STAR_STAR)
                                args.add(0)
                            }
                            i += 2
                        }
                    }
                    c == '*' -> {
                        if (ops.isEmpty() || (ops.last() != OP_STAR_NO_SLASH && ops.last() != OP_STAR_STAR)) {
                            ops.add(OP_STAR_NO_SLASH)
                            args.add(0)
                        }
                        i++
                    }
                    c == '?' -> {
                        ops.add(OP_ANY_NO_SLASH)
                        args.add(0)
                        i++
                    }
                    c == '[' -> {
                        val close = pat.indexOf(']', i + 1)
                        val parsed = if (close > i + 1) parseCharClass(pat.substring(i + 1, close)) else null
                        if (parsed != null) {
                            ops.add(OP_CHAR_CLASS)
                            args.add(classes.size)
                            classes.add(parsed)
                            i = close + 1
                        } else {
                            ops.add(OP_LITERAL)
                            args.add('['.code)
                            i++
                        }
                    }
                    else -> {
                        ops.add(OP_LITERAL)
                        args.add(c.code)
                        i++
                    }
                }
            }
            return CompiledGlobBranch(FAST_NONE, "", "", ops.toIntArray(), args.toIntArray(), classes.toTypedArray())
        }

        private fun parseCharClass(inner: String): CharClassSpec? {
            if (inner.isEmpty()) return null
            var k = 0
            val negated = inner[0] == '!' || inner[0] == '^'
            if (negated) k = 1
            if (k >= inner.length) return null // malformed `[!]` or `[^]` -> treat `[` as literal safely
            val singles = ArrayList<Char>()
            val rStarts = ArrayList<Char>()
            val rEnds = ArrayList<Char>()
            while (k < inner.length) {
                val startCh = inner[k]
                if (k + 2 < inner.length && inner[k + 1] == '-') {
                    val endCh = inner[k + 2]
                    if (endCh < startCh) return null // malformed `[z-a]` -> treat safely without crashing block
                    rStarts.add(startCh)
                    rEnds.add(endCh)
                    k += 3
                } else {
                    singles.add(startCh)
                    k++
                }
            }
            return CharClassSpec(negated, singles.toCharArray(), rStarts.toCharArray(), rEnds.toCharArray())
        }
    }
}

internal fun compileGlobMatcher(glob: String): CompiledGlob = CompiledGlob.compile(glob)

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
