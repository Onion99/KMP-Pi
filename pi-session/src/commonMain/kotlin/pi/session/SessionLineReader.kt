package pi.session

internal class SessionLineReader(private val readChunk: (ByteArray) -> Int, private val checkActive: () -> Unit) {
    private val chunk = ByteArray(8192)
    private var available = 0
    private var offset = 0
    private var line = ByteArray(chunk.size)

    var completeBytes = 0L
        private set
    var lineNumber = 0L
        private set

    fun nextLine(acceptUnterminatedLine: Boolean = false): String? {
        checkActive()
        var length = 0
        while (true) {
            if (offset == available) {
                checkActive()
                val read = readChunk(chunk)
                if (read == -1) {
                    if (!acceptUnterminatedLine || length == 0) return null
                    lineNumber++
                    return line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
                }
                available = read
                offset = 0
            }

            val start = offset
            while (offset < available && chunk[offset] != LF) offset++
            val required = length + (offset - start)
            if (required > line.size) line = line.copyOf(maxOf(line.size * 2, required))
            chunk.copyInto(line, length, start, offset)
            length = required

            if (offset < available) {
                offset++
                completeBytes += length.toLong() + 1
                lineNumber++
                return line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
            }
        }
    }

    private companion object {
        const val LF: Byte = 10
    }
}
