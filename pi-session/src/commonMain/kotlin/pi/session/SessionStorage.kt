package pi.session

/** Storage for one session log. */
interface SessionStorage {
    /**
     * Holds exclusive access across all handles for the entire action, including reads and recovery.
     * [create] requests a new file and fails if one already exists.
     * Implementations run blocking I/O on their platform's I/O dispatcher and report lock contention
     * and storage errors as [SessionLogException].
     */
    suspend fun <T> withExclusiveFile(create: Boolean, action: (SessionFile) -> T): T
}

/** A file view valid for the duration of a single [SessionStorage.withExclusiveFile] action. */
interface SessionFile {
    val size: Long

    /** Reads a positive number of bytes from the current position (initially zero), or returns -1 at EOF. */
    fun read(buffer: ByteArray): Int

    /** Appends all bytes and persists them before returning. */
    fun append(bytes: ByteArray)

    /** Persists the shorter file before returning. */
    fun truncate(size: Long)
}

class SessionLogException(val code: Code, message: String, cause: Throwable? = null) : Exception(message, cause) {
    enum class Code { CONFLICT, INVALID_RECORD, ALREADY_EXISTS, NOT_FOUND, IO }
}
