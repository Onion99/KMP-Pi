package dev.pi.coding.runtime

import dev.pi.agent.AgentMessage
import dev.pi.agent.asAssistantOrNull
import dev.pi.ai.model.PiAiJson
import dev.pi.ai.util.PiLock
import dev.pi.ai.util.createPiLock
import dev.pi.cli.driver.CliApprovalDecision
import dev.pi.cli.driver.CliApprovalHandler
import dev.pi.cli.driver.CliApprovalRequest
import dev.pi.cli.session.CLI_SESSION_BINDING_CUSTOM_TYPE
import dev.pi.cli.session.CliSessionBinding
import dev.pi.cli.session.CliSessionBindingStore
import dev.pi.coding.extensions.ExtensionUiContext
import dev.pi.coding.session.BranchSummaryEntry
import dev.pi.coding.session.CompactionEntry
import dev.pi.coding.session.CustomEntry
import dev.pi.coding.session.SessionManager
import dev.pi.coding.session.SessionMessageEntry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * [CliSessionBindingStore] backed by Pi's v3 JSONL [SessionManager].
 * Uses a dynamic provider lambda so session switches (`newSession`, `switchSession`, `fork`) stay live.
 */
public class SessionManagerCliBindingStore(
    private val sessionManagerProvider: () -> SessionManager,
) : CliSessionBindingStore {

    override fun currentLeafId(): String? = sessionManagerProvider().getLeafId()

    override fun findLatestBindingOnBranch(providerId: String): CliSessionBinding? {
        val branch = sessionManagerProvider().getBranch()
        for (i in branch.lastIndex downTo 0) {
            val entry = branch[i] as? CustomEntry ?: continue
            if (entry.customType != CLI_SESSION_BINDING_CUSTOM_TYPE) continue
            val data = entry.data ?: continue
            val parsed = runCatching {
                PiAiJson.decodeFromJsonElement(CliSessionBinding.serializer(), data)
            }.getOrNull() ?: continue
            if (parsed.providerId.equals(providerId, ignoreCase = true)) {
                return parsed
            }
        }
        return null
    }

    override fun messagesSinceEntry(entryId: String): List<AgentMessage>? {
        val branch = sessionManagerProvider().getBranch()
        val idx = branch.indexOfFirst { it.id == entryId }
        if (idx < 0) return null
        val out = mutableListOf<AgentMessage>()
        for (i in (idx + 1) until branch.size) {
            val e = branch[i]
            if (e is SessionMessageEntry) {
                out += e.message
            }
        }
        return out
    }

    override fun hasCrossBackendOrBoundarySince(entryId: String, providerId: String): Boolean {
        val branch = sessionManagerProvider().getBranch()
        val idx = branch.indexOfFirst { it.id == entryId }
        if (idx < 0) return true
        for (i in (idx + 1) until branch.size) {
            when (val e = branch[i]) {
                is CompactionEntry, is BranchSummaryEntry -> return true
                is SessionMessageEntry -> {
                    val asst = e.message.asAssistantOrNull()
                    if (asst != null && !asst.provider.equals(providerId, ignoreCase = true)) {
                        return true
                    }
                }
                else -> Unit
            }
        }
        return false
    }

    override fun isRemoteSessionSupersededElsewhere(
        remoteSessionId: String,
        bindingSyncedLeafEntryId: String,
    ): Boolean {
        val sm = sessionManagerProvider()
        var activeBranchIds: HashSet<String>? = null
        for (entry in sm.getEntries()) {
            val custom = entry as? CustomEntry ?: continue
            if (custom.customType != CLI_SESSION_BINDING_CUSTOM_TYPE) continue
            val obj = custom.data as? JsonObject ?: continue
            val entryRemoteId = (obj["remoteSessionId"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (entryRemoteId != remoteSessionId) continue
            val entrySyncedLeaf = (obj["syncedLeafEntryId"] as? JsonPrimitive)?.contentOrNull ?: continue
            if (entrySyncedLeaf == bindingSyncedLeafEntryId) continue
            // Lazily materialize active branch IDs only if another binding for the same remoteSessionId exists.
            val branchIds = activeBranchIds ?: sm.getBranch().mapTo(HashSet()) { it.id }.also { activeBranchIds = it }
            if (entrySyncedLeaf !in branchIds) {
                return true
            }
        }
        return false
    }

    override fun getBranchContextMessages(): List<AgentMessage> =
        sessionManagerProvider().buildSessionContext().messages

    override fun appendBinding(binding: CliSessionBinding) {
        val encoded = PiAiJson.encodeToJsonElement(CliSessionBinding.serializer(), binding)
        sessionManagerProvider().appendCustomEntry(CLI_SESSION_BINDING_CUSTOM_TYPE, encoded)
    }
}

/**
 * Bridges CLI backend approval & user-input requests onto [AgentSession.uiContext]
 * (TUI modals or RPC `extension_ui_request`), failing closed in headless/non-interactive mode.
 */
public class ExtensionUiCliApprovalHandler(
    private val uiContextProvider: () -> ExtensionUiContext,
) : CliApprovalHandler {
    private val lock: PiLock = createPiLock()
    private val sessionApprovedKeys = HashSet<String>()

    public fun clearSessionApprovals() {
        lock.withLock { sessionApprovedKeys.clear() }
    }

    override suspend fun requestApproval(request: CliApprovalRequest): CliApprovalDecision {
        val ui = uiContextProvider()
        if (!ui.hasUi) {
            return CliApprovalDecision.Deny(
                reason = "Non-interactive mode cannot prompt for CLI tool approval (${request.title}). " +
                    "Re-run with --cli-permission accept-edits, auto, or yolo.",
            )
        }

        if (request.kind == CliApprovalRequest.Kind.USER_INPUT) {
            val answer = ui.input(title = request.title, placeholder = request.detail)
            return if (answer != null) {
                CliApprovalDecision.TextAnswer(mapOf("answer" to answer))
            } else {
                CliApprovalDecision.CancelTurn("User cancelled input")
            }
        }

        val approvalKey = "${request.providerId}|${request.kind}|${request.command ?: request.filePath ?: request.title}"
        if (lock.withLock { approvalKey in sessionApprovedKeys }) {
            val allowOpt = request.options.firstOrNull {
                it.effect == CliApprovalRequest.Effect.ALLOW_SESSION || it.effect == CliApprovalRequest.Effect.ALLOW_ONCE
            }
            return CliApprovalDecision.AllowOnce(optionId = allowOpt?.id)
        }

        val options = request.options.ifEmpty {
            listOf(
                CliApprovalRequest.Option("allow_once", "Allow once", CliApprovalRequest.Effect.ALLOW_ONCE),
                CliApprovalRequest.Option("allow_session", "Allow for session", CliApprovalRequest.Effect.ALLOW_SESSION),
                CliApprovalRequest.Option("deny", "Deny", CliApprovalRequest.Effect.DENY_CONTINUE),
                CliApprovalRequest.Option("cancel", "Cancel turn", CliApprovalRequest.Effect.DENY_ABORT),
            )
        }
        val promptHeader = buildString {
            append(request.title)
            val sub = request.command ?: request.filePath ?: request.detail.takeIf { it.isNotBlank() }
            if (!sub.isNullOrBlank()) {
                append(": ")
                append(sub.replace('\n', ' ').take(100))
            }
        }
        val labels = options.map { it.label }
        val chosenLabel = ui.select(title = promptHeader, options = labels)
            ?: return CliApprovalDecision.CancelTurn("Approval prompt cancelled")
        val chosen = options.firstOrNull { it.label == chosenLabel }
            ?: return CliApprovalDecision.Deny("Unknown approval option")

        return when (chosen.effect) {
            CliApprovalRequest.Effect.ALLOW_ONCE -> CliApprovalDecision.AllowOnce(optionId = chosen.id)
            CliApprovalRequest.Effect.ALLOW_SESSION -> {
                lock.withLock { sessionApprovedKeys.add(approvalKey) }
                CliApprovalDecision.AllowForSession(optionId = chosen.id)
            }
            CliApprovalRequest.Effect.DENY_CONTINUE -> CliApprovalDecision.Deny(optionId = chosen.id)
            CliApprovalRequest.Effect.DENY_ABORT -> CliApprovalDecision.CancelTurn(optionId = chosen.id)
        }
    }
}
