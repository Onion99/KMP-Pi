@file:OptIn(ExperimentalForeignApi::class)

package dev.pik.coding.platform

import dev.pik.ai.util.createPikLock
import dev.pik.ai.util.currentTimeMillis
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.UShortVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.wcstr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import platform.posix.FILE
import platform.posix._wfopen
import platform.posix.fclose
import platform.posix.fwrite
import platform.posix.memcpy
import platform.windows.AssignProcessToJobObject
import platform.windows.CF_UNICODETEXT
import platform.windows.CREATE_NEW
import platform.windows.CREATE_NO_WINDOW
import platform.windows.CREATE_SUSPENDED
import platform.windows.CloseClipboard
import platform.windows.CloseHandle
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.CreateJobObjectW
import platform.windows.CreatePipe
import platform.windows.CreateProcessW
import platform.windows.DWORDVar
import platform.windows.DeleteFileW
import platform.windows.EmptyClipboard
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_FLAG_BACKUP_SEMANTICS
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.GMEM_MOVEABLE
import platform.windows.GetClipboardData
import platform.windows.GetCurrentDirectoryW
import platform.windows.GetUserDefaultLocaleName
import platform.windows.LOCALE_NAME_MAX_LENGTH
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetExitCodeProcess
import platform.windows.GetLastError
import platform.windows.GET_FILEEX_INFO_LEVELS
import platform.windows.GetFileAttributesExW
import platform.windows.GetFileAttributesW
import platform.windows.GetFinalPathNameByHandleW
import platform.windows.GlobalAlloc
import platform.windows.GlobalFree
import platform.windows.GlobalLock
import platform.windows.GlobalSize
import platform.windows.GlobalUnlock
import platform.windows.HANDLEVar
import platform.windows.HANDLE_FLAG_INHERIT
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.IsClipboardFormatAvailable
import platform.windows.JOBOBJECT_EXTENDED_LIMIT_INFORMATION
import platform.windows.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
import platform.windows.JobObjectExtendedLimitInformation
import platform.windows.MOVEFILE_REPLACE_EXISTING
import platform.windows.MOVEFILE_WRITE_THROUGH
import platform.windows.MoveFileExW
import platform.windows.OPEN_EXISTING
import platform.windows.OpenClipboard
import platform.windows.PROCESS_INFORMATION
import platform.windows.PeekNamedPipe
import platform.windows.ReadFile
import platform.windows.RemoveDirectoryW
import platform.windows.ResumeThread
import platform.windows.SECURITY_ATTRIBUTES
import platform.windows.STARTF_USESTDHANDLES
import platform.windows.STARTUPINFOW
import platform.windows.SetClipboardData
import platform.windows.SetHandleInformation
import platform.windows.SetInformationJobObject
import platform.windows.Sleep
import platform.windows.TerminateJobObject
import platform.windows.TerminateProcess
import platform.windows.WAIT_OBJECT_0
import platform.windows.WIN32_FILE_ATTRIBUTE_DATA
import platform.windows.WIN32_FIND_DATAW
import platform.windows.WaitForSingleObject
import platform.windows.WriteFile

private const val WINDOWS_EPOCH_DIFF_100NS: ULong = 116_444_736_000_000_000UL

private fun getWin32Env(name: String): String? = memScoped {
    val cap = 32768
    val buf = allocArray<UShortVar>(cap)
    val len = GetEnvironmentVariableW(name, buf, cap.convert()).toInt()
    if (len in 1 until cap) buf.toKString() else null
}

/**
 * Full 64-bit size (>2GB safe), 64-bit timestamp, and UTF-16 Unicode path metadata via Win32 `GetFileAttributesExW`.
 */
internal actual fun nativePathInfo(path: String): NativePathInfo = memScoped {
    val cleaned = path.trimEnd('\\', '/').let {
        if (it.length == 2 && it[1] == ':') "$it\\" else it.ifEmpty { "\\" }
    }
    val data = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(cleaned, GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, data.ptr) == 0) {
        return NativePathInfo(exists = false, isDirectory = false, isFile = false, size = 0L, modifiedMs = 0L)
    }
    val isDir = (data.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.convert()) != 0u
    val size64 = ((data.nFileSizeHigh.toULong() shl 32) or data.nFileSizeLow.toULong()).toLong()
    val ftTicks = (data.ftLastWriteTime.dwHighDateTime.toULong() shl 32) or data.ftLastWriteTime.dwLowDateTime.toULong()
    val modifiedMs = if (ftTicks > WINDOWS_EPOCH_DIFF_100NS) {
        ((ftTicks - WINDOWS_EPOCH_DIFF_100NS) / 10_000UL).toLong()
    } else {
        0L
    }
    NativePathInfo(
        exists = true,
        isDirectory = isDir,
        isFile = !isDir,
        size = if (isDir) 0L else size64,
        modifiedMs = modifiedMs,
    )
}

internal actual fun nativeMakeDir(path: String): Boolean = CreateDirectoryW(path, null) != 0

