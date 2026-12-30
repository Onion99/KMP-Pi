package dev.pik.coding.tools

import dev.pik.agent.AgentToolResult
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.TextContent
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.sanitizeTempFileComponent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Safety net for custom, MCP, or built-in tool results ensuring no single tool invocation can flood
 * the LLM context window beyond [maxBytes]. Oversized text payloads are middle-truncated and spilled
 * to a temporary file on [fs] with a recovery hint, and oversized image payloads are rejected cleanly.
 */
public object OutputGuard {
    public const val DEFAULT_GUARD_MAX_BYTES: Int = 100 * 1024
    public const val DEFAULT_MAX_IMAGE_BASE64_BYTES: Int = 14 * 1024 * 1024 // ~10 MiB raw image

    public fun guardResult(
        toolName: String,
        result: AgentToolResult,
        fs: FileSystem,
        maxBytes: Int = DEFAULT_GUARD_MAX_BYTES,
        maxImageBase64Bytes: Int = DEFAULT_MAX_IMAGE_BASE64_BYTES,
    ): AgentToolResult {
        if (maxBytes <= 0 || result.content.isEmpty()) return result
        val maxBytesLong = maxBytes.toLong()
        val maxImageBytesLong = maxImageBase64Bytes.toLong()
        var totalTextBytes = 0L
        var totalImageBytes = 0L
        var hasOversizedImage = false
        for (block in result.content) {
            when (block) {
                is TextContent -> totalTextBytes += utf8ByteLength(block.text).toLong()
                is ImageContent -> {
                    totalImageBytes += block.data.length.toLong()
                    if (maxImageBytesLong > 0L && totalImageBytes > maxImageBytesLong) {
                        hasOversizedImage = true
                    }
                }
                else -> Unit
            }
        }
        if (totalTextBytes <= maxBytesLong && !hasOversizedImage) return result

        val textParts = mutableListOf<String>()
        val otherBlocks = mutableListOf<ContentBlock>()
        var keptImageBytes = 0L
        var droppedImages = 0
        for (block in result.content) {
            when (block) {
                is TextContent -> textParts += block.text
                is ImageContent -> {
                    val imgLen = block.data.length.toLong()
                    if (maxImageBytesLong > 0L && keptImageBytes + imgLen > maxImageBytesLong) {
                        droppedImages++
                    } else {
                        keptImageBytes += imgLen
                        otherBlocks += block
                    }
                }
                else -> otherBlocks += block
            }
        }

        val combined = textParts.joinToString("\n")
        val finalBlocks = mutableListOf<ContentBlock>()
        var spillPath: String? = null
        if (totalTextBytes > maxBytesLong) {
            val safeToolName = sanitizeTempFileComponent(toolName, "tool")
            spillPath = runCatching {
                val path = fs.createTempFile("pik-tool-$safeToolName-", ".log")
                fs.writePrivateText(path, combined)
                path
            }.getOrNull()

            val headBudget = (maxBytes / 2).coerceAtLeast(1024)
            val tailBudget = (maxBytes - headBudget).coerceAtLeast(1024)
            val head = takeLeadingUtf8(combined, headBudget)
            val tail = takeTrailingUtf8(combined, tailBudget, minStart = head.length)
            val omittedChars = (combined.length - head.length - tail.length).coerceAtLeast(0)

            val guardedText = buildString {
                append(head)
                append("\n\n[OutputGuard: $toolName output exceeded ${formatSize(maxBytes)} (${formatSize(totalTextBytes)} total); ")
                append("omitted $omittedChars chars.")
                if (spillPath != null) {
                    append(" Full output saved to: $spillPath")
                }
                append("]\n\n")
                append(tail)
            }
            finalBlocks += TextContent(guardedText)
        } else if (combined.isNotEmpty()) {
            finalBlocks += TextContent(combined)
        }
        if (droppedImages > 0) {
            finalBlocks += TextContent(
                "[OutputGuard: omitted $droppedImages oversized image block(s) from $toolName (exceeded ${formatSize(maxImageBase64Bytes)} encoded limit)]",
            )
        }
        finalBlocks.addAll(otherBlocks)

        val mergedDetails = buildJsonObject {
            val prev = result.details as? JsonObject
            if (prev != null) {
                for ((k, v) in prev) put(k, v)
            }
            put("outputGuarded", true)
            if (totalTextBytes > maxBytes) put("originalBytes", totalTextBytes)
            if (droppedImages > 0) put("droppedImages", droppedImages)
            spillPath?.let { put("fullOutputPath", it) }
        }

        return result.copy(
            content = finalBlocks,
            details = mergedDetails,
        )
    }

    private fun takeLeadingUtf8(text: String, maxBytes: Int): String {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val charBytes = utf8CharByteSize(text, i)
            val step = if (text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) 2 else 1
            if (bytes + charBytes > maxBytes) break
            bytes += charBytes
            i += step
        }
        return text.substring(0, i)
    }

    private fun takeTrailingUtf8(text: String, maxBytes: Int, minStart: Int): String {
        var bytes = 0
        var i = text.length
        while (i > minStart) {
            val step = if (i >= 2 && text[i - 1].isLowSurrogate() && text[i - 2].isHighSurrogate()) 2 else 1
            val start = i - step
            val charBytes = utf8CharByteSize(text, start)
            if (bytes + charBytes > maxBytes) break
            bytes += charBytes
            i = start
        }
        return text.substring(i)
    }

    private fun utf8CharByteSize(s: String, index: Int): Int {
        val c = s[index].code
        return when {
            c <= 0x7F -> 1
            c <= 0x7FF -> 2
            s[index].isHighSurrogate() && index + 1 < s.length && s[index + 1].isLowSurrogate() -> 4
            else -> 3
        }
    }
}
