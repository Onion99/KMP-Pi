package dev.pik.ai.auth

import com.sun.net.httpserver.HttpServer
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.uuidv7
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import java.awt.Desktop
import java.io.File
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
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

private val secureRandom = SecureRandom()

public actual fun sha256(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

public actual fun secureRandomBytes(size: Int): ByteArray =
    ByteArray(size).also(secureRandom::nextBytes)

private val jvmP256EcSpec: ECParameterSpec by lazy {
    AlgorithmParameters.getInstance("EC").apply {
        init(ECGenParameterSpec("secp256r1"))
    }.getParameterSpec(ECParameterSpec::class.java)
}

public actual suspend fun generateEcP256Jwk(): EcPrivateJwk {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
    val pair = kpg.generateKeyPair()
    val pub = pair.public as ECPublicKey
    val priv = pair.private as ECPrivateKey
    return EcPrivateJwk(
        kty = "EC",
        crv = "P-256",
        x = base64UrlNoPadding(bigIntToUnsignedFixed32(pub.w.affineX)),
        y = base64UrlNoPadding(bigIntToUnsignedFixed32(pub.w.affineY)),
        d = base64UrlNoPadding(bigIntToUnsignedFixed32(priv.s)),
    )
}

public actual suspend fun signEs256Raw(key: EcPrivateJwk, data: ByteArray): ByteArray {
    require(key.kty == "EC" && key.crv == "P-256") {
        "Unsupported DPoP JWK key type: kty=${key.kty}, crv=${key.crv}"
    }
    val dBytes = decodeBase64UrlFixed(key.d, 32)
    val privKey = KeyFactory.getInstance("EC").generatePrivate(
        ECPrivateKeySpec(BigInteger(1, dBytes), jvmP256EcSpec),
    )
    val sig = Signature.getInstance("SHA256withECDSA")
    sig.initSign(privKey, secureRandom)
    sig.update(data)
    return ecdsaDerToRaw64(sig.sign())
}

private fun bigIntToUnsignedFixed32(value: BigInteger): ByteArray {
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
    val expanded = expandHome(path)
    return runCatching { Files.isRegularFile(Paths.get(expanded)) }.getOrDefault(false)
}

public actual fun defaultCredentialStore(agentDir: String?): CredentialStore {
    val dir = resolveExplicitOrEnvAgentDir(agentDir)?.let(::expandHome)
        ?: Paths.get(System.getProperty("user.home") ?: ".", ".pik", "agent").toString()
    val authFile = Paths.get(dir, "auth.json").toAbsolutePath().normalize()
    return FileCredentialStore(authFile)
}

public actual fun defaultDeviceId(agentDir: String?): String {
    val dir = resolveExplicitOrEnvAgentDir(agentDir)?.let(::expandHome)
        ?: Paths.get(System.getProperty("user.home") ?: ".", ".pik", "agent").toString()
    val file = Paths.get(dir, "device-id").toAbsolutePath().normalize()
    if (Files.isRegularFile(file)) {
        val existing = runCatching { Files.readString(file, StandardCharsets.UTF_8).trim() }.getOrNull()
        if (!existing.isNullOrBlank()) return existing
    }
    val generated = uuidv7()
    runCatching {
        file.parent?.let { Files.createDirectories(it) }
        Files.writeString(file, generated + "\n", StandardCharsets.UTF_8)
    }
    return generated
}

public actual fun openBrowserUrl(url: String): Boolean {
    val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase()
    if (scheme != "https" && scheme != "http") return false
    return runCatching {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(parsed)
            return true
        }
        val os = System.getProperty("os.name").orEmpty().lowercase()
        val safeUrl = parsed.toASCIIString()
        val cmd = when {
            os.contains("win") -> listOf("rundll32", "url.dll,FileProtocolHandler", safeUrl)
            os.contains("mac") -> listOf("open", safeUrl)
            else -> listOf("xdg-open", safeUrl)
        }
        ProcessBuilder(cmd).start()
        true
    }.getOrDefault(false)
}

/**
 * File-backed [CredentialStore] persisting `~/.pik/agent/auth.json` in exact TS Pi format,
 * preserving unknown provider entries and serializing per-provider read-modify-write operations.
 */
