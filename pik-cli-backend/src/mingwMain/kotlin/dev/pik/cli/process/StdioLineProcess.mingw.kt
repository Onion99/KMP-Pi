@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.cli.process

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.windows.AssignProcessToJobObject
import platform.windows.CREATE_ALWAYS
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CREATE_SUSPENDED
import platform.windows.CREATE_UNICODE_ENVIRONMENT
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.CreateJobObjectW
import platform.windows.CreatePipe
import platform.windows.CreateProcessW
import platform.windows.DWORDVar
import platform.windows.DeleteFileW
import platform.windows.FILE_APPEND_DATA
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GENERIC_READ
import platform.windows.GENERIC_WRITE
import platform.windows.GetCurrentDirectoryW
import platform.windows.GetCurrentProcessId
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetExitCodeProcess
import platform.windows.GetFileAttributesExW
import platform.windows.GetFileAttributesW
import platform.windows.GET_FILEEX_INFO_LEVELS
import platform.windows.GetTempPathW
import platform.windows.HANDLE
import platform.windows.HANDLEVar
import platform.windows.HANDLE_FLAG_INHERIT
import platform.windows.INFINITE
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
import platform.windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
import platform.windows.JobObjectExtendedLimitInformation
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MoveFileExW
import platform.windows.OPEN_ALWAYS
import platform.windows.OPEN_EXISTING
import platform.windows.PROCESS_INFORMATION
import platform.windows.ReadFile
import platform.windows.ResumeThread
import platform.windows.SECURITY_ATTRIBUTES
import platform.windows.STARTF_USESTDHANDLES
import platform.windows.STARTUPINFOW
import platform.windows.SetHandleInformation
import platform.windows.SetInformationJobObject
import platform.windows.TerminateJobObject
import platform.windows.TerminateProcess
import platform.windows.WAIT_OBJECT_0
import platform.windows.WIN32_FILE_ATTRIBUTE_DATA
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile
import kotlin.concurrent.Volatile
import kotlin.random.Random

