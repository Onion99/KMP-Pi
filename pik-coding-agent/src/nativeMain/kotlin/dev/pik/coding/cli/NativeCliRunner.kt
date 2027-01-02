package dev.pik.coding.cli

import dev.pik.ai.util.createPikLock
import kotlinx.coroutines.runBlocking

internal object NativeShutdownRegistry {
    private val lock = createPikLock()
    private val hooks = LinkedHashMap<Long, suspend () -> Unit>()
    private var nextId: Long = 1L

    fun register(onShutdown: suspend () -> Unit): () -> Unit {
        val id = lock.withLock {
            val assigned = nextId++
            hooks[assigned] = onShutdown
            assigned
        }
        return {
            lock.withLock { hooks.remove(id) }
        }
    }

    fun runAllSync() {
        val snapshot = lock.withLock {
            val list = hooks.values.toList()
            hooks.clear()
            list
        }
        if (snapshot.isEmpty()) return
        runCatching {
            runBlocking {
                for (h in snapshot) {
                    runCatching { h() }
                }
            }
        }
    }
}

internal fun executeNativeCli(args: Array<String>, host: CliHost): Int {
    val argList = args.toList()
    return try {
        runCliFastOrNull(argList, host) ?: runBlocking { runCli(argList, host) }
    } finally {
        NativeShutdownRegistry.runAllSync()
        runCatching { host.flushStdout() }
        runCatching { host.flushStderr() }
    }
}

internal class NativeByteBufferedStdout(
    capacity: Int,
    private val writeRaw: (ByteArray, Int) -> Unit,
) : BufferedCliStdout {
    private val buf = ByteArray(capacity.coerceAtLeast(1024))
    private var used = 0

    override fun write(text: String): Int {
        if (text.isEmpty()) return 0
        val bytes = text.encodeToByteArray()
        val len = bytes.size
        if (len >= buf.size) {
            flush()
            writeRaw(bytes, len)
            return len
        }
        if (used + len > buf.size) {
            flush()
        }
        bytes.copyInto(buf, destinationOffset = used, startIndex = 0, endIndex = len)
        used += len
        return len
    }

    override fun flush() {
        if (used > 0) {
            val count = used
            used = 0
            writeRaw(buf, count)
        }
    }
}

/**
 * Buffered UTF-8 stdin line reader for native CLI modes (RPC, auth prompts, project trust prompt).
 */
internal class NativeStdinLineReader(
    private val readChunk: (ByteArray) -> Int,
    private val maxLineBytes: Int = MAX_NATIVE_STDIN_LINE_BYTES,
) {
    private val chunk = ByteArray(8192)
    private var lineBuf = ByteArray(256)
    private var pos = 0
    private var len = 0
    private var eof = false

    fun readLine(): String? {
        var lineLen = 0
        var readAny = false
        while (true) {
            if (pos >= len) {
                if (eof) break
                val n = readChunk(chunk)
                if (n <= 0) {
                    eof = true
                    break
                }
                pos = 0
                len = n
            }
            // Fast primitive scan for '\n' inside the buffered chunk with bulk copyInto (0 Byte boxing)
            var nlIdx = -1
            for (i in pos until len) {
                if (chunk[i] == '\n'.code.toByte()) {
                    nlIdx = i
                    break
                }
            }
            val copyEnd = if (nlIdx >= 0) nlIdx else len
            val add = copyEnd - pos
            readAny = true
            if (add > 0) {
                val needed = lineLen + add
                if (needed > maxLineBytes) {
                    throw IllegalArgumentException("Input line exceeds maximum size of ${maxLineBytes / (1024 * 1024)}MB")
                }
                if (needed > lineBuf.size) {
                    var newCap = lineBuf.size * 2
                    while (newCap < needed) newCap *= 2
                    lineBuf = lineBuf.copyOf(newCap.coerceAtMost(maxLineBytes))
                }
                chunk.copyInto(lineBuf, destinationOffset = lineLen, startIndex = pos, endIndex = copyEnd)
                lineLen = needed
            }
            if (nlIdx >= 0) {
                pos = nlIdx + 1
                val end = if (lineLen > 0 && lineBuf[lineLen - 1] == '\r'.code.toByte()) lineLen - 1 else lineLen
                val str = if (end == 0) "" else lineBuf.decodeToString(0, end)
                if (lineBuf.size > 65_536) lineBuf = ByteArray(256)
                return str
            }
            pos = len
        }
        if (!readAny) return null
        val end = if (lineLen > 0 && lineBuf[lineLen - 1] == '\r'.code.toByte()) lineLen - 1 else lineLen
        val str = if (end == 0) "" else lineBuf.decodeToString(0, end)
        if (lineBuf.size > 65_536) lineBuf = ByteArray(256)
        return str
    }

    companion object {
        const val MAX_NATIVE_STDIN_LINE_BYTES: Int = 16 * 1024 * 1024
    }
}

internal fun readBoundedNativeStdinText(
    maxBytes: Int,
    readChunk: (ByteArray) -> Int,
): String {
    val chunks = ArrayList<ByteArray>()
    val buf = ByteArray(8192)
    var total = 0
    while (true) {
        val n = readChunk(buf)
        if (n <= 0) break
        total += n
        if (total > maxBytes) {
            throw IllegalArgumentException("Piped stdin exceeds ${maxBytes / (1024 * 1024)}MB limit")
        }
        chunks.add(buf.copyOf(n))
    }
    if (total == 0) return ""
    val combined = ByteArray(total)
    var off = 0
    for (c in chunks) {
        c.copyInto(combined, destinationOffset = off)
        off += c.size
    }
    return combined.decodeToString()
}
