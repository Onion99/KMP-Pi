@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.cli.process

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSProcessInfo
import platform.posix.EINTR
import platform.posix.FD_CLOEXEC
import platform.posix.F_GETFD
import platform.posix.F_SETFD
import platform.posix.O_APPEND
import platform.posix.RTLD_LAZY
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_TRUNC
import platform.posix.O_WRONLY
import platform.posix.SIGKILL
import platform.posix.SIGPIPE
import platform.posix.SIGTERM
import platform.posix.SIG_DFL
import platform.posix.SIG_IGN
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.WNOHANG
import platform.posix.X_OK
import platform.posix._exit
import platform.posix.access
import platform.posix.chdir
import platform.posix.close
import platform.posix.dup2
import platform.posix.errno
import platform.posix.execve
import platform.posix.fcntl
import platform.posix.fork
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.getpid
import platform.posix.kill
import platform.posix.mkdir
import platform.posix.open
import platform.posix.pipe
import platform.posix.read
import platform.posix.rename
import platform.posix.setsid
import platform.posix.signal
import platform.posix.stat
import platform.posix.unlink
import platform.posix.waitpid
import platform.posix.write
import kotlin.concurrent.Volatile
import kotlin.random.Random

private const val MAC_RESOLVE_CACHE_TTL_MS: Long = 30_000L
private const val MAC_RESOLVE_CACHE_MAX: Int = 256
private const val MAC_BOUNDED_LINE_QUEUE: Int = 512
private const val MAC_MAX_CAPTURE_CHARS: Int = 2 * 1024 * 1024

private val macCliSpawnLock: PikLock = createPikLock()
private val macResolveLock: PikLock = createPikLock()
private data class MacCachedExe(val path: String?, val expiresAtMs: Long)
private val macExeCache = LinkedHashMap<String, MacCachedExe>()

internal actual fun nativeIsCliProcessSupported(): Boolean = true

internal actual fun nativeResolveCliExecutable(command: String, cwd: String?): String? {
    if (command.isBlank()) return null
    val pathVal = getenv("PATH")?.toKString().orEmpty()
    val key = "$command|${cwd.orEmpty()}|${nativeFnv1a64(pathVal)}"
    val now = currentTimeMillis()
    val hit = macResolveLock.withLock {
        macExeCache[key]?.takeIf { now < it.expiresAtMs }
    }
    if (hit != null) return hit.path
    val resolved = resolveMacExec(command, cwd, pathVal)
    macResolveLock.withLock {
        if (macExeCache.size >= MAC_RESOLVE_CACHE_MAX) macExeCache.clear()
        macExeCache[key] = MacCachedExe(resolved, now + MAC_RESOLVE_CACHE_TTL_MS)
    }
    return resolved
}

internal actual suspend fun nativeSpawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess =
    withContext(Dispatchers.IO) {
        MacStdioLineProcess.start(options)
    }

internal actual suspend fun nativeRunCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult = withContext(Dispatchers.IO) {
    val launched = launchMacPipedProcess(command, args, cwd, env, removeEnvKeys, inheritEnv = true)
    close(launched.stdinWriteFd)

    val stdoutBuf = StringBuilder(4096)
    val stderrBuf = StringBuilder(1024)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val outJob = scope.launch { readMacFdToBuilder(launched.stdoutReadFd, stdoutBuf, MAC_MAX_CAPTURE_CHARS) }
    val errJob = scope.launch { readMacFdToBuilder(launched.stderrReadFd, stderrBuf, MAC_MAX_CAPTURE_CHARS) }

    val deadline = currentTimeMillis() + timeoutMs.coerceAtLeast(100L)
    var exitCode = -1
    var exited = false
    while (currentTimeMillis() < deadline) {
        val status = pollMacWaitPid(launched.pid)
        if (status != null) {
            exitCode = status
            exited = true
            break
        }
        delay(10L)
    }
    if (!exited) {
        kill(-launched.pid, SIGKILL)
        kill(launched.pid, SIGKILL)
        waitMacPidBlocking(launched.pid)
    }
    withTimeoutOrNull(if (!exited) 500L else 2_000L) {
        outJob.join()
        errJob.join()
    }
    scope.cancel()
    close(launched.stdoutReadFd)
    close(launched.stderrReadFd)

    CommandCaptureResult(
        exitCode = if (exited) exitCode else -1,
        stdout = stdoutBuf.toString(),
        stderr = stderrBuf.toString(),
        timedOut = !exited,
    )
}

