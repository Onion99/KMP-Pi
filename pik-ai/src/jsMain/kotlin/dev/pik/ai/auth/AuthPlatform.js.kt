package dev.pik.ai.auth

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.sha256PureKotlin
import dev.pik.ai.util.uuidv7
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import org.khronos.webgl.set
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val browserDefaultCredentialStore: CredentialStore by lazy { InMemoryCredentialStore() }

private fun isNodeRuntime(): Boolean =
    js("typeof process !== 'undefined' && process != null && process.versions != null && process.versions.node != null")
        .unsafeCast<Boolean>()

private fun nodeRequire(moduleName: String): dynamic {
    val req: dynamic = js("(typeof require === 'function') ? require : null")
    if (req != null) return req(moduleName)
    return null
}

public actual fun sha256(bytes: ByteArray): ByteArray = sha256PureKotlin(bytes)

public actual fun secureRandomBytes(size: Int): ByteArray {
    if (size <= 0) return ByteArray(0)
    val webCrypto: dynamic = js("(typeof globalThis !== 'undefined' && globalThis.crypto && typeof globalThis.crypto.getRandomValues === 'function') ? globalThis.crypto : null")
    if (webCrypto != null) {
        val out = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val chunk = minOf(65_536, size - offset)
            val arr = Uint8Array(chunk)
            webCrypto.getRandomValues(arr)
            for (i in 0 until chunk) {
                out[offset + i] = arr[i]
            }
            offset += chunk
        }
        return out
    }
    if (isNodeRuntime()) {
        val crypto = nodeRequire("crypto")
        if (crypto != null) {
            val buf: dynamic = crypto.randomBytes(size)
            return ByteArray(size) { i -> (buf[i] as Int).toByte() }
        }
    }
    throw IllegalStateException("Cryptographically secure random generator unavailable (WebCrypto and Node crypto are unavailable)")
}

private suspend fun awaitJsPromise(promise: dynamic): dynamic = suspendCancellableCoroutine { cont ->
    promise.then(
        { value: dynamic ->
            if (cont.isActive) cont.resume(value)
        },
        { err: dynamic ->
            if (cont.isActive) {
                val ex = err as? Throwable ?: IllegalStateException(err?.message?.toString() ?: err.toString())
                cont.resumeWithException(ex)
            }
        },
    )
}

private fun getWebCryptoSubtle(): dynamic =
    js("(typeof globalThis !== 'undefined' && globalThis.crypto && globalThis.crypto.subtle) ? globalThis.crypto.subtle : null")

public actual suspend fun generateEcP256Jwk(): EcPrivateJwk {
    val subtle = getWebCryptoSubtle()
    if (subtle != null) {
        val pair = awaitJsPromise(
            subtle.generateKey(js("{ name: 'ECDSA', namedCurve: 'P-256' }"), true, js("['sign']")),
        )
        val exported = awaitJsPromise(subtle.exportKey("jwk", pair.privateKey))
        val kty = exported?.kty as? String
        val crv = exported?.crv as? String
        val x = exported?.x as? String
        val y = exported?.y as? String
        val d = exported?.d as? String
        if (!kty.isNullOrBlank() && !crv.isNullOrBlank() && !x.isNullOrBlank() && !y.isNullOrBlank() && !d.isNullOrBlank()) {
            return EcPrivateJwk(kty = kty, crv = crv, x = x, y = y, d = d)
        }
        throw IllegalStateException("Failed to export DPoP key")
    }
    return PureP256Ecdsa.generateKeyPair(::secureRandomBytes)
}

public actual suspend fun signEs256Raw(key: EcPrivateJwk, data: ByteArray): ByteArray {
    require(key.kty == "EC" && key.crv == "P-256") {
        "Unsupported DPoP JWK key type: kty=${key.kty}, crv=${key.crv}"
    }
    val subtle = getWebCryptoSubtle()
    if (subtle != null) {
        val jwkObj: dynamic = js("({})")
        jwkObj.kty = key.kty
        jwkObj.crv = key.crv
        jwkObj.x = key.x
        jwkObj.y = key.y
        jwkObj.d = key.d
        val signingKey = awaitJsPromise(
            subtle.importKey("jwk", jwkObj, js("{ name: 'ECDSA', namedCurve: 'P-256' }"), false, js("['sign']")),
        )
        val input = Uint8Array(data.size)
        for (i in data.indices) input[i] = data[i]
        val sigBuf = awaitJsPromise(
            subtle.sign(js("{ name: 'ECDSA', hash: 'SHA-256' }"), signingKey, input),
        )
        val sigBytes = Uint8Array(sigBuf.unsafeCast<ArrayBuffer>())
        return ByteArray(sigBytes.length) { i -> sigBytes[i] }
    }
    return PureP256Ecdsa.signRaw(key, data)
}

