package dev.pik.coding.cli

import kotlinx.coroutines.runBlocking

internal fun executeNativeCli(args: Array<String>, host: CliHost): Int {
    val argList = args.toList()
    return try {
        runCliFastOrNull(argList, host) ?: runBlocking { runCli(argList, host) }
    } finally {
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
) {
    private val chunk = ByteArray(4096)
    private var pos = 0
    private var len = 0
    private var eof = false

    fun readLine(): String? {
        val out = ArrayList<Byte>(128)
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
            val b = chunk[pos++]
            readAny = true
            if (b == '\n'.code.toByte()) {
                if (out.isNotEmpty() && out[out.size - 1] == '\r'.code.toByte()) {
                    out.removeAt(out.size - 1)
                }
                return out.toByteArray().decodeToString()
            }
            out.add(b)
        }
        if (!readAny) return null
        if (out.isNotEmpty() && out[out.size - 1] == '\r'.code.toByte()) {
            out.removeAt(out.size - 1)
        }
        return out.toByteArray().decodeToString()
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
