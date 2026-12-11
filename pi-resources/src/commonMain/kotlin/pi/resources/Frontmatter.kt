package pi.resources

/** Typed value parsed from YAML frontmatter blocks. */
sealed interface FrontmatterValue {
    data class Text(val value: String) : FrontmatterValue
    data class Bool(val value: Boolean) : FrontmatterValue
    data class Num(val value: Double, val raw: String) : FrontmatterValue
    data object Null : FrontmatterValue
    data class Sequence(val items: List<FrontmatterValue>) : FrontmatterValue
    data class Mapping(val entries: Map<String, FrontmatterValue>) : FrontmatterValue
}

/** Parsed YAML frontmatter attributes and normalized Markdown body. */
data class FrontmatterDocument(
    val attributes: Map<String, FrontmatterValue>,
    val body: String,
    val hasFrontmatter: Boolean,
) {
    fun string(key: String): String? = (attributes[key] as? FrontmatterValue.Text)?.value

    fun boolean(key: String): Boolean? = (attributes[key] as? FrontmatterValue.Bool)?.value

    fun sequence(key: String): List<FrontmatterValue>? = (attributes[key] as? FrontmatterValue.Sequence)?.items

    fun mapping(key: String): Map<String, FrontmatterValue>? = (attributes[key] as? FrontmatterValue.Mapping)?.entries
}

/** Syntax failure raised when YAML frontmatter cannot be parsed cleanly. */
class FrontmatterParseException(
    val line: Int,
    val column: Int,
    message: String,
) : Exception("Invalid YAML frontmatter at line $line, column $column: $message")

/** Parses optional leading `---` YAML frontmatter and returns typed attributes plus body text. */
fun parseFrontmatter(content: String): FrontmatterDocument {
    val extracted = extractFrontmatter(content)
    val yaml = extracted.yamlString
        ?: return FrontmatterDocument(
            attributes = emptyMap(),
            body = extracted.body,
            hasFrontmatter = false,
        )
    val attributes = FrontmatterYamlParser(yaml).parseRootMapping()
    return FrontmatterDocument(
        attributes = attributes,
        body = extracted.body,
        hasFrontmatter = true,
    )
}

/** Strips optional leading `---` YAML frontmatter and returns the Markdown body. */
fun stripFrontmatter(content: String): String = parseFrontmatter(content).body

private data class ExtractedFrontmatter(
    val yamlString: String?,
    val body: String,
)

private fun extractFrontmatter(content: String): ExtractedFrontmatter {
    val normalized = stripUtf8Bom(content).replace("\r\n", "\n").replace("\r", "\n")
    val firstNewline = normalized.indexOf('\n')
    if (firstNewline < 0) {
        return ExtractedFrontmatter(yamlString = null, body = normalized)
    }
    val openingLine = normalized.substring(0, firstNewline)
    if (openingLine.trimEnd(' ', '\t') != "---") {
        return ExtractedFrontmatter(yamlString = null, body = normalized)
    }

    var cursor = firstNewline + 1
    while (cursor <= normalized.length) {
        val nextNewline = normalized.indexOf('\n', cursor)
        val lineEnd = if (nextNewline >= 0) nextNewline else normalized.length
        val line = normalized.substring(cursor, lineEnd)
        if (line.trimEnd(' ', '\t') == "---") {
            val yamlString = if (cursor > firstNewline + 1) {
                normalized.substring(firstNewline + 1, cursor - 1)
            } else {
                ""
            }
            val afterFence = if (lineEnd < normalized.length) normalized.substring(lineEnd + 1) else ""
            return ExtractedFrontmatter(yamlString = yamlString, body = afterFence.trim())
        }
        if (nextNewline < 0) break
        cursor = nextNewline + 1
    }

    return ExtractedFrontmatter(yamlString = null, body = normalized)
}

private class FrontmatterYamlParser(rawYaml: String) {
    private val lines: List<String> = if (rawYaml.isEmpty()) emptyList() else rawYaml.split('\n')
    private var lineIndex: Int = 0

