package dev.pik.cli.normalize

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

public data class NormalizedToolCall(
    val toolName: String,
    val args: JsonObject,
    val rawToolName: String,
)

/**
 * Normalizes external CLI tool names, arguments, and result metadata into Pi's canonical tool
 * conventions (`bash`, `read`, `edit`, `write`, `grep`, `find`, `ls`, `mcp__*`) so `ToolRenderers`
 * renders syntax highlighting, exit badges, and word-level inline diffs identically to built-in tools.
 */
public object CliToolNormalizer {

    private val MCP_SEGMENT_REGEX = Regex("[^A-Za-z0-9_-]")

    public fun normalizeToolCall(
        vendor: String,
        rawName: String,
        rawArgs: JsonObject = JsonObject(emptyMap()),
        acpKind: String? = null,
        title: String? = null,
    ): NormalizedToolCall {
        val trimmed = rawName.trim()
        val lower = trimmed.lowercase()

        // MCP tool calls
        if (lower.startsWith("mcp__")) {
            return NormalizedToolCall(toolName = trimmed, args = rawArgs, rawToolName = rawName)
        }
        if (lower == "mcptoolcall" || lower == "call_mcp_tool") {
            val server = rawArgs.firstStr("server", "serverName", "mcp_server") ?: "mcp"
            val tool = rawArgs.firstStr("tool", "toolName", "name") ?: trimmed
            val innerArgs = (rawArgs["arguments"] as? JsonObject) ?: rawArgs
            return NormalizedToolCall(
                toolName = "mcp__${sanitizeMcpSegment(server)}__${sanitizeMcpSegment(tool)}",
                args = innerArgs,
                rawToolName = rawName,
            )
        }

        val canonical = when (lower) {
            "powershell", "pwsh" -> "powershell"
            "bash", "commandexecution", "command_execution", "run_command", "terminal", "shell", "exec" -> {
                val cmdPreview = rawArgs.firstStr("command", "CommandLine", "cmd") ?: title.orEmpty()
                if (isLikelyPowerShellCommand(cmdPreview)) "powershell" else "bash"
            }
            "read", "read_file", "view_file", "imageview", "image_view" -> "read"
            "edit", "multiedit", "edit_file", "replace_file_content", "multi_replace_file_content", "apply_patch", "sed_file", "notebook_edit", "notebookedit" -> "edit"
            "write", "write_file", "write_to_file" -> "write"
            "filechange", "file_change" -> {
                val changeKind = rawArgs.firstStr("changeKind", "kind", "action")?.lowercase()
                if (changeKind == "create" || changeKind == "add") "write" else "edit"
            }
            "grep", "grep_search", "search_content" -> "grep"
            "glob", "find", "find_by_name", "find_files" -> "find"
            "ls", "list_dir", "list_directory" -> "ls"
            "search_web", "read_url_content", "websearch", "webfetch", "web_search", "web_fetch" -> "web"
            "update_steps", "todowrite", "todo_write" -> "plan"
            "invoke_subagent", "manage_subagents", "collabagenttoolcall" -> "agent"
            "manage_task", "command_status", "send_command_input" -> "task"
            else -> if (acpKind != null) {
                mapAcpKind(acpKind, rawArgs, title)
            } else {
                "cli:${vendor.lowercase()}:${trimmed.ifEmpty { "tool" }}"
            }
        }

        val normalizedArgs = normalizeArgs(canonical, rawArgs, title)
        return NormalizedToolCall(
            toolName = canonical,
            args = normalizedArgs,
            rawToolName = rawName,
        )
    }

    public fun buildResultDetails(
        rawToolName: String,
        vendor: String,
        diff: String? = null,
        firstChangedLine: Int? = null,
        exitCode: Int? = null,
        server: String? = null,
        mcpTool: String? = null,
        extra: JsonObject? = null,
    ): JsonObject = buildJsonObject {
        put("externalTool", rawToolName)
        put("externalVendor", vendor)
        if (!diff.isNullOrBlank()) put("diff", diff)
        if (firstChangedLine != null) put("firstChangedLine", firstChangedLine)
        if (exitCode != null) put("exitCode", exitCode)
        if (!server.isNullOrBlank()) put("server", server)
        if (!mcpTool.isNullOrBlank()) put("tool", mcpTool)
        if (extra != null && extra.isNotEmpty()) {
            for ((k, v) in extra) {
                when (k) {
                    "externalTool", "externalVendor", "diff", "firstChangedLine", "exitCode", "server", "tool" -> Unit
                    else -> put(k, v)
                }
            }
        }
    }