private const val MINGW_RESOLVE_CACHE_TTL_MS: Long = 30_000L
private const val MINGW_RESOLVE_CACHE_MAX: Int = 256
private const val MINGW_BOUNDED_LINE_QUEUE: Int = 512
private const val MINGW_MAX_CAPTURE_CHARS: Int = 2 * 1024 * 1024
private val MINGW_NPM_SHIM_JS_REGEX = Regex(""""%dp0%\\([^"]+\.(?:m?js|cjs))"""", RegexOption.IGNORE_CASE)

// Serializes Win32 CreatePipe(bInheritHandle=1) -> SetHandleInformation -> CreateProcessW -> CloseHandle
// so sibling spawns never inherit another child's pipe handles.
private val mingwSpawnLock: PikLock = createPikLock()
private val mingwResolveLock: PikLock = createPikLock()

private data class MingwCachedExe(val path: String?, val expiresAtMs: Long)
private val mingwExeCache = LinkedHashMap<String, MingwCachedExe>()

internal fun clearMingwResolveCaches() {
    mingwResolveLock.withLock { mingwExeCache.clear() }
}

internal actual fun nativeIsCliProcessSupported(): Boolean = true

internal actual fun nativeResolveCliExecutable(command: String, cwd: String?): String? =
    resolveMingwExecutableCached(command, cwd, emptyMap(), inheritEnv = true)

internal actual suspend fun nativeSpawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess =
    withContext(Dispatchers.IO) {
        MingwStdioLineProcess.start(options)
    }

internal actual suspend fun nativeRunCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult = withContext(Dispatchers.IO) {
    val cmdLine = buildMingwCliCommandLine(command, args, cwd, env, removeEnvKeys, inheritEnv = true)
    val envBlock = buildMingwUnicodeEnvBlock(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    val launched = launchWin32PipedProcess(
        cmdLine = cmdLine,
        cwd = cwd,
        envBlock = envBlock,
        inheritStdin = false,
    )
    // Close stdin immediately so one-shot commands never block waiting for input.
    CloseHandle(launched.hStdinWrite)

    val stdoutBuf = StringBuilder(4096)
    val stderrBuf = StringBuilder(1024)
    val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val outJob = readerScope.launch {
        readWin32HandleToBuilder(launched.hStdoutRead, stdoutBuf, MINGW_MAX_CAPTURE_CHARS)
    }
    val errJob = readerScope.launch {
        readWin32HandleToBuilder(launched.hStderrRead, stderrBuf, MINGW_MAX_CAPTURE_CHARS)
    }

    val waitMs = timeoutMs.coerceAtLeast(100L).coerceAtMost(Int.MAX_VALUE.toLong()).toUInt()
    val waited = WaitForSingleObject(launched.hProcess, waitMs)
    val timedOut = waited != WAIT_OBJECT_0.convert<UInt>()
    if (timedOut) {
        if (launched.hJob != null) TerminateJobObject(launched.hJob, 1u)
        TerminateProcess(launched.hProcess, 1u)
        WaitForSingleObject(launched.hProcess, 500u)
    }
    if (launched.hJob != null) CloseHandle(launched.hJob)

    withTimeoutOrNull(if (timedOut) 500L else 2_000L) {
        outJob.join()
        errJob.join()
    }
    readerScope.cancel()

    val exitCode = if (timedOut) {
        -1
    } else {
        queryWin32ExitCode(launched.hProcess)
    }
    CloseHandle(launched.hStdoutRead)
    CloseHandle(launched.hStderrRead)
    CloseHandle(launched.hThread)
    CloseHandle(launched.hProcess)

    CommandCaptureResult(
        exitCode = exitCode,
        stdout = stdoutBuf.toString(),
        stderr = stderrBuf.toString(),
        timedOut = timedOut,
    )
}

internal actual fun nativeRunCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int = memScoped {
    val cmdLine = runCatching {
        buildMingwCliCommandLine(command, args, cwd, env, removeEnvKeys, inheritEnv = true)
    }.getOrNull() ?: return 1
    val envBlock = buildMingwUnicodeEnvBlock(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    val si = alloc<STARTUPINFOW>().apply { cb = sizeOf<STARTUPINFOW>().convert() }
    val pi = alloc<PROCESS_INFORMATION>()
    val cmdBuf = cmdLine.wcstr.getPointer(this)
    val cwdDir = cwd?.takeIf { it.isNotBlank() }
    val ok = envBlock.usePinned { pinned ->
        CreateProcessW(
            lpApplicationName = null,
            lpCommandLine = cmdBuf,
            lpProcessAttributes = null,
            lpThreadAttributes = null,
            bInheritHandles = 1,
            dwCreationFlags = CREATE_UNICODE_ENVIRONMENT.convert(),
            lpEnvironment = pinned.addressOf(0),
            lpCurrentDirectory = cwdDir,
            lpStartupInfo = si.ptr,
            lpProcessInformation = pi.ptr,
        ) != 0
    }
    if (!ok) return 1
    val procH = pi.hProcess ?: return 1
    WaitForSingleObject(procH, INFINITE)
    val code = queryWin32ExitCode(procH)
    pi.hThread?.let { CloseHandle(it) }
    CloseHandle(procH)
    code
}

// =================================================================================================
// Buffered debug log writer on Win32 (persistent HANDLE + batched writes)
// =================================================================================================

private object MingwDebugLogManager {
    private const val FLUSH_THRESHOLD = 128
    private val lock: PikLock = createPikLock()

    private class Buffer(val path: String) {
        val pending = ArrayList<String>()
        var handle: HANDLE? = null
    }

    private val buffers = LinkedHashMap<String, Buffer>()

    fun append(path: String, line: String) {
        lock.withLock {
            val buf = buffers.getOrPut(path) { Buffer(path) }
            buf.pending.add(line)
            if (buf.pending.size >= FLUSH_THRESHOLD) {
                flushLocked(buf, closeAfter = false)
            }
        }
    }

    fun close(path: String) {
        lock.withLock {
            val buf = buffers.remove(path) ?: return@withLock
            flushLocked(buf, closeAfter = true)
        }
    }

    fun flushAll() {
        lock.withLock {
            val list = buffers.values.toList()
            buffers.clear()
            for (buf in list) {
                flushLocked(buf, closeAfter = true)
            }
        }
    }

    private fun flushLocked(buf: Buffer, closeAfter: Boolean) {
        if (buf.pending.isNotEmpty()) {
            val chunk = buildString {
                for (l in buf.pending) {
                    append(l)
                    append('\n')
                }
            }
            buf.pending.clear()
            val h = buf.handle ?: openAppendHandle(buf.path)?.also { buf.handle = it }
            if (h != null) {
                writeAllToWin32Handle(h, chunk.encodeToByteArray())
            }
        }
        if (closeAfter && buf.handle != null) {
            CloseHandle(buf.handle)
            buf.handle = null
        }
    }

    private fun openAppendHandle(path: String): HANDLE? {
        ensureWin32ParentDirs(path)
        val h = CreateFileW(
            lpFileName = path,
            dwDesiredAccess = FILE_APPEND_DATA.convert(),
            dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).convert(),
            lpSecurityAttributes = null,
            dwCreationDisposition = OPEN_ALWAYS.convert(),
            dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.convert(),
            hTemplateFile = null,
        )
        return if (h == null || h == INVALID_HANDLE_VALUE) null else h
    }
}

internal actual fun nativeAppendDebugLogLine(path: String, line: String) {
    MingwDebugLogManager.append(path, line)
}

internal actual fun nativeFlushCliDebugLogs() {
    MingwDebugLogManager.flushAll()
}

internal actual fun nativeCloseCliDebugLog(path: String) {
    MingwDebugLogManager.close(path)
}

// =================================================================================================
// File & auth metadata fingerprinting, CWD, atomic cache I/O, private temp files
// =================================================================================================

private fun readWin32FileStamp(path: String): Pair<Long, Long>? = memScoped {
    val data = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(path, GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, data.ptr) == 0) return null
    if ((data.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.convert()) != 0u) return null
    val ft = (data.ftLastWriteTime.dwHighDateTime.toLong() shl 32) or
        (data.ftLastWriteTime.dwLowDateTime.toLong() and 0xFFFF_FFFFL)
    // Convert Windows FILETIME (100ns since 1601-01-01) to Unix epoch milliseconds
    val mtimeMs = (ft / 10_000L) - 11_644_473_600_000L
    val size = (data.nFileSizeHigh.toLong() shl 32) or
        (data.nFileSizeLow.toLong() and 0xFFFF_FFFFL)
    mtimeMs to size
}

internal actual fun nativeCliFileFingerprint(path: String): String? {
    val (mtime, size) = readWin32FileStamp(path) ?: return null
    return "$mtime|$size"
}

private fun readWin32EnvMap(): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val block: CPointer<UShortVar>? = GetEnvironmentStringsW()
    if (block != null) {
        try {
            var offset = 0
            while (block[offset].toInt() != 0) {
                val entry = (block + offset)!!.toKString()
                offset += entry.length + 1
                val eq = entry.indexOf('=', startIndex = if (entry.startsWith('=')) 1 else 0)
                if (eq > 0) {
                    out[entry.substring(0, eq)] = entry.substring(eq + 1)
                }
            }
        } finally {
            FreeEnvironmentStringsW(block)
        }
    }
    return out
}