    fun parseRootMapping(): Map<String, FrontmatterValue> {
        skipBlankAndCommentLines()
        if (lineIndex >= lines.size) {
            return emptyMap()
        }
        val firstLine = lines[lineIndex]
        val firstIndent = measureIndent(lineIndex, firstLine)
        if (isSequenceItemStart(firstLine, firstIndent)) {
            throw FrontmatterParseException(lineIndex + 1, firstIndent + 1, "expected a YAML mapping at root")
        }
        return parseMappingBlock(firstIndent)
    }

    private fun parseMappingBlock(expectedIndent: Int): Map<String, FrontmatterValue> {
        val result = linkedMapOf<String, FrontmatterValue>()
        while (true) {
            skipBlankAndCommentLines()
            if (lineIndex >= lines.size) break
            val line = lines[lineIndex]
            val indent = measureIndent(lineIndex, line)
            if (indent < expectedIndent) break
            if (indent > expectedIndent) {
                throw FrontmatterParseException(lineIndex + 1, indent + 1, "unexpected indentation")
            }
            if (isSequenceItemStart(line, indent)) break

            val (key, colonIndex) = parseMappingKey(lineIndex, line, indent)
            val afterColonIndex = skipHorizontalSpaces(line, colonIndex + 1)
            val currentLineNumber = lineIndex + 1
            lineIndex++

            val value = if (afterColonIndex >= line.length || isInlineCommentStart(line, colonIndex + 1, afterColonIndex)) {
                parseNestedValueAfterEmptyScalar(expectedIndent)
            } else {
                parseInlineOrMultilineValue(
                    line = line,
                    lineNumber = currentLineNumber,
                    startCol = afterColonIndex,
                    parentIndent = expectedIndent,
                )
            }
            result[key] = value
        }
        return result
    }

    private fun parseSequenceBlock(expectedIndent: Int): List<FrontmatterValue> {
        val items = mutableListOf<FrontmatterValue>()
        while (true) {
            skipBlankAndCommentLines()
            if (lineIndex >= lines.size) break
            val line = lines[lineIndex]
            val indent = measureIndent(lineIndex, line)
            if (indent < expectedIndent) break
            if (indent > expectedIndent) {
                throw FrontmatterParseException(lineIndex + 1, indent + 1, "unexpected indentation in sequence")
            }
            if (!isSequenceItemStart(line, indent)) break

            val itemLineNumber = lineIndex + 1
            val afterDash = skipHorizontalSpaces(line, indent + 1)
            lineIndex++

            if (afterDash >= line.length || line[afterDash] == '#') {
                items += parseNestedValueAfterEmptyScalar(indent)
            } else {
                items += parseInlineOrMultilineValue(
                    line = line,
                    lineNumber = itemLineNumber,
                    startCol = afterDash,
                    parentIndent = indent,
                )
            }
        }
        return items
    }

    private fun parseNestedValueAfterEmptyScalar(parentIndent: Int): FrontmatterValue {
        val nextIdx = peekNextContentLineIndex()
        if (nextIdx < 0) return FrontmatterValue.Null
        val nextLine = lines[nextIdx]
        val nextIndent = measureIndent(nextIdx, nextLine)
        if (nextIndent == parentIndent && isSequenceItemStart(nextLine, nextIndent)) {
            lineIndex = nextIdx
            return FrontmatterValue.Sequence(parseSequenceBlock(nextIndent))
        }
        if (nextIndent <= parentIndent) {
            return FrontmatterValue.Null
        }
        lineIndex = nextIdx
        return if (isSequenceItemStart(nextLine, nextIndent)) {
            FrontmatterValue.Sequence(parseSequenceBlock(nextIndent))
        } else {
            FrontmatterValue.Mapping(parseMappingBlock(nextIndent))
        }
    }

