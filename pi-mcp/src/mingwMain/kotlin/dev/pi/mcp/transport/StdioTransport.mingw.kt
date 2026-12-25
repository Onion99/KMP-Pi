@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.mcp.transport

import dev.pi.mcp.protocol.JsonRpcMessage
import dev.pi.mcp.protocol.McpConnectionClosedError
import dev.pi.mcp.protocol.encodeJsonRpcMessageToString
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

/**
 * Native Windows (MinGW) MCP stdio subprocess transport built on Win32 `CreateProcessW`
 * with three separate anonymous pipes (stdin / stdout / stderr), UTF-8 streaming decode,
 * Unicode environment blocks, and `.cmd`/`.bat` resolution.
 */
public class MingwStdioTransport(
    private val options: StdioTransportOptions,
) : TransportEvents() {
    private val writeMutex = Mutex()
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

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (hProcess != null) return

        withContext(Dispatchers.IO) {
            memScoped {
                val sa = alloc<SECURITY_ATTRIBUTES>().apply {
                    nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
                    bInheritHandle = 1
                    lpSecurityDescriptor = null
                }

                val stdinRead = alloc<HANDLEVar>()
                val stdinWrite = alloc<HANDLEVar>()
                val stdoutRead = alloc<HANDLEVar>()
                val stdoutWrite = alloc<HANDLEVar>()
                val stderrRead = alloc<HANDLEVar>()
                val stderrWrite = alloc<HANDLEVar>()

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
                val pi = alloc<PROCESS_INFORMATION>()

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

                val launched = if (customEnvBlock != null) {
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

                // Close child pipe ends immediately in parent so EOF propagates cleanly.
                CloseHandle(stdinRead.value)
                CloseHandle(stdoutWrite.value)
                CloseHandle(stderrWrite.value)

                if (!launched) {
                    CloseHandle(stdinWrite.value)
                    CloseHandle(stdoutRead.value)
                    CloseHandle(stderrRead.value)
                    throw IllegalStateException("Failed to start MCP stdio process '${options.command}'")
                }

                // Attach child to a Job Object while suspended so grandchildren (e.g. cmd.exe -> node)
                // are guaranteed terminated on close() or host exit.
                val jobHandle = CreateJobObjectW(null, null)
                if (jobHandle != null) {
                    val jeli = alloc<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>()
                    jeli.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE.convert()
                    SetInformationJobObject(
                        jobHandle,
                        JobObjectExtendedLimitInformation,
                        jeli.ptr,
                        sizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>().convert(),
                    )
                    AssignProcessToJobObject(jobHandle, pi.hProcess)
                }
                ResumeThread(pi.hThread)

                val stdoutHandle = stdoutRead.value!!
                val stderrHandle = stderrRead.value!!
                hProcess = pi.hProcess
                hThread = pi.hThread
                hJob = jobHandle
                hStdinWrite = stdinWrite.value
                hStdoutRead = stdoutHandle
                hStderrRead = stderrHandle

                val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                scope = readerScope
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
                        emitClose()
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
        }
    }

    override suspend fun close() {
        if (closed && hProcess == null && hJob == null && hStdinWrite == null &&
            hStdoutRead == null && hStderrRead == null && scope == null
        ) return
        closed = true
        withContext(NonCancellable + Dispatchers.IO) {
            // Close stdin handle directly so any blocked WriteFile unblocks without deadlocking on writeMutex.
            val stdinH = hStdinWrite
            hStdinWrite = null
            if (stdinH != null) {
                CloseHandle(stdinH)
            }

            val procH = hProcess
            val jobH = hJob
            hJob = null
            if (procH != null) {
                val graceMs = minOf(500L, options.closeTimeoutMs).coerceAtLeast(0L)
                val res = WaitForSingleObject(procH, graceMs.toUInt())
                if (res != WAIT_OBJECT_0.convert<UInt>()) {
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
            scope?.cancel()
            scope = null

            hStdoutRead?.let { CloseHandle(it) }
            hStdoutRead = null
            hStderrRead?.let { CloseHandle(it) }
            hStderrRead = null
            hThread?.let { CloseHandle(it) }
            hThread = null
            hProcess?.let { CloseHandle(it) }
            hProcess = null
        }
        emitClose()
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

    var totalUnits = 1 // final terminating NUL
    for ((_, kv) in entries) {
        totalUnits += kv.first.length + 1 + kv.second.length + 1
    }
    if (entries.isEmpty()) return UShortArray(2)

    val out = UShortArray(totalUnits)
    var pos = 0
    for ((_, kv) in entries) {
        for (ch in kv.first) out[pos++] = ch.code.toUShort()
        out[pos++] = '='.code.toUShort()
        for (ch in kv.second) out[pos++] = ch.code.toUShort()
        out[pos++] = 0u
    }
    out[pos] = 0u
    return out
}
