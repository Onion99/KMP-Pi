package dev.pi.coding.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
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

        suspend fun readProcess(): ProcessResult {
            val reader = process.inputStream.bufferedReader(StandardCharsets.UTF_8)
            val buf = CharArray(4096)
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                val chunk = String(buf, 0, n)
                output.append(chunk)
                onOutputChunk(chunk)
            }
            val code = process.waitFor()
            return ProcessResult(output = output.toString(), exitCode = code)
        }

        try {
            if (timeoutMs != null && timeoutMs > 0L) {
                withTimeout(timeoutMs) { readProcess() }
            } else {
                readProcess()
            }
        } catch (_: TimeoutCancellationException) {
            destroyProcessTree(process)
            ProcessResult(output = output.toString(), exitCode = null, timedOut = true)
        } catch (e: CancellationException) {
            destroyProcessTree(process)
            throw e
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
