package dev.pik.mcp.protocol

import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.TextContent
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.ceil

public const val MCP_OUTPUT_MAX_BYTES: Int = 20 * 1024

@Serializable
public data class McpContentAnnotations(
    val audience: List<String>? = null,
    val priority: Double? = null,
    val lastModified: String? = null,
)

@Serializable
public data class McpResourceContents(
    val uri: String,
    val mimeType: String? = null,
    val text: String? = null,
    val blob: String? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

@Serializable
public sealed interface McpContentBlock {
    @Serializable
    @SerialName("text")
    public data class Text(
        val text: String,
        val annotations: McpContentAnnotations? = null,
        @SerialName("_meta")
        val meta: JsonObject? = null,
    ) : McpContentBlock

    @Serializable
    @SerialName("image")
    public data class Image(
        val data: String,
        val mimeType: String,
        val annotations: McpContentAnnotations? = null,
        @SerialName("_meta")
        val meta: JsonObject? = null,
    ) : McpContentBlock

    @Serializable
    @SerialName("audio")
    public data class Audio(
        val data: String,
        val mimeType: String,
        val annotations: McpContentAnnotations? = null,
        @SerialName("_meta")
        val meta: JsonObject? = null,
    ) : McpContentBlock

    @Serializable
    @SerialName("resource_link")
    public data class ResourceLink(
        val uri: String,
        val name: String,
        val title: String? = null,
        val description: String? = null,
        val mimeType: String? = null,
        val size: Long? = null,
        val annotations: McpContentAnnotations? = null,
        @SerialName("_meta")
        val meta: JsonObject? = null,
    ) : McpContentBlock

    @Serializable
    @SerialName("resource")
    public data class EmbeddedResource(
        val resource: McpResourceContents,
        val annotations: McpContentAnnotations? = null,
        @SerialName("_meta")
        val meta: JsonObject? = null,
    ) : McpContentBlock
}

@Serializable
public data class CallToolResult(
    val content: List<McpContentBlock> = emptyList(),
    val structuredContent: JsonElement? = null,
    val isError: Boolean? = null,
    @SerialName("_meta")
    val meta: JsonObject? = null,
)

/**
 * Converts a raw MCP [CallToolResult] into LLM-ready [ContentBlock]s (`TextContent` / `ImageContent`),
 * matching TS `@earendil-works/pik-mcp` `toLlmContent()`.
 */
public fun toLlmContent(result: CallToolResult): List<ContentBlock> {
    if (result.content.isEmpty() && result.structuredContent != null) {
        val json = PikAiJson.encodeToString(JsonElement.serializer(), result.structuredContent)
        return listOf(TextContent(json))
    }
    val out = mutableListOf<ContentBlock>()
    for (block in result.content) {
        when (block) {
            is McpContentBlock.Text -> out += TextContent(block.text)
            is McpContentBlock.Image -> out += ImageContent(data = block.data, mimeType = block.mimeType)
            is McpContentBlock.Audio -> out += TextContent("[audio ${block.mimeType} omitted]")
            is McpContentBlock.ResourceLink -> out += TextContent("${block.title ?: block.name}: ${block.uri}")
            is McpContentBlock.EmbeddedResource -> {
                val res = block.resource
                when {
                    res.text != null -> out += TextContent(res.text)
                    res.blob != null && res.mimeType?.startsWith("image/", ignoreCase = true) == true ->
                        out += ImageContent(data = res.blob, mimeType = res.mimeType)
                    res.blob != null ->
                        out += TextContent("[binary resource ${res.uri} (${res.mimeType ?: "application/octet-stream"}) omitted]")
                }
            }
        }
    }
    return out
}

/**
 * Richer model content converter that formats resource links with [readResourceTool] hints,
 * decodes text-MIME blobs inline, and optionally persists large binary blobs via [saveOutput].
 */
@OptIn(ExperimentalEncodingApi::class)
public suspend fun toMcpModelContent(
    server: String,
    result: CallToolResult,
    readResourceTool: String = "read_mcp_resource",
    saveOutput: (suspend (bytes: ByteArray, ext: String) -> String)? = null,
): List<ContentBlock> {
    if (result.content.isEmpty() && result.structuredContent != null) {
        val json = PikAiJson.encodeToString(JsonElement.serializer(), result.structuredContent)
        return listOf(TextContent(json))
    }
    val out = mutableListOf<ContentBlock>()
    for (block in result.content) {
        when (block) {
            is McpContentBlock.Text -> out += TextContent(block.text)
            is McpContentBlock.Image -> out += ImageContent(data = block.data, mimeType = block.mimeType)
            is McpContentBlock.Audio -> out += TextContent("[audio ${block.mimeType} omitted]")
            is McpContentBlock.ResourceLink -> {
                val label = block.title ?: block.name
                val metaParts = buildList {
                    block.mimeType?.let { add(it) }
                    block.size?.let { add("$it bytes") }
                }
                val metaStr = if (metaParts.isNotEmpty()) " (${metaParts.joinToString(", ")})" else ""
                val descStr = block.description?.takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                out += TextContent(
                    "[Resource ${block.uri} \"$label\"$metaStr$descStr. Read it with $readResourceTool (server \"$server\")]",
                )
            }
            is McpContentBlock.EmbeddedResource -> {
                val res = block.resource
                when {
                    res.text != null -> out += TextContent(res.text)
                    res.blob != null && res.mimeType?.startsWith("image/", ignoreCase = true) == true ->
                        out += ImageContent(data = res.blob, mimeType = res.mimeType)
                    res.blob != null && isTextMimeType(res.mimeType) -> {
                        val decoded = runCatching { Base64.decode(res.blob).decodeToString() }.getOrNull()
                        if (decoded != null) out += TextContent(decoded)
                        else out += TextContent("[binary resource ${res.uri} (${res.mimeType}) omitted]")
                    }
                    res.blob != null -> {
                        val decodedBytes = runCatching { Base64.decode(res.blob) }.getOrNull()
                        if (decodedBytes != null && saveOutput != null) {
                            val ext = extractUriExtension(res.uri) ?: ".bin"
                            val savedPath = saveOutput(decodedBytes, ext)
                            out += TextContent(
                                "[Binary resource ${res.uri} (${res.mimeType ?: "application/octet-stream"}, ${decodedBytes.size} bytes) saved to $savedPath]",
                            )
                        } else {
                            out += TextContent(
                                "[binary resource ${res.uri} (${res.mimeType ?: "application/octet-stream"}) omitted]",
                            )
                        }
                    }
                }
            }
        }
    }
    return out
}

/**
 * Enforces [maxBytes] (default 20 KiB) UTF-8 limit on combined text blocks using middle-truncation,
 * matching TS `@earendil-works/pik-mcp` `limitMcpContent()`.
 */
public suspend fun limitMcpContent(
    content: List<ContentBlock>,
    maxBytes: Int = MCP_OUTPUT_MAX_BYTES,
    saveOutput: (suspend (text: String, ext: String) -> String)? = null,
): List<ContentBlock> {
    val textBlocks = content.filterIsInstance<TextContent>()
    val otherBlocks = content.filterNot { it is TextContent }
    if (textBlocks.isEmpty()) return content

    val combined = if (textBlocks.size == 1) {
        textBlocks[0].text
    } else {
        textBlocks.joinToString("\n") { it.text }
    }
    val rawByteLen = utf8ByteLength(combined)
    if (rawByteLen <= maxBytes) {
        return content
    }

    val halfBudget = (maxBytes / 2).coerceAtLeast(1)
    val head = takeLeadingUtf8(combined, halfBudget)
    val tail = takeTrailingUtf8(combined, halfBudget, minStartIndex = head.length)
    val truncatedChars = (combined.length - head.length - tail.length).coerceAtLeast(0)
    val originalTokens = ceil(rawByteLen / 4.0).toInt()
    val totalLines = combined.count { it == '\n' } + 1
    val savedPath = saveOutput?.invoke(combined, ".txt")

    val truncatedText = buildString {
        append("Warning: truncated output (original token count: $originalTokens)\n")
        append("Total output lines: $totalLines\n")
        append(head)
        append("\n…$truncatedChars chars truncated…\n")
        append(tail)
        if (savedPath != null) {
            append("\n\n[Full output: $savedPath (read it with offset/limit)]")
        }
    }
    return listOf(TextContent(truncatedText)) + otherBlocks
}

private fun isTextMimeType(mime: String?): Boolean {
    if (mime == null) return false
    val lower = mime.substringBefore(';').trim().lowercase()
    return lower.startsWith("text/") ||
        lower == "application/json" ||
        lower.endsWith("+json") ||
        lower.endsWith("+xml") ||
        lower == "application/xml"
}

private fun extractUriExtension(uri: String): String? {
    val path = uri.substringBefore('?').substringBefore('#')
    val name = path.substringAfterLast('/')
    val dot = name.lastIndexOf('.')
    if (dot <= 0 || dot == name.lastIndex) return null
    val ext = name.substring(dot)
    return if (ext.length in 2..10 && ext.drop(1).all { it.isLetterOrDigit() }) ext else null
}

private fun takeLeadingUtf8(text: String, maxBytes: Int): String {
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val nextI = if (text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) i + 2 else i + 1
        val charBytes = utf8Size(text, i, nextI)
        if (bytes + charBytes > maxBytes) break
        bytes += charBytes
        i = nextI
    }
    return text.substring(0, i)
}