    private fun parseInlineOrMultilineValue(
        line: String,
        lineNumber: Int,
        startCol: Int,
        parentIndent: Int,
    ): FrontmatterValue {
        val ch = line[startCol]
        return when (ch) {
            '|', '>' -> parseBlockScalar(line, lineNumber, startCol, parentIndent)
            '"' -> parseDoubleQuotedScalar(line, lineNumber, startCol)
            '\'' -> parseSingleQuotedScalar(line, lineNumber, startCol)
            '[', '{' -> parseFlowCollection(line, lineNumber, startCol)
            '*', '&', '!', '@', '`', '?' -> {
                throw FrontmatterParseException(
                    lineNumber,
                    startCol + 1,
                    "unexpected YAML indicator '$ch' in plain scalar",
                )
            }
            else -> parsePlainScalar(line, lineNumber, startCol, parentIndent)
        }
    }

    private fun parseBlockScalar(
        headerLine: String,
        headerLineNumber: Int,
        indicatorCol: Int,
        parentIndent: Int,
    ): FrontmatterValue.Text {
        val folded = headerLine[indicatorCol] == '>'
        var cursor = indicatorCol + 1
        var chomp: BlockChomp = BlockChomp.CLIP
        var explicitIndent: Int? = null

        while (cursor < headerLine.length) {
            val c = headerLine[cursor]
            when {
                c == '-' && chomp == BlockChomp.CLIP -> {
                    chomp = BlockChomp.STRIP
                    cursor++
                }
                c == '+' && chomp == BlockChomp.CLIP -> {
                    chomp = BlockChomp.KEEP
                    cursor++
                }
                c in '1'..'9' && explicitIndent == null -> {
                    explicitIndent = c - '0'
                    cursor++
                }
                c == ' ' || c == '\t' -> {
                    val afterWs = skipHorizontalSpaces(headerLine, cursor)
                    if (afterWs < headerLine.length && headerLine[afterWs] != '#') {
                        throw FrontmatterParseException(
                            headerLineNumber,
                            afterWs + 1,
                            "unexpected content after block scalar header",
                        )
                    }
                    break
                }
                c == '#' -> break
                else -> {
                    throw FrontmatterParseException(
                        headerLineNumber,
                        cursor + 1,
                        "invalid block scalar header indicator '$c'",
                    )
                }
            }
        }

        val rawBlockLines = mutableListOf<String>()
        var blockIndent = explicitIndent?.let { parentIndent + it }
        var leadingEmptyCount = 0
        var sawContent = false

        while (lineIndex < lines.size) {
            val current = lines[lineIndex]
            if (current.isEmpty() || current.all { it == ' ' }) {
                if (blockIndent != null) {
                    val trimmed = if (current.length > blockIndent) current.substring(blockIndent) else ""
                    rawBlockLines += trimmed
                } else {
                    leadingEmptyCount++
                }
                lineIndex++
                continue
            }

            val indent = measureIndent(lineIndex, current)
            if (blockIndent == null) {
                if (indent <= parentIndent) break
                blockIndent = indent
                repeat(leadingEmptyCount) { rawBlockLines += "" }
            } else if (indent < blockIndent) {
                break
            }
            sawContent = true
            rawBlockLines += current.substring(blockIndent)
            lineIndex++
        }

        if (!sawContent) {
            return FrontmatterValue.Text(if (chomp == BlockChomp.KEEP && rawBlockLines.isNotEmpty()) "\n".repeat(rawBlockLines.size) else "")
        }

        var trailingEmptyCount = 0
        while (rawBlockLines.isNotEmpty() && rawBlockLines.last().isEmpty()) {
            rawBlockLines.removeAt(rawBlockLines.lastIndex)
            trailingEmptyCount++
        }

        val body = if (folded) {
            foldBlockLines(rawBlockLines)
        } else {
            rawBlockLines.joinToString("\n")
        }

        val suffix = when (chomp) {
            BlockChomp.STRIP -> ""
            BlockChomp.CLIP -> "\n"
            BlockChomp.KEEP -> "\n".repeat(1 + trailingEmptyCount)
        }
        return FrontmatterValue.Text(body + suffix)
    }

