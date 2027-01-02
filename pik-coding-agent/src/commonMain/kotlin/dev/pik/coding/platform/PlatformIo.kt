package dev.pik.coding.platform

import dev.pik.ai.util.getEnv

/** Environment variable overriding `~/.pik/agent` (mirrors TS Pi `PIK_CODING_AGENT_DIR`). */
public const val PIK_CODING_AGENT_DIR_ENV: String = "PIK_CODING_AGENT_DIR"

/** Environment variable overriding the default session storage directory (mirrors TS Pi `PIK_CODING_AGENT_SESSION_DIR`). */
public const val PIK_CODING_AGENT_SESSION_DIR_ENV: String = "PIK_CODING_AGENT_SESSION_DIR"

public data class DirEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
)

/**
 * Platform-independent filesystem abstraction so tools, sessions, and resource loaders
 * stay in pure `commonMain` and can run on JVM, Android, iOS, Native, or in-memory tests.
 */
public interface FileSystem {
    public fun exists(path: String): Boolean
    public fun isDirectory(path: String): Boolean
    public fun isFile(path: String): Boolean
    public fun readText(path: String): String
    public fun forEachLine(path: String, action: (String) -> Boolean) {
        streamStringLines(readText(path), action)
    }

    /**
     * Streams lines starting at 0-indexed [skipLines] while capping any single line's UTF-8 byte
     * buffer at [maxLineBytes]. Lines exceeding [maxLineBytes] invoke [action] with `exceededLimit = true`
     * without buffering the rest of the line into memory. Returns the total number of lines encountered
     * before stopping early or reaching EOF.
     */
    public fun forEachLineBounded(
        path: String,
        skipLines: Int = 0,
        maxLineBytes: Int = Int.MAX_VALUE,
        action: (line: String, exceededLimit: Boolean) -> Boolean,
    ): Int {
        val skip = skipLines.coerceAtLeast(0)
        val limit = maxLineBytes.coerceAtLeast(1)
        var lineIdx = 0
        forEachLine(path) { line ->
            val currentIdx = lineIdx++
            if (currentIdx < skip) {
                true
            } else {
                val exceeded = limit < Int.MAX_VALUE && line.encodeToByteArray().size > limit
                action(if (exceeded) "" else line, exceeded)
            }
        }
        return lineIdx
    }
    public fun readFirstLine(path: String, skipBlank: Boolean = true): String? {
        var found: String? = null
        forEachLine(path) { line ->
            if (!skipBlank || line.isNotBlank()) {
                found = line
                false
            } else {
                true
            }
        }
        return found
    }
    public fun readBytes(path: String): ByteArray
    public fun writeText(path: String, content: String)
    public fun writePrivateText(path: String, content: String) {
        writeText(path, content)
    }

    /**
     * Atomically writes UTF-8 [content] to [path] via sibling temp file + atomic replace where supported.
     */
    public fun writeAtomicText(path: String, content: String) {
        writePrivateText(path, content)
    }

    /**
     * Deletes a file or empty directory at [path]. Returns true if an entry existed and was deleted.
     */
    public fun delete(path: String): Boolean = false
    public fun writeBytes(path: String, bytes: ByteArray)
    public fun appendText(path: String, content: String)
    public fun mkdirs(path: String)
    public fun listDir(path: String): List<DirEntry>
    public fun fileSize(path: String): Long
    public fun lastModifiedMs(path: String): Long
    public fun resolve(base: String, child: String): String
    public fun normalize(path: String): String
    /** Resolves symlinks and junctions when supported, falling back to [normalize] if unavailable. */
    public fun realPath(path: String): String = normalize(path)
    public fun parent(path: String): String?
    public fun fileName(path: String): String
    public fun createTempFile(prefix: String, suffix: String): String
}

public data class ProcessResult(
    val output: String,
    val exitCode: Int?,
    val cancelled: Boolean = false,
    val timedOut: Boolean = false,
    val truncated: Boolean = false,
    val totalBytes: Long = -1L,
    val totalLines: Int = -1,
    val fullOutputPath: String? = null,
)

public enum class ShellKind {
    AUTO,
    BASH,
    POWERSHELL,
}

