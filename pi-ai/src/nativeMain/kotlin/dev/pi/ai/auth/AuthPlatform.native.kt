@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.auth

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.sha256PureKotlin
import dev.pi.ai.util.uuidv7
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fwrite
import platform.posix.remove
import platform.posix.rename
import kotlin.concurrent.Volatile

internal expect fun nativeSecureRandomBytes(size: Int): ByteArray
internal expect fun nativeMkdir(path: String): Boolean
internal expect fun nativeHomeDir(): String
internal expect val nativePathSeparator: Char
internal expect fun nativeOpenBrowserUrl(url: String): Boolean
internal expect fun nativeRestrictFilePermissions(path: String)
internal expect fun nativeWriteSecretFile(path: String, bytes: ByteArray)
internal expect fun nativeFileStatStamp(path: String): Pair<Long, Long>?
internal expect suspend fun startNativeOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle

public actual fun sha256(bytes: ByteArray): ByteArray = sha256PureKotlin(bytes)

public actual fun secureRandomBytes(size: Int): ByteArray = nativeSecureRandomBytes(size)

public actual fun localFileExists(path: String): Boolean {
    val expanded = expandNativeHome(path)
    val fp = fopen(expanded, "rb") ?: return false
    fclose(fp)
    return true
}

public actual fun defaultCredentialStore(agentDir: String?): CredentialStore {
    val dir = agentDir ?: joinNativePath(nativeHomeDir(), ".pi", "agent")
    return NativeFileCredentialStore(joinNativePath(dir, "auth.json"))
}

public actual fun defaultDeviceId(agentDir: String?): String {
    val dir = agentDir ?: joinNativePath(nativeHomeDir(), ".pi", "agent")
    val file = joinNativePath(dir, "device-id")
    val existing = readNativeTextOrNull(file)?.trim()
    if (!existing.isNullOrBlank()) return existing
    val generated = uuidv7()
    runCatching {
        ensureParentDirs(file)
        writeNativeText(file, generated + "\n")
    }
    return generated
}

public actual fun openBrowserUrl(url: String): Boolean {
    if (!isSafeBrowserUrl(url)) return false
    return nativeOpenBrowserUrl(url.trim())
}

public actual suspend fun startOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle {
    requireLoopbackOAuthHost(host)
    return startNativeOAuthCallbackServer(providerName, host, port, path, expectedState)
}

internal fun processNativeOAuthHttpRequest(
    rawRequest: String,
    providerName: String,
    normalizedPath: String,
    expectedState: String?,
    onResult: (Result<Map<String, String>>) -> Unit,
): ByteArray {
    val firstLine = rawRequest.substringBefore("\r\n").substringBefore('\n').trim()
    val parts = firstLine.split(' ')
    val method = parts.getOrNull(0).orEmpty()
    val target = parts.getOrNull(1).orEmpty()
    val reqPath = target.substringBefore('?')
    val rawQuery = if ('?' in target) target.substringAfter('?') else null

    fun formatHttp(code: Int, reason: String, html: String): ByteArray {
        val body = html.encodeToByteArray()
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'\r\n" +
            "Connection: close\r\n\r\n"
        return header.encodeToByteArray() + body
    }

    if (reqPath != normalizedPath) {
        return formatHttp(404, "Not Found", renderOAuthCallbackHtml("Not found", "Unknown callback path."))
    }
    if (!method.equals("GET", ignoreCase = true)) {
        return formatHttp(405, "Method Not Allowed", renderOAuthCallbackHtml("Authentication failed", "Method not allowed."))
    }
    val query = parseOAuthQueryParams(rawQuery)
    val err = query["error"]
    if (!err.isNullOrBlank()) {
        val desc = query["error_description"] ?: err
        onResult(Result.failure(IllegalStateException("$providerName authorization failed: $desc")))
        return formatHttp(400, "Bad Request", renderOAuthCallbackHtml("Authentication failed", "$providerName authorization failed: $desc"))
    }
    if (expectedState != null && !constantTimeEquals(expectedState, query["state"])) {
        return formatHttp(400, "Bad Request", renderOAuthCallbackHtml("Authentication failed", "OAuth state mismatch."))
    }
    if (query["code"].isNullOrBlank()) {
        return formatHttp(400, "Bad Request", renderOAuthCallbackHtml("Authentication failed", "Missing authorization code."))
    }
    onResult(Result.success(query))
    return formatHttp(
        200,
        "OK",
        renderOAuthCallbackHtml(
            "Authentication successful",
            "Signed in to $providerName. You may now close this window and return to Pi.",
        ),
    )
}