internal actual fun nativeTempDir(): String =
    getWin32Env("TEMP")?.takeIf { it.isNotBlank() }
        ?: getWin32Env("TMP")?.takeIf { it.isNotBlank() }
        ?: "."

internal actual fun nativeUserHomeDir(): String =
    getWin32Env("USERPROFILE")?.takeIf { it.isNotBlank() }
        ?: getWin32Env("HOME")?.takeIf { it.isNotBlank() }
        ?: "."

internal actual fun nativeCurrentWorkingDir(): String = memScoped {
    val cap = 4096
    val buf = allocArray<UShortVar>(cap)
    val len = GetCurrentDirectoryW(cap.convert(), buf).toInt()
    if (len in 1 until cap) buf.toKString() else "."
}

internal actual fun nativeIsWindows(): Boolean = true

internal actual fun nativeRestrictPrivateFile(path: String) {
    // Windows ACLs govern user profile directories; POSIX mode bits do not apply.
}

internal actual fun nativeOpenFile(path: String, mode: String): CPointer<FILE>? = memScoped {
    _wfopen(path.wcstr.ptr, mode.wcstr.ptr)
}

internal actual fun nativeListDirWithMetadata(path: String): List<DirEntryMeta> = memScoped {
    val cleanBase = path.trimEnd('\\', '/').let {
        if (it.length == 2 && it[1] == ':') "$it\\" else it
    }
    val sep = if (cleanBase.endsWith('\\')) "" else "\\"
    val pattern = "$cleanBase$sep*"
    val findData = alloc<WIN32_FIND_DATAW>()
    val handle = FindFirstFileW(pattern, findData.ptr)
    if (handle == INVALID_HANDLE_VALUE || handle == null) return emptyList()
    val result = mutableListOf<DirEntryMeta>()
    try {
        while (true) {
            val name = findData.cFileName.toKString()
            if (name != "." && name != "..") {
                val attrs = findData.dwFileAttributes
                val isLink = (attrs and 0x400u) != 0u // FILE_ATTRIBUTE_REPARSE_POINT
                val childPath = "$cleanBase$sep$name"
                if (isLink) {
                    val resolved = nativeRealPath(childPath)
                    if (resolved != null) {
                        val target = nativePathInfo(resolved)
                        result += DirEntryMeta(
                            name = name,
                            path = childPath,
                            isDirectory = target.isDirectory,
                            isSymbolicLink = true,
                            size = if (!target.exists) -1L else if (target.isDirectory) 0L else target.size,
                            modifiedMs = if (!target.exists) -1L else target.modifiedMs,
                            stamp = null,
                        )
                    } else {
                        result += DirEntryMeta(
                            name = name,
                            path = childPath,
                            isDirectory = false,
                            isSymbolicLink = true,
                            size = -1L,
                            modifiedMs = -1L,
                            stamp = null,
                        )
                    }
                } else {
                    val isDir = (attrs and FILE_ATTRIBUTE_DIRECTORY.convert()) != 0u
                    val size64 = if (isDir) 0L else ((findData.nFileSizeHigh.toULong() shl 32) or findData.nFileSizeLow.toULong()).toLong()
                    val ftTicks = (findData.ftLastWriteTime.dwHighDateTime.toULong() shl 32) or findData.ftLastWriteTime.dwLowDateTime.toULong()
                    val modifiedMs = if (ftTicks > WINDOWS_EPOCH_DIFF_100NS) {
                        ((ftTicks - WINDOWS_EPOCH_DIFF_100NS) / 10_000UL).toLong()
                    } else {
                        0L
                    }
                    val stamp = if (!isDir) FileStamp(size64, modifiedMs) else null
                    result += DirEntryMeta(
                        name = name,
                        path = childPath,
                        isDirectory = isDir,
                        isSymbolicLink = false,
                        size = size64,
                        modifiedMs = modifiedMs,
                        stamp = stamp,
                    )
                }
            }
            if (FindNextFileW(handle, findData.ptr) == 0) break
        }
    } finally {
        FindClose(handle)
    }
    result
}

internal actual fun nativeListDir(path: String): List<DirEntry> =
    nativeListDirWithMetadata(path).map { DirEntry(name = it.name, path = it.path, isDirectory = it.isDirectory) }

private val win32SpawnHandleLock = createPikLock()

internal actual fun nativeRename(from: String, to: String): Boolean {
    val flags = (MOVEFILE_REPLACE_EXISTING or MOVEFILE_WRITE_THROUGH).convert<UInt>()
    for (attempt in 0 until 4) {
        if (MoveFileExW(from, to, flags) != 0) return true
        if (attempt + 1 < 4) Sleep((25 * (attempt + 1)).toUInt())
    }
    return false
}

internal actual fun nativeRemove(path: String): Boolean =
    DeleteFileW(path) != 0 || RemoveDirectoryW(path) != 0