public actual fun localFileExists(path: String): Boolean {
    if (!isNodeRuntime()) return false
    val fs = nodeRequire("fs") ?: return false
    return runCatching {
        val expanded = expandNodeHome(path)
        fs.existsSync(expanded) == true && fs.statSync(expanded).isFile() == true
    }.getOrDefault(false)
}

public actual fun defaultCredentialStore(agentDir: String?): CredentialStore {
    if (!isNodeRuntime()) return browserDefaultCredentialStore
    val pathMod = nodeRequire("path") ?: return browserDefaultCredentialStore
    val dir = resolveExplicitOrEnvAgentDir(agentDir)?.let(::expandNodeHome)
        ?: pathMod.join(nodeHomeDir(), ".pik", "agent").toString()
    val authPath = pathMod.join(dir, "auth.json").toString()
    return NodeFileCredentialStore(authPath)
}

public actual fun defaultDeviceId(agentDir: String?): String {
    if (!isNodeRuntime()) return uuidv7()
    val fs = nodeRequire("fs") ?: return uuidv7()
    val pathMod = nodeRequire("path") ?: return uuidv7()
    val dir = resolveExplicitOrEnvAgentDir(agentDir)?.let(::expandNodeHome)
        ?: pathMod.join(nodeHomeDir(), ".pik", "agent").toString()
    val file = pathMod.join(dir, "device-id").toString()
    val existing = runCatching {
        if (fs.existsSync(file) == true) fs.readFileSync(file, "utf8").toString().trim() else null
    }.getOrNull()
    if (!existing.isNullOrBlank()) return existing
    val generated = uuidv7()
    runCatching {
        fs.mkdirSync(dir, js("{ recursive: true }"))
        fs.writeFileSync(file, generated + "\n", "utf8")
    }
    return generated
}

public actual fun openBrowserUrl(url: String): Boolean {
    if (!isSafeBrowserUrl(url)) return false
    val win: dynamic = js("(typeof window !== 'undefined' && typeof window.open === 'function') ? window : null")
    if (win != null) {
        return runCatching {
            win.open(url.trim(), "_blank", "noopener,noreferrer")
            true
        }.getOrDefault(false)
    }
    return false
}

public actual suspend fun startOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle {
    if (!isNodeRuntime()) {
        throw UnsupportedOperationException(
            "Local OAuth callback server is not available in browser JS; complete redirect manually.",
        )
    }
    requireLoopbackOAuthHost(host)
    requireValidOAuthPort(port)
    val bindHost = normalizeOAuthBindHost(host)
    val http = nodeRequire("http")
        ?: throw UnsupportedOperationException("Node http module unavailable")
    val result = CompletableDeferred<Map<String, String>>()
    val listeningPort = CompletableDeferred<Int>()
    val normalizedPath = if (path.startsWith("/")) path else "/$path"

    val server: dynamic = http.createServer { req: dynamic, res: dynamic ->
        runCatching {
            val method = (req.method ?: "").toString()
            val rawUrl = (req.url ?: "/").toString()
            val reqPath = rawUrl.substringBefore('?')
            val rawQuery = if ('?' in rawUrl) rawUrl.substringAfter('?') else null

            fun sendHtml(status: Int, html: String, onFinished: (() -> Unit)? = null) {
                res.writeHead(
                    status,
                    js("{ 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff', 'Content-Security-Policy': \"default-src 'none'; style-src 'unsafe-inline'\", 'Connection': 'close' }"),
                )
                if (onFinished != null) {
                    res.end(html, onFinished)
                } else {
                    res.end(html)
                }
            }

            if (reqPath != normalizedPath) {
                sendHtml(404, renderOAuthCallbackHtml("Not found", "Unknown callback path."))
                return@runCatching
            }
            if (!method.equals("GET", ignoreCase = true)) {
                sendHtml(405, renderOAuthCallbackHtml("Authentication failed", "Method not allowed."))
                return@runCatching
            }
            val query = parseOAuthQueryParams(rawQuery)
            // Always validate CSRF state BEFORE trusting callback error parameters.
            if (expectedState != null && !constantTimeEquals(expectedState, query["state"])) {
                sendHtml(400, renderOAuthCallbackHtml("Authentication failed", "OAuth state mismatch."))
                return@runCatching
            }
            val err = query["error"]
            if (!err.isNullOrBlank()) {
                val desc = sanitizeOAuthErrorText(query["error_description"] ?: err).ifEmpty { "authorization_error" }
                sendHtml(400, renderOAuthCallbackHtml("Authentication failed", "$providerName authorization failed: $desc")) {
                    result.completeExceptionally(IllegalStateException("$providerName authorization failed: $desc"))
                }
                return@runCatching
            }
            if (query["code"].isNullOrBlank()) {
                sendHtml(400, renderOAuthCallbackHtml("Authentication failed", "Missing authorization code."))
                return@runCatching
            }
            sendHtml(
                200,
                renderOAuthCallbackHtml(
                    "Authentication successful",
                    "Signed in to $providerName. You may now close this window and return to Pi.",
                ),
            ) {
                result.complete(query)
            }
        }
    }

    server.on("error") { err: dynamic ->
        val ex = IllegalStateException("OAuth callback server error: ${err?.message ?: err}")
        if (!listeningPort.isCompleted) {
            listeningPort.completeExceptionally(ex)
        }
        if (!result.isCompleted) {
            result.completeExceptionally(ex)
        }
    }
    server.once("listening") {
        val addr = server.address()
        val bound = if (addr != null && addr.port != null) (addr.port as Number).toInt() else port
        listeningPort.complete(bound)
    }
    server.listen(port, bindHost)

    val boundPort = try {
        listeningPort.await()
    } catch (t: Throwable) {
        runCatching { server.close() }
        throw t
    }
    val uri = "http://${formatLoopbackUriHost(host)}:$boundPort$normalizedPath"

    return object : OAuthCallbackHandle {
        override val redirectUri: String = uri

        override suspend fun awaitCallback(): Map<String, String> = result.await()

        override fun close() {
            result.cancel()
            runCatching {
                if (js("typeof server.closeAllConnections === 'function'").unsafeCast<Boolean>()) {
                    server.closeAllConnections()
                }
            }
            runCatching { server.close() }
        }
    }
}

