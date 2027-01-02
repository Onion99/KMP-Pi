package dev.pik.mcp.oauth

import dev.pik.ai.auth.constantTimeEquals
import dev.pik.ai.auth.generateOAuthState
import dev.pik.ai.auth.generatePkce
import dev.pik.ai.auth.parseOAuthQueryParams
import dev.pik.ai.auth.startOAuthCallbackServer
import dev.pik.ai.model.PikAiJson
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import dev.pik.ai.util.createDefaultHttpClient
import dev.pik.ai.util.currentTimeMillis
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.headers
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

public data class UnauthorizedContext(
    val status: Int,
    val wwwAuthenticate: String?,
    val serverUrl: String,
    val token: String? = null,
)

/**
 * Authentication provider hook for [dev.pik.mcp.transport.StreamableHttpTransport].
 */
public interface McpAuthProvider {
    public suspend fun token(): String?
    public suspend fun onUnauthorized(context: UnauthorizedContext) {}
    public suspend fun settled() {}
}

/**
 * Simple static/dynamic bearer token [McpAuthProvider] (e.g. for `auth: { provider: "..." }` or bearer env vars).
 */
public class BearerTokenAuthProvider(
    private val resolveToken: suspend () -> String?,
) : McpAuthProvider {
    override suspend fun token(): String? = resolveToken()
}

public class McpOAuthAuthorizationRequiredError(
    message: String = "Interactive MCP OAuth sign-in is required",
    public val serverUrl: String,
    public val requiredScope: String? = null,
) : Exception(message)

public data class WwwAuthenticateChallenge(
    val scheme: String,
    val params: Map<String, String>,
) {
    public val resourceMetadata: String? get() = params["resource_metadata"]
    public val scope: String? get() = params["scope"]
    public val error: String? get() = params["error"]
    public val errorDescription: String? get() = params["error_description"]
}

/**
 * Parses HTTP `WWW-Authenticate` Bearer/DPoP challenge parameters (RFC 6750 / RFC 9110 / RFC 9728),
 * supporting multi-challenge headers (e.g. `DPoP algs="ES256", Bearer error="insufficient_scope", ...`)
 * and preferring the `Bearer` challenge when multiple schemes are present.
 */
public fun parseWwwAuthenticate(header: String?): WwwAuthenticateChallenge? {
    if (header.isNullOrBlank()) return null
    val s = header.trim()
    val len = s.length
    val challenges = ArrayList<WwwAuthenticateChallenge>(2)

    fun skipWs(pos: Int): Int {
        var i = pos
        while (i < len && (s[i] == ' ' || s[i] == '\t')) i++
        return i
    }

    fun isTokenChar(c: Char): Boolean =
        c.code in 0x21..0x7E && c !in "()<>@,;:\\\"/[]?={}"

    fun readTokenEnd(pos: Int): Int {
        var i = pos
        while (i < len && isTokenChar(s[i])) i++
        return i
    }

    // Lookahead: is `pos` starting a new auth-scheme (token followed by whitespace+token/end/comma, NOT '=')?
    fun isNewChallengeStart(pos: Int): Boolean {
        val tokEnd = readTokenEnd(pos)
        if (tokEnd == pos) return false
        val after = skipWs(tokEnd)
        if (after >= len || s[after] == ',') return true
        return s[after] != '='
    }

    var i = 0
    while (i < len) {
        i = skipWs(i)
        while (i < len && s[i] == ',') i = skipWs(i + 1)
        if (i >= len) break

        val schemeEnd = readTokenEnd(i)
        if (schemeEnd == i) {
            while (i < len && s[i] != ',') i++
            continue
        }
        val scheme = s.substring(i, schemeEnd)
        i = skipWs(schemeEnd)
        val params = LinkedHashMap<String, String>()

        // Bare scheme followed immediately by ',' or end of header
        if (i >= len || s[i] == ',') {
            challenges.add(WwwAuthenticateChallenge(scheme = scheme, params = params))
            continue
        }

        while (i < len) {
            i = skipWs(i)
            if (i >= len) break
            if (s[i] == ',') {
                val next = skipWs(i + 1)
                if (next >= len) {
                    i = next
                    break
                }
                if (isNewChallengeStart(next)) {
                    i = next
                    break
                }
                i = next
                continue
            }
            val keyEnd = readTokenEnd(i)
            if (keyEnd == i) {
                while (i < len && s[i] != ',') i++
                continue
            }
            val key = s.substring(i, keyEnd).lowercase()
            val afterKey = skipWs(keyEnd)
            if (afterKey >= len || s[afterKey] != '=') {
                // Token68 or bare token; advance to next comma
                i = afterKey
                while (i < len && s[i] != ',') i++
                continue
            }
            i = skipWs(afterKey + 1)
            val value = if (i < len && s[i] == '"') {
                i++ // skip opening quote
                val sb = StringBuilder()
                while (i < len && s[i] != '"') {
                    if (s[i] == '\\' && i + 1 < len) {
                        sb.append(s[i + 1])
                        i += 2
                    } else {
                        sb.append(s[i])
                        i++
                    }
                }
                if (i < len && s[i] == '"') i++
                sb.toString()
            } else {
                val valStart = i
                while (i < len && s[i] != ',') i++
                s.substring(valStart, i).trim()
            }
            if (key.isNotEmpty()) params[key] = value
        }
        challenges.add(WwwAuthenticateChallenge(scheme = scheme, params = params))
    }

    if (challenges.isEmpty()) return null
    return challenges.firstOrNull { it.scheme.equals("Bearer", ignoreCase = true) } ?: challenges.first()
}

@Serializable
public data class ProtectedResourceMetadata(
    val resource: String,
    @SerialName("authorization_servers")
    val authorizationServers: List<String> = emptyList(),
    @SerialName("scopes_supported")
    val scopesSupported: List<String>? = null,
)

@Serializable
public data class AuthorizationServerMetadata(
    val issuer: String,
    @SerialName("authorization_endpoint")
    val authorizationEndpoint: String,
    @SerialName("token_endpoint")
    val tokenEndpoint: String,
    @SerialName("registration_endpoint")
    val registrationEndpoint: String? = null,
    @SerialName("scopes_supported")
    val scopesSupported: List<String>? = null,
    @SerialName("code_challenge_methods_supported")
    val codeChallengeMethodsSupported: List<String>? = null,
    @SerialName("token_endpoint_auth_methods_supported")
    val tokenEndpointAuthMethodsSupported: List<String>? = null,
)

@Serializable
public data class OAuthTokens(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("token_type")
    val tokenType: String = "Bearer",
    @SerialName("refresh_token")
    val refreshToken: String? = null,
    @SerialName("expires_in")
    val expiresIn: Long? = null,
    val scope: String? = null,
) {
    override fun toString(): String =
        "OAuthTokens(tokenType=$tokenType, accessToken=***, hasRefreshToken=${!refreshToken.isNullOrBlank()}, expiresIn=$expiresIn, scope=$scope)"
}

@Serializable
public data class OAuthClientInfo(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("client_secret")
    val clientSecret: String? = null,
) {
    override fun toString(): String =
        "OAuthClientInfo(clientId=$clientId, hasClientSecret=${!clientSecret.isNullOrBlank()})"
}

@Serializable
public data class McpOAuthState(
    val serverUrl: String,
    val clientInfo: OAuthClientInfo? = null,
    val tokens: OAuthTokens? = null,
    val tokensExpireAt: Long? = null,
    val codeVerifier: String? = null,
    val oauthState: String? = null,
    val redirectUri: String? = null,
    val resource: String? = null,
    val authServerMetadata: AuthorizationServerMetadata? = null,
) {
    override fun toString(): String =
        "McpOAuthState(serverUrl=$serverUrl, clientId=${clientInfo?.clientId}, hasTokens=${tokens != null}, tokensExpireAt=$tokensExpireAt, hasPendingPkce=${codeVerifier != null}, resource=$resource)"
}