    private fun foldBlockLines(contentLines: List<String>): String {
        val sb = StringBuilder()
        var previousWasEmpty = false
        var previousWasIndented = false
        for ((index, line) in contentLines.withIndex()) {
            val isEmpty = line.isEmpty()
            val isIndented = !isEmpty && (line[0] == ' ' || line[0] == '\t')
            if (index > 0) {
                when {
                    isEmpty -> sb.append('\n')
                    previousWasEmpty -> Unit
                    previousWasIndented || isIndented -> sb.append('\n')
                    else -> sb.append(' ')
                }
            }
            sb.append(line)
            previousWasEmpty = isEmpty
            previousWasIndented = isIndented
        }
        return sb.toString()
    }

    private fun parseDoubleQuotedScalar(line: String, lineNumber: Int, startCol: Int): FrontmatterValue.Text {
        val (value, endCol) = readDoubleQuotedString(line, lineNumber, startCol)
        verifyOnlyTrailingComment(line, lineNumber, endCol)
        return FrontmatterValue.Text(value)
    }

    private fun parseSingleQuotedScalar(line: String, lineNumber: Int, startCol: Int): FrontmatterValue.Text {
        val (value, endCol) = readSingleQuotedString(line, lineNumber, startCol)
        verifyOnlyTrailingComment(line, lineNumber, endCol)
        return FrontmatterValue.Text(value)
    }

    private fun parsePlainScalar(
        firstLine: String,
        firstLineNumber: Int,
        startCol: Int,
        parentIndent: Int,
    ): FrontmatterValue {
        val rawFirst = extractUnquotedPlainSegment(firstLine, firstLineNumber, startCol)
        val parts = mutableListOf(rawFirst)

        while (lineIndex < lines.size) {
            val next = lines[lineIndex]
            if (next.isBlank() || next.trimStart(' ').startsWith('#')) break
            val indent = measureIndent(lineIndex, next)
            if (indent <= parentIndent || isSequenceItemStart(next, indent)) break
            if (looksLikeMappingEntry(next, indent)) break
            val segment = extractUnquotedPlainSegment(next, lineIndex + 1, indent)
            parts += segment
            lineIndex++
        }

        val combined = parts.joinToString(" ").trim()
        return classifyPlainScalar(combined)
    }

    private fun extractUnquotedPlainSegment(line: String, lineNumber: Int, startCol: Int): String {
        val sb = StringBuilder()
        var i = startCol
        while (i < line.length) {
            val ch = line[i]
            if (ch == '#' && i > startCol && (line[i - 1] == ' ' || line[i - 1] == '\t')) {
                break
            }
            if (ch == ':' && (i + 1 >= line.length || line[i + 1] == ' ' || line[i + 1] == '\t')) {
                throw FrontmatterParseException(
                    lineNumber,
                    i + 1,
                    "nested mappings are not allowed in compact mappings or plain scalars",
                )
            }
            sb.append(ch)
            i++
        }
        return sb.toString().trimEnd(' ', '\t')
    }

    private fun parseFlowCollection(firstLine: String, firstLineNumber: Int, startCol: Int): FrontmatterValue {
        val combined = StringBuilder(firstLine.substring(startCol))
        val lineOffsets = mutableListOf(LineStart(firstLineNumber, 0, startCol))
        val collected = collectFlowExpression(combined, lineOffsets)
        val parser = FlowParser(collected, lineOffsets)
        val value = parser.parseValue()
        parser.expectEnd()
        return value
    }

