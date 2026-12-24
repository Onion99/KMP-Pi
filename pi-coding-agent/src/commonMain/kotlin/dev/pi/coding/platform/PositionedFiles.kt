package dev.pi.coding.platform

internal data class FileStamp(val size: Long, val modifiedMs: Long, val identity: Any? = null)

internal data class DirEntryMeta(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val isSymbolicLink: Boolean,
    val size: Long = -1L,
    val modifiedMs: Long = -1L,
    val stamp: FileStamp? = null,
)

/** Optional capability for regular files. Custom and streaming filesystems keep the line API. */
internal interface PositionedFiles {
    fun stamp(path: String): FileStamp
    fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean)
}

/** Optional capability for single-pass directory enumeration with cached metadata & symlink detection. */
internal interface DirectoryScanner {
    fun listDirWithMetadata(path: String): List<DirEntryMeta>
    fun listDirForWalk(path: String): List<DirEntryMeta> = listDirWithMetadata(path)
}

internal fun FileSystem.positionedFiles(): PositionedFiles? = when (this) {
    is PositionedFiles -> this
    is InMemoryFileSystem -> positioned
    else -> null
}

internal fun FileSystem.directoryScanner(): DirectoryScanner? = when (this) {
    is DirectoryScanner -> this
    is InMemoryFileSystem -> scanner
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
