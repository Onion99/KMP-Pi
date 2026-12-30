package dev.pik.coding.session

import dev.pik.agent.asAssistantOrNull
import dev.pik.agent.asLlmOrNull
import dev.pik.agent.asToolResultOrNull
import dev.pik.agent.asUserOrNull
import dev.pik.agent.toAgentMessage
import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.ContentBlock
import dev.pik.ai.model.ImageContent
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ThinkingContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.util.contentText
import dev.pik.coding.messages.asBashExecutionOrNull
import dev.pik.coding.messages.asBranchSummaryOrNull
import dev.pik.coding.messages.asCompactionSummaryOrNull
import dev.pik.coding.messages.asCustomAppOrNull
import kotlinx.serialization.json.JsonObject

/**
 * Exports a [SessionManager]'s active branch (or full history) into a clean, self-contained HTML5 document
 * suitable for sharing, archiving, or offline inspection. Respects [ContextEditEntry] deletions/replacements
 * and streams HTML escaping directly into the output buffer without intermediate full-document String copies.
 */
public fun exportSessionToHtml(
    sessionManager: SessionManager,
    title: String? = null,
    leafId: String? = sessionManager.getLeafId(),
    applyContextEdits: Boolean = false,
): String {
    val header = sessionManager.getHeader()
    val rawBranch = sessionManager.getBranch(leafId)

    // Optionally apply ContextEditEntry omissions and replacements so redacted/deleted content can be excluded.
    val branch = if (!applyContextEdits) {
        rawBranch
    } else {
        val omittedIds = HashSet<String>()
        val replacements = HashMap<String, List<ContentBlock>>()
        for (entry in rawBranch) {
            if (entry is ContextEditEntry) {
                if (entry.replacement == null) {
                    omittedIds.add(entry.targetId)
                    replacements.remove(entry.targetId)
                } else {
                    omittedIds.remove(entry.targetId)
                    replacements[entry.targetId] = entry.replacement.content
                }
            }
        }
        rawBranch.mapNotNull { entry ->
            if (entry.id in omittedIds) return@mapNotNull null
            val repl = replacements[entry.id]
            if (repl != null) {
                when (entry) {
                    is SessionMessageEntry -> {
                        val replacedMsg = when (val llm = entry.message.asLlmOrNull()) {
                            is dev.pik.ai.model.UserMessage -> llm.copy(content = repl).toAgentMessage()
                            is AssistantMessage -> llm.copy(content = repl).toAgentMessage()
                            is dev.pik.ai.model.ToolResultMessage -> llm.copy(content = repl).toAgentMessage()
                            else -> entry.message
                        }
                        entry.copy(message = replacedMsg)
                    }
                    is CustomMessageEntry -> entry.copy(content = repl)
                    else -> entry
                }
            } else {
                entry
            }
        }
    }

    val sessionName = title?.takeIf { it.isNotBlank() }
        ?: sessionManager.getSessionName()?.takeIf { it.isNotBlank() }
        ?: "Pik Session ${header?.id?.take(8) ?: ""}".trim()

    var totalInput = 0L
    var totalOutput = 0L
    var totalCacheRead = 0L
    var totalCacheWrite = 0L
    var totalCost = 0.0
    var userCount = 0
    var assistantCount = 0
    var toolCallCount = 0

    for (entry in branch) {
        when (entry) {
            is SessionMessageEntry -> when (entry.message.role) {
                "user" -> userCount++
                "assistant" -> {
                    assistantCount++
                    val asst = entry.message.asAssistantOrNull()
                    if (asst != null) {
                        totalInput += asst.usage.input
                        totalOutput += asst.usage.output
                        totalCacheRead += asst.usage.cacheRead
                        totalCacheWrite += asst.usage.cacheWrite
                        totalCost += asst.usage.cost.total
                        toolCallCount += asst.content.count { it is ToolCall }
                    }
                }
            }
            is UsageEntry -> {
                totalInput += entry.usage.input
                totalOutput += entry.usage.output
                totalCacheRead += entry.usage.cacheRead
                totalCacheWrite += entry.usage.cacheWrite
                totalCost += entry.usage.cost.total
            }
            else -> Unit
        }
    }

    return buildString(maxOf(4096, branch.size * 256)) {
        appendLine("<!DOCTYPE html>")
        appendLine("<html lang=\"en\">")
        appendLine("<head>")
        appendLine("  <meta charset=\"UTF-8\" />")
        appendLine("  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\" />")
        append("  <title>"); appendEscapedHtml(this, sessionName); appendLine("</title>")
        appendLine("  <style>")
        appendLine(EXPORT_CSS)
        appendLine("  </style>")
        appendLine("</head>")
        appendLine("<body>")
        appendLine("  <header class=\"session-header\">")
        append("    <h1>"); appendEscapedHtml(this, sessionName); appendLine("</h1>")
        appendLine("    <div class=\"meta\">")
        header?.let {
            append("      <span><strong>ID:</strong> "); appendEscapedHtml(this, it.id); appendLine("</span>")
            append("      <span><strong>CWD:</strong> <code>"); appendEscapedHtml(this, it.cwd); appendLine("</code></span>")
            append("      <span><strong>Created:</strong> "); appendEscapedHtml(this, it.timestamp); appendLine("</span>")
        }
        appendLine("      <span><strong>Turns:</strong> $userCount user / $assistantCount assistant / $toolCallCount tool calls</span>")
        append("      <span><strong>Tokens:</strong> in=$totalInput out=$totalOutput")
        if (totalCacheRead > 0L) append(" cacheRead=$totalCacheRead")
        if (totalCacheWrite > 0L) append(" cacheWrite=$totalCacheWrite")
        appendLine("</span>")
        if (totalCost > 0.0) {
            appendLine("      <span><strong>Cost:</strong> $${formatCost(totalCost)}</span>")
        }
        appendLine("    </div>")
        appendLine("  </header>")
        appendLine("  <main class=\"transcript\">")

        for (entry in branch) {
            when (entry) {
                is SessionMessageEntry -> renderMessageEntryHtml(this, entry)
                is ModelChangeEntry -> {
                    append("    <div class=\"event-badge\">Model switched to <code>")
                    appendEscapedHtml(this, entry.provider)
                    append('/')
                    appendEscapedHtml(this, entry.modelId)
                    appendLine("</code></div>")
                }
                is ThinkingLevelChangeEntry -> {
                    append("    <div class=\"event-badge\">Thinking level set to <code>")
                    appendEscapedHtml(this, entry.thinkingLevel)
                    appendLine("</code></div>")
                }
                is CompactionEntry -> {
                    appendLine("    <section class=\"card compaction\">")
                    appendLine("      <div class=\"card-header\">Context Compaction (${entry.tokensBefore} tokens before)</div>")
                    append("      <pre>"); appendEscapedHtml(this, entry.summary); appendLine("</pre>")
                    appendLine("    </section>")
                }
                is BranchSummaryEntry -> {
                    appendLine("    <section class=\"card branch-summary\">")
                    append("      <div class=\"card-header\">Branch Summary (from "); appendEscapedHtml(this, entry.fromId); appendLine(")</div>")
                    append("      <pre>"); appendEscapedHtml(this, entry.summary); appendLine("</pre>")
                    appendLine("    </section>")
                }
                is CustomMessageEntry -> if (entry.display) {
                    appendLine("    <section class=\"card custom\">")
                    append("      <div class=\"card-header\">"); appendEscapedHtml(this, entry.customType); appendLine("</div>")
                    renderBlocksHtml(this, entry.content)
                    appendLine("    </section>")
                }
                else -> Unit
            }
        }

        appendLine("  </main>")
        appendLine("</body>")
        appendLine("</html>")
    }
}

