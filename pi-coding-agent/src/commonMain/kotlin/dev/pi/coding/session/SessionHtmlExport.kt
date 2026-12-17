package dev.pi.coding.session

import dev.pi.agent.asAssistantOrNull
import dev.pi.agent.asLlmOrNull
import dev.pi.agent.asToolResultOrNull
import dev.pi.agent.asUserOrNull
import dev.pi.ai.model.AssistantMessage
import dev.pi.ai.model.ContentBlock
import dev.pi.ai.model.ImageContent
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.model.TextContent
import dev.pi.ai.model.ThinkingContent
import dev.pi.ai.model.ToolCall
import dev.pi.ai.util.contentText
import dev.pi.coding.messages.asBashExecutionOrNull
import dev.pi.coding.messages.asBranchSummaryOrNull
import dev.pi.coding.messages.asCompactionSummaryOrNull
import kotlinx.serialization.json.JsonObject

/**
 * Exports a [SessionManager]'s active branch (or full history) into a clean, self-contained HTML5 document
 * suitable for sharing, archiving, or offline inspection.
 */
public fun exportSessionToHtml(
    sessionManager: SessionManager,
    title: String? = null,
    leafId: String? = sessionManager.getLeafId(),
): String {
    val header = sessionManager.getHeader()
    val branch = sessionManager.getBranch(leafId)
    val sessionName = title?.takeIf { it.isNotBlank() }
        ?: sessionManager.getSessionName()?.takeIf { it.isNotBlank() }
        ?: "Pi Session ${header?.id?.take(8) ?: ""}".trim()

    var totalInput = 0L
    var totalOutput = 0L
    var totalCost = 0.0
    var userCount = 0
    var assistantCount = 0
    var toolCallCount = 0

    for (entry in branch) {
        if (entry is SessionMessageEntry) {
            when (entry.message.role) {
                "user" -> userCount++
                "assistant" -> {
                    assistantCount++
                    val asst = entry.message.asAssistantOrNull()
                    if (asst != null) {
                        totalInput += asst.usage.input
                        totalOutput += asst.usage.output
                        totalCost += asst.usage.cost.total
                        toolCallCount += asst.content.count { it is ToolCall }
                    }
                }
            }
        }
    }

    return buildString {
        appendLine("<!DOCTYPE html>")
        appendLine("<html lang=\"en\">")
        appendLine("<head>")
        appendLine("  <meta charset=\"UTF-8\" />")
        appendLine("  <meta name=\"viewport\" content=\"width=device-width, initial-scale=1.0\" />")
        appendLine("  <title>${escapeHtml(sessionName)}</title>")
        appendLine("  <style>")
        appendLine(EXPORT_CSS)
        appendLine("  </style>")
        appendLine("</head>")
        appendLine("<body>")
        appendLine("  <header class=\"session-header\">")
        appendLine("    <h1>${escapeHtml(sessionName)}</h1>")
        appendLine("    <div class=\"meta\">")
        header?.let {
            appendLine("      <span><strong>ID:</strong> ${escapeHtml(it.id)}</span>")
            appendLine("      <span><strong>CWD:</strong> <code>${escapeHtml(it.cwd)}</code></span>")
            appendLine("      <span><strong>Created:</strong> ${escapeHtml(it.timestamp)}</span>")
        }
        appendLine("      <span><strong>Turns:</strong> $userCount user / $assistantCount assistant / $toolCallCount tool calls</span>")
        appendLine("      <span><strong>Tokens:</strong> in=$totalInput out=$totalOutput</span>")
        if (totalCost > 0.0) {
            appendLine("      <span><strong>Cost:</strong> $${formatCost(totalCost)}</span>")
        }
        appendLine("    </div>")
        appendLine("  </header>")
        appendLine("  <main class=\"transcript\">")

        for (entry in branch) {
            when (entry) {
                is SessionMessageEntry -> renderMessageEntryHtml(this, entry)
                is ModelChangeEntry -> appendLine(
                    "    <div class=\"event-badge\">Model switched to <code>${escapeHtml(entry.provider)}/${escapeHtml(entry.modelId)}</code></div>",
                )
                is ThinkingLevelChangeEntry -> appendLine(
                    "    <div class=\"event-badge\">Thinking level set to <code>${escapeHtml(entry.thinkingLevel)}</code></div>",
                )
                is CompactionEntry -> {
                    appendLine("    <section class=\"card compaction\">")
                    appendLine("      <div class=\"card-header\">Context Compaction (${entry.tokensBefore} tokens before)</div>")
                    appendLine("      <pre>${escapeHtml(entry.summary)}</pre>")
                    appendLine("    </section>")
                }
                is BranchSummaryEntry -> {
                    appendLine("    <section class=\"card branch-summary\">")
                    appendLine("      <div class=\"card-header\">Branch Summary (from ${escapeHtml(entry.fromId)})</div>")
                    appendLine("      <pre>${escapeHtml(entry.summary)}</pre>")
                    appendLine("    </section>")
                }
                is CustomMessageEntry -> if (entry.display) {
                    appendLine("    <section class=\"card custom\">")
                    appendLine("      <div class=\"card-header\">${escapeHtml(entry.customType)}</div>")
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
        sb.appendLine("      <div class=\"card-header\">! ${escapeHtml(bash.command)} (exit ${bash.exitCode ?: "?"})</div>")
        sb.appendLine("      <pre>${escapeHtml(bash.output)}</pre>")
        sb.appendLine("    </section>")
        return
    }
    val comp = msg.asCompactionSummaryOrNull()
    if (comp != null) {
        sb.appendLine("    <section class=\"card compaction\">")
        sb.appendLine("      <div class=\"card-header\">Compaction Summary</div>")
        sb.appendLine("      <pre>${escapeHtml(comp.summary)}</pre>")
        sb.appendLine("    </section>")
        return
    }
    val br = msg.asBranchSummaryOrNull()
    if (br != null) {
        sb.appendLine("    <section class=\"card branch-summary\">")
        sb.appendLine("      <div class=\"card-header\">Branch Summary</div>")
        sb.appendLine("      <pre>${escapeHtml(br.summary)}</pre>")
        sb.appendLine("    </section>")
        return
    }

    val user = msg.asUserOrNull()
    if (user != null) {
        sb.appendLine("    <section class=\"card user\">")
        sb.appendLine("      <div class=\"card-header\">User <span class=\"ts\">${escapeHtml(entry.timestamp)}</span></div>")
        renderBlocksHtml(sb, user.content)
        sb.appendLine("    </section>")
        return
    }

    val asst = msg.asAssistantOrNull()
    if (asst != null) {
        sb.appendLine("    <section class=\"card assistant\">")
        sb.appendLine(
            "      <div class=\"card-header\">Assistant <code>${escapeHtml(asst.provider)}/${escapeHtml(asst.model)}</code> " +
                "<span class=\"ts\">${escapeHtml(entry.timestamp)}</span></div>",
        )
        renderAssistantBlocksHtml(sb, asst)
        sb.appendLine("    </section>")
        return
    }

    val tr = msg.asToolResultOrNull()
    if (tr != null) {
        val errClass = if (tr.isError) " error" else ""
        sb.appendLine("    <section class=\"card tool-result$errClass\">")
        sb.appendLine(
            "      <div class=\"card-header\">Tool Result: <code>${escapeHtml(tr.toolName)}</code> " +
                if (tr.isError) "<span class=\"badge-err\">ERROR</span>" else "<span class=\"badge-ok\">OK</span>" +
                    "</div>",
        )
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
                sb.appendLine("        <pre>${escapeHtml(block.thinking)}</pre>")
                sb.appendLine("      </details>")
            }
            is TextContent -> if (block.text.isNotEmpty()) {
                sb.appendLine("      <div class=\"text-block\">${escapeHtml(block.text)}</div>")
            }
            is ToolCall -> {
                val argsJson = PiAiJson.encodeToString(JsonObject.serializer(), block.arguments)
                sb.appendLine("      <div class=\"tool-call\">")
                sb.appendLine("        <div class=\"tool-call-title\">Tool Call: <code>${escapeHtml(block.name)}</code></div>")
                sb.appendLine("        <pre>${escapeHtml(argsJson)}</pre>")
                sb.appendLine("      </div>")
            }
            is ImageContent -> {
                sb.appendLine("      <div class=\"image-note\">[image ${escapeHtml(block.mimeType)}]</div>")
            }
        }
    }
    asst.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
        sb.appendLine("      <div class=\"error-banner\">${escapeHtml(err)}</div>")
    }
}

private fun renderBlocksHtml(sb: StringBuilder, blocks: List<ContentBlock>) {
    for (block in blocks) {
        when (block) {
            is TextContent -> sb.appendLine("      <pre class=\"content-pre\">${escapeHtml(block.text)}</pre>")
            is ImageContent -> sb.appendLine("      <div class=\"image-note\">[image ${escapeHtml(block.mimeType)}]</div>")
            else -> sb.appendLine("      <pre class=\"content-pre\">${escapeHtml(contentText(listOf(block)))}</pre>")
        }
    }
}

private fun escapeHtml(raw: String): String = buildString(raw.length + 16) {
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