public interface McpOAuthStateStore {
    public suspend fun load(key: String): McpOAuthState?
    public suspend fun save(key: String, state: McpOAuthState)
    public suspend fun delete(key: String)
}

public class InMemoryOAuthStateStore : McpOAuthStateStore {
    private val mutex = Mutex()
    private val states = LinkedHashMap<String, McpOAuthState>()

    override suspend fun load(key: String): McpOAuthState? = mutex.withLock { states[key] }

    override suspend fun save(key: String, state: McpOAuthState) {
        mutex.withLock { states[key] = state }
    }

    override suspend fun delete(key: String) {
        mutex.withLock { states.remove(key) }
    }
}

public data class McpOAuthServerInfo(
    val resource: String,
    val protectedResource: ProtectedResourceMetadata?,
    val authServer: AuthorizationServerMetadata,
)

public const val DEFAULT_OAUTH_HTTP_TIMEOUT_MS: Long = 15_000L
public const val MAX_OAUTH_HTTP_TIMEOUT_MS: Long = 120_000L
public const val DEFAULT_OAUTH_CALLBACK_TIMEOUT_MS: Long = 300_000L
public const val MAX_OAUTH_RESPONSE_BYTES: Int = 256 * 1024
private const val MAX_TOKEN_EXPIRES_IN_SECONDS: Long = 365L * 86_400L

private fun normalizeOAuthTimeoutMs(timeoutMs: Long): Long {
    require(timeoutMs > 0L) { "OAuth timeoutMs must be > 0 (got $timeoutMs)" }
    return timeoutMs.coerceIn(1_000L, MAX_OAUTH_HTTP_TIMEOUT_MS)
}

private suspend fun <T> withRealTimeout(timeoutMs: Long, block: suspend () -> T): T =
    withContext(Dispatchers.Default) { withTimeout(timeoutMs) { block() } }

private data class ParsedUrlHost(
    val scheme: String,
    val host: String,
    val port: Int?,
)

private fun parseAndValidateUrlHost(url: String): ParsedUrlHost? {
    val trimmed = url.trim()
    if (trimmed.isEmpty() || trimmed.any { it.code <= 0x20 || it.code == 0x7F }) return null
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = trimmed.substring(0, schemeEnd).lowercase()
    if (scheme != "https" && scheme != "http") return null
    val rest = trimmed.substring(schemeEnd + 3)
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority || '\\' in authority) return null
    val host: String
    val portStr: String?
    if (authority.startsWith("[")) {
        val close = authority.indexOf(']')
        if (close <= 1) return null
        host = authority.substring(0, close + 1).lowercase()
        val after = authority.substring(close + 1)
        portStr = when {
            after.isEmpty() -> null
            after.startsWith(':') -> after.substring(1)
            else -> return null
        }
    } else {
        val colon = authority.indexOf(':')
        if (colon >= 0) {
            if (authority.indexOf(':', colon + 1) >= 0) return null
            host = authority.substring(0, colon).lowercase()
            portStr = authority.substring(colon + 1)
        } else {
            host = authority.lowercase()
            portStr = null
        }
    }
    if (host.isEmpty() || host.all { it == '.' }) return null
    val port = if (portStr != null) {
        if (portStr.isEmpty() || !portStr.all { it in '0'..'9' }) return null
        val p = portStr.toIntOrNull() ?: return null
        if (p !in 1..65535) return null
        p
    } else {
        null
    }
    return ParsedUrlHost(scheme = scheme, host = host, port = port)
}

private fun parseIpv4Part(part: String): Long? {
    if (part.isEmpty()) return null
    return when {
        part.startsWith("0x") -> {
            val digits = part.substring(2)
            if (digits.isEmpty() || digits.length > 8) return null
            digits.toLongOrNull(16)
        }
        part.length > 1 && part[0] == '0' -> {
            if (part.length > 12 || !part.all { it in '0'..'7' }) return null
            part.toLongOrNull(8)
        }
        else -> {
            if (part.length > 10 || !part.all { it in '0'..'9' }) return null
            part.toLongOrNull(10)
        }
    }
}

private enum class NumericIpv4Parse {
    NOT_IPV4,
    INVALID_IPV4,
    VALID,
}

private data class ParsedIpv4(
    val kind: NumericIpv4Parse,
    val addr: Long = 0L,
)

/**
 * Parses WHATWG / POSIX `inet_aton` IPv4 host representations (dotted quad, 1/2/3-part shorthand,
 * octal, hex, decimal integer) into a canonical 32-bit unsigned IPv4 address.
 */
private fun parseCanonicalIpv4(host: String): ParsedIpv4 {
    val clean = host.trimEnd('.')
    if (clean.isEmpty() || clean.startsWith("[")) return ParsedIpv4(NumericIpv4Parse.NOT_IPV4)
    val parts = clean.split('.')
    if (parts.size > 4 || parts.any { it.isEmpty() }) return ParsedIpv4(NumericIpv4Parse.NOT_IPV4)
    val lastVal = parseIpv4Part(parts.last()) ?: return ParsedIpv4(NumericIpv4Parse.NOT_IPV4)
    val nums = LongArray(parts.size)
    for (i in 0 until parts.lastIndex) {
        val v = parseIpv4Part(parts[i]) ?: return ParsedIpv4(NumericIpv4Parse.INVALID_IPV4)
        if (v !in 0L..255L) return ParsedIpv4(NumericIpv4Parse.INVALID_IPV4)
        nums[i] = v
    }
    val maxLast = when (parts.size) {
        1 -> 0xFFFF_FFFFL
        2 -> 0x00FF_FFFFL
        3 -> 0x0000_FFFFL
        else -> 0xFFL
    }
    if (lastVal !in 0L..maxLast) return ParsedIpv4(NumericIpv4Parse.INVALID_IPV4)
    val addr = when (parts.size) {
        1 -> lastVal
        2 -> (nums[0] shl 24) or lastVal
        3 -> (nums[0] shl 24) or (nums[1] shl 16) or lastVal
        else -> (nums[0] shl 24) or (nums[1] shl 16) or (nums[2] shl 8) or lastVal
    }
    return ParsedIpv4(NumericIpv4Parse.VALID, addr)
}

/**
 * Parses a bracketed IPv6 literal (with optional `%zone` and optional embedded IPv4 tail) into
 * 8 canonical 16-bit hextets, returning `null` if malformed.
 */
private fun parseCanonicalIpv6(bracketedHost: String): IntArray? {
    if (!bracketedHost.startsWith("[") || !bracketedHost.endsWith("]")) return null
    val rawInner = bracketedHost.substring(1, bracketedHost.length - 1).substringBefore('%')
    if (rawInner.isEmpty()) return null
    val doubleColon = rawInner.indexOf("::")
    if (doubleColon >= 0 && rawInner.indexOf("::", doubleColon + 2) >= 0) return null

    fun parseHextetSequence(seq: String, out: MutableList<Int>, allowIpv4Tail: Boolean): Boolean {
        if (seq.isEmpty()) return true
        val parts = seq.split(':')
        for (idx in parts.indices) {
            val part = parts[idx]
            if (part.isEmpty()) return false
            if ('.' in part) {
                if (!allowIpv4Tail || idx != parts.lastIndex) return false
                val ipv4 = parseCanonicalIpv4(part)
                if (ipv4.kind != NumericIpv4Parse.VALID) return false
                out.add(((ipv4.addr ushr 16) and 0xFFFFL).toInt())
                out.add((ipv4.addr and 0xFFFFL).toInt())
            } else {
                if (part.length > 4) return false
                val v = part.toIntOrNull(16) ?: return false
                if (v !in 0..0xFFFF) return false
                out.add(v)
            }
        }
        return true
    }

    val left = ArrayList<Int>(8)
    val right = ArrayList<Int>(8)
    if (doubleColon >= 0) {
        val leftStr = rawInner.substring(0, doubleColon)
        val rightStr = rawInner.substring(doubleColon + 2)
        if (!parseHextetSequence(leftStr, left, allowIpv4Tail = rightStr.isEmpty())) return null
        if (!parseHextetSequence(rightStr, right, allowIpv4Tail = true)) return null
        if (left.size + right.size >= 8) return null
        val out = IntArray(8)
        for (i in left.indices) out[i] = left[i]
        val rightStart = 8 - right.size
        for (i in right.indices) out[rightStart + i] = right[i]
        return out
    } else {
        if (!parseHextetSequence(rawInner, left, allowIpv4Tail = true)) return null
        if (left.size != 8) return null
        return IntArray(8) { left[it] }
    }
}

