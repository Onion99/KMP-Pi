package dev.pi.coding.loop

import dev.pi.coding.platform.FileSystem
import dev.pi.coding.platform.ProcessExecutor
import dev.pi.coding.platform.isWindowsPlatform
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val allocatedByTrack = LinkedHashMap<String, AllocatedWorkspace>()

    public suspend fun <T> withWriteLockIfNeeded(serialized: Boolean, block: suspend () -> T): T =
        if (serialized) serializeWriteMutex.withLock { block() } else block()

    public suspend fun detectHeadCommit(cwd: String = baseCwd): String? {
        val check = runCatching {
            processExecutor.execute("git rev-parse --is-inside-work-tree", cwd, timeoutMs = 10_000L)
        }.getOrNull() ?: return null
        if (check.exitCode != 0 || !check.output.trim().equals("true", ignoreCase = true)) return null
        val rev = runCatching {
            processExecutor.execute("git rev-parse HEAD", cwd, timeoutMs = 10_000L)
        }.getOrNull() ?: return null
        return if (rev.exitCode == 0) rev.output.trim().takeIf { it.isNotEmpty() } else null
    }

    /**
     * Allocates workspaces for all parallel branches, resolving non-[WorkspaceBinding.FollowTrack]
     * branches first so read-only auditor tracks can bind directly to their target writer's worktree.
     */
    public suspend fun allocateParallelWorkspaces(
        branches: List<ParallelBranch>,
        policy: ParallelWorkspacePolicy,
        existingBindings: Map<String, TrackWorkspaceRecord> = emptyMap(),
    ): Map<String, AllocatedWorkspace> {
        val nonFollow = branches.filter { it.workspace !is WorkspaceBinding.FollowTrack }

        for (branch in nonFollow) {
            val effectiveBinding = branch.workspace ?: when (policy) {
                ParallelWorkspacePolicy.GIT_WORKTREE_PER_TRACK -> WorkspaceBinding.GitWorktree()
                else -> WorkspaceBinding.SharedCwd
            }
            allocatedByTrack[branch.trackId] = allocateSingle(
                trackId = branch.trackId,
                binding = effectiveBinding,
                existing = existingBindings[branch.trackId],
            )
        }
        val pendingFollow = branches.filter { it.workspace is WorkspaceBinding.FollowTrack }.toMutableList()
        while (pendingFollow.isNotEmpty()) {
            var progressed = false
            val iter = pendingFollow.iterator()
            while (iter.hasNext()) {
                val branch = iter.next()
                val binding = branch.workspace as WorkspaceBinding.FollowTrack
                val target = allocatedByTrack[binding.targetTrackId] ?: continue
                allocatedByTrack[branch.trackId] = AllocatedWorkspace(
                    trackId = branch.trackId,
                    effectiveCwd = target.effectiveCwd,
                    readOnly = binding.readOnly || target.readOnly,
                    isWorktree = false,
                    branchName = target.branchName,
                    baseCommitSha = target.baseCommitSha,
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
        return allocatedByTrack.toMap()
    }

    public suspend fun allocateSingle(
        trackId: String,
        binding: WorkspaceBinding,
        existing: TrackWorkspaceRecord? = null,
    ): AllocatedWorkspace = when (binding) {
        is WorkspaceBinding.SharedCwd -> AllocatedWorkspace(trackId, baseCwd, readOnly = false)
        is WorkspaceBinding.ReadOnlyCwd -> AllocatedWorkspace(trackId, baseCwd, readOnly = true)
        is WorkspaceBinding.CustomCwd -> AllocatedWorkspace(
            trackId = trackId,
            effectiveCwd = fs.resolve(baseCwd, binding.path),
            readOnly = binding.readOnly,
        )
        is WorkspaceBinding.FollowTrack -> {
            val target = allocatedByTrack[binding.targetTrackId]
                ?: AllocatedWorkspace(trackId, baseCwd, readOnly = binding.readOnly)
            AllocatedWorkspace(trackId, target.effectiveCwd, readOnly = binding.readOnly, branchName = target.branchName)
        }
        is WorkspaceBinding.GitWorktree -> allocateGitWorktree(trackId, binding, existing)
    }

    private suspend fun allocateGitWorktree(
        trackId: String,
        binding: WorkspaceBinding.GitWorktree,
        existing: TrackWorkspaceRecord?,
    ): AllocatedWorkspace {
        require(LoopPlanValidator.isSafeGitRef(binding.baseRef)) { "Unsafe git baseRef: ${binding.baseRef}" }
        require(LoopPlanValidator.isSafeGitRef(binding.branchPrefix)) { "Unsafe git branchPrefix: ${binding.branchPrefix}" }

        // Reuse existing worktree on resume if still present on disk
        if (existing != null && existing.isWorktree && fs.exists(existing.effectiveCwd) && fs.isDirectory(existing.effectiveCwd)) {
            val resumedBaseSha = existing.baseCommitSha ?: runCatching {
                processExecutor.execute(
                    "git merge-base HEAD ${shellQuote(binding.baseRef)}",
                    existing.effectiveCwd,
                    timeoutMs = 15_000L,
                ).takeIf { it.exitCode == 0 }?.output?.trim()?.takeIf { it.isNotEmpty() }
            }.getOrNull()
            return AllocatedWorkspace(
                trackId = trackId,
                effectiveCwd = existing.effectiveCwd,
                readOnly = false,
                isWorktree = true,
                branchName = existing.worktreeBranch,
                baseCommitSha = resumedBaseSha,
                mergePolicy = binding.mergePolicy,
                commitEachStep = binding.commitEachStep,
                cleanupOnSuccess = binding.cleanupOnSuccess,
            )
        }

        val insideGit = processExecutor.execute("git rev-parse --is-inside-work-tree", baseCwd, timeoutMs = 15_000L)
        if (insideGit.exitCode != 0 || !insideGit.output.trim().equals("true", ignoreCase = true)) {
            throw IllegalStateException("GitWorktree requested for track '$trackId', but '$baseCwd' is not a git repository")
        }

        val resolvedBase = processExecutor.execute(
            "git rev-parse ${shellQuote(binding.baseRef)}",
            baseCwd,
            timeoutMs = 15_000L,
        )
        val baseSha = if (resolvedBase.exitCode == 0) resolvedBase.output.trim() else binding.baseRef
        require(LoopPlanValidator.isSafeGitRef(baseSha)) { "Resolved unsafe base ref '$baseSha'" }

        val safeTrack = sanitizeSegment(trackId)
        val shortRun = sanitizeSegment(runId).let { if (it.length > 16) it.takeLast(12) else it }
        val baseBranchName = "${binding.branchPrefix}/$shortRun/$safeTrack"
        // Place worktrees under <runDir>/worktrees/ (outside target git repo so git status & grep stay clean)
        val worktreesParent = fs.resolve(runDir, "worktrees")
        fs.mkdirs(worktreesParent)
        var branchName = baseBranchName
        var worktreeDir = fs.resolve(worktreesParent, safeTrack)

        val cmd = "git worktree add -b ${shellQuote(branchName)} ${shellQuote(worktreeDir)} ${shellQuote(baseSha)}"
        val addRes = processExecutor.execute(cmd, baseCwd, timeoutMs = 60_000L)
        if (addRes.exitCode != 0) {
            // If branch already exists from an earlier finished round in a Repeat loop:
            // - If already merged into baseSha (ancestor), cleanly reset it onto fresh baseSha (`-B`).
            // - Otherwise (e.g. unmerged kept branch), allocate a unique suffixed branch/dir so we never
            //   overwrite prior work or silently check out a stale diverged branch.
            val isMergedAncestor = runCatching {
                processExecutor.execute(
                    "git merge-base --is-ancestor ${shellQuote(branchName)} ${shellQuote(baseSha)}",
                    baseCwd,
                    timeoutMs = 15_000L,
                ).exitCode == 0
            }.getOrDefault(false)
            val recoveredRes = if (isMergedAncestor && !fs.exists(worktreeDir)) {
                processExecutor.execute(
                    "git worktree add -B ${shellQuote(branchName)} ${shellQuote(worktreeDir)} ${shellQuote(baseSha)}",
                    baseCwd,
                    timeoutMs = 60_000L,
                )
            } else {
                var suffix = 2
                var createdRes = addRes
                while (suffix <= 64) {
                    val candBranch = "$baseBranchName-r$suffix"
                    val candDir = fs.resolve(worktreesParent, "$safeTrack-r$suffix")
                    if (!fs.exists(candDir)) {
                        val res = processExecutor.execute(
                            "git worktree add -b ${shellQuote(candBranch)} ${shellQuote(candDir)} ${shellQuote(baseSha)}",
                            baseCwd,
                            timeoutMs = 60_000L,
                        )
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

        return AllocatedWorkspace(
            trackId = trackId,
            effectiveCwd = worktreeDir,
            readOnly = false,
            isWorktree = true,
            branchName = branchName,
            baseCommitSha = baseSha,
            mergePolicy = binding.mergePolicy,
            commitEachStep = binding.commitEachStep,
            cleanupOnSuccess = binding.cleanupOnSuccess,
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
        val status = processExecutor.execute("git status --porcelain", workspace.effectiveCwd, timeoutMs = 15_000L)
        if (status.exitCode != 0 || status.output.isBlank()) return false

        val addRes = processExecutor.execute("git add -A", workspace.effectiveCwd, timeoutMs = 30_000L)
        if (addRes.exitCode != 0) return false

        val cleanSummary = summary.replace('\n', ' ').replace('\r', ' ').trim().take(72).ifEmpty { "step update" }
        val msg = "pi-loop(${workspace.trackId}/$stepId#$iteration): $cleanSummary\n"
        val msgFile = fs.resolve(runDir, "commit-msg-${sanitizeSegment(workspace.trackId)}.txt")
        fs.writeAtomicText(msgFile, msg)
        return try {
            val commitCmd =
                "git -c user.name=pi-loop -c user.email=pi-loop@local commit -F ${shellQuote(msgFile)}"
            val commitRes = processExecutor.execute(commitCmd, workspace.effectiveCwd, timeoutMs = 30_000L)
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
    ): WorktreeFinalizationResult {
        if (!workspace.isWorktree) {
            return WorktreeFinalizationResult(workspace.trackId, null, message = "non-worktree")
        }
        val branch = workspace.branchName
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
                val trackedDiff = processExecutor.execute(
                    "git diff ${shellQuote(diffBase)}",
                    workspace.effectiveCwd,
                    timeoutMs = 30_000L,
                )
                val untrackedRes = processExecutor.execute(
                    "git ls-files --others --exclude-standard",
                    workspace.effectiveCwd,
                    timeoutMs = 15_000L,
                )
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
                    // Always snapshot any uncommitted changes inside the worktree before fast-forwarding,
                    // even if commitEachStep was false, so edits are never silently abandoned.
                    val preDirty = processExecutor.execute("git status --porcelain", workspace.effectiveCwd, timeoutMs = 15_000L)
                    if (preDirty.exitCode == 0 && preDirty.output.isNotBlank()) {
                        val committed = commitWorktreeStepIfDirty(workspace, "final", 0, "final worktree snapshot", force = true)
                        val postDirty = processExecutor.execute("git status --porcelain", workspace.effectiveCwd, timeoutMs = 15_000L)
                        if (!committed || postDirty.exitCode != 0 || postDirty.output.isNotBlank()) {
                            conflict = true
                            message = "Failed to commit uncommitted worktree changes on branch $branch before fast-forward merge"
                        }
                    }
                    if (!conflict) {
                        val mergeRes = processExecutor.execute(
                            "git merge --ff-only ${shellQuote(branch)}",
                            baseCwd,
                            timeoutMs = 30_000L,
                        )
                        if (mergeRes.exitCode == 0) {
                            merged = true
                            message = "Fast-forward merged branch $branch into $baseCwd"
                        } else {
                            runCatching { processExecutor.execute("git merge --abort", baseCwd, timeoutMs = 15_000L) }
                            conflict = true
                            message = "Could not fast-forward merge branch $branch: ${mergeRes.output.trim().take(300)}"
                        }
                    }
                }
            }
        }

        if (succeeded && workspace.cleanupOnSuccess && !conflict) {
            val dirty = processExecutor.execute("git status --porcelain", workspace.effectiveCwd, timeoutMs = 10_000L)
            if (dirty.exitCode == 0 && dirty.output.isBlank()) {
                removeWorktreeWithRetry(workspace.effectiveCwd)
                if (merged && !branch.isNullOrBlank()) {
                    runCatching {
                        processExecutor.execute("git branch -d ${shellQuote(branch)}", baseCwd, timeoutMs = 15_000L)
                    }
                }
            }
        }

        return WorktreeFinalizationResult(
            trackId = workspace.trackId,
            branchName = branch,
            merged = merged,
            conflict = conflict,
            patchText = patchText,
            message = message,
        )
    }

    private suspend fun removeWorktreeWithRetry(worktreeDir: String) {
        val attempts = if (isWindowsPlatform()) 3 else 1
        for (i in 0 until attempts) {
            val res = runCatching {
                processExecutor.execute("git worktree remove --force ${shellQuote(worktreeDir)}", baseCwd, timeoutMs = 30_000L)
            }.getOrNull()
            if (res?.exitCode == 0) return
            if (i + 1 < attempts) delay(250L * (i + 1))
        }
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
        val normalizedSummary = outcome.summary.trim().lowercase().replace(Regex("\\s+"), " ").take(512)
        val raw = if (isReadOnly) {
            "ro|${outcome.verdict}|$normalizedSummary|$latestAckedMailSeq|$blackboardVersionSum"
        } else {
            val head = runCatching {
                processExecutor.execute("git rev-parse HEAD", effectiveCwd, timeoutMs = 5_000L)
                    .takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
            }.getOrDefault("")
            val porcelain = runCatching {
                processExecutor.execute("git status --porcelain", effectiveCwd, timeoutMs = 5_000L)
                    .takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
            }.getOrDefault("")
            "rw|$head|$porcelain|${outcome.verdict}|$normalizedSummary|$blackboardVersionSum"
        }
        return LoopLedgerStore.sha256Hex(raw)
    }

    public suspend fun gitShortSummary(effectiveCwd: String): String? {
        val status = runCatching {
            processExecutor.execute("git status --short", effectiveCwd, timeoutMs = 5_000L)
        }.getOrNull() ?: return null
        if (status.exitCode != 0) return null
        val diffStat = runCatching {
            processExecutor.execute("git diff --stat", effectiveCwd, timeoutMs = 5_000L)
        }.getOrNull()?.takeIf { it.exitCode == 0 }?.output?.trim().orEmpty()
        val s = status.output.trim()
        if (s.isEmpty() && diffStat.isEmpty()) return "Clean working tree."
        return buildString {
            if (s.isNotEmpty()) {
                appendLine("git status --short:")
                appendLine(s.take(1500))
            }
            if (diffStat.isNotEmpty()) {
                appendLine("git diff --stat:")
                appendLine(diffStat.take(1500))
            }
        }.trim()
    }

    private fun appendUntrackedFileDiff(
        out: StringBuilder,
        cwd: String,
        relPath: String,
        maxChars: Int,
    ) {
        val fullPath = fs.resolve(cwd, relPath)
        if (!fs.exists(fullPath) || !fs.isFile(fullPath)) return
        val bytes = runCatching { fs.readBytes(fullPath) }.getOrNull() ?: return
        val normRel = relPath.replace('\\', '/')
        out.append("diff --git a/").append(normRel).append(" b/").append(normRel).append('\n')
        out.append("new file mode 100644\n")
        val isBinary = bytes.take(8192).any { it == 0.toByte() }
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
    }

    private fun sanitizeSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifEmpty { "track" }

    private fun shellQuote(arg: String): String {
        if (isWindowsPlatform()) {
            // PowerShell single-quoted literal passes paths/refs verbatim to native git.exe
            return "'" + arg.replace("'", "''") + "'"
        }
        return "'" + arg.replace("'", "'\"'\"'") + "'"
    }
}
