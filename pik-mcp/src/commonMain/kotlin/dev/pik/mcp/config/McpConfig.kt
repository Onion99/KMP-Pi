package dev.pik.mcp.config

import dev.pik.mcp.protocol.McpProtocolMode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

@Serializable
public enum class McpExposure {
    @SerialName("codemode") CODEMODE,
    @SerialName("deferred") DEFERRED,
    @SerialName("direct") DIRECT,
    @SerialName("hidden") HIDDEN,
}

@Serializable
public data class McpOAuthConfig(
    val clientId: String? = null,
    val clientSecret: String? = null,
    val callbackPort: Int? = null,
    val callbackUrl: String? = null,
    val scope: String? = null,
    val clientName: String? = null,
    val clientRegistration: String? = null, // "auto" | "dcr" | "cimd"
    val authServerMetadataUrl: String? = null,
)

@Serializable
public data class McpAuthProviderRef(
    val provider: String,
)

public sealed interface McpServerConfig {
    public val description: String?
    public val enabled: Boolean
    public val timeoutSeconds: Double
    public val protocol: McpProtocolMode
    public val exposure: McpExposure
    public val toolExposure: Map<String, McpExposure>
}

public data class McpStdioServerConfig(
    val command: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val cwd: String? = null,
    override val description: String? = null,
    override val enabled: Boolean = true,
    override val timeoutSeconds: Double = DEFAULT_MCP_TIMEOUT_SECONDS,
    override val protocol: McpProtocolMode = McpProtocolMode.AUTO,
    override val exposure: McpExposure = McpExposure.DIRECT,
    override val toolExposure: Map<String, McpExposure> = emptyMap(),
) : McpServerConfig

public data class McpHttpServerConfig(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val oauth: McpOAuthConfig? = null,
    val auth: McpAuthProviderRef? = null,
    override val description: String? = null,
    override val enabled: Boolean = true,
    override val timeoutSeconds: Double = DEFAULT_MCP_TIMEOUT_SECONDS,
    override val protocol: McpProtocolMode = McpProtocolMode.AUTO,
    override val exposure: McpExposure = McpExposure.DIRECT,
    override val toolExposure: Map<String, McpExposure> = emptyMap(),
) : McpServerConfig

public data class McpServerOverrideConfig(
    val enabled: Boolean? = null,
    val exposure: McpExposure? = null,
    val toolExposure: Map<String, McpExposure>? = null,
)

public sealed interface McpValidatedConfig {
    public data class Stdio(val config: McpStdioServerConfig) : McpValidatedConfig
    public data class Http(val config: McpHttpServerConfig) : McpValidatedConfig
    public data class Invalid(val error: String) : McpValidatedConfig
}

public const val DEFAULT_MCP_TIMEOUT_SECONDS: Double = 60.0

private val SERVER_NAME_REGEX = Regex("^[A-Za-z0-9_-]+$")

public fun isValidMcpServerName(name: String): Boolean = SERVER_NAME_REGEX.matches(name)

public fun isMcpServerOverride(raw: JsonObject): Boolean =
    raw["command"] == null && raw["url"] == null && raw["type"] == null

public fun parseMcpExposure(raw: String?): McpExposure? = when (raw?.lowercase()) {
    "codemode", "codemode-deferred" -> McpExposure.CODEMODE
    "deferred" -> McpExposure.DEFERRED
    "direct" -> McpExposure.DIRECT
    "hidden" -> McpExposure.HIDDEN
    else -> null
}

/**
 * Validates a raw MCP server entry from `mcp.json`, matching TS `@earendil-works/pik-mcp` `validateMcpServerConfig()`.
 */