internal actual fun nativeWritePrivateBytes(path: String, bytes: ByteArray) {
    val handle = CreateFileW(
        lpFileName = path,
        dwDesiredAccess = 0x40000000u, // GENERIC_WRITE
        dwShareMode = 0u,
        lpSecurityAttributes = null,
        dwCreationDisposition = CREATE_NEW.convert(),
        dwFlagsAndAttributes = 0x80u, // FILE_ATTRIBUTE_NORMAL
        hTemplateFile = null,
    )
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
        throw IllegalStateException("Cannot securely create private file: $path")
    }
    try {
        if (bytes.isNotEmpty()) {
            memScoped {
                val written = alloc<DWORDVar>()
                var offset = 0
                bytes.usePinned { pinned ->
                    while (offset < bytes.size) {
                        val ok = WriteFile(
                            handle,
                            pinned.addressOf(offset),
                            (bytes.size - offset).toUInt(),
                            written.ptr,
                            null,
                        ) != 0
                        val n = written.value.toInt()
                        if (!ok || n <= 0) {
                            throw IllegalStateException("Incomplete write to private file: $path")
                        }
                        offset += n
                    }
                }
            }
        }
    } finally {
        CloseHandle(handle)
    }
}

internal actual fun nativeRealPath(path: String): String? = memScoped {
    val handle = CreateFileW(
        lpFileName = path,
        dwDesiredAccess = 0u,
        dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).convert(),
        lpSecurityAttributes = null,
        dwCreationDisposition = OPEN_EXISTING.convert(),
        dwFlagsAndAttributes = FILE_FLAG_BACKUP_SEMANTICS.convert(),
        hTemplateFile = null,
    )
    if (handle == INVALID_HANDLE_VALUE || handle == null) return null
    try {
        val cap = 4096
        val buf = allocArray<UShortVar>(cap)
        val len = GetFinalPathNameByHandleW(handle, buf, cap.convert(), 0u).toInt()
        if (len <= 0 || len >= cap) return null
        val raw = buf.toKString()
        when {
            raw.startsWith("\\\\?\\UNC\\", ignoreCase = true) -> "\\\\" + raw.substring(8)
            raw.startsWith("\\\\?\\") -> raw.substring(4)
            else -> raw
        }
    } finally {
        CloseHandle(handle)
    }
}

internal actual fun nativeCopyToClipboard(text: String): Boolean {
    if (OpenClipboard(null) == 0) return false
    return try {
        EmptyClipboard()
        val utf16 = UShortArray(text.length + 1)
        for (i in text.indices) utf16[i] = text[i].code.toUShort()
        utf16[text.length] = 0u
        val byteLen = (utf16.size * 2).toULong()
        val hMem = GlobalAlloc(GMEM_MOVEABLE.convert(), byteLen.convert()) ?: return false
        val locked = GlobalLock(hMem)
        if (locked == null) {
            GlobalFree(hMem)
            return false
        }
        utf16.usePinned { pinned ->
            memcpy(locked, pinned.addressOf(0), byteLen.convert())
        }
        GlobalUnlock(hMem)
        if (SetClipboardData(CF_UNICODETEXT.convert(), hMem) == null) {
            GlobalFree(hMem)
            return false
        }
        true
    } finally {
        CloseClipboard()
    }
}

private const val WIN_CF_BITMAP: UInt = 2u
private const val WIN_CF_DIB: UInt = 8u
private const val WIN_CF_HDROP: UInt = 15u

internal actual suspend fun nativeReadClipboard(): ClipboardPayload? = withContext(Dispatchers.IO) {
    val filePaths = mutableListOf<String>()
    var text: String? = null
    var hasImageFormat = false

    if (OpenClipboard(null) != 0) {
        try {
            // 1. Explorer copied files (CF_HDROP -> DROPFILES struct)
            if (IsClipboardFormatAvailable(WIN_CF_HDROP) != 0) {
                val hDrop = GetClipboardData(WIN_CF_HDROP)
                if (hDrop != null) {
                    val totalBytes = GlobalSize(hDrop).toInt()
                    val locked = GlobalLock(hDrop)
                    if (locked != null) {
                        try {
                            if (totalBytes > 20) {
                                val headerInts = locked.reinterpret<IntVar>()
                                val pFiles = headerInts[0]
                                val fWide = headerInts[4]
                                val byteBase = locked.reinterpret<ByteVar>()
                                if (fWide != 0 && pFiles in 20 until totalBytes) {
                                    val wcharCount = (totalBytes - pFiles) / 2
                                    val wPtr = (byteBase + pFiles)!!.reinterpret<UShortVar>()
                                    var idx = 0
                                    while (idx < wcharCount && wPtr[idx] != 0u.toUShort()) {
                                        val start = idx
                                        while (idx < wcharCount && wPtr[idx] != 0u.toUShort()) idx++
                                        val sb = StringBuilder(idx - start)
                                        for (k in start until idx) sb.append(wPtr[k].toInt().toChar())
                                        val p = sb.toString().trim()
                                        if (p.isNotEmpty()) filePaths += p
                                        idx++ // skip NUL terminator
                                    }
                                }
                            }
                        } finally {
                            GlobalUnlock(hDrop)
                        }
                    }
                }
            }

            // 2. Plain Unicode text (CF_UNICODETEXT)
            if (IsClipboardFormatAvailable(CF_UNICODETEXT.convert()) != 0) {
                val hText = GetClipboardData(CF_UNICODETEXT.convert())
                if (hText != null) {
                    val locked = GlobalLock(hText)
                    if (locked != null) {
                        try {
                            text = locked.reinterpret<UShortVar>().toKString().takeIf { it.isNotEmpty() }
                        } finally {
                            GlobalUnlock(hText)
                        }
                    }
                }
            }

            // 3. Check whether clipboard holds an image/screenshot
            hasImageFormat = filePaths.isEmpty() &&
                (IsClipboardFormatAvailable(WIN_CF_DIB) != 0 || IsClipboardFormatAvailable(WIN_CF_BITMAP) != 0)
        } finally {
            CloseClipboard()
        }
    }

    // Extract clipboard bitmap as PNG via STA PowerShell after releasing Win32 clipboard lock
    val clipImage = if (hasImageFormat) {
        readWin32ClipboardImageViaPowerShell()
    } else {
        null
    }

    ClipboardPayload(filePaths = filePaths, image = clipImage, text = text).takeUnless { it.isEmpty }
}

