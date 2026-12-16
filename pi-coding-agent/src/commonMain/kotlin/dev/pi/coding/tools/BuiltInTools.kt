package dev.pi.coding.tools

import dev.pi.agent.AgentTool
import dev.pi.agent.AgentToolResult
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.TextContent
import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.schema.schemaArray
import dev.pi.schema.schemaBoolean
import dev.pi.schema.schemaInteger
import dev.pi.schema.schemaObject
import dev.pi.schema.schemaString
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

        val text = fs.readText(absPath)
        val startIdx = ((offset ?: 1) - 1).coerceAtLeast(0)
        val maxLinesToExtract = (limit ?: Int.MAX_VALUE).coerceAtMost(DEFAULT_MAX_LINES + 1)
        val endTargetLine = startIdx + maxLinesToExtract

        // Single-pass scan: locate [sliceStart, sliceEnd) while counting totalFileLines without splitting the whole file
        var totalFileLines = 1
        var sliceStart = if (startIdx == 0) 0 else -1
        var sliceEnd = text.length
        var lineIdx = 0
        var pos = 0
        while (pos < text.length) {
            val nl = text.indexOf('\n', pos)
            if (nl < 0) break
            totalFileLines++
            lineIdx++
            if (lineIdx == startIdx) {
                sliceStart = nl + 1
            }
            if (lineIdx == endTargetLine) {
                sliceEnd = nl
            }
            pos = nl + 1
        }
        if (startIdx >= totalFileLines || sliceStart < 0) {
            throw IllegalArgumentException("Offset ${offset ?: 1} is beyond end of file ($totalFileLines lines total)")
        }
        val endIdx = if (limit != null) (startIdx + limit).coerceAtMost(totalFileLines) else totalFileLines
        val selected = if (sliceStart == 0 && sliceEnd == text.length) text else text.substring(sliceStart, sliceEnd)
        val truncation = truncateHead(selected)

        val outputText = buildString {
            if (truncation.firstLineExceedsLimit) {
                append(
                    "[Line ${startIdx + 1} exceeds ${formatSize(DEFAULT_MAX_BYTES)} limit. " +
                        "Use bash to inspect a slice of this line.]",
                )
            } else {
                append(truncation.content)
                if (truncation.truncated) {
                    val startLineNum = startIdx + 1
                    val endLineNum = startLineNum + truncation.outputLines - 1
                    val nextOffset = endLineNum + 1
                    append(
                        "\n\n[Showing lines $startLineNum-$endLineNum of $totalFileLines " +
                            "(${formatSize(truncation.outputBytes)}). Use offset=$nextOffset to continue.]",
                    )
                } else if (endIdx < totalFileLines) {
                    val remaining = totalFileLines - endIdx
                    append("\n\n[$remaining more lines in file. Use offset=${endIdx + 1} to continue.]")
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
        val mutex = lockMapMutex.withLock { fileLocks.getOrPut(absPath) { Mutex() } }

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
        val res = executor.execute(command = command, cwd = cwd, timeoutMs = timeoutMs) { chunk ->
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
        var fullOutputPath: String? = null
        if (trunc.truncated) {
            fullOutputPath = fs.createTempFile("pi-bash-", ".log")
            fs.writeText(fullOutputPath, res.output)
        }

        val body = buildString {
            append(trunc.content.ifEmpty { "(no output)" })
            if (trunc.truncated && fullOutputPath != null) {
                append(
                    "\n\n[Showing last ${trunc.outputLines} of ${trunc.totalLines} lines " +
                        "(${formatSize(trunc.outputBytes)} of ${formatSize(trunc.totalBytes)}). " +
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
                put("truncated", trunc.truncated)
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

        val regexOptions = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val regex = if (literal) Regex(Regex.escape(pattern), regexOptions) else Regex(pattern, regexOptions)
        val globRegex = glob?.let(::globToRegex)

        val outputLines = mutableListOf<String>()
        var matchCount = 0
        var hitLimit = false

        walkFiles(fs, targetPath) { absFile, relFile ->
            if (globRegex != null && !globRegex.matches(relFile) && !globRegex.matches(fs.fileName(absFile))) {
                return@walkFiles true
            }
            val size = runCatching { fs.fileSize(absFile) }.getOrDefault(0L)
            if (size > MAX_GREP_FILE_BYTES) return@walkFiles true
            val content = try {
                fs.readText(absFile)
            } catch (_: Throwable) {
                return@walkFiles true
            }
            if (hasBinaryNulPrefix(content)) return@walkFiles true
            val lines = content.split("\n")
            for (i in lines.indices) {
                if (regex.containsMatchIn(lines[i])) {
                    matchCount++
                    val ctxStart = (i - context).coerceAtLeast(0)
                    val ctxEnd = (i + context).coerceAtMost(lines.lastIndex)
                    for (j in ctxStart..ctxEnd) {
                        val sep = if (j == i) ":" else "-"
                        val rawLine = lines[j].trimEnd('\r')
                        val clipped = if (rawLine.length > GREP_MAX_LINE_LENGTH) {
                            rawLine.substring(0, GREP_MAX_LINE_LENGTH) + "... [truncated]"
                        } else {
                            rawLine
                        }
                        outputLines += "$relFile$sep${j + 1}$sep $clipped"
                    }
                    if (matchCount >= limit) {
                        hitLimit = true
                        return@walkFiles false
                    }
                }
            }
            true
        }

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
            .sortedBy { it.name.lowercase() }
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

private data class GitIgnoreRule(val regex: Regex, val dirOnly: Boolean, val hasSlash: Boolean)

private fun loadRootGitIgnoreRules(fs: FileSystem, rootDir: String): List<GitIgnoreRule> {
    val giPath = fs.resolve(rootDir, ".gitignore")
    if (!fs.exists(giPath) || !fs.isFile(giPath)) return emptyList()
    val text = runCatching { fs.readText(giPath) }.getOrNull() ?: return emptyList()
    val rules = mutableListOf<GitIgnoreRule>()
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith('#') || line.startsWith('!')) continue
        val dirOnly = line.endsWith('/')
        val clean = line.trimStart('/').trimEnd('/')
        if (clean.isEmpty()) continue
        val hasSlash = '/' in clean
        val regex = runCatching { globToRegex(clean) }.getOrNull() ?: continue
        rules += GitIgnoreRule(regex = regex, dirOnly = dirOnly, hasSlash = hasSlash)
    }
    return rules
}

private fun isIgnoredByGitIgnore(
    rules: List<GitIgnoreRule>,
    name: String,
    relPath: String,
    isDir: Boolean,
): Boolean {
    if (rules.isEmpty()) return false
    for (rule in rules) {
        if (rule.dirOnly && !isDir) continue
        val matched = if (rule.hasSlash) rule.regex.matches(relPath) else rule.regex.matches(name)
        if (matched) return true
    }
    return false
}

/**
 * Lazy DFS traversal with early-stop callback, symlink cycle guard, default ignored directories,
 * and basic root `.gitignore` filtering.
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
    val gitIgnoreRules = loadRootGitIgnoreRules(fs, root)
    val visitedDirs = HashSet<String>()
    visitedDirs.add(fs.normalize(root))

    fun visit(dirPath: String, relPrefix: String): Boolean {
        val entries = runCatching { fs.listDir(dirPath) }.getOrDefault(emptyList())
            .sortedBy { it.name.lowercase() }
        for (entry in entries) {
            val rel = if (relPrefix.isEmpty()) entry.name else "$relPrefix/${entry.name}"
            if (entry.isDirectory) {
                if (entry.name in DEFAULT_IGNORED_DIRS) continue
                if (isIgnoredByGitIgnore(gitIgnoreRules, entry.name, rel, isDir = true)) continue
                val canonical = fs.normalize(entry.path)
                if (!visitedDirs.add(canonical)) continue
                if (!visit(entry.path, rel)) return false
            } else {
                if (isIgnoredByGitIgnore(gitIgnoreRules, entry.name, rel, isDir = false)) continue
                if (!onFile(entry.path, rel)) return false
            }
        }
        return true
    }

    visit(root, "")
}

internal fun globToRegex(glob: String): Regex {
    val norm = glob.replace('\\', '/')
    val sb = StringBuilder("^")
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
    sb.append('$')
    return Regex(sb.toString())
}