private fun renderMessageEntryHtml(sb: StringBuilder, entry: SessionMessageEntry) {
    val msg = entry.message
    val bash = msg.asBashExecutionOrNull()
    if (bash != null) {
        sb.appendLine("    <section class=\"card bash\">")
        sb.append("      <div class=\"card-header\">! "); appendEscapedHtml(sb, bash.command); sb.appendLine(" (exit ${bash.exitCode ?: "?"})</div>")
        sb.append("      <pre>"); appendEscapedHtml(sb, bash.output); sb.appendLine("</pre>")
        sb.appendLine("    </section>")
        return
    }
    val comp = msg.asCompactionSummaryOrNull()
    if (comp != null) {
        sb.appendLine("    <section class=\"card compaction\">")
        sb.appendLine("      <div class=\"card-header\">Compaction Summary</div>")
        sb.append("      <pre>"); appendEscapedHtml(sb, comp.summary); sb.appendLine("</pre>")
        sb.appendLine("    </section>")
        return
    }
    val br = msg.asBranchSummaryOrNull()
    if (br != null) {
        sb.appendLine("    <section class=\"card branch-summary\">")
        sb.appendLine("      <div class=\"card-header\">Branch Summary</div>")
        sb.append("      <pre>"); appendEscapedHtml(sb, br.summary); sb.appendLine("</pre>")
        sb.appendLine("    </section>")
        return
    }
    val custom = msg.asCustomAppOrNull()
    if (custom != null) {
        if (custom.display) {
            sb.appendLine("    <section class=\"card custom\">")
            sb.append("      <div class=\"card-header\">"); appendEscapedHtml(sb, custom.customType); sb.appendLine("</div>")
            renderBlocksHtml(sb, custom.content)
            sb.appendLine("    </section>")
        }
        return
    }

    val user = msg.asUserOrNull()
    if (user != null) {
        sb.appendLine("    <section class=\"card user\">")
        sb.append("      <div class=\"card-header\">User <span class=\"ts\">"); appendEscapedHtml(sb, entry.timestamp); sb.appendLine("</span></div>")
        renderBlocksHtml(sb, user.content)
        sb.appendLine("    </section>")
        return
    }

    val asst = msg.asAssistantOrNull()
    if (asst != null) {
        sb.appendLine("    <section class=\"card assistant\">")
        sb.append("      <div class=\"card-header\">Assistant <code>")
        appendEscapedHtml(sb, asst.provider); sb.append('/'); appendEscapedHtml(sb, asst.model)
        sb.append("</code> <span class=\"ts\">"); appendEscapedHtml(sb, entry.timestamp); sb.appendLine("</span></div>")
        renderAssistantBlocksHtml(sb, asst)
        sb.appendLine("    </section>")
        return
    }

    val tr = msg.asToolResultOrNull()
    if (tr != null) {
        val errClass = if (tr.isError) " error" else ""
        sb.appendLine("    <section class=\"card tool-result$errClass\">")
        sb.append("      <div class=\"card-header\">Tool Result: <code>"); appendEscapedHtml(sb, tr.toolName); sb.append("</code> ")
        sb.append(if (tr.isError) "<span class=\"badge-err\">ERROR</span>" else "<span class=\"badge-ok\">OK</span>")
        sb.appendLine("</div>")
        renderBlocksHtml(sb, tr.content)
        sb.appendLine("    </section>")
        return
    }

    // Skip raw system prompt in default transcript body to keep exported HTML readable
    if (msg.role == "system") return
}