private fun win32EnvIgnoreCase(env: Map<String, String>, key: String): String? =
    env[key] ?: env.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

private fun win32HomeDir(): String? {
    val env = readWin32EnvMap()
    return win32EnvIgnoreCase(env, "USERPROFILE")?.takeIf { it.isNotBlank() }
        ?: win32EnvIgnoreCase(env, "HOME")?.takeIf { it.isNotBlank() }
}

internal actual fun nativeCliAuthMetadataFingerprint(providerId: String): String {
    val home = win32HomeDir() ?: return ""
    val sep = if (home.endsWith('\\') || home.endsWith('/')) "" else "\\"
    val rels = when (providerId.lowercase()) {
        "codex-cli" -> listOf(".codex\\auth.json", ".codex\\config.toml")
        "claude-cli" -> listOf(".claude\\.credentials.json", ".claude.json")
        "agy-cli" -> listOf(".gemini\\antigravity-cli\\oauth_creds.json", ".gemini\\oauth_creds.json", ".gemini\\antigravity-cli\\settings.json")
        else -> emptyList()
    }
    if (rels.isEmpty()) return ""
    return rels.joinToString(";") { rel ->
        val full = "$home$sep$rel"
        val name = rel.substringAfterLast('\\')
        val stamp = readWin32FileStamp(full)
        if (stamp != null) "$name:${stamp.first}:${stamp.second}" else "$name:0"
    }
}

internal actual fun nativeCliPathEnvFingerprint(): String {
    val env = readWin32EnvMap()
    val pathVal = win32EnvIgnoreCase(env, "PATH").orEmpty()
    val extVal = win32EnvIgnoreCase(env, "PATHEXT").orEmpty()
    return "${nativeFnv1a64(pathVal)}:${nativeFnv1a64(extVal)}"
}

internal actual fun nativeCliCurrentWorkingDir(): String = memScoped {
    val needed = GetCurrentDirectoryW(0u, null).toInt()
    if (needed <= 0) return "."
    val buf = allocArray<UShortVar>(needed + 1)
    val written = GetCurrentDirectoryW((needed + 1).toUInt(), buf).toInt()
    if (written <= 0) "." else buf.toKString()
}

internal actual fun nativeCliDefaultDiscoveryCachePath(): String? {
    val env = readWin32EnvMap()
    val overrideDir = win32EnvIgnoreCase(env, "PIK_CODING_AGENT_DIR")?.trim()?.takeIf { it.isNotEmpty() }
    val base = overrideDir ?: run {
        val home = win32HomeDir() ?: return null
        val sep = if (home.endsWith('\\') || home.endsWith('/')) "" else "\\"
        "$home${sep}.pik\\agent"
    }
    val sep = if (base.endsWith('\\') || base.endsWith('/')) "" else "\\"
    return "${base}${sep}cli-discovery-cache.json"
}

internal actual fun nativeReadCliCacheText(path: String): String? {
    val stamp = readWin32FileStamp(path) ?: return null
    if (stamp.second <= 0L || stamp.second > 4L * 1024L * 1024L) {
        return if (stamp.second == 0L) "" else null
    }
    val bytes = readWin32FileBytes(path, maxBytes = 4 * 1024 * 1024) ?: return null
    return bytes.decodeToString()
}

internal actual fun nativeWriteCliCacheText(path: String, text: String) {
    runCatching {
        ensureWin32ParentDirs(path)
        val pid = GetCurrentProcessId()
        val rand = Random.nextLong().toULong().toString(16)
        val tmpPath = "$path.$pid.$rand.tmp"
        val bytes = text.encodeToByteArray()
        var moved = false
        try {
            if (writeWin32FileBytes(tmpPath, bytes)) {
                if (MoveFileExW(tmpPath, path, MOVEFILE_REPLACE_EXISTING.convert()) != 0) {
                    moved = true
                } else {
                    writeWin32FileBytes(path, bytes)
                }
            }
        } finally {
            if (!moved) DeleteFileW(tmpPath)
        }
    }
}

internal actual fun nativeCreatePrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String {
    val tempDir = memScoped {
        val buf = allocArray<UShortVar>(512)
        val len = GetTempPathW(512u, buf).toInt()
        if (len <= 0) "." else buf.toKString()
    }
    val sep = if (tempDir.endsWith('\\') || tempDir.endsWith('/')) "" else "\\"
    val rand = Random.nextLong().toULong().toString(16)
    val fullPath = "$tempDir$sep$prefix$rand$suffix"
    if (!writeWin32FileBytes(fullPath, bytes)) {
        throw IllegalStateException("Failed creating Win32 temp file at $fullPath")
    }
    return fullPath
}

internal actual fun nativeDeleteTempFileQuietly(path: String) {
    runCatching { DeleteFileW(path) }
}

// =================================================================================================
// Win32 piped StdioLineProcess implementation (bounded Channel(512) + JobObject tree cleanup)
// =================================================================================================

private data class Win32LaunchedProcess(
    val hProcess: HANDLE,
    val hThread: HANDLE,
    val hJob: HANDLE?,
    val hStdinWrite: HANDLE,
    val hStdoutRead: HANDLE,
    val hStderrRead: HANDLE,
)