    private fun collectFlowExpression(
        combined: StringBuilder,
        lineOffsets: MutableList<LineStart>,
    ): String {
        var depth = 0
        var inSingle = false
        var inDouble = false
        var cursor = 0

        while (true) {
            while (cursor < combined.length) {
                val ch = combined[cursor]
                when {
                    inDouble -> {
                        if (ch == '\\' && cursor + 1 < combined.length) {
                            cursor += 2
                            continue
                        }
                        if (ch == '"') inDouble = false
                    }
                    inSingle -> {
                        if (ch == '\'' && cursor + 1 < combined.length && combined[cursor + 1] == '\'') {
                            cursor += 2
                            continue
                        }
                        if (ch == '\'') inSingle = false
                    }
                    ch == '"' -> inDouble = true
                    ch == '\'' -> inSingle = true
                    ch == '#' && (cursor == 0 || combined[cursor - 1] == ' ' || combined[cursor - 1] == '\t') -> {
                        val nl = combined.indexOf('\n', cursor)
                        cursor = if (nl >= 0) nl else combined.length
                        continue
                    }
                    ch == '[' || ch == '{' -> depth++
                    ch == ']' || ch == '}' -> {
                        depth--
                        if (depth == 0) {
                            val endOfLine = combined.indexOf('\n', cursor + 1).let { if (it < 0) combined.length else it }
                            val trailing = combined.substring(cursor + 1, endOfLine)
                            val lastLine = lineOffsets.last()
                            val colBase = (cursor + 1 - lastLine.offset) + lastLine.columnOffset
                            verifyTrailingFragment(trailing, lastLine.lineNumber, colBase)
                            return combined.substring(0, cursor + 1)
                        }
                    }
                }
                cursor++
            }
            if (lineIndex >= lines.size) {
                val startInfo = lineOffsets.first()
                throw FrontmatterParseException(
                    startInfo.lineNumber,
                    startInfo.columnOffset + 1,
                    "unclosed flow collection",
                )
            }
            val nextLine = lines[lineIndex]
            measureIndent(lineIndex, nextLine)
            combined.append('\n')
            lineOffsets += LineStart(lineIndex + 1, combined.length, 0)
            combined.append(nextLine)
            lineIndex++
        }
    }

    private fun verifyTrailingFragment(trailing: String, lineNumber: Int, baseCol: Int) {
        var i = 0
        while (i < trailing.length && (trailing[i] == ' ' || trailing[i] == '\t')) i++
        if (i < trailing.length && trailing[i] != '#') {
            throw FrontmatterParseException(lineNumber, baseCol + i + 1, "unexpected trailing content after flow value")
        }
    }

    private fun parseMappingKey(lineIdx: Int, line: String, indent: Int): Pair<String, Int> {
        val lineNumber = lineIdx + 1
        val first = line.getOrNull(indent)
            ?: throw FrontmatterParseException(lineNumber, indent + 1, "expected mapping key")
        val (key, afterKey) = when (first) {
            '"' -> readDoubleQuotedString(line, lineNumber, indent)
            '\'' -> readSingleQuotedString(line, lineNumber, indent)
            else -> {
                var i = indent
                while (i < line.length) {
                    val ch = line[i]
                    if (ch == ':' && (i + 1 >= line.length || line[i + 1] == ' ' || line[i + 1] == '\t')) {
                        break
                    }
                    i++
                }
                line.substring(indent, i).trimEnd(' ', '\t') to i
            }
        }
        val colonPos = skipHorizontalSpaces(line, afterKey)
        if (colonPos >= line.length || line[colonPos] != ':') {
            throw FrontmatterParseException(lineNumber, colonPos + 1, "expected ':' after mapping key")
        }
        if (key.isEmpty()) {
            throw FrontmatterParseException(lineNumber, indent + 1, "mapping key must not be empty")
        }
        return key to colonPos
    }

