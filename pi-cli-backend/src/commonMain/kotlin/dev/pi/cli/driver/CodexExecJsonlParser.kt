package dev.pi.cli.driver

import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.StopReason
import dev.pi.ai.model.Usage
import dev.pi.cli.normalize.CliEventAssembler
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Fallback JSONL event parser for `codex exec --json` and `codex exec resume --json`.
 */
public class CodexExecJsonlParser(
    private val assembler: CliEventAssembler,
) {
    public var threadId: String? = null
        private set
    public var terminalStopReason: StopReason? = null
        private set
    public var terminalError: String? = null
        private set

    private val seenTextByItem = HashMap<String, String>()
    private val seenReasoningByItem = HashMap<String, String>()
    private val seenToolOutputByItem = HashMap<String, String>()
    private val startedTools = HashSet<String>()

    /**
     * O(1) monotonic prefix check for large cumulative snapshots: verifies head + tail anchors of [prev]
     * inside [current] to avoid O(K * L) full-string `startsWith` scans while detecting rewrites/truncations.
     */
    private fun extendsPrevious(current: String, prev: String): Boolean {
        val pLen = prev.length
        if (pLen == 0) return true
        if (current.length < pLen) return false
        if (pLen <= 128) return current.startsWith(prev)
        val anchor = 64
        return current.regionMatches(0, prev, 0, anchor) &&
            current.regionMatches(pLen - anchor, prev, pLen - anchor, anchor)
    }

    public suspend fun feedLine(rawLine: String) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return
        val obj = runCatching { PiAiJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return
        val type = obj.str("type") ?: return

        when (type) {
            "thread.started" -> {
                obj.str("thread_id")?.let { threadId = it }
            }
            "turn.started" -> Unit
            "item.started", "item.updated", "item.completed" -> {
                val item = obj["item"] as? JsonObject ?: return
                handleItem(type, item)
            }
            "turn.completed" -> {
                val usageObj = obj["usage"] as? JsonObject
                if (usageObj != null) {
                    val input = usageObj.lng("input_tokens") ?: 0L
                    val cached = usageObj.lng("cached_input_tokens") ?: 0L
                    val output = usageObj.lng("output_tokens") ?: 0L
                    assembler.updateUsage(
                        Usage(
                            input = input,
                            output = output,
                            cacheRead = cached,
                            totalTokens = input + output,
                        ),
                    )
                }
                terminalStopReason = StopReason.STOP
            }
            "turn.failed", "error" -> {
                val errObj = obj["error"] as? JsonObject
                terminalError = errObj?.str("message") ?: obj.str("message") ?: "Codex exec failed"
                terminalStopReason = StopReason.ERROR
            }
        }
    }

    private suspend fun handleItem(eventType: String, item: JsonObject) {
        val id = item.str("id") ?: "item_${startedTools.size + seenTextByItem.size}"
        val itemType = item.str("type") ?: return
        when (itemType) {
            "reasoning" -> {
                val text = item.str("text").orEmpty()
                val prev = seenReasoningByItem[id].orEmpty()
                if (text.length > prev.length && extendsPrevious(text, prev)) {
                    assembler.onThinkingDelta(text.substring(prev.length))
                    seenReasoningByItem[id] = text
                } else if (text.isNotEmpty() && text != prev) {
                    assembler.onThinkingDelta(text)
                    seenReasoningByItem[id] = text
                }
            }
            "agent_message" -> {
                val text = item.str("text").orEmpty()
                val prev = seenTextByItem[id].orEmpty()
                if (text.length > prev.length && extendsPrevious(text, prev)) {
                    assembler.onTextDelta(text.substring(prev.length))
                    seenTextByItem[id] = text
                } else if (text.isNotEmpty() && text != prev) {
                    assembler.onTextDelta(text)
                    seenTextByItem[id] = text
                }
            }
            "command_execution" -> {
                if (startedTools.add(id)) {
                    val args = buildJsonObject {
                        item.str("command")?.let { put("command", it) }
                    }
                    assembler.onToolStart(callId = id, rawName = "commandExecution", rawArgs = args)
                }
                val agg = item.str("aggregated_output").orEmpty()
                if (eventType == "item.updated" && agg.isNotEmpty()) {
                    val prev = seenToolOutputByItem[id]
                    if (prev == null) {
                        seenToolOutputByItem[id] = agg
                        assembler.onToolUpdate(callId = id, outputDelta = agg)
                    } else if (agg.length > prev.length && extendsPrevious(agg, prev)) {
                        val delta = agg.substring(prev.length)
                        seenToolOutputByItem[id] = agg
                        assembler.onToolUpdate(callId = id, outputDelta = delta)
                    } else if (agg != prev) {
                        seenToolOutputByItem[id] = agg
                        assembler.onToolUpdate(callId = id, outputDelta = agg, replaceOutput = true)
                    }
                } else if (eventType == "item.completed") {
                    seenToolOutputByItem.remove(id)
                    val exitCode = item.intVal("exit_code")
                    val status = item.str("status")
                    val isErr = status == "failed" || (exitCode != null && exitCode != 0)
                    assembler.onToolEnd(callId = id, output = agg, isError = isErr, exitCode = exitCode)
                }
            }
            "file_change" -> {
                val changes = item["changes"] as? JsonArray
                if (startedTools.add(id)) {
                    val args = buildJsonObject {
                        if (changes != null) put("changes", changes)
                    }
                    assembler.onToolStart(callId = id, rawName = "fileChange", rawArgs = args)
                }
                if (eventType == "item.completed") {
                    val status = item.str("status")
                    val summary = changes?.joinToString("\n") { el ->
                        val c = el as? JsonObject
                        "${c?.str("kind") ?: "edit"} ${c?.str("path") ?: ""}"
                    }.orEmpty()
                    assembler.onToolEnd(callId = id, output = summary, isError = status == "failed")
                }
            }
            "mcp_tool_call" -> {
                if (startedTools.add(id)) {
                    val args = buildJsonObject {
                        item.str("server")?.let { put("server", it) }
                        item.str("tool")?.let { put("tool", it) }
                        item["arguments"]?.let { put("arguments", it) }
                    }
                    assembler.onToolStart(callId = id, rawName = "mcpToolCall", rawArgs = args)
                }
                if (eventType == "item.completed") {
                    val status = item.str("status")
                    val out = item["result"]?.toString() ?: item["error"]?.toString().orEmpty()
                    assembler.onToolEnd(callId = id, output = out, isError = status == "failed")
                }
            }
            "web_search" -> {
                if (startedTools.add(id)) {
                    val args = buildJsonObject {
                        item.str("query")?.let { put("query", it) }
                    }
                    assembler.onToolStart(callId = id, rawName = "webSearch", rawArgs = args)
                }
                if (eventType == "item.completed") {
                    assembler.onToolEnd(callId = id, output = item.str("query").orEmpty(), isError = false)
                }
            }
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.intVal(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
}