private fun launchWin32PipedProcess(
    cmdLine: String,
    cwd: String?,
    envBlock: UShortArray?,
    inheritStdin: Boolean,
): Win32LaunchedProcess = memScoped {
    val cmdBuf = cmdLine.wcstr.getPointer(this)
    val cwdDir = cwd?.takeIf { it.isNotBlank() }
    val creationFlags = if (envBlock != null) {
        (CREATE_NO_WINDOW or CREATE_SUSPENDED or CREATE_UNICODE_ENVIRONMENT).convert<UInt>()
    } else {
        (CREATE_NO_WINDOW or CREATE_SUSPENDED).convert<UInt>()
    }

    val stdinRead = alloc<HANDLEVar>()
    val stdinWrite = alloc<HANDLEVar>()
    val stdoutRead = alloc<HANDLEVar>()
    val stdoutWrite = alloc<HANDLEVar>()
    val stderrRead = alloc<HANDLEVar>()
    val stderrWrite = alloc<HANDLEVar>()
    val pi = alloc<PROCESS_INFORMATION>()

    val launched = mingwSpawnLock.withLock {
        val sa = alloc<SECURITY_ATTRIBUTES>().apply {
            nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
            bInheritHandle = 1
            lpSecurityDescriptor = null
        }
        if (CreatePipe(stdinRead.ptr, stdinWrite.ptr, sa.ptr, 0u) == 0) {
            throw IllegalStateException("Failed to create Win32 stdin pipe")
        }
        if (CreatePipe(stdoutRead.ptr, stdoutWrite.ptr, sa.ptr, 0u) == 0) {
            CloseHandle(stdinRead.value); CloseHandle(stdinWrite.value)
            throw IllegalStateException("Failed to create Win32 stdout pipe")
        }
        if (CreatePipe(stderrRead.ptr, stderrWrite.ptr, sa.ptr, 0u) == 0) {
            CloseHandle(stdinRead.value); CloseHandle(stdinWrite.value)
            CloseHandle(stdoutRead.value); CloseHandle(stdoutWrite.value)
            throw IllegalStateException("Failed to create Win32 stderr pipe")
        }

        SetHandleInformation(stdinWrite.value, HANDLE_FLAG_INHERIT.convert(), 0u)
        SetHandleInformation(stdoutRead.value, HANDLE_FLAG_INHERIT.convert(), 0u)
        SetHandleInformation(stderrRead.value, HANDLE_FLAG_INHERIT.convert(), 0u)

        val si = alloc<STARTUPINFOW>().apply {
            cb = sizeOf<STARTUPINFOW>().convert()
            dwFlags = STARTF_USESTDHANDLES.convert()
            hStdInput = stdinRead.value
            hStdOutput = stdoutWrite.value
            hStdError = stderrWrite.value
        }

        val ok = if (envBlock != null) {
            envBlock.usePinned { pinned ->
                CreateProcessW(
                    lpApplicationName = null,
                    lpCommandLine = cmdBuf,
                    lpProcessAttributes = null,
                    lpThreadAttributes = null,
                    bInheritHandles = 1,
                    dwCreationFlags = creationFlags,
                    lpEnvironment = pinned.addressOf(0),
                    lpCurrentDirectory = cwdDir,
                    lpStartupInfo = si.ptr,
                    lpProcessInformation = pi.ptr,
                ) != 0
            }
        } else {
            CreateProcessW(
                lpApplicationName = null,
                lpCommandLine = cmdBuf,
                lpProcessAttributes = null,
                lpThreadAttributes = null,
                bInheritHandles = 1,
                dwCreationFlags = creationFlags,
                lpEnvironment = null,
                lpCurrentDirectory = cwdDir,
                lpStartupInfo = si.ptr,
                lpProcessInformation = pi.ptr,
            ) != 0
        }

        CloseHandle(stdinRead.value)
        CloseHandle(stdoutWrite.value)
        CloseHandle(stderrWrite.value)
        ok
    }

    if (!launched) {
        CloseHandle(stdinWrite.value)
        CloseHandle(stdoutRead.value)
        CloseHandle(stderrRead.value)
        throw IllegalStateException("Failed to start Win32 CLI process: $cmdLine")
    }

    var jobHandle = CreateJobObjectW(null, null)
    if (jobHandle != null) {
        val jeli = alloc<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>()
        jeli.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE.convert()
        val setOk = SetInformationJobObject(
            jobHandle,
            JobObjectExtendedLimitInformation,
            jeli.ptr,
            sizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>().convert(),
        ) != 0
        val assignOk = setOk && AssignProcessToJobObject(jobHandle, pi.hProcess) != 0
        if (!assignOk) {
            CloseHandle(jobHandle)
            jobHandle = null
        }
    }
    ResumeThread(pi.hThread)

    Win32LaunchedProcess(
        hProcess = pi.hProcess!!,
        hThread = pi.hThread!!,
        hJob = jobHandle,
        hStdinWrite = stdinWrite.value!!,
        hStdoutRead = stdoutRead.value!!,
        hStderrRead = stderrRead.value!!,
    )
}

