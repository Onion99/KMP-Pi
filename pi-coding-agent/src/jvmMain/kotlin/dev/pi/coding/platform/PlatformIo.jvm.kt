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
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

private class JvmFileSystem : FileSystem {
    private fun toPath(path: String): Path = Paths.get(path)

    override fun exists(path: String): Boolean = toPath(path).exists()

    override fun isDirectory(path: String): Boolean = toPath(path).isDirectory()

    override fun isFile(path: String): Boolean = toPath(path).isRegularFile()

    override fun readText(path: String): String = Files.readString(toPath(path), StandardCharsets.UTF_8)

    override fun readBytes(path: String): ByteArray = Files.readAllBytes(toPath(path))

    override fun writeText(path: String, content: String) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        Files.writeString(p, content, StandardCharsets.UTF_8)
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        Files.write(p, bytes)
    }

    override fun appendText(path: String, content: String) {
        val p = toPath(path)
        p.parent?.let { Files.createDirectories(it) }
        Files.writeString(
            p,
            content,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND,
        )
    }

    override fun mkdirs(path: String) {
        Files.createDirectories(toPath(path))
    }

    override fun listDir(path: String): List<DirEntry> {
        val p = toPath(path)
        if (!p.isDirectory()) return emptyList()
        return Files.list(p).use { stream ->
            stream.map { child ->
                DirEntry(
                    name = child.name,
                    path = child.toAbsolutePath().normalize().toString(),
                    isDirectory = child.isDirectory(),
                )
            }.toList()
        }
    }

    override fun fileSize(path: String): Long = Files.size(toPath(path))

    override fun lastModifiedMs(path: String): Long = Files.getLastModifiedTime(toPath(path)).toMillis()

    override fun resolve(base: String, child: String): String {
        val expanded = expandTilde(child)
        val childPath = Paths.get(expanded)
        val resolved = if (childPath.isAbsolute) childPath else Paths.get(base).resolve(childPath)
        return resolved.toAbsolutePath().normalize().toString()
    }

    override fun normalize(path: String): String =
        Paths.get(expandTilde(path)).toAbsolutePath().normalize().toString()

    override fun parent(path: String): String? =
        Paths.get(path).toAbsolutePath().normalize().parent?.toString()

    override fun fileName(path: String): String =
        Paths.get(path).fileName?.toString() ?: path

    override fun createTempFile(prefix: String, suffix: String): String =
        Files.createTempFile(prefix, suffix).toAbsolutePath().toString()

    private fun expandTilde(path: String): String = when {
        path == "~" -> userHomeDir()
        path.startsWith("~/") || path.startsWith("~\\") -> userHomeDir() + File.separator + path.substring(2)
        else -> path
    }
}

private class JvmProcessExecutor : ProcessExecutor {
    override suspend fun execute(
        command: String,
        cwd: String,
        timeoutMs: Long?,
        onOutputChunk: suspend (String) -> Unit,
    ): ProcessResult = withContext(Dispatchers.IO) {
        coroutineScope {
            ensureActive()
            val cmdList = if (isWindowsPlatform()) {
                listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", command)
            } else {
                listOf("/bin/sh", "-c", command)
            }

            val builder = ProcessBuilder(cmdList)
                .directory(File(cwd))
                .redirectErrorStream(true)

            val process = builder.start()
            val output = StringBuilder()
            val finished = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)

            fun terminateNow() {
                destroyProcessTree(process)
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
                    destroyProcessTree(process)
                }
            }
        }
    }

    private fun destroyProcessTree(process: Process) {
        try {
            process.toHandle().descendants().forEach { it.destroyForcibly() }
        } catch (_: Throwable) {
        }
        process.destroyForcibly()
    }
}

private val jvmFs = JvmFileSystem()
private val jvmExec = JvmProcessExecutor()

public actual fun defaultFileSystem(): FileSystem = jvmFs

public actual fun defaultProcessExecutor(): ProcessExecutor = jvmExec

public actual fun currentWorkingDir(): String = Paths.get("").toAbsolutePath().normalize().toString()

public actual fun userHomeDir(): String = System.getProperty("user.home") ?: "."

public actual fun isWindowsPlatform(): Boolean =
    System.getProperty("os.name").orEmpty().lowercase().contains("win")
