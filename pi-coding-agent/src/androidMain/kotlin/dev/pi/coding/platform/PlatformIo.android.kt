package dev.pi.coding.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional host hooks for Android apps to provide app-private working directory and home directory.
 */
public object AndroidCodingHooks {
    public var workingDirProvider: (() -> String)? = null
    public var homeDirProvider: (() -> String)? = null
}

private class AndroidFileSystem : FileSystem {
    private fun toFile(path: String): File = File(expandTilde(path))

    override fun exists(path: String): Boolean = toFile(path).exists()

    override fun isDirectory(path: String): Boolean = toFile(path).isDirectory

    override fun isFile(path: String): Boolean = toFile(path).isFile

    override fun readText(path: String): String = toFile(path).readText(StandardCharsets.UTF_8)

    override fun readBytes(path: String): ByteArray = toFile(path).readBytes()

    override fun writeText(path: String, content: String) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        f.writeText(content, StandardCharsets.UTF_8)
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
    }

    override fun appendText(path: String, content: String) {
        val f = toFile(path)
        f.parentFile?.mkdirs()
        FileOutputStream(f, true).use { out ->
            out.write(content.toByteArray(StandardCharsets.UTF_8))
        }
    }

    override fun mkdirs(path: String) {
        toFile(path).mkdirs()
    }

    override fun listDir(path: String): List<DirEntry> {
        val f = toFile(path)
        if (!f.isDirectory) return emptyList()
        val children = f.listFiles() ?: return emptyList()
        return children.map { child ->
            DirEntry(
                name = child.name,
                path = child.canonicalOrNormalizedPath(),
                isDirectory = child.isDirectory,
            )
        }
    }

    override fun fileSize(path: String): Long = toFile(path).length()

    override fun lastModifiedMs(path: String): Long = toFile(path).lastModified()

    override fun resolve(base: String, child: String): String {
        val expanded = expandTilde(child)
        val childFile = File(expanded)
        val resolved = if (childFile.isAbsolute) childFile else File(expandTilde(base), expanded)
        return resolved.canonicalOrNormalizedPath()
    }

    override fun normalize(path: String): String = toFile(path).canonicalOrNormalizedPath()

    override fun parent(path: String): String? = toFile(path).absoluteFile.parentFile?.canonicalOrNormalizedPath()

    override fun fileName(path: String): String = toFile(path).name.ifEmpty { path }

    override fun createTempFile(prefix: String, suffix: String): String {
        val safePrefix = if (prefix.length < 3) prefix.padEnd(3, '_') else prefix
        return File.createTempFile(safePrefix, suffix).absolutePath
    }

    private fun File.canonicalOrNormalizedPath(): String =
        runCatching { canonicalPath }.getOrElse { absoluteFile.normalize().path }

    private fun expandTilde(path: String): String = when {
        path == "~" -> userHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") -> userHomeDir() + File.separator + path.substring(2)
        else -> path
    }
}

private class AndroidProcessExecutor : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = withContext(Dispatchers.IO) {
        coroutineScope {
            ensureActive()
            val cmdList = when {
                isWindowsPlatform() -> listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
                File("/system/bin/sh").exists() -> listOf("/system/bin/sh", "-c", command)
                else -> listOf("/bin/sh", "-c", command)
            }
            val process = ProcessBuilder(cmdList)
                .directory(File(cwd))
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val finished = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)

            fun terminateNow() {
                runCatching { process.destroy() }
                runCatching { process.inputStream.close() }
                runCatching { process.outputStream.close() }
            }

            // Fires immediately when parent coroutine enters Cancelling state (unlike Job.invokeOnCompletion)
            val cancelWatcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (finished.compareAndSet(false, true)) {
                        cancelled.set(true)
                        terminateNow()
                    }
                }
            }
            val watchdogJob = if (timeoutMs != null && timeoutMs > 0L) {
                launch(Dispatchers.Default) {
                    delay(timeoutMs)
                    if (finished.compareAndSet(false, true)) {
                        timedOut.set(true)
                        terminateNow()
                    }
                }
            } else {
                null
            }

            try {
                val reader = process.inputStream.bufferedReader(StandardCharsets.UTF_8)
                val buf = CharArray(4096)
                try {
                    while (true) {
                        val n = reader.read(buf)
                        if (n < 0) break
                        val chunk = String(buf, 0, n)
                        output.append(chunk)
                        onOutputChunk(chunk)
                    }
                } catch (ioe: IOException) {
                    if (!timedOut.get() && !cancelled.get()) throw ioe
                }

                if (timedOut.get()) {
                    return@coroutineScope ProcessResult(output = output.toString(), exitCode = null, timedOut = true)
                }
                if (cancelled.get()) {
                    throw CancellationException("Process execution cancelled")
                }
                val code = process.waitFor()
                if (timedOut.get()) {
                    ProcessResult(output = output.toString(), exitCode = null, timedOut = true)
                } else {
                    ProcessResult(output = output.toString(), exitCode = code)
                }
            } catch (e: CancellationException) {
                if (finished.compareAndSet(false, true)) {
                    cancelled.set(true)
                    terminateNow()
                }
                throw e
            } finally {
                finished.set(true)
                watchdogJob?.cancel()
                cancelWatcher.cancel()
                runCatching { process.inputStream.close() }
                if (timedOut.get() || cancelled.get()) {
                    runCatching { process.destroy() }
                }
            }
        }
    }
}

private val androidFs = AndroidFileSystem()
private val androidExec = AndroidProcessExecutor()

public actual fun defaultFileSystem(): FileSystem = androidFs

public actual fun defaultProcessExecutor(): ProcessExecutor = androidExec

public actual fun currentWorkingDir(): String =
    AndroidCodingHooks.workingDirProvider?.invoke()
        ?: File(System.getProperty("user.dir") ?: ".").absoluteFile.normalize().path

public actual fun userHomeDir(): String =
    AndroidCodingHooks.homeDirProvider?.invoke()
        ?: System.getProperty("user.home")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("java.io.tmpdir")?.takeIf { it.isNotBlank() }
        ?: "."

public actual fun isWindowsPlatform(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")
