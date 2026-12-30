@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.mcp.transport

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.mcp.protocol.JsonRpcMessage
import dev.pik.mcp.protocol.McpConnectionClosedError
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.getenv
import platform.windows.AssignProcessToJobObject
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CREATE_SUSPENDED
import platform.windows.CREATE_UNICODE_ENVIRONMENT
import platform.windows.CloseHandle
import platform.windows.CreateJobObjectW
import platform.windows.CreatePipe
import platform.windows.CreateProcessW
import platform.windows.DWORDVar
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FreeEnvironmentStringsW
import platform.windows.GetEnvironmentStringsW
import platform.windows.GetFileAttributesW
import platform.windows.HANDLE
import platform.windows.HANDLEVar
import platform.windows.HANDLE_FLAG_INHERIT
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
import platform.windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
import platform.windows.JobObjectExtendedLimitInformation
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
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile
import kotlin.concurrent.Volatile

internal actual fun createNativeStdioTransport(options: StdioTransportOptions): McpTransport =
    MingwStdioTransport(options)

// Serializes Win32 CreatePipe(bInheritHandle=1) -> SetHandleInformation -> CreateProcessW -> CloseHandle
// across concurrent start() calls so sibling children can never inherit another transport's pipe ends.
private val win32SpawnLock: PikLock = createPikLock()

/**
 * Native Windows (MinGW) MCP stdio subprocess transport built on Win32 `CreateProcessW`
 * with three separate anonymous pipes (stdin / stdout / stderr), UTF-8 streaming decode,
 * Unicode environment blocks, and `.cmd`/`.bat` resolution.
 */
