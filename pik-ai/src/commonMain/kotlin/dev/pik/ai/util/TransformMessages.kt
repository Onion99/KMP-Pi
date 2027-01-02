package dev.pik.ai.util

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.Message
import dev.pik.ai.model.Model
import dev.pik.ai.model.ModelInputModality
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.SystemMessage
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.ToolResultMessage
import dev.pik.ai.model.UserMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val NON_VISION_USER_IMAGE_PLACEHOLDER = "(image omitted: model does not support images)"
private const val NON_VISION_TOOL_IMAGE_PLACEHOLDER = "(tool image omitted: model does not support images)"

/**
 * Normalizes a transcript before sending it to a target [model]:
 * 1. Downgrades [ImageContent] blocks to text placeholders when [model] does not support image input.
 * 2. Strips cross-model thinking blocks, signatures, and thought signatures when replaying history
 *    across different providers/models.
 * 3. Normalizes cross-model [ToolCall.id] values via [normalizeToolCallId] and remaps matching
 *    [ToolResultMessage.toolCallId] entries consistently.
 * 4. Drops incomplete errored/aborted [AssistantMessage] turns so providers never reject partial turns.
 * 5. Inserts synthetic error [ToolResultMessage]s for orphaned [ToolCall]s interrupted by a new
 *    user/assistant turn or end of transcript (preserving intermediate [SystemMessage] ordering).
 *
 * Mirrors TS `@earendil-works/pik-ai` `transform-messages.ts`.
 */
public fun transformMessages(
    messages: List<Message>,
    model: Model,
    normalizeToolCallId: ((id: String, targetModel: Model, source: AssistantMessage) -> String)? = null,
): List<Message> {
    if (messages.isEmpty()) return emptyList()

    val supportsImages = ModelInputModality.IMAGE in model.input
    val toolCallIdMap = HashMap<String, String>()
    val usedNormalizedIds = HashSet<String>()

    // Pass 1: downgrade unsupported images, strip foreign thinking/signatures, remap tool call IDs
    val transformed = ArrayList<Message>(messages.size)
    for (rawMsg in messages) {
        when (rawMsg) {
            is SystemMessage -> transformed.add(rawMsg)
            is UserMessage -> {
                toolCallIdMap.clear()
                if (supportsImages || rawMsg.content.none { it is ImageContent }) {
                    transformed.add(rawMsg)
                } else {
                    transformed.add(
                        rawMsg.copy(
                            content = replaceImagesWithPlaceholder(rawMsg.content, NON_VISION_USER_IMAGE_PLACEHOLDER),
                        ),
                    )
                }
            }
            is ToolResultMessage -> {
                val mappedId = toolCallIdMap[rawMsg.toolCallId] ?: rawMsg.toolCallId
                val updatedContent = if (supportsImages || rawMsg.content.none { it is ImageContent }) {
                    rawMsg.content
                } else {
                    replaceImagesWithPlaceholder(rawMsg.content, NON_VISION_TOOL_IMAGE_PLACEHOLDER)
                }
                if (mappedId != rawMsg.toolCallId || updatedContent !== rawMsg.content) {
                    transformed.add(rawMsg.copy(toolCallId = mappedId, content = updatedContent))
                } else {
                    transformed.add(rawMsg)
                }
            }
            is AssistantMessage -> {
                toolCallIdMap.clear()
                if (rawMsg.stopReason == StopReason.ERROR || rawMsg.stopReason == StopReason.ABORTED) {
                    // Preserve in transformed so Pass 2 closes any prior pending calls and drops this turn
                    // without polluting toolCallIdMap with IDs from a discarded message.
                    transformed.add(rawMsg)
                    continue
                }
                val isSameModel = rawMsg.provider == model.provider &&
                    rawMsg.api == model.api &&
                    rawMsg.model == model.id
                val newContent = ArrayList<ContentBlock>(rawMsg.content.size)
                for (block in rawMsg.content) {
                    when (block) {
                        is ThinkingContent -> {
                            if (!isSameModel) continue
                            if (block.redacted == true || !block.thinkingSignature.isNullOrEmpty()) {
                                newContent.add(block)
                            } else if (block.thinking.isNotBlank()) {
                                newContent.add(block)
                            }
                        }
                        is TextContent -> {
                            if (isSameModel || block.textSignature == null) {
                                newContent.add(block)
                            } else {
                                newContent.add(TextContent(text = block.text))
                            }
                        }
                        is ToolCall -> {
                            var nextCall = if (!isSameModel && block.thoughtSignature != null) {
                                block.copy(thoughtSignature = null)
                            } else {
                                block
                            }
                            if (!isSameModel && normalizeToolCallId != null) {
                                val rawNormalized = normalizeToolCallId(block.id, model, rawMsg)
                                val uniqueNormalized = disambiguateNormalizedToolCallId(rawNormalized, usedNormalizedIds)
                                if (uniqueNormalized != block.id) {
                                    toolCallIdMap[block.id] = uniqueNormalized
                                    nextCall = nextCall.copy(id = uniqueNormalized)
                                }
                            } else {
                                usedNormalizedIds.add(nextCall.id)
                            }
                            newContent.add(nextCall)
                        }
                        else -> newContent.add(block)
                    }
                }
                transformed.add(rawMsg.copy(content = newContent))
            }
        }
    }

    // Pass 2: drop errored/aborted assistant turns, drop orphaned tool results, and synthesize missing results
    val result = ArrayList<Message>(transformed.size)
    var pendingToolCalls: List<ToolCall> = emptyList()
    val pendingToolCallIds = HashSet<String>()
    val existingToolResultIds = HashSet<String>()
    val heldSystemMessages = ArrayList<Message>()

    fun closePendingToolCalls() {
        if (pendingToolCalls.isNotEmpty()) {
            for (tc in pendingToolCalls) {
                if (tc.id !in existingToolResultIds) {
                    result.add(
                        ToolResultMessage(
                            toolCallId = tc.id,
                            toolName = tc.name,
                            content = listOf(TextContent("No result provided")),
                            isError = true,
                            timestamp = currentTimeMillis(),
                        ),
                    )
                }
            }
            pendingToolCalls = emptyList()
            pendingToolCallIds.clear()
            existingToolResultIds.clear()
        }
        if (heldSystemMessages.isNotEmpty()) {
            result.addAll(heldSystemMessages)
            heldSystemMessages.clear()
        }
    }

    for (msg in transformed) {
        when (msg) {
            is AssistantMessage -> {
                closePendingToolCalls()
                if (msg.stopReason == StopReason.ERROR || msg.stopReason == StopReason.ABORTED) {
                    continue
                }
                val calls = msg.toolCalls()
                if (calls.isNotEmpty()) {
                    pendingToolCalls = calls
                    pendingToolCallIds.clear()
                    for (tc in calls) pendingToolCallIds.add(tc.id)
                    existingToolResultIds.clear()
                }
                result.add(msg)
            }
            is ToolResultMessage -> {
                // Only emit tool results that match an active pending tool call and are not duplicates.
                if (msg.toolCallId in pendingToolCallIds && existingToolResultIds.add(msg.toolCallId)) {
                    result.add(msg)
                }
            }
            is SystemMessage -> {
                if (pendingToolCalls.isNotEmpty()) {
                    heldSystemMessages.add(msg)
                } else {
                    result.add(msg)
                }
            }
            is UserMessage -> {
                closePendingToolCalls()
                result.add(msg)
            }
        }
    }
    closePendingToolCalls()
    return result
}

