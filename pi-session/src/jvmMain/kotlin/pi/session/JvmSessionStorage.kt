package pi.session

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pi.session.SessionLogException.Code

/** Local JVM storage for a host-owned session path in an existing directory. */
class JvmSessionStorage(private val path: Path) : SessionStorage {
    override suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T =
        withContext(Dispatchers.IO) {
            try {
                val absolute = path.toAbsolutePath()
                val name = absolute.fileName ?: throw SessionLogException(Code.IO, "The session path must name a file.")
                val file = absolute.parent.toRealPath().resolve(name)
                val lockFile = file.resolveSibling("$name.lock")
                if (!activeLocks.add(lockFile)) throw busy()
                try {
                    FileChannel.open(lockFile, CREATE, WRITE, NOFOLLOW_LINKS).use { channel ->
                        val lock = try {
                            channel.tryLock()
                        } catch (_: OverlappingFileLockException) {
                            null
                        } ?: throw busy()
                        lock.use {
                            val data = if (create) {
                                FileChannel.open(file, READ, WRITE, CREATE_NEW, NOFOLLOW_LINKS)
                            } else {
                                FileChannel.open(file, READ, WRITE, NOFOLLOW_LINKS)
                            }
                            data.use { action(ChannelSessionFile(it)) }
                        }
                    }
                } finally {
                    activeLocks.remove(lockFile)
                }
            } catch (exists: FileAlreadyExistsException) {
                throw SessionLogException(Code.ALREADY_EXISTS, "The session file already exists.", exists)
            } catch (missing: NoSuchFileException) {
                throw SessionLogException(Code.NOT_FOUND, "The session file or its directory does not exist.", missing)
            } catch (failed: IOException) {
                throw SessionLogException(Code.IO, "Could not access or persist the session file.", failed)
            }
        }

    private fun busy() = SessionLogException(Code.CONFLICT, "Another operation holds the session file lock.")

    private companion object {
        // Avoid opening a second JVM channel to a lock already held by this process.
        val activeLocks: MutableSet<Path> = ConcurrentHashMap.newKeySet()
    }
}

private class ChannelSessionFile(private val channel: FileChannel) : SessionFile {
    override val size: Long get() = channel.size()

    override fun read(buffer: ByteArray): Int = channel.read(ByteBuffer.wrap(buffer)).also { read ->
        if (read == 0) throw IOException("The session read made no progress.")
    }

    override fun append(bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        channel.position(channel.size())
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) == 0) throw IOException("The session write made no progress.")
        }
        channel.force(true)
    }

    override fun truncate(size: Long) {
        channel.truncate(size)
        channel.force(true)
    }
}