private suspend fun readWin32ClipboardImageViaPowerShell(): ClipboardImage? {
    val fs = defaultFileSystem()
    val tmpPng = runCatching { fs.createTempFile("pik-clip-", ".png") }.getOrNull() ?: return null
    return try {
        val pathB64 = encodeBase64Std(tmpPng.encodeToByteArray())
        val innerScript =
            "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; " +
                "if ([System.Windows.Forms.Clipboard]::ContainsImage()) { " +
                "\$p = [System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String('$pathB64')); " +
                "\$img = [System.Windows.Forms.Clipboard]::GetImage(); " +
                "if (\$img) { try { \$img.Save(\$p, [System.Drawing.Imaging.ImageFormat]::Png) } finally { \$img.Dispose() } } }"
        val utf16Le = ByteArray(innerScript.length * 2)
        for (i in innerScript.indices) {
            val code = innerScript[i].code
            utf16Le[i * 2] = (code and 0xFF).toByte()
            utf16Le[i * 2 + 1] = ((code ushr 8) and 0xFF).toByte()
        }
        val encodedCmd = encodeBase64Std(utf16Le)
        val cmd = "& powershell.exe -NoProfile -NonInteractive -Sta -EncodedCommand $encodedCmd"
        defaultProcessExecutor().executeWithSpill(
            command = cmd,
            cwd = currentWorkingDir(),
            timeoutMs = 4_000L,
            maxTailBytes = 4096,
            shell = ShellKind.POWERSHELL,
        )
        if (fs.exists(tmpPng) && fs.fileSize(tmpPng) > 0L) {
            val bytes = fs.readBytes(tmpPng)
            val mime = detectImageMimeTypeFromBytes(bytes)
            if (mime != null) ClipboardImage(bytes, mime) else null
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { nativeRemove(tmpPng) }
    }
}

private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

private fun encodeBase64Std(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    val sb = StringBuilder(((bytes.size + 2) / 3) * 4)
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i++].toInt() and 0xFF
        val has1 = i < bytes.size
        val b1 = if (has1) bytes[i++].toInt() and 0xFF else 0
        val has2 = i < bytes.size
        val b2 = if (has2) bytes[i++].toInt() and 0xFF else 0
        sb.append(B64_ALPHABET[b0 ushr 2])
        sb.append(B64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)])
        sb.append(if (has1) B64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)] else '=')
        sb.append(if (has2) B64_ALPHABET[b2 and 0x3F] else '=')
    }
    return sb.toString()
}

private val cachedWinGitBash: String? by lazy { detectWin32GitBash() }
private val cachedWinPwsh: String by lazy { detectWin32PowerShell() }

private fun winFileExists(path: String): Boolean {
    val attrs = GetFileAttributesW(path)
    return attrs != INVALID_FILE_ATTRIBUTES && (attrs and FILE_ATTRIBUTE_DIRECTORY.convert()) == 0u
}

private fun detectWin32GitBash(): String? {
    val envShell = getWin32Env("PIK_SHELL")?.trim()?.takeIf { it.isNotEmpty() }
    if (envShell != null && winFileExists(envShell)) return envShell
    val localAppData = getWin32Env("LOCALAPPDATA").orEmpty()
    val candidates = buildList {
        add("C:\\Program Files\\Git\\bin\\bash.exe")
        add("C:\\Program Files\\Git\\usr\\bin\\bash.exe")
        add("C:\\Program Files (x86)\\Git\\bin\\bash.exe")
        if (localAppData.isNotEmpty()) {
            add("$localAppData\\Programs\\Git\\bin\\bash.exe")
        }
    }
    return candidates.firstOrNull(::winFileExists)
}

private fun detectWin32PowerShell(): String {
    val pathEnv = getWin32Env("PATH").orEmpty()
    for (dir in pathEnv.split(';')) {
        val trimmed = dir.trim().trim('"')
        if (trimmed.isEmpty()) continue
        val sep = if (trimmed.endsWith('\\') || trimmed.endsWith('/')) "" else "\\"
        val cand = "$trimmed${sep}pwsh.exe"
        if (winFileExists(cand)) return cand
    }
    return "powershell.exe"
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
    if (backslashes > 0) repeat(backslashes * 2) { sb.append('\\') }
    sb.append('"')
    return sb.toString()
}

