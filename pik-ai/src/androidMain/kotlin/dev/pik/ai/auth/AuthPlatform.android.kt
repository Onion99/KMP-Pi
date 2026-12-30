package dev.pik.ai.auth

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.uuidv7
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.util.concurrent.Executors
import kotlin.concurrent.Volatile
import kotlin.concurrent.thread

/**
 * Optional host hooks for Android apps to provide app-private storage root and browser/Custom Tabs launching.
 */
public object AndroidAuthHooks {
    public var defaultAgentDirProvider: (() -> String)? = null
    public var browserUrlOpener: ((String) -> Boolean)? = null
}

private val androidSecureRandom = SecureRandom()

public actual fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

public actual fun secureRandomBytes(size: Int): ByteArray =
    ByteArray(size).also(androidSecureRandom::nextBytes)

private val androidP256EcSpec: ECParameterSpec by lazy {
    AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)
}

public actual suspend fun generateEcP256Jwk(): EcPrivateJwk {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec("secp256r1"), androidSecureRandom)
    val pair = kpg.generateKeyPair()
    val pub = pair.public as ECPublicKey
    val priv = pair.private as ECPrivateKey
    return EcPrivateJwk(
        kty = "EC",
        crv = "P-256",
        x = base64UrlNoPadding(androidBigIntToUnsignedFixed32(pub.w.affineX)),
        y = base64UrlNoPadding(androidBigIntToUnsignedFixed32(pub.w.affineY)),
        d = base64UrlNoPadding(androidBigIntToUnsignedFixed32(priv.s)),
    )
}

public actual suspend fun signEs256Raw(key: EcPrivateJwk, data: ByteArray): ByteArray {
    require(key.kty == "EC" && key.crv == "P-256") {
        "Unsupported DPoP JWK key type: kty=${key.kty}, crv=${key.crv}"
    }
    val dBytes = decodeBase64UrlFixed(key.d, 32)
    val privKey = KeyFactory.getInstance("EC").generatePrivate(
        ECPrivateKeySpec(BigInteger(1, dBytes), androidP256EcSpec),
    )
    val sig = Signature.getInstance("SHA256withECDSA")
    sig.initSign(privKey, androidSecureRandom)
    sig.update(data)
    return ecdsaDerToRaw64(sig.sign())
}

private fun androidBigIntToUnsignedFixed32(value: BigInteger): ByteArray {
    val raw = value.toByteArray()
    var start = 0
    while (start < raw.size - 1 && raw[start] == 0.toByte()) start++
    val len = raw.size - start
    require(len <= 32) { "P-256 coordinate exceeds 32 bytes" }
    val out = ByteArray(32)
    raw.copyInto(out, 32 - len, start, raw.size)
    return out
}

public actual fun localFileExists(path: String): Boolean {
    val file = File(expandAndroidHome(path))
    return runCatching { file.isFile }.getOrDefault(false)
}

public actual fun defaultCredentialStore(agentDir: String?): CredentialStore {
    val dir = resolveExplicitOrEnvAgentDir(agentDir)?.let(::expandAndroidHome) ?: resolveAndroidAgentDir()
    return AndroidFileCredentialStore(File(dir, "auth.json"))
}

public actual fun defaultDeviceId(agentDir: String?): String {
    val dir = resolveExplicitOrEnvAgentDir(agentDir)?.let(::expandAndroidHome) ?: resolveAndroidAgentDir()
    val file = File(dir, "device-id")
    if (file.isFile) {
        val existing = runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
        if (!existing.isNullOrBlank()) return existing
    }
    val generated = uuidv7()
    runCatching {
        file.parentFile?.mkdirs()
        file.writeText(generated + "\n", StandardCharsets.UTF_8)
    }
    return generated
}

public actual fun openBrowserUrl(url: String): Boolean {
    if (!isSafeBrowserUrl(url)) return false
    return runCatching { AndroidAuthHooks.browserUrlOpener?.invoke(url.trim()) == true }.getOrDefault(false)
}

/**
 * API 24+ compatible file-backed [CredentialStore] using `java.io.File` (no Java 11 NIO dependency).
 */
