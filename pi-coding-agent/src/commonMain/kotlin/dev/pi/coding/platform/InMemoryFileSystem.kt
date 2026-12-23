package dev.pi.coding.platform

import dev.pi.ai.util.currentTimeMillis

/**
 * Pure KMP in-memory [FileSystem] for fast unit testing and sandboxed environments.
 */
public class InMemoryFileSystem(
    private val rootDir: String = "/workspace",
) : FileSystem {
    private class FileNode(var bytes: ByteArray, var length: Int, var modifiedMs: Long, val identity: Any = Any())

    private val files = LinkedHashMap<String, FileNode>()
    internal val positioned = object : PositionedFiles {
        override fun stamp(path: String): FileStamp {
            val node = files.getValue(cleanPath(path))
            return FileStamp(node.length.toLong(), node.modifiedMs, node.identity)
        }

        override fun readChunks(path: String, offset: Long, buffer: ByteArray, consume: (Int) -> Boolean) {
            val node = files.getValue(cleanPath(path))
            var pos = offset.coerceAtMost(node.length.toLong()).toInt()
            while (pos < node.length) {
                val n = minOf(buffer.size, node.length - pos)
                node.bytes.copyInto(buffer, 0, pos, pos + n)
                if (!consume(n)) break
                pos += n
            }
        }
    }
    internal val scanner = object : DirectoryScanner {
        override fun listDirWithMetadata(path: String): List<DirEntryMeta> {
            val p = cleanPath(path)
            if (p !in dirs) return emptyList()
            val children = childrenByDir[p] ?: return emptyList()
            if (children.isEmpty()) return emptyList()
            val prefix = if (p == "/") "/" else "$p/"
            val out = ArrayList<DirEntryMeta>(children.size)
            for ((name, isDir) in children) {
                val full = "$prefix$name"
                if (isDir) {
                    out.add(DirEntryMeta(name = name, path = full, isDirectory = true, isSymbolicLink = false, size = 0L))
                } else {
                    val node = files[full]
                    val size = node?.length?.toLong() ?: -1L
                    val mod = node?.modifiedMs ?: -1L
                    val stamp = node?.let { FileStamp(it.length.toLong(), it.modifiedMs, it.identity) }
                    out.add(
                        DirEntryMeta(
                            name = name,
                            path = full,
                            isDirectory = false,
                            isSymbolicLink = false,
                            size = size,
                            modifiedMs = mod,
                            stamp = stamp,
                        ),
                    )
                }
            }
            return out
        }
    }
    private val dirs = LinkedHashSet<String>()
    // Direct child index: parentDir -> (childName -> isDirectory), turning listDir from O(N) into O(degree)
    private val childrenByDir = HashMap<String, LinkedHashMap<String, Boolean>>()
    private var tempCounter = 0

    init {
        dirs.add("/")
        childrenByDir["/"] = LinkedHashMap()
        mkdirs(rootDir)
    }

    override fun exists(path: String): Boolean {
        val p = cleanPath(path)
        return p in files || p in dirs
    }

    override fun isDirectory(path: String): Boolean = cleanPath(path) in dirs

    override fun isFile(path: String): Boolean = cleanPath(path) in files

    override fun readText(path: String): String {
        val p = cleanPath(path)
        val node = files[p] ?: throw IllegalStateException("File not found: $path")
        return node.bytes.decodeToString(0, node.length)
    }

    override fun forEachLine(path: String, action: (String) -> Boolean) {
        forEachLineBounded(path) { line, _ -> action(line) }
    }

    override fun forEachLineBounded(
        path: String,
        skipLines: Int,
        maxLineBytes: Int,
        action: (line: String, exceededLimit: Boolean) -> Boolean,
    ): Int {
        val p = cleanPath(path)
        val node = files[p] ?: throw IllegalStateException("File not found: $path")
        val bytes = node.bytes
        val totalLen = node.length
        val skip = skipLines.coerceAtLeast(0)
        val limit = maxLineBytes.coerceAtLeast(1)
        var lineIdx = 0
        var pos = 0
        while (pos < totalLen) {
            var i = pos
            while (i < totalLen) {
                val b = bytes[i]
                if (b == 10.toByte() || b == 13.toByte()) break
                i++
            }
            val lineEnd = i
            val currentIdx = lineIdx++
            if (currentIdx >= skip) {
                val byteLen = lineEnd - pos
                if (byteLen > limit) {
                    if (!action("", true)) return lineIdx
                } else {
                    val line = if (byteLen == 0) "" else bytes.decodeToString(pos, lineEnd)
                    if (!action(line, false)) return lineIdx
                }
            }
            if (i >= totalLen) break
            if (bytes[i] == 13.toByte() && i + 1 < totalLen && bytes[i + 1] == 10.toByte()) {
                pos = i + 2
            } else {
                pos = i + 1
            }
        }
        return lineIdx
    }

    override fun readBytes(path: String): ByteArray {
        val p = cleanPath(path)
        val node = files[p] ?: throw IllegalStateException("File not found: $path")
        return node.bytes.copyOf(node.length)
    }

    override fun writeText(path: String, content: String) {
        val p = cleanPath(path)
        ensureParents(p)
        val encoded = content.encodeToByteArray()
        files[p] = FileNode(encoded, encoded.size, currentTimeMillis())
        indexFile(p)
    }

    override fun writeBytes(path: String, bytes: ByteArray) {
        val p = cleanPath(path)
        ensureParents(p)
        files[p] = FileNode(bytes.copyOf(), bytes.size, currentTimeMillis())
        indexFile(p)
    }

    override fun appendText(path: String, content: String) {
        val p = cleanPath(path)
        ensureParents(p)
        val extra = content.encodeToByteArray()
        val now = currentTimeMillis()
        val existing = files[p]
        if (existing == null) {
            val initialCap = maxOf(extra.size, 256)
            val buf = ByteArray(initialCap)
            extra.copyInto(buf, 0)
            files[p] = FileNode(buf, extra.size, now)
            indexFile(p)
        } else {
            val needed = existing.length + extra.size
            if (needed > existing.bytes.size) {
                var newCap = existing.bytes.size.coerceAtLeast(256)
                while (newCap < needed) newCap *= 2
                existing.bytes = existing.bytes.copyOf(newCap)
            }
            extra.copyInto(existing.bytes, existing.length)
            existing.length = needed
            existing.modifiedMs = now
        }
    }

    override fun mkdirs(path: String) {
        val p = cleanPath(path)
        if (p in dirs) return
        var parentDir = "/"
        var cur = ""
        for (part in p.split('/')) {
            if (part.isEmpty()) continue
            cur = if (cur.isEmpty()) "/$part" else "$cur/$part"
            if (dirs.add(cur)) {
                childrenByDir.getOrPut(parentDir) { LinkedHashMap() }[part] = true
                childrenByDir.getOrPut(cur) { LinkedHashMap() }
            }
            parentDir = cur
        }
    }

    override fun listDir(path: String): List<DirEntry> {
        val p = cleanPath(path)
        if (p !in dirs) return emptyList()
        val children = childrenByDir[p] ?: return emptyList()
        if (children.isEmpty()) return emptyList()
        val prefix = if (p == "/") "/" else "$p/"
        val out = ArrayList<DirEntry>(children.size)
        for ((name, isDir) in children) {
            out.add(DirEntry(name = name, path = "$prefix$name", isDirectory = isDir))
        }
        return out
    }

    override fun fileSize(path: String): Long {
        val p = cleanPath(path)
        return files[p]?.length?.toLong() ?: throw IllegalStateException("File not found: $path")
    }

    override fun lastModifiedMs(path: String): Long =
        files[cleanPath(path)]?.modifiedMs ?: 0L

    private fun indexFile(cleanFilePath: String) {
        val slash = cleanFilePath.lastIndexOf('/')
        val parentDir = if (slash <= 0) "/" else cleanFilePath.substring(0, slash)
        val name = cleanFilePath.substring(slash + 1)
        if (name.isNotEmpty()) {
            childrenByDir.getOrPut(parentDir) { LinkedHashMap() }[name] = false
        }
    }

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
        val safePrefix = sanitizeTempFileComponent(prefix, "pi-")
        val safeSuffix = sanitizeTempFileComponent(suffix, ".tmp", allowLeadingDot = true)
        val p = cleanPath("/tmp/$safePrefix${++tempCounter}$safeSuffix")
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
