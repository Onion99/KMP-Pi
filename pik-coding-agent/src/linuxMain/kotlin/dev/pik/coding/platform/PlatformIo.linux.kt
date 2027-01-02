@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.platform

import dev.pik.ai.util.currentTimeMillis
import dev.pik.coding.resources.decodeFileUri
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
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
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.posix.DT_DIR
import platform.posix.DT_LNK
import platform.posix.DT_REG
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.ENOENT
import platform.posix.EWOULDBLOCK
import platform.posix.FD_CLOEXEC
import platform.posix.FILE
import platform.posix.F_DUPFD
import platform.posix.F_GETFD
import platform.posix.F_GETFL
import platform.posix.F_SETFD
import platform.posix.F_SETFL
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.POLLERR
import platform.posix.POLLHUP
import platform.posix.POLLIN
import platform.posix.RTLD_LAZY
import platform.posix.SIGKILL
import platform.posix.STDERR_FILENO
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO
import platform.posix.S_IFDIR
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.WNOHANG
import platform.posix.X_OK
import platform.posix._exit
import platform.posix.__environ
import platform.posix.access
import platform.posix.chdir
import platform.posix.chmod
import platform.posix.close
import platform.posix.closedir
import platform.posix.dlopen
import platform.posix.dlsym
import platform.posix.dup2
import platform.posix.errno
import platform.posix.execvp
import platform.posix.fcntl
import platform.posix.fopen
import platform.posix.fork
import platform.posix.free
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.kill
import platform.posix.mkdir
import platform.posix.open
import platform.posix.opendir
import platform.posix.pipe
import platform.posix.poll
import platform.posix.pollfd
import platform.posix.read
import platform.posix.readdir
import platform.posix.realpath
import platform.posix.remove
import platform.posix.rename
import platform.posix.setsid
import platform.posix.stat
import platform.posix.waitpid
import platform.posix.write

internal actual fun nativePathInfo(path: String): NativePathInfo = memScoped {
    val st = alloc<stat>()
    if (stat(path, st.ptr) != 0) {
        return NativePathInfo(exists = false, isDirectory = false, isFile = false, size = 0L, modifiedMs = 0L)
    }
    val mode = st.st_mode.toInt() and S_IFMT
    val mtimeMs = st.st_mtim.tv_sec * 1000L + st.st_mtim.tv_nsec / 1_000_000L
    NativePathInfo(
        exists = true,
        isDirectory = mode == S_IFDIR,
        isFile = mode == S_IFREG,
        size = st.st_size,
        modifiedMs = mtimeMs,
    )
}

internal actual fun nativeMakeDir(path: String): Boolean = mkdir(path, 0x1EDu) == 0

internal actual fun nativeTempDir(): String =
    getenv("TMPDIR")?.toKString()?.takeIf { it.isNotBlank() } ?: "/tmp"

internal actual fun nativeUserHomeDir(): String =
    getenv("HOME")?.toKString()?.takeIf { it.isNotBlank() } ?: "."

internal actual fun nativeCurrentWorkingDir(): String = memScoped {
    val buf = allocArray<ByteVar>(4096)
    getcwd(buf, 4096.convert())?.toKString() ?: "."
}

internal actual fun nativeIsWindows(): Boolean = false

internal actual fun nativeRestrictPrivateFile(path: String) {
    chmod(path, 0x180.convert())
}

internal actual fun nativeOpenFile(path: String, mode: String): CPointer<FILE>? = fopen(path, mode)

internal actual fun nativeListDirWithMetadata(path: String): List<DirEntryMeta> {
    val dir = opendir(path) ?: return emptyList()
    val base = path.trimEnd('/')
    val sep = if (base.isEmpty()) "/" else "$base/"
    val result = mutableListOf<DirEntryMeta>()
    try {
        while (true) {
            val entry = readdir(dir) ?: break
            val name = entry.pointed.d_name.toKString()
            if (name == "." || name == "..") continue
            val childPath = "$sep$name"
            val dType = entry.pointed.d_type.toInt() and 0xFF
            when (dType) {
                DT_DIR -> result += DirEntryMeta(
                    name = name,
                    path = childPath,
                    isDirectory = true,
                    isSymbolicLink = false,
                    size = 0L,
                )
                DT_REG -> result += DirEntryMeta(
                    name = name,
                    path = childPath,
                    isDirectory = false,
                    isSymbolicLink = false,
                )
                else -> {
                    val info = nativePathInfo(childPath)
                    result += DirEntryMeta(
                        name = name,
                        path = childPath,
                        isDirectory = info.isDirectory,
                        isSymbolicLink = true,
                        size = if (info.exists) info.size else -1L,
                        modifiedMs = if (info.exists) info.modifiedMs else -1L,
                    )
                }
            }
        }
    } finally {
        closedir(dir)
    }
    return result
}