private fun takeTrailingUtf8(text: String, maxBytes: Int, minStartIndex: Int = 0): String {
    var bytes = 0
    var i = text.length
    while (i > minStartIndex) {
        val prevI = if (text[i - 1].isLowSurrogate() && i - 2 >= minStartIndex && text[i - 2].isHighSurrogate()) i - 2 else i - 1
        val charBytes = utf8Size(text, prevI, i)
        if (bytes + charBytes > maxBytes) break
        bytes += charBytes
        i = prevI
    }
    return if (i == 0) text else text.substring(i)
}

private fun utf8Size(text: String, start: Int, end: Int): Int {
    if (end - start == 2) return 4
    val c = text[start].code
    return when {
        c < 0x80 -> 1
        c < 0x800 -> 2
        else -> 3
    }
}

internal fun utf8ByteLength(text: CharSequence): Int {
    var bytes = 0
    var i = 0
    val len = text.length
    while (i < len) {
        val c = text[i]
        if (c.code < 0x80) {
            bytes += 1
            i += 1
        } else if (c.code < 0x800) {
            bytes += 2
            i += 1
        } else if (c.isHighSurrogate() && i + 1 < len && text[i + 1].isLowSurrogate()) {
            bytes += 4
            i += 2
        } else {
            bytes += 3
            i += 1
        }
    }
    return bytes
}