    private fun looksLikeMappingEntry(line: String, indent: Int): Boolean {
        val first = line.getOrNull(indent) ?: return false
        if (first == '"' || first == '\'') {
            return try {
                val (_, after) = if (first == '"') {
                    readDoubleQuotedString(line, lineIndex + 1, indent)
                } else {
                    readSingleQuotedString(line, lineIndex + 1, indent)
                }
                val colonPos = skipHorizontalSpaces(line, after)
                colonPos < line.length && line[colonPos] == ':' &&
                    (colonPos + 1 >= line.length || line[colonPos + 1] == ' ' || line[colonPos + 1] == '\t')
            } catch (_: FrontmatterParseException) {
                false
            }
        }
        var i = indent
        while (i < line.length) {
            val ch = line[i]
            if (ch == ':' && (i + 1 >= line.length || line[i + 1] == ' ' || line[i + 1] == '\t')) {
                return i > indent
            }
            i++
        }
        return false
    }

    private fun readDoubleQuotedString(line: String, lineNumber: Int, startCol: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startCol + 1
        while (i < line.length) {
            val ch = line[i]
            when (ch) {
                '"' -> return sb.toString() to (i + 1)
                '\\' -> {
                    if (i + 1 >= line.length) {
                        throw FrontmatterParseException(lineNumber, i + 1, "unterminated escape in quoted string")
                    }
                    val esc = line[i + 1]
                    when (esc) {
                        '"' -> {
                            sb.append('"')
                            i += 2
                        }
                        '\\' -> {
                            sb.append('\\')
                            i += 2
                        }
                        '/' -> {
                            sb.append('/')
                            i += 2
                        }
                        'n' -> {
                            sb.append('\n')
                            i += 2
                        }
                        'r' -> {
                            sb.append('\r')
                            i += 2
                        }
                        't' -> {
                            sb.append('\t')
                            i += 2
                        }
                        'b' -> {
                            sb.append('\b')
                            i += 2
                        }
                        'u' -> {
                            if (i + 6 > line.length) {
                                throw FrontmatterParseException(lineNumber, i + 1, "invalid \\u escape")
                            }
                            val code = line.substring(i + 2, i + 6).toIntOrNull(16)
                                ?: throw FrontmatterParseException(lineNumber, i + 1, "invalid hex in \\u escape")
                            sb.append(code.toChar())
                            i += 6
                        }
                        else -> {
                            throw FrontmatterParseException(lineNumber, i + 1, "unknown escape sequence '\\$esc'")
                        }
                    }
                }
                else -> {
                    sb.append(ch)
                    i++
                }
            }
        }
        throw FrontmatterParseException(lineNumber, startCol + 1, "unclosed double-quoted string")
    }

    private fun readSingleQuotedString(line: String, lineNumber: Int, startCol: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startCol + 1
        while (i < line.length) {
            val ch = line[i]
            if (ch == '\'') {
                if (i + 1 < line.length && line[i + 1] == '\'') {
                    sb.append('\'')
                    i += 2
                    continue
                }
                return sb.toString() to (i + 1)
            }
            sb.append(ch)
            i++
        }
        throw FrontmatterParseException(lineNumber, startCol + 1, "unclosed single-quoted string")
    }

    private fun verifyOnlyTrailingComment(line: String, lineNumber: Int, col: Int) {
        val afterWs = skipHorizontalSpaces(line, col)
        if (afterWs >= line.length) return
        if (line[afterWs] == '#' && afterWs > col) return
        throw FrontmatterParseException(lineNumber, afterWs + 1, "unexpected content after quoted scalar")
    }

    private fun skipBlankAndCommentLines() {
        while (lineIndex < lines.size) {
            val line = lines[lineIndex]
            val trimmed = line.trimStart(' ')
            if (trimmed.isEmpty()) {
                lineIndex++
                continue
            }
            if (trimmed[0] == '\t') {
                throw FrontmatterParseException(
                    lineIndex + 1,
                    line.indexOf('\t') + 1,
                    "tabs are not allowed as YAML indentation",
                )
            }
            if (trimmed[0] == '#') {
                lineIndex++
                continue
            }
            break
        }
    }