/**
 * Platform-independent shell command executor.
 */
public interface ProcessExecutor {
    public suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long? = null,
        onOutputChunk: suspend (String) -> Unit = {},
    ): ProcessResult

    /**
     * Executes [binary] with explicit [args] directly without spawning an intermediate OS shell
     * (`powershell.exe` / `/bin/sh`) where supported, eliminating shell startup latency and quoting hazards.
     */
    public suspend fun executeDirect(
        binary: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long? = null,
    ): ProcessResult {
        require(binary.isNotBlank() && '\u0000' !in binary && '\n' !in binary && '\r' !in binary) {
            "Invalid executable name for executeDirect"
        }
        val win = isWindowsPlatform()
        fun quoteToken(tok: String): String {
            require('\u0000' !in tok) { "NUL byte not permitted in executeDirect arguments" }
            return if (win) {
                // Windows PowerShell 5.1 treats Unicode curly single quotes (U+2018..U+201B) identically
                // to ASCII '\'' as single-quoted string delimiters; double all five to prevent injection.
                val sb = StringBuilder(tok.length + 4)
                sb.append('\'')
                for (c in tok) {
                    when (c) {
                        '\'', '\u2018', '\u2019', '\u201A', '\u201B' -> {
                            sb.append(c)
                            sb.append(c)
                        }
                        else -> sb.append(c)
                    }
                }
                sb.append('\'')
                sb.toString()
            } else {
                "'" + tok.replace("'", "'\"'\"'") + "'"
            }
        }
        val cmd = buildString {
            if (win) append("& ")
            append(quoteToken(binary))
            for (arg in args) {
                append(' ')
                append(quoteToken(arg))
            }
        }
        return execute(cmd, cwd, timeoutMs)
    }

    /**
     * Executes [command] while keeping at most ~[maxTailBytes] in memory and streaming full output
     * directly to a spill file created by [createSpillFile] if output grows larger than [maxTailBytes].
     * Spill disk writes are bounded by [DEFAULT_MAX_SPILL_BYTES] to prevent unbounded disk exhaustion.
     */
    public suspend fun executeWithSpill(
        command: String,
        cwd: String,
        timeoutMs: Long? = null,
        maxTailBytes: Int = 50 * 1024,
        createSpillFile: (() -> String)? = null,
        shell: ShellKind = ShellKind.AUTO,
        onOutputChunk: suspend (String) -> Unit = {},
    ): ProcessResult = execute(command, cwd, timeoutMs, onOutputChunk)

    public suspend fun executeWithSpill(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int,
        createSpillFile: (() -> String)?,
        shell: ShellKind,
        maxSpillBytes: Long,
        onOutputChunk: suspend (String) -> Unit = {},
    ): ProcessResult = executeWithSpill(command, cwd, timeoutMs, maxTailBytes, createSpillFile, shell, onOutputChunk)
}

public const val DEFAULT_MAX_SPILL_BYTES: Long = 16L * 1024L * 1024L

internal const val MAX_RETAINED_SPILL_FILES: Int = 32

private val retainedSpillFilesLock = dev.pik.ai.util.createPikLock()
private val retainedSpillFiles = ArrayDeque<String>()

/**
 * Registers a newly created process spill file and evicts the oldest files beyond
 * [MAX_RETAINED_SPILL_FILES] so long-running sessions cannot leak unbounded temp files.
 */
internal fun registerSpillFileForCleanup(path: String, deleteFile: (String) -> Unit) {
    var evicted: List<String>? = null
    retainedSpillFilesLock.withLock {
        retainedSpillFiles.addLast(path)
        if (retainedSpillFiles.size > MAX_RETAINED_SPILL_FILES) {
            val drop = mutableListOf<String>()
            while (retainedSpillFiles.size > MAX_RETAINED_SPILL_FILES) {
                drop += retainedSpillFiles.removeFirst()
            }
            evicted = drop
        }
    }
    evicted?.forEach { old -> runCatching { deleteFile(old) } }
}