private class MingwStdioLineProcess private constructor(
    private val options: LineProcessOptions,
    private val linesChannel: Channel<String>,
    private val reader: NdjsonLineReader,
    override val exitCode: CompletableDeferred<Int>,
    hProcessInit: HANDLE,
    hThreadInit: HANDLE,
    hJobInit: HANDLE?,
    hStdinInit: HANDLE,
    hStdoutInit: HANDLE,
    hStderrInit: HANDLE,
) : StdioLineProcess {
    private val writeMutex = Mutex()
    private val handleLock: PikLock = createPikLock()
    private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var hProcess: HANDLE? = hProcessInit
    @Volatile private var hThread: HANDLE? = hThreadInit
    @Volatile private var hJob: HANDLE? = hJobInit
    @Volatile private var hStdinWrite: HANDLE? = hStdinInit
    @Volatile private var hStdoutRead: HANDLE? = hStdoutInit
    @Volatile private var hStderrRead: HANDLE? = hStderrInit
    @Volatile private var activeDebugLogSink: ((String, String) -> Unit)? = options.debugLogSink
    @Volatile private var overflowError: CliLineOverflowException? = null
    @Volatile private var closed = false
    @Volatile private var alive = true

    private var stdoutJob: Job? = null
    private var stderrJob: Job? = null

    override val isAlive: Boolean
        get() = !closed && overflowError == null && alive

    override fun setDebugLogSink(sink: ((direction: String, line: String) -> Unit)?) {
        activeDebugLogSink = sink
    }

    internal fun logWire(direction: String, line: String) {
        activeDebugLogSink?.invoke(direction, line)
    }

    internal fun onLineOverflow(err: CliLineOverflowException) {
        if (overflowError == null) overflowError = err
        linesChannel.close(err)
    }

    private fun takeHandle(getter: () -> HANDLE?, setter: (HANDLE?) -> Unit): HANDLE? = handleLock.withLock {
        val h = getter()
        if (h != null) setter(null)
        h
    }

    private fun closeHandleOnce(getter: () -> HANDLE?, setter: (HANDLE?) -> Unit) {
        val h = takeHandle(getter, setter)
        if (h != null) CloseHandle(h)
    }

    fun startReaders() {
        val outH = hStdoutRead!!
        val errH = hStderrRead!!
        val ej = readerScope.launch {
            val dec = NativeCliUtf8StreamDecoder()
            val buf = ByteArray(4096)
            memScoped {
                val readN = alloc<DWORDVar>()
                while (!closed) {
                    readN.value = 0u
                    val ok = buf.usePinned { p ->
                        ReadFile(errH, p.addressOf(0), buf.size.toUInt(), readN.ptr, null) != 0
                    }
                    val n = readN.value.toInt()
                    if (!ok || n <= 0) break
                    val text = dec.decode(buf, n)
                    if (text.isNotEmpty()) reader.feedStderr(text)
                }
            }
            val tail = dec.flush()
            if (tail.isNotEmpty()) reader.feedStderr(tail)
        }
        stderrJob = ej
        stdoutJob = readerScope.launch {
            try {
                val dec = NativeCliUtf8StreamDecoder()
                val buf = ByteArray(32_768)
                memScoped {
                    val readN = alloc<DWORDVar>()
                    while (!closed && overflowError == null) {
                        readN.value = 0u
                        val ok = buf.usePinned { p ->
                            ReadFile(outH, p.addressOf(0), buf.size.toUInt(), readN.ptr, null) != 0
                        }
                        val n = readN.value.toInt()
                        if (!ok || n <= 0) break
                        val text = dec.decode(buf, n)
                        if (text.isNotEmpty()) reader.feedStdout(text)
                    }
                }
                if (overflowError == null) {
                    val tail = dec.flush()
                    if (tail.isNotEmpty()) reader.feedStdout(tail)
                    reader.finishStdout()
                }
            } catch (_: Throwable) {
                // Pipe closed or teardown
            } finally {
                val p = handleLock.withLock { hProcess }
                if (p != null) {
                    WaitForSingleObject(p, 500u)
                }
                val code = handleLock.withLock {
                    val cur = hProcess
                    if (cur != null) queryWin32ExitCode(cur) else -1
                }
                alive = false
                exitCode.complete(code)
                linesChannel.close()
            }
        }
    }

    override suspend fun readLine(): String? {
        val result = linesChannel.receiveCatching()
        result.exceptionOrNull()?.let { throw it }
        val line = result.getOrNull()
        if (line == null) overflowError?.let { throw it }
        return line
    }

    override suspend fun writeLine(line: String) {
        if (closed || !alive) {
            throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        }
        activeDebugLogSink?.invoke("->", line)
        val payload = (line + "\n").encodeToByteArray()
        writeMutex.withLock {
            if (closed || !alive) {
                throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
            }
            val h = hStdinWrite ?: throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
            val ok = withContext(Dispatchers.IO) {
                writeAllToWin32Handle(h, payload)
            }
            if (!ok) {
                val code = if (exitCode.isCompleted) runCatching { exitCode.await() }.getOrNull() else null
                throw CliProcessExitedException(code, reader.stderrTail(), "Failed writing Win32 CLI stdin")
            }
        }
    }

    override fun closeStdin() {
        if (writeMutex.tryLock()) {
            try {
                closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
            } finally {
                writeMutex.unlock()
            }
        }
    }

    override fun stderrTail(): String = reader.stderrTail()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        if (closed && !alive && hProcess == null) return
        closed = true
        linesChannel.close()
        withContext(NonCancellable + Dispatchers.IO) {
            var sentEof = false
            if (writeMutex.tryLock()) {
                try {
                    closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
                    sentEof = true
                } finally {
                    writeMutex.unlock()
                }
            }
            val procH = takeHandle({ hProcess }, { hProcess = it })
            val jobH = takeHandle({ hJob }, { hJob = it })
            if (procH != null) {
                val exitedGracefully = if (sentEof) {
                    val waitMs = graceMs.coerceAtLeast(50L).coerceAtMost(Int.MAX_VALUE.toLong()).toUInt()
                    WaitForSingleObject(procH, waitMs) == WAIT_OBJECT_0.convert<UInt>()
                } else {
                    false
                }
                if (!exitedGracefully) {
                    if (jobH != null) TerminateJobObject(jobH, 1u)
                    TerminateProcess(procH, 1u)
                    val killWait = destroyGraceMs.coerceAtLeast(100L).coerceAtMost(Int.MAX_VALUE.toLong()).toUInt()
                    WaitForSingleObject(procH, killWait)
                }
            }
            if (jobH != null) CloseHandle(jobH)
            writeMutex.withLock {
                closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
            }

            val sj = stdoutJob
            val ej = stderrJob
            stdoutJob = null
            stderrJob = null
            sj?.cancel()
            ej?.cancel()
            withTimeoutOrNull(1_000L) {
                runCatching { sj?.join() }
                runCatching { ej?.join() }
            }
            readerScope.cancel()

            if (sj == null || sj.isCompleted) closeHandleOnce({ hStdoutRead }, { hStdoutRead = it })
            if (ej == null || ej.isCompleted) closeHandleOnce({ hStderrRead }, { hStderrRead = it })
            closeHandleOnce({ hThread }, { hThread = it })

            val finalCode = if (procH != null) {
                val c = queryWin32ExitCode(procH)
                CloseHandle(procH)
                c
            } else {
                -1
            }
            alive = false
            exitCode.complete(finalCode)
        }
    }

    companion object {
        fun start(options: LineProcessOptions): MingwStdioLineProcess {
            val cmdLine = buildMingwCliCommandLine(
                command = options.command,
                args = options.args,
                cwd = options.cwd,
                env = options.env,
                removeEnvKeys = options.removeEnvKeys,
                inheritEnv = options.inheritEnv,
            )
            val envBlock = if (options.env.isNotEmpty() || options.removeEnvKeys.isNotEmpty() || !options.inheritEnv) {
                buildMingwUnicodeEnvBlock(options.inheritEnv, options.removeEnvKeys, options.env)
            } else {
                null
            }
            val launched = launchWin32PipedProcess(
                cmdLine = cmdLine,
                cwd = options.cwd,
                envBlock = envBlock,
                inheritStdin = true,
            )
            val channel = Channel<String>(capacity = MINGW_BOUNDED_LINE_QUEUE)
            val exitDeferred = CompletableDeferred<Int>()
            val maxLineChars = (options.maxLineBytes / 2).coerceAtLeast(65_536)
            var holder: MingwStdioLineProcess? = null
            val reader = NdjsonLineReader(
                maxLineChars = maxLineChars,
                maxStderrChars = options.maxStderrBytes.coerceAtLeast(1_024),
                onLine = { line ->
                    holder?.logWire("<-", line)
                    val sent = channel.trySend(line)
                    if (!sent.isSuccess && !sent.isClosed) {
                        runCatching { runBlocking { channel.send(line) } }
                    }
                },
                onOverflowLine = { dropped ->
                    val err = CliLineOverflowException(maxLineChars, dropped)
                    holder?.onLineOverflow(err) ?: channel.close(err)
                },
            )
            val proc = MingwStdioLineProcess(
                options = options,
                linesChannel = channel,
                reader = reader,
                exitCode = exitDeferred,
                hProcessInit = launched.hProcess,
                hThreadInit = launched.hThread,
                hJobInit = launched.hJob,
                hStdinInit = launched.hStdinWrite,
                hStdoutInit = launched.hStdoutRead,
                hStderrInit = launched.hStderrRead,
            )
            holder = proc
            return proc.apply { startReaders() }
        }
    }
}

