package dev.pik.coding.runtime

import dev.pik.agent.AgentMessage
import dev.pik.agent.RuntimeCapabilities
import dev.pik.agent.asAssistantOrNull
import dev.pik.ai.model.PikAiJson
import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.cli.driver.CliApprovalDecision
import dev.pik.cli.driver.CliApprovalHandler
import dev.pik.cli.driver.CliApprovalRequest
import dev.pik.cli.session.CLI_SESSION_BINDING_CUSTOM_TYPE
import dev.pik.cli.session.CliSessionBinding
import dev.pik.cli.session.CliSessionBindingStore
import dev.pik.cli.session.CliSyncPlan
import dev.pik.coding.extensions.ExtensionUiContext
import dev.pik.coding.session.BranchSummaryEntry
import dev.pik.coding.session.CompactionEntry
import dev.pik.coding.session.CustomEntry
import dev.pik.coding.session.SessionEntry
import dev.pik.coding.session.SessionManager
import dev.pik.coding.session.SessionMessageEntry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * [CliSessionBindingStore] backed by Pi's v3 JSONL [SessionManager].
 *
 * Axis 3 optimization: maintains an incremental O(1)-amortized index over `pik.cli.binding`
 * entries synced via [SessionManager.getEntryCountAndLastId] + [SessionManager.getEntriesSlice],
 * and implements [planSyncFast] with backward early-stop traversal via [SessionManager.getEntry]
 * (Path A executes in O(1) with zero `getBranch()` or `getEntries()` list allocations).
 */