internal actual fun nativeRunCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int = memScoped {
    val merged = buildMacEnvMap(inheritEnv = true, removeEnvKeys = removeEnvKeys, overrides = env)
    val resolved = resolveMacExec(command, cwd, merged["PATH"].orEmpty()) ?: return 1
    val argv = allocArray<CPointerVar<ByteVar>>(args.size + 2)
    argv[0] = command.cstr.ptr
    for (i in args.indices) argv[i + 1] = args[i].cstr.ptr
    argv[args.size + 1] = null
    val envList = merged.entries.toList()
    val envp = allocArray<CPointerVar<ByteVar>>(envList.size + 1)
    for (i in envList.indices) envp[i] = "${envList[i].key}=${envList[i].value}".cstr.ptr
    envp[envList.size] = null
    val cwdPtr = cwd?.takeIf { it.isNotBlank() }?.cstr?.getPointer(this)
    val execPtr = resolved.cstr.getPointer(this)
    val (chdirFn, execveFn) = resolveMacForkSyscalls()

    val pid = fork()
    if (pid < 0) return 1
    if (pid == 0) {
        signal(SIGPIPE, SIG_DFL)
        if (cwdPtr != null && chdirFn(cwdPtr) != 0) _exit(126)
        execveFn(execPtr, argv, envp)
        _exit(127)
    }
    waitMacPidBlocking(pid)
}

private typealias MacPosixChdirFn = CPointer<CFunction<(CPointer<ByteVar>?) -> Int>>
private typealias MacPosixExecveFn = CPointer<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>

private val macForkSyscallLock = createPikLock()
private var cachedMacChdirFn: MacPosixChdirFn? = null
private var cachedMacExecveFn: MacPosixExecveFn? = null

private fun resolveMacForkSyscalls(): Pair<MacPosixChdirFn, MacPosixExecveFn> {
    val existingChdir = cachedMacChdirFn
    val existingExecve = cachedMacExecveFn
    if (existingChdir != null && existingExecve != null) return existingChdir to existingExecve
    return macForkSyscallLock.withLock {
        val c = cachedMacChdirFn ?: run {
            val h = dlopen(null, RTLD_LAZY)
            (dlsym(h, "chdir") ?: throw IllegalStateException("dlsym(chdir) failed"))
                .reinterpret<CFunction<(CPointer<ByteVar>?) -> Int>>()
                .also { cachedMacChdirFn = it }
        }
        val e = cachedMacExecveFn ?: run {
            val h = dlopen(null, RTLD_LAZY)
            (dlsym(h, "execve") ?: throw IllegalStateException("dlsym(execve) failed"))
                .reinterpret<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>()
                .also { cachedMacExecveFn = it }
        }
        c to e
    }
}

private object MacDebugLogManager {
    private const val FLUSH_THRESHOLD = 128
    private val lock: PikLock = createPikLock()
    private class Buffer(val path: String) {
        val pending = ArrayList<String>()
        var fd: Int = -1
    }
    private val buffers = LinkedHashMap<String, Buffer>()

    fun append(path: String, line: String) {
        lock.withLock {
            val buf = buffers.getOrPut(path) { Buffer(path) }
            buf.pending.add(line)
            if (buf.pending.size >= FLUSH_THRESHOLD) flushLocked(buf, closeAfter = false)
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
            for (buf in list) flushLocked(buf, closeAfter = true)
        }
    }

