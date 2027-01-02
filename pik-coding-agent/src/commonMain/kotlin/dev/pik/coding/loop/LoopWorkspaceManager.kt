package dev.pik.coding.loop

import dev.pik.ai.util.PikLock
import dev.pik.ai.util.createPikLock
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessExecutor
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.ProcessResult
import dev.pik.coding.platform.isWindowsPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public data class AllocatedWorkspace(
    val trackId: String,
    val effectiveCwd: String,
    val readOnly: Boolean,
    val isWorktree: Boolean = false,
    val branchName: String? = null,
    val baseCommitSha: String? = null,
    val mergePolicy: WorktreeMergePolicy = WorktreeMergePolicy.KEEP_BRANCHES,
    val commitEachStep: Boolean = false,
    val cleanupOnSuccess: Boolean = false,
    val repoCwd: String? = null,
    val followTargetTrackId: String? = null,
)

public data class StepGitDelta(
    val preHead: String?,
    val postHead: String?,
    val changedFiles: List<String> = emptyList(),
)

public data class WorktreeFinalizationResult(
    val trackId: String,
    val branchName: String?,
    val merged: Boolean = false,
    val conflict: Boolean = false,
    val patchText: String? = null,
    val message: String = "",
)

/**
 * Pure `commonMain` workspace allocation, Git Worktree lifecycle, cross-worktree [WorkspaceBinding.FollowTrack]
 * resolution, serialized workspace lock fallback, and read/write-aware stagnation fingerprinting.
 */