public class FileCredentialStore(
    public val authPath: Path,
) : CredentialStore {
    private val fileMutex = Mutex()
    private val providerLocksMutex = Mutex()
    private val providerLocks = LinkedHashMap<String, Mutex>()
    private val rawMapSerializer = MapSerializer(String.serializer(), JsonElement.serializer())

    private suspend fun providerMutex(providerId: String): Mutex = providerLocksMutex.withLock {
        providerLocks.getOrPut(providerId) { Mutex() }
    }

    private data class CachedAuthFile(
        val mtimeNanos: Long,
        val size: Long,
        val map: Map<String, JsonElement>,
        val decoded: Map<String, Credential>,
    )

    @Volatile
    private var cachedFile: CachedAuthFile? = null

    private fun decodeAll(map: Map<String, JsonElement>): Map<String, Credential> {
        if (map.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Credential>(map.size)
        for ((id, elem) in map) {
            runCatching { PikAiJson.decodeFromJsonElement(Credential.serializer(), elem) }
                .getOrNull()
                ?.let { out[id] = it }
        }
        return out
    }

    private fun readFileAttrs(): Pair<Long, Long>? = runCatching {
        val attrs = Files.readAttributes(authPath, BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) return@runCatching null
        val instant = attrs.lastModifiedTime().toInstant()
        (instant.epochSecond * 1_000_000_000L + instant.nano) to attrs.size()
    }.getOrNull()

    override fun readSyncOrNull(providerId: String): Credential? {
        val attrs = readFileAttrs()
        if (attrs == null) {
            cachedFile = null
            return null
        }
        val cached = cachedFile
        if (cached != null && cached.mtimeNanos == attrs.first && cached.size == attrs.second) {
            return cached.decoded[providerId]
        }
        val raw = readRawMap(strict = false, prefetchedAttrs = attrs)
        val refreshed = cachedFile
        if (refreshed != null && refreshed.mtimeNanos == attrs.first && refreshed.size == attrs.second) {
            return refreshed.decoded[providerId]
        }
        val elem = raw[providerId] ?: return null
        return runCatching { PikAiJson.decodeFromJsonElement(Credential.serializer(), elem) }.getOrNull()
    }

    override suspend fun read(providerId: String): Credential? = fileMutex.withLock {
        readSyncOrNull(providerId)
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
            // Only hold fileMutex around brief disk reads/writes, never across network OAuth refreshes inside `fn`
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

    private fun readRawMap(strict: Boolean = false, prefetchedAttrs: Pair<Long, Long>? = null): Map<String, JsonElement> {
        val attrs = prefetchedAttrs ?: readFileAttrs()
        if (attrs == null) {
            cachedFile = null
            return emptyMap()
        }
        val mtime = attrs.first
        val size = attrs.second
        val cached = cachedFile
        if (cached != null && mtime >= 0L && size >= 0L && cached.mtimeNanos == mtime && cached.size == size) {
            return cached.map
        }
        val text = try {
            Files.readString(authPath, StandardCharsets.UTF_8).removePrefix("\uFEFF").trim()
        } catch (t: Throwable) {
            if (strict) throw IllegalStateException("Failed to read credentials file $authPath: ${t.message}", t)
            return emptyMap()
        }
        if (text.isEmpty()) {
            cachedFile = null
            return emptyMap()
        }
        val obj = runCatching { PikAiJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (obj == null) {
            if (strict) {
                throw IllegalStateException("Refusing to overwrite malformed credentials file: $authPath")
            }
            return emptyMap()
        }
        if (mtime >= 0L && size >= 0L) {
            cachedFile = CachedAuthFile(mtime, size, obj, decodeAll(obj))
        }
        return obj
    }

    private fun writeRawMap(map: Map<String, JsonElement>) {
        authPath.parent?.let { Files.createDirectories(it) }
        val json = PikAiJson.encodeToString(rawMapSerializer, map) + "\n"
        val tmp = authPath.resolveSibling("${authPath.fileName}.${uuidv7()}.tmp")
        try {
            // Create the temp file with owner-only permissions (0600) BEFORE writing secrets (no TOCTOU window).
            try {
                val attrs = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
                Files.createFile(tmp, attrs)
            } catch (_: UnsupportedOperationException) {
                Files.createFile(tmp)
            }
            Files.writeString(
                tmp,
                json,
                StandardCharsets.UTF_8,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            )
            try {
                Files.move(tmp, authPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                Files.move(tmp, authPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
        val attrs = readFileAttrs()
        cachedFile = if (attrs != null) {
            val copy = LinkedHashMap(map)
            CachedAuthFile(attrs.first, attrs.second, copy, decodeAll(copy))
        } else {
            null
        }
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
    val normalizedPath = if (path.startsWith("/")) path else "/$path"
    val result = CompletableDeferred<Map<String, String>>()
    val executor = Executors.newFixedThreadPool(4) { r -> Thread(r, "pik-oauth-callback").apply { isDaemon = true } }
    val servers = mutableListOf<HttpServer>()

    fun attachContext(server: HttpServer) {
        server.executor = executor
        server.createContext(normalizedPath) { exchange ->
            try {
                if (exchange.requestURI.path != normalizedPath) {
                    sendHtml(exchange, 404, renderOAuthHtml("Not found", "Unknown callback path."))
                    return@createContext
                }
                if (!exchange.requestMethod.equals("GET", ignoreCase = true)) {
                    sendHtml(exchange, 405, renderOAuthHtml("Authentication failed", "Method not allowed."))
                    return@createContext
                }
                val query = parseOAuthQueryParams(exchange.requestURI.rawQuery)
                // Always verify CSRF state BEFORE trusting callback error parameters (RFC 6749 §4.1.2.1).
                if (expectedState != null) {
                    val actualState = query["state"]
                    val stateMatches = actualState != null && MessageDigest.isEqual(
                        expectedState.toByteArray(StandardCharsets.UTF_8),
                        actualState.toByteArray(StandardCharsets.UTF_8),
                    )
                    if (!stateMatches) {
                        sendHtml(exchange, 400, renderOAuthHtml("Authentication failed", "OAuth state mismatch."))
                        return@createContext
                    }
                }
                val err = query["error"]
                if (!err.isNullOrBlank()) {
                    val desc = sanitizeOAuthErrorText(query["error_description"] ?: err).ifEmpty { "authorization_error" }
                    sendHtml(exchange, 400, renderOAuthHtml("Authentication failed", "$providerName authorization failed: $desc"))
                    result.completeExceptionally(IllegalStateException("$providerName authorization failed: $desc"))
                    return@createContext
                }
                if (query["code"].isNullOrBlank()) {
                    sendHtml(exchange, 400, renderOAuthHtml("Authentication failed", "Missing authorization code."))
                    return@createContext
                }
                sendHtml(
                    exchange,
                    200,
                    renderOAuthHtml(
                        "Authentication successful",
                        "Signed in to $providerName. You may now close this window and return to Pi.",
                    ),
                )
                result.complete(query)
            } catch (t: Throwable) {
                // Never fail the pending OAuth login on malformed unauthenticated HTTP requests.
                runCatching { sendHtml(exchange, 400, renderOAuthHtml("Authentication failed", "Malformed callback request.")) }
            }
        }
    }

    val primary = HttpServer.create(InetSocketAddress(bindHost, port), 0)
    attachContext(primary)
    primary.start()
    servers += primary
    val boundPort = primary.address.port

    // On Windows/macOS, `localhost` often resolves to IPv6 `::1` first. Best-effort bind `::1` as well.
    if (bindHost == "127.0.0.1" || bindHost.equals("localhost", ignoreCase = true)) {
        runCatching {
            val ipv6 = HttpServer.create(InetSocketAddress("::1", boundPort), 0)
            attachContext(ipv6)
            ipv6.start()
            servers += ipv6
        }
    }

    val uri = "http://${formatLoopbackUriHost(host)}:$boundPort$normalizedPath"

    return object : OAuthCallbackHandle {
        override val redirectUri: String = uri

        override suspend fun awaitCallback(): Map<String, String> = result.await()

        override fun close() {
            result.cancel()
            for (srv in servers) {
                runCatching { srv.stop(0) }
            }
            runCatching { executor.shutdownNow() }
        }
    }
}

private fun sendHtml(exchange: com.sun.net.httpserver.HttpExchange, status: Int, html: String) {
    val bytes = html.toByteArray(StandardCharsets.UTF_8)
    exchange.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
    exchange.responseHeaders.set("Cache-Control", "no-store")
    exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
    exchange.responseHeaders.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'")
    exchange.responseHeaders.set("Connection", "close")
    exchange.sendResponseHeaders(status, bytes.size.toLong())
    exchange.responseBody.use { it.write(bytes) }
}

internal fun renderOAuthHtml(title: String, message: String): String =
    renderOAuthCallbackHtml(title, message)

private fun expandHome(path: String): String = when {
    path == "~" -> System.getProperty("user.home") ?: "."
    path.startsWith("~/") || path.startsWith("~\\") ->
        (System.getProperty("user.home") ?: ".") + File.separator + path.substring(2)
    else -> path
}