    private fun flushLocked(buf: Buffer, closeAfter: Boolean) {
        if (buf.pending.isNotEmpty()) {
            val chunk = buildString {
                for (l in buf.pending) { append(l); append('\n') }
            }
            buf.pending.clear()
            if (buf.fd < 0) {
                ensureMacParentDirs(buf.path)
                buf.fd = open(buf.path, O_CREAT or O_WRONLY or O_APPEND, 0x180)
            }
            if (buf.fd >= 0) writeAllMacFd(buf.fd, chunk.encodeToByteArray())
        }
        if (closeAfter && buf.fd >= 0) {
            close(buf.fd)
            buf.fd = -1
        }
    }
}

internal actual fun nativeAppendDebugLogLine(path: String, line: String) {
    MacDebugLogManager.append(path, line)
}

internal actual fun nativeFlushCliDebugLogs() {
    MacDebugLogManager.flushAll()
}

internal actual fun nativeCloseCliDebugLog(path: String) {
    MacDebugLogManager.close(path)
}

private fun readMacFileStamp(path: String): Pair<Long, Long>? = memScoped {
    val st = alloc<stat>()
    if (stat(path, st.ptr) != 0) return null
    if ((st.st_mode.toInt() and S_IFMT) != S_IFREG) return null
    val mtimeMs = st.st_mtimespec.tv_sec * 1000L + st.st_mtimespec.tv_nsec / 1_000_000L
    mtimeMs to st.st_size.toLong()
}

internal actual fun nativeCliFileFingerprint(path: String): String? {
    val (mtime, size) = readMacFileStamp(path) ?: return null
    return "$mtime|$size"
}

internal actual fun nativeCliAuthMetadataFingerprint(providerId: String): String {
    val home = getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() } ?: return ""
    val sep = if (home.endsWith('/')) "" else "/"
    val rels = when (providerId.lowercase()) {
        "codex-cli" -> listOf(".codex/auth.json", ".codex/config.toml")
        "claude-cli" -> listOf(".claude/.credentials.json", ".claude.json")
        "agy-cli" -> listOf(".gemini/antigravity-cli/oauth_creds.json", ".gemini/oauth_creds.json", ".gemini/antigravity-cli/settings.json")
        else -> emptyList()
    }
    if (rels.isEmpty()) return ""
    return rels.joinToString(";") { rel ->
        val name = rel.substringAfterLast('/')
        val stamp = readMacFileStamp("$home$sep$rel")
        if (stamp != null) "$name:${stamp.first}:${stamp.second}" else "$name:0"
    }
}

internal actual fun nativeCliPathEnvFingerprint(): String {
    val pathVal = getenv("PATH")?.toKString().orEmpty()
    return "${nativeFnv1a64(pathVal)}:0"
}

internal actual fun nativeCliCurrentWorkingDir(): String = memScoped {
    val buf = allocArray<ByteVar>(4096)
    getcwd(buf, 4096.convert())?.toKString() ?: "."
}

internal actual fun nativeCliDefaultDiscoveryCachePath(): String? {
    val overrideDir = getenv("PIK_CODING_AGENT_DIR")?.toKString()?.trim()?.takeIf { it.isNotEmpty() }
    val base = overrideDir ?: run {
        val home = getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() } ?: return null
        "${home.trimEnd('/')}/.pik/agent"
    }
    return "${base.trimEnd('/')}/cli-discovery-cache.json"
}

internal actual fun nativeReadCliCacheText(path: String): String? {
    val stamp = readMacFileStamp(path) ?: return null
    if (stamp.second > 4L * 1024L * 1024L) return null
    val fd = open(path, O_RDONLY, 0)
    if (fd < 0) return null
    return try {
        val sb = StringBuilder()
        readMacFdToBuilder(fd, sb, 4 * 1024 * 1024)
        sb.toString()
    } finally {
        close(fd)
    }
}

