package dev.pik.tui.components

import dev.pik.tui.core.Component
import dev.pik.tui.core.TuiLock
import dev.pik.tui.core.createTuiLock
import dev.pik.tui.util.AnsiColors
import dev.pik.tui.util.SEGMENT_RESET
import dev.pik.tui.util.SyntaxHighlight
import dev.pik.tui.util.padToWidth
import dev.pik.tui.util.truncateToWidth
import dev.pik.tui.util.visibleWidth
import dev.pik.tui.util.wrapSingleLineWithStarts
import dev.pik.tui.util.wrapTextWithAnsi

public data class MarkdownTheme(
    val heading: (Int, String) -> String = { level, txt ->
        val prefix = if (level <= 2) AnsiColors.fg256(75) else AnsiColors.fg256(110)
        AnsiColors.bold(prefix + txt + AnsiColors.FG_RESET)
    },
    val codeInline: (String) -> String = { AnsiColors.fg256(215) + it + AnsiColors.FG_RESET },
    val codeBlock: (String) -> String = { AnsiColors.fg256(250) + it + AnsiColors.FG_RESET },
    val highlightCodeLine: ((line: String, language: String?) -> String?)? = { line, lang ->
        SyntaxHighlight.highlightLineIfSupported(line, lang)
    },
    val codeBlockBorder: (String) -> String = { AnsiColors.dim(it) },
    val codeBlockHeader: ((lang: String, innerWidth: Int) -> String)? = null,
    val codeBlockFooter: ((innerWidth: Int) -> String)? = null,
    val codeBlockLinePrefix: (() -> String)? = null,
    val codeBlockLineBg: ((line: String, innerWidth: Int) -> String)? = null,
    val quote: (String) -> String = { AnsiColors.italic(AnsiColors.fg256(245) + it + AnsiColors.FG_RESET) },
    val quoteBorder: (String) -> String = { AnsiColors.fg256(240) + it + AnsiColors.FG_RESET },
    val listBullet: (String) -> String = { AnsiColors.fg256(39) + it + AnsiColors.FG_RESET },
    val link: (text: String, url: String) -> String = { text, url ->
        AnsiColors.underline(AnsiColors.fg256(75) + AnsiColors.hyperlink(text, url) + AnsiColors.FG_RESET)
    },
    val hr: (String) -> String = { AnsiColors.dim(it) },
    val tableBorder: (String) -> String = { AnsiColors.fg256(240) + it + AnsiColors.FG_RESET },
    val tableHeader: (String) -> String = { AnsiColors.bold(it) },
    val defaultText: (String) -> String = { it },
)

/**
 * Pure Kotlin Multiplatform ANSI Markdown renderer supporting headings, fenced code blocks,
 * blockquotes, unordered/ordered/task lists, horizontal rules, pipe tables with box-drawing borders,
 * inline formatting (`**bold**`, `*italic*`, `` `code` ``, `~~strike~~`, `[links](url)`),
 * and streaming render cache.
 */