public class SessionManagerCliBindingStore(
    private val sessionManagerProvider: () -> SessionManager,
) : CliSessionBindingStore {

    private data class IndexedBindingRecord(
        val entryId: String,
        val binding: CliSessionBinding,
    )

    private val indexLock: PikLock = createPikLock()
    private var indexedManager: SessionManager? = null
    private var indexedSessionId: String = ""
    private var indexedCount: Int = 0
    private var indexedLastId: String? = null
    private val bindingByEntryId = HashMap<String, CliSessionBinding>()
    private val bindingsByProviderLower = HashMap<String, HashMap<String, CliSessionBinding>>()
    private var providerSnapshots: Map<String, Map<String, CliSessionBinding>> = emptyMap()
    private val tipsByRemoteId = HashMap<String, MutableList<IndexedBindingRecord>>()

    private fun lookupProviderSnapshotLocked(providerId: String): Map<String, CliSessionBinding>? {
        val snap = providerSnapshots
        if (snap.isEmpty()) return null
        snap[providerId]?.let { return it }
        var hasUpper = false
        for (i in 0 until providerId.length) {
            if (providerId[i].isUpperCase()) {
                hasUpper = true
                break
            }
        }
        return if (hasUpper) snap[providerId.lowercase()] else null
    }

    private fun ensureIndexSyncedLocked(sm: SessionManager, count: Int, lastId: String?, sessionId: String) {
        if (indexedManager === sm && indexedSessionId == sessionId && indexedCount == count && indexedLastId == lastId) {
            return
        }
        val sameInstance = indexedManager === sm && indexedSessionId == sessionId
        val (startIdx, slice) = if (sameInstance && count >= indexedCount) {
            sm.getCustomEntriesSlice(CLI_SESSION_BINDING_CUSTOM_TYPE, indexedCount, indexedLastId)
        } else {
            sm.getCustomEntriesSlice(CLI_SESSION_BINDING_CUSTOM_TYPE, 0, null)
        }
        if (startIdx == 0) {
            bindingByEntryId.clear()
            bindingsByProviderLower.clear()
            tipsByRemoteId.clear()
        }
        for (entry in slice) {
            indexEntryLocked(sm, entry)
        }
        if (startIdx == 0 || slice.isNotEmpty()) {
            providerSnapshots = if (bindingsByProviderLower.isEmpty()) {
                emptyMap()
            } else {
                HashMap<String, Map<String, CliSessionBinding>>(bindingsByProviderLower.size * 2).also { snap ->
                    for ((provLower, map) in bindingsByProviderLower) {
                        snap[provLower] = HashMap(map)
                    }
                }
            }
        }
        indexedManager = sm
        indexedSessionId = sessionId
        indexedCount = count
        indexedLastId = lastId
    }

    private fun ensureIndexSynced(sm: SessionManager) {
        val (count, lastId) = sm.getEntryCountAndLastId()
        val sessionId = sm.getSessionId()
        indexLock.withLock {
            ensureIndexSyncedLocked(sm, count, lastId, sessionId)
        }
    }

    private fun ensureIndexSyncedAndLookupProvider(
        sm: SessionManager,
        providerId: String,
    ): Map<String, CliSessionBinding>? {
        val (count, lastId) = sm.getEntryCountAndLastId()
        val sessionId = sm.getSessionId()
        return indexLock.withLock {
            ensureIndexSyncedLocked(sm, count, lastId, sessionId)
            lookupProviderSnapshotLocked(providerId)
        }
    }

    /**
     * Maintains the maximal anti-chain of tips per `remoteSessionId`: whenever a newly appended
     * binding entry descends from an existing tip of the same `remoteSessionId`, the subsumed
     * ancestor tip is replaced. Thus `tipsByRemoteId[remoteId]` holds size 1 for linear sessions
     * of any length, making both Path A and Path B supersession checks strictly O(1).
     */
    private fun indexEntryLocked(sm: SessionManager, entry: SessionEntry) {
        val custom = entry as? CustomEntry ?: return
        if (custom.customType != CLI_SESSION_BINDING_CUSTOM_TYPE) return
        val data = custom.data ?: return
        val parsed = runCatching {
            PikAiJson.decodeFromJsonElement(CliSessionBinding.serializer(), data)
        }.getOrNull() ?: return
        bindingByEntryId[entry.id] = parsed
        bindingsByProviderLower.getOrPut(parsed.providerId.lowercase()) { HashMap() }[entry.id] = parsed
        val tips = tipsByRemoteId.getOrPut(parsed.remoteSessionId) { mutableListOf() }
        if (tips.isNotEmpty()) {
            // Walk backward from entry.parentId in a single SessionManager lock using direct
            // parentSlot pointers until we hit an existing tip for this remoteSessionId.
            val tipEntryIds = if (tips.size == 1) null else tips.mapTo(HashSet(tips.size * 2)) { it.entryId }
            val singleTipId = if (tips.size == 1) tips[0].entryId else null
            val matchedTip = sm.findAncestorMatch(
                startId = entry.parentId,
                matchId = singleTipId,
                matchSet = tipEntryIds,
                stopPredicate = { cid ->
                    val prevBinding = bindingByEntryId[cid]
                    prevBinding != null && prevBinding.remoteSessionId == parsed.remoteSessionId
                },
            )
            if (matchedTip != null) {
                if (singleTipId != null) {
                    tips.clear()
                } else {
                    tips.removeAll { it.entryId == matchedTip }
                }
            }
        }
        tips.add(IndexedBindingRecord(entry.id, parsed))
    }

    override fun currentLeafId(): String? = sessionManagerProvider().getLeafId()

    private fun buildColdStart(sm: SessionManager, maxHandoffChars: Int): CliSyncPlan.ColdStart {
        val slice = sm.buildRecentHandoffSlice(maxHandoffChars)
        return CliSyncPlan.ColdStart(
            handoffMessages = slice.messages,
            omittedPriorMessages = slice.omittedPriorMessages,
            preformattedPrefix = slice.preformattedPrefix,
            preformattedMaxChars = slice.maxChars,
        )
    }

    override fun planSyncFast(
        providerId: String,
        cwd: String,
        capabilities: RuntimeCapabilities,
        maxHandoffChars: Int,
    ): CliSyncPlan {
        val sm = sessionManagerProvider()
        val providerMap = ensureIndexSyncedAndLookupProvider(sm, providerId)
            ?: return buildColdStart(sm, maxHandoffChars)

        val leafId = sm.getLeafId()
            ?: return buildColdStart(sm, maxHandoffChars)

        // O(1) direct leaf hit when the active leaf itself is a binding for `providerId`
        // (common post-turn steady state); otherwise single-lock backward ancestor scan over
        // immutable copy-on-write snapshot with zero per-call HashMap allocation.
        val latest = providerMap[leafId] ?: run {
            val singleEntryId = if (providerMap.size == 1) providerMap.keys.first() else null
            val latestEntryId = sm.findAncestorMatch(
                startId = leafId,
                matchId = singleEntryId,
                matchSet = if (singleEntryId == null) providerMap.keys else null,
                stopPredicate = NEVER_STOP,
            ) ?: return buildColdStart(sm, maxHandoffChars)
            providerMap[latestEntryId] ?: return buildColdStart(sm, maxHandoffChars)
        }

        if (latest.cwd != cwd || latest.remoteSessionId.isBlank()) {
            return buildColdStart(sm, maxHandoffChars)
        }

        val supersededElsewhere = isRemoteSessionSupersededForLatestBindingO1(
            remoteSessionId = latest.remoteSessionId,
            bindingSyncedLeafEntryId = latest.syncedLeafEntryId,
        )

        if (supersededElsewhere) {
            val canForkByCaps = capabilities.supportsSessionFork &&
                (!capabilities.supportsTurnLevelFork || !latest.lastTurnId.isNullOrBlank())
            if (!canForkByCaps) return buildColdStart(sm, maxHandoffChars)
            if (leafId == latest.syncedLeafEntryId) {
                return CliSyncPlan.NativeFork(latest)
            }
            // Any message between syncedLeafEntryId and leafId disqualifies NativeFork -> stop at 1st message slot.
            val deltaCheck = sm.collectCliDeltaLocked(
                leafId = leafId,
                syncedLeafEntryId = latest.syncedLeafEntryId,
                providerId = providerId,
                maxMessages = 0,
                stopOnBoundary = false,
            )
            return if (deltaCheck.foundSyncedAnchor && deltaCheck.deltaReversed.isEmpty()) {
                CliSyncPlan.NativeFork(latest)
            } else {
                buildColdStart(sm, maxHandoffChars)
            }
        }

        if (!capabilities.supportsSessionResume) {
            return buildColdStart(sm, maxHandoffChars)
        }

        if (leafId == latest.syncedLeafEntryId) {
            return CliSyncPlan.ExactResume(latest)
        }

        // Single-lock bounded backward walk: immediately halts on compaction/branch_summary,
        // foreign-provider assistant message, or > 16 messages (never decodes 3,000+ entries).
        val deltaRes = sm.collectCliDeltaLocked(
            leafId = leafId,
            syncedLeafEntryId = latest.syncedLeafEntryId,
            providerId = providerId,
            maxMessages = 16,
            stopOnBoundary = true,
        )
        if (!deltaRes.foundSyncedAnchor || deltaRes.overflowed || deltaRes.crossOrBoundary) {
            return buildColdStart(sm, maxHandoffChars)
        }
        if (deltaRes.deltaReversed.isEmpty()) {
            return CliSyncPlan.ExactResume(latest)
        }
        val delta = ArrayList(deltaRes.deltaReversed)
        delta.reverse()
        return CliSyncPlan.DeltaResume(latest, delta)
    }

    /**
     * Strictly O(1) supersession check when [bindingSyncedLeafEntryId] belongs to the latest binding
     * on the active branch: by the maximal anti-chain invariant of [tipsByRemoteId], no tip can be
     * an ancestor of `latest` (it would have been subsumed), and no binding lies below `latest` on
     * the active branch. Therefore any tip with a different `syncedLeafEntryId` is guaranteed to lie
     * outside the active branch prefix (either downstream of a `/tree` jump or on a sibling branch).
     */
    private fun isRemoteSessionSupersededForLatestBindingO1(
        remoteSessionId: String,
        bindingSyncedLeafEntryId: String,
    ): Boolean = indexLock.withLock {
        val tips = tipsByRemoteId[remoteSessionId] ?: return@withLock false
        for (i in 0 until tips.size) {
            if (tips[i].binding.syncedLeafEntryId != bindingSyncedLeafEntryId) return@withLock true
        }
        false
    }

    private fun isRemoteSessionSupersededFast(
        sm: SessionManager,
        leafId: String,
        remoteSessionId: String,
        bindingSyncedLeafEntryId: String,
    ): Boolean {
        val candidates = indexLock.withLock {
            val tips = tipsByRemoteId[remoteSessionId] ?: return@withLock emptyList()
            tips.mapNotNull { rec ->
                rec.binding.syncedLeafEntryId.takeIf { it != bindingSyncedLeafEntryId }
            }
        }
        if (candidates.isEmpty()) return false
        val remaining = HashSet<String>(candidates.size * 2)
        remaining.addAll(candidates)
        var cur: String? = leafId
        var steps = 0
        while (cur != null && remaining.isNotEmpty()) {
            remaining.remove(cur)
            cur = sm.getEntryParentId(cur)
            steps++
            if (steps > 100_000) break
        }
        return remaining.isNotEmpty()
    }

    override fun findLatestBindingOnBranch(providerId: String): CliSessionBinding? {
        val sm = sessionManagerProvider()
        ensureIndexSynced(sm)
        var cur = sm.getLeafId()
        var steps = 0
        while (cur != null) {
            val b = indexLock.withLock { bindingByEntryId[cur] }
            if (b != null && b.providerId.equals(providerId, ignoreCase = true)) {
                return b
            }
            cur = sm.getEntryParentId(cur)
            steps++
            if (steps > 100_000) break
        }
        return null
    }

    override fun messagesSinceEntry(entryId: String): List<AgentMessage>? {
        val sm = sessionManagerProvider()
        val reversed = ArrayList<AgentMessage>()
        var cur = sm.getLeafId()
        var found = false
        var steps = 0
        while (cur != null) {
            if (cur == entryId) {
                found = true
                break
            }
            val entry = sm.getEntry(cur) ?: break
            if (entry is SessionMessageEntry) {
                reversed.add(entry.message)
            }
            cur = entry.parentId
            steps++
            if (steps > 100_000) break
        }
        if (!found) return null
        reversed.reverse()
        return reversed
    }

    override fun hasCrossBackendOrBoundarySince(entryId: String, providerId: String): Boolean {
        val sm = sessionManagerProvider()
        var cur = sm.getLeafId()
        var steps = 0
        while (cur != null) {
            if (cur == entryId) return false
            val entry = sm.getEntry(cur) ?: return true
            when (entry) {
                is CompactionEntry, is BranchSummaryEntry -> return true
                is SessionMessageEntry -> {
                    val asst = entry.message.asAssistantOrNull()
                    if (asst != null && !asst.provider.equals(providerId, ignoreCase = true)) {
                        return true
                    }
                }
                else -> Unit
            }
            cur = entry.parentId
            steps++
            if (steps > 100_000) break
        }
        return true
    }

    override fun isRemoteSessionSupersededElsewhere(
        remoteSessionId: String,
        bindingSyncedLeafEntryId: String,
    ): Boolean {
        val sm = sessionManagerProvider()
        ensureIndexSynced(sm)
        val leafId = sm.getLeafId() ?: return false
        return isRemoteSessionSupersededFast(sm, leafId, remoteSessionId, bindingSyncedLeafEntryId)
    }

    override fun getBranchContextMessages(): List<AgentMessage> =
        sessionManagerProvider().buildSessionContext().messages

    override fun getBranchContextMessagesForHandoff(maxChars: Int): Pair<List<AgentMessage>, Int> =
        sessionManagerProvider().buildRecentHandoffMessages(maxChars)

    override fun appendBinding(binding: CliSessionBinding) {
        val sm = sessionManagerProvider()
        val encoded = PikAiJson.encodeToJsonElement(CliSessionBinding.serializer(), binding)
        sm.appendCustomEntry(CLI_SESSION_BINDING_CUSTOM_TYPE, encoded)
    }

    private companion object {
        val NEVER_STOP: (String) -> Boolean = { false }
    }
}

/**
 * Bridges CLI backend approval & user-input requests onto [AgentSession.uiContext]
 * (TUI modals or RPC `extension_ui_request`), failing closed in headless/non-interactive mode.
 */
public class ExtensionUiCliApprovalHandler(
    private val uiContextProvider: () -> ExtensionUiContext,
) : CliApprovalHandler {
    private val lock: PikLock = createPikLock()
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
