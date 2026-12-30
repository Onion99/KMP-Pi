package dev.pik.ai.auth

import dev.pik.ai.util.getEnv
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Environment variable overriding the default `~/.pik/agent` config directory (mirrors TS Pi). */
public const val PIK_CODING_AGENT_DIR_ENV: String = "PIK_CODING_AGENT_DIR"

internal fun resolveExplicitOrEnvAgentDir(
    agentDir: String?,
    envLookup: (String) -> String? = ::getEnv,
): String? =
    agentDir?.trim()?.takeIf { it.isNotEmpty() }
        ?: envLookup(PIK_CODING_AGENT_DIR_ENV)?.trim()?.takeIf { it.isNotEmpty() }

/** Platform cryptographic SHA-256 digest. */
public expect fun sha256(bytes: ByteArray): ByteArray

/** Platform cryptographically secure random bytes. */
public expect fun secureRandomBytes(size: Int): ByteArray

/** Generates a fresh NIST P-256 (ES256) keypair exported as a minimal JWK (`kty`, `crv`, `x`, `y`, `d`). */
public expect suspend fun generateEcP256Jwk(): EcPrivateJwk

/** Signs [data] with ECDSA SHA-256 (ES256) using [key], returning a 64-byte raw IEEE P1363 (`R || S`) signature. */
public expect suspend fun signEs256Raw(key: EcPrivateJwk, data: ByteArray): ByteArray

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

/** Default file-backed [CredentialStore] (`~/.pik/agent/auth.json` on JVM). */
public expect fun defaultCredentialStore(agentDir: String? = null): CredentialStore

/** Returns a stable persisted UUID device ID for this installation (`~/.pik/agent/device-id` on JVM). */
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

internal fun requireValidOAuthPort(port: Int) {
    require(port in 0..65535) {
        "OAuth callback port must be in 0..65535 (got: $port)"
    }
}

internal fun normalizeOAuthBindHost(host: String): String {
    val trimmed = host.trim()
    return if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
}

internal fun formatLoopbackUriHost(host: String): String {
    val bare = normalizeOAuthBindHost(host)
    return if (':' in bare) "[$bare]" else bare
}

private val ANSI_ESCAPE_REGEX = Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\u0007\\u001B]*(?:\\u0007|\u001B\\\\))")

internal fun sanitizeOAuthErrorText(raw: String, maxLen: Int = 512): String {
    val stripped = ANSI_ESCAPE_REGEX.replace(raw, "")
    val sb = StringBuilder(minOf(stripped.length, maxLen))
    for (ch in stripped) {
        if (sb.length >= maxLen) break
        when {
            ch == '\r' || ch == '\n' || ch == '\t' -> {
                if (sb.isNotEmpty() && sb[sb.length - 1] != ' ') sb.append(' ')
            }
            ch.code < 0x20 || ch.code == 0x7F -> continue
            else -> sb.append(ch)
        }
    }
    return sb.toString().trim()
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
    val trimmed = url.trim()
    val lower = trimmed.lowercase()
    if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false
    for (ch in trimmed) {
        val code = ch.code
        if (code <= 0x20 || code == 0x7F || ch == '"' || ch == '\'' || ch == '`') return false
    }
    return true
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
    val end = rawQuery.indexOf('#').let { if (it >= 0) it else rawQuery.length }
    var pos = 0
    while (pos < end) {
        val amp = rawQuery.indexOf('&', pos).let { if (it < 0 || it > end) end else it }
        if (amp > pos) {
            val eq = rawQuery.indexOf('=', pos).let { if (it < 0 || it >= amp) -1 else it }
            val k = percentDecodeUtf8(rawQuery, pos, if (eq >= 0) eq else amp)
            val v = if (eq >= 0) percentDecodeUtf8(rawQuery, eq + 1, amp) else ""
            out[k] = v
        }
        pos = amp + 1
    }
    return out
}

private fun percentDecodeUtf8(s: String, start: Int, end: Int): String {
    var hasEncoded = false
    for (i in start until end) {
        val c = s[i]
        if (c == '%' || c == '+') {
            hasEncoded = true
            break
        }
    }
    if (!hasEncoded) return s.substring(start, end)

    var bytes = ByteArray((end - start).coerceAtLeast(16))
    var len = 0
    fun ensureCap(extra: Int) {
        if (len + extra > bytes.size) {
            bytes = bytes.copyOf(maxOf(bytes.size * 2, len + extra))
        }
    }
    var i = start
    while (i < end) {
        val c = s[i]
        when {
            c == '+' -> {
                ensureCap(1)
                bytes[len++] = ' '.code.toByte()
                i++
            }
            c == '%' && i + 2 < end -> {
                val hi = s[i + 1].digitToIntOrNull(16)
                val lo = s[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    ensureCap(1)
                    bytes[len++] = ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    ensureCap(1)
                    bytes[len++] = '%'.code.toByte()
                    i++
                }
            }
            c.code < 0x80 -> {
                ensureCap(1)
                bytes[len++] = c.code.toByte()
                i++
            }
            else -> {
                val charEnd = if (c.isHighSurrogate() && i + 1 < end && s[i + 1].isLowSurrogate()) i + 2 else i + 1
                val utf8 = s.substring(i, charEnd).encodeToByteArray()
                ensureCap(utf8.size)
                utf8.copyInto(bytes, len)
                len += utf8.size
                i = charEnd
            }
        }
    }
    return bytes.decodeToString(0, len)
}