public class MingwStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val startMutex = Mutex()
    private val writeMutex = Mutex()
    private val handleLock: PikLock = createPikLock()
    private val lineReader = JsonRpcLineReader(
        maxMessageBytes = options.maxMessageBytes,
        maxStderrBytes = options.maxStderrBytes,
        onMessage = ::emitMessage,
        onError = ::emitError,
    )

    @Volatile
    private var hProcess: HANDLE? = null
    @Volatile
    private var hThread: HANDLE? = null
    @Volatile
    private var hJob: HANDLE? = null
    @Volatile
    private var hStdinWrite: HANDLE? = null
    @Volatile
    private var hStdoutRead: HANDLE? = null
    @Volatile
    private var hStderrRead: HANDLE? = null
    @Volatile
    private var closed = false

    @Volatile
    private var scope: CoroutineScope? = null
    @Volatile
    private var readerJob: Job? = null
    @Volatile
    private var stderrJob: Job? = null

    public fun getStderrTail(): String = lineReader.getStderrTail()

    internal fun hasOpenResources(): Boolean = handleLock.withLock {
        hProcess != null || hThread != null || hJob != null ||
            hStdinWrite != null || hStdoutRead != null || hStderrRead != null || scope != null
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

    override suspend fun start(): Unit = startMutex.withLock {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (hProcess != null) return@withLock

        withContext(Dispatchers.IO) {
            memScoped {
                val cmdLine = buildWin32StdioCommandLine(
                    command = options.command,
                    args = options.args,
                    env = options.env,
                    inheritEnv = options.inheritEnv,
                )
                val cmdBuf = cmdLine.wcstr.getPointer(this)
                val cwdDir = options.cwd?.takeIf { it.isNotBlank() }

                val customEnvBlock: UShortArray? = if (options.env.isNotEmpty() || !options.inheritEnv) {
                    buildUnicodeEnvironmentBlock(options.inheritEnv, options.env)
                } else {
                    null
                }
                val creationFlags = if (customEnvBlock != null) {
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

                val launched = win32SpawnLock.withLock {
                    val sa = alloc<SECURITY_ATTRIBUTES>().apply {
                        nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
                        bInheritHandle = 1
                        lpSecurityDescriptor = null
                    }

                    if (CreatePipe(stdinRead.ptr, stdinWrite.ptr, sa.ptr, 0u) == 0) {
                        throw IllegalStateException("Failed to create Win32 stdin pipe for '${options.command}'")
                    }
                    if (CreatePipe(stdoutRead.ptr, stdoutWrite.ptr, sa.ptr, 0u) == 0) {
                        CloseHandle(stdinRead.value)
                        CloseHandle(stdinWrite.value)
                        throw IllegalStateException("Failed to create Win32 stdout pipe for '${options.command}'")
                    }
                    if (CreatePipe(stderrRead.ptr, stderrWrite.ptr, sa.ptr, 0u) == 0) {
                        CloseHandle(stdinRead.value)
                        CloseHandle(stdinWrite.value)
                        CloseHandle(stdoutRead.value)
                        CloseHandle(stdoutWrite.value)
                        throw IllegalStateException("Failed to create Win32 stderr pipe for '${options.command}'")
                    }

                    // Parent ends must not be inherited by the child process.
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

                    val ok = if (customEnvBlock != null) {
                        customEnvBlock.usePinned { pinned ->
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

                    // Close child pipe ends immediately inside win32SpawnLock before releasing so
                    // sibling spawns cannot inherit them and EOF propagates cleanly.
                    CloseHandle(stdinRead.value)
                    CloseHandle(stdoutWrite.value)
                    CloseHandle(stderrWrite.value)
                    ok
                }

                if (!launched) {
                    CloseHandle(stdinWrite.value)
                    CloseHandle(stdoutRead.value)
                    CloseHandle(stderrRead.value)
                    throw IllegalStateException("Failed to start MCP stdio process '${options.command}'")
                }

                // Attach child to a Job Object while suspended so grandchildren (e.g. cmd.exe -> node)
                // are guaranteed terminated on close() or host exit.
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
                if (closed) {
                    if (jobHandle != null) {
                        TerminateJobObject(jobHandle, 1u)
                        CloseHandle(jobHandle)
                    }
                    pi.hProcess?.let {
                        TerminateProcess(it, 1u)
                        WaitForSingleObject(it, 1_000u)
                        CloseHandle(it)
                    }
                    pi.hThread?.let { CloseHandle(it) }
                    stdinWrite.value?.let { CloseHandle(it) }
                    stdoutRead.value?.let { CloseHandle(it) }
                    stderrRead.value?.let { CloseHandle(it) }
                    throw McpConnectionClosedError("StdioTransport closed during start")
                }
                ResumeThread(pi.hThread)

                val stdoutHandle = stdoutRead.value!!
                val stderrHandle = stderrRead.value!!
                val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val abortedDuringStart = handleLock.withLock {
                    if (closed) {
                        true
                    } else {
                        hProcess = pi.hProcess
                        hThread = pi.hThread
                        hJob = jobHandle
                        hStdinWrite = stdinWrite.value
                        hStdoutRead = stdoutHandle
                        hStderrRead = stderrHandle
                        scope = readerScope
                        false
                    }
                }
                if (abortedDuringStart) {
                    readerScope.cancel()
                    if (jobHandle != null) {
                        TerminateJobObject(jobHandle, 1u)
                        CloseHandle(jobHandle)
                    }
                    pi.hProcess?.let {
                        TerminateProcess(it, 1u)
                        WaitForSingleObject(it, 1_000u)
                        CloseHandle(it)
                    }
                    pi.hThread?.let { CloseHandle(it) }
                    stdinWrite.value?.let { CloseHandle(it) }
                    CloseHandle(stdoutHandle)
                    CloseHandle(stderrHandle)
                    throw McpConnectionClosedError("StdioTransport closed during start")
                }
                val errJob = readerScope.launch {
                    runBlockingPipeReadLoop(handle = stderrHandle, isStdout = false)
                }
                stderrJob = errJob
                readerJob = readerScope.launch {
                    try {
                        runBlockingPipeReadLoop(handle = stdoutHandle, isStdout = true)
                        withTimeoutOrNull(200L) { errJob.join() }
                        lineReader.end()
                    } catch (t: Throwable) {
                        if (!closed) emitError(t)
                    } finally {
                        closed = true
                        // Release all completed reader/exited-process handles immediately on natural exit (0 handle leaks).
                        closeHandleOnce({ hStdoutRead }, { hStdoutRead = it })
                        if (errJob.isCompleted) {
                            closeHandleOnce({ hStderrRead }, { hStderrRead = it })
                        }
                        if (writeMutex.tryLock()) {
                            try {
                                closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
                            } finally {
                                writeMutex.unlock()
                            }
                        }
                        val exitedProcess = handleLock.withLock {
                            val p = hProcess
                            if (p != null && WaitForSingleObject(p, 200u) == WAIT_OBJECT_0.convert<UInt>()) {
                                hProcess = null
                                p
                            } else {
                                null
                            }
                        }
                        if (exitedProcess != null) {
                            CloseHandle(exitedProcess)
                            closeHandleOnce({ hThread }, { hThread = it })
                            closeHandleOnce({ hJob }, { hJob = it })
                        }
                        emitClose()
                        val scopeToCancel = handleLock.withLock {
                            if (scope === readerScope) {
                                scope = null
                                readerScope
                            } else {
                                null
                            }
                        }
                        scopeToCancel?.cancel()
                    }
                }
            }
        }
    }

    /**
     * Dedicated blocking Win32 `ReadFile` loop on `Dispatchers.IO`: wakes instantaneously when
     * pipe data arrives (0ms polling latency, 0 idle CPU wakeups) and returns cleanly on EOF /
     * `ERROR_BROKEN_PIPE` when the child closes the pipe or exits.
     */
    private fun runBlockingPipeReadLoop(
        handle: HANDLE,
        isStdout: Boolean,
    ) {
        val decoder = NativeUtf8StreamDecoder()
        val buf = ByteArray(8192)
        memScoped {
            val bytesRead = alloc<DWORDVar>()
            while (!closed && scope?.isActive == true) {
                bytesRead.value = 0u
                val ok = buf.usePinned { pinned ->
                    ReadFile(handle, pinned.addressOf(0), buf.size.toUInt(), bytesRead.ptr, null) != 0
                }
                val n = bytesRead.value.toInt()
                if (!ok || n <= 0) break
                val text = decoder.decode(buf, n)
                if (text.isNotEmpty()) {
                    if (isStdout) lineReader.feedStdout(text) else lineReader.feedStderr(text)
                }
            }
        }
        val tail = decoder.flush()
        if (tail.isNotEmpty()) {
            if (isStdout) lineReader.feedStdout(tail) else lineReader.feedStderr(tail)
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StdioTransport is closed")
        val payload = (encodeJsonRpcMessageToString(message) + "\n").encodeToByteArray()
        writeMutex.withLock {
            try {
                if (closed) throw McpConnectionClosedError("StdioTransport is closed")
                val handle = hStdinWrite ?: throw McpConnectionClosedError("StdioTransport not started")
                withContext(Dispatchers.IO) {
                    memScoped {
                        val written = alloc<DWORDVar>()
                        var offset = 0
                        payload.usePinned { pinned ->
                            while (offset < payload.size) {
                                written.value = 0u
                                val ok = WriteFile(
                                    hFile = handle,
                                    lpBuffer = pinned.addressOf(offset),
                                    nNumberOfBytesToWrite = (payload.size - offset).convert(),
                                    lpNumberOfBytesWritten = written.ptr,
                                    lpOverlapped = null,
                                ) != 0
                                val n = written.value.toInt()
                                if (!ok || n <= 0) {
                                    throw McpConnectionClosedError("Failed writing to Win32 MCP stdio stdin")
                                }
                                offset += n
                            }
                        }
                    }
                }
            } finally {
                if (closed) {
                    closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
                }
            }
        }
    }

    override suspend fun close() {
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            closeActiveResources()
            startMutex.withLock {
                if (hasOpenResources()) {
                    closeActiveResources()
                }
            }
        }
        emitClose()
    }

    private suspend fun closeActiveResources() {
        if (!hasOpenResources()) return
        // Only close hStdinWrite while holding writeMutex so we never race with an in-flight
        // WriteFile (Win32 HANDLE-reuse UB). If send() is blocked on a full pipe, terminating the
        // child/job closes the pipe's read end immediately, unblocking WriteFile with ERROR_BROKEN_PIPE.
        var sentGracefulEof = false
        if (writeMutex.tryLock()) {
            try {
                closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
                sentGracefulEof = true
            } finally {
                writeMutex.unlock()
            }
        }

        val procH = takeHandle({ hProcess }, { hProcess = it })
        val jobH = takeHandle({ hJob }, { hJob = it })
        if (procH != null) {
            val exitedGracefully = if (sentGracefulEof) {
                val graceMs = minOf(500L, options.closeTimeoutMs).coerceAtLeast(0L)
                WaitForSingleObject(procH, graceMs.toUInt()) == WAIT_OBJECT_0.convert<UInt>()
            } else {
                false
            }
            if (!exitedGracefully) {
                if (jobH != null) TerminateJobObject(jobH, 1u)
                TerminateProcess(procH, 1u)
                WaitForSingleObject(procH, 1_000u)
            }
        }
        // Close the KILL_ON_JOB_CLOSE job object before joining pipe readers so any orphaned
        // grandchild still holding stdout/stderr handles is terminated immediately.
        if (jobH != null) {
            CloseHandle(jobH)
        }
        // Wait for any blocked WriteFile to exit (pipe is broken now) and close stdin cleanly.
        writeMutex.withLock {
            closeHandleOnce({ hStdinWrite }, { hStdinWrite = it })
        }

        val rj = readerJob
        readerJob = null
        val ej = stderrJob
        stderrJob = null
        rj?.cancel()
        ej?.cancel()
        withTimeoutOrNull(1_000L) {
            runCatching { rj?.join() }
            runCatching { ej?.join() }
        }
        val scopeToCancel = handleLock.withLock {
            val s = scope
            scope = null
            s
        }
        scopeToCancel?.cancel()

        // Only close pipe read handles once their reader coroutines have exited ReadFile (avoid Win32 handle-reuse UB).
        if (rj == null || rj.isCompleted) {
            closeHandleOnce({ hStdoutRead }, { hStdoutRead = it })
        }
        if (ej == null || ej.isCompleted) {
            closeHandleOnce({ hStderrRead }, { hStderrRead = it })
        }
        closeHandleOnce({ hThread }, { hThread = it })
        if (procH != null) CloseHandle(procH)
    }
}

internal fun buildWin32StdioCommandLine(
    command: String,
    args: List<String>,
    env: Map<String, String> = emptyMap(),
    inheritEnv: Boolean = true,
): String {
    require('\u0000' !in command) { "Win32 stdio command cannot contain NUL characters" }
    for (arg in args) {
        require('\u0000' !in arg) { "Win32 stdio argument cannot contain NUL characters" }
    }
    val resolved = resolveWin32Command(command, env, inheritEnv)
    val normalizedEnd = resolved.trimEnd('.', ' ').lowercase()
    if (normalizedEnd.endsWith(".cmd") || normalizedEnd.endsWith(".bat")) {
        val inner = quoteWin32BatchArgs(resolved, args)
        return "cmd.exe /d /v:off /s /c \"$inner\""
    }
    return buildWin32ArgvString(resolved, args)
}

/**
 * Safely quotes a `.cmd`/`.bat` invocation for `cmd.exe /d /s /c "..."` without CVE-2024-27980
 * command-injection exposure: rejects CR/LF/NUL, `"` and `%` (which `cmd.exe` interprets even
 * inside quotes), quotes every token unconditionally so shell metacharacters (`&`, `|`, `<`, `>`,
 * `^`, `(`, `)`, `!`) are never executed, and doubles trailing backslashes before closing quotes.
 */
internal fun quoteWin32BatchArgs(command: String, args: List<String>): String {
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

private fun isExistingWin32File(path: String): Boolean {
    val attrs = GetFileAttributesW(path)
    return attrs != INVALID_FILE_ATTRIBUTES && (attrs and FILE_ATTRIBUTE_DIRECTORY.convert()) == 0u
}

private fun resolveWin32Command(
    command: String,
    env: Map<String, String> = emptyMap(),
    inheritEnv: Boolean = true,
): String {
    val normalizedEnd = command.trimEnd('.', ' ').lowercase()
    if (normalizedEnd.endsWith(".exe") || normalizedEnd.endsWith(".com") ||
        normalizedEnd.endsWith(".cmd") || normalizedEnd.endsWith(".bat")
    ) {
        return command
    }
    val extensions = arrayOf(".exe", ".com", ".cmd", ".bat")
    if ('/' in command || '\\' in command) {
        // Prefer executable extensions first so extensionless POSIX shims next to `.cmd` (e.g. npm's `npx` + `npx.cmd`)
        // resolve to the Windows batch/binary target instead of failing CreateProcessW with ERROR_BAD_EXE_FORMAT.
        for (ext in extensions) {
            val candidate = "$command$ext"
            if (isExistingWin32File(candidate)) return candidate
        }
        if (isExistingWin32File(command)) return command
        return command
    }
    val pathEnv = (
        env.entries.firstOrNull { it.key.equals("PATH", ignoreCase = true) }?.value
            ?: if (inheritEnv) (getenv("PATH")?.toKString() ?: getenv("Path")?.toKString()) else null
        ) ?: return command
    for (dir in pathEnv.split(';')) {
        val trimmed = dir.trim().trim('"')
        if (trimmed.isEmpty()) continue
        val sep = if (trimmed.endsWith('\\') || trimmed.endsWith('/')) "" else "\\"
        for (ext in extensions) {
            val candidate = "$trimmed$sep$command$ext"
            if (isExistingWin32File(candidate)) {
                return candidate
            }
        }
    }
    return command
}

private fun buildWin32ArgvString(command: String, args: List<String>): String {
    val all = buildList(args.size + 1) {
        add(command)
        addAll(args)
    }
    return all.joinToString(" ") { quoteWin32Arg(it) }
}

private fun quoteWin32Arg(arg: String): String {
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
    if (backslashes > 0) {
        repeat(backslashes * 2) { sb.append('\\') }
    }
    sb.append('"')
    return sb.toString()
}

private fun buildUnicodeEnvironmentBlock(inheritEnv: Boolean, overrides: Map<String, String>): UShortArray {
    // Preserve Windows case-insensitive environment variable replacement semantics.
    val entries = LinkedHashMap<String, Pair<String, String>>()
    if (inheritEnv) {
        val block: CPointer<UShortVar>? = GetEnvironmentStringsW()
        if (block != null) {
            try {
                var offset = 0
                while (block[offset].toInt() != 0) {
                    val entry = (block + offset)!!.toKString()
                    offset += entry.length + 1
                    val eqIdx = entry.indexOf('=', startIndex = if (entry.startsWith('=')) 1 else 0)
                    if (eqIdx > 0) {
                        val key = entry.substring(0, eqIdx)
                        val value = entry.substring(eqIdx + 1)
                        entries[key.uppercase()] = key to value
                    }
                }
            } finally {
                FreeEnvironmentStringsW(block)
            }
        }
    }
    for ((k, v) in overrides) {
        entries[k.uppercase()] = k to v
    }

    if (entries.isEmpty()) return UShortArray(2)
    // Win32 CREATE_UNICODE_ENVIRONMENT requires entries sorted alphabetically (case-insensitive).
    val sorted = entries.entries.sortedBy { it.key }

    var totalUnits = 1 // final terminating NUL
    for (entry in sorted) {
        val kv = entry.value
        totalUnits += kv.first.length + 1 + kv.second.length + 1
    }

    val out = UShortArray(totalUnits)
    var pos = 0
    for (entry in sorted) {
        val kv = entry.value
        for (ch in kv.first) out[pos++] = ch.code.toUShort()
        out[pos++] = '='.code.toUShort()
        for (ch in kv.second) out[pos++] = ch.code.toUShort()
        out[pos++] = 0u
    }
    out[pos] = 0u
    return out
}