private fun extractEmbeddedIpv4FromIpv6(h: IntArray): Long? {
    val prefixZero5 = h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 && h[4] == 0
    if (prefixZero5) {
        val isMapped = h[5] == 0xFFFF
        val isCompat = h[5] == 0 && (h[6] != 0 || h[7] > 1)
        if (isMapped || isCompat) {
            return ((h[6].toLong() and 0xFFFFL) shl 16) or (h[7].toLong() and 0xFFFFL)
        }
    }
    // IPv4-translated addresses (RFC 2765): ::ffff:0:0:0/96
    if (h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 && h[4] == 0xFFFF && h[5] == 0) {
        return ((h[6].toLong() and 0xFFFFL) shl 16) or (h[7].toLong() and 0xFFFFL)
    }
    // Well-known NAT64 prefix (RFC 6052): 64:ff9b::/96
    if (h[0] == 0x0064 && h[1] == 0xFF9B && h[2] == 0 && h[3] == 0 && h[4] == 0 && h[5] == 0) {
        return ((h[6].toLong() and 0xFFFFL) shl 16) or (h[7].toLong() and 0xFFFFL)
    }
    // 6to4 prefix (RFC 3056): 2002::/16 (embedded IPv4 in bits 16..47)
    if (h[0] == 0x2002) {
        return ((h[1].toLong() and 0xFFFFL) shl 16) or (h[2].toLong() and 0xFFFFL)
    }
    // Teredo prefix (RFC 4380): 2001:0000::/32 (obfuscated client IPv4 in last 32 bits)
    if (h[0] == 0x2001 && h[1] == 0x0000) {
        val hi = (h[6] xor 0xFFFF).toLong() and 0xFFFFL
        val lo = (h[7] xor 0xFFFF).toLong() and 0xFFFFL
        return (hi shl 16) or lo
    }
    return null
}

private fun isLoopbackIpv4(addr: Long): Boolean = (addr ushr 24) == 127L

private fun isBlockedIpv4(addr: Long): Boolean {
    val firstOctet = addr ushr 24
    if (firstOctet == 0L) return true // 0.0.0.0/8 unspecified
    if ((addr ushr 16) == 0xA9FEL) return true // 169.254.0.0/16 link-local / cloud metadata
    if (addr == 0x6464_64C8L) return true // 100.100.100.200 Alibaba Cloud metadata
    return false
}

private fun isLoopbackHost(host: String): Boolean {
    val normalized = host.trimEnd('.')
    if (normalized == "localhost" || normalized.endsWith(".localhost")) return true
    if (normalized.startsWith("[")) {
        val h = parseCanonicalIpv6(normalized) ?: return false
        val isV6Loopback = h[0] == 0 && h[1] == 0 && h[2] == 0 && h[3] == 0 &&
            h[4] == 0 && h[5] == 0 && h[6] == 0 && h[7] == 1
        if (isV6Loopback) return true
        val embedded = extractEmbeddedIpv4FromIpv6(h) ?: return false
        return isLoopbackIpv4(embedded)
    }
    val ipv4 = parseCanonicalIpv4(normalized)
    return ipv4.kind == NumericIpv4Parse.VALID && isLoopbackIpv4(ipv4.addr)
}

private fun isBlockedMetadataOrUnspecifiedHost(host: String): Boolean {
    val normalized = host.trimEnd('.')
    if (normalized == "metadata.google.internal" || normalized == "metadata.goog") return true
    if (normalized.startsWith("[")) {
        val h = parseCanonicalIpv6(normalized) ?: return true // fail closed on malformed IPv6 literal
        val isUnspecified = h.all { it == 0 }
        if (isUnspecified) return true
        if ((h[0] and 0xFFC0) == 0xFE80) return true // fe80::/10 link-local
        if (h[0] == 0x0064 && h[1] == 0xFF9B && h[2] == 0x0001) return true // 64:ff9b:1::/48 local-use NAT64
        if (h[0] == 0xFD00 && h[1] == 0x0EC2 && h[2] == 0 && h[3] == 0 &&
            h[4] == 0 && h[5] == 0 && h[6] == 0 && h[7] == 0x0254
        ) return true // fd00:ec2::254 AWS IMDSv2 IPv6
        val embedded = extractEmbeddedIpv4FromIpv6(h)
        if (embedded != null && isBlockedIpv4(embedded)) return true
        return false
    }
    val ipv4 = parseCanonicalIpv4(normalized)
    if (ipv4.kind == NumericIpv4Parse.INVALID_IPV4) return true
    if (ipv4.kind == NumericIpv4Parse.VALID) return isBlockedIpv4(ipv4.addr)
    return false
}

public fun isLoopbackUrl(url: String): Boolean {
    val parsed = parseAndValidateUrlHost(url) ?: return false
    return isLoopbackHost(parsed.host)
}

public fun isHttpsOrLoopback(url: String): Boolean {
    val parsed = parseAndValidateUrlHost(url) ?: return false
    if (isBlockedMetadataOrUnspecifiedHost(parsed.host)) return false
    return when (parsed.scheme) {
        "https" -> true
        "http" -> parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "[::1]"
        else -> false
    }
}

private fun isPrivateOrInternalIpv4(addr: Long): Boolean {
    val first = addr ushr 24
    val second = (addr ushr 16) and 0xFFL
    if (first == 10L) return true // 10.0.0.0/8 RFC 1918
    if (first == 172L && second in 16L..31L) return true // 172.16.0.0/12 RFC 1918
    if (first == 192L && second == 168L) return true // 192.168.0.0/16 RFC 1918
    if (first == 100L && second in 64L..127L) return true // 100.64.0.0/10 RFC 6598 CGNAT
    return false
}

private fun isPrivateOrInternalHost(host: String): Boolean {
    val normalized = host.trimEnd('.')
    if (normalized.startsWith("[")) {
        val h = parseCanonicalIpv6(normalized) ?: return true
        if ((h[0] and 0xFE00) == 0xFC00) return true // fc00::/7 IPv6 ULA
        val embedded = extractEmbeddedIpv4FromIpv6(h)
        if (embedded != null && isPrivateOrInternalIpv4(embedded)) return true
        return false
    }
    val ipv4 = parseCanonicalIpv4(normalized)
    return ipv4.kind == NumericIpv4Parse.VALID && isPrivateOrInternalIpv4(ipv4.addr)
}

/**
 * Validates that an OAuth discovery/authorization/token/registration endpoint is safe against SSRF:
 * rejects non-HTTPS remote URLs, cloud metadata/link-local hosts, userinfo spoofing, and blocks
 * remote HTTPS servers from pivoting OAuth requests onto localhost/loopback or private/internal RFC1918/ULA networks.
 */
public fun isAllowedOAuthEndpoint(url: String, allowLoopback: Boolean): Boolean {
    val parsed = parseAndValidateUrlHost(url) ?: return false
    if (isBlockedMetadataOrUnspecifiedHost(parsed.host)) return false
    val loopback = isLoopbackHost(parsed.host)
    if (loopback && !allowLoopback) return false
    if (!allowLoopback && isPrivateOrInternalHost(parsed.host)) return false
    return when (parsed.scheme) {
        "https" -> true
        "http" -> allowLoopback && (parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "[::1]")
        else -> false
    }
}