internal actual fun nativeWriteCliCacheText(path: String, text: String) {
    runCatching {
        ensureMacParentDirs(path)
        val tmp = "$path.${getpid()}.${Random.nextLong().toULong().toString(16)}.tmp"
        val fd = open(tmp, O_CREAT or O_WRONLY or O_TRUNC, 0x180)
        if (fd < 0) return
        val ok = try {
            writeAllMacFd(fd, text.encodeToByteArray())
        } finally {
            close(fd)
        }
        if (!ok || rename(tmp, path) != 0) {
            unlink(tmp)
        }
    }
}

internal actual fun nativeCreatePrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String {
    val tmpDir = getenv("TMPDIR")?.toKString()?.takeIf { it.isNotBlank() }?.trimEnd('/') ?: "/tmp"
    val full = "$tmpDir/$prefix${Random.nextLong().toULong().toString(16)}$suffix"
    val fd = open(full, O_CREAT or O_WRONLY or O_TRUNC, 0x180)
    if (fd < 0) throw IllegalStateException("Failed creating temp file $full")
    try {
        if (!writeAllMacFd(fd, bytes)) throw IllegalStateException("Failed writing temp file $full")
    } finally {
        close(fd)
    }
    return full
}

internal actual fun nativeDeleteTempFileQuietly(path: String) {
    runCatching { unlink(path) }
}

private data class MacLaunchedProcess(
    val pid: Int,
    val stdinWriteFd: Int,
    val stdoutReadFd: Int,
    val stderrReadFd: Int,
)

private fun launchMacPipedProcess(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    inheritEnv: Boolean,
): MacLaunchedProcess = memScoped {
    signal(SIGPIPE, SIG_IGN)
    val merged = buildMacEnvMap(inheritEnv, removeEnvKeys, env)
    val resolved = resolveMacExec(command, cwd, merged["PATH"].orEmpty())
        ?: throw IllegalStateException("CLI executable not found: $command")
    val argv = allocArray<CPointerVar<ByteVar>>(args.size + 2)
    argv[0] = command.cstr.ptr
    for (i in args.indices) argv[i + 1] = args[i].cstr.ptr
    argv[args.size + 1] = null
    val envList = merged.entries.toList()
    val envp = allocArray<CPointerVar<ByteVar>>(envList.size + 1)
    for (i in envList.indices) envp[i] = "${envList[i].key}=${envList[i].value}".cstr.ptr
    envp[envList.size] = null
    val cwdPtr = cwd?.takeIf { it.isNotBlank() }?.cstr?.getPointer(this)
    val execPtr = resolved.cstr.getPointer(this)
    val (chdirFn, execveFn) = resolveMacForkSyscalls()

    val stdinPipe = allocArray<IntVar>(2)
    val stdoutPipe = allocArray<IntVar>(2)
    val stderrPipe = allocArray<IntVar>(2)

    var pid = -1
    var inWrite = -1
    var outRead = -1
    var errRead = -1

    macCliSpawnLock.withLock {
        if (pipe(stdinPipe) != 0) throw IllegalStateException("Failed creating stdin pipe")
        if (pipe(stdoutPipe) != 0) {
            close(stdinPipe[0]); close(stdinPipe[1])
            throw IllegalStateException("Failed creating stdout pipe")
        }
        if (pipe(stderrPipe) != 0) {
            close(stdinPipe[0]); close(stdinPipe[1])
            close(stdoutPipe[0]); close(stdoutPipe[1])
            throw IllegalStateException("Failed creating stderr pipe")
        }
        setMacCloExec(stdinPipe[0]); setMacCloExec(stdinPipe[1])
        setMacCloExec(stdoutPipe[0]); setMacCloExec(stdoutPipe[1])
        setMacCloExec(stderrPipe[0]); setMacCloExec(stderrPipe[1])

        pid = fork()
        if (pid == 0) {
            signal(SIGPIPE, SIG_DFL)
            setsid()
            dup2(stdinPipe[0], STDIN_FILENO)
            dup2(stdoutPipe[1], STDOUT_FILENO)
            dup2(stderrPipe[1], STDERR_FILENO)
            close(stdinPipe[0]); close(stdinPipe[1])
            close(stdoutPipe[0]); close(stdoutPipe[1])
            close(stderrPipe[0]); close(stderrPipe[1])
            if (cwdPtr != null && chdirFn(cwdPtr) != 0) _exit(126)
            execveFn(execPtr, argv, envp)
            _exit(127)
        }
        close(stdinPipe[0])
        close(stdoutPipe[1])
        close(stderrPipe[1])
        inWrite = stdinPipe[1]
        outRead = stdoutPipe[0]
        errRead = stderrPipe[0]
    }
    if (pid < 0) {
        close(inWrite); close(outRead); close(errRead)
        throw IllegalStateException("fork() failed for '$command'")
    }
    MacLaunchedProcess(pid, inWrite, outRead, errRead)
}

