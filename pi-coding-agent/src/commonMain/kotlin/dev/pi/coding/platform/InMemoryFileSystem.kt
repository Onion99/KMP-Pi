package dev.pi.coding.platform

import dev.pi.ai.util.currentTimeMillis

/**
 * Pure KMP in-memory [FileSystem] for fast unit testing and sandboxed environments.
 */
public class InMemoryFileSystem(
    private val rootDir: String = "/workspace",
) : FileSystem {
    private data class FileNode(var bytes: ByteArray, var modifiedMs: Long)

    private val files = LinkedHashMap<String, FileNode>()
    private val dirs = LinkedHashSet<String>().apply { add(cleanPath(rootDir)); add("/") }
    private var tempCounter = 0

    override fun exists(path: String): Boolean {
        val p = cleanPath(path)
        return p in files || p in dirs
    }

    override fun isDirectory(path: String): Boolean = cleanPath(path) in dirs

    override fun isFile(path: String): Boolean = cleanPath(path) in files

    override fun readText(path: String): String = readBytes(path).decodeToString()

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        val p = cleanPath(path)
        val bytes = files[p]?.bytes ?: throw IllegalStateException("File not found: $path")
        val text = bytes.decodeToString()
        streamStringLines(text, action)
    }

    override fun readBytes(path: String): ByteArray {
        val p = cleanPath(path)
        return files[p]?.bytes?.copyOf() ?: throw IllegalStateException("File not found: $path")
    }

    override fun writeText(path: String, content: String) {
        writeBytes(path, content.encodeToByteArray())
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = cleanPath(path)
        ensureParents(p)
        files[p] = FileNode(bytes.copyOf(), currentTimeMillis())
    }

    override fun appendText(path: String, content: String) {
        val p = cleanPath(path)
        ensureParents(p)
        val existing = files[p]?.bytes ?: ByteArray(0)
        val extra = content.encodeToByteArray()
        files[p] = FileNode(existing + extra, currentTimeMillis())
    }

    override fun mkdirs(path: String) {
        val p = cleanPath(path)
        var cur = ""
        for (part in p.split('/').filter { it.isNotEmpty() }) {
            cur += "/$part"
            dirs.add(cur)
        }
    }

    override fun listDir(path: String): List<DirEntry> {
        val p = cleanPath(path)
        if (p !in dirs) return emptyList()
        val prefix = if (p == "/") "/" else "$p/"
        val seen = LinkedHashMap<String, DirEntry>()

        for (d in dirs) {
            if (d != p && d.startsWith(prefix)) {
                val rest = d.removePrefix(prefix)
                val first = rest.substringBefore('/')
                if (first.isNotEmpty() && first !in seen) {
                    seen[first] = DirEntry(first, "$prefix$first", isDirectory = true)
                }
            }
        }
        for (f in files.keys) {
            if (f.startsWith(prefix)) {
                val rest = f.removePrefix(prefix)
                if ('/' !in rest && rest.isNotEmpty()) {
                    seen[rest] = DirEntry(rest, f, isDirectory = false)
                }
            }
        }
        return seen.values.toList()
    }

    override fun fileSize(path: String): Long {
        val p = cleanPath(path)
        return files[p]?.bytes?.size?.toLong() ?: throw IllegalStateException("File not found: $path")
    }

    override fun lastModifiedMs(path: String): Long =
        files[cleanPath(path)]?.modifiedMs ?: 0L

    override fun resolve(base: String, child: String): String {
        val normChild = child.replace('\\', '/')
        if (normChild.startsWith("/")) return cleanPath(normChild)
        val normBase = cleanPath(base)
        return cleanPath(if (normBase == "/") "/$normChild" else "$normBase/$normChild")
    }

    override fun normalize(path: String): String = cleanPath(path)

    override fun parent(path: String): String? {
        val p = cleanPath(path)
        if (p == "/") return null
        val idx = p.lastIndexOf('/')
        return if (idx <= 0) "/" else p.substring(0, idx)
    }

    override fun fileName(path: String): String = cleanPath(path).substringAfterLast('/')

    override fun createTempFile(prefix: String, suffix: String): String {
        val p = cleanPath("/tmp/$prefix${++tempCounter}$suffix")
        writeText(p, "")
        return p
    }

    private fun ensureParents(filePath: String) {
        parent(filePath)?.let(::mkdirs)
    }

    private fun cleanPath(raw: String): String {
        val replaced = raw.replace('\\', '/')
        val isAbs = replaced.startsWith("/")
        val parts = ArrayDeque<String>()
        for (seg in replaced.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        val joined = parts.joinToString("/")
        return if (isAbs) "/$joined" else "/$joined"
    }
}