private fun disambiguateNormalizedToolCallId(
    candidate: String,
    usedIds: MutableSet<String>,
    maxLen: Int = 64,
): String {
    if (usedIds.add(candidate)) return candidate
    var suffixIndex = 2
    while (true) {
        val suffix = "_$suffixIndex"
        val prefixLen = (maxLen - suffix.length).coerceAtLeast(1)
        val base = if (candidate.length > prefixLen) candidate.substring(0, prefixLen) else candidate
        val next = base + suffix
        if (usedIds.add(next)) return next
        suffixIndex++
    }
}

private fun replaceImagesWithPlaceholder(content: List<ContentBlock>, placeholder: String): List<ContentBlock> {
    val result = ArrayList<ContentBlock>(content.size)
    var prevWasPlaceholder = false
    for (block in content) {
        if (block is ImageContent) {
            if (!prevWasPlaceholder) {
                result.add(TextContent(placeholder))
                prevWasPlaceholder = true
            }
        } else {
            result.add(block)
            prevWasPlaceholder = block is TextContent && block.text == placeholder
        }
    }
    return result
}

private val SAFE_TOOL_ID_REGEX = Regex("[^A-Za-z0-9_-]")

/** Normalizes a tool call ID to `^[A-Za-z0-9_-]{1,64}$` (Anthropic / Google safe). */
public fun normalizeSafeToolCallId(id: String, maxLen: Int = 64): String {
    val cleaned = SAFE_TOOL_ID_REGEX.replace(id, "_").trimEnd('_')
    val base = cleaned.ifEmpty { "call_${shortHexId(4)}" }
    return if (base.length <= maxLen) base else base.substring(0, maxLen)
}

/**
 * Rewrites JSON Schema `const` keywords (strings/numbers/booleans) into single-value `enum` arrays
 * for Gemini's `parametersJsonSchema`, which ignores `const` but honors `enum`.
 * Copy-on-write: returns the original [element] instance unchanged when no nested `const` is rewritten.
 */
public fun rewriteConstAsEnumForGemini(element: JsonElement, isPropertyMap: Boolean = false): JsonElement = when (element) {
    is JsonArray -> {
        var out: ArrayList<JsonElement>? = null
        for (i in element.indices) {
            val child = element[i]
            val rewritten = rewriteConstAsEnumForGemini(child, isPropertyMap = false)
            if (out != null) {
                out.add(rewritten)
            } else if (rewritten !== child) {
                out = ArrayList<JsonElement>(element.size)
                for (j in 0 until i) out.add(element[j])
                out.add(rewritten)
            }
        }
        if (out != null) JsonArray(out) else element
    }
    is JsonObject -> {
        var out: LinkedHashMap<String, JsonElement>? = null
        var idx = 0
        for ((k, v) in element) {
            if (!isPropertyMap && k == "const" && v is JsonPrimitive && v !is JsonNull) {
                if (out == null) {
                    out = LinkedHashMap(element.size)
                    var copyIdx = 0
                    for ((pk, pv) in element) {
                        if (copyIdx++ >= idx) break
                        out[pk] = pv
                    }
                }
                if ("enum" !in element) {
                    out["enum"] = JsonArray(listOf(v))
                }
            } else {
                val childIsPropMap = !isPropertyMap && (k == "properties" || k == "patternProperties" || k == "\$defs" || k == "definitions")
                val rewritten = rewriteConstAsEnumForGemini(v, isPropertyMap = childIsPropMap)
                if (out != null) {
                    out[k] = rewritten
                } else if (rewritten !== v) {
                    out = LinkedHashMap(element.size)
                    var copyIdx = 0
                    for ((pk, pv) in element) {
                        if (copyIdx++ >= idx) break
                        out[pk] = pv
                    }
                    out[k] = rewritten
                }
            }
            idx++
        }
        if (out != null) JsonObject(out) else element
    }
    else -> element
}