private fun renderAssistantBlocksHtml(sb: StringBuilder, asst: AssistantMessage) {
    for (block in asst.content) {
        when (block) {
            is ThinkingContent -> if (block.thinking.isNotBlank()) {
                sb.appendLine("      <details class=\"thinking\"><summary>Thinking</summary>")
                sb.append("        <pre>"); appendEscapedHtml(sb, block.thinking); sb.appendLine("</pre>")
                sb.appendLine("      </details>")
            }
            is TextContent -> if (block.text.isNotEmpty()) {
                sb.append("      <div class=\"text-block\">"); appendEscapedHtml(sb, block.text); sb.appendLine("</div>")
            }
            is ToolCall -> {
                val argsJson = PikAiJson.encodeToString(JsonObject.serializer(), block.arguments)
                sb.appendLine("      <div class=\"tool-call\">")
                sb.append("        <div class=\"tool-call-title\">Tool Call: <code>"); appendEscapedHtml(sb, block.name); sb.appendLine("</code></div>")
                sb.append("        <pre>"); appendEscapedHtml(sb, argsJson); sb.appendLine("</pre>")
                sb.appendLine("      </div>")
            }
            is ImageContent -> {
                sb.append("      <div class=\"image-note\">[image "); appendEscapedHtml(sb, block.mimeType); sb.appendLine("]</div>")
            }
        }
    }
    asst.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
        sb.append("      <div class=\"error-banner\">"); appendEscapedHtml(sb, err); sb.appendLine("</div>")
    }
}