private fun resolveWin32ShellCommandLine(command: String, shell: ShellKind): String {
    val argv = when (shell) {
        ShellKind.POWERSHELL -> listOf(cachedWinPwsh, "-NoProfile", "-NonInteractive", "-Command", command)
        ShellKind.BASH -> {
            val bashExe = cachedWinGitBash
            if (bashExe != null) {
                listOf(bashExe, "-c", command)
            } else {
                listOf(cachedWinPwsh, "-NoProfile", "-NonInteractive", "-Command", command)
            }
        }
        ShellKind.AUTO -> {
            val custom = getWin32Env("PIK_SHELL")?.trim()?.takeIf { it.isNotEmpty() && winFileExists(it) }
            if (custom != null) {
                listOf(custom, "-c", command)
            } else {
                listOf(cachedWinPwsh, "-NoProfile", "-NonInteractive", "-Command", command)
            }
        }
    }
    return argv.joinToString(" ") { quoteWin32Arg(it) }
}

internal actual fun createNativeProcessExecutor(): ProcessExecutor = object : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = runWin32Process(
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
    ): ProcessResult = runWin32Process(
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
    ): ProcessResult = runWin32Process(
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
        val cmdLine = buildString {
            append(quoteWin32Arg(binary))
            for (arg in args) {
                require('\u0000' !in arg) { "NUL byte not permitted in executeDirect arguments" }
                append(' ')
                append(quoteWin32Arg(arg))
            }
        }
        return runWin32CommandLine(
            cmdLine = cmdLine,
            cwd = cwd,
            timeoutMs = timeoutMs,
            maxTailBytes = null,
            createSpillFile = null,
            onOutputChunk = {},
            maxSpillBytes = DEFAULT_MAX_SPILL_BYTES,
        )
    }

    private suspend fun runWin32Process(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        shell: ShellKind,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult = runWin32CommandLine(
        cmdLine = resolveWin32ShellCommandLine(command, shell),
        cwd = cwd,
        timeoutMs = timeoutMs,
        maxTailBytes = maxTailBytes,
        createSpillFile = createSpillFile,
        onOutputChunk = onOutputChunk,
        maxSpillBytes = maxSpillBytes,
    )

    private suspend fun runWin32CommandLine(
        cmdLine: String,
        cwd: String,
        timeoutMs: Long?,
        maxTailBytes: Int?,
        createSpillFile: (() -> String)?,
        onOutputChunk: suspend (String) -> Unit,
        maxSpillBytes: Long = DEFAULT_MAX_SPILL_BYTES,
    ): ProcessResult = withContext(Dispatchers.IO) {
        memScoped {
            val readPipe = alloc<HANDLEVar>()
            val pi = alloc<PROCESS_INFORMATION>()
            val launchState = win32SpawnHandleLock.withLock {
                val sa = alloc<SECURITY_ATTRIBUTES>().apply {
                    nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
                    bInheritHandle = 1
                    lpSecurityDescriptor = null
                }
                val writePipe = alloc<HANDLEVar>()
                if (CreatePipe(readPipe.ptr, writePipe.ptr, sa.ptr, 0u) == 0) {
                    return@withLock -1
                }
                SetHandleInformation(readPipe.value, HANDLE_FLAG_INHERIT.convert(), 0u)

                val nulInput = CreateFileW(
                    lpFileName = "NUL",
                    dwDesiredAccess = 0x80000000u, // GENERIC_READ
                    dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE).convert(),
                    lpSecurityAttributes = sa.ptr,
                    dwCreationDisposition = OPEN_EXISTING.convert(),
                    dwFlagsAndAttributes = 0x80u, // FILE_ATTRIBUTE_NORMAL
                    hTemplateFile = null,
                )
                val hasNulInput = nulInput != null && nulInput != INVALID_HANDLE_VALUE

                val si = alloc<STARTUPINFOW>().apply {
                    cb = sizeOf<STARTUPINFOW>().convert()
                    dwFlags = STARTF_USESTDHANDLES.convert()
                    hStdOutput = writePipe.value
                    hStdError = writePipe.value
                    hStdInput = if (hasNulInput) nulInput else INVALID_HANDLE_VALUE
                }

                val cmdBuf = cmdLine.wcstr.getPointer(this)
                val ok = CreateProcessW(
                    lpApplicationName = null,
                    lpCommandLine = cmdBuf,
                    lpProcessAttributes = null,
                    lpThreadAttributes = null,
                    bInheritHandles = 1,
                    dwCreationFlags = (CREATE_NO_WINDOW or CREATE_SUSPENDED).convert(),
                    lpEnvironment = null,
                    lpCurrentDirectory = cwd,
                    lpStartupInfo = si.ptr,
                    lpProcessInformation = pi.ptr,
                ) != 0

                // Parent closes inheritable handles BEFORE releasing win32SpawnHandleLock so sibling
                // concurrent CreateProcessW calls can never inherit our pipe write-end and deadlock EOF.
                CloseHandle(writePipe.value)
                if (hasNulInput) CloseHandle(nulInput)
                if (ok) 1 else 0
            }
            if (launchState < 0) {
                return@withContext ProcessResult(output = "Failed to create output pipe", exitCode = 1)
            }
            val launched = launchState > 0

            if (!launched) {
                CloseHandle(readPipe.value)
                return@withContext ProcessResult(output = "Failed to launch shell command", exitCode = 1)
            }

            // Assign child to Job Object while still suspended so no grandchild can escape before assignment.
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

            fun terminateProcessTree() {
                if (jobHandle != null) TerminateJobObject(jobHandle, 1u)
                TerminateProcess(pi.hProcess, 1u)
            }

            val spill = NativeOutputSpillBuffer(maxTailBytes, createSpillFile, maxSpillBytes)
            val decoder = NativeUtf8StreamDecoder()
            val buf = ByteArray(8192)
            val avail = alloc<DWORDVar>()
            val bytesRead = alloc<DWORDVar>()
            val deadline = timeoutMs?.takeIf { it > 0L }?.let { currentTimeMillis() + it }
            var timedOut = false

            try {
                while (true) {
                    try {
                        coroutineContext.ensureActive()
                    } catch (e: CancellationException) {
                        terminateProcessTree()
                        throw e
                    }

                    if (deadline != null && currentTimeMillis() >= deadline) {
                        timedOut = true
                        terminateProcessTree()
                        break
                    }

                    avail.value = 0u
                    val peekOk = PeekNamedPipe(readPipe.value, null, 0u, null, avail.ptr, null) != 0
                    if (peekOk && avail.value > 0u) {
                        val toRead = minOf(buf.size.toUInt(), avail.value)
                        val readOk = buf.usePinned { pinned ->
                            ReadFile(readPipe.value, pinned.addressOf(0), toRead, bytesRead.ptr, null) != 0
                        }
                        val n = bytesRead.value.toInt()
                        if (readOk && n > 0) {
                            val chunk = decoder.decode(buf, n)
                            if (chunk.isNotEmpty()) {
                                spill.recordChunk(chunk)
                                onOutputChunk(chunk)
                            }
                        }
                        continue
                    }

                    val waitRes = WaitForSingleObject(pi.hProcess, 15u)
                    if (waitRes == WAIT_OBJECT_0.convert<UInt>() || !peekOk) {
                        while (true) {
                            avail.value = 0u
                            if (PeekNamedPipe(readPipe.value, null, 0u, null, avail.ptr, null) == 0 || avail.value == 0u) {
                                break
                            }
                            val toRead = minOf(buf.size.toUInt(), avail.value)
                            val readOk = buf.usePinned { pinned ->
                                ReadFile(readPipe.value, pinned.addressOf(0), toRead, bytesRead.ptr, null) != 0
                            }
                            val n = bytesRead.value.toInt()
                            if (!readOk || n <= 0) break
                            val chunk = decoder.decode(buf, n)
                            if (chunk.isNotEmpty()) {
                                spill.recordChunk(chunk)
                                onOutputChunk(chunk)
                            }
                        }
                        break
                    }
                }

                val tail = decoder.flush()
                if (tail.isNotEmpty()) {
                    spill.recordChunk(tail)
                    onOutputChunk(tail)
                }

                // If stdout/stderr closed before the child process exited, wait for actual exit
                // (respecting timeout and cancellation) so GetExitCodeProcess never returns STILL_ACTIVE (259).
                while (!timedOut) {
                    try {
                        coroutineContext.ensureActive()
                    } catch (e: CancellationException) {
                        terminateProcessTree()
                        throw e
                    }
                    val waitExit = WaitForSingleObject(pi.hProcess, 15u)
                    if (waitExit == WAIT_OBJECT_0.convert<UInt>()) break
                    if (deadline != null && currentTimeMillis() >= deadline) {
                        timedOut = true
                        terminateProcessTree()
                        WaitForSingleObject(pi.hProcess, 500u)
                        break
                    }
                }

                val exitCodeVar = alloc<DWORDVar>()
                val exitCode = if (timedOut) {
                    null
                } else if (GetExitCodeProcess(pi.hProcess, exitCodeVar.ptr) != 0) {
                    exitCodeVar.value.toInt()
                } else {
                    1
                }
                spill.toProcessResult(exitCode = exitCode, timedOut = timedOut)
            } finally {
                spill.close()
                if (jobHandle != null) CloseHandle(jobHandle)
                CloseHandle(pi.hProcess)
                CloseHandle(pi.hThread)
                CloseHandle(readPipe.value)
            }
        }
    }
}