public class AndroidFileCredentialStore(
    public val authFile: File,
) : CredentialStore {
    private val fileMutex = Mutex()
    private val providerLocksMutex = Mutex()
    private val providerLocks = LinkedHashMap<String, Mutex>()
    private val rawMapSerializer = MapSerializer(String.serializer(), JsonElement.serializer())

    private suspend fun providerMutex(providerId: String): Mutex = providerLocksMutex.withLock {
        providerLocks.getOrPut(providerId) { Mutex() }
    }

    private data class CachedAuthFile(
        val mtimeMs: Long,
        val size: Long,
        val map: Map<String, JsonElement>,
    )

    @Volatile
    private var cachedFile: CachedAuthFile? = null

    override fun readSyncOrNull(providerId: String): Credential? {
        val raw = readRawMap()
        val elem = raw[providerId] ?: return null
        return runCatching { PikAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
    }

    override suspend fun read(providerId: String): Credential? = fileMutex.withLock {
        val raw = readRawMap()
        val elem = raw[providerId] ?: return@withLock null
        runCatching { PikAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
    }

    override suspend fun list(): List<CredentialInfo> = fileMutex.withLock {
        readRawMap().entries.mapNotNull { (id, elem) ->
            val cred = runCatching { PikAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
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
                readRawMap(strict = true)[providerId]?.let {
                    runCatching { PikAiJson.decodeFromJsonElement(Credential.serializer(), it) }.getOrNull()
                }
            }
            val next = fn(current)
            if (next != null) {
                fileMutex.withLock {
                    val raw = readRawMap(strict = true).toMutableMap()
                    raw[providerId] = PikAiJson.encodeToJsonElement(Credential.serializer(), next)
                    writeRawMap(raw)
                }
                next
            } else {
                current
            }
        }

    override suspend fun delete(providerId: String) {
        providerMutex(providerId).withLock {
            fileMutex.withLock {
                val raw = readRawMap(strict = true).toMutableMap()
                if (raw.remove(providerId) != null) {
                    writeRawMap(raw)
                }
            }
        }
    }

    private fun readRawMap(strict: Boolean = false): Map<String, JsonElement> {
        if (!authFile.isFile) {
            cachedFile = null
            return emptyMap()
        }
        val mtime = authFile.lastModified()
        val size = authFile.length()
        val cached = cachedFile
        if (cached != null && mtime > 0L && cached.mtimeMs == mtime && cached.size == size) {
            return cached.map
        }
        val text = try {
            authFile.readText(StandardCharsets.UTF_8).removePrefix("\uFEFF").trim()
        } catch (t: Throwable) {
            if (strict) throw IllegalStateException("Failed to read credentials file $authFile: ${t.message}", t)
            return emptyMap()
        }
        if (text.isEmpty()) {
            cachedFile = null
            return emptyMap()
        }
        val obj = runCatching { PikAiJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (obj == null) {
            if (strict) throw IllegalStateException("Refusing to overwrite malformed credentials file: $authFile")
            return emptyMap()
        }
        if (mtime > 0L) {
            cachedFile = CachedAuthFile(mtime, size, obj)
        }
        return obj
    }

    private fun writeRawMap(map: Map<String, JsonElement>) {
        authFile.parentFile?.mkdirs()
        val json = PikAiJson.encodeToString(rawMapSerializer, map) + "\n"
        val tmp = File(authFile.parentFile, "${authFile.name}.${base64UrlNoPadding(secureRandomBytes(12))}.tmp")
        try {
            // Create exclusive temp file and restrict permissions BEFORE writing credentials.
            require(tmp.createNewFile()) { "Failed to create exclusive temporary credential file: $tmp" }
            tmp.setReadable(false, false)
            tmp.setWritable(false, false)
            tmp.setReadable(true, true)
            tmp.setWritable(true, true)
            tmp.writeText(json, StandardCharsets.UTF_8)
            if (!tmp.renameTo(authFile)) {
                authFile.createNewFile()
                authFile.setReadable(false, false)
                authFile.setWritable(false, false)
                authFile.setReadable(true, true)
                authFile.setWritable(true, true)
                authFile.writeText(json, StandardCharsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
        val mtime = authFile.lastModified()
        val size = authFile.length()
        cachedFile = if (mtime > 0L) CachedAuthFile(mtime, size, LinkedHashMap(map)) else null
    }
}

public actual suspend fun startOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle {
    requireLoopbackOAuthHost(host)
    requireValidOAuthPort(port)
    val bindHost = normalizeOAuthBindHost(host)
    val result = CompletableDeferred<Map<String, String>>()
    val bindAddr = InetAddress.getByName(bindHost)
    val serverSocket = ServerSocket(port, 16, bindAddr)
    serverSocket.soTimeout = 1_000
    val boundPort = serverSocket.localPort
    val normalizedPath = if (path.startsWith("/")) path else "/$path"
    val workerPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "pik-android-oauth-worker").apply { isDaemon = true }
    }

    val acceptThread = thread(start = true, isDaemon = true, name = "pik-android-oauth-callback") {
        while (!serverSocket.isClosed && !result.isCompleted) {
            val socket = try {
                serverSocket.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                break
            }
            try {
                workerPool.execute {
                    socket.use { s ->
                        runCatching {
                            s.soTimeout = 5_000
                            val rawReq = readBoundedHttpRequestHeader(s, 16_384) ?: return@runCatching
                            val requestLine = rawReq.substringBefore("\r\n").substringBefore('\n').trim()
                            val parts = requestLine.split(' ')
                            val method = parts.getOrNull(0).orEmpty()
                            val target = parts.getOrNull(1).orEmpty()
                            val reqPath = target.substringBefore('?')
                            val rawQuery = if ('?' in target) target.substringAfter('?') else null

                            if (reqPath != normalizedPath) {
                                writeHttpHtml(s, 404, "Not Found", renderOAuthCallbackHtml("Not found", "Unknown callback path."))
                                return@runCatching
                            }
                            if (!method.equals("GET", ignoreCase = true)) {
                                writeHttpHtml(s, 405, "Method Not Allowed", renderOAuthCallbackHtml("Authentication failed", "Method not allowed."))
                                return@runCatching
                            }
                            val query = parseOAuthQueryParams(rawQuery)
                            // Always validate CSRF state BEFORE trusting callback error parameters.
                            if (expectedState != null && !constantTimeEquals(expectedState, query["state"])) {
                                writeHttpHtml(s, 400, "Bad Request", renderOAuthCallbackHtml("Authentication failed", "OAuth state mismatch."))
                                return@runCatching
                            }
                            val err = query["error"]
                            if (!err.isNullOrBlank()) {
                                val desc = sanitizeOAuthErrorText(query["error_description"] ?: err).ifEmpty { "authorization_error" }
                                writeHttpHtml(s, 400, "Bad Request", renderOAuthCallbackHtml("Authentication failed", "$providerName authorization failed: $desc"))
                                result.completeExceptionally(IllegalStateException("$providerName authorization failed: $desc"))
                                return@runCatching
                            }
                            if (query["code"].isNullOrBlank()) {
                                writeHttpHtml(s, 400, "Bad Request", renderOAuthCallbackHtml("Authentication failed", "Missing authorization code."))
                                return@runCatching
                            }
                            writeHttpHtml(
                                s,
                                200,
                                "OK",
                                renderOAuthCallbackHtml(
                                    "Authentication successful",
                                    "Signed in to $providerName. You may now close this window and return to Pi.",
                                ),
                            )
                            result.complete(query)
                        }
                    }
                }
            } catch (_: Throwable) {
                runCatching { socket.close() }
                break
            }
        }
    }

    val uri = "http://${formatLoopbackUriHost(host)}:$boundPort$normalizedPath"
    return object : OAuthCallbackHandle {
        override val redirectUri: String = uri

        override suspend fun awaitCallback(): Map<String, String> = result.await()

        override fun close() {
            result.cancel()
            runCatching { serverSocket.close() }
            runCatching { acceptThread.interrupt() }
            runCatching { workerPool.shutdownNow() }
        }
    }
}

private fun readBoundedHttpRequestHeader(socket: java.net.Socket, maxBytes: Int): String? {
    val input = socket.getInputStream()
    val buf = ByteArray(maxBytes)
    var total = 0
    while (total < maxBytes) {
        val n = input.read(buf, total, maxBytes - total)
        if (n <= 0) break
        total += n
        if (containsHttpHeaderEnd(buf, total)) break
    }
    return if (total == 0) null else String(buf, 0, total, StandardCharsets.UTF_8)
}

private fun containsHttpHeaderEnd(buf: ByteArray, len: Int): Boolean {
    for (i in 0 until len - 1) {
        if (buf[i] == '\n'.code.toByte() && buf[i + 1] == '\n'.code.toByte()) return true
        if (i + 3 < len &&
            buf[i] == '\r'.code.toByte() &&
            buf[i + 1] == '\n'.code.toByte() &&
            buf[i + 2] == '\r'.code.toByte() &&
            buf[i + 3] == '\n'.code.toByte()
        ) {
            return true
        }
    }
    return false
}

private fun writeHttpHtml(socket: java.net.Socket, code: Int, reason: String, html: String) {
    val body = html.toByteArray(StandardCharsets.UTF_8)
    val header = "HTTP/1.1 $code $reason\r\n" +
        "Content-Type: text/html; charset=utf-8\r\n" +
        "Content-Length: ${body.size}\r\n" +
        "Cache-Control: no-store\r\n" +
        "X-Content-Type-Options: nosniff\r\n" +
        "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'\r\n" +
        "Connection: close\r\n\r\n"
    val out = socket.getOutputStream()
    out.write(header.toByteArray(StandardCharsets.US_ASCII))
    out.write(body)
    out.flush()
}

private fun resolveAndroidAgentDir(): String {
    AndroidAuthHooks.defaultAgentDirProvider?.invoke()?.let { return it }
    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("java.io.tmpdir")?.takeIf { it.isNotBlank() }
        ?: "."
    return File(File(home, ".pik"), "agent").absolutePath
}

private fun expandAndroidHome(path: String): String {
    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() } ?: "."
    return when {
        path == "~" -> home
        path.startsWith("~/") || path.startsWith("~\\") -> home + File.separator + path.substring(2)
        else -> path
    }
}