public class Markdown(
    text: String = "",
    public val paddingX: Int = 0,
    public val paddingY: Int = 0,
    public val theme: MarkdownTheme = MarkdownTheme(),
    public var bgFn: ((String) -> String)? = null,
) : Component {
    private val rawBuffer = StringBuilder(text)
    private var materializedText: String? = text
    private val pendingAppend = StringBuilder()
    private var pendingAppendHasCr: Boolean = false
    private var fullRebuildNeeded: Boolean = true

    public val text: String
        get() = lock.withLock {
            materializedText ?: rawBuffer.toString().also { materializedText = it }
        }

    private var cachedWidth: Int = -1
    private var cachedBgFn: ((String) -> String)? = null
    private var cachedLines: List<String>? = null

    private val lock: TuiLock = createTuiLock()

    // Incremental block-level cache: finalized top-level blocks stay immutable while only the active
    // trailing block's StringBuilder grows on appendText(), eliminating O(F * N) full-doc copies.
    private var cachedBlockWidth: Int = -1
    private var cachedBlockBgFn: ((String) -> String)? = null
    private var cachedEmptyLine: String? = null
    private val normalizedTail = StringBuilder()
    private var tailEndedWithCr: Boolean = false
    private var cachedBlockRaw: ArrayList<String> = ArrayList()
    private var cachedBlockRendered: ArrayList<List<String>> = ArrayList()
    private var completedPrefix: GrowingChunkedPrefix = GrowingChunkedPrefix()
    private var hasCompletedBlocks: Boolean = false
    private var activeBlockSeparatedFromPrev: Boolean = true

    // Line-level incremental cache for a streaming trailing fenced code block (turns O(N^2) into O(N))
    private var trailFenceWidth: Int = -1
    private var trailFenceBgFn: ((String) -> String)? = null
    private var trailFenceOpenLine: String = ""
    private var trailFenceDelimiter: String = ""
    private var trailFenceLang: String = ""
    private var trailFenceCodeWrapW: Int = 8
    private var trailFenceCommittedLen: Int = 0
    private var trailFenceOpen: Boolean = false
    private var trailFenceTailAligned: Boolean = false
    private var trailFenceSourceBlock: String = ""
    private var trailFenceCommittedRendered: ArrayList<String> = ArrayList()
    private var trailFenceClosingLine: String = ""
    private var trailFenceBlankCodeLine: String = ""

    // Line-level incremental cache for a streaming trailing tight bullet/ordered list block
    private var trailListWidth: Int = -1
    private var trailListBgFn: ((String) -> String)? = null
    private var trailListCommittedLen: Int = 0
    private var trailListOpen: Boolean = false
    private var trailListTailAligned: Boolean = false
    private var trailListSourceBlock: String = ""
    private var trailListCommittedRendered: ArrayList<String> = ArrayList()

    // Wrapped-line-level incremental cache for a streaming trailing plain paragraph block (turns O(T^2) into O(T))
    private var trailParaWidth: Int = -1
    private var trailParaBgFn: ((String) -> String)? = null
    private var trailParaTailOffset: Int = 0
    private var trailParaFirstNl: Int = Int.MAX_VALUE
    private var trailParaOpen: Boolean = false
    private var trailParaTailAligned: Boolean = false
    private var trailParaCommittedRendered: ArrayList<String> = ArrayList()

    // Line-level incremental cache for a streaming trailing blockquote block (turns O(N^2) into O(N))
    private var trailQuoteWidth: Int = -1
    private var trailQuoteBgFn: ((String) -> String)? = null
    private var trailQuoteCommittedLen: Int = 0
    private var trailQuoteOpen: Boolean = false
    private var trailQuoteTailAligned: Boolean = false
    private var trailQuoteSourceBlock: String = ""
    private var trailQuoteCommittedRendered: ArrayList<String> = ArrayList()

    // Row-level incremental cache for a streaming trailing pipe table block (turns O(N^2) into O(N))
    private var trailTableWidth: Int = -1
    private var trailTableBgFn: ((String) -> String)? = null
    private var trailTableCommittedLen: Int = 0
    private var trailTableOpen: Boolean = false
    private var trailTableTailAligned: Boolean = false
    private var trailTableSourceBlock: String = ""
    private var trailTableColCount: Int = 0
    private var trailTableNaturalWidths: IntArray = IntArray(0)
    private var trailTableColWidths: IntArray = IntArray(0)
    private var trailTableStyledRows: ArrayList<List<String>> = ArrayList()
    private var trailTableCommittedRendered: ArrayList<String> = ArrayList()
    private var trailTableMidBorder: String = ""
    private var trailTableBottomBorder: String = ""

    public fun setText(newText: String) {
        lock.withLock {
            val cur = materializedText
            if (cur != null && (cur === newText || cur == newText) && pendingAppend.isEmpty()) return@withLock
            if (cur == null && rawBuffer.length == newText.length && rawBuffer.contentEquals(newText)) {
                materializedText = newText
                return@withLock
            }
            rawBuffer.clear()
            rawBuffer.append(newText)
            materializedText = newText
            pendingAppend.clear()
            pendingAppendHasCr = false
            fullRebuildNeeded = true
            cachedLines = null
        }
    }

    /**
     * Appends streaming [delta] in strictly O(delta) without rescanning or copying the full document.
     */
    public fun appendText(delta: String) {
        if (delta.isEmpty()) return
        lock.withLock {
            rawBuffer.append(delta)
            materializedText = null
            if ('\r' in delta) pendingAppendHasCr = true
            pendingAppend.append(delta)
            cachedLines = null
        }
    }

    override fun invalidate() {
        lock.withLock {
            pendingAppend.clear()
            pendingAppendHasCr = false
            fullRebuildNeeded = true
            cachedWidth = -1
            cachedLines = null
            cachedBlockWidth = -1
            cachedEmptyLine = null
            normalizedTail.clear()
            tailEndedWithCr = false
            cachedBlockRaw = ArrayList()
            cachedBlockRendered = ArrayList()
            completedPrefix = GrowingChunkedPrefix()
            hasCompletedBlocks = false
            activeBlockSeparatedFromPrev = true
            clearTrailFenceCache()
            clearTrailListCache()
            clearTrailParaCache()
            clearTrailQuoteCache()
            clearTrailTableCache()
        }
    }

    private fun clearTrailQuoteCache() {
        trailQuoteWidth = -1
        trailQuoteBgFn = null
        trailQuoteCommittedLen = 0
        trailQuoteOpen = false
        trailQuoteTailAligned = false
        trailQuoteSourceBlock = ""
        trailQuoteCommittedRendered = ArrayList()
    }

    private fun clearTrailTableCache() {
        trailTableWidth = -1
        trailTableBgFn = null
        trailTableCommittedLen = 0
        trailTableOpen = false
        trailTableTailAligned = false
        trailTableSourceBlock = ""
        trailTableColCount = 0
        trailTableNaturalWidths = IntArray(0)
        trailTableColWidths = IntArray(0)
        trailTableStyledRows = ArrayList()
        trailTableCommittedRendered = ArrayList()
        trailTableMidBorder = ""
        trailTableBottomBorder = ""
    }

    private fun clearTrailParaCache() {
        trailParaWidth = -1
        trailParaBgFn = null
        trailParaTailOffset = 0
        trailParaFirstNl = Int.MAX_VALUE
        trailParaOpen = false
        trailParaTailAligned = false
        trailParaCommittedRendered = ArrayList()
    }

    private fun clearTrailFenceCache() {
        trailFenceWidth = -1
        trailFenceBgFn = null
        trailFenceOpenLine = ""
        trailFenceDelimiter = ""
        trailFenceLang = ""
        trailFenceCodeWrapW = 8
        trailFenceCommittedLen = 0
        trailFenceOpen = false
        trailFenceTailAligned = false
        trailFenceSourceBlock = ""
        trailFenceCommittedRendered = ArrayList()
        trailFenceClosingLine = ""
        trailFenceBlankCodeLine = ""
    }

    private fun clearTrailListCache() {
        trailListWidth = -1
        trailListBgFn = null
        trailListCommittedLen = 0
        trailListOpen = false
        trailListTailAligned = false
        trailListSourceBlock = ""
        trailListCommittedRendered = ArrayList()
    }

    override fun render(width: Int): List<String> = lock.withLock {
        val currentBgFn = bgFn
        val hasPending = pendingAppend.isNotEmpty()
        if (!fullRebuildNeeded && !hasPending && cachedWidth == width && cachedBgFn === currentBgFn && cachedLines != null) {
            return@withLock cachedLines!!
        }

        val innerW = (width - paddingX * 2).coerceAtLeast(8)
        val pad = " ".repeat(paddingX.coerceAtLeast(0))
        val sameLayout = cachedBlockWidth == width && cachedBlockBgFn === currentBgFn
        val emptyLine = if (sameLayout && cachedEmptyLine != null) {
            cachedEmptyLine!!
        } else if (currentBgFn != null) {
            currentBgFn.invoke(padToWidth("", width))
        } else {
            ""
        }

        // Fast incremental append path: never concatenates or copies the full document!
        if (!fullRebuildNeeded && sameLayout && hasPending) {
            val deltaStr = pendingAppend.toString()
            val deltaHasCr = pendingAppendHasCr
            pendingAppend.clear()
            pendingAppendHasCr = false

            appendNormalizedDelta(normalizedTail, deltaStr, deltaHasCr)

            // Ultra-fast O(delta) zero-copy path for streaming open fenced code blocks, tight lists,
            // or long paragraphs: scans only characters appended since the committed offset directly inside
            // `normalizedTail` without allocating `normalizedTail.toString()` or rescanning from index 0.
            val fastStreamingTail: List<String>? = when {
                trailFenceOpen && trailFenceWidth == width && trailFenceBgFn === currentBgFn ->
                    tryAdvanceOpenFenceInTail(innerW, width, pad, currentBgFn)
                trailListOpen && trailListWidth == width && trailListBgFn === currentBgFn ->
                    tryAdvanceOpenListInTail(innerW, width, pad, currentBgFn)
                trailQuoteOpen && trailQuoteWidth == width && trailQuoteBgFn === currentBgFn ->
                    tryAdvanceOpenQuoteInTail(innerW, width, pad, currentBgFn)
                trailTableOpen && trailTableWidth == width && trailTableBgFn === currentBgFn ->
                    tryAdvanceOpenTableInTail(innerW, width, pad, currentBgFn)
                trailParaOpen && trailParaWidth == width && trailParaBgFn === currentBgFn ->
                    tryAdvanceOpenParagraphInTail(innerW, width, pad, currentBgFn)
                else -> null
            }
            if (fastStreamingTail != null) {
                if (cachedBlockRaw.isEmpty()) {
                    cachedBlockRaw.add("")
                    cachedBlockRendered.add(fastStreamingTail)
                } else {
                    cachedBlockRaw[cachedBlockRaw.lastIndex] = ""
                    cachedBlockRendered[cachedBlockRendered.lastIndex] = fastStreamingTail
                }
                val prefixView = completedPrefix.snapshot()
                val out: List<String> = CompositeMarkdownLines(
                    prefix = prefixView,
                    hasSeparator = hasCompletedBlocks && activeBlockSeparatedFromPrev && fastStreamingTail.isNotEmpty(),
                    separator = emptyLine,
                    tail = fastStreamingTail,
                    bottomPad = paddingY,
                )
                cachedWidth = width
                cachedBgFn = currentBgFn
                cachedLines = out
                return@withLock out
            }

            val tailText = normalizedTail.toString()
            val splitTail = splitTopLevelBlocksFrom(tailText, 0)
            val tailBlocks = splitTail.blocks
            val tailStarts = splitTail.starts
            val tailSeparated = splitTail.separatedFromPrev

            val trailingRendered: List<String> = if (tailBlocks.isEmpty()) {
                clearTrailFenceCache()
                clearTrailListCache()
                clearTrailParaCache()
                clearTrailQuoteCache()
                clearTrailTableCache()
                emptyList()
            } else {
                if (tailBlocks.size > 1) {
                    // Commit finalized blocks 0 until lastIndex into append-only prefix chunks in O(1)
                    val sepChunk = listOf(emptyLine)
                    for (i in 0 until tailBlocks.lastIndex) {
                        val blk = tailBlocks[i]
                        val renderedBlk = if (i == 0 && cachedBlockRaw.isNotEmpty() && cachedBlockRaw.last().isNotEmpty() && blk == cachedBlockRaw.last()) {
                            cachedBlockRendered.last()
                        } else if (i == 0 && trailFenceTailAligned) {
                            tryRenderTrailingFencedBlock(blk, innerW, width, pad, currentBgFn, prefixVerified = true)
                                ?: renderAndPadBlock(blk, innerW, width, pad, currentBgFn)
                        } else if (i == 0 && trailListTailAligned) {
                            tryRenderTrailingListBlock(blk, innerW, width, pad, currentBgFn, prefixVerified = true)
                                ?: renderAndPadBlock(blk, innerW, width, pad, currentBgFn)
                        } else if (i == 0 && trailQuoteTailAligned) {
                            tryRenderTrailingQuoteBlock(blk, innerW, width, pad, currentBgFn, prefixVerified = true)
                                ?: renderAndPadBlock(blk, innerW, width, pad, currentBgFn)
                        } else if (i == 0 && trailTableTailAligned) {
                            tryRenderTrailingTableBlock(blk, innerW, width, pad, currentBgFn, prefixVerified = true)
                                ?: renderAndPadBlock(blk, innerW, width, pad, currentBgFn)
                        } else if (i == 0 && trailParaTailAligned) {
                            tryRenderTrailingParagraphBlock(blk, innerW, width, pad, currentBgFn, prefixVerified = true, tailAligned = false)
                                ?: renderAndPadBlock(blk, innerW, width, pad, currentBgFn)
                        } else {
                            renderAndPadBlock(blk, innerW, width, pad, currentBgFn)
                        }
                        if (i == 0 && cachedBlockRaw.isNotEmpty()) {
                            cachedBlockRaw[cachedBlockRaw.lastIndex] = blk
                            cachedBlockRendered[cachedBlockRendered.lastIndex] = renderedBlk
                        } else {
                            cachedBlockRaw.add(blk)
                            cachedBlockRendered.add(renderedBlk)
                        }
                        if (renderedBlk.isNotEmpty()) {
                            val needSep = if (i == 0) activeBlockSeparatedFromPrev else tailSeparated[i]
                            if (hasCompletedBlocks && needSep) {
                                completedPrefix.add(sepChunk)
                            }
                            completedPrefix.add(renderedBlk)
                            hasCompletedBlocks = true
                        }
                    }
                    // Keep only the active trailing block (+ any trailing newlines) in normalizedTail
                    normalizedTail.deleteRange(0, tailStarts.last())
                    activeBlockSeparatedFromPrev = tailSeparated.last()
                    clearTrailFenceCache()
                    clearTrailListCache()
                    clearTrailParaCache()
                    clearTrailQuoteCache()
                    clearTrailTableCache()
                    val activeRaw = tailBlocks.last()
                    val activeRendered = tryRenderTrailingFencedBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified = false, tailAligned = true)
                        ?: tryRenderTrailingListBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified = false, tailAligned = true)
                        ?: tryRenderTrailingQuoteBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified = false, tailAligned = true)
                        ?: tryRenderTrailingTableBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified = false, tailAligned = true)
                        ?: tryRenderTrailingParagraphBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified = false, tailAligned = true)
                        ?: renderAndPadBlock(activeRaw, innerW, width, pad, currentBgFn)
                    cachedBlockRaw.add(activeRaw)
                    cachedBlockRendered.add(activeRendered)
                    activeRendered
                } else {
                    val activeRaw = tailBlocks[0]
                    val startOfActive = tailStarts[0]
                    if (startOfActive > 0) {
                        normalizedTail.deleteRange(0, startOfActive)
                        if (tailSeparated[0]) activeBlockSeparatedFromPrev = true
                        clearTrailFenceCache()
                        clearTrailListCache()
                        clearTrailParaCache()
                        clearTrailQuoteCache()
                        clearTrailTableCache()
                    }
                    if (cachedBlockRaw.isNotEmpty() && cachedBlockRaw.last().isNotEmpty() && activeRaw == cachedBlockRaw.last()) {
                        cachedBlockRendered.last()
                    } else {
                        val prefixVerified = (cachedBlockRaw.isNotEmpty() && startOfActive == 0) &&
                            (trailFenceTailAligned || trailListTailAligned || trailQuoteTailAligned || trailTableTailAligned || trailParaTailAligned || cachedBlockRaw.last().isNotEmpty())
                        val activeRendered = tryRenderTrailingFencedBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                            ?: tryRenderTrailingListBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                            ?: tryRenderTrailingQuoteBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                            ?: tryRenderTrailingTableBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                            ?: tryRenderTrailingParagraphBlock(activeRaw, innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                            ?: renderAndPadBlock(activeRaw, innerW, width, pad, currentBgFn)
                        if (cachedBlockRaw.isEmpty()) {
                            cachedBlockRaw.add(activeRaw)
                            cachedBlockRendered.add(activeRendered)
                        } else {
                            cachedBlockRaw[cachedBlockRaw.lastIndex] = activeRaw
                            cachedBlockRendered[cachedBlockRendered.lastIndex] = activeRendered
                        }
                        activeRendered
                    }
                }
            }

            val prefixView = completedPrefix.snapshot()
            val out: List<String> = CompositeMarkdownLines(
                prefix = prefixView,
                hasSeparator = hasCompletedBlocks && activeBlockSeparatedFromPrev && trailingRendered.isNotEmpty(),
                separator = emptyLine,
                tail = trailingRendered,
                bottomPad = paddingY,
            )
            cachedWidth = width
            cachedBgFn = currentBgFn
            cachedLines = out
            return@withLock out
        }

        // Full (re)build path: initial render, setText(), width change, bgFn change, or invalidate().
        pendingAppend.clear()
        pendingAppendHasCr = false
        fullRebuildNeeded = false

        val fullRaw = materializedText ?: rawBuffer.toString().also { materializedText = it }
        val normalized = if ('\r' in fullRaw) fullRaw.replace("\r\n", "\n").replace('\r', '\n') else fullRaw
        tailEndedWithCr = fullRaw.endsWith('\r')

        val splitAll = splitTopLevelBlocksFrom(normalized, 0)
        val allBlocks = splitAll.blocks
        val allStarts = splitAll.starts
        val allSeparated = splitAll.separatedFromPrev
        val canReusePrefix = sameLayout && cachedBlockRaw.isNotEmpty()
        var reusablePrefix = 0
        if (canReusePrefix) {
            val maxShared = minOf(allBlocks.size, cachedBlockRaw.size)
            while (reusablePrefix < maxShared && allBlocks[reusablePrefix] == cachedBlockRaw[reusablePrefix]) {
                reusablePrefix++
            }
        }

        if (allBlocks.isEmpty() || !sameLayout || reusablePrefix == allBlocks.size || allBlocks.size != cachedBlockRaw.size) {
            clearTrailFenceCache()
            clearTrailListCache()
            clearTrailParaCache()
            clearTrailQuoteCache()
            clearTrailTableCache()
        }
        val nextBlockRaw = ArrayList<String>(allBlocks.size)
        val nextBlockRendered = ArrayList<List<String>>(allBlocks.size)
        for (idx in 0 until reusablePrefix) {
            nextBlockRaw.add(allBlocks[idx])
            nextBlockRendered.add(cachedBlockRendered[idx])
        }
        for (idx in reusablePrefix until allBlocks.size) {
            val isTrailing = idx == allBlocks.lastIndex
            val paddedBlock = if (isTrailing) {
                val prefixVerified = canReusePrefix &&
                    idx == cachedBlockRaw.lastIndex &&
                    cachedBlockRaw[idx].isNotEmpty() &&
                    allBlocks[idx].startsWith(cachedBlockRaw[idx])
                tryRenderTrailingFencedBlock(allBlocks[idx], innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                    ?: tryRenderTrailingListBlock(allBlocks[idx], innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                    ?: tryRenderTrailingQuoteBlock(allBlocks[idx], innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                    ?: tryRenderTrailingTableBlock(allBlocks[idx], innerW, width, pad, currentBgFn, prefixVerified, tailAligned = true)
                    ?: tryRenderTrailingParagraphBlock(allBlocks[idx], innerW, width, pad, currentBgFn, prefixVerified = false, tailAligned = true)
                    ?: renderAndPadBlock(allBlocks[idx], innerW, width, pad, currentBgFn)
            } else {
                renderAndPadBlock(allBlocks[idx], innerW, width, pad, currentBgFn)
            }
            nextBlockRaw.add(allBlocks[idx])
            nextBlockRendered.add(paddedBlock)
        }

        // Populate append-only prefix chunks for blocks 0 until lastIndex (+ top paddingY)
        completedPrefix = GrowingChunkedPrefix((allBlocks.size * 2 + 2).coerceAtLeast(8))
        if (paddingY > 0) {
            val topPad = List(paddingY) { emptyLine }
            completedPrefix.add(topPad)
        }
        hasCompletedBlocks = false
        val sepChunk = listOf(emptyLine)
        for (idx in 0 until (nextBlockRendered.size - 1).coerceAtLeast(0)) {
            val blkLines = nextBlockRendered[idx]
            if (blkLines.isEmpty()) continue
            if (hasCompletedBlocks && allSeparated[idx]) {
                completedPrefix.add(sepChunk)
            }
            completedPrefix.add(blkLines)
            hasCompletedBlocks = true
        }
        activeBlockSeparatedFromPrev = if (allSeparated.isNotEmpty()) allSeparated.last() else true

        normalizedTail.clear()
        if (allStarts.isNotEmpty()) {
            normalizedTail.append(normalized, allStarts.last(), normalized.length)
        } else {
            normalizedTail.append(normalized)
        }

        val trailingRendered = nextBlockRendered.lastOrNull() ?: emptyList()
        val out: List<String> = CompositeMarkdownLines(
            prefix = completedPrefix.snapshot(),
            hasSeparator = hasCompletedBlocks && activeBlockSeparatedFromPrev && trailingRendered.isNotEmpty(),
            separator = emptyLine,
            tail = trailingRendered,
            bottomPad = paddingY,
        )

        cachedWidth = width
        cachedBgFn = currentBgFn
        cachedLines = out
        cachedBlockWidth = width
        cachedBlockBgFn = currentBgFn
        cachedEmptyLine = emptyLine
        cachedBlockRaw = nextBlockRaw
        cachedBlockRendered = nextBlockRendered
        out
    }

    private fun appendNormalizedDelta(dst: StringBuilder, delta: String, hasCr: Boolean) {
        if (delta.isEmpty()) return
        var start = 0
        if (tailEndedWithCr && delta[0] == '\n') {
            start = 1
        }
        tailEndedWithCr = delta[delta.lastIndex] == '\r'
        if (!hasCr) {
            if (start < delta.length) dst.append(delta, start, delta.length)
            return
        }
        var i = start
        val len = delta.length
        while (i < len) {
            val c = delta[i]
            if (c == '\r') {
                dst.append('\n')
                if (i + 1 < len && delta[i + 1] == '\n') i++
            } else {
                dst.append(c)
            }
            i++
        }
    }

    private fun padStyledLine(line: String, width: Int, pad: String, bgFn: ((String) -> String)?): String {
        val prefixed = if (pad.isEmpty()) line else pad + line
        if (bgFn == null) return prefixed
        return bgFn.invoke(padToWidth(prefixed, width))
    }

    private fun renderAndPadBlock(
        block: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String> {
        val rawRendered = renderMarkdownBlocks(block, innerW)
        if (rawRendered.isEmpty()) return emptyList()
        return ArrayList<String>(rawRendered.size).apply {
            for (line in rawRendered) {
                add(padStyledLine(line, width, pad, bgFn))
            }
        }
    }

    private fun renderCodeBlockHeader(lang: String, innerW: Int): String {
        theme.codeBlockHeader?.let { return it(lang, innerW) }
        val header = if (lang.isNotEmpty()) "```$lang" else "```"
        return theme.codeBlockBorder(header)
    }

    private fun renderCodeBlockFooter(innerW: Int): String {
        theme.codeBlockFooter?.let { return it(innerW) }
        return theme.codeBlockBorder("```")
    }

    private fun formatCodeBlockLine(styledCode: String, innerW: Int): String {
        val prefix = theme.codeBlockLinePrefix?.invoke() ?: "  "
        val avail = (innerW - visibleWidth(prefix)).coerceAtLeast(0)
        val body = theme.codeBlockLineBg?.invoke(styledCode, avail.coerceAtLeast(4)) ?: styledCode
        val combined = prefix + body
        return if (theme.codeBlockLineBg != null && avail < 6) {
            truncateToWidth(combined, innerW, ellipsis = "")
        } else {
            combined
        }
    }

    private fun isPrintableAscii(s: String): Boolean {
        for (i in 0 until s.length) {
            if (s[i].code !in 0x20..0x7E) return false
        }
        return true
    }

    private fun wrapCodeLineFast(codeLine: String, highlighted: String?, codeWrapW: Int): List<String> {
        val text = highlighted ?: codeLine
        if (codeLine.length <= codeWrapW && isPrintableAscii(codeLine)) {
            return listOf(text)
        }
        return wrapTextWithAnsi(text, codeWrapW)
    }

    private fun padCodeBlockLine(formatted: String, width: Int, pad: String, bgFn: ((String) -> String)?): String =
        padStyledLine(formatted, width, pad, bgFn)

    private fun indexOfChar(sb: StringBuilder, ch: Char, start: Int): Int {
        var i = start
        val len = sb.length
        while (i < len) {
            if (sb[i] == ch) return i
            i++
        }
        return -1
    }

    private fun isClosingFenceLine(sb: CharSequence, lineStart: Int, lineEnd: Int, fence: String): Boolean {
        var s = lineStart
        while (s < lineEnd && sb[s].isWhitespace()) s++
        var e = lineEnd
        while (e > s && sb[e - 1].isWhitespace()) e--
        val trimmedLen = e - s
        if (trimmedLen < fence.length) return false
        val fenceChar = fence[0]
        for (k in s until e) {
            if (sb[k] != fenceChar) return false
        }
        return true
    }

    private fun extractOpeningFence(str: CharSequence, trimStart: Int, trimEnd: Int): String? {
        if (trimEnd - trimStart < 3) return null
        val ch = str[trimStart]
        if (ch != '`' && ch != '~') return null
        var k = trimStart
        while (k < trimEnd && str[k] == ch) k++
        val count = k - trimStart
        if (count < 3) return null
        // CommonMark: backtick info strings cannot contain backticks
        if (ch == '`') {
            for (j in k until trimEnd) {
                if (str[j] == '`') return null
            }
        }
        return str.subSequence(trimStart, k).toString()
    }

    private fun trimmedStartsWith(sb: StringBuilder, lineStart: Int, lineEnd: Int, prefix: String): Boolean =
        isClosingFenceLine(sb, lineStart, lineEnd, prefix)

    /**
     * Strictly O(delta) zero-copy advance for an already-open trailing fenced code block inside [normalizedTail].
     * Returns `null` if a closing fence appeared so the caller falls through cleanly once.
     */
    private fun tryAdvanceOpenFenceInTail(
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String>? {
        val len = normalizedTail.length
        if (trailFenceCommittedLen <= 0 || trailFenceCommittedLen > len) {
            trailFenceOpen = false
            return null
        }
        var scanPos = trailFenceCommittedLen
        while (scanPos < len) {
            val nl = indexOfChar(normalizedTail, '\n', scanPos)
            val lineEnd = if (nl < 0) len else nl
            if (trimmedStartsWith(normalizedTail, scanPos, lineEnd, trailFenceDelimiter)) {
                trailFenceOpen = false
                return null
            }
            if (nl < 0) break
            scanPos = nl + 1
        }

        var pos = trailFenceCommittedLen
        var newCommittedEnd = trailFenceCommittedLen
        var trailingActiveLines: List<String>? = null
        val lang = trailFenceLang
        val codeWrapW = trailFenceCodeWrapW

        while (pos < len) {
            val nl = indexOfChar(normalizedTail, '\n', pos)
            val lineEnd = if (nl < 0) len else nl
            val codeLine = normalizedTail.substring(pos, lineEnd)
            val highlighted = theme.highlightCodeLine?.invoke(codeLine, lang)
            val wrapped = wrapCodeLineFast(codeLine, highlighted, codeWrapW)
            if (nl >= 0) {
                for (wl in wrapped) {
                    val styled = if (highlighted != null) wl else theme.codeBlock(wl)
                    trailFenceCommittedRendered.add(padCodeBlockLine(formatCodeBlockLine(styled, innerW), width, pad, bgFn))
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = ArrayList<String>(wrapped.size)
                for (wl in wrapped) {
                    val styled = if (highlighted != null) wl else theme.codeBlock(wl)
                    active.add(padCodeBlockLine(formatCodeBlockLine(styled, innerW), width, pad, bgFn))
                }
                trailingActiveLines = active
                break
            }
        }

        trailFenceCommittedLen = newCommittedEnd
        val hasTrailingBlank = trailingActiveLines == null && len > 0 && normalizedTail[len - 1] == '\n'
        return TrailingFenceLinesView(
            committed = trailFenceCommittedRendered,
            committedSize = trailFenceCommittedRendered.size,
            active = trailingActiveLines,
            hasTrailingBlank = hasTrailingBlank,
            blankCodeLine = trailFenceBlankCodeLine,
            closingLine = trailFenceClosingLine,
        )
    }

    /**
     * Strictly O(delta) zero-copy advance for an active trailing tight bullet/ordered list inside [normalizedTail].
     * Returns `null` if a blank line, non-list line, or table separator arrived.
     */
    private fun tryAdvanceOpenListInTail(
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String>? {
        val len = normalizedTail.length
        if (trailListCommittedLen <= 0 || trailListCommittedLen > len) {
            trailListOpen = false
            return null
        }

        var pos = trailListCommittedLen
        var newCommittedEnd = trailListCommittedLen
        var trailingActiveLines: List<String>? = null

        while (pos < len) {
            val nl = indexOfChar(normalizedTail, '\n', pos)
            val lineEnd = if (nl < 0) len else nl
            var nonWs = pos
            while (nonWs < lineEnd && normalizedTail[nonWs].isWhitespace()) nonWs++
            if (nonWs == lineEnd) {
                if (nl < 0) {
                    trailListCommittedLen = newCommittedEnd
                    return TrailingListLinesView(trailListCommittedRendered, trailListCommittedRendered.size, null)
                }
                trailListCommittedLen = newCommittedEnd
                trailListOpen = false
                return null
            }
            val rawLine = normalizedTail.substring(pos, lineEnd)
            if ('|' in rawLine && isTableSeparator(rawLine)) {
                clearTrailListCache()
                return null
            }
            val renderedItem = renderSingleListItemLine(rawLine, innerW)
            if (renderedItem == null) {
                clearTrailListCache()
                return null
            }
            if (nl >= 0) {
                for (rl in renderedItem) {
                    trailListCommittedRendered.add(padStyledLine(rl, width, pad, bgFn))
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = ArrayList<String>(renderedItem.size)
                for (rl in renderedItem) {
                    active.add(padStyledLine(rl, width, pad, bgFn))
                }
                trailingActiveLines = active
                break
            }
        }

        trailListCommittedLen = newCommittedEnd
        return TrailingListLinesView(
            committed = trailListCommittedRendered,
            committedSize = trailListCommittedRendered.size,
            active = trailingActiveLines,
        )
    }

    /**
     * Incremental line-cached renderer for a trailing fenced code block.
     * Reuses padded output for all already-terminated code lines so streaming a 1000-line
     * code block wraps only the active trailing line per frame (O(1) per token instead of O(N)).
     */
    private fun tryRenderTrailingFencedBlock(
        block: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        prefixVerified: Boolean,
        tailAligned: Boolean = false,
    ): List<String>? {
        val firstNl = block.indexOf('\n')
        val openLine = if (firstNl < 0) block else block.substring(0, firstNl)
        val trimmedOpen = openLine.trim()
        val fence = extractOpeningFence(trimmedOpen, 0, trimmedOpen.length)
        if (fence == null) {
            clearTrailFenceCache()
            return null
        }
        if (trailListCommittedLen > 0 || trailListOpen || trailListTailAligned) {
            clearTrailListCache()
        }
        if (trailQuoteCommittedLen > 0 || trailQuoteOpen || trailQuoteTailAligned) {
            clearTrailQuoteCache()
        }
        if (trailTableCommittedLen > 0 || trailTableOpen || trailTableTailAligned) {
            clearTrailTableCache()
        }
        if (trailParaOpen || trailParaTailAligned || trailParaCommittedRendered.isNotEmpty()) {
            clearTrailParaCache()
        }
        val lang = trimmedOpen.substring(fence.length).trim()
        val prefixW = theme.codeBlockLinePrefix?.let { visibleWidth(it()) } ?: 2
        val codeWrapW = (innerW - prefixW - if (theme.codeBlockLineBg != null) 2 else 0).coerceAtLeast(4)

        val canExtend = trailFenceWidth == width &&
            trailFenceBgFn === bgFn &&
            trailFenceOpenLine == openLine &&
            trailFenceCommittedLen > 0 &&
            block.length >= trailFenceCommittedLen &&
            (prefixVerified || (trailFenceSourceBlock.length >= trailFenceCommittedLen && block.regionMatches(0, trailFenceSourceBlock, 0, trailFenceCommittedLen)))

        if (!canExtend) {
            trailFenceWidth = width
            trailFenceBgFn = bgFn
            trailFenceOpenLine = openLine
            trailFenceDelimiter = fence
            trailFenceLang = lang
            trailFenceCodeWrapW = codeWrapW
            trailFenceClosingLine = padStyledLine(renderCodeBlockFooter(innerW), width, pad, bgFn)
            trailFenceBlankCodeLine = padStyledLine(formatCodeBlockLine(theme.codeBlock(""), innerW), width, pad, bgFn)
            trailFenceCommittedRendered = ArrayList<String>(32).apply {
                add(padStyledLine(renderCodeBlockHeader(lang, innerW), width, pad, bgFn))
            }
            if (firstNl < 0) {
                // Only the opening fence line has arrived so far (no newline yet)
                trailFenceCommittedLen = 0
                trailFenceOpen = false
                trailFenceTailAligned = false
                trailFenceSourceBlock = ""
                return listOf(trailFenceCommittedRendered[0], trailFenceClosingLine)
            }
            trailFenceCommittedLen = firstNl + 1
            trailFenceSourceBlock = block
        }

        // Scan only lines appended after trailFenceCommittedLen
        var pos = trailFenceCommittedLen
        var newCommittedEnd = trailFenceCommittedLen
        var trailingActiveLines: List<String>? = null
        var closed = false
        val len = block.length

        while (pos < len) {
            val nl = block.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            val codeLine = block.substring(pos, lineEnd)

            if (isClosingFenceLine(codeLine, 0, codeLine.length, fence)) {
                // Closing fence encountered: if non-blank content follows in the same block, fall back to full parser
                if (nl >= 0 && nl + 1 < len && block.substring(nl + 1).isNotBlank()) {
                    clearTrailFenceCache()
                    return null
                }
                closed = true
                break
            }

            val highlighted = theme.highlightCodeLine?.invoke(codeLine, lang)
            val wrapped = wrapCodeLineFast(codeLine, highlighted, codeWrapW)
            if (nl >= 0) {
                // Complete code line terminated by '\n' -> permanently commit into incremental cache
                for (wl in wrapped) {
                    val styled = if (highlighted != null) wl else theme.codeBlock(wl)
                    trailFenceCommittedRendered.add(padCodeBlockLine(formatCodeBlockLine(styled, innerW), width, pad, bgFn))
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                // Still-streaming active last line -> render without committing yet
                val active = ArrayList<String>(wrapped.size)
                for (wl in wrapped) {
                    val styled = if (highlighted != null) wl else theme.codeBlock(wl)
                    active.add(padCodeBlockLine(formatCodeBlockLine(styled, innerW), width, pad, bgFn))
                }
                trailingActiveLines = active
                break
            }
        }

        if (newCommittedEnd > trailFenceCommittedLen) {
            trailFenceCommittedLen = newCommittedEnd
            trailFenceSourceBlock = block
        }
        trailFenceOpen = tailAligned && !closed && trailFenceCommittedLen > 0
        trailFenceTailAligned = tailAligned && trailFenceCommittedLen > 0

        // Match renderMarkdownBlocks (`block.split('\n')`) when an open fence ends with a trailing '\n'
        val hasTrailingBlank = !closed && trailingActiveLines == null && len > 0 && block[len - 1] == '\n'
        return TrailingFenceLinesView(
            committed = trailFenceCommittedRendered,
            committedSize = trailFenceCommittedRendered.size,
            active = trailingActiveLines,
            hasTrailingBlank = hasTrailingBlank,
            blankCodeLine = trailFenceBlankCodeLine,
            closingLine = trailFenceClosingLine,
        )
    }

    /**
     * Incremental line-cached renderer for a trailing tight bullet/ordered list block.
     * Each newline-terminated list item is independent and permanently committed so streaming
     * a 300-item list renders in O(N) instead of O(N^2).
     */
    private fun tryRenderTrailingListBlock(
        block: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        prefixVerified: Boolean,
        tailAligned: Boolean = false,
    ): List<String>? {
        val len = block.length
        if (len == 0) {
            clearTrailListCache()
            return null
        }
        var firstNonWs = 0
        while (firstNonWs < len && block[firstNonWs] == ' ') firstNonWs++
        if (firstNonWs >= len) {
            clearTrailListCache()
            return null
        }
        val leadCh = block[firstNonWs]
        if (leadCh != '-' && leadCh != '*' && leadCh != '+' && leadCh !in '0'..'9') {
            clearTrailListCache()
            return null
        }

        if (trailFenceCommittedLen > 0 || trailFenceOpen || trailFenceTailAligned) {
            clearTrailFenceCache()
        }
        if (trailQuoteCommittedLen > 0 || trailQuoteOpen || trailQuoteTailAligned) {
            clearTrailQuoteCache()
        }
        if (trailTableCommittedLen > 0 || trailTableOpen || trailTableTailAligned) {
            clearTrailTableCache()
        }
        if (trailParaOpen || trailParaTailAligned || trailParaCommittedRendered.isNotEmpty()) {
            clearTrailParaCache()
        }

        // Exact finalized-list hit when splitTopLevelBlocksFrom trimmed the single trailing '\n'
        // immediately before a blank line that closed the list.
        if (
            prefixVerified &&
            trailListTailAligned &&
            trailListWidth == width &&
            trailListBgFn === bgFn &&
            trailListCommittedLen > 0 &&
            len == trailListCommittedLen - 1 &&
            trailListCommittedLen <= normalizedTail.length &&
            normalizedTail[trailListCommittedLen - 1] == '\n'
        ) {
            trailListOpen = false
            return TrailingListLinesView(
                committed = trailListCommittedRendered,
                committedSize = trailListCommittedRendered.size,
                active = null,
            )
        }

        val canExtend = trailListWidth == width &&
            trailListBgFn === bgFn &&
            trailListCommittedLen > 0 &&
            len >= trailListCommittedLen &&
            (prefixVerified || (trailListSourceBlock.length >= trailListCommittedLen && block.regionMatches(0, trailListSourceBlock, 0, trailListCommittedLen)))

        if (!canExtend) {
            trailListWidth = width
            trailListBgFn = bgFn
            trailListCommittedLen = 0
            trailListOpen = false
            trailListTailAligned = false
            trailListSourceBlock = ""
            trailListCommittedRendered = ArrayList(32)
        }

        var pos = trailListCommittedLen
        var newCommittedEnd = trailListCommittedLen
        var trailingActiveLines: List<String>? = null

        while (pos < len) {
            val nl = block.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            val rawLine = block.substring(pos, lineEnd)
            // Only bail to full block parser if a table separator row actually appears (not on code/pipe inside a list item)
            if ('|' in rawLine && isTableSeparator(rawLine)) {
                clearTrailListCache()
                return null
            }
            val renderedItem = renderSingleListItemLine(rawLine, innerW)
            if (renderedItem == null) {
                clearTrailListCache()
                return null
            }
            if (nl >= 0) {
                for (rl in renderedItem) {
                    trailListCommittedRendered.add(padStyledLine(rl, width, pad, bgFn))
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = ArrayList<String>(renderedItem.size)
                for (rl in renderedItem) {
                    active.add(padStyledLine(rl, width, pad, bgFn))
                }
                trailingActiveLines = active
                break
            }
        }

        if (newCommittedEnd > trailListCommittedLen) {
            trailListCommittedLen = newCommittedEnd
            trailListSourceBlock = block
        }
        trailListOpen = tailAligned && trailListCommittedLen > 0
        trailListTailAligned = tailAligned && trailListCommittedLen > 0

        return TrailingListLinesView(
            committed = trailListCommittedRendered,
            committedSize = trailListCommittedRendered.size,
            active = trailingActiveLines,
        )
    }

    /**
     * Checks whether `cs[lineStart until lineEnd)` is unambiguously a regular paragraph line that
     * can never morph into a heading, fence, HR, blockquote, list item, or pipe table regardless of
     * what characters are appended later on this or subsequent lines.
     */
    private fun isGuaranteedParagraphLine(cs: CharSequence, lineStart: Int, lineEnd: Int): Boolean {
        var s = lineStart
        while (s < lineEnd && cs[s].isWhitespace()) s++
        if (s >= lineEnd) return false
        val c = cs[s]
        if (c == '#' || c == '`' || c == '~' || c == '>' || c == '-' || c == '*' || c == '+' || c == '_' || c in '0'..'9') {
            return false
        }
        var i = s
        while (i < lineEnd) {
            if (cs[i] == '|') return false
            i++
        }
        return true
    }

    /**
     * Strictly O(delta) wrapped-line incremental advance for a streaming plain paragraph inside
     * [normalizedTail]. Permanently commits already-wrapped lines `0 .. m-2` whose prefix contains
     * zero unclosed inline markers so long streaming paragraphs never re-parse or re-wrap from index 0.
     */
    private fun tryAdvanceOpenParagraphInTail(
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String>? {
        val len = normalizedTail.length
        if (trailParaTailOffset < 0 || trailParaTailOffset >= len) {
            trailParaOpen = false
            return null
        }
        // Ignore at most one single trailing '\n' (matching splitTopLevelBlocksFrom),
        // but bail out immediately if a blank line (`\n\n`) arrived so the block splits cleanly.
        val effectiveLen = if (normalizedTail[len - 1] == '\n') {
            if (len >= 2 && normalizedTail[len - 2] == '\n') {
                trailParaOpen = false
                return null
            }
            len - 1
        } else {
            len
        }
        if (effectiveLen <= trailParaTailOffset) {
            return TrailingListLinesView(trailParaCommittedRendered, trailParaCommittedRendered.size, null)
        }
        return advanceParagraphSlice(
            src = normalizedTail,
            srcLen = effectiveLen,
            innerW = innerW,
            width = width,
            pad = pad,
            bgFn = bgFn,
            tailAligned = true,
        )
    }

    /**
     * Seeds or finalizes incremental wrapped-line paragraph caching for a trailing block.
     * When [prefixVerified] is true and [trailParaTailAligned] holds, reuses all committed wrapped
     * lines even when a non-paragraph construct (such as a fenced code block) appends directly after
     * the paragraph without a blank line.
     */
    private fun tryRenderTrailingParagraphBlock(
        block: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        prefixVerified: Boolean,
        tailAligned: Boolean,
    ): List<String>? {
        val len = block.length
        if (len == 0) {
            clearTrailParaCache()
            return null
        }

        // Reuse committed wrapped prefix even when the paragraph just closed into a mixed block
        // (e.g., paragraph immediately followed by ```kotlin fence with no blank line).
        if (
            prefixVerified &&
            trailParaTailAligned &&
            trailParaWidth == width &&
            trailParaBgFn === bgFn &&
            trailParaTailOffset > 0 &&
            trailParaCommittedRendered.isNotEmpty() &&
            trailParaTailOffset < len
        ) {
            // Try continuing purely as an open paragraph first if tailAligned
            if (tailAligned) {
                advanceParagraphSlice(block, len, innerW, width, pad, bgFn, tailAligned = true)?.let { return it }
            }
            // Otherwise render the remaining paragraph lines directly (so a committed break landing
            // before `-`, `*`, `#`, or digits can never be re-classified as a list/heading), and
            // delegate only any subsequent non-paragraph lines to renderAndPadBlock.
            // If `|` appeared on the partially-committed first line, that entire line may now be a
            // pipe table header -> clear cache and fall back cleanly to full block parsing.
            val remainderRaw = block.substring(trailParaTailOffset)
            val pastFirst = trailParaTailOffset > trailParaFirstNl
            val remLines = remainderRaw.split('\n')
            if ('|' in remLines[0]) {
                clearTrailParaCache()
                return null
            }
            val paraSb = StringBuilder(if (pastFirst) remLines[0].trimEnd() else remLines[0])
            var nextIdx = 1
            while (nextIdx < remLines.size) {
                val nt = remLines[nextIdx].trim()
                if (nt.isEmpty() || parseHeadingFast(nt) != null || nt.startsWith("```") || nt.startsWith("~~~") ||
                    nt.startsWith(">") || isParaUlFast(nt) || isParaOlFast(nt) ||
                    isHrFast(nt) || ('|' in nt && nextIdx + 1 < remLines.size && isTableSeparator(remLines[nextIdx + 1]))
                ) {
                    break
                }
                paraSb.append(' ').append(nt)
                nextIdx++
            }
            val tailLines = ArrayList<String>(8)
            val rawTail = ArrayList<String>(8)
            for (wl in wrapTextWithAnsi(renderInline(paraSb.toString()), innerW)) {
                rawTail.add(theme.defaultText(wl))
            }
            if (nextIdx < remLines.size) {
                val restBlock = remLines.subList(nextIdx, remLines.size).joinToString("\n")
                rawTail.addAll(renderMarkdownBlocks(restBlock, innerW))
            }
            while (rawTail.isNotEmpty() && rawTail.last().isEmpty()) rawTail.removeAt(rawTail.lastIndex)
            for (rl in rawTail) {
                tailLines.add(padStyledLine(rl, width, pad, bgFn))
            }
            val snapshotCommitted = ArrayList(trailParaCommittedRendered)
            trailParaOpen = false
            trailParaTailAligned = false
            return TrailingListLinesView(snapshotCommitted, snapshotCommitted.size, tailLines)
        }

        // Seed a brand-new incremental paragraph cache only if line 0 is an unambiguous paragraph line.
        val firstNl = block.indexOf('\n')
        val line0End = if (firstNl < 0) len else firstNl
        if (!isGuaranteedParagraphLine(block, 0, line0End)) {
            clearTrailParaCache()
            return null
        }

        if (trailFenceCommittedLen > 0 || trailFenceOpen || trailFenceTailAligned) clearTrailFenceCache()
        if (trailListCommittedLen > 0 || trailListOpen || trailListTailAligned) clearTrailListCache()
        if (trailQuoteCommittedLen > 0 || trailQuoteOpen || trailQuoteTailAligned) clearTrailQuoteCache()
        if (trailTableCommittedLen > 0 || trailTableOpen || trailTableTailAligned) clearTrailTableCache()

        trailParaWidth = width
        trailParaBgFn = bgFn
        trailParaTailOffset = 0
        trailParaFirstNl = if (firstNl < 0) Int.MAX_VALUE else firstNl
        trailParaOpen = false
        trailParaTailAligned = false
        trailParaCommittedRendered = ArrayList(16)

        val result = advanceParagraphSlice(block, len, innerW, width, pad, bgFn, tailAligned)
        if (result == null) {
            clearTrailParaCache()
        }
        return result
    }

    private fun advanceParagraphSlice(
        src: CharSequence,
        srcLen: Int,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        tailAligned: Boolean,
    ): List<String>? {
        val startOffset = trailParaTailOffset
        val pastFirstLine = startOffset > trailParaFirstNl
        val estCap = (srcLen - startOffset).coerceAtLeast(16)
        val paraSb = StringBuilder(estCap)
        var rawMap = IntArray(estCap + 16)
        var rawMapLen = 0

        fun appendMapped(cs: CharSequence, from: Int, to: Int) {
            val count = to - from
            if (count <= 0) return
            val needed = rawMapLen + count
            if (needed > rawMap.size) rawMap = rawMap.copyOf(maxOf(rawMap.size * 2, needed))
            paraSb.append(cs, from, to)
            var idx = from
            while (idx < to) {
                rawMap[rawMapLen++] = idx
                idx++
            }
        }

        fun appendSyntheticSpace() {
            if (rawMapLen + 1 > rawMap.size) rawMap = rawMap.copyOf(rawMap.size * 2)
            paraSb.append(' ')
            rawMap[rawMapLen++] = -1
        }

        var pos = startOffset
        var segmentIdx = 0
        var firstNlSeen = trailParaFirstNl
        while (pos < srcLen) {
            val nl = indexOfCharSeq(src, '\n', pos, srcLen)
            val lineEnd = if (nl < 0) srcLen else nl
            if (segmentIdx == 0) {
                // First segment in this slice: check no '|' was appended on line 0, and trim end if already past line 0
                if (!pastFirstLine) {
                    if (nl >= 0 && firstNlSeen == Int.MAX_VALUE) firstNlSeen = nl
                    var k = pos
                    while (k < lineEnd) {
                        if (src[k] == '|') {
                            clearTrailParaCache()
                            return null
                        }
                        k++
                    }
                    appendMapped(src, pos, lineEnd)
                } else {
                    var trimmedEnd = lineEnd
                    while (trimmedEnd > pos && src[trimmedEnd - 1].isWhitespace()) trimmedEnd--
                    var k = pos
                    while (k < trimmedEnd) {
                        if (src[k] == '|') {
                            clearTrailParaCache()
                            return null
                        }
                        k++
                    }
                    appendMapped(src, pos, trimmedEnd)
                }
            } else {
                // Subsequent line after '\n': must be an unambiguous paragraph continuation line
                var trimStart = pos
                while (trimStart < lineEnd && src[trimStart].isWhitespace()) trimStart++
                var trimEnd = lineEnd
                while (trimEnd > trimStart && src[trimEnd - 1].isWhitespace()) trimEnd--
                if (trimStart >= trimEnd) {
                    // Blank line inside slice -> paragraph ended
                    trailParaOpen = false
                    return null
                }
                if (!isGuaranteedParagraphLine(src, trimStart, trimEnd)) {
                    trailParaOpen = false
                    return null
                }
                appendSyntheticSpace()
                appendMapped(src, trimStart, trimEnd)
            }
            if (nl < 0) break
            pos = nl + 1
            segmentIdx++
        }

        trailParaFirstNl = firstNlSeen
        val paraStr = paraSb.toString()
        val tracked = renderInlineTracked(paraStr)
        val wrapped = wrapSingleLineWithStarts(tracked.styled, innerW)
        val rawLines = wrapped.lines
        val starts = wrapped.lineStarts
        var effectiveLinesCount = rawLines.size
        while (effectiveLinesCount > 0 && theme.defaultText(rawLines[effectiveLinesCount - 1]).isEmpty()) {
            effectiveLinesCount--
        }

        // Find the latest wrapped line boundary `commitLineIdx` (`1 until effectiveLinesCount`) that maps
        // cleanly to a top-level closed inline boundary inside `src` so lines `0 until commitLineIdx`
        // can be permanently committed.
        var commitLineIdx = 0
        var commitRawIdx = -1
        if (effectiveLinesCount > 1 && tracked.safeCount > 0) {
            for (li in (effectiveLinesCount - 1) downTo 1) {
                val styledOff = starts[li]
                if (styledOff <= 0) continue
                val rawParaPos = tracked.findSafeRawOffset(styledOff)
                if (rawParaPos <= 0 || rawParaPos >= rawMapLen) continue
                val mappedTailIdx = rawMap[rawParaPos]
                if (mappedTailIdx > startOffset && !src[mappedTailIdx].isWhitespace()) {
                    commitLineIdx = li
                    commitRawIdx = mappedTailIdx
                    break
                }
            }
        }

        if (commitLineIdx > 0 && commitRawIdx > startOffset) {
            for (li in 0 until commitLineIdx) {
                trailParaCommittedRendered.add(padStyledLine(theme.defaultText(rawLines[li]), width, pad, bgFn))
            }
            trailParaTailOffset = commitRawIdx
        }

        val activeCount = effectiveLinesCount - commitLineIdx
        val active = ArrayList<String>(activeCount)
        for (li in commitLineIdx until effectiveLinesCount) {
            active.add(padStyledLine(theme.defaultText(rawLines[li]), width, pad, bgFn))
        }
        trailParaOpen = tailAligned
        trailParaTailAligned = tailAligned
        return TrailingListLinesView(
            committed = trailParaCommittedRendered,
            committedSize = trailParaCommittedRendered.size,
            active = active,
        )
    }

    private fun indexOfCharSeq(cs: CharSequence, ch: Char, start: Int, end: Int): Int {
        var i = start
        while (i < end) {
            if (cs[i] == ch) return i
            i++
        }
        return -1
    }

    private class TrackedInlineResult(
        val styled: String,
        val safeStyled: IntArray,
        val safeRaw: IntArray,
        val safeCount: Int,
    ) {
        fun findSafeRawOffset(styledOffset: Int): Int {
            var lo = 0
            var hi = safeCount - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = safeStyled[mid]
                when {
                    v == styledOffset -> return safeRaw[mid]
                    v < styledOffset -> lo = mid + 1
                    else -> hi = mid - 1
                }
            }
            return -1
        }
    }

    /**
     * Exact parity with [renderInline] while recording monotonic top-level `(styledPos, rawPos)`
     * cut points where zero unclosed inline markers have occurred before `rawPos`.
     */
    private fun renderInlineTracked(input: String): TrackedInlineResult {
        val len = input.length
        var hasInlineSyntax = false
        for (idx in 0 until len) {
            val ch = input[idx]
            if (ch == '`' || ch == '[' || ch == '*' || ch == '~') {
                hasInlineSyntax = true
                break
            }
        }
        if (!hasInlineSyntax) {
            var cap = 16
            var sArr = IntArray(cap)
            var rArr = IntArray(cap)
            var cnt = 0
            for (i in 1 until len) {
                val c = input[i]
                if (!c.isWhitespace() && (input[i - 1] == ' ' || c.code >= 0x1100)) {
                    if (cnt == cap) {
                        cap *= 2
                        sArr = sArr.copyOf(cap)
                        rArr = rArr.copyOf(cap)
                    }
                    sArr[cnt] = i
                    rArr[cnt] = i
                    cnt++
                }
            }
            return TrackedInlineResult(input, sArr, rArr, cnt)
        }

        val sb = StringBuilder(len + 16)
        var cap = 16
        var sArr = IntArray(cap)
        var rArr = IntArray(cap)
        var cnt = 0

        fun recordSafe(styledPos: Int, rawPos: Int) {
            if (cnt == cap) {
                cap *= 2
                sArr = sArr.copyOf(cap)
                rArr = rArr.copyOf(cap)
            }
            sArr[cnt] = styledPos
            rArr[cnt] = rawPos
            cnt++
        }

        var noMoreBacktick = false
        var cachedCloseBracket = -2
        var cachedCloseParen = -2
        var hasUnmatchedBracket = false
        var noMoreBold = false
        var noMoreStrike = false
        var noMoreItalic = false
        var i = 0
        while (i < len) {
            val cleanPrefix = !noMoreBacktick && !hasUnmatchedBracket && !noMoreBold && !noMoreStrike && !noMoreItalic
            val c = input[i]
            val canStartBoundary = cleanPrefix && i > 0 && !c.isWhitespace() &&
                (input[i - 1] == ' ' || (c.code >= 0x1100 && input[i - 1] != '*' && input[i - 1] != '~' && input[i - 1] != '`' && input[i - 1] != '['))
            when {
                c == '`' -> {
                    val close = if (noMoreBacktick) -1 else input.indexOf('`', i + 1)
                    if (close > i) {
                        if (canStartBoundary) recordSafe(sb.length, i)
                        sb.append(theme.codeInline(input.substring(i + 1, close)))
                        i = close + 1
                    } else {
                        noMoreBacktick = true
                        sb.append('`')
                        i++
                    }
                }
                c == '[' -> {
                    var matched = false
                    if (cachedCloseBracket != -1) {
                        if (cachedCloseBracket <= i) {
                            cachedCloseBracket = input.indexOf(']', i + 1)
                        }
                        val closeBracket = cachedCloseBracket
                        if (closeBracket > i &&
                            closeBracket + 1 < len &&
                            input[closeBracket + 1] == '(' &&
                            cachedCloseParen != -1
                        ) {
                            if (cachedCloseParen <= closeBracket + 1) {
                                cachedCloseParen = input.indexOf(')', closeBracket + 2)
                            }
                            val closeParen = cachedCloseParen
                            if (closeParen > closeBracket + 1) {
                                if (canStartBoundary) recordSafe(sb.length, i)
                                val label = input.substring(i + 1, closeBracket)
                                val url = input.substring(closeBracket + 2, closeParen)
                                val styledLabel = if ('[' !in label) renderInline(label) else label
                                sb.append(theme.link(styledLabel, url))
                                i = closeParen + 1
                                matched = true
                            }
                        }
                    }
                    if (!matched) {
                        // Only treat `[` as an open/unmatched link prefix if future appended characters could
                        // still turn it into `[label](url)`: i.e., no `]` yet, `]` is at the very end of input,
                        // or `](` already appeared with no closing `)` yet. Literal `[0]` / `[TODO]` followed by
                        // a non-`(` char can never become a link and must NOT poison the streaming paragraph cache.
                        val couldStillFormLink = cachedCloseBracket == -1 ||
                            cachedCloseBracket == len - 1 ||
                            (cachedCloseBracket + 1 < len && input[cachedCloseBracket + 1] == '(' && cachedCloseParen == -1)
                        if (couldStillFormLink) {
                            hasUnmatchedBracket = true
                        }
                        sb.append('[')
                        i++
                    }
                }
                input.startsWith("**", i) -> {
                    val close = if (noMoreBold) -1 else input.indexOf("**", i + 2)
                    if (close > i + 1) {
                        if (canStartBoundary) recordSafe(sb.length, i)
                        sb.append(AnsiColors.bold(renderInline(input.substring(i + 2, close))))
                        i = close + 2
                    } else {
                        noMoreBold = true
                        sb.append("**")
                        i += 2
                    }
                }
                input.startsWith("~~", i) -> {
                    val close = if (noMoreStrike) -1 else input.indexOf("~~", i + 2)
                    if (close > i + 1) {
                        if (canStartBoundary) recordSafe(sb.length, i)
                        sb.append(AnsiColors.strikethrough(renderInline(input.substring(i + 2, close))))
                        i = close + 2
                    } else {
                        noMoreStrike = true
                        sb.append("~~")
                        i += 2
                    }
                }
                c == '*' &&
                    (i == 0 || input[i - 1] != '*') &&
                    i + 1 < len &&
                    !input[i + 1].isWhitespace() -> {
                    val close = if (noMoreItalic) -1 else findClosingSingleStar(input, i + 1)
                    if (close > i + 1) {
                        if (canStartBoundary) recordSafe(sb.length, i)
                        sb.append(AnsiColors.italic(renderInline(input.substring(i + 1, close))))
                        i = close + 1
                    } else {
                        noMoreItalic = true
                        sb.append('*')
                        i++
                    }
                }
                else -> {
                    if (canStartBoundary) recordSafe(sb.length, i)
                    sb.append(c)
                    i++
                }
            }
        }
        return TrackedInlineResult(sb.toString(), sArr, rArr, cnt)
    }

    /**
     * Checks whether [input] contains any unclosed inline syntax token that could match across a
     * subsequent newline in a multi-line blockquote.
     */
    private fun hasUnclosedInlineMarker(input: String): Boolean {
        val len = input.length
        var hasSyntax = false
        for (idx in 0 until len) {
            val ch = input[idx]
            if (ch == '`' || ch == '[' || ch == '*' || ch == '~') {
                hasSyntax = true
                break
            }
        }
        if (!hasSyntax) return false
        var cachedCloseBracket = -2
        var cachedCloseParen = -2
        var i = 0
        while (i < len) {
            when {
                input[i] == '`' -> {
                    val close = input.indexOf('`', i + 1)
                    if (close > i) i = close + 1 else return true
                }
                input[i] == '[' -> {
                    if (cachedCloseBracket != -1) {
                        if (cachedCloseBracket <= i) cachedCloseBracket = input.indexOf(']', i + 1)
                        val cb = cachedCloseBracket
                        if (cb > i && cb + 1 < len && input[cb + 1] == '(' && cachedCloseParen != -1) {
                            if (cachedCloseParen <= cb + 1) cachedCloseParen = input.indexOf(')', cb + 2)
                            val cp = cachedCloseParen
                            if (cp > cb + 1) {
                                i = cp + 1
                                continue
                            }
                        }
                    }
                    return true
                }
                input.startsWith("**", i) -> {
                    val close = input.indexOf("**", i + 2)
                    if (close > i + 1) i = close + 2 else return true
                }
                input.startsWith("~~", i) -> {
                    val close = input.indexOf("~~", i + 2)
                    if (close > i + 1) i = close + 2 else return true
                }
                input[i] == '*' &&
                    (i == 0 || input[i - 1] != '*') &&
                    i + 1 < len &&
                    !input[i + 1].isWhitespace() -> {
                    val close = findClosingSingleStar(input, i + 1)
                    if (close > i + 1) i = close + 1 else return true
                }
                else -> i++
            }
        }
        return false
    }

    private fun renderSingleQuoteLine(rawLine: String, innerW: Int): List<String>? {
        val trimmedStart = rawLine.trimStart()
        if (!trimmedStart.startsWith(">")) return null
        val content = trimmedStart.removePrefix(">").removePrefix(" ")
        if (hasUnclosedInlineMarker(content)) return null
        val bar = theme.quoteBorder("│ ")
        val inner = renderInline(content)
        val wrapped = wrapTextWithAnsi(inner, (innerW - 2).coerceAtLeast(4))
        val out = ArrayList<String>(wrapped.size)
        for (wl in wrapped) {
            out.add(bar + theme.quote(wl))
        }
        return out
    }

    /**
     * Strictly O(delta) zero-copy advance for an active trailing blockquote inside [normalizedTail].
     */
    private fun tryAdvanceOpenQuoteInTail(
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String>? {
        val len = normalizedTail.length
        if (trailQuoteCommittedLen <= 0 || trailQuoteCommittedLen > len) {
            trailQuoteOpen = false
            return null
        }
        var pos = trailQuoteCommittedLen
        var newCommittedEnd = trailQuoteCommittedLen
        var trailingActiveLines: List<String>? = null

        while (pos < len) {
            val nl = indexOfChar(normalizedTail, '\n', pos)
            val lineEnd = if (nl < 0) len else nl
            var nonWs = pos
            while (nonWs < lineEnd && normalizedTail[nonWs].isWhitespace()) nonWs++
            if (nonWs == lineEnd) {
                if (nl < 0) {
                    trailQuoteCommittedLen = newCommittedEnd
                    return TrailingListLinesView(trailQuoteCommittedRendered, trailQuoteCommittedRendered.size, null)
                }
                trailQuoteCommittedLen = newCommittedEnd
                trailQuoteOpen = false
                return null
            }
            val rawLine = normalizedTail.substring(pos, lineEnd)
            val renderedLine = renderSingleQuoteLine(rawLine, innerW)
            if (renderedLine == null) {
                clearTrailQuoteCache()
                return null
            }
            if (nl >= 0) {
                for (rl in renderedLine) {
                    trailQuoteCommittedRendered.add(padStyledLine(rl, width, pad, bgFn))
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = ArrayList<String>(renderedLine.size)
                for (rl in renderedLine) {
                    active.add(padStyledLine(rl, width, pad, bgFn))
                }
                trailingActiveLines = active
                break
            }
        }

        trailQuoteCommittedLen = newCommittedEnd
        return TrailingListLinesView(
            committed = trailQuoteCommittedRendered,
            committedSize = trailQuoteCommittedRendered.size,
            active = trailingActiveLines,
        )
    }

    /**
     * Incremental line-cached renderer for a trailing blockquote block (turns O(N^2) into O(N)).
     */
    private fun tryRenderTrailingQuoteBlock(
        block: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        prefixVerified: Boolean,
        tailAligned: Boolean = false,
    ): List<String>? {
        val len = block.length
        if (len == 0) {
            clearTrailQuoteCache()
            return null
        }
        var firstNonWs = 0
        while (firstNonWs < len && block[firstNonWs].isWhitespace()) firstNonWs++
        if (firstNonWs >= len || block[firstNonWs] != '>') {
            clearTrailQuoteCache()
            return null
        }

        if (trailFenceCommittedLen > 0 || trailFenceOpen || trailFenceTailAligned) clearTrailFenceCache()
        if (trailListCommittedLen > 0 || trailListOpen || trailListTailAligned) clearTrailListCache()
        if (trailTableCommittedLen > 0 || trailTableOpen || trailTableTailAligned) clearTrailTableCache()
        if (trailParaOpen || trailParaTailAligned || trailParaCommittedRendered.isNotEmpty()) clearTrailParaCache()

        if (
            prefixVerified &&
            trailQuoteTailAligned &&
            trailQuoteWidth == width &&
            trailQuoteBgFn === bgFn &&
            trailQuoteCommittedLen > 0 &&
            len == trailQuoteCommittedLen - 1 &&
            trailQuoteCommittedLen <= normalizedTail.length &&
            normalizedTail[trailQuoteCommittedLen - 1] == '\n'
        ) {
            trailQuoteOpen = false
            return TrailingListLinesView(
                committed = ArrayList(trailQuoteCommittedRendered),
                committedSize = trailQuoteCommittedRendered.size,
                active = null,
            )
        }

        val canExtend = trailQuoteWidth == width &&
            trailQuoteBgFn === bgFn &&
            trailQuoteCommittedLen > 0 &&
            len >= trailQuoteCommittedLen &&
            (prefixVerified || (trailQuoteSourceBlock.length >= trailQuoteCommittedLen && block.regionMatches(0, trailQuoteSourceBlock, 0, trailQuoteCommittedLen)))

        if (!canExtend) {
            trailQuoteWidth = width
            trailQuoteBgFn = bgFn
            trailQuoteCommittedLen = 0
            trailQuoteOpen = false
            trailQuoteTailAligned = false
            trailQuoteSourceBlock = ""
            trailQuoteCommittedRendered = ArrayList(32)
        }

        var pos = trailQuoteCommittedLen
        var newCommittedEnd = trailQuoteCommittedLen
        var trailingActiveLines: List<String>? = null

        while (pos < len) {
            val nl = block.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            val rawLine = block.substring(pos, lineEnd)
            val renderedLine = renderSingleQuoteLine(rawLine, innerW)
            if (renderedLine == null) {
                clearTrailQuoteCache()
                return null
            }
            if (nl >= 0) {
                for (rl in renderedLine) {
                    trailQuoteCommittedRendered.add(padStyledLine(rl, width, pad, bgFn))
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = ArrayList<String>(renderedLine.size)
                for (rl in renderedLine) {
                    active.add(padStyledLine(rl, width, pad, bgFn))
                }
                trailingActiveLines = active
                break
            }
        }

        if (newCommittedEnd > trailQuoteCommittedLen) {
            trailQuoteCommittedLen = newCommittedEnd
            trailQuoteSourceBlock = block
        }
        trailQuoteOpen = tailAligned && trailQuoteCommittedLen > 0
        trailQuoteTailAligned = tailAligned && trailQuoteCommittedLen > 0

        return TrailingListLinesView(
            committed = trailQuoteCommittedRendered,
            committedSize = trailQuoteCommittedRendered.size,
            active = trailingActiveLines,
        )
    }

    private fun formatTableBorderPadded(
        colWidths: IntArray,
        left: String,
        mid: String,
        right: String,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): String {
        val raw = theme.tableBorder(left + colWidths.joinToString(mid) { "─".repeat(it + 2) } + right)
        return padStyledLine(raw, width, pad, bgFn)
    }

    private fun formatTableRowPadded(
        row: List<String>,
        colWidths: IntArray,
        colCount: Int,
        vBar: String,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        dst: MutableList<String>,
    ) {
        val wrappedCols = Array<List<String>>(colCount) { c ->
            wrapTextWithAnsi(row[c], colWidths[c])
        }
        var rowHeight = 1
        for (c in 0 until colCount) {
            if (wrappedCols[c].size > rowHeight) rowHeight = wrappedCols[c].size
        }
        for (h in 0 until rowHeight) {
            val sb = StringBuilder(vBar)
            for (c in 0 until colCount) {
                val cellLine = wrappedCols[c].getOrElse(h) { "" }
                val fitted = truncateToWidth(cellLine, colWidths[c], pad = true)
                sb.append(' ').append(fitted).append(SEGMENT_RESET).append(' ').append(vBar)
            }
            dst.add(padStyledLine(sb.toString(), width, pad, bgFn))
        }
    }

    private fun rebuildTableCommittedRendered(
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ) {
        val colCount = trailTableColCount
        val overhead = colCount * 3 + 1
        val avail = (innerW - overhead).coerceAtLeast(colCount)
        val colWidths = fitTableColumnWidths(trailTableNaturalWidths, avail)
        trailTableColWidths = colWidths
        val topBorder = formatTableBorderPadded(colWidths, "┌", "┬", "┐", width, pad, bgFn)
        trailTableMidBorder = formatTableBorderPadded(colWidths, "├", "┼", "┤", width, pad, bgFn)
        trailTableBottomBorder = formatTableBorderPadded(colWidths, "└", "┴", "┘", width, pad, bgFn)
        val vBar = theme.tableBorder("│")
        val rendered = ArrayList<String>(trailTableStyledRows.size + 4)
        rendered.add(topBorder)
        val rowCount = trailTableStyledRows.size
        for (rIdx in 0 until rowCount) {
            formatTableRowPadded(trailTableStyledRows[rIdx], colWidths, colCount, vBar, width, pad, bgFn, rendered)
            if (rIdx == 0 && rowCount > 1) {
                rendered.add(trailTableMidBorder)
            }
        }
        trailTableCommittedRendered = rendered
    }

    private fun commitTableDataRow(
        rawLine: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): Boolean {
        val cells = splitTableRow(rawLine)
        if (cells.size > trailTableColCount) {
            val newCols = cells.size
            if (innerW < newCols * 4 + 1) return false
            val oldCols = trailTableColCount
            val grownNat = IntArray(newCols) { c -> if (c < oldCols) trailTableNaturalWidths[c] else 1 }
            for (rIdx in trailTableStyledRows.indices) {
                val oldRow = trailTableStyledRows[rIdx]
                trailTableStyledRows[rIdx] = List(newCols) { c ->
                    if (c < oldRow.size) oldRow[c] else if (rIdx == 0) theme.tableHeader("") else ""
                }
            }
            val styled = List(newCols) { c -> renderInline(cells.getOrElse(c) { "" }) }
            for (c in 0 until newCols) {
                val w = visibleWidth(styled[c]).coerceAtLeast(1)
                if (w > grownNat[c]) grownNat[c] = w
            }
            trailTableColCount = newCols
            trailTableNaturalWidths = grownNat
            trailTableStyledRows.add(styled)
            rebuildTableCommittedRendered(innerW, width, pad, bgFn)
            return true
        }

        val colCount = trailTableColCount
        val styled = List(colCount) { c -> renderInline(cells.getOrElse(c) { "" }) }
        var natChanged = false
        for (c in 0 until colCount) {
            val w = visibleWidth(styled[c]).coerceAtLeast(1)
            if (w > trailTableNaturalWidths[c]) {
                trailTableNaturalWidths[c] = w
                natChanged = true
            }
        }
        val wasSingleRow = trailTableStyledRows.size == 1
        trailTableStyledRows.add(styled)
        if (natChanged) {
            val avail = (innerW - (colCount * 3 + 1)).coerceAtLeast(colCount)
            val newColWidths = fitTableColumnWidths(trailTableNaturalWidths, avail)
            if (!newColWidths.contentEquals(trailTableColWidths)) {
                rebuildTableCommittedRendered(innerW, width, pad, bgFn)
                return true
            }
        }
        if (wasSingleRow) {
            trailTableCommittedRendered.add(trailTableMidBorder)
        }
        val vBar = theme.tableBorder("│")
        formatTableRowPadded(styled, trailTableColWidths, colCount, vBar, width, pad, bgFn, trailTableCommittedRendered)
        return true
    }

    private fun renderActiveTableRow(
        rawLine: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String>? {
        val cells = splitTableRow(rawLine)
        val colCount = trailTableColCount
        if (cells.size > colCount) return null
        val styled = List(colCount) { c -> renderInline(cells.getOrElse(c) { "" }) }
        var natChanged = false
        for (c in 0 until colCount) {
            val w = visibleWidth(styled[c]).coerceAtLeast(1)
            if (w > trailTableNaturalWidths[c]) {
                natChanged = true
                break
            }
        }
        if (natChanged) {
            val tmpNat = trailTableNaturalWidths.copyOf()
            for (c in 0 until colCount) {
                val w = visibleWidth(styled[c]).coerceAtLeast(1)
                if (w > tmpNat[c]) tmpNat[c] = w
            }
            val avail = (innerW - (colCount * 3 + 1)).coerceAtLeast(colCount)
            val tmpColWidths = fitTableColumnWidths(tmpNat, avail)
            if (!tmpColWidths.contentEquals(trailTableColWidths)) {
                return null
            }
        }
        val active = ArrayList<String>(2)
        if (trailTableStyledRows.size == 1) {
            active.add(trailTableMidBorder)
        }
        val vBar = theme.tableBorder("│")
        formatTableRowPadded(styled, trailTableColWidths, colCount, vBar, width, pad, bgFn, active)
        return active
    }

    /**
     * Strictly O(delta) zero-copy advance for an active trailing pipe table inside [normalizedTail].
     * Appends new rows in O(1) when column widths remain stable and only re-wraps committed rows
     * on the O(log N) frames where a column's natural width expands.
     */
    private fun tryAdvanceOpenTableInTail(
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
    ): List<String>? {
        val len = normalizedTail.length
        if (trailTableCommittedLen <= 0 || trailTableCommittedLen > len || trailTableColCount <= 0) {
            trailTableOpen = false
            return null
        }

        var pos = trailTableCommittedLen
        var newCommittedEnd = trailTableCommittedLen
        var trailingActiveLines: List<String>? = null

        while (pos < len) {
            val nl = indexOfChar(normalizedTail, '\n', pos)
            val lineEnd = if (nl < 0) len else nl
            var nonWs = pos
            while (nonWs < lineEnd && normalizedTail[nonWs].isWhitespace()) nonWs++
            if (nonWs == lineEnd) {
                if (nl < 0) {
                    trailTableCommittedLen = newCommittedEnd
                    return TrailingTableLinesView(trailTableCommittedRendered, trailTableCommittedRendered.size, null, trailTableBottomBorder)
                }
                trailTableCommittedLen = newCommittedEnd
                trailTableOpen = false
                return null
            }
            val rawLine = normalizedTail.substring(pos, lineEnd)
            if ('|' !in rawLine) {
                trailTableCommittedLen = newCommittedEnd
                trailTableOpen = false
                return null
            }
            if (nl >= 0) {
                if (!commitTableDataRow(rawLine, innerW, width, pad, bgFn)) {
                    clearTrailTableCache()
                    return null
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = renderActiveTableRow(rawLine, innerW, width, pad, bgFn)
                if (active == null) {
                    trailTableCommittedLen = newCommittedEnd
                    return null
                }
                trailingActiveLines = active
                break
            }
        }

        trailTableCommittedLen = newCommittedEnd
        return TrailingTableLinesView(
            committed = trailTableCommittedRendered,
            committedSize = trailTableCommittedRendered.size,
            active = trailingActiveLines,
            bottomBorder = trailTableBottomBorder,
        )
    }

    /**
     * Incremental row-cached renderer for a trailing pipe table block.
     */
    private fun tryRenderTrailingTableBlock(
        block: String,
        innerW: Int,
        width: Int,
        pad: String,
        bgFn: ((String) -> String)?,
        prefixVerified: Boolean,
        tailAligned: Boolean = false,
    ): List<String>? {
        val len = block.length
        if (len == 0) {
            clearTrailTableCache()
            return null
        }
        val nl0 = block.indexOf('\n')
        if (nl0 < 0) {
            clearTrailTableCache()
            return null
        }
        val headerLine = block.substring(0, nl0)
        val trimmedHeader = headerLine.trim()
        if (trimmedHeader.isEmpty() || '|' !in trimmedHeader ||
            extractOpeningFence(trimmedHeader, 0, trimmedHeader.length) != null ||
            isHrFast(trimmedHeader) || parseHeadingFast(trimmedHeader) != null ||
            trimmedHeader.startsWith(">") || parseUlLineFast(headerLine) != null ||
            parseOlLineFast(headerLine) != null
        ) {
            clearTrailTableCache()
            return null
        }
        val nl1 = block.indexOf('\n', nl0 + 1)
        val sepEnd = if (nl1 < 0) len else nl1
        val sepLine = block.substring(nl0 + 1, sepEnd)
        if (!isTableSeparator(sepLine)) {
            clearTrailTableCache()
            return null
        }

        if (trailFenceCommittedLen > 0 || trailFenceOpen || trailFenceTailAligned) clearTrailFenceCache()
        if (trailListCommittedLen > 0 || trailListOpen || trailListTailAligned) clearTrailListCache()
        if (trailQuoteCommittedLen > 0 || trailQuoteOpen || trailQuoteTailAligned) clearTrailQuoteCache()
        if (trailParaOpen || trailParaTailAligned || trailParaCommittedRendered.isNotEmpty()) clearTrailParaCache()

        // Exact finalized-table hit when splitTopLevelBlocksFrom trimmed the single trailing '\n'
        // immediately before a blank line that closed the table.
        if (
            prefixVerified &&
            trailTableTailAligned &&
            trailTableWidth == width &&
            trailTableBgFn === bgFn &&
            trailTableCommittedLen > 0 &&
            len == trailTableCommittedLen - 1 &&
            trailTableCommittedLen <= normalizedTail.length &&
            normalizedTail[trailTableCommittedLen - 1] == '\n'
        ) {
            trailTableOpen = false
            return TrailingTableLinesView(
                committed = ArrayList(trailTableCommittedRendered),
                committedSize = trailTableCommittedRendered.size,
                active = null,
                bottomBorder = trailTableBottomBorder,
            )
        }

        if (nl1 < 0) {
            // Separator row has not ended with '\n' yet; defer incremental caching until separator terminates.
            clearTrailTableCache()
            return null
        }

        val canExtend = trailTableWidth == width &&
            trailTableBgFn === bgFn &&
            trailTableCommittedLen > 0 &&
            trailTableColCount > 0 &&
            len >= trailTableCommittedLen &&
            (prefixVerified || (trailTableSourceBlock.length >= trailTableCommittedLen && block.regionMatches(0, trailTableSourceBlock, 0, trailTableCommittedLen)))

        if (!canExtend) {
            val headerCells = splitTableRow(headerLine)
            val colCount = headerCells.size
            if (colCount == 0 || innerW < colCount * 4 + 1) {
                clearTrailTableCache()
                return null
            }
            val styledHeader = List(colCount) { c -> theme.tableHeader(renderInline(headerCells[c])) }
            val natWidths = IntArray(colCount) { c -> visibleWidth(styledHeader[c]).coerceAtLeast(1) }
            trailTableWidth = width
            trailTableBgFn = bgFn
            trailTableColCount = colCount
            trailTableNaturalWidths = natWidths
            trailTableStyledRows = ArrayList<List<String>>(32).apply { add(styledHeader) }
            rebuildTableCommittedRendered(innerW, width, pad, bgFn)
            trailTableCommittedLen = nl1 + 1
            trailTableSourceBlock = block
            trailTableOpen = false
            trailTableTailAligned = false
        }

        var pos = trailTableCommittedLen
        var newCommittedEnd = trailTableCommittedLen
        var trailingActiveLines: List<String>? = null

        while (pos < len) {
            val nl = block.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            val rawLine = block.substring(pos, lineEnd)
            if ('|' !in rawLine || rawLine.trim().isEmpty()) {
                clearTrailTableCache()
                return null
            }
            if (nl >= 0) {
                if (!commitTableDataRow(rawLine, innerW, width, pad, bgFn)) {
                    clearTrailTableCache()
                    return null
                }
                newCommittedEnd = nl + 1
                pos = nl + 1
            } else {
                val active = renderActiveTableRow(rawLine, innerW, width, pad, bgFn)
                if (active == null) {
                    // Partial active row widened a column or added a column: keep committed state intact
                    // and fall back cleanly for this frame.
                    return null
                }
                trailingActiveLines = active
                break
            }
        }

        if (newCommittedEnd > trailTableCommittedLen) {
            trailTableCommittedLen = newCommittedEnd
            trailTableSourceBlock = block
        }
        trailTableOpen = tailAligned && trailTableCommittedLen > 0
        trailTableTailAligned = tailAligned && trailTableCommittedLen > 0

        return TrailingTableLinesView(
            committed = trailTableCommittedRendered,
            committedSize = trailTableCommittedRendered.size,
            active = trailingActiveLines,
            bottomBorder = trailTableBottomBorder,
        )
    }

    private fun renderSingleListItemLine(line: String, width: Int): List<String>? {
        val ulIndentAndBody = parseUlLineFast(line)
        if (ulIndentAndBody != null) {
            val indent = ulIndentAndBody.first.coerceAtMost(width / 3)
            val bodyStart = ulIndentAndBody.second
            val body = line.substring(bodyStart)
            val (bullet, content) = when {
                body.startsWith("[x] ", ignoreCase = true) -> "☑ " to body.substring(4)
                body.startsWith("[ ] ") -> "☐ " to body.substring(4)
                else -> "• " to body
            }
            val prefixW = indent + 2
            val wrapped = wrapTextWithAnsi(renderInline(content), (width - prefixW).coerceAtLeast(4))
            val out = ArrayList<String>(wrapped.size)
            wrapped.forEachIndexed { idx, wl ->
                val lead = if (idx == 0) " ".repeat(indent) + theme.listBullet(bullet) else " ".repeat(prefixW)
                out += lead + theme.defaultText(wl)
            }
            return out
        }
        val olParsed = parseOlLineFast(line)
        if (olParsed != null) {
            val indent = olParsed.indent.coerceAtMost(width / 3)
            val numStr = "${line.substring(olParsed.numStart, olParsed.numEnd)}. "
            val prefixW = indent + numStr.length
            val wrapped = wrapTextWithAnsi(renderInline(line.substring(olParsed.bodyStart)), (width - prefixW).coerceAtLeast(4))
            val out = ArrayList<String>(wrapped.size)
            wrapped.forEachIndexed { idx, wl ->
                val lead = if (idx == 0) " ".repeat(indent) + theme.listBullet(numStr) else " ".repeat(prefixW)
                out += lead + theme.defaultText(wl)
            }
            return out
        }
        return null
    }

    private class SplitBlocks(
        val blocks: List<String>,
        val starts: IntArray,
        val separatedFromPrev: BooleanArray,
    )

    /**
     * Splits normalized markdown starting from [startPos] into independent top-level blocks separated
     * by blank lines OR structural code-fence boundaries outside fenced code blocks, preserving
     * whether each block was preceded by a blank line so visual spacing stays 100% identical while
     * allowing lead-in text + tight fenced code blocks (`"Here is the fix:\n```kotlin\n..."`) to
     * hit the O(delta) streaming fence fast path.
     */
    private fun splitTopLevelBlocksFrom(normalized: String, startPos: Int): SplitBlocks {
        if (startPos >= normalized.length) return SplitBlocks(emptyList(), IntArray(0), BooleanArray(0))
        val blocks = mutableListOf<String>()
        val starts = mutableListOf<Int>()
        val seps = mutableListOf<Boolean>()
        var openFence: String? = null
        var blockStart = -1
        var blockEnd = -1
        var blockSep = false
        var sawBlank = false
        var justClosedFence = false

        var pos = startPos
        val len = normalized.length
        while (pos <= len) {
            val nl = normalized.indexOf('\n', pos)
            val lineEnd = if (nl < 0) len else nl
            var trimStart = pos
            while (trimStart < lineEnd && normalized[trimStart].isWhitespace()) trimStart++
            var trimEnd = lineEnd
            while (trimEnd > trimStart && normalized[trimEnd - 1].isWhitespace()) trimEnd--
            val isBlank = trimStart == trimEnd

            if (openFence != null) {
                blockEnd = lineEnd
                if (!isBlank && isClosingFenceLine(normalized, trimStart, trimEnd, openFence)) {
                    openFence = null
                    justClosedFence = true
                }
            } else if (isBlank) {
                if (blockStart >= 0) {
                    blocks += normalized.substring(blockStart, blockEnd)
                    starts += blockStart
                    seps += blockSep
                    blockStart = -1
                    blockEnd = -1
                }
                sawBlank = true
                justClosedFence = false
            } else {
                val detected = extractOpeningFence(normalized, trimStart, trimEnd)
                if (blockStart >= 0 && (detected != null || justClosedFence)) {
                    // Tight transition into or out of a fenced code block without a blank line:
                    // split into a separate streaming block with separatedFromPrev = false.
                    blocks += normalized.substring(blockStart, blockEnd)
                    starts += blockStart
                    seps += blockSep
                    blockStart = pos
                    blockEnd = lineEnd
                    blockSep = false
                } else {
                    if (blockStart < 0) {
                        blockStart = pos
                        blockSep = sawBlank
                    }
                    blockEnd = lineEnd
                }
                sawBlank = false
                justClosedFence = false
                if (detected != null) {
                    openFence = detected
                }
            }

            if (nl < 0) break
            pos = nl + 1
        }
        if (blockStart >= 0) {
            blocks += normalized.substring(blockStart, blockEnd)
            starts += blockStart
            seps += blockSep
        }
        return SplitBlocks(blocks, IntArray(starts.size) { starts[it] }, BooleanArray(seps.size) { seps[it] })
    }

    private fun renderMarkdownBlocks(markdown: String, width: Int): List<String> {
        val rawLines = markdown.split('\n')
        val out = mutableListOf<String>()
        var i = 0

        while (i < rawLines.size) {
            val line = rawLines[i]
            val trimmed = line.trim()

            // Blank line
            if (trimmed.isEmpty()) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                i++
                continue
            }

            // Fenced code block (``` or ~~~ with CommonMark fence length >= 3)
            val openFence = extractOpeningFence(trimmed, 0, trimmed.length)
            if (openFence != null) {
                val lang = trimmed.substring(openFence.length).trim()
                val prefixW = theme.codeBlockLinePrefix?.let { visibleWidth(it()) } ?: 2
                val codeWrapW = (width - prefixW - if (theme.codeBlockLineBg != null) 2 else 0).coerceAtLeast(4)
                out += renderCodeBlockHeader(lang, width)
                i++
                while (i < rawLines.size) {
                    val codeLine = rawLines[i]
                    if (isClosingFenceLine(codeLine, 0, codeLine.length, openFence)) {
                        i++
                        break
                    }
                    val highlighted = theme.highlightCodeLine?.invoke(codeLine, lang)
                    val wrapped = wrapCodeLineFast(codeLine, highlighted, codeWrapW)
                    for (wl in wrapped) {
                        val styled = if (highlighted != null) wl else theme.codeBlock(wl)
                        out += formatCodeBlockLine(styled, width)
                    }
                    i++
                }
                out += renderCodeBlockFooter(width)
                continue
            }

            // Horizontal rule
            if (isHrFast(trimmed)) {
                out += theme.hr("─".repeat(width))
                i++
                continue
            }

            // ATX Heading
            val headingInfo = parseHeadingFast(trimmed)
            if (headingInfo != null) {
                val level = headingInfo.first
                val title = renderInline(trimmed.substring(headingInfo.second).trim())
                for (wl in wrapTextWithAnsi(title, width)) {
                    out += theme.heading(level, wl)
                }
                i++
                continue
            }

            // Pipe table (header row + separator row `|---|---|`)
            if ('|' in trimmed && i + 1 < rawLines.size && isTableSeparator(rawLines[i + 1])) {
                val tableRows = mutableListOf<List<String>>()
                tableRows += splitTableRow(rawLines[i])
                i += 2 // skip header + separator
                while (i < rawLines.size && '|' in rawLines[i] && rawLines[i].trim().isNotEmpty()) {
                    tableRows += splitTableRow(rawLines[i])
                    i++
                }
                out.addAll(renderTable(tableRows, width))
                continue
            }

            // Blockquote
            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (i < rawLines.size && rawLines[i].trimStart().startsWith(">")) {
                    quoteLines += rawLines[i].trimStart().removePrefix(">").removePrefix(" ")
                    i++
                }
                val bar = theme.quoteBorder("│ ")
                val inner = renderInline(quoteLines.joinToString("\n"))
                for (wl in wrapTextWithAnsi(inner, (width - 2).coerceAtLeast(4))) {
                    out += bar + theme.quote(wl)
                }
                continue
            }

            // Unordered / task list item
            val ulParsed = parseUlLineFast(line)
            if (ulParsed != null) {
                val indent = ulParsed.first.coerceAtMost(width / 3)
                val body = line.substring(ulParsed.second)
                val (bullet, content) = when {
                    body.startsWith("[x] ", ignoreCase = true) -> "☑ " to body.substring(4)
                    body.startsWith("[ ] ") -> "☐ " to body.substring(4)
                    else -> "• " to body
                }
                val prefixW = indent + 2
                val wrapped = wrapTextWithAnsi(renderInline(content), (width - prefixW).coerceAtLeast(4))
                wrapped.forEachIndexed { idx, wl ->
                    val lead = if (idx == 0) " ".repeat(indent) + theme.listBullet(bullet) else " ".repeat(prefixW)
                    out += lead + theme.defaultText(wl)
                }
                i++
                continue
            }

            // Ordered list item
            val olParsed = parseOlLineFast(line)
            if (olParsed != null) {
                val indent = olParsed.indent.coerceAtMost(width / 3)
                val numStr = "${line.substring(olParsed.numStart, olParsed.numEnd)}. "
                val prefixW = indent + numStr.length
                val wrapped = wrapTextWithAnsi(renderInline(line.substring(olParsed.bodyStart)), (width - prefixW).coerceAtLeast(4))
                wrapped.forEachIndexed { idx, wl ->
                    val lead = if (idx == 0) " ".repeat(indent) + theme.listBullet(numStr) else " ".repeat(prefixW)
                    out += lead + theme.defaultText(wl)
                }
                i++
                continue
            }

            // Regular paragraph line(s)
            val para = StringBuilder(line)
            i++
            while (i < rawLines.size) {
                val next = rawLines[i]
                val nt = next.trim()
                if (nt.isEmpty() || parseHeadingFast(nt) != null || nt.startsWith("```") || nt.startsWith("~~~") ||
                    nt.startsWith(">") || isParaUlFast(nt) || isParaOlFast(nt) ||
                    isHrFast(nt) || ('|' in nt && i + 1 < rawLines.size && isTableSeparator(rawLines[i + 1]))
                ) {
                    break
                }
                para.append(' ').append(nt)
                i++
            }
            for (wl in wrapTextWithAnsi(renderInline(para.toString()), width)) {
                out += theme.defaultText(wl)
            }
        }

        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out
    }

    private fun isTableSeparator(line: String): Boolean {
        val cells = splitTableRow(line)
        return cells.isNotEmpty() && cells.all(::isTableSepCellFast)
    }

    private fun splitTableRow(line: String): List<String> {
        val trimmed = line.trim()
        val start = if (trimmed.startsWith("|")) 1 else 0
        var trailingPipeEscaped = false
        if (trimmed.length > start && trimmed.endsWith("|")) {
            var bs = 0
            var k = trimmed.length - 2
            while (k >= start && trimmed[k] == '\\') {
                bs++
                k--
            }
            trailingPipeEscaped = (bs and 1) == 1
        }
        val end = if (trimmed.length > start && trimmed.endsWith("|") && !trailingPipeEscaped) {
            trimmed.length - 1
        } else {
            trimmed.length
        }
        val cells = ArrayList<String>(4)
        val cur = StringBuilder()
        var codeTickLen = 0
        var i = start
        while (i < end) {
            val c = trimmed[i]
            if (c == '\\' && codeTickLen == 0 && i + 1 < end && trimmed[i + 1] == '|') {
                cur.append('|')
                i += 2
                continue
            }
            if (c == '`') {
                var ticks = 0
                while (i + ticks < end && trimmed[i + ticks] == '`') ticks++
                cur.append(trimmed, i, i + ticks)
                if (codeTickLen == 0) {
                    codeTickLen = ticks
                } else if (ticks == codeTickLen) {
                    codeTickLen = 0
                }
                i += ticks
                continue
            }
            if (c == '|' && codeTickLen == 0) {
                cells.add(cur.toString().trim())
                cur.clear()
                i++
                continue
            }
            cur.append(c)
            i++
        }
        cells.add(cur.toString().trim())
        return cells
    }

    private fun renderTable(rows: List<List<String>>, width: Int): List<String> {
        val colCount = rows.maxOfOrNull { it.size } ?: return emptyList()
        if (colCount == 0) return emptyList()

        val styledRows = rows.mapIndexed { rIdx, r ->
            List(colCount) { c ->
                val raw = r.getOrElse(c) { "" }
                val inline = renderInline(raw)
                if (rIdx == 0) theme.tableHeader(inline) else inline
            }
        }
        val overhead = colCount * 3 + 1
        // Compact stacked key-value fallback when terminal is too narrow to render bordered columns cleanly
        if (width < colCount * 4 + 1) {
            val out = mutableListOf<String>()
            val headers = styledRows.first()
            for (rIdx in 1 until styledRows.size) {
                if (rIdx > 1) out += theme.tableBorder("─".repeat(width.coerceAtLeast(1)))
                val row = styledRows[rIdx]
                for (c in 0 until colCount) {
                    val entry = "${headers[c]}$SEGMENT_RESET: ${row[c]}"
                    out.addAll(wrapTextWithAnsi(entry, width.coerceAtLeast(4)))
                }
            }
            if (styledRows.size == 1) {
                out.addAll(wrapTextWithAnsi(headers.joinToString(" | "), width.coerceAtLeast(4)))
            }
            return out
        }

        val avail = (width - overhead).coerceAtLeast(colCount)
        val naturalWidths = IntArray(colCount) { c ->
            styledRows.maxOf { visibleWidth(it[c]) }.coerceAtLeast(1)
        }
        val colWidths = fitTableColumnWidths(naturalWidths, avail)

        fun border(left: String, mid: String, right: String): String =
            theme.tableBorder(left + colWidths.joinToString(mid) { "─".repeat(it + 2) } + right)

        val vBar = theme.tableBorder("│")
        val out = mutableListOf<String>()
        out += border("┌", "┬", "┐")
        styledRows.forEachIndexed { rIdx, row ->
            val wrappedCols = row.mapIndexed { c, cell -> wrapTextWithAnsi(cell, colWidths[c]) }
            val rowHeight = wrappedCols.maxOfOrNull { it.size } ?: 1
            for (h in 0 until rowHeight) {
                val sb = StringBuilder(vBar)
                for (c in 0 until colCount) {
                    val cellLine = wrappedCols[c].getOrElse(h) { "" }
                    val fitted = truncateToWidth(cellLine, colWidths[c], pad = true)
                    sb.append(' ').append(fitted).append(SEGMENT_RESET).append(' ').append(vBar)
                }
                out += sb.toString()
            }
            if (rIdx == 0 && styledRows.size > 1) {
                out += border("├", "┼", "┤")
            }
        }
        out += border("└", "┴", "┘")
        return out
    }

    /**
     * Distributes [avail] columns across table columns so `sum(result) <= avail` strictly holds,
     * preserving narrow columns first and shrinking wider columns proportionally without overflow.
     */
    private fun fitTableColumnWidths(naturalWidths: IntArray, avail: Int): IntArray {
        val n = naturalWidths.size
        val totalNat = naturalWidths.sum()
        if (totalNat <= avail) return naturalWidths.copyOf()

        val minCol = minOf(3, (avail / n).coerceAtLeast(1))
        val out = IntArray(n) { c ->
            ((naturalWidths[c].toLong() * avail) / totalNat).toInt().coerceAtLeast(minCol)
        }
        var sum = out.sum()
        while (sum > avail) {
            var widestIdx = -1
            var widest = minCol
            for (c in 0 until n) {
                if (out[c] > widest) {
                    widest = out[c]
                    widestIdx = c
                }
            }
            if (widestIdx < 0) {
                // Fallback if minCol itself exceeded avail
                var maxIdx = 0
                for (c in 1 until n) if (out[c] > out[maxIdx]) maxIdx = c
                if (out[maxIdx] <= 1) break
                out[maxIdx]--
            } else {
                out[widestIdx]--
            }
            sum--
        }
        while (sum < avail) {
            var bestIdx = -1
            var bestDeficit = 0
            for (c in 0 until n) {
                val deficit = naturalWidths[c] - out[c]
                if (deficit > bestDeficit) {
                    bestDeficit = deficit
                    bestIdx = c
                }
            }
            if (bestIdx < 0) break
            out[bestIdx]++
            sum++
        }
        return out
    }

    private fun renderInline(input: String): String {
        var hasInlineSyntax = false
        for (idx in input.indices) {
            val ch = input[idx]
            if (ch == '`' || ch == '[' || ch == '*' || ch == '~') {
                hasInlineSyntax = true
                break
            }
        }
        if (!hasInlineSyntax) return input

        val sb = StringBuilder(input.length)
        var noMoreBacktick = false
        var cachedCloseBracket = -2
        var cachedCloseParen = -2
        var noMoreBold = false
        var noMoreStrike = false
        var noMoreItalic = false
        var i = 0
        while (i < input.length) {
            when {
                // Inline code `...`
                input[i] == '`' -> {
                    val close = if (noMoreBacktick) -1 else input.indexOf('`', i + 1)
                    if (close > i) {
                        sb.append(theme.codeInline(input.substring(i + 1, close)))
                        i = close + 1
                    } else {
                        noMoreBacktick = true
                        sb.append('`')
                        i++
                    }
                }
                // Link [text](url) — strictly O(N) via monotonic cached bracket/paren lookahead
                input[i] == '[' -> {
                    if (cachedCloseBracket != -1) {
                        if (cachedCloseBracket <= i) {
                            cachedCloseBracket = input.indexOf(']', i + 1)
                        }
                        val closeBracket = cachedCloseBracket
                        if (closeBracket > i &&
                            closeBracket + 1 < input.length &&
                            input[closeBracket + 1] == '(' &&
                            cachedCloseParen != -1
                        ) {
                            if (cachedCloseParen <= closeBracket + 1) {
                                cachedCloseParen = input.indexOf(')', closeBracket + 2)
                            }
                            val closeParen = cachedCloseParen
                            if (closeParen > closeBracket + 1) {
                                val label = input.substring(i + 1, closeBracket)
                                val url = input.substring(closeBracket + 2, closeParen)
                                val styledLabel = if ('[' !in label) renderInline(label) else label
                                sb.append(theme.link(styledLabel, url))
                                i = closeParen + 1
                                continue
                            }
                        }
                    }
                    sb.append('[')
                    i++
                }
                // Bold **...**
                input.startsWith("**", i) -> {
                    val close = if (noMoreBold) -1 else input.indexOf("**", i + 2)
                    if (close > i + 1) {
                        sb.append(AnsiColors.bold(renderInline(input.substring(i + 2, close))))
                        i = close + 2
                    } else {
                        noMoreBold = true
                        sb.append("**")
                        i += 2
                    }
                }
                // Strikethrough ~~...~~
                input.startsWith("~~", i) -> {
                    val close = if (noMoreStrike) -1 else input.indexOf("~~", i + 2)
                    if (close > i + 1) {
                        sb.append(AnsiColors.strikethrough(renderInline(input.substring(i + 2, close))))
                        i = close + 2
                    } else {
                        noMoreStrike = true
                        sb.append("~~")
                        i += 2
                    }
                }
                // Italic *...* (must not open/close on whitespace, and must skip nested **bold** pairs)
                input[i] == '*' &&
                    (i == 0 || input[i - 1] != '*') &&
                    i + 1 < input.length &&
                    !input[i + 1].isWhitespace() -> {
                    val close = if (noMoreItalic) -1 else findClosingSingleStar(input, i + 1)
                    if (close > i + 1) {
                        sb.append(AnsiColors.italic(renderInline(input.substring(i + 1, close))))
                        i = close + 1
                    } else {
                        noMoreItalic = true
                        sb.append('*')
                        i++
                    }
                }
                else -> {
                    sb.append(input[i])
                    i++
                }
            }
        }
        return sb.toString()
    }

    private fun findClosingSingleStar(input: String, from: Int): Int {
        var j = from
        val len = input.length
        while (j < len) {
            if (input[j] == '*') {
                if (j + 1 < len && input[j + 1] == '*') {
                    j += 2
                    continue
                }
                if (!input[j - 1].isWhitespace()) {
                    return j
                }
            }
            j++
        }
        return -1
    }

    private class OlParsed(val indent: Int, val numStart: Int, val numEnd: Int, val bodyStart: Int)

    private fun isHrFast(trimmed: String): Boolean {
        val len = trimmed.length
        if (len < 3) return false
        val ch = trimmed[0]
        if (ch != '-' && ch != '*' && ch != '_') return false
        for (i in 1 until len) {
            if (trimmed[i] != ch) return false
        }
        return true
    }

    private fun parseHeadingFast(trimmed: String): Pair<Int, Int>? {
        val len = trimmed.length
        if (len < 3 || trimmed[0] != '#') return null
        var hashes = 0
        while (hashes < len && hashes < 6 && trimmed[hashes] == '#') hashes++
        if (hashes >= len || !trimmed[hashes].isWhitespace()) return null
        var bodyStart = hashes
        while (bodyStart < len && trimmed[bodyStart].isWhitespace()) bodyStart++
        if (bodyStart >= len) return null
        return hashes to bodyStart
    }

    private fun parseUlLineFast(line: String): Pair<Int, Int>? {
        val len = line.length
        var i = 0
        while (i < len && line[i].isWhitespace()) i++
        val indent = i
        if (i >= len) return null
        val c = line[i]
        if (c != '-' && c != '*' && c != '+') return null
        i++
        val wsStart = i
        while (i < len && line[i].isWhitespace()) i++
        if (i == wsStart) return null
        return indent to i
    }

    private fun parseOlLineFast(line: String): OlParsed? {
        val len = line.length
        var i = 0
        while (i < len && line[i].isWhitespace()) i++
        val indent = i
        val numStart = i
        while (i < len && line[i] in '0'..'9') i++
        if (i == numStart || i >= len || line[i] != '.') return null
        val numEnd = i
        i++
        val wsStart = i
        while (i < len && line[i].isWhitespace()) i++
        if (i == wsStart) return null
        return OlParsed(indent, numStart, numEnd, i)
    }

    private fun isParaUlFast(trimmed: String): Boolean {
        val len = trimmed.length
        if (len < 2) return false
        val c = trimmed[0]
        return (c == '-' || c == '*' || c == '+') && trimmed[1].isWhitespace()
    }

    private fun isParaOlFast(trimmed: String): Boolean {
        val len = trimmed.length
        var i = 0
        while (i < len && trimmed[i] in '0'..'9') i++
        return i > 0 && i + 1 < len && trimmed[i] == '.' && trimmed[i + 1].isWhitespace()
    }

    private fun isTableSepCellFast(cell: String): Boolean {
        val len = cell.length
        if (len < 3) return false
        var start = 0
        var end = len
        if (cell[start] == ':') start++
        if (end > start && cell[end - 1] == ':') end--
        if (end - start < 3) return false
        for (i in start until end) {
            if (cell[i] != '-') return false
        }
        return true
    }
}

private class TrailingFenceLinesView(
    private val committed: ArrayList<String>,
    private val committedSize: Int,
    private val active: List<String>?,
    private val hasTrailingBlank: Boolean,
    private val blankCodeLine: String,
    private val closingLine: String,
) : AbstractList<String>() {
    private val activeSize: Int = active?.size ?: if (hasTrailingBlank) 1 else 0
    override val size: Int = committedSize + activeSize + 1

    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return when {
            index < committedSize -> committed[index]
            index < committedSize + activeSize -> {
                val act = active
                if (act != null) act[index - committedSize] else blankCodeLine
            }
            else -> closingLine
        }
    }
}

private class TrailingListLinesView(
    private val committed: ArrayList<String>,
    private val committedSize: Int,
    private val active: List<String>?,
) : AbstractList<String>() {
    private val activeSize: Int = active?.size ?: 0
    override val size: Int = committedSize + activeSize

    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return if (index < committedSize) committed[index] else active!![index - committedSize]
    }
}

private class TrailingTableLinesView(
    private val committed: ArrayList<String>,
    private val committedSize: Int,
    private val active: List<String>?,
    private val bottomBorder: String,
) : AbstractList<String>() {
    private val activeSize: Int = active?.size ?: 0
    override val size: Int = committedSize + activeSize + 1

    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return when {
            index < committedSize -> committed[index]
            index < committedSize + activeSize -> active!![index - committedSize]
            else -> bottomBorder
        }
    }
}

/**
 * Append-only growable chunked prefix storage offering O(1)-amortized block commit and O(1)
 * immutable-length snapshot creation without copying historical chunk arrays on every block close.
 */
private class GrowingChunkedPrefix(initialCapacity: Int = 8) {
    private var chunks: Array<List<String>?> = arrayOfNulls(initialCapacity.coerceAtLeast(4))
    private var offsets: IntArray = IntArray(initialCapacity.coerceAtLeast(4))
    private var chunkCount: Int = 0
    private var totalLines: Int = 0

    fun add(chunk: List<String>) {
        if (chunk.isEmpty()) return
        if (chunkCount == chunks.size) {
            val nextCap = chunks.size * 2
            chunks = chunks.copyOf(nextCap)
            offsets = offsets.copyOf(nextCap)
        }
        chunks[chunkCount] = chunk
        offsets[chunkCount] = totalLines
        chunkCount++
        totalLines += chunk.size
    }

    fun snapshot(): List<String> {
        if (totalLines == 0 || chunkCount == 0) return emptyList()
        return ChunkedPrefixView(chunks, offsets, chunkCount, totalLines)
    }
}

private class ChunkedPrefixView(
    private val chunks: Array<List<String>?>,
    private val offsets: IntArray,
    private val chunkCount: Int,
    override val size: Int,
) : AbstractList<String>() {
    private var hintIdx: Int = 0

    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        val cCount = chunkCount
        var idx = hintIdx
        if (idx in 0 until cCount) {
            val start = offsets[idx]
            val chunk = chunks[idx]!!
            val local = index - start
            if (local >= 0 && local < chunk.size) return chunk[local]
            if (idx + 1 < cCount) {
                val nextChunk = chunks[idx + 1]!!
                val nextLocal = index - offsets[idx + 1]
                if (nextLocal >= 0 && nextLocal < nextChunk.size) {
                    hintIdx = idx + 1
                    return nextChunk[nextLocal]
                }
            }
        }
        var lo = 0
        var hi = cCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val start = offsets[mid]
            val chunk = chunks[mid]!!
            if (index < start) {
                hi = mid - 1
            } else if (index >= start + chunk.size) {
                lo = mid + 1
            } else {
                hintIdx = mid
                return chunk[index - start]
            }
        }
        throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
    }
}

private class CompositeMarkdownLines(
    private val prefix: List<String>,
    private val hasSeparator: Boolean,
    private val separator: String,
    private val tail: List<String>,
    private val bottomPad: Int,
) : AbstractList<String>() {
    private val sepOffset: Int = prefix.size
    private val tailOffset: Int = sepOffset + if (hasSeparator) 1 else 0
    private val bottomOffset: Int = tailOffset + tail.size
    override val size: Int = bottomOffset + bottomPad

    override fun get(index: Int): String {
        if (index < 0 || index >= size) throw IndexOutOfBoundsException("Index $index out of bounds for length $size")
        return when {
            index < sepOffset -> prefix[index]
            hasSeparator && index == sepOffset -> separator
            index < bottomOffset -> tail[index - tailOffset]
            else -> separator
        }
    }
}
