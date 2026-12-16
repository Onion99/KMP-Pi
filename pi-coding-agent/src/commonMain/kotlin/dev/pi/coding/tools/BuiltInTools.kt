package dev.pi.coding.tools

import dev.pi.agent.AgentTool
import dev.pi.agent.AgentToolResult
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.TextContent
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.defaultFileSystem
import dev.pi.coding.platform.runNativeSearchBinary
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
private const val GREP_STREAM_THRESHOLD_BYTES: Long = 256L * 1024L
private const val GREP_PARALLEL_BATCH_SIZE: Int = 8
private const val EDIT_LOCK_MAP_MAX_ENTRIES: Int = 128
private const val BASH_LIVE_UPDATE_INTERVAL_MS: Long = 50L

/**
 * Read tool: reads UTF-8 text files (with 1-indexed offset/limit and head truncation) or images as base64.
 */
public class ReadTool(
    private val cwd: String,
    private val fs: FileSystem,
) : AgentTool {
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

        val mime = detectImageMimeType(absPath)
        if (mime != null) {
            val bytes = fs.readBytes(absPath)
            val b64 = Base64.encode(bytes)
            return AgentToolResult(
                content = listOf(
                    TextContent("Read image file [$mime] (${formatSize(bytes.size)})"),
                    ImageContent(data = b64, mimeType = mime),
                ),
                details = buildJsonObject {
                    put("mimeType", mime)
                    put("bytes", bytes.size)
                },
            )
        }

        val startIdx = ((offset ?: 1) - 1).coerceAtLeast(0)
        val requestedLimit = limit?.coerceAtLeast(1)
        val effectiveMaxLines = minOf(requestedLimit ?: DEFAULT_MAX_LINES, DEFAULT_MAX_LINES)
        val fileBytes = runCatching { fs.fileSize(absPath) }.getOrDefault(-1L)

        // Stream line-by-line and stop immediately once limit or DEFAULT_MAX_BYTES is reached,
        // avoiding loading multi-hundred-MB files into memory.
        val collected = ArrayList<String>(minOf(effectiveMaxLines, 256))
        var lineIdx = 0
        var outBytes = 0
        var firstLineExceedsLimit = false
        var hitByteLimit = false
        var hitDefaultLineLimit = false
        var hasMoreLines = false
        var stoppedEarly = false

        fs.forEachLine(absPath) { line ->
            if (lineIdx < startIdx) {
                lineIdx++
                return@forEachLine true
            }
            if (collected.size >= effectiveMaxLines) {
                hasMoreLines = true
                if (requestedLimit == null || requestedLimit > DEFAULT_MAX_LINES) {
                    hitDefaultLineLimit = true
                }
                stoppedEarly = true
                return@forEachLine false
            }
            val lineByteLen = utf8ByteLength(line)
            val addBytes = if (collected.isEmpty()) lineByteLen else lineByteLen + 1
            if (collected.isEmpty() && lineByteLen > DEFAULT_MAX_BYTES) {
                firstLineExceedsLimit = true
                stoppedEarly = true
                return@forEachLine false
            }
            if (outBytes + addBytes > DEFAULT_MAX_BYTES) {
                hitByteLimit = true
                hasMoreLines = true
                stoppedEarly = true
                return@forEachLine false
            }
            collected.add(line)
            outBytes += addBytes
            lineIdx++
            true
        }

        val totalKnownLines = if (stoppedEarly) lineIdx else lineIdx.coerceAtLeast(1)
        if (!stoppedEarly && startIdx >= totalKnownLines && !(startIdx == 0 && lineIdx == 0)) {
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
            totalLines = if (stoppedEarly) collected.size else lineIdx.coerceAtLeast(1),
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
        else -> null
    }
}

/**
 * Write tool: creates parent directories and writes UTF-8 content to a file.
 */
public class WriteTool(
    private val cwd: String,
    private val fs: FileSystem,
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
        fs.writeText(absPath, content)
        val byteLen = utf8ByteLength(content)
        return AgentToolResult(
            content = listOf(TextContent("Successfully wrote $byteLen bytes to $rawPath")),
            details = buildJsonObject {
                put("path", absPath)
                put("bytes", byteLen)
            },
        )
    }
}