public fun isValidOAuthRedirectUri(url: String): Boolean {
    val trimmed = url.trim()
    if ('?' in trimmed || '#' in trimmed) return false
    return isHttpsOrLoopback(trimmed)
}

private suspend fun readBoundedOAuthBody(
    channel: ByteReadChannel,
    maxBytes: Int = MAX_OAUTH_RESPONSE_BYTES,
): String {
    val buf = ByteArray(minOf(8192, maxBytes.coerceAtLeast(1)))
    val chunks = ArrayList<ByteArray>()
    var total = 0
    while (!channel.isClosedForRead) {
        val n = channel.readAvailable(buf, 0, buf.size)
        if (n < 0) break
        if (n == 0) continue
        if (total + n > maxBytes) {
            runCatching { channel.cancel() }
            throw IllegalStateException("OAuth response exceeds maximum allowed size ($maxBytes bytes)")
        }
        chunks.add(buf.copyOf(n))
        total += n
    }
    if (total == 0) return ""
    if (chunks.size == 1) return chunks[0].decodeToString()
    val combined = ByteArray(total)
    var pos = 0
    for (c in chunks) {
        c.copyInto(combined, pos)
        pos += c.size
    }
    return combined.decodeToString()
}

private suspend fun <T> withNoRedirectClient(
    client: HttpClient,
    block: suspend (HttpClient) -> T,
): T {
    if (client.pluginOrNull(HttpRedirect) == null) return block(client)
    val noRedirect = HttpClient(client.engine) { followRedirects = false }
    return try {
        block(noRedirect)
    } finally {
        runCatching { noRedirect.close() }
    }
}

private suspend fun <T> withOAuthHttpClient(
    provided: HttpClient?,
    block: suspend (HttpClient) -> T,
): T {
    if (provided != null) return withNoRedirectClient(provided, block)
    val base = createDefaultHttpClient()
    val noRedirect = HttpClient(base.engine) { followRedirects = false }
    return try {
        block(noRedirect)
    } finally {
        runCatching { noRedirect.close() }
        runCatching { base.close() }
    }
}

private val MCP_OAUTH_ANSI_REGEX = Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\u0007\\u001B]*(?:\\u0007|\u001B\\\\))")
private val MCP_OAUTH_SECRET_REGEX = Regex(
    """((?:access_token|refresh_token|id_token|client_secret|authorization)(?:\\?"|')?\s*[:=]\s*(?:\\?"|')?)(?:Bearer\s+)?[^\s"',}&<>\\]+""",
    RegexOption.IGNORE_CASE,
)
private val MCP_OAUTH_BEARER_REGEX = Regex("""\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""", RegexOption.IGNORE_CASE)

private fun sanitizeMcpOAuthErrorText(
    raw: String,
    secrets: List<String> = emptyList(),
    maxLen: Int = 512,
): String {
    var redacted = raw
    for (secret in secrets) {
        if (secret.length >= 4 && secret in redacted) {
            redacted = redacted.replace(secret, "[REDACTED]")
        }
    }
    redacted = MCP_OAUTH_SECRET_REGEX.replace(redacted) { m -> "${m.groupValues[1]}[REDACTED]" }
    redacted = MCP_OAUTH_BEARER_REGEX.replace(redacted, "Bearer [REDACTED]")
    val stripped = MCP_OAUTH_ANSI_REGEX.replace(redacted, "")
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

public fun extractOrigin(url: String): String {
    val schemeEnd = url.indexOf("://")
    require(schemeEnd > 0) { "Invalid URL: $url" }
    val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), startIndex = schemeEnd + 3)
    return if (authorityEnd >= 0) url.substring(0, authorityEnd) else url
}

public fun extractPath(url: String): String {
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return "/"
    val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), startIndex = schemeEnd + 3)
    if (authorityEnd < 0 || url[authorityEnd] != '/') return "/"
    return url.substring(authorityEnd).substringBefore('?').substringBefore('#')
}

/**
 * RFC 9728 Protected Resource Metadata discovery with root fallback and SSRF/redirect guards.
 */
