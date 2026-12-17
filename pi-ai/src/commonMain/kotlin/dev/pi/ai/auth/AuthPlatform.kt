package dev.pi.ai.auth

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Platform cryptographic SHA-256 digest. */
public expect fun sha256(bytes: ByteArray): ByteArray

/** Platform cryptographically secure random bytes. */
public expect fun secureRandomBytes(size: Int): ByteArray

/** Platform loopback OAuth HTTP callback server abstraction (JVM implements via JDK HttpServer). */
public interface OAuthCallbackHandle {
    public val redirectUri: String
    public suspend fun awaitCallback(): Map<String, String>
    public fun close()
}

/**
 * Starts a local loopback HTTP callback server on [host]:[port][path], or throws if unsupported/in-use.
 */
public expect suspend fun startOAuthCallbackServer(
    providerName: String,
    host: String,
    port: Int,
    path: String,
    expectedState: String?,
): OAuthCallbackHandle

/** Best-effort check if a local file exists (supports `~` expansion on JVM). */
public expect fun localFileExists(path: String): Boolean

/** Default file-backed [CredentialStore] (`~/.pi/agent/auth.json` on JVM). */
public expect fun defaultCredentialStore(agentDir: String? = null): CredentialStore

/** Returns a stable persisted UUID device ID for this installation (`~/.pi/agent/device-id` on JVM). */
public expect fun defaultDeviceId(agentDir: String? = null): String

/** Best-effort open URL in the system browser. Returns true if launched. */
public expect fun openBrowserUrl(url: String): Boolean

public data class PkcePair(
    val verifier: String,
    val challenge: String,
)

@OptIn(ExperimentalEncodingApi::class)
public fun base64UrlNoPadding(bytes: ByteArray): String =
    Base64.UrlSafe.encode(bytes).trimEnd('=')

public fun generatePkce(): PkcePair {
    val verifier = base64UrlNoPadding(secureRandomBytes(32))
    val challenge = base64UrlNoPadding(sha256(verifier.encodeToByteArray()))
    return PkcePair(verifier = verifier, challenge = challenge)
}

public fun generateOAuthState(byteLength: Int = 32): String =
    base64UrlNoPadding(secureRandomBytes(byteLength))

public fun generateHexState(byteLength: Int = 16): String {
    val bytes = secureRandomBytes(byteLength)
    val hex = "0123456789abcdef"
    return buildString(byteLength * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(hex[v ushr 4])
            append(hex[v and 0x0F])
        }
    }
}

internal fun escapeOAuthHtml(raw: String): String = buildString(raw.length) {
    for (ch in raw) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}

internal fun requireLoopbackOAuthHost(host: String) {
    val normalizedHost = host.trim().lowercase()
    require(
        normalizedHost == "127.0.0.1" ||
            normalizedHost == "localhost" ||
            normalizedHost == "::1" ||
            normalizedHost == "[::1]",
    ) {
        "OAuth callback server must bind only to a loopback address (got: $host)"
    }
}

public fun constantTimeEquals(expected: String, actual: String?): Boolean {
    if (actual == null) return false
    val a = expected.encodeToByteArray()
    val b = actual.encodeToByteArray()
    val maxLen = maxOf(a.size, b.size)
    var diff = a.size xor b.size
    for (i in 0 until maxLen) {
        val ba = if (i < a.size) a[i].toInt() else 0
        val bb = if (i < b.size) b[i].toInt() else 0
        diff = diff or (ba xor bb)
    }
    return diff == 0
}

internal fun isSafeBrowserUrl(url: String): Boolean {
    val trimmed = url.trim().lowercase()
    return trimmed.startsWith("https://") || trimmed.startsWith("http://")
}

internal fun renderOAuthCallbackHtml(title: String, message: String): String {
    val safeTitle = escapeOAuthHtml(title)
    val safeMessage = escapeOAuthHtml(message)
    return """
<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>$safeTitle</title>
  <style>
    body { margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center;
           background:#09090b; color:#fafafa; font-family:system-ui,sans-serif; text-align:center; padding:24px; }
    main { max-width:520px; }
    p { color:#a1a1aa; line-height:1.6; }
  </style>
</head>
<body><main><h1>$safeTitle</h1><p>$safeMessage</p></main></body>
</html>
""".trimIndent()
}

public fun parseOAuthQueryParams(rawQuery: String?): Map<String, String> {
    if (rawQuery.isNullOrEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in rawQuery.substringBefore('#').split('&')) {
        if (pair.isEmpty()) continue
        val eq = pair.indexOf('=')
        val k = percentDecodeUtf8(if (eq >= 0) pair.substring(0, eq) else pair)
        val v = percentDecodeUtf8(if (eq >= 0) pair.substring(eq + 1) else "")
        out[k] = v
    }
    return out
}

private fun percentDecodeUtf8(s: String): String {
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < s.length) {
        val c = s[i]
        when {
            c == '+' -> {
                bytes.add(' '.code.toByte())
                i++
            }
            c == '%' && i + 2 < s.length -> {
                val hi = s[i + 1].digitToIntOrNull(16)
                val lo = s[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    bytes.add(((hi shl 4) or lo).toByte())
                    i += 3
                } else {
                    bytes.add(c.code.toByte())
                    i++
                }
            }
            else -> {
                for (b in c.toString().encodeToByteArray()) bytes.add(b)
                i++
            }
        }
    }
    return bytes.toByteArray().decodeToString()
}