internal fun drainRetainedSpillFiles(): List<String> = retainedSpillFilesLock.withLock {
    val all = retainedSpillFiles.toList()
    retainedSpillFiles.clear()
    all
}

public data class NativeSearchResult(
    val stdout: String,
    val exitCode: Int,
)

/**
 * Optional platform fast-path to invoke native search binaries (`rg` / `fd`) directly without shell interpolation.
 * Returns `null` when unavailable or unsupported on the target platform.
 */
public expect suspend fun runNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int = 2 * 1024 * 1024,
): NativeSearchResult?

/**
 * Optional streaming platform fast-path for native search binaries (`rg` / `fd`).
 * Invokes [onLine] for each stdout line; returning `false` terminates the subprocess immediately.
 * Returns the process exit code (or `0` when stopped early), or `null` when unavailable.
 */
public expect suspend fun streamNativeSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int?

public expect fun defaultFileSystem(): FileSystem

public expect fun defaultProcessExecutor(): ProcessExecutor

/**
 * Returns the host OS/runtime BCP-47 locale tag (e.g. `zh-CN`, `en-US`) when available,
 * or `null` if unavailable.
 */
public expect fun detectSystemLocaleTag(): String?

public expect fun currentWorkingDir(): String

public expect fun userHomeDir(): String

public expect fun isWindowsPlatform(): Boolean

internal expect fun ioDispatcher(): kotlinx.coroutines.CoroutineDispatcher

/**
 * Expands a leading `~`, `~/`, or `~\` path against [homeDir] and normalizes via [fs].
 */
public fun expandHomePath(
    path: String,
    fs: FileSystem = defaultFileSystem(),
    homeDir: String = userHomeDir(),
): String {
    val trimmed = path.trim()
    val expanded = when {
        trimmed == "~" -> homeDir
        trimmed.startsWith("~/") || trimmed.startsWith("~\\") -> fs.resolve(homeDir, trimmed.substring(2))
        else -> trimmed
    }
    return fs.normalize(expanded)
}

/**
 * Resolves the effective Pi agent config directory in priority order:
 * 1. Explicit [agentDir] argument (e.g. CLI `--agent-dir`)
 * 2. `PIK_CODING_AGENT_DIR` environment variable
 * 3. `<userHomeDir>/.pik/agent`
 */
public fun resolveAgentDir(
    agentDir: String? = null,
    fs: FileSystem = defaultFileSystem(),
    envLookup: (String) -> String? = ::getEnv,
): String {
    val raw = agentDir?.trim()?.takeIf { it.isNotEmpty() }
        ?: envLookup(PIK_CODING_AGENT_DIR_ENV)?.trim()?.takeIf { it.isNotEmpty() }
    if (raw != null) {
        return expandHomePath(raw, fs)
    }
    return fs.resolve(userHomeDir(), ".pik/agent")
}

/**
 * Raw image payload read from the host system clipboard.
 */
public class ClipboardImage(
    public val bytes: ByteArray,
    public val mimeType: String,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is ClipboardImage && mimeType == other.mimeType && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + mimeType.hashCode()
}

/**
 * Snapshot of the host system clipboard supporting OS-copied file lists, screenshots/images,
 * and plain text simultaneously so callers can pick the best representation for the active context.
 */
public data class ClipboardPayload(
    val filePaths: List<String> = emptyList(),
    val image: ClipboardImage? = null,
    val text: String? = null,
) {
    public val isEmpty: Boolean
        get() = filePaths.isEmpty() && image == null && text.isNullOrEmpty()
}

/**
 * Normalized image payload ready for multimodal LLM submission.
 */
public class ProcessedImage(
    public val bytes: ByteArray,
    public val mimeType: String,
    public val width: Int? = null,
    public val height: Int? = null,
    public val originalWidth: Int? = null,
    public val originalHeight: Int? = null,
    public val wasResized: Boolean = false,
    public val wasConverted: Boolean = false,
)

/**
 * Best-effort copy of [text] to the host system clipboard. Returns true on success.
 */
public expect fun copyToClipboard(text: String): Boolean

/**
 * Best-effort read of the host system clipboard (copied OS files, image/screenshot, or plain text).
 * Returns `null` if the clipboard is empty or unavailable in the current environment.
 */