public suspend fun discoverProtectedResourceMetadata(
    serverUrl: String,
    resourceMetadataUrl: String? = null,
    httpClient: HttpClient,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): ProtectedResourceMetadata? {
    val effectiveTimeout = normalizeOAuthTimeoutMs(timeoutMs)
    val allowLoopback = isLoopbackUrl(serverUrl)
    val origin = extractOrigin(serverUrl)
    val path = extractPath(serverUrl).trimEnd('/')
    val candidates = buildList {
        val trimmedMeta = resourceMetadataUrl?.trim()?.takeIf { it.isNotEmpty() }
        val metaOrigin = trimmedMeta?.let { runCatching { extractOrigin(it).lowercase() }.getOrNull() }
        if (trimmedMeta != null && isAllowedOAuthEndpoint(trimmedMeta, allowLoopback) && metaOrigin == origin.lowercase()) {
            add(trimmedMeta)
        } else {
            if (path.isNotEmpty() && path != "/") {
                add("$origin/.well-known/oauth-protected-resource$path")
            }
            add("$origin/.well-known/oauth-protected-resource")
        }
    }
    return withNoRedirectClient(httpClient) { safeClient ->
        for (url in candidates) {
            if (!isAllowedOAuthEndpoint(url, allowLoopback)) continue
            val parsed = try {
                withRealTimeout(effectiveTimeout) {
                    safeClient.prepareGet(url) {
                        headers { append("Accept", "application/json") }
                    }.execute { resp ->
                        val status = resp.status.value
                        if (status in 300..399 || !resp.status.isSuccess()) {
                            null
                        } else {
                            val body = readBoundedOAuthBody(resp.bodyAsChannel(), MAX_OAUTH_RESPONSE_BYTES)
                            runCatching {
                                PikAiJson.decodeFromString(ProtectedResourceMetadata.serializer(), body)
                            }.getOrNull()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (parsed != null) return@withNoRedirectClient parsed
        }
        null
    }
}

/**
 * RFC 8414 & OpenID Connect Authorization Server Metadata discovery with issuer, endpoint, PKCE S256,
 * and redirect validation.
 */
public suspend fun discoverAuthorizationServerMetadata(
    authServerUrl: String,
    explicitMetadataUrl: String? = null,
    httpClient: HttpClient,
    allowLoopback: Boolean = isLoopbackUrl(authServerUrl),
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): AuthorizationServerMetadata {
    val effectiveTimeout = normalizeOAuthTimeoutMs(timeoutMs)
    val candidates = buildList {
        if (!explicitMetadataUrl.isNullOrBlank()) {
            add(explicitMetadataUrl.trim() to false)
        } else {
            val origin = extractOrigin(authServerUrl)
            val path = extractPath(authServerUrl).trimEnd('/')
            if (path.isNotEmpty() && path != "/") {
                add("$origin/.well-known/oauth-authorization-server$path" to true)
                add("$origin/.well-known/openid-configuration$path" to true)
                add("$origin$path/.well-known/openid-configuration" to true)
            } else {
                add("$origin/.well-known/oauth-authorization-server" to true)
                add("$origin/.well-known/openid-configuration" to true)
            }
        }
    }

    return withNoRedirectClient(httpClient) { safeClient ->
        var lastError: String? = null
        for ((url, checkIssuer) in candidates) {
            if (!isAllowedOAuthEndpoint(url, allowLoopback)) {
                lastError = "Refusing insecure or disallowed OAuth metadata endpoint: $url"
                continue
            }
            val outcome = try {
                withRealTimeout(effectiveTimeout) {
                    safeClient.prepareGet(url) {
                        headers { append("Accept", "application/json") }
                    }.execute { resp ->
                        val status = resp.status.value
                        if (status in 300..399) {
                            lastError = "Refusing HTTP redirect ($status) on OAuth metadata endpoint: $url"
                            return@execute null
                        }
                        if (!resp.status.isSuccess()) return@execute null
                        val body = readBoundedOAuthBody(resp.bodyAsChannel(), MAX_OAUTH_RESPONSE_BYTES)
                        runCatching {
                            PikAiJson.decodeFromString(AuthorizationServerMetadata.serializer(), body)
                        }.getOrNull()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e.message
                null
            }
            val meta = outcome ?: continue
            if (checkIssuer && meta.issuer.trimEnd('/') != authServerUrl.trimEnd('/')) {
                lastError = "OAuth issuer mismatch: expected $authServerUrl, got ${meta.issuer}"
                continue
            }
            if (!isAllowedOAuthEndpoint(meta.authorizationEndpoint, allowLoopback)) {
                lastError = "Refusing insecure or disallowed authorization_endpoint: ${meta.authorizationEndpoint}"
                continue
            }
            if (!isAllowedOAuthEndpoint(meta.tokenEndpoint, allowLoopback)) {
                lastError = "Refusing insecure or disallowed token_endpoint: ${meta.tokenEndpoint}"
                continue
            }
            if (meta.registrationEndpoint != null && !isAllowedOAuthEndpoint(meta.registrationEndpoint, allowLoopback)) {
                lastError = "Refusing insecure or disallowed registration_endpoint: ${meta.registrationEndpoint}"
                continue
            }
            val challengeMethods = meta.codeChallengeMethodsSupported
            if (challengeMethods != null && "S256" !in challengeMethods) {
                lastError = "Authorization server does not support required PKCE S256 (advertised: $challengeMethods)"
                continue
            }
            return@withNoRedirectClient meta
        }
        throw IllegalStateException(lastError ?: "Failed to discover OAuth authorization server metadata for $authServerUrl")
    }
}

/**
 * Selects the RFC 9728 OAuth resource identifier by validating that the server's
 * advertised [ProtectedResourceMetadata.resource] matches [serverUrl]'s origin and
 * is a valid path prefix of [serverUrl]. Falls back to the canonical [serverUrl].
 */
public fun selectResource(
    serverUrl: String,
    protectedResource: ProtectedResourceMetadata?,
): String {
    val canonicalServer = serverUrl.substringBefore('?').substringBefore('#')
    val candidate = protectedResource?.resource?.trim()?.takeIf { it.isNotBlank() }
        ?: return canonicalServer
    if (!isHttpsOrLoopback(candidate)) return canonicalServer
    val canonicalCandidate = candidate.substringBefore('?').substringBefore('#')
    val serverOrigin = runCatching { extractOrigin(canonicalServer).lowercase() }.getOrNull() ?: return canonicalServer
    val candidateOrigin = runCatching { extractOrigin(canonicalCandidate).lowercase() }.getOrNull() ?: return canonicalServer
    if (serverOrigin != candidateOrigin) return canonicalServer

    val serverPath = extractPath(canonicalServer).trimEnd('/').ifEmpty { "/" }
    val candidatePath = extractPath(canonicalCandidate).trimEnd('/').ifEmpty { "/" }
    val isPrefix = candidatePath == "/" ||
        serverPath == candidatePath ||
        serverPath.startsWith("$candidatePath/")
    return if (isPrefix) canonicalCandidate else canonicalServer
}

public suspend fun discoverMcpOAuthServerInfo(
    serverUrl: String,
    resourceMetadataUrl: String? = null,
    authServerMetadataUrl: String? = null,
    httpClient: HttpClient,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): McpOAuthServerInfo {
    require(isHttpsOrLoopback(serverUrl)) { "Refusing insecure MCP server URL for OAuth: $serverUrl" }
    val allowLoopback = isLoopbackUrl(serverUrl)
    val prm = discoverProtectedResourceMetadata(serverUrl, resourceMetadataUrl, httpClient, timeoutMs = timeoutMs)
    val authServerUrl = if (prm != null && prm.authorizationServers.isNotEmpty()) {
        prm.authorizationServers.firstOrNull { isAllowedOAuthEndpoint(it, allowLoopback) }
            ?: throw IllegalArgumentException(
                "Protected resource advertised only disallowed authorization server(s): ${prm.authorizationServers}",
            )
    } else {
        extractOrigin(serverUrl)
    }
    val asMeta = discoverAuthorizationServerMetadata(
        authServerUrl = authServerUrl,
        explicitMetadataUrl = authServerMetadataUrl,
        httpClient = httpClient,
        allowLoopback = allowLoopback,
        timeoutMs = timeoutMs,
    )
    val resource = selectResource(serverUrl, prm)
    return McpOAuthServerInfo(resource = resource, protectedResource = prm, authServer = asMeta)
}

/**
 * Dynamic Client Registration (RFC 7591) for MCP OAuth 2.1 clients.
 */
public suspend fun registerOAuthClient(
    metadata: AuthorizationServerMetadata,
    redirectUri: String,
    clientName: String = "Pik",
    httpClient: HttpClient,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
    allowLoopback: Boolean = isLoopbackUrl(metadata.issuer),
): OAuthClientInfo {
    val effectiveTimeout = normalizeOAuthTimeoutMs(timeoutMs)
    val regUrl = metadata.registrationEndpoint
        ?: throw IllegalStateException("Authorization server does not support dynamic client registration")
    require(isAllowedOAuthEndpoint(regUrl, allowLoopback = allowLoopback)) { "Refusing insecure registration endpoint: $regUrl" }
    require(isValidOAuthRedirectUri(redirectUri)) { "Invalid OAuth redirect_uri: $redirectUri" }

    val payload = buildJsonObject {
        put("client_name", clientName)
        put("redirect_uris", buildJsonArray { add(JsonPrimitive(redirectUri)) })
        put("grant_types", buildJsonArray {
            add(JsonPrimitive("authorization_code"))
            add(JsonPrimitive("refresh_token"))
        })
        put("response_types", buildJsonArray { add(JsonPrimitive("code")) })
        put("token_endpoint_auth_method", "none")
        put("application_type", "native")
    }
    return withNoRedirectClient(httpClient) { safeClient ->
        withRealTimeout(effectiveTimeout) {
            safeClient.preparePost(regUrl) {
                contentType(ContentType.Application.Json)
                setBody(PikAiJson.encodeToString(JsonObject.serializer(), payload))
            }.execute { resp ->
                val status = resp.status.value
                if (status in 300..399) {
                    throw IllegalStateException("Refusing HTTP redirect ($status) on OAuth dynamic client registration endpoint")
                }
                val text = readBoundedOAuthBody(resp.bodyAsChannel(), MAX_OAUTH_RESPONSE_BYTES)
                if (!resp.status.isSuccess()) {
                    throw IllegalStateException("OAuth dynamic client registration failed ($status): ${sanitizeMcpOAuthErrorText(text)}")
                }
                PikAiJson.decodeFromString(OAuthClientInfo.serializer(), text)
            }
        }
    }
}

public fun buildAuthorizationUrl(
    metadata: AuthorizationServerMetadata,
    clientId: String,
    redirectUri: String,
    codeChallenge: String,
    state: String,
    resource: String,
    scope: String? = null,
): String {
    val allowLoopback = isLoopbackUrl(resource)
    require(isAllowedOAuthEndpoint(metadata.authorizationEndpoint, allowLoopback = allowLoopback)) {
        "Refusing insecure authorization endpoint: ${metadata.authorizationEndpoint}"
    }
    require(isValidOAuthRedirectUri(redirectUri)) {
        "Invalid OAuth redirect_uri: $redirectUri"
    }
    require(metadata.codeChallengeMethodsSupported == null || "S256" in metadata.codeChallengeMethodsSupported) {
        "Authorization server does not support required PKCE S256"
    }
    val params = linkedMapOf(
        "response_type" to "code",
        "client_id" to clientId,
        "redirect_uri" to redirectUri,
        "code_challenge" to codeChallenge,
        "code_challenge_method" to "S256",
        "state" to state,
        "resource" to resource,
    )
    if (!scope.isNullOrBlank()) {
        params["scope"] = scope
        if ("offline_access" in scope.split(Regex("\\s+"))) {
            params["prompt"] = "consent"
        }
    }
    val query = params.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    val sep = if ('?' in metadata.authorizationEndpoint) "&" else "?"
    return "${metadata.authorizationEndpoint}$sep$query"
}

private fun shouldUseClientSecretBasic(
    metadata: AuthorizationServerMetadata,
    clientInfo: OAuthClientInfo,
): Boolean {
    if (clientInfo.clientSecret.isNullOrBlank()) return false
    val methods = metadata.tokenEndpointAuthMethodsSupported ?: return false
    if ("client_secret_basic" !in methods) return false
    val basicIdx = methods.indexOf("client_secret_basic")
    val postIdx = methods.indexOf("client_secret_post")
    return postIdx < 0 || basicIdx <= postIdx
}

@OptIn(ExperimentalEncodingApi::class)
private fun encodeClientSecretBasicHeader(clientInfo: OAuthClientInfo): String {
    val raw = "${clientInfo.clientId.encodeURLParameter()}:${(clientInfo.clientSecret ?: "").encodeURLParameter()}"
    return "Basic ${Base64.encode(raw.encodeToByteArray())}"
}

public suspend fun exchangeOAuthCode(
    metadata: AuthorizationServerMetadata,
    clientInfo: OAuthClientInfo,
    code: String,
    codeVerifier: String,
    redirectUri: String,
    resource: String,
    httpClient: HttpClient,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): OAuthTokens {
    val allowLoopback = isLoopbackUrl(resource)
    require(isAllowedOAuthEndpoint(metadata.tokenEndpoint, allowLoopback = allowLoopback)) {
        "Refusing insecure token endpoint: ${metadata.tokenEndpoint}"
    }
    require(isValidOAuthRedirectUri(redirectUri)) {
        "Invalid OAuth redirect_uri: $redirectUri"
    }
    val useBasic = shouldUseClientSecretBasic(metadata, clientInfo)
    val fields = linkedMapOf(
        "grant_type" to "authorization_code",
        "code" to code,
        "code_verifier" to codeVerifier,
        "redirect_uri" to redirectUri,
        "resource" to resource,
    )
    val authHeader = if (useBasic) {
        encodeClientSecretBasicHeader(clientInfo)
    } else {
        fields["client_id"] = clientInfo.clientId
        clientInfo.clientSecret?.takeIf { it.isNotBlank() }?.let { fields["client_secret"] = it }
        null
    }
    val secrets = listOfNotNull(clientInfo.clientSecret?.takeIf { it.isNotBlank() }, code, codeVerifier)
    return postTokenForm(
        metadata.tokenEndpoint,
        fields,
        httpClient,
        authorizationHeader = authHeader,
        secretsToRedact = secrets,
        timeoutMs = timeoutMs,
    )
}

public suspend fun refreshOAuthTokens(
    metadata: AuthorizationServerMetadata,
    clientInfo: OAuthClientInfo,
    refreshToken: String,
    resource: String,
    httpClient: HttpClient,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): OAuthTokens {
    val allowLoopback = isLoopbackUrl(resource)
    require(isAllowedOAuthEndpoint(metadata.tokenEndpoint, allowLoopback = allowLoopback)) {
        "Refusing insecure token endpoint: ${metadata.tokenEndpoint}"
    }
    val useBasic = shouldUseClientSecretBasic(metadata, clientInfo)
    val fields = linkedMapOf(
        "grant_type" to "refresh_token",
        "refresh_token" to refreshToken,
        "resource" to resource,
    )
    val authHeader = if (useBasic) {
        encodeClientSecretBasicHeader(clientInfo)
    } else {
        fields["client_id"] = clientInfo.clientId
        clientInfo.clientSecret?.takeIf { it.isNotBlank() }?.let { fields["client_secret"] = it }
        null
    }
    val secrets = listOfNotNull(clientInfo.clientSecret?.takeIf { it.isNotBlank() }, refreshToken)
    return postTokenForm(
        metadata.tokenEndpoint,
        fields,
        httpClient,
        authorizationHeader = authHeader,
        secretsToRedact = secrets,
        timeoutMs = timeoutMs,
    )
}

private suspend fun postTokenForm(
    tokenUrl: String,
    fields: Map<String, String>,
    httpClient: HttpClient,
    authorizationHeader: String? = null,
    secretsToRedact: List<String> = emptyList(),
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): OAuthTokens {
    val effectiveTimeout = normalizeOAuthTimeoutMs(timeoutMs)
    val body = fields.entries.joinToString("&") { (k, v) ->
        "${k.encodeURLParameter()}=${v.encodeURLParameter()}"
    }
    val text = withNoRedirectClient(httpClient) { safeClient ->
        withRealTimeout(effectiveTimeout) {
            safeClient.preparePost(tokenUrl) {
                headers {
                    append("Accept", "application/json")
                    if (authorizationHeader != null) {
                        append("Authorization", authorizationHeader)
                    }
                }
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(body)
            }.execute { resp ->
                val status = resp.status.value
                if (status in 300..399) {
                    throw IllegalStateException("Refusing HTTP redirect ($status) on MCP OAuth token endpoint")
                }
                val respBody = readBoundedOAuthBody(resp.bodyAsChannel(), MAX_OAUTH_RESPONSE_BYTES)
                if (!resp.status.isSuccess()) {
                    throw IllegalStateException(
                        "MCP OAuth token request failed ($status): ${sanitizeMcpOAuthErrorText(respBody, secrets = secretsToRedact)}",
                    )
                }
                respBody
            }
        }
    }
    val obj = PikAiJson.parseToJsonElement(text).jsonObject
    val access = obj["access_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("OAuth token response missing access_token")
    val rawExpires = obj["expires_in"]?.jsonPrimitive?.doubleOrNull
    val expiresIn = if (rawExpires != null && rawExpires.isFinite() && rawExpires > 0.0) {
        rawExpires.toLong().coerceIn(1L, MAX_TOKEN_EXPIRES_IN_SECONDS)
    } else {
        null
    }
    return OAuthTokens(
        accessToken = access,
        tokenType = obj["token_type"]?.jsonPrimitive?.contentOrNull ?: "Bearer",
        refreshToken = obj["refresh_token"]?.jsonPrimitive?.contentOrNull,
        expiresIn = expiresIn,
        scope = obj["scope"]?.jsonPrimitive?.contentOrNull,
    )
}

private const val REFRESH_SKEW_MS: Long = 30_000L

/**
 * Proactive & reactive OAuth 2.1 [McpAuthProvider] with 30s expiry skew and serialized refresh.
 */
public class StoredMcpOAuthProvider(
    private val stateKey: String,
    private val serverUrl: String,
    private val store: McpOAuthStateStore,
    private val httpClientFactory: () -> HttpClient = ::createDefaultHttpClient,
    private val ownsHttpClient: Boolean = true,
    private val sharedHttpClient: HttpClient? = null,
    private val timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
) : McpAuthProvider {
    private val refreshMutex = Mutex()
    private var lazyOwnedBaseClient: HttpClient? = null
    private var lazyOwnedClient: HttpClient? = null

    override suspend fun token(): String? {
        val state = store.load(stateKey) ?: return null
        val tokens = state.tokens ?: return null
        val expiresAt = state.tokensExpireAt
        if (expiresAt != null && currentTimeMillis() + REFRESH_SKEW_MS >= expiresAt) {
            return tryRefresh(state)?.accessToken ?: tokens.accessToken
        }
        return tokens.accessToken
    }

    override suspend fun onUnauthorized(context: UnauthorizedContext) {
        val challenge = parseWwwAuthenticate(context.wwwAuthenticate)
        if (challenge?.error == "insufficient_scope") {
            throw McpOAuthAuthorizationRequiredError(
                message = "MCP server requires additional OAuth scope: ${challenge.scope ?: "(unspecified)"}",
                serverUrl = serverUrl,
                requiredScope = challenge.scope,
            )
        }
        val state = store.load(stateKey)
        if (state == null) {
            throw McpOAuthAuthorizationRequiredError(serverUrl = serverUrl, requiredScope = challenge?.scope)
        }
        val refreshed = tryRefresh(state, failedAccessToken = context.token)
        if (refreshed == null) {
            throw McpOAuthAuthorizationRequiredError(serverUrl = serverUrl, requiredScope = challenge?.scope)
        }
    }

    override suspend fun settled() {
        refreshMutex.withLock {
            val owned = lazyOwnedClient
            val ownedBase = lazyOwnedBaseClient
            lazyOwnedClient = null
            lazyOwnedBaseClient = null
            if (owned != null) runCatching { owned.close() }
            if (ownedBase != null && ownedBase !== owned) runCatching { ownedBase.close() }
        }
    }

    private suspend fun tryRefresh(initial: McpOAuthState, failedAccessToken: String? = null): OAuthTokens? = refreshMutex.withLock {
        val current = store.load(stateKey) ?: initial
        val currentTokens = current.tokens
        val staleToken = failedAccessToken ?: initial.tokens?.accessToken
        if (
            currentTokens != null &&
            staleToken != null &&
            currentTokens.accessToken != staleToken &&
            (current.tokensExpireAt == null || currentTimeMillis() + REFRESH_SKEW_MS < current.tokensExpireAt)
        ) {
            return@withLock currentTokens
        }
        val refreshTok = currentTokens?.refreshToken?.takeIf { it.isNotBlank() } ?: return@withLock null
        val clientInfo = current.clientInfo ?: return@withLock null
        val meta = current.authServerMetadata ?: return@withLock null
        if (!isAllowedOAuthEndpoint(meta.tokenEndpoint, allowLoopback = isLoopbackUrl(serverUrl))) {
            return@withLock null
        }
        val resource = current.resource ?: serverUrl
        val client = sharedHttpClient ?: if (ownsHttpClient) {
            lazyOwnedClient ?: run {
                val base = httpClientFactory()
                val noRedirect = HttpClient(base.engine) { followRedirects = false }
                lazyOwnedBaseClient = base
                lazyOwnedClient = noRedirect
                noRedirect
            }
        } else {
            httpClientFactory()
        }
        try {
            val next = refreshOAuthTokens(meta, clientInfo, refreshTok, resource, client, timeoutMs = timeoutMs)
            val merged = next.copy(refreshToken = next.refreshToken ?: refreshTok)
            val expiresAt = merged.expiresIn?.let { currentTimeMillis() + it * 1000L }
            store.save(stateKey, current.copy(tokens = merged, tokensExpireAt = expiresAt))
            merged
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Stage 1 output for split 2-stage MCP OAuth sign-in (headless / remote / mobile flows).
 */
public data class McpOAuthPendingSignIn(
    val authorizationUrl: String,
    val redirectUri: String,
    val state: String,
    val resource: String,
)

/**
 * Starts stage 1 of a 2-stage MCP OAuth 2.1 sign-in, persisting PKCE + state in [store].
 * Complete with [completeMcpOAuthSignIn] once the user pastes the callback redirect URL.
 */
public suspend fun beginMcpOAuthSignIn(
    stateKey: String,
    serverUrl: String,
    store: McpOAuthStateStore,
    redirectUri: String,
    clientId: String? = null,
    clientSecret: String? = null,
    scope: String? = null,
    authServerMetadataUrl: String? = null,
    httpClient: HttpClient? = null,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): McpOAuthPendingSignIn {
    require(isValidOAuthRedirectUri(redirectUri)) { "Invalid OAuth redirect_uri: $redirectUri" }
    return withOAuthHttpClient(httpClient) { client ->
        val info = discoverMcpOAuthServerInfo(
            serverUrl = serverUrl,
            authServerMetadataUrl = authServerMetadataUrl,
            httpClient = client,
            timeoutMs = timeoutMs,
        )
        val pkce = generatePkce()
        val state = generateOAuthState(24)
        val resolvedClient = if (!clientId.isNullOrBlank()) {
            OAuthClientInfo(clientId = clientId, clientSecret = clientSecret)
        } else {
            registerOAuthClient(info.authServer, redirectUri, httpClient = client, timeoutMs = timeoutMs)
        }
        val effectiveScope = scope ?: info.protectedResource?.scopesSupported?.joinToString(" ")
        val authUrl = buildAuthorizationUrl(
            metadata = info.authServer,
            clientId = resolvedClient.clientId,
            redirectUri = redirectUri,
            codeChallenge = pkce.challenge,
            state = state,
            resource = info.resource,
            scope = effectiveScope,
        )
        val existing = store.load(stateKey)
        store.save(
            stateKey,
            McpOAuthState(
                serverUrl = serverUrl,
                clientInfo = resolvedClient,
                tokens = existing?.tokens,
                tokensExpireAt = existing?.tokensExpireAt,
                codeVerifier = pkce.verifier,
                oauthState = state,
                redirectUri = redirectUri,
                resource = info.resource,
                authServerMetadata = info.authServer,
            ),
        )
        McpOAuthPendingSignIn(
            authorizationUrl = authUrl,
            redirectUri = redirectUri,
            state = state,
            resource = info.resource,
        )
    }
}

/**
 * Completes stage 2 of a 2-stage MCP OAuth 2.1 sign-in using a pasted callback URL or raw query string.
 */
public suspend fun completeMcpOAuthSignIn(
    stateKey: String,
    redirectUri: String,
    callbackInput: String,
    store: McpOAuthStateStore,
    httpClient: HttpClient? = null,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
): OAuthTokens {
    require(isValidOAuthRedirectUri(redirectUri)) { "Invalid OAuth redirect_uri: $redirectUri" }
    val pending = store.load(stateKey)
        ?: throw IllegalStateException("No pending MCP OAuth sign-in found for key '$stateKey'")
    val expectedState = pending.oauthState?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("Pending MCP OAuth state is missing oauthState")
    val codeVerifier = pending.codeVerifier?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("Pending MCP OAuth state is missing codeVerifier")
    val clientInfo = pending.clientInfo
        ?: throw IllegalStateException("Pending MCP OAuth state is missing clientInfo")
    val authServer = pending.authServerMetadata
        ?: throw IllegalStateException("Pending MCP OAuth state is missing authServerMetadata")
    require(isAllowedOAuthEndpoint(authServer.tokenEndpoint, allowLoopback = isLoopbackUrl(pending.serverUrl))) {
        "Refusing disallowed OAuth token endpoint for ${pending.serverUrl}: ${authServer.tokenEndpoint}"
    }
    if (pending.redirectUri != null) {
        require(pending.redirectUri == redirectUri) {
            "OAuth redirect_uri mismatch: expected '${pending.redirectUri}', got '$redirectUri'"
        }
    }
    val resource = pending.resource ?: pending.serverUrl.substringBefore('?').substringBefore('#')

    val params = parseManualOAuthCallback(callbackInput)
    val callbackState = params["state"]
    // Always enforce CSRF state verification BEFORE trusting any callback error/code parameters.
    require(constantTimeEquals(expectedState, callbackState)) { "OAuth state mismatch" }
    params["error"]?.takeIf { it.isNotBlank() }?.let { err ->
        val safeErr = sanitizeMcpOAuthErrorText(err, maxLen = 128).ifEmpty { "authorization_error" }
        val desc = params["error_description"]?.let { sanitizeMcpOAuthErrorText(it, maxLen = 256) }
            ?.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
        throw IllegalStateException("OAuth authorization failed ($safeErr$desc)")
    }
    val code = params["code"]?.takeIf { it.isNotBlank() }
        ?: throw IllegalStateException("Missing OAuth authorization code in callback input")

    return withOAuthHttpClient(httpClient) { client ->
        val tokens = exchangeOAuthCode(
            metadata = authServer,
            clientInfo = clientInfo,
            code = code,
            codeVerifier = codeVerifier,
            redirectUri = redirectUri,
            resource = resource,
            httpClient = client,
            timeoutMs = timeoutMs,
        )
        val expiresAt = tokens.expiresIn?.let { currentTimeMillis() + it * 1000L }
        store.save(
            stateKey,
            McpOAuthState(
                serverUrl = pending.serverUrl,
                clientInfo = clientInfo,
                tokens = tokens,
                tokensExpireAt = expiresAt,
                resource = resource,
                authServerMetadata = authServer,
            ),
        )
        tokens
    }
}

internal fun parseManualOAuthCallback(input: String): Map<String, String> {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) return emptyMap()
    val query = if ('?' in trimmed) {
        trimmed.substringAfter('?').substringBefore('#')
    } else {
        trimmed.substringBefore('#')
    }
    return parseOAuthQueryParams(query)
}

/**
 * Interactive loopback browser or manual 2-stage OAuth 2.1 sign-in helper for MCP HTTP servers.
 */
public suspend fun signInMcpOAuth(
    serverName: String,
    stateKey: String,
    serverUrl: String,
    store: McpOAuthStateStore,
    clientId: String? = null,
    clientSecret: String? = null,
    scope: String? = null,
    callbackPort: Int = 0,
    callbackUrl: String? = null,
    preferManualCallback: Boolean = false,
    authServerMetadataUrl: String? = null,
    httpClient: HttpClient? = null,
    onAuthorizationUrl: suspend (String) -> Unit,
    onManualCallbackPrompt: (suspend (redirectUri: String) -> String?)? = null,
    timeoutMs: Long = DEFAULT_OAUTH_HTTP_TIMEOUT_MS,
    callbackTimeoutMs: Long = DEFAULT_OAUTH_CALLBACK_TIMEOUT_MS,
): OAuthTokens {
    require(callbackPort in 0..65535) { "Invalid OAuth callbackPort: $callbackPort" }
    require(callbackTimeoutMs > 0L) { "OAuth callbackTimeoutMs must be > 0 (got $callbackTimeoutMs)" }
    if (callbackUrl != null) {
        require(isValidOAuthRedirectUri(callbackUrl)) { "Invalid OAuth callbackUrl: $callbackUrl" }
    }
    val effectiveCallbackTimeout = callbackTimeoutMs.coerceIn(1_000L, 600_000L)
    return withOAuthHttpClient(httpClient) { client ->
        val info = discoverMcpOAuthServerInfo(
            serverUrl = serverUrl,
            authServerMetadataUrl = authServerMetadataUrl,
            httpClient = client,
            timeoutMs = timeoutMs,
        )
        val pkce = generatePkce()
        val state = generateOAuthState(24)

        val callback = if (!preferManualCallback && callbackUrl == null) {
            try {
                startOAuthCallbackServer(
                    providerName = "MCP ($serverName)",
                    host = "127.0.0.1",
                    port = callbackPort,
                    path = "/callback",
                    expectedState = state,
                )
            } catch (e: UnsupportedOperationException) {
                if (onManualCallbackPrompt != null) null else throw e
            }
        } else if (!preferManualCallback && callbackUrl != null) {
            tryStartLoopbackForCallbackUrl(serverName, callbackUrl, state)
                ?: if (onManualCallbackPrompt != null) null else throw UnsupportedOperationException(
                    "Unable to start local OAuth callback listener for $callbackUrl; supply onManualCallbackPrompt.",
                )
        } else {
            null
        }

        val effectiveRedirectUri = callback?.redirectUri
            ?: callbackUrl
            ?: "http://127.0.0.1:${if (callbackPort > 0) callbackPort else 8765}/callback"

        try {
            val resolvedClient = if (!clientId.isNullOrBlank()) {
                OAuthClientInfo(clientId = clientId, clientSecret = clientSecret)
            } else {
                registerOAuthClient(info.authServer, effectiveRedirectUri, httpClient = client, timeoutMs = timeoutMs)
            }
            val effectiveScope = scope ?: info.protectedResource?.scopesSupported?.joinToString(" ")
            val authUrl = buildAuthorizationUrl(
                metadata = info.authServer,
                clientId = resolvedClient.clientId,
                redirectUri = effectiveRedirectUri,
                codeChallenge = pkce.challenge,
                state = state,
                resource = info.resource,
                scope = effectiveScope,
            )
            val existing = store.load(stateKey)
            store.save(
                stateKey,
                McpOAuthState(
                    serverUrl = serverUrl,
                    clientInfo = resolvedClient,
                    tokens = existing?.tokens,
                    tokensExpireAt = existing?.tokensExpireAt,
                    codeVerifier = pkce.verifier,
                    oauthState = state,
                    redirectUri = effectiveRedirectUri,
                    resource = info.resource,
                    authServerMetadata = info.authServer,
                ),
            )
            onAuthorizationUrl(authUrl)
            val params = if (callback != null) {
                withRealTimeout(effectiveCallbackTimeout) { callback.awaitCallback() }
            } else {
                val prompt = onManualCallbackPrompt
                    ?: throw IllegalStateException("Manual OAuth callback prompt is required when loopback server is unavailable")
                val pasted = prompt(effectiveRedirectUri)?.trim()
                    ?: throw IllegalStateException("OAuth sign-in cancelled by user")
                parseManualOAuthCallback(pasted)
            }
            val callbackState = params["state"]
            // Always enforce CSRF state verification BEFORE trusting any callback error/code parameters.
            require(constantTimeEquals(state, callbackState)) { "OAuth state mismatch" }
            params["error"]?.takeIf { it.isNotBlank() }?.let { err ->
                val safeErr = sanitizeMcpOAuthErrorText(err, maxLen = 128).ifEmpty { "authorization_error" }
                val desc = params["error_description"]?.let { sanitizeMcpOAuthErrorText(it, maxLen = 256) }
                    ?.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
                throw IllegalStateException("OAuth authorization failed ($safeErr$desc)")
            }
            val code = params["code"]?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Missing OAuth authorization code")
            val tokens = exchangeOAuthCode(
                metadata = info.authServer,
                clientInfo = resolvedClient,
                code = code,
                codeVerifier = pkce.verifier,
                redirectUri = effectiveRedirectUri,
                resource = info.resource,
                httpClient = client,
                timeoutMs = timeoutMs,
            )
            val expiresAt = tokens.expiresIn?.let { currentTimeMillis() + it * 1000L }
            store.save(
                stateKey,
                McpOAuthState(
                    serverUrl = serverUrl,
                    clientInfo = resolvedClient,
                    tokens = tokens,
                    tokensExpireAt = expiresAt,
                    resource = info.resource,
                    authServerMetadata = info.authServer,
                ),
            )
            tokens
        } finally {
            callback?.close()
        }
    }
}

private suspend fun tryStartLoopbackForCallbackUrl(
    serverName: String,
    callbackUrl: String,
    expectedState: String,
): dev.pik.ai.auth.OAuthCallbackHandle? {
    val parsed = parseAndValidateUrlHost(callbackUrl) ?: return null
    if (parsed.scheme != "http" || !isLoopbackHost(parsed.host)) return null
    if ('?' in callbackUrl || '#' in callbackUrl) return null
    val host = parsed.host.removePrefix("[").removeSuffix("]")
    val port = parsed.port ?: 80
    val path = extractPath(callbackUrl).ifEmpty { "/" }
    return runCatching {
        startOAuthCallbackServer(
            providerName = "MCP ($serverName)",
            host = host,
            port = port,
            path = path,
            expectedState = expectedState,
        )
    }.getOrNull()
}