/**
 * Edit tool: applies one or more unique, non-overlapping text replacements to a file.
 * Supports both TS Pi's `edits: [{oldText, newText}]` array and legacy `{oldText, newText}` args.
 */
public class EditTool(
    private val cwd: String,
    private val fs: FileSystem,
) : AgentTool {
    private val fileLocks = LinkedHashMap<String, Mutex>()
    private val lockMapMutex = Mutex()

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
        val mutex = lockMapMutex.withLock {
            if (fileLocks.size >= EDIT_LOCK_MAP_MAX_ENTRIES) {
                val iter = fileLocks.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.key != absPath && !entry.value.isLocked) {
                        iter.remove()
                    }
                }
            }
            fileLocks.getOrPut(absPath) { Mutex() }
        }

        return mutex.withLock {
            if (!fs.exists(absPath) || fs.isDirectory(absPath)) {
                throw IllegalArgumentException("Could not edit file: $rawPath (not found or is a directory)")
            }
            val raw = fs.readText(absPath)
            val (bom, content) = splitBom(raw)
            val normalized = normalizeToLF(content)
            val applied = applyEditsToNormalizedContent(normalized, edits, rawPath)
            val finalContent = bom + if (content == normalized) {
                applied.newContent
            } else {
                applyReplacementsToOriginal(content, applied.replacements)
            }
            fs.writeText(absPath, finalContent)

            AgentToolResult(
                content = listOf(TextContent("Successfully replaced ${edits.size} block(s) in $rawPath.\n\n${applied.diff}")),
                details = buildJsonObject {
                    put("diff", applied.diff)
                    applied.firstChangedLine?.let { put("firstChangedLine", it) }
                },
            )
        }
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
            fs.writeText(fullOutputPath, res.output)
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

        val candidates = ArrayList<Pair<String, String>>(64)
        walkFiles(fs, targetPath) { absFile, relFile ->
            if (globRegex != null && !globRegex.matches(relFile) && !globRegex.matches(fs.fileName(absFile))) {
                return@walkFiles true
            }
            val size = runCatching { fs.fileSize(absFile) }.getOrDefault(0L)
            if (size <= MAX_GREP_FILE_BYTES) {
                candidates += absFile to relFile
            }
            true
        }

        val outputLines = mutableListOf<String>()
        var matchCount = 0
        var hitLimit = false

        if (candidates.size <= 1) {
            for ((absFile, relFile) in candidates) {
                val res = scanFileForMatches(
                    absFile = absFile,
                    relFile = relFile,
                    pattern = pattern,
                    literal = literal,
                    ignoreCase = ignoreCase,
                    lineRegex = lineRegex,
                    prefilterRegex = prefilterRegex,
                    context = context,
                    remainingLimit = limit - matchCount,
                )
                outputLines += res.entries.map { it.line }
                matchCount += res.matches
                if (matchCount >= limit) {
                    hitLimit = true
                    break
                }
            }
        } else {
            // Bounded parallel scanning in deterministic batches so large repositories utilize all cores
            var idx = 0
            while (idx < candidates.size && !hitLimit) {
                val batchEnd = (idx + GREP_PARALLEL_BATCH_SIZE).coerceAtMost(candidates.size)
                val remaining = (limit - matchCount).coerceAtLeast(1)
                val batchResults = coroutineScope {
                    (idx until batchEnd).map { pos ->
                        val (absFile, relFile) = candidates[pos]
                        async(Dispatchers.Default) {
                            scanFileForMatches(
                                absFile = absFile,
                                relFile = relFile,
                                pattern = pattern,
                                literal = literal,
                                ignoreCase = ignoreCase,
                                lineRegex = lineRegex,
                                prefilterRegex = prefilterRegex,
                                context = context,
                                remainingLimit = remaining,
                            )
                        }
                    }.awaitAll()
                }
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
                        // Trim excess matches from the last file in the parallel batch
                        var keptMatches = 0
                        for (e in res.entries) {
                            if (e.isMatch) {
                                if (keptMatches >= room) break
                                keptMatches++
                            }
                            outputLines += e.line
                        }
                        matchCount = limit
                        hitLimit = true
                        break
                    }
                }
                idx = batchEnd
            }
        }

        return buildGrepResult(outputLines, matchCount, hitLimit, limit)
    }

    private data class GrepEntry(val isMatch: Boolean, val line: String)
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
            add("--json")
            add("--max-filesize")
            add("${MAX_GREP_FILE_BYTES}b")
            if (ignoreCase) add("-i")
            if (literal) add("-F")
            if (context > 0) {
                add("-C")
                add(context.toString())
            }
            if (!glob.isNullOrBlank()) {
                add("-g")
                add(glob)
            }
            add("--max-count")
            add(limit.toString())
            add("--")
            add(pattern)
            add(targetArg)
        }
        val nativeRes = runNativeSearchBinary("rg", args, runDir) ?: return null
        if (nativeRes.exitCode != 0 && nativeRes.exitCode != 1) return null

        val outputLines = mutableListOf<String>()
        var matchCount = 0
        var hitLimit = false
        var lastMatchFile: String? = null
        var lastEmittedFile: String? = null
        var lastEmittedLine = -1

        for (rawLine in nativeRes.stdout.lineSequence()) {
            if (rawLine.isBlank()) continue
            val isMatch = "\"type\":\"match\"" in rawLine
            val isContext = !isMatch && "\"type\":\"context\"" in rawLine
            if (!isMatch && !isContext) continue

            val obj = runCatching { PiAiJson.parseToJsonElement(rawLine).jsonObject }.getOrNull() ?: continue
            val data = obj["data"]?.jsonObject ?: continue
            val rawFile = data["path"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull ?: continue
            val relFile = rawFile.replace('\\', '/').removePrefix("./")
            val lineNum = data["line_number"]?.jsonPrimitive?.intOrNull ?: continue
            val lineText = data["lines"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
                ?.trimEnd('\r', '\n')
                ?: continue

            if (isMatch) {
                if (matchCount >= limit) {
                    hitLimit = true
                    break
                }
                matchCount++
                lastMatchFile = relFile
                if (matchCount >= limit) hitLimit = true
            } else if (hitLimit && relFile != lastMatchFile) {
                break
            }

            if (relFile == lastEmittedFile && lineNum <= lastEmittedLine) continue
            lastEmittedFile = relFile
            lastEmittedLine = lineNum
            val sep = if (isMatch) ":" else "-"
            val clipped = clipGrepLine(lineText)
            outputLines += "$relFile$sep$lineNum$sep $clipped"
        }

        return buildGrepResult(outputLines, matchCount, hitLimit, limit)
    }

    private fun scanFileForMatches(
        absFile: String,
        relFile: String,
        pattern: String,
        literal: Boolean,
        ignoreCase: Boolean,
        lineRegex: Regex?,
        prefilterRegex: Regex?,
        context: Int,
        remainingLimit: Int,
    ): FileScanResult {
        val size = runCatching { fs.fileSize(absFile) }.getOrDefault(0L)
        if (size > GREP_STREAM_THRESHOLD_BYTES) {
            return scanFileStreaming(absFile, relFile, pattern, literal, ignoreCase, lineRegex, context, remainingLimit)
        }
        val content = try {
            fs.readText(absFile)
        } catch (_: Throwable) {
            return FileScanResult(emptyList(), 0)
        }
        if (hasBinaryNulPrefix(content)) return FileScanResult(emptyList(), 0)

        // Fast zero-split pre-filter skips non-matching files without allocating line strings
        val hasAnyMatch = if (literal) {
            content.indexOf(pattern, ignoreCase = ignoreCase) >= 0
        } else {
            prefilterRegex!!.containsMatchIn(content)
        }
        if (!hasAnyMatch) return FileScanResult(emptyList(), 0)

        // Zero-split single-pass line scanner with rolling context buffer and overlap deduplication
        val out = mutableListOf<GrepEntry>()
        var matches = 0
        val beforeWindow = if (context > 0) ArrayDeque<Pair<Int, String>>(context + 1) else null
        var afterRemaining = 0
        var lastEmittedLine = -1
        var lineNumber = 0
        var pos = 0
        val len = content.length

        while (pos < len) {
            val nl = content.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            val trimmedEnd = if (lineEnd > pos && content[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
            lineNumber++
            val line = content.substring(pos, trimmedEnd)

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
                if (matches >= remainingLimit && afterRemaining == 0) break
            } else if (afterRemaining > 0) {
                if (lineNumber > lastEmittedLine) {
                    out += GrepEntry(false, "$relFile-$lineNumber- ${clipGrepLine(line)}")
                    lastEmittedLine = lineNumber
                }
                afterRemaining--
                if (matches >= remainingLimit && afterRemaining == 0) break
            } else if (beforeWindow != null) {
                if (beforeWindow.size >= context) beforeWindow.removeFirst()
                beforeWindow.addLast(lineNumber to line)
            }

            if (nl < 0) break
            pos = nl + 1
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
                        out += GrepEntry(false, "$relFile-$lineNumber- ${clipGrepLine(line)}")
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
        walkFiles(fs, targetPath) { abs, rel ->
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
        val args = buildList {
            add("--type")
            add("f")
            add("--glob")
            add("--color=never")
            if ('/' in pattern || '\\' in pattern) {
                add("--full-path")
            }
            add("--max-results")
            add(limit.toString())
            add("--")
            add(pattern.replace('\\', '/'))
            add(".")
        }
        val nativeRes = runNativeSearchBinary("fd", args, targetPath) ?: return null
        if (nativeRes.exitCode != 0) return null
        val matched = nativeRes.stdout.lineSequence()
            .map { it.trim().replace('\\', '/').removePrefix("./") }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
        return buildFindResult(matched, pattern, hitLimit = matched.size >= limit, limit = limit)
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
        val sliced = entries.take(limit)
        val formatted = sliced.map { if (it.isDirectory) "${it.name}/" else it.name }
        val text = if (formatted.isEmpty()) {
            "(empty directory)"
        } else {
            buildString {
                append(formatted.joinToString("\n"))
                if (entries.size > limit) append("\n\n[$limit entries limit reached (${entries.size} total).]")
            }
        }
        return AgentToolResult(
            content = listOf(TextContent(text)),
            details = buildJsonObject {
                put("count", sliced.size)
                put("total", entries.size)
            },
        )
    }
}

public fun createCodingTools(
    cwd: String,
    fs: FileSystem,
    executor: ProcessExecutor,
): List<AgentTool> = listOf(
    ReadTool(cwd, fs),
    BashTool(cwd, fs, executor),
    EditTool(cwd, fs),
    WriteTool(cwd, fs),
)

public fun createReadOnlyTools(
    cwd: String,
    fs: FileSystem,
): List<AgentTool> = listOf(
    ReadTool(cwd, fs),
    GrepTool(cwd, fs),
    FindTool(cwd, fs),
    LsTool(cwd, fs),
)

public fun createAllBuiltInTools(
    cwd: String,
    fs: FileSystem,
    executor: ProcessExecutor,
): Map<String, AgentTool> = linkedMapOf(
    "read" to ReadTool(cwd, fs),
    "bash" to BashTool(cwd, fs, executor),
    "edit" to EditTool(cwd, fs),
    "write" to WriteTool(cwd, fs),
    "grep" to GrepTool(cwd, fs),
    "find" to FindTool(cwd, fs),
    "ls" to LsTool(cwd, fs),
)

public val builtInToolSnippets: Map<String, String> = mapOf(
    "read" to "Read file contents",
    "bash" to "Execute shell commands",
    "edit" to "Make precise file edits with exact text replacement",
    "write" to "Create or overwrite files",
    "grep" to "Search file contents for patterns",
    "find" to "Find files by glob pattern",
    "ls" to "List directory contents",
)

public val builtInToolGuidelines: Map<String, List<String>> = mapOf(
    "read" to listOf("Use read to examine files instead of cat or sed."),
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

private data class GitIgnoreRule(
    val regex: Regex,
    val dirOnly: Boolean,
    val hasSlash: Boolean,
    val negated: Boolean,
)

private class CompiledGitIgnore(
    private val rules: List<GitIgnoreRule>,
    private val combinedAnyName: Regex?,
    private val combinedDirName: Regex?,
    private val combinedAnyPath: Regex?,
    private val combinedDirPath: Regex?,
    private val hasNegation: Boolean,
) {
    fun isIgnored(name: String, relPath: String, isDir: Boolean): Boolean {
        if (rules.isEmpty()) return false
        if (!hasNegation) {
            if (combinedAnyName != null && combinedAnyName.matches(name)) return true
            if (isDir && combinedDirName != null && combinedDirName.matches(name)) return true
            if (combinedAnyPath != null && combinedAnyPath.matches(relPath)) return true
            if (isDir && combinedDirPath != null && combinedDirPath.matches(relPath)) return true
            return false
        }
        var ignored = false
        for (rule in rules) {
            if (rule.dirOnly && !isDir) continue
            val matched = if (rule.hasSlash) rule.regex.matches(relPath) else rule.regex.matches(name)
            if (matched) ignored = !rule.negated
        }
        return ignored
    }

    companion object {
        val EMPTY = CompiledGitIgnore(emptyList(), null, null, null, null, false)
    }
}

private fun loadRootGitIgnore(fs: FileSystem, rootDir: String): CompiledGitIgnore {
    val giPath = fs.resolve(rootDir, ".gitignore")
    if (!fs.exists(giPath) || !fs.isFile(giPath)) return CompiledGitIgnore.EMPTY
    val text = runCatching { fs.readText(giPath) }.getOrNull() ?: return CompiledGitIgnore.EMPTY
    val rules = mutableListOf<GitIgnoreRule>()
    val anyNameParts = mutableListOf<String>()
    val dirNameParts = mutableListOf<String>()
    val anyPathParts = mutableListOf<String>()
    val dirPathParts = mutableListOf<String>()
    var hasNegation = false

    for (rawLine in text.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith('#')) continue
        val negated = line.startsWith('!')
        val body = if (negated) line.substring(1).trim() else line
        if (body.isEmpty()) continue
        if (negated) hasNegation = true
        val dirOnly = body.endsWith('/')
        val clean = body.trimStart('/').trimEnd('/')
        if (clean.isEmpty()) continue
        val hasSlash = '/' in clean
        val patternStr = globToRegexPattern(clean)
        val regex = runCatching { Regex("^$patternStr$") }.getOrNull() ?: continue
        rules += GitIgnoreRule(regex = regex, dirOnly = dirOnly, hasSlash = hasSlash, negated = negated)
        if (!negated) {
            when {
                !hasSlash && !dirOnly -> anyNameParts += "(?:$patternStr)"
                !hasSlash && dirOnly -> dirNameParts += "(?:$patternStr)"
                hasSlash && !dirOnly -> anyPathParts += "(?:$patternStr)"
                else -> dirPathParts += "(?:$patternStr)"
            }
        }
    }
    if (rules.isEmpty()) return CompiledGitIgnore.EMPTY
    fun combine(parts: List<String>): Regex? =
        if (parts.isEmpty()) null else runCatching { Regex("^(?:${parts.joinToString("|")})$") }.getOrNull()

    return CompiledGitIgnore(
        rules = rules,
        combinedAnyName = if (hasNegation) null else combine(anyNameParts),
        combinedDirName = if (hasNegation) null else combine(dirNameParts),
        combinedAnyPath = if (hasNegation) null else combine(anyPathParts),
        combinedDirPath = if (hasNegation) null else combine(dirPathParts),
        hasNegation = hasNegation,
    )
}

/**
 * Lazy DFS traversal with early-stop callback, symlink cycle guard, default ignored directories,
 * and compiled root `.gitignore` filtering.
 */
private fun walkFiles(
    fs: FileSystem,
    root: String,
    onFile: (absPath: String, relPath: String) -> Boolean,
) {
    if (fs.isFile(root)) {
        onFile(root, fs.fileName(root))
        return
    }
    val gitIgnore = loadRootGitIgnore(fs, root)
    val visitedDirs = HashSet<String>()
    visitedDirs.add(fs.normalize(root))

    fun visit(dirPath: String, relPrefix: String): Boolean {
        val entries = runCatching { fs.listDir(dirPath) }.getOrDefault(emptyList())
            .sortedWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
        for (entry in entries) {
            val rel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
            if (entry.isDirectory) {
                if (entry.name in DEFAULT_IGNORED_DIRS) continue
                if (gitIgnore.isIgnored(entry.name, rel, isDir = true)) continue
                val canonical = fs.normalize(entry.path)
                if (!visitedDirs.add(canonical)) continue
                if (!visit(entry.path, rel)) return false
            } else {
                if (gitIgnore.isIgnored(entry.name, rel, isDir = false)) continue
                if (!onFile(entry.path, rel)) return false
            }
        }
        return true
    }

    visit(root, "")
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