private class MacStdioLineProcess private constructor(
    private val options: LineProcessOptions,
    private val linesChannel: Channel<String>,
    private val reader: NdjsonLineReader,
    override val exitCode: CompletableDeferred<Int>,
    private var pid: Int,
    private var stdinWriteFd: Int,
    private var stdoutReadFd: Int,
    private var stderrReadFd: Int,
) : StdioLineProcess {
    private val writeMutex = Mutex()
    private val fdLock: PikLock = createPikLock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var activeDebugLogSink: ((String, String) -> Unit)? = options.debugLogSink
    @Volatile private var overflowError: CliLineOverflowException? = null
    @Volatile private var closed = false
    @Volatile private var alive = true
    private var reapStarted = false
    private var outJob: Job? = null
    private var errJob: Job? = null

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

    private fun closeFdOnce(getter: () -> Int, setter: (Int) -> Unit) {
        val fd = fdLock.withLock {
            val cur = getter()
            if (cur >= 0) setter(-1)
            cur
        }
        if (fd >= 0) close(fd)
    }

    fun startReaders() {
        val outFd = stdoutReadFd
        val errFd = stderrReadFd
        errJob = scope.launch {
            val dec = NativeCliUtf8StreamDecoder()
            val buf = ByteArray(4096)
            while (!closed) {
                val n = buf.usePinned { read(errFd, it.addressOf(0), buf.size.convert()).toInt() }
                if (n < 0) { if (errno == EINTR) continue else break }
                if (n == 0) break
                val text = dec.decode(buf, n)
                if (text.isNotEmpty()) reader.feedStderr(text)
            }
            val tail = dec.flush()
            if (tail.isNotEmpty()) reader.feedStderr(tail)
        }
        outJob = scope.launch {
            try {
                val dec = NativeCliUtf8StreamDecoder()
                val buf = ByteArray(32_768)
                while (!closed && overflowError == null) {
                    val n = buf.usePinned { read(outFd, it.addressOf(0), buf.size.convert()).toInt() }
                    if (n < 0) { if (errno == EINTR) continue else break }
                    if (n == 0) break
                    val text = dec.decode(buf, n)
                    if (text.isNotEmpty()) reader.feedStdout(text)
                }
                if (overflowError == null) {
                    val tail = dec.flush()
                    if (tail.isNotEmpty()) reader.feedStdout(tail)
                    reader.finishStdout()
                }
            } finally {
                val p = fdLock.withLock {
                    if (!reapStarted && pid > 0) {
                        reapStarted = true
                        pid
                    } else {
                        -1
                    }
                }
                val code = if (p > 0) waitMacPidBlocking(p) else -1
                if (p > 0) {
                    fdLock.withLock { if (pid == p) pid = -1 }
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
        if (closed || !alive) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
        activeDebugLogSink?.invoke("->", line)
        val bytes = (line + "\n").encodeToByteArray()
        writeMutex.withLock {
            val fd = fdLock.withLock { stdinWriteFd }
            if (closed || fd < 0) throw CliProcessExitedException(null, reader.stderrTail(), "CLI stdin is closed")
            val ok = withContext(Dispatchers.IO) { writeAllMacFd(fd, bytes) }
            if (!ok) throw CliProcessExitedException(null, reader.stderrTail(), "Failed writing macOS CLI stdin")
        }
    }

    override fun closeStdin() {
        if (writeMutex.tryLock()) {
            try { closeFdOnce({ stdinWriteFd }, { stdinWriteFd = it }) } finally { writeMutex.unlock() }
        }
    }

    override fun stderrTail(): String = reader.stderrTail()

    override suspend fun close(graceMs: Long, destroyGraceMs: Long) {
        if (closed && !alive) return
        closed = true
        linesChannel.close()
        withContext(NonCancellable + Dispatchers.IO) {
            closeStdin()
            val exited = withTimeoutOrNull(graceMs.coerceAtLeast(50L)) { exitCode.await() } != null
            if (!exited) {
                val p = fdLock.withLock { pid }
                if (p > 0) {
                    kill(-p, SIGTERM)
                    kill(p, SIGTERM)
                    if (withTimeoutOrNull(destroyGraceMs.coerceAtLeast(100L)) { exitCode.await() } == null) {
                        kill(-p, SIGKILL)
                        kill(p, SIGKILL)
                        withTimeoutOrNull(500L) { exitCode.await() }
                    }
                }
            }
            writeMutex.withLock { closeFdOnce({ stdinWriteFd }, { stdinWriteFd = it }) }
            outJob?.cancel(); errJob?.cancel()
            withTimeoutOrNull(500L) {
                runCatching { outJob?.join() }
                runCatching { errJob?.join() }
            }
            scope.cancel()
            closeFdOnce({ stdoutReadFd }, { stdoutReadFd = it })
            closeFdOnce({ stderrReadFd }, { stderrReadFd = it })
            alive = false
            exitCode.complete(-1)
        }
    }

    companion object {
        fun start(options: LineProcessOptions): MacStdioLineProcess {
            val launched = launchMacPipedProcess(
                options.command, options.args, options.cwd, options.env, options.removeEnvKeys, options.inheritEnv,
            )
            val channel = Channel<String>(capacity = MAC_BOUNDED_LINE_QUEUE)
            val exitDeferred = CompletableDeferred<Int>()
            val maxLineChars = (options.maxLineBytes / 2).coerceAtLeast(65_536)
            var holder: MacStdioLineProcess? = null
            val reader = NdjsonLineReader(
                maxLineChars = maxLineChars,
                maxStderrChars = options.maxStderrBytes.coerceAtLeast(1_024),
                onLine = { line ->
                    holder?.logWire("<-", line)
                    val sent = channel.trySend(line)
                    if (!sent.isSuccess && !sent.isClosed) runCatching { runBlocking { channel.send(line) } }
                },
                onOverflowLine = { dropped ->
                    val err = CliLineOverflowException(maxLineChars, dropped)
                    holder?.onLineOverflow(err) ?: channel.close(err)
                },
            )
            val proc = MacStdioLineProcess(
                options, channel, reader, exitDeferred,
                launched.pid, launched.stdinWriteFd, launched.stdoutReadFd, launched.stderrReadFd,
            )
            holder = proc
            return proc.apply { startReaders() }
        }
    }
}

private fun buildMacEnvMap(
    inheritEnv: Boolean,
    removeEnvKeys: Set<String>,
    overrides: Map<String, String>,
): Map<String, String> {
    val removeLower = if (removeEnvKeys.isEmpty()) emptySet() else removeEnvKeys.mapTo(HashSet(removeEnvKeys.size * 2)) { it.lowercase() }
    val out = LinkedHashMap<String, String>()
    if (inheritEnv) {
        for ((kObj, vObj) in NSProcessInfo.processInfo.environment) {
            val k = kObj?.toString() ?: continue
            val v = vObj?.toString() ?: continue
            if (k.lowercase() !in removeLower) out[k] = v
        }
    }
    for ((k, v) in overrides) out[k] = v
    return out
}

private fun resolveMacExec(command: String, cwd: String?, pathEnv: String): String? {
    if ('/' in command) {
        val target = if (command.startsWith('/') || cwd.isNullOrBlank()) command else "${cwd.trimEnd('/')}/$command"
        return if (access(target, X_OK) == 0 && readMacFileStamp(target) != null) target else null
    }
    for (dir in pathEnv.split(':')) {
        val d = dir.trim().trimEnd('/')
        if (d.isEmpty()) continue
        val cand = "$d/$command"
        if (access(cand, X_OK) == 0 && readMacFileStamp(cand) != null) return cand
    }
    return null
}

private fun setMacCloExec(fd: Int) {
    val flags = fcntl(fd, F_GETFD, 0)
    if (flags >= 0) fcntl(fd, F_SETFD, flags or FD_CLOEXEC)
}

private fun pollMacWaitPid(pid: Int): Int? = memScoped {
    val status = alloc<IntVar>()
    val r = waitpid(pid, status.ptr, WNOHANG)
    if (r == pid) decodeMacWaitStatus(status.value) else null
}

private fun waitMacPidBlocking(pid: Int): Int = memScoped {
    val status = alloc<IntVar>()
    var exitResult = -1
    while (true) {
        val r = waitpid(pid, status.ptr, 0)
        if (r == pid) {
            exitResult = decodeMacWaitStatus(status.value)
            break
        }
        if (r < 0 && errno == EINTR) continue
        break
    }
    exitResult
}

private fun decodeMacWaitStatus(status: Int): Int {
    val sig = status and 0x7F
    return if (sig == 0) (status shr 8) and 0xFF else 128 + sig
}

private fun readMacFdToBuilder(fd: Int, out: StringBuilder, maxChars: Int) {
    val dec = NativeCliUtf8StreamDecoder()
    val buf = ByteArray(8192)
    while (true) {
        val n = buf.usePinned { read(fd, it.addressOf(0), buf.size.convert()).toInt() }
        if (n < 0) { if (errno == EINTR) continue else break }
        if (n == 0) break
        val text = dec.decode(buf, n)
        if (text.isNotEmpty() && out.length < maxChars) out.append(text, 0, minOf(text.length, maxChars - out.length))
    }
    val tail = dec.flush()
    if (tail.isNotEmpty() && out.length < maxChars) out.append(tail, 0, minOf(tail.length, maxChars - out.length))
}

private fun writeAllMacFd(fd: Int, bytes: ByteArray): Boolean {
    var offset = 0
    var success = true
    bytes.usePinned { p ->
        while (offset < bytes.size) {
            val n = write(fd, p.addressOf(offset), (bytes.size - offset).convert()).toInt()
            if (n < 0) {
                if (errno == EINTR) continue
                success = false
                break
            }
            if (n == 0) {
                success = false
                break
            }
            offset += n
        }
    }
    return success
}

private fun ensureMacParentDirs(path: String) {
    val lastSlash = path.lastIndexOf('/')
    if (lastSlash <= 0) return
    val parent = path.substring(0, lastSlash)
    var i = 1
    while (i <= parent.length) {
        val next = parent.indexOf('/', i)
        val prefix = if (next < 0) parent else parent.substring(0, next)
        if (prefix.isNotEmpty()) mkdir(prefix, 0x1ED.convert())
        if (next < 0) break
        i = next + 1
    }
}