public class NativeFileCredentialStore(
    public val authPath: String,
) : CredentialStore {
    private val fileMutex = Mutex()
    private val providerLocksMutex = Mutex()
    private val providerLocks = LinkedHashMap<String, Mutex>()
    private val rawMapSerializer = MapSerializer(String.serializer(), JsonElement.serializer())

    private data class CachedAuthFile(
        val mtimeStamp: Long,
        val size: Long,
        val map: Map<String, JsonElement>,
    )

    @Volatile
    private var cachedFile: CachedAuthFile? = null

    private suspend fun providerMutex(providerId: String): Mutex = providerLocksMutex.withLock {
        providerLocks.getOrPut(providerId) { Mutex() }
    }

    override fun readSyncOrNull(providerId: String): Credential? {
        val raw = readRawMap()
        val elem = raw[providerId] ?: return null
        return runCatching { PiAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
    }

    override suspend fun read(providerId: String): Credential? = fileMutex.withLock {
        val raw = readRawMap()
        val elem = raw[providerId] ?: return@withLock null
        runCatching { PiAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
    }

    override suspend fun list(): List<CredentialInfo> = fileMutex.withLock {
        readRawMap().entries.mapNotNull { (id, elem) ->
            val cred = runCatching { PiAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
                ?: return@mapNotNull null
            CredentialInfo(
                providerId = id,
                type = when (cred) {
                    is ApiKeyCredential -> AuthType.API_KEY
                    is OAuthCredential -> AuthType.OAUTH
                },
            )
        }
    }

    override suspend fun modify(providerId: String, fn: suspend (Credential?) -> Credential?): Credential? =
        providerMutex(providerId).withLock {
            val current = fileMutex.withLock {
                readRawMap()[providerId]?.let {
                    runCatching { PiAiJson.decodeFromJsonElement(Credential.serializer(), it) }.getOrNull()
                }
            }
            val next = fn(current)
            if (next != null) {
                fileMutex.withLock {
                    val raw = readRawMap().toMutableMap()
                    raw[providerId] = PiAiJson.encodeToJsonElement(Credential.serializer(), next)
                    writeRawMap(raw)
                }
                next
            } else {
                current
            }
        }

    override suspend fun delete(providerId: String) {
        fileMutex.withLock {
            val raw = readRawMap().toMutableMap()
            if (raw.remove(providerId) != null) {
                writeRawMap(raw)
            }
        }
    }

    private fun readRawMap(): Map<String, JsonElement> {
        val stamp = nativeFileStatStamp(authPath)
        if (stamp == null) {
            cachedFile = null
            return emptyMap()
        }
        val cached = cachedFile
        if (cached != null && cached.mtimeStamp == stamp.first && cached.size == stamp.second) {
            return cached.map
        }
        val text = readNativeTextOrNull(authPath)
            ?.removePrefix("\uFEFF")
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) {
            cachedFile = null
            return emptyMap()
        }
        val obj = runCatching { PiAiJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return emptyMap()
        cachedFile = CachedAuthFile(stamp.first, stamp.second, obj)
        return obj
    }

    private fun writeRawMap(map: Map<String, JsonElement>) {
        ensureParentDirs(authPath)
        val json = PiAiJson.encodeToString(rawMapSerializer, map) + "\n"
        val bytes = json.encodeToByteArray()
        val tmp = "$authPath.${uuidv7()}.tmp"
        try {
            nativeWriteSecretFile(tmp, bytes)
            if (rename(tmp, authPath) != 0) {
                remove(authPath)
                if (rename(tmp, authPath) != 0) {
                    nativeWriteSecretFile(authPath, bytes)
                    remove(tmp)
                }
            }
        } catch (t: Throwable) {
            remove(tmp)
            throw t
        }
        val stamp = nativeFileStatStamp(authPath)
        cachedFile = stamp?.let { CachedAuthFile(it.first, it.second, LinkedHashMap(map)) }
    }
}

private fun joinNativePath(base: String, vararg parts: String): String {
    val sep = nativePathSeparator
    val sb = StringBuilder(base.trimEnd('/', '\\'))
    for (p in parts) {
        if (sb.isNotEmpty()) sb.append(sep)
        sb.append(p.trim('/', '\\'))
    }
    return sb.toString()
}

private fun expandNativeHome(path: String): String = when {
    path == "~" -> nativeHomeDir()
    path.startsWith("~/") || path.startsWith("~\\") ->
        joinNativePath(nativeHomeDir(), path.substring(2))
    else -> path
}

private fun ensureParentDirs(filePath: String) {
    val norm = filePath.replace('\\', '/')
    val lastSlash = norm.lastIndexOf('/')
    if (lastSlash <= 0) return
    val parentDir = norm.substring(0, lastSlash)
    val segments = parentDir.split('/').filter { it.isNotEmpty() }
    var current = if (norm.startsWith("/")) "/" else ""
    for (seg in segments) {
        current = when {
            current.isEmpty() -> seg
            current == "/" -> "/$seg"
            else -> "$current/$seg"
        }
        // Skip Windows drive root like "C:"
        if (current.length == 2 && current[1] == ':') continue
        nativeMkdir(current)
    }
}

private fun readNativeTextOrNull(path: String): String? {
    val fp = fopen(path, "rb") ?: return null
    return try {
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        val buf = ByteArray(4096)
        buf.usePinned { pinned ->
            while (true) {
                val n = fread(pinned.addressOf(0), 1u, buf.size.convert(), fp).toInt()
                if (n <= 0) break
                chunks += buf.copyOf(n)
                total += n
            }
        }
        val combined = ByteArray(total)
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(combined, pos)
            pos += chunk.size
        }
        combined.decodeToString()
    } finally {
        fclose(fp)
    }
}

private fun writeNativeText(path: String, text: String) {
    val bytes = text.encodeToByteArray()
    val fp = fopen(path, "wb") ?: throw IllegalStateException("Cannot open file for writing: $path")
    try {
        if (bytes.isNotEmpty()) {
            bytes.usePinned { pinned ->
                fwrite(pinned.addressOf(0), 1u, bytes.size.convert(), fp)
            }
        }
    } finally {
        fclose(fp)
    }
}
