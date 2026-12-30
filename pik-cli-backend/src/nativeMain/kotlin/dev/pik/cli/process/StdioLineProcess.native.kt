package dev.pik.cli.process

public actual fun isCliProcessSupported(): Boolean = nativeIsCliProcessSupported()

public actual fun resolveCliExecutable(command: String, cwd: String?): String? =
    nativeResolveCliExecutable(command, cwd)

public actual suspend fun spawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess =
    nativeSpawnStdioLineProcess(options)

public actual suspend fun runCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult = nativeRunCliCommandCapture(command, args, cwd, env, removeEnvKeys, timeoutMs)

public actual fun runCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int = nativeRunCliInteractiveInheritTty(command, args, cwd, env, removeEnvKeys)

public actual fun appendDebugLogLine(path: String, line: String) {
    nativeAppendDebugLogLine(path, line)
}

public actual fun flushCliDebugLogs() {
    nativeFlushCliDebugLogs()
}

public actual fun closeCliDebugLog(path: String) {
    nativeCloseCliDebugLog(path)
}

public actual fun cliFileFingerprint(path: String): String? = nativeCliFileFingerprint(path)

public actual fun cliAuthMetadataFingerprint(providerId: String): String =
    nativeCliAuthMetadataFingerprint(providerId)

public actual fun cliPathEnvFingerprint(): String = nativeCliPathEnvFingerprint()

public actual fun cliCurrentWorkingDir(): String = nativeCliCurrentWorkingDir()

public actual fun cliDefaultDiscoveryCachePath(): String? = nativeCliDefaultDiscoveryCachePath()

public actual fun readCliCacheText(path: String): String? = nativeReadCliCacheText(path)

public actual fun writeCliCacheText(path: String, text: String) {
    nativeWriteCliCacheText(path, text)
}

public actual fun createPrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String =
    nativeCreatePrivateTempFile(prefix, suffix, bytes)

public actual fun deleteTempFileQuietly(path: String) {
    nativeDeleteTempFileQuietly(path)
}

internal expect fun nativeIsCliProcessSupported(): Boolean

internal expect fun nativeResolveCliExecutable(command: String, cwd: String?): String?

internal expect suspend fun nativeSpawnStdioLineProcess(options: LineProcessOptions): StdioLineProcess

internal expect suspend fun nativeRunCliCommandCapture(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
    timeoutMs: Long,
): CommandCaptureResult

internal expect fun nativeRunCliInteractiveInheritTty(
    command: String,
    args: List<String>,
    cwd: String?,
    env: Map<String, String>,
    removeEnvKeys: Set<String>,
): Int

internal expect fun nativeAppendDebugLogLine(path: String, line: String)

internal expect fun nativeFlushCliDebugLogs()

internal expect fun nativeCloseCliDebugLog(path: String)

internal expect fun nativeCliFileFingerprint(path: String): String?

internal expect fun nativeCliAuthMetadataFingerprint(providerId: String): String

internal expect fun nativeCliPathEnvFingerprint(): String

internal expect fun nativeCliCurrentWorkingDir(): String

internal expect fun nativeCliDefaultDiscoveryCachePath(): String?

internal expect fun nativeReadCliCacheText(path: String): String?

internal expect fun nativeWriteCliCacheText(path: String, text: String)

internal expect fun nativeCreatePrivateTempFile(prefix: String, suffix: String, bytes: ByteArray): String

internal expect fun nativeDeleteTempFileQuietly(path: String)

internal fun nativeFnv1a64(text: String): Long {
    var h = -3750763034362895579L // 0xcbf29ce484222325
    for (i in 0 until text.length) {
        h = h xor text[i].code.toLong()
        h *= 1099511628211L // 0x100000001b3
    }
    return h
}

/**
 * Streaming UTF-8 decoder carrying incomplete trailing multi-byte sequences across pipe read
 * boundaries so split CJK / emoji characters are never corrupted into U+FFFD.
 */
internal class NativeCliUtf8StreamDecoder {
    private val carry = ByteArray(4)
    private var carryLen = 0

    fun decode(bytes: ByteArray, length: Int): String {
        if (length <= 0) return ""
        val combined: ByteArray
        val totalLen: Int
        if (carryLen == 0) {
            combined = bytes
            totalLen = length
        } else {
            totalLen = carryLen + length
            combined = ByteArray(totalLen)
            carry.copyInto(combined, destinationOffset = 0, startIndex = 0, endIndex = carryLen)
            bytes.copyInto(combined, destinationOffset = carryLen, startIndex = 0, endIndex = length)
            carryLen = 0
        }

        val incomplete = trailingIncompleteUtf8Bytes(combined, totalLen)
        val validEnd = totalLen - incomplete
        if (incomplete > 0) {
            combined.copyInto(carry, destinationOffset = 0, startIndex = validEnd, endIndex = totalLen)
            carryLen = incomplete
        }
        return if (validEnd > 0) combined.decodeToString(0, validEnd) else ""
    }

    fun flush(): String {
        if (carryLen <= 0) return ""
        val out = carry.decodeToString(0, carryLen)
        carryLen = 0
        return out
    }

    private fun trailingIncompleteUtf8Bytes(buf: ByteArray, len: Int): Int {
        if (len <= 0) return 0
        val last = buf[len - 1].toInt() and 0xFF
        if (last < 0x80) return 0
        val minIdx = (len - 4).coerceAtLeast(0)
        var idx = len - 1
        while (idx > minIdx && (buf[idx].toInt() and 0xC0) == 0x80) {
            idx--
        }
        val lead = buf[idx].toInt() and 0xFF
        val expected = when (lead) {
            in 0xC2..0xDF -> 2
            in 0xE0..0xEF -> 3
            in 0xF0..0xF4 -> 4
            else -> return 0
        }
        val available = len - idx
        return if (available < expected) available else 0
    }
}