    public fun extractUnifiedDiff(payload: JsonObject): String? {
        payload.firstStr("diff", "patch", "unifiedDiff", "unified_diff")?.takeIf { it.isNotBlank() }?.let { return it }
        val changes = payload["changes"] as? JsonArray
        if (changes != null && changes.isNotEmpty()) {
            val parts = changes.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                obj.firstStr("diff", "patch", "unifiedDiff")
            }
            if (parts.isNotEmpty()) return parts.joinToString("\n")
        }
        val oldText = payload.firstStr("oldText", "old_string", "oldContent")
        val newText = payload.firstStr("newText", "new_string", "newContent")
        if (oldText != null && newText != null) {
            return computeUnifiedDiff(oldText, newText).first.takeIf { it.isNotBlank() }
        }
        return null
    }

    /**
     * Computes a compact multi-hunk unified diff between [oldText] and [newText] along with the
     * 1-based [firstChangedLine] number.
     *
     * Uses char-level prefix/suffix line trimming (zero full-file `split('\n')`) followed by
     * Myers O(ND) shortest-edit-script diffing over only the changed middle span so localized
     * multi-hunk edits in large files stay O(N + D^2) in time and memory without degrading into
     * whole-region `-`/`+` dumps.
     */
    public fun computeUnifiedDiff(
        oldText: String,
        newText: String,
        contextLines: Int = 3,
    ): Pair<String, Int?> {
        if (oldText === newText) return "" to null
        val normOld = normalizeLineEndings(oldText)
        val normNew = normalizeLineEndings(newText)

        val oldLen = normOld.length
        val newLen = normNew.length
        if (oldLen == 0 && newLen == 0) return "" to null

        if (oldLen == 0) {
            val newSpans = scanLineSpans(normNew, 0, newLen)
            val sb = StringBuilder(newLen + newSpans.count * 2 + 24)
            sb.append("@@ -0,0 +1,").append(newSpans.count).append(" @@")
            for (idx in 0 until newSpans.count) {
                sb.append('\n').append('+').append(normNew, newSpans.starts[idx], newSpans.ends[idx])
            }
            return sb.toString() to 1
        }
        if (newLen == 0) {
            val oldSpans = scanLineSpans(normOld, 0, oldLen)
            val sb = StringBuilder(oldLen + oldSpans.count * 2 + 24)
            sb.append("@@ -1,").append(oldSpans.count).append(" +0,0 @@")
            for (idx in 0 until oldSpans.count) {
                sb.append('\n').append('-').append(normOld, oldSpans.starts[idx], oldSpans.ends[idx])
            }
            return sb.toString() to 1
        }

        val ctx = contextLines.coerceAtLeast(0)

        // 1. Vectorized common prefix via gallop + binary search over String.regionMatches (AVX2/SIMD intrinsic),
        //    then count prefix newlines via String.indexOf('\n', ...) intrinsic.
        val commonPrefixChars = findCommonPrefixLength(normOld, normNew)
        if (commonPrefixChars == oldLen && commonPrefixChars == newLen) return "" to null

        val lastPrefixNl = if (commonPrefixChars > 0) normOld.lastIndexOf('\n', commonPrefixChars - 1) else -1
        var prefixCharEnd = if (lastPrefixNl < 0) 0 else lastPrefixNl + 1
        var prefixLineCount = 0
        if (prefixCharEnd > 0) {
            var nl = normOld.indexOf('\n', 0)
            while (nl in 0 until prefixCharEnd) {
                prefixLineCount++
                nl = normOld.indexOf('\n', nl + 1)
            }
        }

        val oldMidStart: Int
        val newMidStart: Int
        var oldConsumedAll = false
        var newConsumedAll = false
        if (commonPrefixChars == oldLen && commonPrefixChars < newLen && normNew[commonPrefixChars] == '\n') {
            prefixCharEnd = oldLen
            prefixLineCount++
            oldMidStart = oldLen
            newMidStart = commonPrefixChars + 1
            oldConsumedAll = true
        } else if (commonPrefixChars == newLen && commonPrefixChars < oldLen && normOld[commonPrefixChars] == '\n') {
            prefixCharEnd = newLen
            prefixLineCount++
            oldMidStart = commonPrefixChars + 1
            newMidStart = newLen
            newConsumedAll = true
        } else {
            oldMidStart = prefixCharEnd
            newMidStart = prefixCharEnd
        }

        // Fast path when one side is completely consumed by the prefix (pure append/delete at EOF).
        if (oldConsumedAll) {
            val inserted = scanLineSpans(normNew, newMidStart, newLen)
            val preCtx = scanTrailingContextSpans(normOld, prefixCharEnd, ctx)
            return formatSingleHunkSpans(
                normOld = normOld,
                normNew = normNew,
                prefixLineCount = prefixLineCount,
                preCtx = preCtx,
                oldMid = EMPTY_SPANS,
                newMid = inserted,
                sufCtx = EMPTY_SPANS,
            )
        }
        if (newConsumedAll) {
            val deleted = scanLineSpans(normOld, oldMidStart, oldLen)
            val preCtx = scanTrailingContextSpans(normNew, prefixCharEnd, ctx)
            return formatSingleHunkSpans(
                normOld = normOld,
                normNew = normNew,
                prefixLineCount = prefixLineCount,
                preCtx = preCtx,
                oldMid = deleted,
                newMid = EMPTY_SPANS,
                sufCtx = EMPTY_SPANS,
            )
        }

        // 2. Vectorized common suffix via gallop + binary search over String.regionMatches.
        val commonSuffixChars = findCommonSuffixLength(normOld, oldMidStart, normNew, newMidStart)

        val oldMidEnd: Int
        val newMidEnd: Int
        val oldSuffixStart: Int
        var oldMidEmpty = false
        var newMidEmpty = false
        if (commonSuffixChars == 0) {
            oldMidEnd = oldLen
            newMidEnd = newLen
            oldSuffixStart = oldLen
        } else {
            val oldSufRaw = oldLen - commonSuffixChars
            val newSufRaw = newLen - commonSuffixChars
            when {
                normOld[oldSufRaw] == '\n' -> {
                    oldMidEnd = oldSufRaw
                    newMidEnd = newSufRaw
                    oldSuffixStart = oldSufRaw + 1
                }
                (oldSufRaw == oldMidStart || normOld[oldSufRaw - 1] == '\n') &&
                    (newSufRaw == newMidStart || normNew[newSufRaw - 1] == '\n') -> {
                    if (oldSufRaw == oldMidStart) {
                        oldMidEmpty = true
                        oldMidEnd = oldMidStart
                    } else {
                        oldMidEnd = oldSufRaw - 1
                    }
                    if (newSufRaw == newMidStart) {
                        newMidEmpty = true
                        newMidEnd = newMidStart
                    } else {
                        newMidEnd = newSufRaw - 1
                    }
                    oldSuffixStart = oldSufRaw
                }
                else -> {
                    val nl = normOld.indexOf('\n', oldSufRaw)
                    if (nl < 0) {
                        oldMidEnd = oldLen
                        newMidEnd = newLen
                        oldSuffixStart = oldLen
                    } else {
                        val delta = newLen - oldLen
                        oldMidEnd = nl
                        newMidEnd = nl + delta
                        oldSuffixStart = nl + 1
                    }
                }
            }
        }

        val oldMid = if (oldMidEmpty) EMPTY_SPANS else scanLineSpans(normOld, oldMidStart, oldMidEnd)
        val newMid = if (newMidEmpty) EMPTY_SPANS else scanLineSpans(normNew, newMidStart, newMidEnd)

        if (oldMid.count == 0 && newMid.count == 0) return "" to null

        val preCtx = scanTrailingContextSpans(normOld, prefixCharEnd, ctx)
        val sufCtx = scanLeadingContextSpans(normOld, oldSuffixStart, ctx)

        val m = oldMid.count
        val n = newMid.count
        if (m == 0 || n == 0 || (m <= 2 && n <= 2)) {
            return formatSingleHunkSpans(
                normOld = normOld,
                normNew = normNew,
                prefixLineCount = prefixLineCount,
                preCtx = preCtx,
                oldMid = oldMid,
                newMid = newMid,
                sufCtx = sufCtx,
            )
        }

        // 3. Zero-String Myers O(ND) shortest-edit-script diff over ONLY the changed middle spans.
        val myersOps = computeMyersOpsSpans(normOld, oldMid, normNew, newMid, maxD = MYERS_MAX_D)
        if (myersOps != null) {
            return formatMultiHunkDiffSpans(
                normOld = normOld,
                normNew = normNew,
                prefixLineCount = prefixLineCount,
                preCtx = preCtx,
                oldMid = oldMid,
                newMid = newMid,
                sufCtx = sufCtx,
                midOpKind = myersOps.kind,
                midOpOld = myersOps.oldIdx,
                midOpNew = myersOps.newIdx,
                midOpCount = myersOps.count,
                ctx = ctx,
            )
        }

        return formatSingleHunkSpans(
            normOld = normOld,
            normNew = normNew,
            prefixLineCount = prefixLineCount,
            preCtx = preCtx,
            oldMid = oldMid,
            newMid = newMid,
            sufCtx = sufCtx,
        )
    }

    private class LineSpans(
        val starts: IntArray,
        val ends: IntArray,
        val hashes: IntArray,
        val count: Int,
    )

    private val EMPTY_SPANS = LineSpans(IntArray(0), IntArray(0), IntArray(0), 0)

    private class MyersOps(
        val kind: ByteArray, // 0 = equal, 1 = delete, 2 = insert
        val oldIdx: IntArray,
        val newIdx: IntArray,
        val count: Int,
    )

    /** Finds exact common prefix length using exponential gallop + binary search over `String.regionMatches` (SIMD intrinsic). */
    private fun findCommonPrefixLength(a: String, b: String): Int {
        val minLen = minOf(a.length, b.length)
        if (minLen == 0 || a[0] != b[0]) return 0
        var lo = 0
        var step = 64
        while (lo < minLen) {
            val len = minOf(step, minLen - lo)
            if (a.regionMatches(lo, b, lo, len)) {
                lo += len
                if (step < 16384) step = step shl 1
            } else {
                break
            }
        }
        if (lo >= minLen) return minLen
        var hi = minOf(lo + step, minLen)
        while (hi - lo > 16) {
            val mid = (lo + hi) ushr 1
            if (a.regionMatches(lo, b, lo, mid - lo)) lo = mid else hi = mid
        }
        while (lo < hi && a[lo] == b[lo]) lo++
        return lo
    }

    /** Finds exact common suffix length within `[aMinStart..a.length)` and `[bMinStart..b.length)` using `String.regionMatches`. */
    private fun findCommonSuffixLength(a: String, aMinStart: Int, b: String, bMinStart: Int): Int {
        val aLen = a.length
        val bLen = b.length
        val maxLen = minOf(aLen - aMinStart, bLen - bMinStart)
        if (maxLen <= 0 || a[aLen - 1] != b[bLen - 1]) return 0
        var lo = 0
        var step = 64
        while (lo < maxLen) {
            val len = minOf(step, maxLen - lo)
            if (a.regionMatches(aLen - lo - len, b, bLen - lo - len, len)) {
                lo += len
                if (step < 16384) step = step shl 1
            } else {
                break
            }
        }
        if (lo >= maxLen) return maxLen
        var hi = minOf(lo + step, maxLen)
        while (hi - lo > 16) {
            val mid = (lo + hi) ushr 1
            if (a.regionMatches(aLen - mid, b, bLen - mid, mid - lo)) lo = mid else hi = mid
        }
        while (lo < hi && a[aLen - 1 - lo] == b[bLen - 1 - lo]) lo++
        return lo
    }

    /** Scans line `(start, end, fingerprintHash)` spans inside `text[start..end)` using SIMD `indexOf('\n')` and zero `String` allocations. */
    private fun scanLineSpans(text: String, start: Int, end: Int): LineSpans {
        if (start > end) return EMPTY_SPANS
        if (start == end) return LineSpans(intArrayOf(start), intArrayOf(start), intArrayOf(0), 1)
        var lineCount = 1
        var p = text.indexOf('\n', start)
        while (p in 0 until end) {
            lineCount++
            p = text.indexOf('\n', p + 1)
        }
        val starts = IntArray(lineCount)
        val ends = IntArray(lineCount)
        val hashes = IntArray(lineCount)
        var idx = 0
        var lineStart = start
        while (idx < lineCount) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl in 0 until end) nl else end
            starts[idx] = lineStart
            ends[idx] = lineEnd
            val len = lineEnd - lineStart
            hashes[idx] = when (len) {
                0 -> 0
                1 -> 31 + text[lineStart].code
                2 -> (62 + text[lineStart].code) * 31 + text[lineEnd - 1].code
                else -> {
                    var h = len * 31 + text[lineStart].code
                    h = h * 31 + text[lineStart + (len ushr 2)].code
                    h = h * 31 + text[lineStart + (len ushr 1)].code
                    h = h * 31 + text[lineEnd - 1 - (len ushr 2)].code
                    h * 31 + text[lineEnd - 1].code
                }
            }
            idx++
            lineStart = lineEnd + 1
        }
        return LineSpans(starts, ends, hashes, lineCount)
    }

    private fun lineSpanEquals(
        a: String,
        aStart: Int,
        aEnd: Int,
        b: String,
        bStart: Int,
        bEnd: Int,
    ): Boolean {
        val len = aEnd - aStart
        if (len != bEnd - bStart) return false
        return a.regionMatches(aStart, b, bStart, len)
    }

    /**
     * Zero-String Myers O(ND) shortest-edit-script algorithm over [LineSpans] with hash-accelerated snakes.
     */
    private fun computeMyersOpsSpans(
        normOld: String,
        oldSpans: LineSpans,
        normNew: String,
        newSpans: LineSpans,
        maxD: Int,
    ): MyersOps? {
        val m = oldSpans.count
        val n = newSpans.count
        val dLimit = minOf(m + n, maxD)
        val oldStarts = oldSpans.starts
        val oldEnds = oldSpans.ends
        val oldHashes = oldSpans.hashes
        val newStarts = newSpans.starts
        val newEnds = newSpans.ends
        val newHashes = newSpans.hashes

        val offset = dLimit + 1
        val v = IntArray(2 * dLimit + 3)
        val trace = ArrayList<IntArray>(minOf(dLimit + 1, 64))

        var foundD = -1
        for (d in 0..dLimit) {
            val snapshot = IntArray(2 * d + 1)
            for (k in -d..d step 2) {
                var x = if (k == -d || (k != d && v[k - 1 + offset] < v[k + 1 + offset])) {
                    v[k + 1 + offset]
                } else {
                    v[k - 1 + offset] + 1
                }
                var y = x - k
                while (
                    x < m &&
                    y < n &&
                    oldHashes[x] == newHashes[y] &&
                    lineSpanEquals(normOld, oldStarts[x], oldEnds[x], normNew, newStarts[y], newEnds[y])
                ) {
                    x++
                    y++
                }
                v[k + offset] = x
                snapshot[k + d] = x
                if (x >= m && y >= n) {
                    trace.add(snapshot)
                    foundD = d
                    break
                }
            }
            if (foundD >= 0) break
            trace.add(snapshot)
        }
        if (foundD < 0) return null

        val maxOps = m + n
        val kind = ByteArray(maxOps)
        val oldIdx = IntArray(maxOps)
        val newIdx = IntArray(maxOps)
        var count = 0

        var x = m
        var y = n
        for (d in foundD downTo 1) {
            val prevV = trace[d - 1]
            val prevOffset = d - 1
            val k = x - y
            val prevK = if (k == -d || (k != d && prevV[k - 1 + prevOffset] < prevV[k + 1 + prevOffset])) {
                k + 1
            } else {
                k - 1
            }
            val prevX = prevV[prevK + prevOffset]
            val prevY = prevX - prevK

            while (x > prevX && y > prevY) {
                x--
                y--
                kind[count] = 0
                oldIdx[count] = x
                newIdx[count] = y
                count++
            }
            if (x == prevX) {
                y--
                kind[count] = 2
                oldIdx[count] = x
                newIdx[count] = y
                count++
            } else {
                x--
                kind[count] = 1
                oldIdx[count] = x
                newIdx[count] = y
                count++
            }
        }
        while (x > 0 && y > 0) {
            x--
            y--
            kind[count] = 0
            oldIdx[count] = x
            newIdx[count] = y
            count++
        }

        var l = 0
        var r = count - 1
        while (l < r) {
            val tk = kind[l]; kind[l] = kind[r]; kind[r] = tk
            val to = oldIdx[l]; oldIdx[l] = oldIdx[r]; oldIdx[r] = to
            val tn = newIdx[l]; newIdx[l] = newIdx[r]; newIdx[r] = tn
            l++
            r--
        }
        return MyersOps(kind, oldIdx, newIdx, count)
    }

    private fun formatMultiHunkDiffSpans(
        normOld: String,
        normNew: String,
        prefixLineCount: Int,
        preCtx: LineSpans,
        oldMid: LineSpans,
        newMid: LineSpans,
        sufCtx: LineSpans,
        midOpKind: ByteArray,
        midOpOld: IntArray,
        midOpNew: IntArray,
        midOpCount: Int,
        ctx: Int,
    ): Pair<String, Int?> {
        val preCount = preCtx.count
        val sufCount = sufCtx.count
        val totalOps = preCount + midOpCount + sufCount
        val opKind = ByteArray(totalOps)
        val opOld = IntArray(totalOps)
        val opNew = IntArray(totalOps)
        var pos = 0

        val preStartLine = prefixLineCount - preCount
        for (i in 0 until preCount) {
            opKind[pos] = 0
            opOld[pos] = preStartLine + i
            opNew[pos] = preStartLine + i
            pos++
        }
        for (i in 0 until midOpCount) {
            opKind[pos] = midOpKind[i]
            opOld[pos] = prefixLineCount + midOpOld[i]
            opNew[pos] = prefixLineCount + midOpNew[i]
            pos++
        }
        val oldSufLine = prefixLineCount + oldMid.count
        val newSufLine = prefixLineCount + newMid.count
        for (i in 0 until sufCount) {
            opKind[pos] = 0
            opOld[pos] = oldSufLine + i
            opNew[pos] = newSufLine + i
            pos++
        }

        fun appendOldLine(sb: StringBuilder, absIdx: Int) {
            when {
                absIdx < prefixLineCount -> {
                    val li = absIdx - preStartLine
                    sb.append(normOld, preCtx.starts[li], preCtx.ends[li])
                }
                absIdx < oldSufLine -> {
                    val li = absIdx - prefixLineCount
                    sb.append(normOld, oldMid.starts[li], oldMid.ends[li])
                }
                else -> {
                    val li = absIdx - oldSufLine
                    sb.append(normOld, sufCtx.starts[li], sufCtx.ends[li])
                }
            }
        }

        fun appendNewLine(sb: StringBuilder, absIdx: Int) {
            when {
                absIdx < prefixLineCount -> {
                    val li = absIdx - preStartLine
                    sb.append(normOld, preCtx.starts[li], preCtx.ends[li])
                }
                absIdx < newSufLine -> {
                    val li = absIdx - prefixLineCount
                    sb.append(normNew, newMid.starts[li], newMid.ends[li])
                }
                else -> {
                    val li = absIdx - newSufLine
                    sb.append(normOld, sufCtx.starts[li], sufCtx.ends[li])
                }
            }
        }

        val sb = StringBuilder()
        var firstChangedLine: Int? = null
        var idx = 0
        while (idx < totalOps) {
            while (idx < totalOps && opKind[idx].toInt() == 0) idx++
            if (idx >= totalOps) break
            val firstChange = idx
            var lastChange = idx
            idx++
            while (idx < totalOps) {
                if (opKind[idx].toInt() != 0) {
                    lastChange = idx
                    idx++
                } else {
                    var eqRun = idx
                    while (eqRun < totalOps && opKind[eqRun].toInt() == 0) eqRun++
                    if (eqRun < totalOps && (eqRun - idx) <= ctx * 2) {
                        lastChange = eqRun
                        idx = eqRun + 1
                    } else {
                        break
                    }
                }
            }
            val hunkStart = (firstChange - ctx).coerceAtLeast(0)
            val hunkEnd = (lastChange + 1 + ctx).coerceAtMost(totalOps)
            if (firstChangedLine == null) {
                firstChangedLine = opOld[firstChange] + 1
            }
            val oldStart = opOld[hunkStart] + 1
            val newStart = opNew[hunkStart] + 1
            var oldCount = 0
            var newCount = 0
            for (k in hunkStart until hunkEnd) {
                when (opKind[k].toInt()) {
                    0 -> {
                        oldCount++
                        newCount++
                    }
                    1 -> oldCount++
                    2 -> newCount++
                }
            }
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append("@@ -").append(oldStart).append(',').append(oldCount)
                .append(" +").append(newStart).append(',').append(newCount).append(" @@")
            for (k in hunkStart until hunkEnd) {
                sb.append('\n')
                when (opKind[k].toInt()) {
                    0 -> {
                        sb.append(' ')
                        appendOldLine(sb, opOld[k])
                    }
                    1 -> {
                        sb.append('-')
                        appendOldLine(sb, opOld[k])
                    }
                    2 -> {
                        sb.append('+')
                        appendNewLine(sb, opNew[k])
                    }
                }
            }
        }
        return sb.toString() to firstChangedLine
    }

    private fun formatSingleHunkSpans(
        normOld: String,
        normNew: String,
        prefixLineCount: Int,
        preCtx: LineSpans,
        oldMid: LineSpans,
        newMid: LineSpans,
        sufCtx: LineSpans,
    ): Pair<String, Int?> {
        val oldStart = (prefixLineCount - preCtx.count) + 1
        val oldCount = preCtx.count + oldMid.count + sufCtx.count
        val newCount = preCtx.count + newMid.count + sufCtx.count
        val sb = StringBuilder()
        sb.append("@@ -").append(oldStart).append(',').append(oldCount)
            .append(" +").append(oldStart).append(',').append(newCount).append(" @@")
        for (i in 0 until preCtx.count) sb.append('\n').append(' ').append(normOld, preCtx.starts[i], preCtx.ends[i])
        for (i in 0 until oldMid.count) sb.append('\n').append('-').append(normOld, oldMid.starts[i], oldMid.ends[i])
        for (i in 0 until newMid.count) sb.append('\n').append('+').append(normNew, newMid.starts[i], newMid.ends[i])
        for (i in 0 until sufCtx.count) sb.append('\n').append(' ').append(normOld, sufCtx.starts[i], sufCtx.ends[i])
        return sb.toString() to (prefixLineCount + 1)
    }

    private fun scanTrailingContextSpans(text: String, prefixCharEnd: Int, maxLines: Int): LineSpans {
        if (maxLines <= 0 || prefixCharEnd <= 0) return EMPTY_SPANS
        val endCursor = if (prefixCharEnd <= text.length && text[prefixCharEnd - 1] == '\n') {
            prefixCharEnd - 1
        } else {
            prefixCharEnd
        }
        var linesFound = 0
        var scan = endCursor
        while (linesFound < maxLines) {
            val prevNl = if (scan > 0) text.lastIndexOf('\n', scan - 1) else -1
            linesFound++
            if (prevNl < 0) {
                scan = 0
                break
            }
            scan = prevNl
            if (linesFound == maxLines) {
                scan = prevNl + 1
                break
            }
        }
        return scanLineSpans(text, scan, endCursor)
    }

    private fun scanLeadingContextSpans(text: String, suffixStart: Int, maxLines: Int): LineSpans {
        if (maxLines <= 0 || suffixStart >= text.length) return EMPTY_SPANS
        val starts = IntArray(maxLines)
        val ends = IntArray(maxLines)
        var count = 0
        var pos = suffixStart
        val len = text.length
        while (count < maxLines) {
            val nl = text.indexOf('\n', pos)
            if (nl < 0) {
                starts[count] = pos
                ends[count] = len
                count++
                break
            }
            starts[count] = pos
            ends[count] = nl
            count++
            pos = nl + 1
            if (pos == len) {
                if (count < maxLines) {
                    starts[count] = len
                    ends[count] = len
                    count++
                }
                break
            }
        }
        return LineSpans(starts, ends, IntArray(count), count)
    }

    private fun normalizeLineEndings(text: String): String {
        val firstCr = text.indexOf('\r')
        if (firstCr < 0) return text
        val sb = StringBuilder(text.length)
        var pos = 0
        var cr = firstCr
        val len = text.length
        while (cr >= 0) {
            sb.append(text, pos, cr)
            sb.append('\n')
            pos = if (cr + 1 < len && text[cr + 1] == '\n') cr + 2 else cr + 1
            cr = text.indexOf('\r', pos)
        }
        if (pos < len) sb.append(text, pos, len)
        return sb.toString()
    }

    private fun isLikelyPowerShellCommand(cmd: String): Boolean {
        if (cmd.isBlank()) return false
        var start = 0
        val len = cmd.length
        while (start < len && cmd[start].isWhitespace()) start++
        if (start >= len) return false
        if (cmd.startsWith("powershell ", startIndex = start, ignoreCase = true) ||
            cmd.startsWith("pwsh ", startIndex = start, ignoreCase = true)
        ) {
            return true
        }
        // Every PowerShell cmdlet / env signature contains either an uppercase ASCII letter or '$'.
        var hasCandidateChar = false
        for (i in start until len) {
            val c = cmd[i]
            if (c == '$' || c in 'A'..'Z') {
                hasCandidateChar = true
                break
            }
        }
        if (!hasCandidateChar) return false
        for (sig in POWERSHELL_SIGNATURES) {
            if (cmd.contains(sig, ignoreCase = false)) return true
        }
        return false
    }

    private val POWERSHELL_SIGNATURES: Array<String> = arrayOf(
        "Get-ChildItem",
        "Select-String",
        "Select-Object",
        "ForEach-Object",
        "Where-Object",
        "Write-Output",
        "Write-Host",
        "Get-Content",
        "Set-Content",
        "Test-Path",
        "Remove-Item",
        "New-Item",
        "Measure-Object",
        "Out-File",
        "ConvertFrom-Json",
        "ConvertTo-Json",
        "Invoke-RestMethod",
        "Invoke-WebRequest",
        "\$env:",
        "\$LASTEXITCODE",
        "\$ErrorActionPreference",
    )

    private const val MYERS_MAX_D: Int = 1024

    private fun mapAcpKind(kind: String, rawArgs: JsonObject, title: String?): String = when (kind.lowercase()) {
        "execute" -> {
            val cmdPreview = rawArgs.firstStr("command", "CommandLine", "cmd") ?: title.orEmpty()
            if (isLikelyPowerShellCommand(cmdPreview)) "powershell" else "bash"
        }
        "read" -> if (title?.lowercase()?.contains("list") == true) "ls" else "read"
        "edit" -> {
            val hasCreate = title?.lowercase()?.let { "write" in it || "create" in it } == true
            if (hasCreate && (rawArgs["content"] != null || rawArgs["Content"] != null)) "write" else "edit"
        }
        "search" -> if (rawArgs["glob"] != null || title?.lowercase()?.contains("find") == true) "find" else "grep"
        else -> {
            val hint = title?.trim()?.takeIf { it.isNotEmpty() } ?: kind
            "cli:acp:$hint"
        }
    }

    private fun normalizeArgs(canonical: String, raw: JsonObject, title: String?): JsonObject {
        // Zero-copy fast path for already-canonical arguments (avoids LinkedHashMap/HashSet/JsonObject allocs).
        when (canonical) {
            "bash", "powershell" -> {
                if (raw.size == 1 && raw.strOrNull("command") != null) return raw
            }
            "read" -> {
                val p = raw.strOrNull("path")
                if (p != null && !hasWindowsLeadingSlash(p)) {
                    if (raw.size == 1) return raw
                    if (raw.size <= 3 && raw.keys.all { it == "path" || it == "offset" || it == "limit" }) return raw
                }
            }
            "edit" -> {
                val p = raw.strOrNull("path")
                if (p != null && !hasWindowsLeadingSlash(p)) {
                    if (raw.size == 1) return raw
                    if (raw.size == 2 && raw["edits"] is JsonArray) return raw
                }
            }
            "write" -> {
                val p = raw.strOrNull("path")
                if (raw.size == 2 && p != null && !hasWindowsLeadingSlash(p) && raw.strOrNull("content") != null) return raw
            }
            "grep" -> {
                if (raw.size == 1 && raw.strOrNull("pattern") != null) return raw
                val p = raw.strOrNull("path")
                if (raw.size == 2 && raw.strOrNull("pattern") != null && p != null && !hasWindowsLeadingSlash(p)) return raw
            }
            "find" -> {
                if (raw.size == 1 && raw.strOrNull("pattern") != null) return raw
                val p = raw.strOrNull("path")
                if (raw.size == 2 && raw.strOrNull("pattern") != null && p != null && !hasWindowsLeadingSlash(p)) return raw
            }
            "ls" -> {
                val p = raw.strOrNull("path")
                if (raw.size == 1 && p != null && !hasWindowsLeadingSlash(p)) return raw
            }
        }

        val canonicalMap = LinkedHashMap<String, JsonElement>(4)
        var suppressed1: String? = null
        var suppressed2: String? = null
        var suppressed3: String? = null
        var suppressed4: String? = null

        when (canonical) {
            "bash", "powershell" -> {
                val cmd = raw.firstStr("command", "CommandLine", "cmd") ?: title
                if (cmd != null) {
                    canonicalMap["command"] = JsonPrimitive(cmd)
                    suppressed1 = "commandline"
                }
                raw.firstStr("toolSummary", "summary", "description")?.let {
                    canonicalMap["summary"] = JsonPrimitive(it)
                    suppressed2 = "toolsummary"
                }
            }
            "read" -> {
                val path = raw.firstStr("path", "file_path", "filePath", "Path", "AbsolutePath", "targetFile")
                    ?.let(::cleanWindowsLeadingSlashPath)
                    ?: title?.let(::cleanWindowsLeadingSlashPath)
                if (path != null) {
                    canonicalMap["path"] = JsonPrimitive(path)
                    suppressed1 = "absolutepath"
                    suppressed2 = "targetfile"
                    suppressed3 = "file_path"
                    suppressed4 = "filepath"
                }
                raw.firstInt("offset", "start_line", "StartLine")?.let {
                    canonicalMap["offset"] = JsonPrimitive(it)
                }
                raw.firstInt("limit", "max_lines")?.let {
                    canonicalMap["limit"] = JsonPrimitive(it)
                }
            }
            "edit" -> {
                val path = (raw.firstStr("path", "file_path", "filePath", "TargetFile", "Path")
                    ?: extractFirstChangePath(raw)
                    ?: title)?.let(::cleanWindowsLeadingSlashPath)
                if (path != null) {
                    canonicalMap["path"] = JsonPrimitive(path)
                    suppressed1 = "targetfile"
                    suppressed2 = "file_path"
                    suppressed3 = "filepath"
                }
                val editsArr = (raw["edits"] as? JsonArray) ?: (raw["Edits"] as? JsonArray)
                if (editsArr != null) {
                    canonicalMap["edits"] = editsArr
                }
            }
            "write" -> {
                val path = (raw.firstStr("path", "file_path", "filePath", "TargetFile", "Path")
                    ?: extractFirstChangePath(raw)
                    ?: title)?.let(::cleanWindowsLeadingSlashPath)
                if (path != null) {
                    canonicalMap["path"] = JsonPrimitive(path)
                    suppressed1 = "targetfile"
                    suppressed2 = "file_path"
                    suppressed3 = "filepath"
                }
                raw.firstStr("content", "Content", "CodeContent", "text")?.let {
                    canonicalMap["content"] = JsonPrimitive(it)
                    suppressed4 = "codecontent"
                }
            }
            "grep" -> {
                val pat = raw.firstStr("pattern", "Query", "query", "regex") ?: title
                if (pat != null) canonicalMap["pattern"] = JsonPrimitive(pat)
                raw.firstStr("path", "SearchPath", "directory")?.let {
                    canonicalMap["path"] = JsonPrimitive(cleanWindowsLeadingSlashPath(it))
                }
            }
            "find" -> {
                val pat = raw.firstStr("pattern", "Pattern", "glob") ?: title ?: "*"
                canonicalMap["pattern"] = JsonPrimitive(pat)
                raw.firstStr("path", "SearchDirectory", "directory")?.let {
                    canonicalMap["path"] = JsonPrimitive(cleanWindowsLeadingSlashPath(it))
                }
            }
            "ls" -> {
                val path = cleanWindowsLeadingSlashPath(raw.firstStr("path", "DirectoryPath", "directory") ?: ".")
                canonicalMap["path"] = JsonPrimitive(path)
            }
            "web" -> {
                val target = raw.firstStr("url", "Url", "query", "Query") ?: title
                if (target != null) canonicalMap["summary"] = JsonPrimitive(target)
            }
            "plan" -> {
                val steps = (raw["steps"] as? JsonArray) ?: (raw["Steps"] as? JsonArray)
                if (steps != null) {
                    canonicalMap["steps"] = steps
                    val total = steps.size
                    var done = 0
                    var activeTitle: String? = null
                    for (el in steps) {
                        val obj = el as? JsonObject ?: continue
                        val st = obj.firstStr("status")?.lowercase()
                        if (st == "done") done++
                        if (activeTitle == null && st == "in_progress") {
                            activeTitle = obj.firstStr("title")
                        }
                    }
                    val summary = buildString {
                        append(done).append('/').append(total)
                        if (!activeTitle.isNullOrBlank()) {
                            append(" · ").append(activeTitle)
                        }
                    }
                    canonicalMap["summary"] = JsonPrimitive(summary)
                }
            }
            "agent" -> {
                val role = raw.firstStr("Role", "role")
                val typeName = raw.firstStr("TypeName", "typeName", "type")
                val action = raw.firstStr("Action", "action")
                if (role != null) canonicalMap["role"] = JsonPrimitive(role)
                if (typeName != null) canonicalMap["type"] = JsonPrimitive(typeName)
                if (action != null) canonicalMap["action"] = JsonPrimitive(action)
                val summary = when {
                    role != null && typeName != null -> "$typeName · $role"
                    role != null -> role
                    action != null -> "subagents: $action"
                    typeName != null -> typeName
                    else -> title
                }
                if (!summary.isNullOrBlank()) canonicalMap["summary"] = JsonPrimitive(summary)
            }
            "task" -> {
                val action = raw.firstStr("Action", "action")
                val taskId = raw.firstStr("TaskId", "taskId", "CommandId", "commandId")
                if (action != null) canonicalMap["action"] = JsonPrimitive(action)
                if (taskId != null) canonicalMap["taskId"] = JsonPrimitive(taskId)
                val summary = listOfNotNull(action, taskId?.substringAfterLast('/')).joinToString(" ").ifBlank { title }
                if (!summary.isNullOrBlank()) canonicalMap["summary"] = JsonPrimitive(summary)
            }
        }

        if (canonicalMap.isEmpty()) return raw

        return buildJsonObject {
            for ((k, v) in raw) {
                val lk = k.lowercase()
                if (lk == suppressed1 || lk == suppressed2 || lk == suppressed3 || lk == suppressed4) continue
                var duplicatesCanonical = false
                for (ck in canonicalMap.keys) {
                    if (ck.equals(k, ignoreCase = true)) {
                        duplicatesCanonical = true
                        break
                    }
                }
                if (duplicatesCanonical) continue
                put(k, v)
            }
            for ((k, v) in canonicalMap) {
                put(k, v)
            }
        }
    }

    private fun hasWindowsLeadingSlash(path: String): Boolean =
        path.length >= 3 && path[0] == '/' && path[1].isLetter() && path[2] == ':'

    /** Strips URI-style leading `/` before a Windows drive letter (e.g. `/C:/foo` -> `C:/foo`). */
    internal fun cleanWindowsLeadingSlashPath(path: String): String =
        if (hasWindowsLeadingSlash(path)) path.substring(1) else path

    private fun extractFirstChangePath(raw: JsonObject): String? {
        val changes = raw["changes"] as? JsonArray ?: return null
        val first = changes.firstOrNull() as? JsonObject ?: return null
        return first.firstStr("path", "filePath", "file_path")
    }

    private fun sanitizeMcpSegment(raw: String): String =
        raw.trim().replace(MCP_SEGMENT_REGEX, "_").ifEmpty { "unknown" }

    private fun JsonObject.strOrNull(key: String): String? {
        val v = (this[key] as? JsonPrimitive)?.contentOrNull
        return if (!v.isNullOrBlank()) v else null
    }

    private fun JsonObject.firstStr(k1: String): String? = strOrNull(k1)

    private fun JsonObject.firstStr(k1: String, k2: String): String? =
        strOrNull(k1) ?: strOrNull(k2)

    private fun JsonObject.firstStr(k1: String, k2: String, k3: String): String? =
        strOrNull(k1) ?: strOrNull(k2) ?: strOrNull(k3)

    private fun JsonObject.firstStr(k1: String, k2: String, k3: String, k4: String): String? =
        strOrNull(k1) ?: strOrNull(k2) ?: strOrNull(k3) ?: strOrNull(k4)

    private fun JsonObject.firstStr(vararg keys: String): String? {
        for (k in keys) {
            val v = (this[k] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun JsonObject.firstInt(k1: String, k2: String): Int? =
        (this[k1] as? JsonPrimitive)?.intOrNull ?: (this[k2] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.firstInt(k1: String, k2: String, k3: String): Int? =
        (this[k1] as? JsonPrimitive)?.intOrNull
            ?: (this[k2] as? JsonPrimitive)?.intOrNull
            ?: (this[k3] as? JsonPrimitive)?.intOrNull
}