// =================================================================================================
// Win32 PATH resolution, npm `.cmd` shim unwrapping, CVE-2024-27980-safe quoting, file/env helpers
// =================================================================================================

internal fun unwrapMingwNpmCmdShim(
    cmdPath: String,
    env: Map<String, String> = emptyMap(),
    inheritEnv: Boolean = true,
): List<String>? {
    val stamp = readWin32FileStamp(cmdPath) ?: return null
    if (stamp.second <= 0L || stamp.second > 16_384L) return null
    val content = readWin32FileBytes(cmdPath, 16_384)?.decodeToString() ?: return null
    if (!content.contains("node", ignoreCase = true)) return null
    val match = MINGW_NPM_SHIM_JS_REGEX.find(content) ?: return null
    val relJs = match.groupValues[1].replace('/', '\\')
    val parentDir = cmdPath.substringBeforeLast('\\', "").ifEmpty { cmdPath.substringBeforeLast('/', "") }
    if (parentDir.isEmpty()) return null
    val scriptPath = "$parentDir\\$relJs"
    if (!isExistingMingwFile(scriptPath)) return null
    val siblingNode = "$parentDir\\node.exe"
    val nodeExe = if (isExistingMingwFile(siblingNode)) {
        siblingNode
    } else {
        resolveMingwExecutableCached("node", parentDir, env, inheritEnv) ?: return null
    }
    val nodeLower = nodeExe.trimEnd('.', ' ').lowercase()
    if (nodeLower.endsWith(".cmd") || nodeLower.endsWith(".bat")) return null
    return listOf(nodeExe, scriptPath)
}

internal fun buildMingwCliCommandLine(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String> = emptyMap(),
    removeEnvKeys: Set<String> = emptySet(),
    inheritEnv: Boolean = true,
): String {
    require('\u0000' !in command) { "Win32 CLI command cannot contain NUL characters" }
    for (a in args) require('\u0000' !in a) { "Win32 CLI argument cannot contain NUL characters" }

    val resolved = resolveMingwExecutableCached(command, cwd, env, inheritEnv) ?: command
    val lowerEnd = resolved.trimEnd('.', ' ').lowercase()
    if (lowerEnd.endsWith(".cmd") || lowerEnd.endsWith(".bat")) {
        val unwrapped = unwrapMingwNpmCmdShim(resolved, env, inheritEnv)
        if (unwrapped != null) {
            return buildMingwArgvString(unwrapped[0], unwrapped.drop(1) + args)
        }
        val inner = quoteMingwBatchArgsSafe(resolved, args)
        return "cmd.exe /d /v:off /s /c \"$inner\""
    }
    return buildMingwArgvString(resolved, args)
}

