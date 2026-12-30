package dev.pik.coding.modes.interactive.loop

import dev.pik.ai.model.ThinkingLevel
import dev.pik.cli.config.CliPermissionPolicy
import dev.pik.coding.loop.LoopRoleStore
import dev.pik.coding.loop.RoleEntry
import dev.pik.coding.loop.RoleSource
import dev.pik.coding.loop.RoleSpec
import dev.pik.coding.modes.interactive.InteractiveTheme
import dev.pik.tui.components.SingleLineTextBuffer
import dev.pik.tui.core.Component
import dev.pik.tui.input.KeybindingsManager
import dev.pik.tui.input.MouseEvent
import dev.pik.tui.input.MouseEventKind
import dev.pik.tui.input.isKeyRelease
import dev.pik.tui.input.parseKey
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth

public enum class RoleSaveScope {
    INLINE,
    GLOBAL,
    PROJECT,
}

public data class RoleEditorResult(
    val spec: RoleSpec,
    val saveScope: RoleSaveScope,
)

/**
 * Interactive Role Card editor modal for creating or editing reusable Loop Roles.
 * Supports full [RoleSpec] fields including multi-line `systemPrompt` expansion (`Ctrl+E`)
 * and model picker integration.
 */
public class LoopRoleEditorModal(
    initialEntry: RoleEntry?,
    private val isNew: Boolean,
    private val projectTrusted: Boolean,
    private val keybindings: KeybindingsManager = KeybindingsManager(),
    private val onPickModel: ((currentModel: String?, apply: (String?) -> Unit) -> Unit)? = null,
    private val onEditSystemPrompt: ((currentPrompt: String, apply: (String) -> Unit) -> Unit)? = null,
    private val onSave: (RoleEditorResult) -> Unit,
    private val onCancel: () -> Unit,
) : Component {
    override val capturesViewportInput: Boolean = true

    private enum class Field {
        ID,
        DESCRIPTION,
        MODEL,
        THINKING,
        READ_ONLY,
        CLI_PERMISSION,
        TOOLS,
        NO_TOOLS,
        ENABLE_MCP,
        SYSTEM_PROMPT,
        SAVE_SCOPE,
    }

    private val fields = Field.entries
    private var activeFieldIdx: Int = if (isNew) 0 else 1

    private val baseSpec: RoleSpec = initialEntry?.spec ?: RoleSpec(
        id = "",
        description = "",
        cliPermission = CliPermissionPolicy.ACCEPT_EDITS,
        readOnly = false,
    )

    private val idBuf = SingleLineTextBuffer(baseSpec.id)
    private val descBuf = SingleLineTextBuffer(baseSpec.description)
    private val modelBuf = SingleLineTextBuffer(baseSpec.modelSpec.orEmpty())
    private val toolsBuf = SingleLineTextBuffer(baseSpec.toolNames?.joinToString(", ").orEmpty())
    private val promptSingleBuf = SingleLineTextBuffer(baseSpec.systemPrompt.orEmpty().replace("\r", "").replace("\n", " ↵ "))

    private var fullSystemPrompt: String = baseSpec.systemPrompt.orEmpty()
    private var thinkingLevel: ThinkingLevel? = baseSpec.thinkingLevel
    private var readOnly: Boolean = baseSpec.readOnly
    private var cliPermission: CliPermissionPolicy? = baseSpec.cliPermission
    private var noTools: Boolean = baseSpec.noTools
    private var enableMcp: Boolean? = baseSpec.enableMcp
    private var saveScope: RoleSaveScope = when (initialEntry?.source) {
        RoleSource.PROJECT -> if (projectTrusted) RoleSaveScope.PROJECT else RoleSaveScope.GLOBAL
        RoleSource.GLOBAL -> RoleSaveScope.GLOBAL
        RoleSource.AI_DRAFT -> if (projectTrusted) RoleSaveScope.PROJECT else RoleSaveScope.GLOBAL
        else -> if (isNew) RoleSaveScope.GLOBAL else RoleSaveScope.INLINE
    }

    private var errorMessage: String? = null
    private var renderVersion: Long = 0L

    override fun invalidate() {
        renderVersion++
    }

    public fun getErrorMessage(): String? = errorMessage

    private fun activeField(): Field = fields[activeFieldIdx]

    override fun handleMouse(event: MouseEvent, localRow: Int, localCol: Int): Boolean {
        return when (event.kind) {
            MouseEventKind.WHEEL_UP -> {
                moveFocus(-1)
                true
            }
            MouseEventKind.WHEEL_DOWN -> {
                moveFocus(1)
                true
            }
            else -> false
        }
    }

    private fun moveFocus(delta: Int) {
        activeFieldIdx = (activeFieldIdx + delta + fields.size) % fields.size
        errorMessage = null
        invalidate()
    }

    override fun handleInput(data: String) {
        if (isKeyRelease(data)) return
        val parsed = parseKey(data)
        val actions = if (parsed != null) keybindings.actionsForParsedKey(parsed) else emptySet()

        when {
            parsed == "escape" || parsed == "ctrl+c" -> {
                onCancel()
                return
            }
            parsed == "ctrl+s" || parsed == "alt+enter" || parsed == "ctrl+enter" -> {
                attemptSave()
                return
            }
            parsed == "ctrl+e" -> {
                val cb = onEditSystemPrompt
                if (cb != null) {
                    cb(fullSystemPrompt) { updated ->
                        fullSystemPrompt = updated
                        promptSingleBuf.setValue(updated.replace("\r", "").replace("\n", " ↵ "))
                        invalidate()
                    }
                    return
                }
            }
            parsed == "up" || parsed == "shift+tab" || "tui.select.up" in actions -> {
                moveFocus(-1)
                return
            }
            parsed == "down" || parsed == "tab" || "tui.select.down" in actions -> {
                moveFocus(1)
                return
            }
            parsed == "enter" -> {
                if (activeField() == Field.MODEL && onPickModel != null) {
                    onPickModel.invoke(modelBuf.value.trim().takeIf { it.isNotEmpty() }) { picked ->
                        modelBuf.setValue(picked.orEmpty())
                        invalidate()
                    }
                    return
                }
                if (activeField() == Field.SYSTEM_PROMPT && onEditSystemPrompt != null) {
                    onEditSystemPrompt.invoke(fullSystemPrompt) { updated ->
                        fullSystemPrompt = updated
                        promptSingleBuf.setValue(updated.replace("\r", "").replace("\n", " ↵ "))
                        invalidate()
                    }
                    return
                }
                if (activeField() == Field.SAVE_SCOPE) {
                    attemptSave()
                    return
                }
                moveFocus(1)
                return
            }
        }

        val field = activeField()
        when (field) {
            Field.ID -> {
                if (!isNew) return
                if (idBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                    errorMessage = null
                    invalidate()
                }
            }
            Field.DESCRIPTION -> {
                if (descBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                    invalidate()
                }
            }
            Field.MODEL -> {
                if (modelBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                    invalidate()
                }
            }
            Field.TOOLS -> {
                if (toolsBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                    invalidate()
                }
            }
            Field.SYSTEM_PROMPT -> {
                if (promptSingleBuf.handleEditInput(data, keybindings) != SingleLineTextBuffer.EditResult.IGNORED) {
                    fullSystemPrompt = promptSingleBuf.value.replace(" ↵ ", "\n")
                    invalidate()
                }
            }
            Field.THINKING -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    val opts: List<ThinkingLevel?> = listOf(null) + ThinkingLevel.entries
                    val cur = opts.indexOf(thinkingLevel).coerceAtLeast(0)
                    val delta = if (parsed == "left") -1 else 1
                    thinkingLevel = opts[(cur + delta + opts.size) % opts.size]
                    invalidate()
                }
            }
            Field.READ_ONLY -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    readOnly = !readOnly
                    if (readOnly) {
                        if (cliPermission == null || cliPermission == CliPermissionPolicy.ACCEPT_EDITS ||
                            cliPermission == CliPermissionPolicy.AUTO || cliPermission == CliPermissionPolicy.YOLO
                        ) {
                            cliPermission = CliPermissionPolicy.PLAN
                        }
                        if (toolsBuf.value.isBlank()) {
                            toolsBuf.setValue("read, grep, find, ls")
                        }
                    }
                    invalidate()
                }
            }
            Field.CLI_PERMISSION -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    val opts: List<CliPermissionPolicy?> = if (readOnly) {
                        listOf(null, CliPermissionPolicy.PLAN, CliPermissionPolicy.ASK)
                    } else {
                        listOf(
                            null,
                            CliPermissionPolicy.PLAN,
                            CliPermissionPolicy.ASK,
                            CliPermissionPolicy.ACCEPT_EDITS,
                            CliPermissionPolicy.AUTO,
                            CliPermissionPolicy.YOLO,
                        )
                    }
                    val cur = opts.indexOf(cliPermission).let { if (it < 0) 0 else it }
                    val delta = if (parsed == "left") -1 else 1
                    cliPermission = opts[(cur + delta + opts.size) % opts.size]
                    invalidate()
                }
            }
            Field.NO_TOOLS -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    noTools = !noTools
                    invalidate()
                }
            }
            Field.ENABLE_MCP -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    val opts = listOf(null, true, false)
                    val cur = opts.indexOf(enableMcp).coerceAtLeast(0)
                    val delta = if (parsed == "left") -1 else 1
                    enableMcp = opts[(cur + delta + opts.size) % opts.size]
                    invalidate()
                }
            }
            Field.SAVE_SCOPE -> {
                if (parsed == "left" || parsed == "right" || parsed == "space") {
                    val opts = if (projectTrusted) {
                        listOf(RoleSaveScope.INLINE, RoleSaveScope.GLOBAL, RoleSaveScope.PROJECT)
                    } else {
                        listOf(RoleSaveScope.INLINE, RoleSaveScope.GLOBAL)
                    }
                    val cur = opts.indexOf(saveScope).let { if (it < 0) 0 else it }
                    val delta = if (parsed == "left") -1 else 1
                    saveScope = opts[(cur + delta + opts.size) % opts.size]
                    invalidate()
                }
            }
        }
    }

    private fun attemptSave() {
        val cleanId = idBuf.value.trim()
        if (!LoopRoleStore.isValidSafeId(cleanId)) {
            errorMessage = "Role ID 无效：仅允许字母、数字、. _ -（如 godot-architect）"
            activeFieldIdx = 0
            invalidate()
            return
        }
        val parsedTools = toolsBuf.value
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
        val finalPrompt = fullSystemPrompt.trim().takeIf { it.isNotEmpty() }
        val spec = baseSpec.copy(
            id = cleanId,
            description = descBuf.value.trim(),
            systemPrompt = finalPrompt,
            modelSpec = modelBuf.value.trim().takeIf { it.isNotEmpty() },
            thinkingLevel = thinkingLevel,
            toolNames = parsedTools,
            noTools = noTools,
            enableMcp = enableMcp,
            cliPermission = cliPermission,
            readOnly = readOnly,
        )
        onSave(RoleEditorResult(spec = spec, saveScope = saveScope))
    }

    override fun render(width: Int): List<String> {
        val safeW = width.coerceAtLeast(36)
        val labelW = 14
        val valW = (safeW - labelW - 5).coerceAtLeast(12)
        val out = ArrayList<String>(18)

        fun padLabel(text: String, targetW: Int): String {
            val pad = (targetW - visibleWidth(text)).coerceAtLeast(0)
            return text + " ".repeat(pad)
        }

        fun renderRow(field: Field, label: String, valueText: String): String {
            val focused = activeField() == field
            val pointer = if (focused) InteractiveTheme.accent("▸ ") else "  "
            val padded = padLabel(label, labelW)
            val styledLabel = if (focused) {
                InteractiveTheme.accentBold(padded)
            } else {
                InteractiveTheme.secondary(padded)
            }
            val line = "$pointer$styledLabel $valueText"
            return if (focused) {
                InteractiveTheme.fillSurface(line, safeW, InteractiveTheme.current.bgSelected)
            } else {
                truncateToWidth(line, safeW)
            }
        }

        fun renderTextBuf(field: Field, buf: SingleLineTextBuffer, placeholder: String): String {
            return if (activeField() == field && (field != Field.ID || isNew)) {
                buf.renderViewport(
                    maxWidth = valW,
                    placeholder = placeholder,
                    valueStyle = InteractiveTheme::primary,
                    placeholderStyle = InteractiveTheme::muted,
                    mutedStyle = InteractiveTheme::muted,
                )
            } else {
                val txt = buf.value.ifEmpty { placeholder }
                val styled = if (buf.value.isEmpty()) InteractiveTheme.muted(txt) else InteractiveTheme.primary(txt)
                truncateToWidth(styled, valW)
            }
        }

        val idVal = if (isNew) {
            renderTextBuf(Field.ID, idBuf, "如 godot-architect / qa-critic")
        } else {
            InteractiveTheme.accentBold(idBuf.value) + " " + InteractiveTheme.muted("(固定)")
        }
        out += renderRow(Field.ID, "Role ID", idVal)
        out += renderRow(Field.DESCRIPTION, "职责描述", renderTextBuf(Field.DESCRIPTION, descBuf, "一句话说明该角色定位与职责..."))

        val modelHint = if (onPickModel != null) " (Enter 选模型)" else ""
        out += renderRow(
            Field.MODEL,
            "模型覆盖",
            renderTextBuf(Field.MODEL, modelBuf, "继承默认模型$modelHint"),
        )

        val thinkLabel = thinkingLevel?.name?.lowercase() ?: "default (继承)"
        out += renderRow(Field.THINKING, "思考深度", InteractiveTheme.primary("◂ $thinkLabel ▸"))

        val roLabel = if (readOnly) {
            InteractiveTheme.toolBadge("RO 只读（禁止写入/改文件）")
        } else {
            InteractiveTheme.success("RW 读写（允许编辑与执行）")
        }
        out += renderRow(Field.READ_ONLY, "读写权限", "◂ $roLabel ▸")

        val permLabel = cliPermission?.let(LoopRoleStore::cliPermissionWireName) ?: "default"
        out += renderRow(Field.CLI_PERMISSION, "CLI 策略", InteractiveTheme.primary("◂ $permLabel ▸"))

        out += renderRow(Field.TOOLS, "允许工具", renderTextBuf(Field.TOOLS, toolsBuf, "留空默认，或 read, grep, find, ls"))
        out += renderRow(
            Field.NO_TOOLS,
            "禁用工具",
            InteractiveTheme.primary("◂ ${if (noTools) "true (纯文本对话)" else "false"} ▸"),
        )
        val mcpLabel = when (enableMcp) {
            null -> "default (继承)"
            true -> "true (启用)"
            false -> "false (禁用)"
        }
        out += renderRow(Field.ENABLE_MCP, "MCP 开关", InteractiveTheme.primary("◂ $mcpLabel ▸"))

        val lineCount = if (fullSystemPrompt.isBlank()) 0 else fullSystemPrompt.lines().size
        val promptSuffix = if (onEditSystemPrompt != null) " [${lineCount}行 · Ctrl+E 展开]" else ""
        val suffixCols = visibleWidth(promptSuffix)
        val promptVal = if (activeField() == Field.SYSTEM_PROMPT) {
            promptSingleBuf.renderViewport(
                maxWidth = (valW - suffixCols).coerceAtLeast(8),
                placeholder = "输入角色 System Prompt...",
                valueStyle = InteractiveTheme::primary,
                placeholderStyle = InteractiveTheme::muted,
                mutedStyle = InteractiveTheme::muted,
            ) + InteractiveTheme.muted(promptSuffix)
        } else {
            val preview = fullSystemPrompt.trim().replace("\n", " ↵ ").ifEmpty { "(未设置，按 Ctrl+E 编辑多行 Prompt)" }
            val styled = if (fullSystemPrompt.isBlank()) InteractiveTheme.muted(preview) else InteractiveTheme.primary(preview)
            truncateToWidth(styled, (valW - suffixCols).coerceAtLeast(8)) + InteractiveTheme.muted(promptSuffix)
        }
        out += renderRow(Field.SYSTEM_PROMPT, "System Prompt", promptVal)

        val scopeText = when (saveScope) {
            RoleSaveScope.INLINE -> "仅当前蓝图 (Inline)"
            RoleSaveScope.GLOBAL -> "全局角色卡 (~/.pik/agent/agents)"
            RoleSaveScope.PROJECT -> "项目角色卡 (.pik/agents)"
        }
        val scopeNote = if (!projectTrusted) " " + InteractiveTheme.warning("(项目未信任)") else ""
        out += renderRow(Field.SAVE_SCOPE, "保存位置", InteractiveTheme.accent("◂ $scopeText ▸") + scopeNote)

        out += InteractiveTheme.borderSubtle("─".repeat(safeW))
        errorMessage?.let { err ->
            out += truncateToWidth(InteractiveTheme.error("✖ $err"), safeW)
        }
        val hint = if (safeW < 64) {
            "↑↓切项 · ←→改 · Ctrl+E Prompt · Ctrl+S存 · Esc取消"
        } else {
            "↑↓/Tab 切项 · ←→ 切选项 · Ctrl+E 多行Prompt · Ctrl+S 保存 · Esc 取消"
        }
        out += InteractiveTheme.muted(truncateToWidth(hint, safeW))
        return out
    }
}
