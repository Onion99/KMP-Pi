package dev.pik.cli.driver

import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.Usage
import dev.pik.cli.normalize.CliEventAssembler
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

    private class RawStringCursor(
        var rawLen: Int,
        var headAnchor: String,
        var midOffset: Int,
        var midAnchor: String,
        var tailAnchor: String,
    )

    private val seenTextByItem = HashMap<String, String>()
    private val seenReasoningByItem = HashMap<String, String>()
    private val seenToolOutputByItem = HashMap<String, String>()
    private val rawTextCursors = HashMap<String, RawStringCursor>()
    private val rawReasoningCursors = HashMap<String, RawStringCursor>()
    private val rawToolOutputCursors = HashMap<String, RawStringCursor>()
    private val fastEmittedToolOutputIds = HashSet<String>()
    private val fastEmittedTextIds = HashSet<String>()
    private val fastEmittedReasoningIds = HashSet<String>()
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
        val start = skipJsonWs(rawLine, 0, rawLine.length)
        var end = rawLine.length
        while (end > start && isJsonWs(rawLine[end - 1])) end--
        if (start >= end || rawLine[start] != '{') return

        // Zero-DOM fast path for high-frequency cumulative `item.updated` (and text/reasoning `item.completed`) frames:
        // avoids O(K^2 * S) full JsonObject DOM parsing and prefix re-unescaping across hundreds of growing updates.
        if (tryFastCumulativeItemFrame(rawLine, start, end)) return

        val trimmed = if (start == 0 && end == rawLine.length) rawLine else rawLine.substring(start, end)
        val obj = runCatching { PikAiJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return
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
                    val rawInput = usageObj.lng("input_tokens") ?: 0L
                    val cached = usageObj.lng("cached_input_tokens") ?: 0L
                    val output = usageObj.lng("output_tokens") ?: 0L
                    val uncachedInput = (rawInput - cached).coerceAtLeast(0L)
                    assembler.updateUsage(
                        Usage(
                            input = uncachedInput,
                            output = output,
                            cacheRead = cached,
                            totalTokens = rawInput + output,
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

    private suspend fun tryFastCumulativeItemFrame(line: String, start: Int, end: Int): Boolean {
        var eventType: String? = null
        var sawItem = false
        var id: String? = null
        var itemType: String? = null
        var commandVal: String? = null
        var payloadStart = -1
        var payloadEnd = -1
        var payloadWasTextKey = false
        var statusVal: String? = null
        var exitCodeVal: Int? = null
        var sawExitCode = false

        var pos = skipJsonWs(line, start + 1, end)
        if (pos >= end || line[pos] == '}') return false
        while (pos < end) {
            if (line[pos] != '"') return false
            val keyStart = pos + 1
            val keyEnd = findRawJsonStringEnd(line, keyStart, end)
            if (keyEnd < 0) return false
            val keyLen = keyEnd - keyStart
            val colon = skipJsonWs(line, keyEnd + 1, end)
            if (colon >= end || line[colon] != ':') return false
            val valStart = skipJsonWs(line, colon + 1, end)
            if (valStart >= end) return false

            val valEnd: Int
            if (keyLen == 4 && line.regionMatches(keyStart, "type", 0, 4)) {
                if (line[valStart] != '"') return false
                val qEnd = findRawJsonStringEnd(line, valStart + 1, end)
                if (qEnd < 0) return false
                valEnd = qEnd + 1
                val vLen = qEnd - (valStart + 1)
                eventType = when {
                    vLen == 12 && line.regionMatches(valStart + 1, "item.updated", 0, 12) -> "item.updated"
                    vLen == 14 && line.regionMatches(valStart + 1, "item.completed", 0, 14) -> "item.completed"
                    else -> return false
                }
            } else if (keyLen == 4 && line.regionMatches(keyStart, "item", 0, 4)) {
                if (line[valStart] != '{') return false
                sawItem = true
                // Single-pass descent directly into `item` (no pre-scan of the whole 250KB object!)
                var ipos = skipJsonWs(line, valStart + 1, end)
                if (ipos >= end || line[ipos] == '}') return false
                var itemClosedAt = -1
                while (ipos < end) {
                    if (line[ipos] != '"') return false
                    val kStart = ipos + 1
                    val kEnd = findRawJsonStringEnd(line, kStart, end)
                    if (kEnd < 0) return false
                    val kLen = kEnd - kStart
                    val icolon = skipJsonWs(line, kEnd + 1, end)
                    if (icolon >= end || line[icolon] != ':') return false
                    val ivStart = skipJsonWs(line, icolon + 1, end)
                    if (ivStart >= end) return false

                    val ivEnd: Int
                    val isAggKey = kLen == 17 && line.regionMatches(kStart, "aggregated_output", 0, 17)
                    val isTextKey = kLen == 4 && line.regionMatches(kStart, "text", 0, 4)
                    if ((isAggKey || isTextKey) && line[ivStart] == '"') {
                        val pStart = ivStart + 1
                        val jumpCursor = id?.let { curId ->
                            if (isAggKey) {
                                rawToolOutputCursors[curId]
                            } else {
                                when (itemType) {
                                    "agent_message" -> rawTextCursors[curId]
                                    "reasoning" -> rawReasoningCursors[curId]
                                    else -> rawTextCursors[curId] ?: rawReasoningCursors[curId]
                                }
                            }
                        } ?: findKeyOrderJumpCursor(line, pStart, end, isAggKey, itemType)
                        val qEnd = if (jumpCursor != null && jumpCursor.rawLen > 0 &&
                            pStart + jumpCursor.rawLen < end &&
                            rawExtendsCursorAtOffset(line, pStart, jumpCursor)
                        ) {
                            // O(1) jump over already-seen prefix; scan ONLY the new delta!
                            findRawJsonStringEnd(line, pStart + jumpCursor.rawLen, end)
                        } else {
                            findRawJsonStringEnd(line, pStart, end)
                        }
                        if (qEnd < 0) return false
                        payloadStart = pStart
                        payloadEnd = qEnd
                        payloadWasTextKey = isTextKey
                        ivEnd = qEnd + 1
                    } else {
                        ivEnd = skipJsonValue(line, ivStart, end)
                        if (ivEnd < 0) return false
                        when {
                            kLen == 2 && line.regionMatches(kStart, "id", 0, 2) && line[ivStart] == '"' -> {
                                id = unescapeJsonSlice(line, ivStart + 1, ivEnd - 1)
                            }
                            kLen == 4 && line.regionMatches(kStart, "type", 0, 4) && line[ivStart] == '"' -> {
                                val tLen = (ivEnd - 1) - (ivStart + 1)
                                itemType = when {
                                    tLen == 17 && line.regionMatches(ivStart + 1, "command_execution", 0, 17) -> "command_execution"
                                    tLen == 13 && line.regionMatches(ivStart + 1, "agent_message", 0, 13) -> "agent_message"
                                    tLen == 9 && line.regionMatches(ivStart + 1, "reasoning", 0, 9) -> "reasoning"
                                    else -> return false
                                }
                            }
                            kLen == 7 && line.regionMatches(kStart, "command", 0, 7) && line[ivStart] == '"' -> {
                                commandVal = unescapeJsonSlice(line, ivStart + 1, ivEnd - 1)
                            }
                            kLen == 6 && line.regionMatches(kStart, "status", 0, 6) && line[ivStart] == '"' -> {
                                statusVal = unescapeJsonSlice(line, ivStart + 1, ivEnd - 1)
                            }
                            kLen == 9 && line.regionMatches(kStart, "exit_code", 0, 9) -> {
                                sawExitCode = true
                                val rawNum = line.substring(ivStart, ivEnd).trim()
                                if (rawNum != "null") exitCodeVal = rawNum.toIntOrNull() ?: return false
                            }
                        }
                    }

                    ipos = skipJsonWs(line, ivEnd, end)
                    if (ipos >= end) return false
                    when (line[ipos]) {
                        ',' -> ipos = skipJsonWs(line, ipos + 1, end)
                        '}' -> {
                            itemClosedAt = ipos + 1
                            break
                        }
                        else -> return false
                    }
                }
                if (itemClosedAt < 0) return false
                valEnd = itemClosedAt
            } else {
                valEnd = skipJsonValue(line, valStart, end)
                if (valEnd < 0) return false
            }

            pos = skipJsonWs(line, valEnd, end)
            if (pos >= end) return false
            when (line[pos]) {
                ',' -> pos = skipJsonWs(line, pos + 1, end)
                '}' -> {
                    pos = skipJsonWs(line, pos + 1, end)
                    if (pos != end) return false
                    break
                }
                else -> return false
            }
        }
        val evType = eventType ?: return false
        if (!sawItem) return false
        val resolvedId = id ?: return false
        val resolvedType = itemType ?: return false
        if (resolvedType == "command_execution" && payloadWasTextKey) {
            payloadStart = -1
            payloadEnd = -1
        }

        when (resolvedType) {
            "command_execution" -> {
                if (evType == "item.completed") {
                    val agg = if (payloadStart >= 0) unescapeJsonSlice(line, payloadStart, payloadEnd) else ""
                    if (startedTools.add(resolvedId)) {
                        val args = buildJsonObject { commandVal?.let { put("command", it) } }
                        assembler.onToolStart(callId = resolvedId, rawName = "commandExecution", rawArgs = args)
                    }
                    rawToolOutputCursors.remove(resolvedId)
                    seenToolOutputByItem.remove(resolvedId)
                    fastEmittedToolOutputIds.remove(resolvedId)
                    val isErr = statusVal == "failed" || (sawExitCode && exitCodeVal != null && exitCodeVal != 0)
                    assembler.onToolEnd(callId = resolvedId, output = agg, isError = isErr, exitCode = exitCodeVal)
                    return true
                }
                if (startedTools.add(resolvedId)) {
                    val args = buildJsonObject { commandVal?.let { put("command", it) } }
                    assembler.onToolStart(callId = resolvedId, rawName = "commandExecution", rawArgs = args)
                }
                if (payloadStart < 0 || payloadEnd <= payloadStart) return true
                val rawLen = payloadEnd - payloadStart
                val cursor = rawToolOutputCursors[resolvedId]
                if (cursor == null && seenToolOutputByItem[resolvedId] == null && resolvedId !in fastEmittedToolOutputIds) {
                    val decoded = unescapeJsonSlice(line, payloadStart, payloadEnd)
                    rawToolOutputCursors[resolvedId] = createRawCursor(line, payloadStart, payloadEnd)
                    fastEmittedToolOutputIds.add(resolvedId)
                    assembler.onToolUpdate(callId = resolvedId, outputDelta = decoded)
                    return true
                }
                if (cursor != null && rawExtendsCursor(line, payloadStart, rawLen, cursor)) {
                    if (rawLen > cursor.rawLen) {
                        val delta = unescapeJsonSlice(line, payloadStart + cursor.rawLen, payloadEnd)
                        updateRawCursor(cursor, line, payloadStart, payloadEnd)
                        if (delta.isNotEmpty()) assembler.onToolUpdate(callId = resolvedId, outputDelta = delta)
                    }
                    return true
                }
                // Non-monotonic rewrite: fall back cleanly (keep fastEmittedToolOutputIds so handleItem uses replaceOutput=true)
                rawToolOutputCursors.remove(resolvedId)
                return false
            }
            "agent_message", "reasoning" -> {
                val isReasoning = resolvedType == "reasoning"
                val cursorMap = if (isReasoning) rawReasoningCursors else rawTextCursors
                val seenMap = if (isReasoning) seenReasoningByItem else seenTextByItem
                val fastEmittedSet = if (isReasoning) fastEmittedReasoningIds else fastEmittedTextIds
                if (payloadStart >= 0 && payloadEnd > payloadStart) {
                    val rawLen = payloadEnd - payloadStart
                    val cursor = cursorMap[resolvedId]
                    if (cursor == null && seenMap[resolvedId] == null && resolvedId !in fastEmittedSet) {
                        val decoded = unescapeJsonSlice(line, payloadStart, payloadEnd)
                        if (evType != "item.completed") {
                            cursorMap[resolvedId] = createRawCursor(line, payloadStart, payloadEnd)
                            if (decoded.isNotEmpty()) fastEmittedSet.add(resolvedId)
                        }
                        if (decoded.isNotEmpty()) {
                            if (isReasoning) assembler.onThinkingDelta(decoded) else assembler.onTextDelta(decoded)
                        }
                        if (evType == "item.completed") {
                            cursorMap.remove(resolvedId)
                            seenMap.remove(resolvedId)
                            fastEmittedSet.remove(resolvedId)
                        }
                        return true
                    }
                    if (cursor != null && rawExtendsCursor(line, payloadStart, rawLen, cursor)) {
                        if (rawLen > cursor.rawLen) {
                            val delta = unescapeJsonSlice(line, payloadStart + cursor.rawLen, payloadEnd)
                            if (delta.isNotEmpty()) {
                                fastEmittedSet.add(resolvedId)
                                if (isReasoning) assembler.onThinkingDelta(delta) else assembler.onTextDelta(delta)
                            }
                        }
                        if (evType == "item.completed") {
                            cursorMap.remove(resolvedId)
                            seenMap.remove(resolvedId)
                            fastEmittedSet.remove(resolvedId)
                        } else {
                            updateRawCursor(cursor, line, payloadStart, payloadEnd)
                        }
                        return true
                    }
                    cursorMap.remove(resolvedId)
                    return false
                }
                if (evType == "item.completed") {
                    cursorMap.remove(resolvedId)
                    seenMap.remove(resolvedId)
                    fastEmittedSet.remove(resolvedId)
                }
                return true
            }
            else -> return false
        }
    }

    private fun findKeyOrderJumpCursor(
        line: String,
        pStart: Int,
        end: Int,
        isAggKey: Boolean,
        itemType: String?,
    ): RawStringCursor? {
        fun probe(map: HashMap<String, RawStringCursor>): RawStringCursor? {
            if (map.isEmpty()) return null
            for (cand in map.values) {
                if (cand.rawLen > 0 && pStart + cand.rawLen < end && rawExtendsCursorAtOffset(line, pStart, cand)) {
                    return cand
                }
            }
            return null
        }
        if (isAggKey) return probe(rawToolOutputCursors)
        return when (itemType) {
            "agent_message" -> probe(rawTextCursors)
            "reasoning" -> probe(rawReasoningCursors)
            else -> probe(rawTextCursors) ?: probe(rawReasoningCursors)
        }
    }

    private fun createRawCursor(line: String, start: Int, end: Int): RawStringCursor {
        val len = end - start
        val anchor = minOf(64, len)
        val midOff = len ushr 1
        val midLen = minOf(32, len - midOff)
        return RawStringCursor(
            rawLen = len,
            headAnchor = line.substring(start, start + anchor),
            midOffset = midOff,
            midAnchor = if (midLen > 0) line.substring(start + midOff, start + midOff + midLen) else "",
            tailAnchor = line.substring(end - anchor, end),
        )
    }

    private fun updateRawCursor(cursor: RawStringCursor, line: String, start: Int, end: Int) {
        val len = end - start
        val anchor = minOf(64, len)
        cursor.rawLen = len
        if (cursor.headAnchor.length < anchor) {
            cursor.headAnchor = line.substring(start, start + anchor)
        }
        val midOff = len ushr 1
        val midLen = minOf(32, len - midOff)
        cursor.midOffset = midOff
        cursor.midAnchor = if (midLen > 0) line.substring(start + midOff, start + midOff + midLen) else ""
        cursor.tailAnchor = line.substring(end - anchor, end)
    }

    private fun rawExtendsCursorAtOffset(line: String, start: Int, cursor: RawStringCursor): Boolean {
        val prevLen = cursor.rawLen
        if (prevLen == 0) return true
        val head = cursor.headAnchor
        val mid = cursor.midAnchor
        val tail = cursor.tailAnchor
        return line.regionMatches(start, head, 0, head.length) &&
            (mid.isEmpty() || line.regionMatches(start + cursor.midOffset, mid, 0, mid.length)) &&
            line.regionMatches(start + prevLen - tail.length, tail, 0, tail.length)
    }

    private fun rawExtendsCursor(line: String, start: Int, rawLen: Int, cursor: RawStringCursor): Boolean {
        if (rawLen < cursor.rawLen) return false
        return rawExtendsCursorAtOffset(line, start, cursor)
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
                if (eventType == "item.completed") {
                    seenReasoningByItem.remove(id)
                    rawReasoningCursors.remove(id)
                    fastEmittedReasoningIds.remove(id)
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
                if (eventType == "item.completed") {
                    seenTextByItem.remove(id)
                    rawTextCursors.remove(id)
                    fastEmittedTextIds.remove(id)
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
                    val wasFastEmitted = fastEmittedToolOutputIds.remove(id)
                    if (prev == null && !wasFastEmitted) {
                        seenToolOutputByItem[id] = agg
                        assembler.onToolUpdate(callId = id, outputDelta = agg)
                    } else if (prev != null && agg.length > prev.length && extendsPrevious(agg, prev)) {
                        val delta = agg.substring(prev.length)
                        seenToolOutputByItem[id] = agg
                        assembler.onToolUpdate(callId = id, outputDelta = delta)
                    } else if (agg != prev) {
                        seenToolOutputByItem[id] = agg
                        assembler.onToolUpdate(callId = id, outputDelta = agg, replaceOutput = true)
                    }
                } else if (eventType == "item.completed") {
                    seenToolOutputByItem.remove(id)
                    rawToolOutputCursors.remove(id)
                    fastEmittedToolOutputIds.remove(id)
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

internal fun isJsonWs(ch: Char): Boolean = ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n'

internal fun skipJsonWs(s: String, from: Int, end: Int): Int {
    var i = from
    while (i < end && isJsonWs(s[i])) i++
    return i
}

internal fun findRawJsonStringEnd(s: String, contentStart: Int, end: Int): Int {
    var i = contentStart
    while (i < end) {
        val q = s.indexOf('"', i)
        if (q < 0 || q >= end) return -1
        var bs = 0
        var b = q - 1
        while (b >= contentStart && s[b] == '\\') {
            bs++
            b--
        }
        if ((bs and 1) == 0) return q
        i = q + 1
    }
    return -1
}

internal fun skipJsonValue(s: String, start: Int, end: Int): Int {
    if (start >= end) return -1
    return when (s[start]) {
        '"' -> {
            val q = findRawJsonStringEnd(s, start + 1, end)
            if (q < 0) -1 else q + 1
        }
        '{', '[' -> {
            var depth = 0
            var i = start
            while (i < end) {
                when (s[i]) {
                    '"' -> {
                        val q = findRawJsonStringEnd(s, i + 1, end)
                        if (q < 0) return -1
                        i = q + 1
                    }
                    '{', '[' -> {
                        depth++
                        i++
                    }
                    '}', ']' -> {
                        depth--
                        i++
                        if (depth == 0) return i
                    }
                    else -> i++
                }
            }
            -1
        }
        else -> {
            var i = start
            while (i < end) {
                val c = s[i]
                if (c == ',' || c == '}' || c == ']' || isJsonWs(c)) break
                i++
            }
            if (i == start) -1 else i
        }
    }
}

internal fun unescapeJsonSlice(s: String, start: Int, end: Int): String {
    if (start >= end) return ""
    val firstSlash = s.indexOf('\\', start)
    if (firstSlash < 0 || firstSlash >= end) return s.substring(start, end)
    val sb = StringBuilder(end - start)
    sb.append(s, start, firstSlash)
    var i = firstSlash
    while (i < end) {
        val c = s[i]
        if (c == '\\' && i + 1 < end) {
            when (val esc = s[i + 1]) {
                '"' -> { sb.append('"'); i += 2 }
                '\\' -> { sb.append('\\'); i += 2 }
                '/' -> { sb.append('/'); i += 2 }
                'b' -> { sb.append('\b'); i += 2 }
                'f' -> { sb.append('\u000C'); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'u' -> {
                    if (i + 5 < end) {
                        val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 6
                        } else {
                            sb.append(esc)
                            i += 2
                        }
                    } else {
                        sb.append(esc)
                        i += 2
                    }
                }
                else -> { sb.append(esc); i += 2 }
            }
        } else {
            sb.append(c)
            i++
        }
    }
    return sb.toString()
}