public fun validateMcpServerConfig(
    name: String,
    raw: JsonObject,
    defaultExposure: McpExposure = McpExposure.DIRECT,
): McpValidatedConfig {
    if (!isValidMcpServerName(name)) {
        return McpValidatedConfig.Invalid("Invalid MCP server name '$name'. Must match ^[A-Za-z0-9_-]+$")
    }

    val type = (raw["type"] as? JsonPrimitive)?.contentOrNull?.lowercase()
    if (type == "sse") {
        return McpValidatedConfig.Invalid("Legacy 'sse' transport is not supported for '$name'; use 'http' / 'streamable-http'.")
    }

    val description = (raw["description"] as? JsonPrimitive)?.contentOrNull
    val enabled = (raw["enabled"] as? JsonPrimitive)?.booleanOrNull ?: true
    val timeout = (raw["timeout"] as? JsonPrimitive)?.doubleOrNull ?: DEFAULT_MCP_TIMEOUT_SECONDS
    if (timeout <= 0.0 || !timeout.isFinite()) {
        return McpValidatedConfig.Invalid("Invalid timeout for '$name': must be > 0 seconds")
    }
    val protocolRaw = (raw["protocol"] as? JsonPrimitive)?.contentOrNull
    val protocol = when (protocolRaw) {
        null, "auto" -> McpProtocolMode.AUTO
        "2026-07-28" -> McpProtocolMode.STATELESS_2026_07_28
        else -> return McpValidatedConfig.Invalid("Invalid protocol '$protocolRaw' for '$name'")
    }

    val exposureRaw = (raw["exposure"] as? JsonPrimitive)?.contentOrNull
    val exposure = if (exposureRaw != null) {
        parseMcpExposure(exposureRaw)
            ?: return McpValidatedConfig.Invalid("Invalid exposure '$exposureRaw' for '$name'")
    } else {
        defaultExposure
    }

    val toolExposure = LinkedHashMap<String, McpExposure>()
    val rawToolExp = raw["toolExposure"]
    if (rawToolExp != null) {
        val obj = rawToolExp as? JsonObject
            ?: return McpValidatedConfig.Invalid("toolExposure for '$name' must be an object")
        for ((k, v) in obj) {
            val parsed = parseMcpExposure((v as? JsonPrimitive)?.contentOrNull)
                ?: return McpValidatedConfig.Invalid("Invalid toolExposure value for '$name.$k'")
            toolExposure[k] = parsed
        }
    }

    val hasCommand = raw["command"] != null
    val hasUrl = raw["url"] != null
    if (hasCommand && hasUrl) {
        return McpValidatedConfig.Invalid("Server '$name' cannot specify both 'command' and 'url'")
    }

    return when {
        type == "stdio" || (type == null && hasCommand) -> {
            val command = (raw["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                ?: return McpValidatedConfig.Invalid("Stdio server '$name' requires a non-empty string 'command'")
            val args = when (val a = raw["args"]) {
                null -> emptyList()
                is JsonArray -> a.map { elem ->
                    (elem as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: return McpValidatedConfig.Invalid("Stdio server '$name' args must be strings")
                }
                else -> return McpValidatedConfig.Invalid("Stdio server '$name' args must be an array")
            }
            val env = parseStringMap(raw["env"], "$name.env")
                ?: return McpValidatedConfig.Invalid("Stdio server '$name' env must be a string map")
            val cwd = (raw["cwd"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            McpValidatedConfig.Stdio(
                McpStdioServerConfig(
                    command = command,
                    args = args,
                    env = env,
                    cwd = cwd,
                    description = description,
                    enabled = enabled,
                    timeoutSeconds = timeout,
                    protocol = protocol,
                    exposure = exposure,
                    toolExposure = toolExposure,
                ),
            )
        }
        type == "http" || type == "streamable-http" || (type == null && hasUrl) -> {
            val url = (raw["url"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
                ?: return McpValidatedConfig.Invalid("HTTP server '$name' requires a non-empty string 'url'")
            if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
                return McpValidatedConfig.Invalid("HTTP server '$name' url must start with http:// or https://")
            }
            val headers = parseStringMap(raw["headers"], "$name.headers")
                ?: return McpValidatedConfig.Invalid("HTTP server '$name' headers must be a string map")
            for ((hk, hv) in headers) {
                if (hk.isBlank() || hk.any { it == '\r' || it == '\n' || it == '\u0000' || it == ':' || it.isWhitespace() } ||
                    hv.any { it == '\r' || it == '\n' || it == '\u0000' }
                ) {
                    return McpValidatedConfig.Invalid("HTTP server '$name' contains invalid header '$hk'")
                }
            }
            val oauth = parseOAuthConfig(raw["oauth"], name)
                .getOrElse { return McpValidatedConfig.Invalid(it.message ?: "Invalid oauth config") }
            val auth = ((raw["auth"] as? JsonObject)?.get("provider") as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { McpAuthProviderRef(it) }
            McpValidatedConfig.Http(
                McpHttpServerConfig(
                    url = url,
                    headers = headers,
                    oauth = oauth,
                    auth = auth,
                    description = description,
                    enabled = enabled,
                    timeoutSeconds = timeout,
                    protocol = protocol,
                    exposure = exposure,
                    toolExposure = toolExposure,
                ),
            )
        }
        else -> McpValidatedConfig.Invalid("Server '$name' must define either 'command' (stdio) or 'url' (http)")
    }
}

private fun parseStringMap(elem: kotlinx.serialization.json.JsonElement?, label: String): Map<String, String>? {
    if (elem == null) return emptyMap()
    val obj = elem as? JsonObject ?: return null
    val out = LinkedHashMap<String, String>()
    for ((k, v) in obj) {
        val str = (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        out[k] = str
    }
    return out
}

private fun parseOAuthConfig(elem: kotlinx.serialization.json.JsonElement?, serverName: String): Result<McpOAuthConfig?> {
    if (elem == null) return Result.success(null)
    val obj = elem as? JsonObject
        ?: return Result.failure(IllegalArgumentException("oauth for '$serverName' must be an object"))
    val port = (obj["callbackPort"] as? JsonPrimitive)?.intOrNull
    if (port != null && port !in 1..65535) {
        return Result.failure(IllegalArgumentException("oauth.callbackPort for '$serverName' must be in 1..65535"))
    }
    val callbackUrl = (obj["callbackUrl"] as? JsonPrimitive)?.contentOrNull
    if (callbackUrl != null) {
        if (!isValidLoopbackCallbackUrl(callbackUrl)) {
            return Result.failure(
                IllegalArgumentException("oauth.callbackUrl for '$serverName' must be loopback http without query/fragment"),
            )
        }
    }
    val reg = (obj["clientRegistration"] as? JsonPrimitive)?.contentOrNull
    if (reg != null && reg !in setOf("auto", "dcr", "cimd")) {
        return Result.failure(IllegalArgumentException("Invalid oauth.clientRegistration '$reg' for '$serverName'"))
    }
    return Result.success(
        McpOAuthConfig(
            clientId = (obj["clientId"] as? JsonPrimitive)?.contentOrNull,
            clientSecret = (obj["clientSecret"] as? JsonPrimitive)?.contentOrNull,
            callbackPort = port,
            callbackUrl = callbackUrl,
            scope = (obj["scope"] as? JsonPrimitive)?.contentOrNull,
            clientName = (obj["clientName"] as? JsonPrimitive)?.contentOrNull,
            clientRegistration = reg,
            authServerMetadataUrl = (obj["authServerMetadataUrl"] as? JsonPrimitive)?.contentOrNull,
        ),
    )
}

internal fun isValidLoopbackCallbackUrl(url: String): Boolean {
    if ('?' in url || '#' in url || url.any { it.isWhitespace() }) return false
    val lower = url.lowercase()
    if (!lower.startsWith("http://")) return false
    val rest = lower.substring("http://".length)
    val slashIdx = rest.indexOf('/')
    val authority = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
    if ('@' in authority) return false
    val portSuffix = when {
        authority.startsWith("[::1]") -> authority.substring("[::1]".length)
        authority.startsWith("localhost") -> authority.substring("localhost".length)
        authority.startsWith("127.0.0.1") -> authority.substring("127.0.0.1".length)
        else -> return false
    }
    if (portSuffix.isEmpty()) return true
    if (!portSuffix.startsWith(':')) return false
    val portNum = portSuffix.substring(1).toIntOrNull() ?: return false
    return portNum in 1..65535
}
