package dev.pi.coding.platform

internal data class FileStamp(val size: Long, val modifiedMs: Long, val identity: Any? = null)

/** Optional capability for regular files. Custom and streaming filesystems keep the line API. */
internal interface PositionedFiles {
    fun stamp(path: String): FileStamp
    fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean)
}

internal fun FileSystem.positionedFiles(): PositionedFiles? = when (this) {
    is PositionedFiles -> this
    is InMemoryFileSystem -> positioned
    else -> null
}

internal fun FileSystem.needsLineSeparator(path: String): Boolean {
    val reader = positionedFiles() ?: return true
    val size = fileSize(path)
    if (size == 0L) return false
    val last = ByteArray(1)
    reader.readChunks(path, size - 1, last) { false }
    return last[0] != 10.toByte() && last[0] != 13.toByte()
}