private fun quoteMingwBatchArgsSafe(command: String, args: List<String>): String {
    val all = buildList(args.size + 1) {
        add(command)
        addAll(args)
    }
    return all.joinToString(" ") { arg ->
        if ('\r' in arg || '\n' in arg || '\u0000' in arg) {
            throw IllegalArgumentException("Windows .cmd/.bat argument cannot contain CR/LF/NUL")
        }
        if ('"' in arg || '%' in arg) {
            throw IllegalArgumentException(
                "Windows .cmd/.bat argument cannot safely contain '\"' or '%' (CVE-2024-27980); invoke the target binary directly.",
            )
        }
        if (arg.isEmpty()) {
            "\"\""
        } else {
            var trailingBs = 0
            var k = arg.length - 1
            while (k >= 0 && arg[k] == '\\') {
                trailingBs++
                k--
            }
            val safe = if (trailingBs > 0) arg + "\\".repeat(trailingBs) else arg
            "\"$safe\""
        }
    }
}

private fun isExistingMingwFile(path: String): Boolean {
    val attrs = GetFileAttributesW(path)
    return attrs != INVALID_FILE_ATTRIBUTES && (attrs and FILE_ATTRIBUTE_DIRECTORY.convert()) == 0u
}

private fun resolveMingwExecutableCached(
    command: String,
    cwd: String?,
    overrideEnv: Map<String, String>,
    inheritEnv: Boolean,
): String? {
    if (command.isBlank()) return null
    val procEnv = if (inheritEnv) readWin32EnvMap() else emptyMap()
    val pathVal = win32EnvIgnoreCase(overrideEnv, "PATH") ?: win32EnvIgnoreCase(procEnv, "PATH").orEmpty()
    val extVal = win32EnvIgnoreCase(overrideEnv, "PATHEXT") ?: win32EnvIgnoreCase(procEnv, "PATHEXT") ?: ".EXE;.CMD;.BAT;.COM"
    val cacheKey = "$command|${cwd.orEmpty()}|${nativeFnv1a64(pathVal)}|${nativeFnv1a64(extVal)}"
    val now = currentTimeMillis()
    val hit = mingwResolveLock.withLock {
        mingwExeCache[cacheKey]?.takeIf { now < it.expiresAtMs }
    }
    if (hit != null) return hit.path
    val resolved = resolveMingwExecutableUncached(command, cwd, pathVal, extVal)
    mingwResolveLock.withLock {
        if (mingwExeCache.size >= MINGW_RESOLVE_CACHE_MAX) mingwExeCache.clear()
        mingwExeCache[cacheKey] = MingwCachedExe(resolved, now + MINGW_RESOLVE_CACHE_TTL_MS)
    }
    return resolved
}

private fun resolveMingwExecutableUncached(
    command: String,
    cwd: String?,
    pathVal: String,
    extVal: String,
): String? {
    val exts = extVal.split(';')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { if (it.startsWith('.')) it else ".$it" }
        .ifEmpty { listOf(".exe", ".cmd", ".bat", ".com") }
    val hasDirSep = '/' in command || '\\' in command
    val hasExt = command.substringAfterLast('/').substringAfterLast('\\').contains('.')

    fun probeBase(base: String): String? {
        if (hasExt && isExistingMingwFile(base)) return base
        for (ext in exts) {
            val cand = base + ext
            if (isExistingMingwFile(cand)) return cand
        }
        if (!hasExt && isExistingMingwFile(base)) return base
        return null
    }

    if (hasDirSep) {
        val norm = command.replace('/', '\\')
        val isAbs = (norm.length >= 2 && norm[1] == ':') || norm.startsWith("\\\\")
        val target = if (isAbs || cwd.isNullOrBlank()) norm else {
            val c = cwd.replace('/', '\\').trimEnd('\\')
            "$c\\$norm"
        }
        return probeBase(target)
    }

    for (rawDir in pathVal.split(';')) {
        val dir = rawDir.trim().trim('"').trimEnd('\\', '/')
        if (dir.isEmpty()) continue
        val hit = probeBase("$dir\\$command")
        if (hit != null) return hit
    }
    return null
}

private fun buildMingwArgvString(command: String, args: List<String>): String {
    val all = buildList(args.size + 1) {
        add(command)
        addAll(args)
    }
    return all.joinToString(" ") { quoteMingwArg(it) }
}

private fun quoteMingwArg(arg: String): String {
    if (arg.isNotEmpty() && arg.none { it == ' ' || it == '\t' || it == '\n' || it == '\r' || it == '"' }) {
        return arg
    }
    val sb = StringBuilder(arg.length + 4)
    sb.append('"')
    var backslashes = 0
    for (ch in arg) {
        when (ch) {
            '\\' -> backslashes++
            '"' -> {
                repeat(backslashes * 2 + 1) { sb.append('\\') }
                sb.append('"')
                backslashes = 0
            }
            else -> {
                if (backslashes > 0) {
                    repeat(backslashes) { sb.append('\\') }
                    backslashes = 0
                }
                sb.append(ch)
            }
        }
    }
    if (backslashes > 0) repeat(backslashes * 2) { sb.append('\\') }
    sb.append('"')
    return sb.toString()
}