public class NodeFileCredentialStore(
    public val authPath: String,
) : CredentialStore {
    private val fileMutex = Mutex()
    private val providerLocksMutex = Mutex()
    private val providerLocks = LinkedHashMap<String, Mutex>()
    private val rawMapSerializer = MapSerializer(String.serializer(), JsonElement.serializer())

    private data class CachedAuthFile(
        val mtimeMs: Double,
        val size: Double,
        val map: Map<String, JsonElement>,
    )

    private var cachedFile: CachedAuthFile? = null

    private suspend fun providerMutex(providerId: String): Mutex = providerLocksMutex.withLock {
        providerLocks.getOrPut(providerId) { Mutex() }
    }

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
        val fs = nodeRequire("fs") ?: return emptyMap()
        val stat: dynamic = runCatching { fs.statSync(authPath) }.getOrNull()
        if (stat == null || stat == undefined) {
            cachedFile = null
            return emptyMap()
        }
        val mtimeMs = (stat.mtimeMs as? Number)?.toDouble() ?: -1.0
        val size = (stat.size as? Number)?.toDouble() ?: -1.0
        val cached = cachedFile
        if (cached != null && mtimeMs >= 0.0 && size >= 0.0 && cached.mtimeMs == mtimeMs && cached.size == size) {
            return cached.map
        }
        val text = try {
            fs.readFileSync(authPath, "utf8").toString().removePrefix("\uFEFF").trim()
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
            if (strict) throw IllegalStateException("Refusing to overwrite malformed credentials file: $authPath")
            return emptyMap()
        }
        if (mtimeMs >= 0.0 && size >= 0.0) {
            cachedFile = CachedAuthFile(mtimeMs, size, obj)
        }
        return obj
    }

    private fun writeRawMap(map: Map<String, JsonElement>) {
        val fs = nodeRequire("fs") ?: return
        val pathMod = nodeRequire("path") ?: return
        val parent = pathMod.dirname(authPath).toString()
        fs.mkdirSync(parent, js("{ recursive: true, mode: 0o700 }"))
        val json = PikAiJson.encodeToString(rawMapSerializer, map) + "\n"
        val tmp = "$authPath.${base64UrlNoPadding(secureRandomBytes(12))}.tmp"
        try {
            // Atomic exclusive create with 0600 permissions before writing secret contents.
            fs.writeFileSync(tmp, json, js("{ encoding: 'utf8', mode: 0o600, flag: 'wx' }"))
            fs.renameSync(tmp, authPath)
        } catch (t: Throwable) {
            runCatching { fs.unlinkSync(tmp) }
            throw t
        }
        val stat: dynamic = runCatching { fs.statSync(authPath) }.getOrNull()
        val mtimeMs = (stat?.mtimeMs as? Number)?.toDouble() ?: -1.0
        val size = (stat?.size as? Number)?.toDouble() ?: -1.0
        cachedFile = if (mtimeMs >= 0.0 && size >= 0.0) CachedAuthFile(mtimeMs, size, LinkedHashMap(map)) else null
    }
}

private fun nodeHomeDir(): String {
    val osMod = nodeRequire("os") ?: return "."
    return runCatching { osMod.homedir().toString() }.getOrDefault(".")
}

private fun expandNodeHome(path: String): String {
    val home = nodeHomeDir()
    val pathMod = nodeRequire("path")
    return when {
        path == "~" -> home
        path.startsWith("~/") || path.startsWith("~\\") ->
            if (pathMod != null) pathMod.join(home, path.substring(2)).toString() else "$home/${path.substring(2)}"
        else -> path
    }
}