internal actual fun nativeListDir(path: String): List<DirEntry> =
    nativeListDirWithMetadata(path).map { DirEntry(name = it.name, path = it.path, isDirectory = it.isDirectory) }

internal actual fun nativeRename(from: String, to: String): Boolean = rename(from, to) == 0

internal actual fun nativeRemove(path: String): Boolean = remove(path) == 0

private typealias CodingLinuxChdirFn = CPointer<CFunction<(CPointer<ByteVar>?) -> Int>>
private typealias CodingLinuxExecveFn = CPointer<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>

private val codingLinuxForkSyscallLock = dev.pik.ai.util.createPikLock()
private var cachedCodingLinuxChdirFn: CodingLinuxChdirFn? = null
private var cachedCodingLinuxExecveFn: CodingLinuxExecveFn? = null

private fun resolveCodingLinuxForkSyscalls(): Pair<CodingLinuxChdirFn, CodingLinuxExecveFn> {
    val existingChdir = cachedCodingLinuxChdirFn
    val existingExecve = cachedCodingLinuxExecveFn
    if (existingChdir != null && existingExecve != null) return existingChdir to existingExecve
    return codingLinuxForkSyscallLock.withLock {
        val c = cachedCodingLinuxChdirFn ?: run {
            val h = dlopen(null, RTLD_LAZY)
            (dlsym(h, "chdir") ?: throw IllegalStateException("dlsym(chdir) failed"))
                .reinterpret<CFunction<(CPointer<ByteVar>?) -> Int>>()
                .also { cachedCodingLinuxChdirFn = it }
        }
        val e = cachedCodingLinuxExecveFn ?: run {
            val h = dlopen(null, RTLD_LAZY)
            (dlsym(h, "execve") ?: throw IllegalStateException("dlsym(execve) failed"))
                .reinterpret<CFunction<(CPointer<ByteVar>?, CPointer<CPointerVar<ByteVar>>?, CPointer<CPointerVar<ByteVar>>?) -> Int>>()
                .also { cachedCodingLinuxExecveFn = it }
        }
        c to e
    }
}

private fun resolveLinuxExecPathBeforeFork(cmd: String): String? {
    if (cmd.isEmpty()) return null
    if ('/' in cmd) return if (access(cmd, X_OK) == 0) cmd else null
    val pathEnv = getenv("PATH")?.toKString().orEmpty()
    for (dir in pathEnv.split(':')) {
        val base = dir.ifEmpty { "." }.trimEnd('/')
        val candidate = "$base/$cmd"
        if (access(candidate, X_OK) == 0) return candidate
    }
    return null
}

private fun openDevNullCloExec(flags: Int): Int {
    val fd = open("/dev/null", flags)
    if (fd >= 0) {
        val cur = fcntl(fd, F_GETFD, 0)
        if (cur >= 0) fcntl(fd, F_SETFD, cur or FD_CLOEXEC)
    }
    return fd
}