private suspend fun executeWin32SearchBinary(
    binary: String,
    args: List<String>,
    cwd: String,
    onChunk: (String, Int) -> Boolean,
): Int? = withContext(Dispatchers.IO) {
    if (NativeSearchBinaryCache.isKnownMissing(binary)) return@withContext null
    memScoped {
        val sa = alloc<SECURITY_ATTRIBUTES>().apply {
            nLength = sizeOf<SECURITY_ATTRIBUTES>().convert()
            bInheritHandle = 1
            lpSecurityDescriptor = null
        }
        val readPipe = alloc<HANDLEVar>()
        val writePipe = alloc<HANDLEVar>()
        if (CreatePipe(readPipe.ptr, writePipe.ptr, sa.ptr, 0u) == 0) {
            return@withContext null
        }
        SetHandleInformation(readPipe.value, HANDLE_FLAG_INHERIT.convert(), 0u)

        val nulIn = CreateFileW(
            lpFileName = "NUL",
            dwDesiredAccess = 0x80000000u, // GENERIC_READ
            dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE).convert(),
            lpSecurityAttributes = sa.ptr,
            dwCreationDisposition = OPEN_EXISTING.convert(),
            dwFlagsAndAttributes = 0x80u,
            hTemplateFile = null,
        )
        val nulErr = CreateFileW(
            lpFileName = "NUL",
            dwDesiredAccess = 0x40000000u, // GENERIC_WRITE
            dwShareMode = (FILE_SHARE_READ or FILE_SHARE_WRITE).convert(),
            lpSecurityAttributes = sa.ptr,
            dwCreationDisposition = OPEN_EXISTING.convert(),
            dwFlagsAndAttributes = 0x80u,
            hTemplateFile = null,
        )
        val hasNulIn = nulIn != null && nulIn != INVALID_HANDLE_VALUE
        val hasNulErr = nulErr != null && nulErr != INVALID_HANDLE_VALUE

        val si = alloc<STARTUPINFOW>().apply {
            cb = sizeOf<STARTUPINFOW>().convert()
            dwFlags = STARTF_USESTDHANDLES.convert()
            hStdOutput = writePipe.value
            hStdError = if (hasNulErr) nulErr else INVALID_HANDLE_VALUE
            hStdInput = if (hasNulIn) nulIn else INVALID_HANDLE_VALUE
        }
        val pi = alloc<PROCESS_INFORMATION>()

        val cmdLine = buildList(args.size + 1) {
            add(binary)
            addAll(args)
        }.joinToString(" ") { quoteWin32Arg(it) }
        val cmdBuf = cmdLine.wcstr.getPointer(this)
        val launched = CreateProcessW(
            lpApplicationName = null,
            lpCommandLine = cmdBuf,
            lpProcessAttributes = null,
            lpThreadAttributes = null,
            bInheritHandles = 1,
            dwCreationFlags = (CREATE_NO_WINDOW or CREATE_SUSPENDED).convert(),
            lpEnvironment = null,
            lpCurrentDirectory = cwd.takeIf { it.isNotBlank() },
            lpStartupInfo = si.ptr,
            lpProcessInformation = pi.ptr,
        ) != 0
        val launchErr = if (!launched) GetLastError() else 0u

        CloseHandle(writePipe.value)
        if (hasNulIn) CloseHandle(nulIn)
        if (hasNulErr) CloseHandle(nulErr)

        if (!launched) {
            CloseHandle(readPipe.value)
            if ((launchErr == 2u || launchErr == 3u) && (cwd.isBlank() || nativePathInfo(cwd).isDirectory)) {
                NativeSearchBinaryCache.markMissing(binary)
            }
            return@withContext null
        }

        NativeSearchBinaryCache.markAvailable(binary)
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

        fun terminateTree() {
            if (jobHandle != null) TerminateJobObject(jobHandle, 1u)
            TerminateProcess(pi.hProcess, 1u)
        }

        val decoder = NativeUtf8StreamDecoder()
        val buf = ByteArray(16384)
        val avail = alloc<DWORDVar>()
        val bytesRead = alloc<DWORDVar>()
        var stoppedEarly = false

        try {
            while (!stoppedEarly) {
                try {
                    coroutineContext.ensureActive()
                } catch (e: CancellationException) {
                    terminateTree()
                    throw e
                }
                avail.value = 0u
                val peekOk = PeekNamedPipe(readPipe.value, null, 0u, null, avail.ptr, null) != 0
                if (peekOk && avail.value > 0u) {
                    val toRead = minOf(buf.size.toUInt(), avail.value)
                    val readOk = buf.usePinned { pinned ->
                        ReadFile(readPipe.value, pinned.addressOf(0), toRead, bytesRead.ptr, null) != 0
                    }
                    val n = bytesRead.value.toInt()
                    if (readOk && n > 0) {
                        val text = decoder.decode(buf, n)
                        if (text.isNotEmpty() && !onChunk(text, n)) {
                            stoppedEarly = true
                            terminateTree()
                            break
                        }
                    }
                    continue
                }
                val waitRes = WaitForSingleObject(pi.hProcess, 10u)
                if (waitRes == WAIT_OBJECT_0.convert<UInt>() || !peekOk) {
                    while (!stoppedEarly) {
                        avail.value = 0u
                        if (PeekNamedPipe(readPipe.value, null, 0u, null, avail.ptr, null) == 0 || avail.value == 0u) {
                            break
                        }
                        val toRead = minOf(buf.size.toUInt(), avail.value)
                        val readOk = buf.usePinned { pinned ->
                            ReadFile(readPipe.value, pinned.addressOf(0), toRead, bytesRead.ptr, null) != 0
                        }
                        val n = bytesRead.value.toInt()
                        if (!readOk || n <= 0) break
                        val text = decoder.decode(buf, n)
                        if (text.isNotEmpty() && !onChunk(text, n)) {
                            stoppedEarly = true
                            terminateTree()
                            break
                        }
                    }
                    break
                }
            }

            if (!stoppedEarly) {
                val tail = decoder.flush()
                if (tail.isNotEmpty() && !onChunk(tail, tail.length)) {
                    stoppedEarly = true
                    terminateTree()
                }
            }

            if (stoppedEarly) {
                WaitForSingleObject(pi.hProcess, 200u)
                return@withContext 0
            }

            while (true) {
                try {
                    coroutineContext.ensureActive()
                } catch (e: CancellationException) {
                    terminateTree()
                    throw e
                }
                if (WaitForSingleObject(pi.hProcess, 15u) == WAIT_OBJECT_0.convert<UInt>()) break
            }
            val exitCodeVar = alloc<DWORDVar>()
            if (GetExitCodeProcess(pi.hProcess, exitCodeVar.ptr) != 0) exitCodeVar.value.toInt() else 1
        } finally {
            if (jobHandle != null) CloseHandle(jobHandle)
            CloseHandle(pi.hProcess)
            CloseHandle(pi.hThread)
            CloseHandle(readPipe.value)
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
    val code = executeWin32SearchBinary(binary, args, cwd) { chunk, rawBytes ->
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
    val code = executeWin32SearchBinary(binary, args, cwd) { chunk, _ ->
        val keep = splitter.feed(chunk, onLine)
        if (!keep) stoppedEarly = true
        keep
    } ?: return null
    if (!stoppedEarly && !splitter.finish(onLine)) {
        return 0
    }
    return code
}

internal actual suspend fun nativeOpenExternalEditor(initialText: String, extension: String): String? =
    withContext(Dispatchers.IO) {
        val editorRaw = getWin32Env("VISUAL")?.trim()?.takeIf { it.isNotEmpty() }
            ?: getWin32Env("EDITOR")?.trim()?.takeIf { it.isNotEmpty() }
            ?: "notepad.exe"
        val fs = defaultFileSystem()
        val tmpPath = fs.createTempFile("pik-edit-", extension)
        try {
            fs.writeText(tmpPath, initialText)
            val cmdParts = prepareExternalEditorCommand(editorRaw, tmpPath)
            val cmdLine = cmdParts.joinToString(" ") { quoteWin32Arg(it) }
            val exitCode = memScoped {
                val si = alloc<STARTUPINFOW>().apply {
                    cb = sizeOf<STARTUPINFOW>().convert()
                }
                val pi = alloc<PROCESS_INFORMATION>()
                val cmdBuf = cmdLine.wcstr.getPointer(this)
                val ok = CreateProcessW(
                    lpApplicationName = null,
                    lpCommandLine = cmdBuf,
                    lpProcessAttributes = null,
                    lpThreadAttributes = null,
                    bInheritHandles = 1,
                    dwCreationFlags = 0u,
                    lpEnvironment = null,
                    lpCurrentDirectory = null,
                    lpStartupInfo = si.ptr,
                    lpProcessInformation = pi.ptr,
                ) != 0
                if (!ok) {
                    throw ExternalEditorException("Could not start editor '${cmdParts.first()}' (Win32 error ${GetLastError()})")
                }
                try {
                    while (true) {
                        coroutineContext.ensureActive()
                        if (WaitForSingleObject(pi.hProcess, 50u) == WAIT_OBJECT_0.convert<UInt>()) break
                    }
                    val codeVar = alloc<DWORDVar>()
                    if (GetExitCodeProcess(pi.hProcess, codeVar.ptr) != 0) codeVar.value.toInt() else 1
                } catch (e: CancellationException) {
                    TerminateProcess(pi.hProcess, 1u)
                    throw e
                } finally {
                    CloseHandle(pi.hProcess)
                    CloseHandle(pi.hThread)
                }
            }
            if (exitCode != 0) {
                throw ExternalEditorException("Editor '${cmdParts.first()}' exited with code $exitCode")
            }
            fs.readText(tmpPath)
        } finally {
            runCatching { nativeRemove(tmpPath) }
        }
    }

internal actual fun nativeSystemLocaleTag(): String? {
    val winLocale = memScoped {
        val cap = LOCALE_NAME_MAX_LENGTH
        val buf = allocArray<UShortVar>(cap)
        val len = GetUserDefaultLocaleName(buf, cap)
        if (len > 1) buf.toKString().takeIf { it.isNotBlank() } else null
    }
    return winLocale
        ?: dev.pik.ai.util.getEnv("LC_ALL")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LC_MESSAGES")?.takeIf { it.isNotBlank() }
        ?: dev.pik.ai.util.getEnv("LANG")?.takeIf { it.isNotBlank() }
}