public expect suspend fun readClipboard(): ClipboardPayload?

/**
 * Normalizes an image for multimodal LLM submission: converts BMP to PNG and downscales/recompresses
 * oversized images so dimensions stay within [maxDimension] and payload size stays within [maxBytes].
 * Returns `null` if the image cannot be processed on the current platform.
 */
public expect fun normalizeImageForModel(
    bytes: ByteArray,
    mimeType: String,
    maxDimension: Int = 2000,
    maxBytes: Int = 4_500_000,
): ProcessedImage?

/**
 * Thrown when launching the user's configured external editor fails (e.g. missing binary or non-zero exit)
 * so interactive mode can report an actionable diagnostic instead of a generic cancellation message.
 */
public class ExternalEditorException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Launches the user's external `$VISUAL` / `$EDITOR` on a temporary file pre-filled with [initialText],
 * returning the edited contents when the editor exits cleanly, or `null` if unavailable/cancelled.
 */
public expect suspend fun openExternalEditor(initialText: String, extension: String = ".md"): String?

private val GUI_WAIT_EDITORS: Set<String> = setOf(
    "code",
    "code-insiders",
    "cursor",
    "windsurf",
    "codium",
    "subl",
    "sublime_text",
    "zed",
    "atom",
)

/**
 * Splits a `$VISUAL`/`$EDITOR` command line respecting single/double quotes and appends `--wait`
 * automatically for known GUI editors when neither `-w` nor `--wait` is already present.
 */
internal fun prepareExternalEditorCommand(rawCommand: String, filePath: String): List<String> {
    val parts = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    for (ch in rawCommand) {
        when {
            quote != null -> {
                if (ch == quote) quote = null else cur.append(ch)
            }
            ch == '"' || ch == '\'' -> quote = ch
            ch.isWhitespace() -> if (cur.isNotEmpty()) {
                parts += cur.toString()
                cur.clear()
            }
            else -> cur.append(ch)
        }
    }
    if (cur.isNotEmpty()) parts += cur.toString()
    if (parts.isEmpty()) parts += rawCommand.trim()

    val exeName = parts[0]
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .lowercase()
        .removeSuffix(".exe")
        .removeSuffix(".cmd")
        .removeSuffix(".bat")
    val hasWaitFlag = parts.drop(1).any { it == "--wait" || it == "-w" }
    if (exeName in GUI_WAIT_EDITORS && !hasWaitFlag) {
        parts += "--wait"
    }
    parts += filePath
    return parts
}

internal fun sanitizeTempFileComponent(raw: String, fallback: String, allowLeadingDot: Boolean = false): String {
    if (raw.isEmpty()) return fallback
    val sb = StringBuilder(minOf(raw.length, 48))
    for (i in raw.indices) {
        if (sb.length >= 48) break
        val ch = raw[i]
        val ok = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_' ||
            (ch == '.' && (allowLeadingDot || sb.isNotEmpty()))
        if (ok) {
            // Collapse ".." to prevent any parent-directory traversal component
            if (ch == '.' && sb.isNotEmpty() && sb[sb.length - 1] == '.') continue
            sb.append(ch)
        } else if (sb.isEmpty() || sb[sb.length - 1] != '_') {
            sb.append('_')
        }
    }
    val cleaned = sb.toString().trim('_')
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") fallback else cleaned
}

/**
 * Zero-split streaming line iterator over an in-memory [text], matching `BufferedReader.readLine()`
 * semantics (strips trailing `\r`/`\n`, empty string yields 0 lines, trailing `\n` does not yield a phantom empty line).
 */
internal fun streamStringLines(text: String, action: (String) -> Boolean) {
    val len = text.length
    var pos = 0
    while (pos < len) {
        val nl = text.indexOf('\n', pos)
        val lineEnd = if (nl < 0) len else nl
        val trimmedEnd = if (lineEnd > pos && text[lineEnd - 1] == '\r') lineEnd - 1 else lineEnd
        if (!action(text.substring(pos, trimmedEnd))) return
        if (nl < 0) break
        pos = nl + 1
    }
}
