package dev.pi.cli.normalize

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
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

        val canonical = when {
            lower in setOf("bash", "commandexecution", "command_execution", "run_command", "terminal", "shell", "exec") -> "bash"
            lower in setOf("read", "read_file", "view_file", "imageview", "image_view") -> "read"
            lower in setOf("edit", "multiedit", "edit_file", "replace_file_content", "multi_replace_file_content", "apply_patch") -> "edit"
            lower in setOf("write", "write_file", "write_to_file") -> "write"
            lower in setOf("filechange", "file_change") -> {
                val changeKind = rawArgs.firstStr("changeKind", "kind", "action")?.lowercase()
                if (changeKind == "create" || changeKind == "add") "write" else "edit"
            }
            lower in setOf("grep", "grep_search", "search_content") -> "grep"
            lower in setOf("glob", "find", "find_by_name", "find_files") -> "find"
            lower in setOf("ls", "list_dir", "list_directory") -> "ls"
            acpKind != null -> mapAcpKind(acpKind, rawArgs, title)
            else -> "cli:${vendor.lowercase()}:${trimmed.ifEmpty { "tool" }}"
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
        exitCode: Int? = null,
        server: String? = null,
        mcpTool: String? = null,
        extra: JsonObject? = null,
    ): JsonObject = buildJsonObject {
        put("externalTool", rawToolName)
        put("externalVendor", vendor)
        if (!diff.isNullOrBlank()) put("diff", diff)
        if (exitCode != null) put("exitCode", exitCode)
        if (!server.isNullOrBlank()) put("server", server)
        if (!mcpTool.isNullOrBlank()) put("tool", mcpTool)
        if (extra != null) {
            for ((k, v) in extra) {
                if (k !in setOf("externalTool", "externalVendor", "diff", "exitCode", "server", "tool")) {
                    put(k, v)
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
            return synthesizeSimpleDiff(oldText, newText)
        }
        return null
    }

    private fun mapAcpKind(kind: String, rawArgs: JsonObject, title: String?): String = when (kind.lowercase()) {
        "execute" -> "bash"
        "read" -> if (title?.lowercase()?.contains("list") == true) "ls" else "read"
        "edit" -> {
            val hasCreate = title?.lowercase()?.let { "write" in it || "create" in it } == true
            if (hasCreate && rawArgs["content"] != null) "write" else "edit"
        }
        "search" -> if (rawArgs["glob"] != null || title?.lowercase()?.contains("find") == true) "find" else "grep"
        else -> {
            val hint = title?.trim()?.takeIf { it.isNotEmpty() } ?: kind
            "cli:acp:$hint"
        }
    }

    private fun normalizeArgs(canonical: String, raw: JsonObject, title: String?): JsonObject = buildJsonObject {
        for ((k, v) in raw) put(k, v)
        when (canonical) {
            "bash" -> {
                val cmd = raw.firstStr("command", "CommandLine", "cmd") ?: title
                if (cmd != null) put("command", cmd)
            }
            "read" -> {
                val path = raw.firstStr("path", "file_path", "filePath", "Path", "AbsolutePath", "targetFile") ?: title
                if (path != null) put("path", path)
                raw.firstInt("offset", "start_line", "StartLine")?.let { put("offset", it) }
                raw.firstInt("limit", "max_lines")?.let { put("limit", it) }
            }
            "edit" -> {
                val path = raw.firstStr("path", "file_path", "filePath", "TargetFile", "Path")
                    ?: extractFirstChangePath(raw)
                    ?: title
                if (path != null) put("path", path)
            }
            "write" -> {
                val path = raw.firstStr("path", "file_path", "filePath", "TargetFile", "Path")
                    ?: extractFirstChangePath(raw)
                    ?: title
                if (path != null) put("path", path)
                raw.firstStr("content", "Content", "CodeContent", "text")?.let { put("content", it) }
            }
            "grep" -> {
                val pat = raw.firstStr("pattern", "Query", "query", "regex") ?: title
                if (pat != null) put("pattern", pat)
                raw.firstStr("path", "SearchPath", "directory")?.let { put("path", it) }
            }
            "find" -> {
                val pat = raw.firstStr("pattern", "Pattern", "glob") ?: title ?: "*"
                put("pattern", pat)
                raw.firstStr("path", "SearchDirectory", "directory")?.let { put("path", it) }
            }
            "ls" -> {
                val path = raw.firstStr("path", "DirectoryPath", "directory") ?: "."
                put("path", path)
            }
        }
    }

    private fun extractFirstChangePath(raw: JsonObject): String? {
        val changes = raw["changes"] as? JsonArray ?: return null
        val first = changes.firstOrNull() as? JsonObject ?: return null
        return first.firstStr("path", "filePath", "file_path")
    }

    private fun synthesizeSimpleDiff(oldText: String, newText: String): String {
        val sb = StringBuilder()
        sb.append("@@ -1 +1 @@\n")
        for (line in oldText.lines()) sb.append('-').append(line).append('\n')
        for (line in newText.lines()) sb.append('+').append(line).append('\n')
        return sb.toString().trimEnd()
    }

    private fun sanitizeMcpSegment(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { "unknown" }

    private fun JsonObject.firstStr(vararg keys: String): String? {
        for (k in keys) {
            val v = (this[k] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun JsonObject.firstInt(vararg keys: String): Int? {
        for (k in keys) {
            val v = (this[k] as? JsonPrimitive)?.intOrNull
            if (v != null) return v
        }
        return null
    }
}