    private fun peekNextContentLineIndex(): Int {
        var idx = lineIndex
        while (idx < lines.size) {
            val line = lines[idx]
            val trimmed = line.trimStart(' ')
            if (trimmed.isEmpty()) {
                idx++
                continue
            }
            if (trimmed[0] == '\t') {
                throw FrontmatterParseException(
                    idx + 1,
                    line.indexOf('\t') + 1,
                    "tabs are not allowed as YAML indentation",
                )
            }
            if (trimmed[0] == '#') {
                idx++
                continue
            }
            return idx
        }
        return -1
    }

    private fun measureIndent(lineIdx: Int, line: String): Int {
        var count = 0
        while (count < line.length) {
            when (line[count]) {
                ' ' -> count++
                '\t' -> throw FrontmatterParseException(
                    lineIdx + 1,
                    count + 1,
                    "tabs are not allowed as YAML indentation",
                )
                else -> break
            }
        }
        return count
    }

    private fun skipHorizontalSpaces(line: String, start: Int): Int {
        var i = start
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        return i
    }

    private fun isInlineCommentStart(line: String, colonAfter: Int, contentStart: Int): Boolean =
        contentStart < line.length && line[contentStart] == '#' && contentStart > colonAfter

    private fun isSequenceItemStart(line: String, indent: Int): Boolean {
        if (indent >= line.length || line[indent] != '-') return false
        return indent + 1 >= line.length || line[indent + 1] == ' ' || line[indent + 1] == '\t'
    }

    private enum class BlockChomp { CLIP, STRIP, KEEP }

    private data class LineStart(
        val lineNumber: Int,
        val offset: Int,
        val columnOffset: Int,
    )

    private inner class FlowParser(
        private val text: String,
        private val lineOffsets: List<LineStart>,
    ) {
        private var pos: Int = 0

        fun parseValue(): FrontmatterValue {
            skipWhitespaceAndComments()
            if (pos >= text.length) {
                throw errorAt(pos, "unexpected end of flow value")
            }
            return when (text[pos]) {
                '[' -> parseFlowArray()
                '{' -> parseFlowObject()
                '"' -> FrontmatterValue.Text(readQuoted('"'))
                '\'' -> FrontmatterValue.Text(readQuoted('\''))
                else -> parseFlowPlainScalar()
            }
        }

        fun expectEnd() {
            skipWhitespaceAndComments()
            if (pos < text.length) {
                throw errorAt(pos, "unexpected character '${text[pos]}'")
            }
        }

        private fun parseFlowArray(): FrontmatterValue.Sequence {
            pos++ // '['
            val items = mutableListOf<FrontmatterValue>()
            skipWhitespaceAndComments()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return FrontmatterValue.Sequence(items)
            }
            while (true) {
                items += parseValue()
                skipWhitespaceAndComments()
                if (pos >= text.length) {
                    throw errorAt(pos, "unclosed '[' in flow sequence")
                }
                when (text[pos]) {
                    ',' -> {
                        pos++
                        skipWhitespaceAndComments()
                        if (pos < text.length && text[pos] == ']') {
                            pos++
                            return FrontmatterValue.Sequence(items)
                        }
                    }
                    ']' -> {
                        pos++
                        return FrontmatterValue.Sequence(items)
                    }
                    else -> throw errorAt(pos, "expected ',' or ']' in flow sequence")
                }
            }
        }

