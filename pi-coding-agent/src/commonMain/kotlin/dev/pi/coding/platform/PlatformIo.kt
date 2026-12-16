package dev.pi.coding.platform

public data class DirEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
)

/**
 * Platform-independent filesystem abstraction so tools, sessions, and resource loaders
 * stay in pure `commonMain` and can run on JVM, Android, iOS, Native, or in-memory tests.
 */
public interface FileSystem {
    public fun exists(path: String): Boolean
    public fun isDirectory(path: String): Boolean
    public fun isFile(path: String): Boolean
    public fun readText(path: String): String
    public fun readBytes(path: String): ByteArray
    public fun writeText(path: String, content: String)
    public fun writeBytes(path: String, bytes: ByteArray)
    public fun appendText(path: String, content: String)
    public fun mkdirs(path: String)
    public fun listDir(path: String): List<DirEntry>
    public fun fileSize(path: String): Long
    public fun lastModifiedMs(path: String): Long
    public fun resolve(base: String, child: String): String
    public fun normalize(path: String): String
    public fun parent(path: String): String?
    public fun fileName(path: String): String
    public fun createTempFile(prefix: String, suffix: String): String
}

public data class ProcessResult(
    val output: String,
    val exitCode: Int?,
    val cancelled: Boolean = false,
    val timedOut: Boolean = false,
)

/**
 * Platform-independent shell command executor.
 */
public interface ProcessExecutor {
    public suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long? = null,
        onOutputChunk: suspend (String) -> Unit = {},
    ): ProcessResult
}

public expect fun defaultFileSystem(): FileSystem

public expect fun defaultProcessExecutor(): ProcessExecutor

public expect fun currentWorkingDir(): String

public expect fun userHomeDir(): String

public expect fun isWindowsPlatform(): Boolean