private fun tryLinuxClipboardCommand(args: List<String>, bytes: ByteArray): Boolean = memScoped {
    val resolvedExec = resolveLinuxExecPathBeforeFork(args[0]) ?: return false
    val inPipe = allocArray<IntVar>(2)
    if (pipe(inPipe) != 0) return false
    val readFd = inPipe[0]
    val writeFd = inPipe[1]
    val devNullW = openDevNullCloExec(O_WRONLY)
    val argv = allocArray<CPointerVar<ByteVar>>(args.size + 1)
    for (i in args.indices) argv[i] = args[i].cstr.ptr
    argv[args.size] = null
    val execPtr = resolvedExec.cstr.getPointer(this)
    val (_, execveFn) = resolveCodingLinuxForkSyscalls()
    val envp = __environ

    val pid = fork()
    if (pid < 0) {
        if (devNullW >= 0) close(devNullW)
        close(readFd)
        close(writeFd)
        return false
    }
    if (pid == 0) {
        dup2(readFd, STDIN_FILENO)
        if (devNullW >= 0) {
            dup2(devNullW, STDOUT_FILENO)
            dup2(devNullW, STDERR_FILENO)
            if (devNullW > STDERR_FILENO) close(devNullW)
        }
        close(readFd)
        close(writeFd)
        execveFn(execPtr, argv, envp)
        _exit(127)
    }
    if (devNullW >= 0) close(devNullW)
    close(readFd)
    if (bytes.isNotEmpty()) {
        bytes.usePinned { pinned ->
            var offset = 0
            while (offset < bytes.size) {
                val n = write(writeFd, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                if (n > 0) {
                    offset += n
                } else if (n < 0 && errno == EINTR) {
                    continue
                } else {
                    break
                }
            }
        }
    }
    close(writeFd)
    val status = alloc<IntVar>()
    while (true) {
        val r = waitpid(pid, status.ptr, 0)
        if (r < 0 && errno == EINTR) continue
        break
    }
    status.value == 0
}

internal actual fun nativeCopyToClipboard(text: String): Boolean {
    val bytes = text.encodeToByteArray()
    val candidates = listOf(
        listOf("wl-copy"),
        listOf("xclip", "-selection", "clipboard"),
        listOf("xsel", "--clipboard", "--input"),
    )
    return candidates.any { tryLinuxClipboardCommand(it, bytes) }
}

private fun readLinuxClipboardCommandBytes(args: List<String>, maxBytes: Int = 20 * 1024 * 1024): ByteArray? = memScoped {
    val resolvedExec = resolveLinuxExecPathBeforeFork(args[0]) ?: return null
    val outPipe = allocArray<IntVar>(2)
    if (pipe(outPipe) != 0) return null
    val readFd = outPipe[0]
    val writeFd = outPipe[1]
    val devNullIn = openDevNullCloExec(O_RDONLY)
    val devNullErr = openDevNullCloExec(O_WRONLY)
    val argv = allocArray<CPointerVar<ByteVar>>(args.size + 1)
    for (i in args.indices) argv[i] = args[i].cstr.ptr
    argv[args.size] = null
    val execPtr = resolvedExec.cstr.getPointer(this)
    val (_, execveFn) = resolveCodingLinuxForkSyscalls()
    val envp = __environ

    val pid = fork()
    if (pid < 0) {
        if (devNullIn >= 0) close(devNullIn)
        if (devNullErr >= 0) close(devNullErr)
        close(readFd)
        close(writeFd)
        return null
    }
    if (pid == 0) {
        if (devNullIn >= 0) {
            dup2(devNullIn, STDIN_FILENO)
            if (devNullIn > STDERR_FILENO) close(devNullIn)
        }
        dup2(writeFd, STDOUT_FILENO)
        if (devNullErr >= 0) {
            dup2(devNullErr, STDERR_FILENO)
            if (devNullErr > STDERR_FILENO) close(devNullErr)
        }
        close(readFd)
        close(writeFd)
        execveFn(execPtr, argv, envp)
        _exit(127)
    }
    if (devNullIn >= 0) close(devNullIn)
    if (devNullErr >= 0) close(devNullErr)
    close(writeFd)

    val chunks = ArrayList<ByteArray>()
    var total = 0
    var exceeded = false
    val buf = ByteArray(8192)
    buf.usePinned { pinned ->
        while (true) {
            val n = read(readFd, pinned.addressOf(0), buf.size.convert()).toInt()
            if (n > 0) {
                if (total + n > maxBytes) {
                    exceeded = true
                    break
                }
                chunks.add(buf.copyOf(n))
                total += n
            } else if (n == 0) {
                break
            } else if (errno == EINTR) {
                continue
            } else {
                break
            }
        }
    }
    close(readFd)
    val status = alloc<IntVar>()
    while (true) {
        val r = waitpid(pid, status.ptr, 0)
        if (r < 0 && errno == EINTR) continue
        break
    }
    if (exceeded || status.value != 0 || total <= 0) return null
    val out = ByteArray(total)
    var off = 0
    for (c in chunks) {
        c.copyInto(out, off)
        off += c.size
    }
    out
}

internal actual suspend fun nativeReadClipboard(): ClipboardPayload? = withContext(Dispatchers.IO) {
    val isWayland = !getenv("WAYLAND_DISPLAY")?.toKString().isNullOrBlank()
    val preferredMimes = listOf("image/png", "image/jpeg", "image/webp", "image/gif", "image/bmp")

    if (isWayland) {
        val types = readLinuxClipboardCommandBytes(listOf("wl-paste", "--list-types"), maxBytes = 64 * 1024)
            ?.decodeToString()?.lineSequence()?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
            .orEmpty()
        if (types.isNotEmpty()) {
            val filePaths = if ("text/uri-list" in types) {
                readLinuxClipboardCommandBytes(listOf("wl-paste", "--type", "text/uri-list", "--no-newline"), maxBytes = 256 * 1024)
                    ?.decodeToString()?.lineSequence()?.map { it.trim() }
                    ?.filter { it.startsWith("file://", ignoreCase = true) }?.map(::decodeFileUri)?.toList().orEmpty()
            } else {
                emptyList()
            }
            val imgMime = if (filePaths.isEmpty()) preferredMimes.firstOrNull { it in types } else null
            val clipImg = imgMime?.let { mime ->
                readLinuxClipboardCommandBytes(listOf("wl-paste", "--type", mime, "--no-newline"))
                    ?.takeIf { detectImageMimeTypeFromBytes(it) != null }
                    ?.let { ClipboardImage(it, mime) }
            }
            val text = readLinuxClipboardCommandBytes(listOf("wl-paste", "--no-newline"), maxBytes = 4 * 1024 * 1024)
                ?.decodeToString()?.takeIf { it.isNotEmpty() }
            val payload = ClipboardPayload(filePaths = filePaths, image = clipImg, text = text)
            if (!payload.isEmpty) return@withContext payload
        }
    }

    val targets = readLinuxClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-t", "TARGETS", "-o"), maxBytes = 64 * 1024)
        ?.decodeToString()?.lineSequence()?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.toSet()
        .orEmpty()
    if (targets.isNotEmpty()) {
        val filePaths = if ("text/uri-list" in targets) {
            readLinuxClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-t", "text/uri-list", "-o"), maxBytes = 256 * 1024)
                ?.decodeToString()?.lineSequence()?.map { it.trim() }
                ?.filter { it.startsWith("file://", ignoreCase = true) }?.map(::decodeFileUri)?.toList().orEmpty()
        } else {
            emptyList()
        }
        val imgMime = if (filePaths.isEmpty()) preferredMimes.firstOrNull { it in targets } else null
        val clipImg = imgMime?.let { mime ->
            readLinuxClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-t", mime, "-o"))
                ?.takeIf { detectImageMimeTypeFromBytes(it) != null }
                ?.let { ClipboardImage(it, mime) }
        }
        val text = readLinuxClipboardCommandBytes(listOf("xclip", "-selection", "clipboard", "-o"), maxBytes = 4 * 1024 * 1024)
            ?.decodeToString()?.takeIf { it.isNotEmpty() }
        val payload = ClipboardPayload(filePaths = filePaths, image = clipImg, text = text)
        if (!payload.isEmpty) return@withContext payload
    }

    val xselText = readLinuxClipboardCommandBytes(listOf("xsel", "--clipboard", "--output"), maxBytes = 4 * 1024 * 1024)
        ?.decodeToString()?.takeIf { it.isNotEmpty() }
    ClipboardPayload(text = xselText).takeUnless { it.isEmpty }
}

internal actual suspend fun nativeOpenExternalEditor(initialText: String, extension: String): String? =
    withContext(Dispatchers.IO) {
        val editorRaw = getenv("VISUAL")?.toKString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: getenv("EDITOR")?.toKString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: "vi"
        val fs = defaultFileSystem()
        val tmpPath = fs.createTempFile("pik-edit-", extension)
        try {
            fs.writeText(tmpPath, initialText)
            val cmdParts = prepareExternalEditorCommand(editorRaw, tmpPath)
            val exitStatus = memScoped {
                val resolvedExec = resolveLinuxExecPathBeforeFork(cmdParts[0])
                    ?: throw ExternalEditorException("Could not start editor '${cmdParts.first()}'")
                val argv = allocArray<CPointerVar<ByteVar>>(cmdParts.size + 1)
                for (i in cmdParts.indices) argv[i] = cmdParts[i].cstr.ptr
                argv[cmdParts.size] = null
                val execPtr = resolvedExec.cstr.getPointer(this)
                val (_, execveFn) = resolveCodingLinuxForkSyscalls()
                val envp = __environ
                val pid = fork()
                if (pid < 0) throw ExternalEditorException("fork() failed launching '${cmdParts.first()}'")
                if (pid == 0) {
                    execveFn(execPtr, argv, envp)
                    _exit(127)
                }
                val status = alloc<IntVar>()
                while (true) {
                    val r = waitpid(pid, status.ptr, 0)
                    if (r < 0 && errno == EINTR) continue
                    break
                }
                status.value
            }
            val code = if ((exitStatus and 0x7F) == 0) (exitStatus ushr 8) and 0xFF else 1
            if (code == 127) {
                throw ExternalEditorException("Could not start editor '${cmdParts.first()}'")
            }
            if (code != 0) {
                throw ExternalEditorException("Editor '${cmdParts.first()}' exited with code $code")
            }
            fs.readText(tmpPath)
        } finally {
            runCatching { nativeRemove(tmpPath) }
        }
    }

internal actual fun nativeWritePrivateBytes(path: String, bytes: ByteArray) {
    val fd = open(path, O_WRONLY or O_CREAT or O_EXCL, 0x180)
    if (fd < 0) throw IllegalStateException("Cannot securely create private file: $path")
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val written = write(fd, pinned.addressOf(offset), (bytes.size - offset).convert()).toInt()
                    if (written < 0) {
                        if (errno == EINTR) continue
                        throw IllegalStateException("Failed writing private file: $path")
                    }
                    if (written == 0) throw IllegalStateException("Failed writing private file: $path")
                    offset += written
                }
            }
        }
    } finally {
        close(fd)
    }
}