        private fun parseFlowObject(): FrontmatterValue.Mapping {
            pos++ // '{'
            val entries = linkedMapOf<String, FrontmatterValue>()
            skipWhitespaceAndComments()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return FrontmatterValue.Mapping(entries)
            }
            while (true) {
                skipWhitespaceAndComments()
                val key = when {
                    pos < text.length && text[pos] == '"' -> readQuoted('"')
                    pos < text.length && text[pos] == '\'' -> readQuoted('\'')
                    else -> readFlowObjectKey()
                }
                skipWhitespaceAndComments()
                if (pos >= text.length || text[pos] != ':') {
                    throw errorAt(pos, "expected ':' in flow mapping")
                }
                pos++
                val value = parseValue()
                entries[key] = value
                skipWhitespaceAndComments()
                if (pos >= text.length) {
                    throw errorAt(pos, "unclosed '{' in flow mapping")
                }
                when (text[pos]) {
                    ',' -> {
                        pos++
                        skipWhitespaceAndComments()
                        if (pos < text.length && text[pos] == '}') {
                            pos++
                            return FrontmatterValue.Mapping(entries)
                        }
                    }
                    '}' -> {
                        pos++
                        return FrontmatterValue.Mapping(entries)
                    }
                    else -> throw errorAt(pos, "expected ',' or '}' in flow mapping")
                }
            }
        }

        private fun readFlowObjectKey(): String {
            val start = pos
            while (pos < text.length) {
                val ch = text[pos]
                if (ch == ':' || ch == ',' || ch == '}' || ch == '\n') break
                pos++
            }
            val key = text.substring(start, pos).trim()
            if (key.isEmpty()) throw errorAt(start, "expected key in flow mapping")
            return key
        }

        private fun parseFlowPlainScalar(): FrontmatterValue {
            val start = pos
            while (pos < text.length) {
                val ch = text[pos]
                if (ch == ',' || ch == ']' || ch == '}' || ch == '\n') break
                if (ch == '#' && pos > start && (text[pos - 1] == ' ' || text[pos - 1] == '\t')) break
                pos++
            }
            val raw = text.substring(start, pos).trim()
            if (raw.isEmpty()) throw errorAt(start, "expected value")
            return classifyPlainScalar(raw)
        }

        private fun readQuoted(quote: Char): String {
            val start = pos
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos]
                if (quote == '"' && ch == '\\') {
                    if (pos + 1 >= text.length) throw errorAt(pos, "unterminated escape")
                    val esc = text[pos + 1]
                    sb.append(
                        when (esc) {
                            '"' -> '"'
                            '\\' -> '\\'
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            else -> esc
                        },
                    )
                    pos += 2
                    continue
                }
                if (quote == '\'' && ch == '\'' && pos + 1 < text.length && text[pos + 1] == '\'') {
                    sb.append('\'')
                    pos += 2
                    continue
                }
                if (ch == quote) {
                    pos++
                    return sb.toString()
                }
                sb.append(ch)
                pos++
            }
            throw errorAt(start, "unclosed quoted string in flow collection")
        }

        private fun skipWhitespaceAndComments() {
            while (pos < text.length) {
                val ch = text[pos]
                if (ch == ' ' || ch == '\t' || ch == '\n') {
                    pos++
                    continue
                }
                if (ch == '#' && (pos == 0 || text[pos - 1] == ' ' || text[pos - 1] == '\t' || text[pos - 1] == '\n')) {
                    while (pos < text.length && text[pos] != '\n') pos++
                    continue
                }
                break
            }
        }

        private fun errorAt(offset: Int, message: String): FrontmatterParseException {
            var chosen = lineOffsets.first()
            for (info in lineOffsets) {
                if (info.offset <= offset) chosen = info else break
            }
            val col = (offset - chosen.offset) + chosen.columnOffset + 1
            return FrontmatterParseException(chosen.lineNumber, col, message)
        }
    }
}

private val YAML_NUMBER_REGEX = Regex("^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?$")

private fun classifyPlainScalar(raw: String): FrontmatterValue = when (raw) {
    "true", "True", "TRUE" -> FrontmatterValue.Bool(true)
    "false", "False", "FALSE" -> FrontmatterValue.Bool(false)
    "null", "Null", "NULL", "~" -> FrontmatterValue.Null
    else -> {
        if (YAML_NUMBER_REGEX.matches(raw)) {
            val num = raw.toDoubleOrNull()
            if (num != null && num.isFinite()) {
                FrontmatterValue.Num(num, raw)
            } else {
                FrontmatterValue.Text(raw)
            }
        } else {
            FrontmatterValue.Text(raw)
        }
    }
}
