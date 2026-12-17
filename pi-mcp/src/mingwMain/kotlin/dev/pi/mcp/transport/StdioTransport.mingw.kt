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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.posix.getenv
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CREATE_UNICODE_ENVIRONMENT
import platform.windows.CloseHandle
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
import platform.windows.PROCESS_INFORMATION
import platform.windows.PeekNamedPipe
import platform.windows.ReadFile
import platform.windows.SECURITY_ATTRIBUTES
import platform.windows.STARTF_USESTDHANDLES
import platform.windows.STARTUPINFOW
import platform.windows.SetHandleInformation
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
    private var hStdinWrite: HANDLE? = null
    @Volatile
    private var hStdoutRead: HANDLE? = null
    @Volatile
    private var hStderrRead: HANDLE? = null
    @Volatile
    private var closed = false

    private var scope: CoroutineScope? = null
    private var readerJob: Job? = null

    public fun getStderrTail(): String = lineReader.getStderrTail()

    override suspend fun start() {
        if (closed) throw McpConnectionClosedError("StdioTransport already closed")
        if (hProcess != null) return

        withContext(Dispatchers.Default) {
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

                val cmdLine = buildWin32StdioCommandLine(options.command, options.args)
                val cmdBuf = cmdLine.wcstr.getPointer(this)
                val cwdDir = options.cwd?.takeIf { it.isNotBlank() }

                val customEnvBlock: UShortArray? = if (options.env.isNotEmpty() || !options.inheritEnv) {
                    buildUnicodeEnvironmentBlock(options.inheritEnv, options.env)
                } else {
                    null
                }
                val creationFlags = if (customEnvBlock != null) {
                    (CREATE_NO_WINDOW or CREATE_UNICODE_ENVIRONMENT).convert<UInt>()
                } else {
                    CREATE_NO_WINDOW.convert<UInt>()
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

                hProcess = pi.hProcess
                hThread = pi.hThread
                hStdinWrite = stdinWrite.value
                hStdoutRead = stdoutRead.value
                hStderrRead = stderrRead.value

                val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                scope = readerScope
                readerJob = readerScope.launch {
                    runReadLoop(
                        procHandle = pi.hProcess!!,
                        outHandle = stdoutRead.value!!,
                        errHandle = stderrRead.value!!,
                    )
                }
            }
        }
    }

    private fun runReadLoop(
        procHandle: HANDLE,
        outHandle: HANDLE,
        errHandle: HANDLE,
    ) {
        val stdoutDecoder = NativeUtf8StreamDecoder()
        val stderrDecoder = NativeUtf8StreamDecoder()
        val buf = ByteArray(8192)
        try {
            memScoped {
                val avail = alloc<DWORDVar>()
                val bytesRead = alloc<DWORDVar>()

                fun drainPipe(handle: HANDLE, isStdout: Boolean): Boolean {
                    avail.value = 0u
                    val ok = PeekNamedPipe(handle, null, 0u, null, avail.ptr, null) != 0
                    if (!ok) return false
                    if (avail.value == 0u) return true
                    val toRead = minOf(buf.size.toUInt(), avail.value)
                    val readOk = buf.usePinned { pinned ->
                        ReadFile(handle, pinned.addressOf(0), toRead, bytesRead.ptr, null) != 0
                    }
                    val n = bytesRead.value.toInt()
                    if (readOk && n > 0) {
                        if (isStdout) {
                            val text = stdoutDecoder.decode(buf, n)
                            if (text.isNotEmpty()) lineReader.feedStdout(text)
                        } else {
                            val text = stderrDecoder.decode(buf, n)
                            if (text.isNotEmpty()) lineReader.feedStderr(text)
                        }
                    }
                    return readOk
                }

                while (!closed && scope?.isActive == true) {
                    var didWork = false

                    avail.value = 0u
                    val outOk = PeekNamedPipe(outHandle, null, 0u, null, avail.ptr, null) != 0
                    if (outOk && avail.value > 0u) {
                        drainPipe(outHandle, isStdout = true)
                        didWork = true
                    }

                    avail.value = 0u
                    val errOk = PeekNamedPipe(errHandle, null, 0u, null, avail.ptr, null) != 0
                    if (errOk && avail.value > 0u) {
                        drainPipe(errHandle, isStdout = false)
                        didWork = true
                    }

                    if (didWork) continue

                    val waitRes = WaitForSingleObject(procHandle, 10u)
                    if (waitRes == WAIT_OBJECT_0.convert<UInt>() || !outOk) {
                        // Drain all remaining buffered bytes after child exits.
                        while (true) {
                            avail.value = 0u
                            if (PeekNamedPipe(outHandle, null, 0u, null, avail.ptr, null) == 0 || avail.value == 0u) break
                            if (!drainPipe(outHandle, isStdout = true)) break
                        }
                        while (true) {
                            avail.value = 0u
                            if (PeekNamedPipe(errHandle, null, 0u, null, avail.ptr, null) == 0 || avail.value == 0u) break
                            if (!drainPipe(errHandle, isStdout = false)) break
                        }
                        break
                    }
                }
            }

            val outTail = stdoutDecoder.flush()
            if (outTail.isNotEmpty()) lineReader.feedStdout(outTail)
            val errTail = stderrDecoder.flush()
            if (errTail.isNotEmpty()) lineReader.feedStderr(errTail)
            lineReader.end()
        } catch (t: Throwable) {
            if (!closed) emitError(t)
        } finally {
            closed = true
            emitClose()
        }
    }

    override suspend fun send(message: JsonRpcMessage, options: McpSendOptions) {
        if (closed) throw McpConnectionClosedError("StdioTransport is closed")
        val payload = (encodeJsonRpcMessageToString(message) + "\n").encodeToByteArray()
        writeMutex.withLock {
            if (closed) throw McpConnectionClosedError("StdioTransport is closed")
            val handle = hStdinWrite ?: throw McpConnectionClosedError("StdioTransport not started")
            withContext(Dispatchers.Default) {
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
        if (closed && hProcess == null) return
        closed = true
        withContext(NonCancellable + Dispatchers.Default) {
            writeMutex.withLock {
                val stdinH = hStdinWrite
                hStdinWrite = null
                if (stdinH != null) {
                    CloseHandle(stdinH)
                }
            }

            val procH = hProcess
            if (procH != null) {
                val graceMs = minOf(500L, options.closeTimeoutMs).coerceAtLeast(0L)
                val res = WaitForSingleObject(procH, graceMs.toUInt())
                if (res != WAIT_OBJECT_0.convert<UInt>()) {
                    TerminateProcess(procH, 1u)
                    WaitForSingleObject(procH, 1_000u)
                }
            }

            val rj = readerJob
            readerJob = null
            rj?.cancel()
            runCatching { rj?.join() }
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

private fun buildWin32StdioCommandLine(command: String, args: List<String>): String {
    val resolved = resolveWin32Command(command)
    val lower = resolved.lowercase()
    if (lower.endsWith(".cmd") || lower.endsWith(".bat")) {
        val inner = buildWin32ArgvString(resolved, args)
        return "cmd.exe /d /s /c \"$inner\""
    }
    return buildWin32ArgvString(resolved, args)
}

private fun resolveWin32Command(command: String): String {
    val lower = command.lowercase()
    if (lower.endsWith(".exe") || lower.endsWith(".com") || lower.endsWith(".cmd") || lower.endsWith(".bat")) {
        return command
    }
    if ('/' in command || '\\' in command) return command
    val pathEnv = getenv("PATH")?.toKString() ?: getenv("Path")?.toKString() ?: return command
    val extensions = arrayOf(".exe", ".com", ".cmd", ".bat")
    for (dir in pathEnv.split(';')) {
        val trimmed = dir.trim().trim('"')
        if (trimmed.isEmpty()) continue
        val sep = if (trimmed.endsWith('\\') || trimmed.endsWith('/')) "" else "\\"
        for (ext in extensions) {
            val candidate = "$trimmed$sep$command$ext"
            val attrs = GetFileAttributesW(candidate)
            if (attrs != INVALID_FILE_ATTRIBUTES && (attrs and FILE_ATTRIBUTE_DIRECTORY.convert()) == 0u) {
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