private fun renderBlocksHtml(sb: StringBuilder, blocks: List<ContentBlock>) {
    for (block in blocks) {
        when (block) {
            is TextContent -> {
                sb.append("      <pre class=\"content-pre\">"); appendEscapedHtml(sb, block.text); sb.appendLine("</pre>")
            }
            is ImageContent -> {
                sb.append("      <div class=\"image-note\">[image "); appendEscapedHtml(sb, block.mimeType); sb.appendLine("]</div>")
            }
            else -> {
                sb.append("      <pre class=\"content-pre\">"); appendEscapedHtml(sb, contentText(listOf(block))); sb.appendLine("</pre>")
            }
        }
    }
}

/**
 * Bulk-span HTML escaper writing directly into [sb] without allocating intermediate escaped strings.
 */
private fun appendEscapedHtml(sb: StringBuilder, raw: String) {
    val len = raw.length
    var runStart = 0
    for (i in 0 until len) {
        val replacement = when (raw[i]) {
            '&' -> "&amp;"
            '<' -> "&lt;"
            '>' -> "&gt;"
            '"' -> "&quot;"
            '\'' -> "&#39;"
            else -> null
        }
        if (replacement != null) {
            if (i > runStart) sb.append(raw, runStart, i)
            sb.append(replacement)
            runStart = i + 1
        }
    }
    if (runStart < len) sb.append(raw, runStart, len)
}

private fun formatCost(cost: Double): String {
    val scaled = kotlin.math.round(cost * 10_000.0).toLong()
    val whole = scaled / 10_000L
    val frac = (scaled % 10_000L).toString().padStart(4, '0')
    return "$whole.$frac"
}

private val EXPORT_CSS = """
    :root {
      color-scheme: dark light;
      --bg: #0f1117;
      --card: #161b22;
      --border: #30363d;
      --text: #e6edf3;
      --muted: #8b949e;
      --accent: #58a6ff;
      --ok: #3fb950;
      --err: #f85149;
    }
    @media (prefers-color-scheme: light) {
      :root {
        --bg: #f6f8fa;
        --card: #ffffff;
        --border: #d0d7de;
        --text: #1f2328;
        --muted: #656d76;
        --accent: #0969da;
        --ok: #1a7f37;
        --err: #cf222e;
      }
    }
    body {
      margin: 0;
      padding: 24px;
      background: var(--bg);
      color: var(--text);
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      line-height: 1.5;
    }
    .session-header, .transcript { max-width: 980px; margin: 0 auto; }
    .session-header { border-bottom: 1px solid var(--border); padding-bottom: 16px; margin-bottom: 24px; }
    .session-header h1 { margin: 0 0 8px 0; font-size: 1.5rem; }
    .meta { display: flex; flex-wrap: wrap; gap: 12px 20px; color: var(--muted); font-size: 0.875rem; }
    .card { background: var(--card); border: 1px solid var(--border); border-radius: 8px; padding: 14px 16px; margin-bottom: 14px; }
    .card.user { border-left: 4px solid var(--accent); }
    .card.assistant { border-left: 4px solid var(--ok); }
    .card.tool-result.error { border-left: 4px solid var(--err); }
    .card-header { font-weight: 600; margin-bottom: 8px; display: flex; align-items: center; gap: 8px; }
    .ts { margin-left: auto; color: var(--muted); font-weight: 400; font-size: 0.8rem; }
    pre, .text-block { margin: 0; white-space: pre-wrap; word-break: break-word; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 0.875rem; }
    .text-block { font-family: inherit; font-size: 0.95rem; margin-bottom: 8px; }
    details.thinking { border: 1px dashed var(--border); border-radius: 6px; padding: 8px 10px; margin-bottom: 10px; color: var(--muted); }
    .tool-call { border: 1px solid var(--border); border-radius: 6px; padding: 8px 10px; margin-top: 8px; }
    .tool-call-title { font-size: 0.85rem; color: var(--accent); margin-bottom: 4px; }
    .event-badge { text-align: center; color: var(--muted); font-size: 0.82rem; margin: 12px 0; }
    .badge-ok { color: var(--ok); font-size: 0.78rem; }
    .badge-err, .error-banner { color: var(--err); font-size: 0.85rem; }
""".trimIndent()