public class LoopWorkspaceManager(
    private val runId: String,
    private val baseCwd: String,
    private val runDir: String,
    private val fs: FileSystem,
    private val processExecutor: ProcessExecutor,
) {
    private val serializeWriteMutex = Mutex()
    private val worktreeAllocMutex = Mutex()
    private val finalizeWorktreeMutex = Mutex()
    private val gitCacheLock: PikLock = createPikLock()
    private var commitMsgSeq: Long = 0L
    private val cachedSummaryByCwd = LinkedHashMap<String, String>()
    private val cachedBaseSummaryByCwd = LinkedHashMap<String, String>()
    private val lastHeadByCwd = LinkedHashMap<String, String>()
    private val lastCommitDeltaByCwd = LinkedHashMap<String, String>()
    private val lastWorkingDeltaByCwd = LinkedHashMap<String, String>()
    private val lastPorcelainMapByCwd = LinkedHashMap<String, Map<String, String>>()

    private data class ParsedGitStatus(
        val headOid: String,
        val branchHead: String?,
        val porcelainBody: String,
        val shortSummary: String,
    )

    private suspend fun execGit(
        cwd: String,
        timeoutMs: Long,
        vararg args: String,
    ): ProcessResult = processExecutor.executeDirect("git", args.toList(), cwd, timeoutMs = timeoutMs)

    /**
     * O(depth) filesystem check (~0.02 ms) verifying whether [cwd] or any ancestor contains a `.git`
     * directory or worktree gitfile, eliminating pointless subprocess spawns on non-git workspaces.
     */
    private fun hasGitMarker(cwd: String): Boolean {
        var cur: String? = runCatching { fs.normalize(cwd) }.getOrDefault(cwd)
        var hops = 0
        while (cur != null && hops++ < 64) {
            if (fs.exists(fs.resolve(cur, ".git"))) return true
            val parent = fs.parent(cur)
            if (parent == cur) break
            cur = parent
        }
        return false
    }

    private fun parsePorcelainV2(raw: String): ParsedGitStatus {
        var headOid = ""
        var branchHead: String? = null
        val entryLines = StringBuilder()
        val shortLines = StringBuilder()
        var shortLineCount = 0

        for (line in raw.lineSequence()) {
            if (line.isEmpty()) continue
            when {
                line.startsWith("# branch.oid ") -> {
                    val oid = line.substring("# branch.oid ".length).trim()
                    if (oid != "(initial)") headOid = oid
                }
                line.startsWith("# branch.head ") -> {
                    branchHead = line.substring("# branch.head ".length).trim()
                }
                line.startsWith("#") -> Unit
                else -> {
                    if (entryLines.isNotEmpty()) entryLines.append('\n')
                    entryLines.append(line)
                    if (shortLineCount < 40 && shortLines.length < 1500) {
                        val formatted = formatPorcelainV2ShortLine(line)
                        if (formatted.isNotEmpty()) {
                            if (shortLines.isNotEmpty()) shortLines.append('\n')
                            shortLines.append(formatted)
                            shortLineCount++
                        }
                    }
                }
            }
        }
        val summary = if (entryLines.isEmpty()) {
            buildString {
                if (!branchHead.isNullOrBlank()) {
                    append("branch: ").append(branchHead)
                    if (headOid.isNotEmpty()) append(" (").append(headOid.take(10)).append(')')
                    appendLine()
                }
                append("Clean working tree.")
            }.trim()
        } else {
            buildString {
                if (!branchHead.isNullOrBlank()) {
                    append("branch: ").append(branchHead)
                    if (headOid.isNotEmpty()) append(" (").append(headOid.take(10)).append(')')
                    appendLine()
                }
                appendLine("git status --short:")
                append(shortLines.toString().take(1500))
            }.trim()
        }
        return ParsedGitStatus(
            headOid = headOid,
            branchHead = branchHead,
            porcelainBody = entryLines.toString(),
            shortSummary = summary,
        )
    }

    private fun formatPorcelainV2ShortLine(line: String): String = when {
        line.startsWith("? ") -> "?? " + line.substring(2)
        line.startsWith("! ") -> "!! " + line.substring(2)
        line.startsWith("1 ") -> {
            // 1 <XY> <sub> <mH> <mI> <mW> <hH> <hI> <path>
            val xy = line.substring(2, 4)
            var spaces = 0
            var pathStart = -1
            for (i in 2 until line.length) {
                if (line[i] == ' ') {
                    spaces++
                    if (spaces == 7) {
                        pathStart = i + 1
                        break
                    }
                }
            }
            if (pathStart in 1 until line.length) "$xy ${line.substring(pathStart)}" else line
        }
        line.startsWith("2 ") -> {
            // 2 <XY> <sub> <mH> <mI> <mW> <hH> <hI> <X><score> <path>\t<origPath>
            val xy = line.substring(2, 4)
            var spaces = 0
            var pathStart = -1
            for (i in 2 until line.length) {
                if (line[i] == ' ') {
                    spaces++
                    if (spaces == 8) {
                        pathStart = i + 1
                        break
                    }
                }
            }
            if (pathStart in 1 until line.length) "$xy ${line.substring(pathStart).replace('\t', ' ')}" else line
        }
        line.startsWith("u ") -> "UU " + line.substringAfterLast(' ')
        else -> line
    }

    public suspend fun <T> withWriteLockIfNeeded(serialized: Boolean, block: suspend () -> T): T =
        if (serialized) serializeWriteMutex.withLock { block() } else block()

    private suspend fun <T> runNonFatal(block: suspend () -> T): T? = try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }

    public suspend fun detectHeadCommit(cwd: String = baseCwd): String? {
        if (!hasGitMarker(cwd)) return null
        val rev = runNonFatal {
            execGit(cwd, 10_000L, "rev-parse", "HEAD")
        } ?: return null
        return if (rev.exitCode == 0) rev.output.trim().takeIf { it.isNotEmpty() } else null
    }

    /**
     * Allocates workspaces for all parallel branches, resolving non-[WorkspaceBinding.FollowTrack]
     * branches first so read-only auditor tracks can bind directly to their target writer's worktree.
     *
     * Allocation state is strictly scoped to this [branches] invocation (thread-safe for nested parallels)
     * and inherits [parentWorkspace] anchoring and read-only containment when nested inside a parent track.
     */
    public suspend fun allocateParallelWorkspaces(
        branches: List<ParallelBranch>,
        policy: ParallelWorkspacePolicy,
        existingBindings: Map<String, TrackWorkspaceRecord> = emptyMap(),
        parentWorkspace: AllocatedWorkspace? = null,
    ): Map<String, AllocatedWorkspace> {
        val effectiveBase = parentWorkspace?.effectiveCwd ?: baseCwd
        val parentReadOnly = parentWorkspace?.readOnly == true
        val allocated = LinkedHashMap<String, AllocatedWorkspace>(branches.size)
        val newlyCreatedWorktrees = mutableListOf<AllocatedWorkspace>()
        val nonFollow = branches.filter { it.workspace !is WorkspaceBinding.FollowTrack }

        try {
            for (branch in nonFollow) {
                val effectiveBinding = branch.workspace ?: when {
                    parentReadOnly -> WorkspaceBinding.ReadOnlyCwd
                    policy == ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK -> WorkspaceBinding.GitWorktree()
                    else -> WorkspaceBinding.SharedCwd
                }
                val existing = existingBindings[branch.trackId]
                val ws = allocateSingle(
                    trackId = branch.trackId,
                    binding = effectiveBinding,
                    existing = existing,
                    anchorCwd = effectiveBase,
                    forceReadOnly = parentReadOnly,
                    siblingWorkspaces = allocated,
                )
                allocated[branch.trackId] = ws
                if (ws.isWorktree && (existing == null || existing.effectiveCwd != ws.effectiveCwd)) {
                    newlyCreatedWorktrees += ws
                }
            }
            val pendingFollow = branches.filter { it.workspace is WorkspaceBinding.FollowTrack }.toMutableList()
            while (pendingFollow.isNotEmpty()) {
                var progressed = false
                val iter = pendingFollow.iterator()
                while (iter.hasNext()) {
                    val branch = iter.next()
                    val binding = branch.workspace as WorkspaceBinding.FollowTrack
                    val target = allocated[binding.targetTrackId] ?: continue
                    allocated[branch.trackId] = AllocatedWorkspace(
                        trackId = branch.trackId,
                        effectiveCwd = target.effectiveCwd,
                        readOnly = parentReadOnly || binding.readOnly || target.readOnly,
                        isWorktree = false,
                        branchName = target.branchName,
                        baseCommitSha = target.baseCommitSha,
                        followTargetTrackId = binding.targetTrackId,
                    )
                    iter.remove()
                    progressed = true
                }
                if (!progressed) {
                    val unresolved = pendingFollow.joinToString(", ") { b ->
                        val target = (b.workspace as WorkspaceBinding.FollowTrack).targetTrackId
                        "'${b.trackId}' -> '$target'"
                    }
                    throw IllegalStateException("Unresolvable or cyclic FollowTrack workspace bindings: $unresolved")
                }
            }
            return allocated
        } catch (t: Throwable) {
            if (newlyCreatedWorktrees.isNotEmpty()) {
                withContext(NonCancellable) {
                    for (ws in newlyCreatedWorktrees) {
                        val repo = ws.repoCwd ?: baseCwd
                        runCatching { removeWorktreeWithRetry(ws.effectiveCwd, repo) }
                        ws.branchName?.takeIf { it.isNotBlank() }?.let { br ->
                            runCatching { execGit(repo, 15_000L, "branch", "-D", br) }
                        }
                    }
                }
            }
            throw t
        }
    }

    public suspend fun allocateSingle(
        trackId: String,
        binding: WorkspaceBinding,
        existing: TrackWorkspaceRecord? = null,
        anchorCwd: String = baseCwd,
        forceReadOnly: Boolean = false,
        siblingWorkspaces: Map<String, AllocatedWorkspace> = emptyMap(),
    ): AllocatedWorkspace = when (binding) {
        is WorkspaceBinding.SharedCwd -> AllocatedWorkspace(trackId, anchorCwd, readOnly = forceReadOnly)
        is WorkspaceBinding.ReadOnlyCwd -> AllocatedWorkspace(trackId, anchorCwd, readOnly = true)
        is WorkspaceBinding.CustomCwd -> AllocatedWorkspace(
            trackId = trackId,
            effectiveCwd = fs.resolve(anchorCwd, binding.path),
            readOnly = forceReadOnly || binding.readOnly,
        )
        is WorkspaceBinding.FollowTrack -> {
            val target = siblingWorkspaces[binding.targetTrackId]
                ?: AllocatedWorkspace(trackId, anchorCwd, readOnly = forceReadOnly || binding.readOnly)
            AllocatedWorkspace(
                trackId = trackId,
                effectiveCwd = target.effectiveCwd,
                readOnly = forceReadOnly || binding.readOnly || target.readOnly,
                branchName = target.branchName,
                baseCommitSha = target.baseCommitSha,
            )
        }
        is WorkspaceBinding.GitWorktree -> {
            if (forceReadOnly) {
                AllocatedWorkspace(trackId, anchorCwd, readOnly = true)
            } else {
                allocateGitWorktree(trackId, binding, existing, anchorCwd)
            }
        }
    }

    private suspend fun allocateGitWorktree(
        trackId: String,
        binding: WorkspaceBinding.GitWorktree,
        existing: TrackWorkspaceRecord?,
        repoCwd: String = baseCwd,
    ): AllocatedWorkspace = worktreeAllocMutex.withLock {
        require(LoopPlanValidator.isSafeGitRef(binding.baseRef)) { "Unsafe git baseRef: ${binding.baseRef}" }
        require(LoopPlanValidator.isSafeGitRef(binding.branchPrefix)) { "Unsafe git branchPrefix: ${binding.branchPrefix}" }

        // Reuse existing worktree on resume if still present on disk
        if (existing != null && existing.isWorktree && fs.exists(existing.effectiveCwd) && fs.isDirectory(existing.effectiveCwd)) {
            existing.worktreeBranch?.takeIf { it.isNotBlank() }?.let { br ->
                require(LoopPlanValidator.isSafeGitRef(br)) { "Unsafe resumed git worktreeBranch: $br" }
            }
            existing.baseCommitSha?.takeIf { it.isNotBlank() }?.let { sha ->
                require(LoopPlanValidator.isSafeGitRef(sha)) { "Unsafe resumed git baseCommitSha: $sha" }
            }
            val resumedBaseSha = existing.baseCommitSha ?: runNonFatal {
                execGit(existing.effectiveCwd, 15_000L, "merge-base", "HEAD", binding.baseRef)
                    .takeIf { it.exitCode == 0 }?.output?.trim()?.takeIf { it.isNotEmpty() }
            }
            resumedBaseSha?.let { sha ->
                require(LoopPlanValidator.isSafeGitRef(sha)) { "Resolved unsafe resumed baseCommitSha: $sha" }
            }
            return@withLock AllocatedWorkspace(
                trackId = trackId,
                effectiveCwd = existing.effectiveCwd,
                readOnly = false,
                isWorktree = true,
                branchName = existing.worktreeBranch,
                baseCommitSha = resumedBaseSha,
                mergePolicy = binding.mergePolicy,
                commitEachStep = binding.commitEachStep,
                cleanupOnSuccess = binding.cleanupOnSuccess,
                repoCwd = repoCwd,
            )
        }

        val insideGit = execGit(repoCwd, 15_000L, "rev-parse", "--is-inside-work-tree")
        if (insideGit.exitCode != 0 || !insideGit.output.trim().equals("true", ignoreCase = true)) {
            throw IllegalStateException("GitWorktree requested for track '$trackId', but '$repoCwd' is not a git repository")
        }

        val resolvedBase = execGit(repoCwd, 15_000L, "rev-parse", binding.baseRef)
        val baseSha = if (resolvedBase.exitCode == 0) resolvedBase.output.trim() else binding.baseRef
        require(LoopPlanValidator.isSafeGitRef(baseSha)) { "Resolved unsafe base ref '$baseSha'" }

        val safeTrack = sanitizeSegment(trackId)
        val shortRun = sanitizeSegment(runId).let { if (it.length > 16) it.takeLast(12) else it }
        val baseBranchName = "${binding.branchPrefix}/$shortRun/$safeTrack"
        // Place worktrees under <runDir>/worktrees/ (outside target git repo so git status & grep stay clean)
        val worktreesParent = fs.resolve(runDir, "worktrees")
        fs.mkdirs(worktreesParent)
        var branchName = baseBranchName
        var worktreeDir = resolveSafeWorktreeDir(worktreesParent, safeTrack)

        val addRes = execGit(repoCwd, 60_000L, "worktree", "add", "-b", branchName, worktreeDir, baseSha)
        if (addRes.exitCode != 0) {
            val isMergedAncestor = runNonFatal {
                execGit(repoCwd, 15_000L, "merge-base", "--is-ancestor", branchName, baseSha).exitCode == 0
            } ?: false
            val recoveredRes = if (isMergedAncestor && !fs.exists(worktreeDir)) {
                execGit(repoCwd, 60_000L, "worktree", "add", "-B", branchName, worktreeDir, baseSha)
            } else {
                var suffix = 2
                var createdRes = addRes
                while (suffix <= 64) {
                    val candBranch = "$baseBranchName-r$suffix"
                    val candDir = resolveSafeWorktreeDir(worktreesParent, "$safeTrack-r$suffix")
                    if (!fs.exists(candDir)) {
                        val res = execGit(repoCwd, 60_000L, "worktree", "add", "-b", candBranch, candDir, baseSha)
                        if (res.exitCode == 0) {
                            branchName = candBranch
                            worktreeDir = candDir
                            createdRes = res
                            break
                        }
                        createdRes = res
                    }
                    suffix++
                }
                createdRes
            }
            if (recoveredRes.exitCode != 0) {
                throw IllegalStateException(
                    "Failed to create git worktree for track '$trackId': ${addRes.output.trim()} / ${recoveredRes.output.trim()}",
                )
            }
        }

        AllocatedWorkspace(
            trackId = trackId,
            effectiveCwd = worktreeDir,
            readOnly = false,
            isWorktree = true,
            branchName = branchName,
            baseCommitSha = baseSha,
            mergePolicy = binding.mergePolicy,
            commitEachStep = binding.commitEachStep,
            cleanupOnSuccess = binding.cleanupOnSuccess,
            repoCwd = repoCwd,
        )
    }

    /**
     * Commits pending changes inside a worktree after a step when [AllocatedWorkspace.commitEachStep] is enabled
     * (or unconditionally before a fast-forward merge when [force] is true).
     */
    public suspend fun commitWorktreeStepIfDirty(
        workspace: AllocatedWorkspace,
        stepId: String,
        iteration: Int,
        summary: String,
        force: Boolean = false,
    ): Boolean {
        if (!workspace.isWorktree || (!workspace.commitEachStep && !force)) return false
        val status = execGit(workspace.effectiveCwd, 15_000L, "status", "--porcelain")
        if (status.exitCode != 0 || status.output.isBlank()) return false

        val addRes = execGit(workspace.effectiveCwd, 30_000L, "add", "-A")
        if (addRes.exitCode != 0) return false

        val cleanSummary = summary.replace('\n', ' ').replace('\r', ' ').trim().take(72).ifEmpty { "step update" }
        val msg = "pik-loop(${workspace.trackId}/$stepId#$iteration): $cleanSummary\n"
        val seqId = gitCacheLock.withLock { ++commitMsgSeq }
        val msgFile = fs.resolve(runDir, "commit-msg-${sanitizeSegment(workspace.trackId)}-$seqId.txt")
        fs.writeAtomicText(msgFile, msg)
        return try {
            val commitRes = execGit(
                workspace.effectiveCwd,
                30_000L,
                "-c", "user.name=pik-loop",
                "-c", "user.email=pik-loop@local",
                "commit", "-F", msgFile,
            )
            commitRes.exitCode == 0
        } finally {
            runCatching { fs.delete(msgFile) }
        }
    }

    /**
     * Finalizes a worktree after the track finishes (must be invoked AFTER the track's CLI process pool
     * has been closed so Windows file handles on the worktree directory are released).
     */
    public suspend fun finalizeWorktree(
        workspace: AllocatedWorkspace,
        succeeded: Boolean,
    ): WorktreeFinalizationResult = finalizeWorktreeMutex.withLock {
        if (!workspace.isWorktree) {
            return@withLock WorktreeFinalizationResult(workspace.trackId, null, message = "non-worktree")
        }
        val targetRepoCwd = workspace.repoCwd ?: baseCwd
        val branch = workspace.branchName
        if (!branch.isNullOrBlank()) {
            require(LoopPlanValidator.isSafeGitRef(branch)) { "Unsafe git worktree branch name: $branch" }
        }
        workspace.baseCommitSha?.takeIf { it.isNotBlank() }?.let { sha ->
            require(LoopPlanValidator.isSafeGitRef(sha)) { "Unsafe git baseCommitSha: $sha" }
        }
        var patchText: String? = null
        var merged = false
        var conflict = false
        var message = "Kept branch ${branch.orEmpty()} at ${workspace.effectiveCwd}"

        when (workspace.mergePolicy) {
            WorktreeMergePolicy.KEEP_BRANCHES -> Unit
            WorktreeMergePolicy.EXPORT_PATCH_TO_BLACKBOARD -> {
                val maxPatchChars = 32_000
                val diffBase = workspace.baseCommitSha?.takeIf { it.isNotBlank() } ?: "HEAD"
                // Single diff against baseCommitSha captures committed, staged, and unstaged tracked changes without duplication.
                val trackedDiff = execGit(workspace.effectiveCwd, 30_000L, "diff", diffBase)
                val untrackedRes = execGit(workspace.effectiveCwd, 15_000L, "ls-files", "--others", "--exclude-standard")
                val combined = buildString {
                    if (trackedDiff.exitCode == 0 && trackedDiff.output.isNotBlank()) {
                        append(trackedDiff.output)
                        if (!trackedDiff.output.endsWith("\n")) append('\n')
                    }
                    if (untrackedRes.exitCode == 0 && untrackedRes.output.isNotBlank() && length < maxPatchChars) {
                        for (rawLine in untrackedRes.output.lineSequence()) {
                            val rel = rawLine.trim()
                            if (rel.isEmpty() || length >= maxPatchChars) continue
                            appendUntrackedFileDiff(this, workspace.effectiveCwd, rel, maxPatchChars)
                        }
                    }
                }.take(maxPatchChars)
                patchText = combined
                message = "Exported patch (${combined.length} chars) from ${branch.orEmpty()}"
            }
            WorktreeMergePolicy.FAST_FORWARD_IF_CLEAN -> {
                if (succeeded && !branch.isNullOrBlank()) {
                    val preDirty = execGit(workspace.effectiveCwd, 15_000L, "status", "--porcelain")
                    if (preDirty.exitCode == 0 && preDirty.output.isNotBlank()) {
                        val committed = commitWorktreeStepIfDirty(workspace, "final", 0, "final worktree snapshot", force = true)
                        val postDirty = execGit(workspace.effectiveCwd, 15_000L, "status", "--porcelain")
                        if (!committed || postDirty.exitCode != 0 || postDirty.output.isNotBlank()) {
                            conflict = true
                            message = "Failed to commit uncommitted worktree changes on branch $branch before fast-forward merge"
                        }
                    }
                    if (!conflict) {
                        val mergeRes = execGit(targetRepoCwd, 30_000L, "merge", "--ff-only", branch)
                        if (mergeRes.exitCode == 0) {
                            merged = true
                            message = "Fast-forward merged branch $branch into $targetRepoCwd"
                        } else {
                            runCatching { execGit(targetRepoCwd, 15_000L, "merge", "--abort") }
                            conflict = true
                            message = "Could not fast-forward merge branch $branch: ${mergeRes.output.trim().take(300)}"
                        }
                    }
                }
            }
        }

        if (succeeded && workspace.cleanupOnSuccess && !conflict) {
            val allowCleanup = workspace.mergePolicy == WorktreeMergePolicy.EXPORT_PATCH_TO_BLACKBOARD || run {
                val dirty = execGit(workspace.effectiveCwd, 10_000L, "status", "--porcelain")
                dirty.exitCode == 0 && dirty.output.isBlank()
            }
            if (allowCleanup) {
                removeWorktreeWithRetry(workspace.effectiveCwd, targetRepoCwd)
                if (merged && !branch.isNullOrBlank()) {
                    runNonFatal { execGit(targetRepoCwd, 15_000L, "branch", "-d", branch) }
                }
            }
        }

        return@withLock WorktreeFinalizationResult(
            trackId = workspace.trackId,
            branchName = branch,
            merged = merged,
            conflict = conflict,
            patchText = patchText,
            message = message,
        )
    }

    private suspend fun removeWorktreeWithRetry(worktreeDir: String, repoCwd: String = baseCwd) {
        val attempts = if (isWindowsPlatform()) 3 else 1
        for (i in 0 until attempts) {
            val res = runCatching {
                execGit(repoCwd, 30_000L, "worktree", "remove", "--force", worktreeDir)
            }.getOrNull()
            if (res?.exitCode == 0) return
            if (i + 1 < attempts) delay(250L * (i + 1))
        }
    }

    private fun composeSummaryLocked(effectiveCwd: String, baseSummary: String): String {
        val commitDelta = lastCommitDeltaByCwd[effectiveCwd]
        if (!commitDelta.isNullOrBlank()) {
            return "$baseSummary\nRecent step commits:\n$commitDelta"
        }
        val workingDelta = lastWorkingDeltaByCwd[effectiveCwd]
        if (!workingDelta.isNullOrBlank()) {
            return "$baseSummary\nLast step changes:\n$workingDelta"
        }
        return baseSummary
    }

    /** Returns the last observed git HEAD OID for [effectiveCwd] with zero subprocess overhead. */
    public fun currentCachedHeadOid(effectiveCwd: String): String? = gitCacheLock.withLock {
        lastHeadByCwd[effectiveCwd]
    }

    /** Returns the last observed porcelain status map (`path -> shortLine`) with zero subprocess overhead. */
    public fun currentCachedPorcelainMap(effectiveCwd: String): Map<String, String> = gitCacheLock.withLock {
        lastPorcelainMapByCwd[effectiveCwd].orEmpty()
    }

    /**
     * Invalidates cached git summaries (e.g. on pause/resume) so manual user edits outside
     * loop steps are immediately visible on the next step.
     */
    public fun invalidateCache(effectiveCwd: String? = null) {
        gitCacheLock.withLock {
            if (effectiveCwd == null) {
                cachedSummaryByCwd.clear()
                cachedBaseSummaryByCwd.clear()
                lastHeadByCwd.clear()
                lastCommitDeltaByCwd.clear()
                lastWorkingDeltaByCwd.clear()
                lastPorcelainMapByCwd.clear()
            } else {
                cachedSummaryByCwd.remove(effectiveCwd)
                cachedBaseSummaryByCwd.remove(effectiveCwd)
                lastHeadByCwd.remove(effectiveCwd)
                lastCommitDeltaByCwd.remove(effectiveCwd)
                lastWorkingDeltaByCwd.remove(effectiveCwd)
                lastPorcelainMapByCwd.remove(effectiveCwd)
            }
        }
    }

    /**
     * When HEAD advanced during a step (via `commitEachStep=true` or agent `git commit`), captures a
     * bounded `git log --stat` summary in a single direct git invocation so downstream steps see what
     * changed instead of a bare `Clean working tree.`. Clears stale commit deltas when HEAD did not
     * advance so previous commits never stick forever in `<workspace_state>`.
     */
    public suspend fun recordStepCommitDeltaIfHeadChanged(
        effectiveCwd: String,
        preHeadOid: String?,
        postHeadOid: String?,
    ) {
        if (postHeadOid.isNullOrBlank() || postHeadOid == preHeadOid) {
            gitCacheLock.withLock {
                if (lastCommitDeltaByCwd.remove(effectiveCwd) != null) {
                    cachedBaseSummaryByCwd[effectiveCwd]?.let { base ->
                        cachedSummaryByCwd[effectiveCwd] = composeSummaryLocked(effectiveCwd, base)
                    }
                }
            }
            return
        }
        if (!LoopPlanValidator.isSafeGitRef(postHeadOid)) return
        val hasValidPre = !preHeadOid.isNullOrBlank() && LoopPlanValidator.isSafeGitRef(preHeadOid)
        val res = runNonFatal {
            if (hasValidPre) {
                execGit(effectiveCwd, 5_000L, "log", "--stat", "--oneline", "--no-color", "-n", "5", "$preHeadOid..$postHeadOid")
            } else {
                execGit(effectiveCwd, 5_000L, "show", "--stat", "--oneline", "--no-color", "-n", "1", postHeadOid)
            }
        } ?: return
        if (res.exitCode != 0) return
        val trimmed = res.output.trim()
        if (trimmed.isEmpty()) return
        val bounded = if (trimmed.length > 900) trimmed.take(886) + "...(trimmed)" else trimmed
        gitCacheLock.withLock {
            lastHeadByCwd[effectiveCwd] = postHeadOid
            lastCommitDeltaByCwd[effectiveCwd] = bounded
            lastWorkingDeltaByCwd.remove(effectiveCwd)
            val base = cachedBaseSummaryByCwd[effectiveCwd]
            if (base != null) {
                cachedSummaryByCwd[effectiveCwd] = composeSummaryLocked(effectiveCwd, base)
            }
        }
    }

    /**
     * Records either a commit delta (`preHead..postHead`) or a single-step uncommitted working-tree
     * delta (when `commitEachStep = false` and HEAD stayed unchanged), clearing stale previous deltas
     * and returning structured [StepGitDelta] anchors for outgoing mailbox notifications.
     */
    public suspend fun recordStepWorkspaceDelta(
        effectiveCwd: String,
        preHeadOid: String?,
        postHeadOid: String?,
        prePorcelainMap: Map<String, String>,
        postPorcelainBody: String,
    ): StepGitDelta {
        val postMap = parsePorcelainBodyToPathMap(postPorcelainBody)
        if (!postHeadOid.isNullOrBlank() && postHeadOid != preHeadOid && LoopPlanValidator.isSafeGitRef(postHeadOid)) {
            recordStepCommitDeltaIfHeadChanged(effectiveCwd, preHeadOid, postHeadOid)
            val statText = gitCacheLock.withLock {
                lastPorcelainMapByCwd[effectiveCwd] = postMap
                lastCommitDeltaByCwd[effectiveCwd]
            }.orEmpty()
            val files = extractFilesFromGitStat(statText).ifEmpty { postMap.keys.take(20) }
            return StepGitDelta(preHead = preHeadOid, postHead = postHeadOid, changedFiles = files)
        }

        // HEAD did not advance: always clear stale commit delta from any earlier step!
        val newlyChanged = buildList {
            for ((path, line) in postMap) {
                if (prePorcelainMap[path] != line) {
                    add(path)
                }
            }
            for (path in prePorcelainMap.keys) {
                if (path !in postMap) {
                    add(path)
                }
            }
        }

        var workingSummary: String? = null
        val diffStatFiles = mutableListOf<String>()
        if (postMap.isNotEmpty() && hasGitMarker(effectiveCwd)) {
            val diffStatRes = runNonFatal {
                execGit(effectiveCwd, 5_000L, "diff", "--stat", "--no-color", "HEAD")
            }
            val statOut = diffStatRes?.takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
            if (statOut.isNotEmpty()) {
                diffStatFiles += extractFilesFromGitStat(statOut)
            }
            workingSummary = buildString {
                if (newlyChanged.isNotEmpty()) {
                    val shown = newlyChanged.take(15).joinToString(", ")
                    val more = if (newlyChanged.size > 15) " (+${newlyChanged.size - 15} more)" else ""
                    append("Changed/added in last step: ").append(shown).append(more)
                }
                if (statOut.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(if (statOut.length > 600) statOut.take(586) + "...(trimmed)" else statOut)
                }
            }.trim().takeIf { it.isNotEmpty() }
        } else if (newlyChanged.isNotEmpty()) {
            val shown = newlyChanged.take(15).joinToString(", ")
            val more = if (newlyChanged.size > 15) " (+${newlyChanged.size - 15} more)" else ""
            workingSummary = "Changed/added in last step: $shown$more"
        }

        gitCacheLock.withLock {
            lastCommitDeltaByCwd.remove(effectiveCwd)
            if (workingSummary != null) {
                lastWorkingDeltaByCwd[effectiveCwd] = workingSummary
            } else {
                lastWorkingDeltaByCwd.remove(effectiveCwd)
            }
            lastPorcelainMapByCwd[effectiveCwd] = postMap
            cachedBaseSummaryByCwd[effectiveCwd]?.let { base ->
                cachedSummaryByCwd[effectiveCwd] = composeSummaryLocked(effectiveCwd, base)
            }
        }
        val combinedFiles = LinkedHashSet<String>(newlyChanged.size + diffStatFiles.size).apply {
            addAll(newlyChanged)
            addAll(diffStatFiles)
            if (isEmpty()) addAll(postMap.keys)
        }.take(20)
        return StepGitDelta(
            preHead = preHeadOid,
            postHead = postHeadOid?.takeIf { it.isNotBlank() },
            changedFiles = combinedFiles,
        )
    }

    private fun parsePorcelainBodyToPathMap(porcelainBody: String): Map<String, String> {
        if (porcelainBody.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in porcelainBody.lineSequence()) {
            if (line.isBlank()) continue
            val shortLine = formatPorcelainV2ShortLine(line)
            val spaceIdx = shortLine.indexOf(' ')
            val path = if (spaceIdx >= 0 && spaceIdx + 1 < shortLine.length) {
                shortLine.substring(spaceIdx + 1).trim()
            } else {
                shortLine.trim()
            }
            if (path.isNotEmpty()) {
                out[path] = shortLine
            }
        }
        return out
    }

    private fun extractFilesFromGitStat(statOutput: String): List<String> {
        if (statOutput.isBlank()) return emptyList()
        val files = ArrayList<String>()
        for (line in statOutput.lineSequence()) {
            val barIdx = line.indexOf(" | ")
            if (barIdx <= 0) continue
            val path = line.substring(0, barIdx).trim()
            if (path.isNotEmpty()) {
                files += path
                if (files.size >= 20) break
            }
        }
        return files
    }

    /**
     * Collects git HEAD + porcelain snapshot in a single direct `git status --porcelain=v2 --branch`
     * invocation (zero shell wrapper) and refreshes the cached pre-step summary for the next step.
     */
    public suspend fun collectGitProgressSnapshot(
        effectiveCwd: String,
        isReadOnly: Boolean,
    ): Pair<String, String> {
        if (isReadOnly || !hasGitMarker(effectiveCwd)) return "" to ""
        val statusRes = runNonFatal {
            execGit(effectiveCwd, 5_000L, "status", "--porcelain=v2", "--branch")
        } ?: return "" to ""
        if (statusRes.exitCode != 0) return "" to ""
        val parsed = parsePorcelainV2(statusRes.output)
        gitCacheLock.withLock {
            if (parsed.headOid.isNotEmpty()) {
                val prevHead = lastHeadByCwd[effectiveCwd]
                if (prevHead != null && prevHead != parsed.headOid) {
                    lastCommitDeltaByCwd.remove(effectiveCwd)
                }
                lastHeadByCwd[effectiveCwd] = parsed.headOid
            }
            lastPorcelainMapByCwd[effectiveCwd] = parsePorcelainBodyToPathMap(parsed.porcelainBody)
            cachedBaseSummaryByCwd[effectiveCwd] = parsed.shortSummary
            cachedSummaryByCwd[effectiveCwd] = composeSummaryLocked(effectiveCwd, parsed.shortSummary)
        }
        return parsed.headOid to parsed.porcelainBody
    }

    public fun computeProgressFingerprintFromSnapshot(
        isReadOnly: Boolean,
        gitHead: String,
        gitPorcelain: String,
        outcome: StepOutcome,
        latestAckedMailSeq: Long,
        blackboardVersionSum: Long,
    ): String {
        val normalizedSummary = outcome.summary.trim().lowercase().replace(WHITESPACE_REGEX, " ").take(512)
        val raw = if (isReadOnly) {
            "ro|${outcome.verdict}|$normalizedSummary|$latestAckedMailSeq|$blackboardVersionSum"
        } else {
            "rw|$gitHead|$gitPorcelain|${outcome.verdict}|$normalizedSummary|$blackboardVersionSum"
        }
        return LoopLedgerStore.sha256Hex(raw)
    }

    /**
     * Computes a stagnation fingerprint that separates write tracks (git HEAD + status + outcome + blackboard)
     * from read-only tracks (outcome + latest acked mail seq + blackboard), preventing cross-track false positives.
     */
    public suspend fun computeProgressFingerprint(
        effectiveCwd: String,
        isReadOnly: Boolean,
        outcome: StepOutcome,
        latestAckedMailSeq: Long,
        blackboardVersionSum: Long,
    ): String {
        val (head, porcelain) = collectGitProgressSnapshot(effectiveCwd, isReadOnly)
        return computeProgressFingerprintFromSnapshot(
            isReadOnly = isReadOnly,
            gitHead = head,
            gitPorcelain = porcelain,
            outcome = outcome,
            latestAckedMailSeq = latestAckedMailSeq,
            blackboardVersionSum = blackboardVersionSum,
        )
    }

    /**
     * Returns a concise git workspace summary using a single direct `git status --porcelain=v2 --branch`
     * invocation (or returns cached post-step summary when [preferCached] is true and fresh).
     */
    public suspend fun gitShortSummary(
        effectiveCwd: String,
        preferCached: Boolean = false,
    ): String? {
        if (preferCached) {
            val cached = gitCacheLock.withLock { cachedSummaryByCwd[effectiveCwd] }
            if (cached != null) return cached
        }
        if (!hasGitMarker(effectiveCwd)) return null
        val status = runNonFatal {
            execGit(effectiveCwd, 5_000L, "status", "--porcelain=v2", "--branch")
        } ?: return null
        if (status.exitCode != 0) return null
        val parsed = parsePorcelainV2(status.output)
        return gitCacheLock.withLock {
            if (parsed.headOid.isNotEmpty()) {
                val prevHead = lastHeadByCwd[effectiveCwd]
                if (prevHead != null && prevHead != parsed.headOid) {
                    lastCommitDeltaByCwd.remove(effectiveCwd)
                }
                lastHeadByCwd[effectiveCwd] = parsed.headOid
            }
            lastPorcelainMapByCwd[effectiveCwd] = parsePorcelainBodyToPathMap(parsed.porcelainBody)
            cachedBaseSummaryByCwd[effectiveCwd] = parsed.shortSummary
            val composed = composeSummaryLocked(effectiveCwd, parsed.shortSummary)
            cachedSummaryByCwd[effectiveCwd] = composed
            composed
        }
    }

    private fun appendUntrackedFileDiff(
        out: StringBuilder,
        cwd: String,
        relPath: String,
        maxChars: Int,
    ) {
        val fullPath = fs.resolve(cwd, relPath)
        if (!fs.exists(fullPath) || !fs.isFile(fullPath)) return
        val normRel = relPath.replace('\\', '/')
        val remainingChars = (maxChars - out.length).coerceAtLeast(0)
        if (remainingChars <= 0) return
        val maxReadBytes = minOf(maxOf(remainingChars.toLong() * 4L, 8_192L), 256L * 1024L).toInt()
        val fileSize = runCatching { fs.fileSize(fullPath) }.getOrDefault(-1L)
        val posFiles = fs.positionedFiles()
        val (bytes, truncatedFile) = if (posFiles != null) {
            val acc = ByteArray(if (fileSize in 0L..maxReadBytes.toLong()) fileSize.toInt() else maxReadBytes)
            val chunkBuf = ByteArray(minOf(16_384, maxReadBytes.coerceAtLeast(1)))
            var filled = 0
            runCatching {
                posFiles.readChunks(fullPath, 0L, chunkBuf) { len ->
                    val take = minOf(len, acc.size - filled)
                    if (take > 0) {
                        chunkBuf.copyInto(acc, filled, 0, take)
                        filled += take
                    }
                    filled < acc.size
                }
            }.getOrNull() ?: return
            val slice = if (filled == acc.size) acc else acc.copyOf(filled)
            slice to (fileSize > filled.toLong())
        } else {
            if (fileSize > maxReadBytes.toLong()) {
                out.append("diff --git a/").append(normRel).append(" b/").append(normRel).append('\n')
                out.append("new file mode 100644\n")
                out.append("--- /dev/null\n")
                out.append("+++ b/").append(normRel).append('\n')
                out.append("@@ -0,0 +1,1 @@\n")
                out.append("+[untracked file too large to inline: ").append(fileSize).append(" bytes]\n")
                return
            }
            val all = runCatching { fs.readBytes(fullPath) }.getOrNull() ?: return
            if (all.size > maxReadBytes) all.copyOf(maxReadBytes) to true else all to false
        }
        out.append("diff --git a/").append(normRel).append(" b/").append(normRel).append('\n')
        out.append("new file mode 100644\n")
        val checkLen = minOf(bytes.size, 8192)
        var isBinary = false
        for (i in 0 until checkLen) {
            if (bytes[i] == 0.toByte()) {
                isBinary = true
                break
            }
        }
        if (isBinary) {
            out.append("Binary files /dev/null and b/").append(normRel).append(" differ\n")
            return
        }
        val text = bytes.decodeToString()
        out.append("--- /dev/null\n")
        out.append("+++ b/").append(normRel).append('\n')
        if (text.isEmpty()) return
        val lines = text.split('\n')
        val effectiveCount = if (text.endsWith('\n')) lines.size - 1 else lines.size
        out.append("@@ -0,0 +1,").append(effectiveCount.coerceAtLeast(1)).append(" @@\n")
        for (idx in 0 until effectiveCount) {
            if (out.length >= maxChars) break
            out.append('+').append(lines[idx].trimEnd('\r')).append('\n')
        }
        if (truncatedFile && out.length < maxChars) {
            out.append("+... [truncated untracked file: ").append(fileSize).append(" bytes total]\n")
        }
    }

    private fun resolveSafeWorktreeDir(worktreesParent: String, segment: String): String {
        val resolved = fs.resolve(worktreesParent, segment)
        val normParent = fs.normalize(worktreesParent).replace('\\', '/').trimEnd('/').lowercase()
        val normResolved = fs.normalize(resolved).replace('\\', '/').trimEnd('/').lowercase()
        val prefix = if (normParent.isEmpty()) "/" else "$normParent/"
        require(normResolved != normParent && normResolved.startsWith(prefix)) {
            "Resolved worktree path escapes worktrees directory for segment '$segment'"
        }
        return resolved
    }

    private fun sanitizeSegment(raw: String): String {
        val cleaned = raw
            .replace(UNSAFE_SEGMENT_REGEX, "_")
            .replace(MULTI_DOT_REGEX, "_")
            .trim('_', '.')
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "track" else cleaned
    }

    private companion object {
        val WHITESPACE_REGEX = Regex("\\s+")
        val UNSAFE_SEGMENT_REGEX = Regex("[^A-Za-z0-9._-]")
        val MULTI_DOT_REGEX = Regex("\\.{2,}")
    }
}
