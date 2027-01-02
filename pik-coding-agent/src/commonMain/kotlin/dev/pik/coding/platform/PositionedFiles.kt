package dev.pik.coding.platform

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

/**
 * Optional persistent append handle eliminating per-entry open/close/mkdirs syscalls during high-rate
 * JSONL appends while writing directly into the OS page cache for immediate reader visibility.
 */
internal interface AppendWriter {
    fun append(content: String)
    fun close()
}

internal interface PersistentAppendFiles {
    fun openAppendWriter(path: String): AppendWriter
}

/**
 * Optional streaming atomic writer for private files (0600 on POSIX), avoiding monolithic
 * multi-megabyte String/ByteArray copies during session log rewrites.
 */
internal interface StreamingPrivateFiles {
    fun writePrivateStreaming(path: String, writer: (appendLine: (String) -> Unit) -> Unit)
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

internal fun FileSystem.persistentAppendFiles(): PersistentAppendFiles? = this as? PersistentAppendFiles

internal fun FileSystem.streamingPrivateFiles(): StreamingPrivateFiles? = this as? StreamingPrivateFiles

internal fun FileSystem.needsLineSeparator(path: String): Boolean {
    val reader = positionedFiles() ?: return true
    val size = fileSize(path)
    if (size == 0L) return false
    val last = ByteArray(1)
    reader.readChunks(path, size - 1, last) { false }
    return last[0] != 10.toByte() && last[0] != 13.toByte()
}