private fun buildMingwUnicodeEnvBlock(
    inheritEnv: Boolean,
    removeEnvKeys: Set<String>,
    overrides: Map<String, String>,
): UShortArray {
    val entries = LinkedHashMap<String, Pair<String, String>>()
    val removeUpper = if (removeEnvKeys.isEmpty()) emptySet() else removeEnvKeys.mapTo(HashSet(removeEnvKeys.size * 2)) { it.uppercase() }
    if (inheritEnv) {
        for ((k, v) in readWin32EnvMap()) {
            val ku = k.uppercase()
            if (ku !in removeUpper) {
                entries[ku] = k to v
            }
        }
    }
    for ((k, v) in overrides) {
        entries[k.uppercase()] = k to v
    }
    if (entries.isEmpty()) return UShortArray(2)
    val sorted = entries.entries.sortedBy { it.key }
    var totalUnits = 1
    for (e in sorted) {
        totalUnits += e.value.first.length + 1 + e.value.second.length + 1
    }
    val out = UShortArray(totalUnits)
    var pos = 0
    for (e in sorted) {
        val (k, v) = e.value
        for (ch in k) out[pos++] = ch.code.toUShort()
        out[pos++] = '='.code.toUShort()
        for (ch in v) out[pos++] = ch.code.toUShort()
        out[pos++] = 0u
    }
    out[pos] = 0u
    return out
}

private fun queryWin32ExitCode(hProcess: HANDLE): Int = memScoped {
    val code = alloc<DWORDVar>()
    if (GetExitCodeProcess(hProcess, code.ptr) != 0) code.value.toInt() else -1
}

private fun readWin32HandleToBuilder(handle: HANDLE, out: StringBuilder, maxChars: Int) {
    val dec = NativeCliUtf8StreamDecoder()
    val buf = ByteArray(8192)
    memScoped {
        val readN = alloc<DWORDVar>()
        while (true) {
            readN.value = 0u
            val ok = buf.usePinned { p ->
                ReadFile(handle, p.addressOf(0), buf.size.toUInt(), readN.ptr, null) != 0
            }
            val n = readN.value.toInt()
            if (!ok || n <= 0) break
            val text = dec.decode(buf, n)
            if (text.isNotEmpty() && out.length < maxChars) {
                out.append(text, 0, minOf(text.length, maxChars - out.length))
            }
        }
    }
    val tail = dec.flush()
    if (tail.isNotEmpty() && out.length < maxChars) {
        out.append(tail, 0, minOf(tail.length, maxChars - out.length))
    }
}

private fun writeAllToWin32Handle(handle: HANDLE, bytes: ByteArray): Boolean = memScoped {
    if (bytes.isEmpty()) return true
    val written = alloc<DWORDVar>()
    var offset = 0
    var success = true
    bytes.usePinned { pinned ->
        while (offset < bytes.size) {
            written.value = 0u
            val ok = WriteFile(
                hFile = handle,
                lpBuffer = pinned.addressOf(offset),
                nNumberOfBytesToWrite = (bytes.size - offset).convert(),
                lpNumberOfBytesWritten = written.ptr,
                lpOverlapped = null,
            ) != 0
            val n = written.value.toInt()
            if (!ok || n <= 0) {
                success = false
                break
            }
            offset += n
        }
    }
    success
}

private fun readWin32FileBytes(path: String, maxBytes: Int): ByteArray? {
    val h = CreateFileW(
        lpFileName = path,
        dwDesiredAccess = GENERIC_READ.convert(),
        dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).convert(),
        lpSecurityAttributes = null,
        dwCreationDisposition = OPEN_EXISTING.convert(),
        dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.convert(),
        hTemplateFile = null,
    )
    if (h == null || h == INVALID_HANDLE_VALUE) return null
    return try {
        val chunks = ArrayList<ByteArray>()
        var total = 0
        val buf = ByteArray(16_384)
        memScoped {
            val readN = alloc<DWORDVar>()
            while (total < maxBytes) {
                readN.value = 0u
                val toRead = minOf(buf.size, maxBytes - total)
                val ok = buf.usePinned { p ->
                    ReadFile(h, p.addressOf(0), toRead.toUInt(), readN.ptr, null) != 0
                }
                val n = readN.value.toInt()
                if (!ok || n <= 0) break
                chunks.add(buf.copyOf(n))
                total += n
            }
        }
        val out = ByteArray(total)
        var pos = 0
        for (c in chunks) {
            c.copyInto(out, pos)
            pos += c.size
        }
        out
    } finally {
        CloseHandle(h)
    }
}

private fun writeWin32FileBytes(path: String, bytes: ByteArray): Boolean {
    ensureWin32ParentDirs(path)
    val h = CreateFileW(
        lpFileName = path,
        dwDesiredAccess = GENERIC_WRITE.convert(),
        dwShareMode = (FILE_SHARE_READ or FILE_SHARE_DELETE).convert(),
        lpSecurityAttributes = null,
        dwCreationDisposition = CREATE_ALWAYS.convert(),
        dwFlagsAndAttributes = FILE_ATTRIBUTE_NORMAL.convert(),
        hTemplateFile = null,
    )
    if (h == null || h == INVALID_HANDLE_VALUE) return false
    return try {
        writeAllToWin32Handle(h, bytes)
    } finally {
        CloseHandle(h)
    }
}

private fun ensureWin32ParentDirs(path: String) {
    val norm = path.replace('/', '\\')
    val lastSep = norm.lastIndexOf('\\')
    if (lastSep <= 0) return
    val parent = norm.substring(0, lastSep)
    val attrs = GetFileAttributesW(parent)
    if (attrs != INVALID_FILE_ATTRIBUTES && (attrs and FILE_ATTRIBUTE_DIRECTORY.convert()) != 0u) return
    var i = 0
    while (i < parent.length) {
        val next = parent.indexOf('\\', i + 1)
        val prefix = if (next < 0) parent else parent.substring(0, next)
        if (prefix.length > 2 && !(prefix.length == 3 && prefix[1] == ':')) {
            CreateDirectoryW(prefix, null)
        }
        if (next < 0) break
        i = next
    }
}