internal actual fun nativeRealPath(path: String): String? {
    val resolved = realpath(path, null) ?: return null
    return try {
        resolved.toKString()
    } finally {
        free(resolved)
    }
}

private fun resolveLinuxShellArgs(command: String, shell: ShellKind): List<String> = when (shell) {
    ShellKind.POWERSHELL -> listOf("pwsh", "-NoProfile", "-NonInteractive", "-Command", command)
    ShellKind.BASH -> {
        val custom = getenv("PIK_SHELL")?.toKString()?.trim()?.takeIf { it.isNotEmpty() && access(it, X_OK) == 0 }
        listOf(custom ?: "/bin/sh", "-c", command)
    }
    ShellKind.AUTO -> listOf("/bin/sh", "-c", command)
}

internal actual fun createNativeProcessExecutor(): ProcessExecutor = object : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runLinuxProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = null,
        createSpillFile = null,
        shell = ShellKind.AUTO,
        onOutputChunk = onOutputChunk,
    )

    override suspend fun executeWithSpill(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int,
        createSpillFile: (() -> String)?,
        shell: ShellKind,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runLinuxProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        shell = shell,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = DEFAULT_MAX_SPILL_BYTES,
    )

    override suspend fun executeWithSpill(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int,
        createSpillFile: (() -> String)?,
        shell: ShellKind,
        maxSpillBytes: Long,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runLinuxProcess(
        command = command,
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        shell = shell,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = maxSpillBytes,
    )

    override suspend fun executeDirect(
        binary: String,
        args: List<String>,
        cwd: String,
        timeoutMs: Long?,
    ): ProcessResult {
        require(binary.isNotBlank() && '\u0000' !in binary && '\n' !in binary && '\r' !in binary) {
            "Invalid executable name for executeDirect"
        }
        for (a in args) require('\u0000' !in a) { "NUL byte not permitted in executeDirect arguments" }
        return runLinuxProcessArgs(
            execArgs = buildList(args.size + 1) { add(binary); addAll(args) },
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxTailBytes = null,
            createSpillFile = null,
            onOutputChunk = {},
            maxSpillBytes = DEFAULT_MAX_SPILL_BYTES,
        )
    }

    private suspend fun runLinuxProcess(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        shell: ShellKind,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult = runLinuxProcessArgs(
        execArgs = resolveLinuxShellArgs(command, shell),
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = maxSpillBytes,
    )

    private suspend fun runLinuxProcessArgs(
        execArgs: List<String>,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult = withContext(Dispatchers.IO) {
        memScoped {
            val outPipe = allocArray<IntVar>(2)
            if (pipe(outPipe) != 0) {
                return@withContext ProcessResult(output = "Failed to create output pipe", exitCode = 1)
            }
            val readFd = outPipe[0]
            val writeFd = outPipe[1]
            // Prevent pipe descriptor leaks across concurrent forks; dup2() clears CLOEXEC on child stdio.
            val readFdFlags = fcntl(readFd, F_GETFD, 0)
            if (readFdFlags >= 0) fcntl(readFd, F_SETFD, readFdFlags or FD_CLOEXEC)
            val writeFdFlags = fcntl(writeFd, F_GETFD, 0)
            if (writeFdFlags >= 0) fcntl(writeFd, F_SETFD, writeFdFlags or FD_CLOEXEC)

            val shellArgs = execArgs
            val cmd = shellArgs[0]
            val resolvedExec = resolveLinuxExecPathBeforeFork(cmd)
            if (resolvedExec == null) {
                close(readFd)
                close(writeFd)
                return@withContext ProcessResult(output = "Shell executable not found: $cmd", exitCode = 127)
            }
            val devNull = openDevNullCloExec(O_RDONLY)
            val argv = allocArray<CPointerVar<ByteVar>>(shellArgs.size + 1)
            for (i in shellArgs.indices) argv[i] = shellArgs[i].cstr.ptr
            argv[shellArgs.size] = null
            val cwdPtr = cwd.takeIf { it.isNotBlank() }?.cstr?.getPointer(this)
            val execPtr = resolvedExec.cstr.getPointer(this)
            val (chdirFn, execveFn) = resolveCodingLinuxForkSyscalls()
            val envp = __environ

            val pid = fork()
            if (pid < 0) {
                if (devNull >= 0) close(devNull)
                close(readFd)
                close(writeFd)
                return@withContext ProcessResult(output = "fork() failed", exitCode = 1)
            }
            if (pid == 0) {
                setsid()
                if (devNull >= 0) {
                    dup2(devNull, STDIN_FILENO)
                    if (devNull > STDERR_FILENO) close(devNull)
                }
                dup2(writeFd, STDOUT_FILENO)
                dup2(writeFd, STDERR_FILENO)
                close(readFd)
                close(writeFd)
                if (cwdPtr != null && chdirFn(cwdPtr) != 0) {
                    _exit(126)
                }
                execveFn(execPtr, argv, envp)
                _exit(127)
            }

            if (devNull >= 0) close(devNull)
            close(writeFd)
            val flags = fcntl(readFd, F_GETFL, 0)
            if (flags >= 0) fcntl(readFd, F_SETFL, flags or O_NONBLOCK)

            val spill = NativeOutputSpillBuffer(maxTailBytes, createSpillFile, maxSpillBytes)
            val decoder = NativeUtf8StreamDecoder()
            val buf = ByteArray(8192)
            val pfd = alloc<pollfd>()
            val statusVar = alloc<IntVar>()
            statusVar.value = 0
            val deadline = timeoutMs?.takeIf { it > 0L }?.let { currentTimeMillis() + it }
            var timedOut = false
            var reaped = false

            fun waitpidNoIntr(flags: Int): Int {
                while (true) {
                    val r = waitpid(pid, statusVar.ptr, flags)
                    if (r < 0 && errno == EINTR) continue
                    return r
                }
            }

            fun killProcessGroupAndReap() {
                kill(-pid, SIGKILL)
                kill(pid, SIGKILL)
                if (!reaped) {
                    waitpidNoIntr(0)
                    reaped = true
                }
            }

            try {
                var eof = false
                while (!eof) {
                    try {
                        coroutineContext.ensureActive()
                    } catch (e: CancellationException) {
                        killProcessGroupAndReap()
                        throw e
                    }

                    if (deadline != null && currentTimeMillis() >= deadline) {
                        timedOut = true
                        killProcessGroupAndReap()
                        break
                    }

                    pfd.fd = readFd
                    pfd.events = POLLIN.toShort()
                    pfd.revents = 0
                    val pr = poll(pfd.ptr, 1u, 20)
                    if (pr < 0) {
                        if (errno == EINTR) continue
                        break
                    }
                    if (pr == 0) {
                        if (waitpidNoIntr(WNOHANG) > 0) {
                            reaped = true
                            // Drain any remaining bytes in pipe buffer
                            while (true) {
                                val n = buf.usePinned { read(readFd, it.addressOf(0), buf.size.convert()).toInt() }
                                if (n > 0) {
                                    val chunk = decoder.decode(buf, n)
                                    if (chunk.isNotEmpty()) {
                                        spill.recordChunk(chunk)
                                        onOutputChunk(chunk)
                                    }
                                } else {
                                    break
                                }
                            }
                            break
                        }
                        continue
                    }

                    val rev = pfd.revents.toInt()
                    if ((rev and POLLIN) != 0) {
                        while (true) {
                            val n = buf.usePinned { read(readFd, it.addressOf(0), buf.size.convert()).toInt() }
                            when {
                                n > 0 -> {
                                    val chunk = decoder.decode(buf, n)
                                    if (chunk.isNotEmpty()) {
                                        spill.recordChunk(chunk)
                                        onOutputChunk(chunk)
                                    }
                                }
                                n == 0 -> {
                                    eof = true
                                    break
                                }
                                else -> {
                                    val err = errno
                                    if (err == EINTR) continue
                                    if (err == EAGAIN || err == EWOULDBLOCK) break
                                    eof = true
                                    break
                                }
                            }
                        }
                    } else if ((rev and (POLLHUP or POLLERR)) != 0) {
                        eof = true
                    }
                }

                val tail = decoder.flush()
                if (tail.isNotEmpty()) {
                    spill.recordChunk(tail)
                    onOutputChunk(tail)
                }

                while (!reaped) {
                    try {
                        coroutineContext.ensureActive()
                    } catch (e: CancellationException) {
                        killProcessGroupAndReap()
                        throw e
                    }
                    val w = waitpidNoIntr(WNOHANG)
                    if (w > 0 || w < 0) {
                        reaped = true
                        break
                    }
                    if (deadline != null && currentTimeMillis() >= deadline) {
                        timedOut = true
                        killProcessGroupAndReap()
                        break
                    }
                    poll(null, 0u, 15)
                }

                val exitCode = if (timedOut) {
                    null
                } else {
                    val raw = statusVar.value
                    val sig = raw and 0x7F
                    if (sig == 0) (raw shr 8) and 0xFF else 128 + sig
                }
                spill.toProcessResult(exitCode = exitCode, timedOut = timedOut)
            } finally {
                spill.close()
                close(readFd)
            }
        }
    }
}

private suspend fun executeLinuxSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onChunk: (String, Int) -> Boolean,
): Int? = withContext(Dispatchers.IO) {
    if (NativeSearchBinaryCache.isKnownMissing(binary)) return@withContext null
    val resolvedExec = resolveLinuxExecPathBeforeFork(binary)
    if (resolvedExec == null) {
        NativeSearchBinaryCache.markMissing(binary)
        return@withContext null
    }
    memScoped {
        val outPipe = allocArray<IntVar>(2)
        if (pipe(outPipe) != 0) return@withContext null
        val errPipe = allocArray<IntVar>(2)
        if (pipe(errPipe) != 0) {
            close(outPipe[0])
            close(outPipe[1])
            return@withContext null
        }
        val readFd = outPipe[0]
        val writeFd = outPipe[1]
        val errReadFd = errPipe[0]
        var errWriteFd = errPipe[1]

        fun setCloExec(fd: Int) {
            val f = fcntl(fd, F_GETFD, 0)
            if (f >= 0) fcntl(fd, F_SETFD, f or FD_CLOEXEC)
        }
        // Keep errWriteFd above stdin/stdout/stderr (0..2) so child dup2 calls never clobber it.
        if (errWriteFd <= 2) {
            val moved = fcntl(errWriteFd, F_DUPFD, 3)
            if (moved >= 3) {
                close(errWriteFd)
                errWriteFd = moved
            }
        }
        setCloExec(readFd)
        setCloExec(writeFd)
        setCloExec(errReadFd)
        setCloExec(errWriteFd)

        val fullArgs = buildList(args.size + 1) {
            add(binary)
            addAll(args)
        }
        val devNullR = openDevNullCloExec(O_RDONLY)
        val devNullW = openDevNullCloExec(O_WRONLY)
        val argv = allocArray<CPointerVar<ByteVar>>(fullArgs.size + 1)
        for (i in fullArgs.indices) argv[i] = fullArgs[i].cstr.ptr
        argv[fullArgs.size] = null
        val cwdPtr = cwd.takeIf { it.isNotBlank() }?.cstr?.getPointer(this)
        val execPtr = resolvedExec.cstr.getPointer(this)
        val (chdirFn, execveFn) = resolveCodingLinuxForkSyscalls()
        val envp = __environ
        val childErrVar = alloc<IntVar>()

        val pid = fork()
        if (pid < 0) {
            if (devNullR >= 0) close(devNullR)
            if (devNullW >= 0) close(devNullW)
            close(readFd)
            close(writeFd)
            close(errReadFd)
            close(errWriteFd)
            return@withContext null
        }
        if (pid == 0) {
            setsid()
            if (devNullR >= 0) {
                if (devNullR != STDIN_FILENO) {
                    dup2(devNullR, STDIN_FILENO)
                    if (devNullR > STDERR_FILENO) close(devNullR)
                }
            }
            if (devNullW >= 0) {
                if (devNullW != STDERR_FILENO) {
                    dup2(devNullW, STDERR_FILENO)
                    if (devNullW > STDERR_FILENO) close(devNullW)
                }
            }
            if (writeFd != STDOUT_FILENO) {
                dup2(writeFd, STDOUT_FILENO)
                close(writeFd)
            }
            if (readFd > 2) close(readFd)
            if (errReadFd > 2) close(errReadFd)
            if (cwdPtr != null && chdirFn(cwdPtr) != 0) {
                childErrVar.value = errno
                write(errWriteFd, childErrVar.ptr, 4.convert())
                close(errWriteFd)
                _exit(126)
            }
            execveFn(execPtr, argv, envp)
            childErrVar.value = errno
            write(errWriteFd, childErrVar.ptr, 4.convert())
            close(errWriteFd)
            _exit(127)
        }
        if (devNullR >= 0) close(devNullR)
        if (devNullW >= 0) close(devNullW)

        close(writeFd)
        close(errWriteFd)

        val statusVar = alloc<IntVar>().apply { value = 0 }
        fun waitpidNoIntr(flags: Int): Int {
            while (true) {
                val r = waitpid(pid, statusVar.ptr, flags)
                if (r < 0 && errno == EINTR) continue
                return r
            }
        }

        // Read CLOEXEC error pipe: EOF means execvp succeeded; 4 bytes means execvp/chdir failed with errno.
        val execErrVar = alloc<IntVar>().apply { value = 0 }
        var execFailed = false
        while (true) {
            val n = read(errReadFd, execErrVar.ptr, 4.convert()).toInt()
            if (n < 0 && errno == EINTR) continue
            if (n > 0) execFailed = true
            break
        }
        close(errReadFd)

        if (execFailed) {
            close(readFd)
            waitpidNoIntr(0)
            if (execErrVar.value == ENOENT && (cwd.isBlank() || nativePathInfo(cwd).isDirectory)) {
                NativeSearchBinaryCache.markMissing(binary)
            }
            return@withContext null
        }

        NativeSearchBinaryCache.markAvailable(binary)
        val flags = fcntl(readFd, F_GETFL, 0)
        if (flags >= 0) fcntl(readFd, F_SETFL, flags or O_NONBLOCK)

        val decoder = NativeUtf8StreamDecoder()
        val buf = ByteArray(16384)
        val pfd = alloc<pollfd>()
        var reaped = false
        var stoppedEarly = false

        fun killGroupAndReap() {
            kill(-pid, SIGKILL)
            kill(pid, SIGKILL)
            if (!reaped) {
                waitpidNoIntr(0)
                reaped = true
            }
        }

        try {
            var eof = false
            while (!eof && !stoppedEarly) {
                try {
                    coroutineContext.ensureActive()
                } catch (e: CancellationException) {
                    killGroupAndReap()
                    throw e
                }
                pfd.fd = readFd
                pfd.events = POLLIN.toShort()
                pfd.revents = 0
                val pr = poll(pfd.ptr, 1u, 20)
                if (pr < 0) {
                    if (errno == EINTR) continue
                    break
                }
                if (pr == 0) {
                    if (waitpidNoIntr(WNOHANG) > 0) {
                        reaped = true
                        while (!stoppedEarly) {
                            val n = buf.usePinned { read(readFd, it.addressOf(0), buf.size.convert()).toInt() }
                            if (n > 0) {
                                val text = decoder.decode(buf, n)
                                if (text.isNotEmpty() && !onChunk(text, n)) {
                                    stoppedEarly = true
                                    break
                                }
                            } else if (n < 0 && errno == EINTR) {
                                continue
                            } else {
                                break
                            }
                        }
                        break
                    }
                    continue
                }
                val rev = pfd.revents.toInt()
                if ((rev and (POLLIN or POLLHUP or POLLERR)) != 0) {
                    while (!stoppedEarly) {
                        val n = buf.usePinned { read(readFd, it.addressOf(0), buf.size.convert()).toInt() }
                        when {
                            n > 0 -> {
                                val text = decoder.decode(buf, n)
                                if (text.isNotEmpty() && !onChunk(text, n)) {
                                    stoppedEarly = true
                                    killGroupAndReap()
                                    break
                                }
                            }
                            n == 0 -> {
                                eof = true
                                break
                            }
                            else -> {
                                val err = errno
                                if (err == EINTR) continue
                                if (err == EAGAIN || err == EWOULDBLOCK) {
                                    if ((rev and (POLLHUP or POLLERR)) != 0) eof = true
                                    break
                                }
                                eof = true
                                break
                            }
                        }
                    }
                }
            }

            if (!stoppedEarly) {
                val tail = decoder.flush()
                if (tail.isNotEmpty() && !onChunk(tail, tail.length)) {
                    stoppedEarly = true
                    killGroupAndReap()
                }
            }

            if (stoppedEarly) {
                killGroupAndReap()
                return@withContext 0
            }

            while (!reaped) {
                try {
                    coroutineContext.ensureActive()
                } catch (e: CancellationException) {
                    killGroupAndReap()
                    throw e
                }
                val w = waitpidNoIntr(WNOHANG)
                if (w > 0 || w < 0) {
                    reaped = true
                    break
                }
                poll(null, 0u, 15)
            }
            val raw = statusVar.value
            val sig = raw and 0x7F
            if (sig == 0) (raw shr 8) and 0xFF else 128 + sig
        } finally {
            close(readFd)
        }
    }
}

internal actual suspend fun nativeRunSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    maxOutputBytes: Int,
): NativeSearchResult? {
    val sb = StringBuilder()
    var bytesAcc = 0
    val code = executeLinuxSearchBinary(binary, args, cwd) { chunk, rawBytes ->
        sb.append(chunk)
        bytesAcc += rawBytes
        bytesAcc < maxOutputBytes
    } ?: return null
    return NativeSearchResult(stdout = sb.toString(), exitCode = code)
}

internal actual suspend fun nativeStreamSearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onLine: (String) -> Boolean,
): Int? {
    val splitter = NativeLineSplitter()
    var stoppedEarly = false
    val code = executeLinuxSearchBinary(binary, args, cwd) { chunk, _ ->
        val keep = splitter.feed(chunk, onLine)
        if (!keep) stoppedEarly = true
        keep
    } ?: return null
    if (!stoppedEarly && !splitter.finish(onLine)) {
        return 0
    }
    return code
}

internal actual fun nativeSystemLocaleTag(): String? =
    dev.pik.ai.util.getEnv("LC_ALL")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LC_MESSAGES")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LANG")?.takeIf { it.isNotBlank() }
