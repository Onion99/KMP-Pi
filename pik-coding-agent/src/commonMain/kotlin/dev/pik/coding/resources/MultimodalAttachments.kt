package dev.pik.coding.resources

import dev.pik.ai.model.ImageContent
import dev.pik.coding.platform.ClipboardImage
import dev.pik.coding.platform.FileSystem
import dev.pik.coding.platform.ProcessedImage
import dev.pik.coding.platform.normalizeImageForModel
import dev.pik.coding.platform.positionedFiles
import dev.pik.coding.platform.userHomeDir
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.abs

public const val DEFAULT_MAX_IMAGE_READ_BYTES: Long = 20L * 1024L * 1024L
public const val DEFAULT_MAX_IMAGE_PAYLOAD_BYTES: Int = 4_500_000
public const val DEFAULT_MAX_IMAGE_DIMENSION: Int = 2000
public const val DEFAULT_MAX_INTERACTIVE_TEXT_BYTES: Int = 64 * 1024
public const val DEFAULT_MAX_CLI_TEXT_BYTES: Int = 1024 * 1024

public sealed interface ImageSniffResult {
    public data class Supported(val mimeType: String) : ImageSniffResult
    public data class Unsupported(val reason: String) : ImageSniffResult
    public data object NotImage : ImageSniffResult
}

public data class ResolvedPastedFile(
    val displayPath: String,
    val absPath: String,
)

public sealed interface LoadedAttachment {
    public data class Image(
        val displayName: String,
        val absPath: String?,
        val imageContent: ImageContent,
        val width: Int? = null,
        val height: Int? = null,
        val originalWidth: Int? = null,
        val originalHeight: Int? = null,
        val byteSize: Int,
        val wasResized: Boolean = false,
        val wasConverted: Boolean = false,
    ) : LoadedAttachment

    public data class TextFile(
        val displayName: String,
        val absPath: String,
        val content: String,
        val byteSize: Int,
        val lineCount: Int,
    ) : LoadedAttachment

    public data class Unsupported(
        val displayName: String,
        val absPath: String?,
        val reason: String,
    ) : LoadedAttachment
}

private val KNOWN_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
private val SUPPORTED_DIRECT_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
private val UNSUPPORTED_ISOBMFF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif", "avis")

/**
 * Inspects leading file/clipboard magic bytes to detect supported vision image formats
 * (PNG excluding APNG, JPEG excluding JPEG-LS, GIF87a/89a, WEBP, BMP) and recognize
 * common unsupported binary/image containers so callers can surface clear diagnostics.
 */
public fun sniffImageFormat(bytes: ByteArray): ImageSniffResult {
    if (bytes.size < 4) return ImageSniffResult.NotImage

    // PNG: 89 50 4E 47 0D 0A 1A 0A
    if (bytes.size >= 8 &&
        b(bytes, 0) == 0x89 && b(bytes, 1) == 0x50 && b(bytes, 2) == 0x4E && b(bytes, 3) == 0x47 &&
        b(bytes, 4) == 0x0D && b(bytes, 5) == 0x0A && b(bytes, 6) == 0x1A && b(bytes, 7) == 0x0A
    ) {
        if (isAnimatedPng(bytes)) {
            return ImageSniffResult.Unsupported("Animated PNG (APNG) is not supported by vision APIs; convert to PNG or GIF")
        }
        return ImageSniffResult.Supported("image/png")
    }

    // JPEG: FF D8 FF
    if (b(bytes, 0) == 0xFF && b(bytes, 1) == 0xD8 && b(bytes, 2) == 0xFF) {
        if (isJpegLs(bytes)) {
            return ImageSniffResult.Unsupported("JPEG-LS format is not supported by vision APIs; convert to standard JPEG or PNG")
        }
        return ImageSniffResult.Supported("image/jpeg")
    }

    // GIF87a / GIF89a
    if (bytes.size >= 6 &&
        b(bytes, 0) == 'G'.code && b(bytes, 1) == 'I'.code && b(bytes, 2) == 'F'.code && b(bytes, 3) == '8'.code &&
        (b(bytes, 4) == '7'.code || b(bytes, 4) == '9'.code) && b(bytes, 5) == 'a'.code
    ) {
        return ImageSniffResult.Supported("image/gif")
    }

    // WEBP: RIFF....WEBP
    if (bytes.size >= 12 &&
        b(bytes, 0) == 'R'.code && b(bytes, 1) == 'I'.code && b(bytes, 2) == 'F'.code && b(bytes, 3) == 'F'.code &&
        b(bytes, 8) == 'W'.code && b(bytes, 9) == 'E'.code && b(bytes, 10) == 'B'.code && b(bytes, 11) == 'P'.code
    ) {
        return ImageSniffResult.Supported("image/webp")
    }

    // BMP: 'BM' + valid DIB header size (12, 40, 52, 56, 108, 124)
    if (bytes.size >= 26 && b(bytes, 0) == 'B'.code && b(bytes, 1) == 'M'.code) {
        val dibSize = readU32LE(bytes, 14)
        if (dibSize == 12L || dibSize == 40L || dibSize == 52L || dibSize == 56L || dibSize == 108L || dibSize == 124L) {
            return ImageSniffResult.Supported("image/bmp")
        }
    }

    // PDF: %PDF-
    if (bytes.size >= 5 &&
        b(bytes, 0) == '%'.code && b(bytes, 1) == 'P'.code && b(bytes, 2) == 'D'.code &&
        b(bytes, 3) == 'F'.code && b(bytes, 4) == '-'.code
    ) {
        return ImageSniffResult.Unsupported("PDF files cannot be attached directly as vision images; reference the path and ask Pi to inspect it via tools")
    }

    // ISO BMFF (HEIC / HEIF / AVIF): ....ftyp<brand>
    if (bytes.size >= 12 && matchFourCC(bytes, 4, 'f', 't', 'y', 'p')) {
        val brand = asciiFourCC(bytes, 8).lowercase()
        if (brand in UNSUPPORTED_ISOBMFF_BRANDS) {
            return ImageSniffResult.Unsupported("HEIC/AVIF images are not directly supported by vision APIs; convert to PNG or JPEG first")
        }
    }

    // TIFF: II*\0 or MM\0*
    if ((b(bytes, 0) == 'I'.code && b(bytes, 1) == 'I'.code && b(bytes, 2) == 42 && b(bytes, 3) == 0) ||
        (b(bytes, 0) == 'M'.code && b(bytes, 1) == 'M'.code && b(bytes, 2) == 0 && b(bytes, 3) == 42)
    ) {
        return ImageSniffResult.Unsupported("TIFF images are not directly supported by vision APIs; convert to PNG or JPEG first")
    }

    return ImageSniffResult.NotImage
}

/**
 * Convenience helper returning a supported image MIME type (`image/png`, `image/jpeg`, `image/gif`,
 * `image/webp`, `image/bmp`) detected strictly from magic bytes, or `null` otherwise.
 */
public fun detectImageMimeTypeFromBytes(bytes: ByteArray): String? =
    (sniffImageFormat(bytes) as? ImageSniffResult.Supported)?.mimeType

/**
 * Parses pixel `(width, height)` from PNG, JPEG, GIF, WEBP, or BMP headers in pure Kotlin.
 */
public fun parseImageDimensions(bytes: ByteArray, mimeType: String): Pair<Int, Int>? = when (mimeType) {
    "image/png" -> parsePngDimensions(bytes)
    "image/gif" -> parseGifDimensions(bytes)
    "image/webp" -> parseWebpDimensions(bytes)
    "image/jpeg" -> parseJpegDimensions(bytes)
    "image/bmp" -> parseBmpDimensions(bytes)
    else -> null
}

/**
 * Shared non-JVM fallback for [normalizeImageForModel]: preserves already-valid PNG/JPEG/GIF/WEBP
 * payloads within [maxBytes] and parses header dimensions without platform image encoders.
 */
public fun passthroughNormalizeImage(
    bytes: ByteArray,
    mimeType: String,
    maxDimension: Int = DEFAULT_MAX_IMAGE_DIMENSION,
    maxBytes: Int = DEFAULT_MAX_IMAGE_PAYLOAD_BYTES,
): ProcessedImage? {
    if (mimeType == "image/bmp") return null
    if (mimeType !in SUPPORTED_DIRECT_IMAGE_MIMES) return null
    if (bytes.isEmpty() || bytes.size > maxBytes) return null
    val dims = parseImageDimensions(bytes, mimeType)
    return ProcessedImage(
        bytes = bytes,
        mimeType = mimeType,
        width = dims?.first,
        height = dims?.second,
        originalWidth = dims?.first,
        originalHeight = dims?.second,
        wasResized = false,
        wasConverted = false,
    )
}

/**
 * Extracts one or more existing regular file paths from a pasted or dragged-and-dropped terminal string.
 * Supports:
 * - Windows Explorer "Copy as path" (`"C:\path with spaces\img.png"`, single or multi-line)
 * - PowerShell drag-and-drop (`& 'C:\path with spaces\img.png'`, `''` single-quote escaping)
 * - Unquoted Windows/POSIX paths (including spaces when the full line matches an existing file)
 * - macOS / Linux drag-and-drop with POSIX backslash escapes (`/Users/me/Screen\ Shot.png`)
 * - `file://` URIs (including percent-encoded UTF-8 filenames and Windows `file:///C:/...`)
 * - `~/` home-directory expansion
 *
 * Returns an empty list if ANY non-blank token does not look like a path or does not resolve to an
 * existing regular file, so ordinary pasted code/prose or directory paths are never hijacked.
 */
public fun extractPastedFilePaths(
    rawText: String,
    cwd: String,
    fs: FileSystem,
    homeDir: String = userHomeDir(),
): List<ResolvedPastedFile> {
    val norm = rawText.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (norm.isEmpty()) return emptyList()

    val lines = norm.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.isEmpty()) return emptyList()

    // Handle text/uri-list comments (# ...) if every non-comment line is a file:// URI
    val effectiveLines = if (lines.any { it.startsWith("file://", ignoreCase = true) }) {
        lines.filterNot { it.startsWith("#") }
    } else {
        lines
    }
    if (effectiveLines.isEmpty()) return emptyList()

    val out = ArrayList<ResolvedPastedFile>(effectiveLines.size)
    val seen = HashSet<String>()

    for (line in effectiveLines) {
        val singleResolved = tryResolveSingleLinePath(line, cwd, fs, homeDir)
        if (singleResolved != null) {
            if (seen.add(singleResolved.absPath)) out += singleResolved
            continue
        }
        val tokens = splitShellPathTokens(line)
        if (tokens.isEmpty()) return emptyList()
        for (tok in tokens) {
            val resolved = resolvePathToken(tok, cwd, fs, homeDir) ?: return emptyList()
            if (seen.add(resolved.absPath)) out += resolved
        }
    }
    return out
}

/**
 * Loads a local file as a multimodal attachment (vision image with magic-byte sniffing and
 * automatic BMP->PNG conversion / oversized downscaling, UTF-8 text file, or actionable
 * [LoadedAttachment.Unsupported] diagnostic).
 */
@OptIn(ExperimentalEncodingApi::class)
public fun loadMultimodalFile(
    rawPath: String,
    cwd: String,
    fs: FileSystem,
    maxTextBytes: Int = DEFAULT_MAX_INTERACTIVE_TEXT_BYTES,
    maxImageReadBytes: Long = DEFAULT_MAX_IMAGE_READ_BYTES,
    maxImagePayloadBytes: Int = DEFAULT_MAX_IMAGE_PAYLOAD_BYTES,
    maxImageDimension: Int = DEFAULT_MAX_IMAGE_DIMENSION,
    homeDir: String = userHomeDir(),
    allowExtensionFallback: Boolean = false,
): LoadedAttachment {
    val normalizedRaw = normalizeCandidatePath(rawPath, homeDir)
    val absPath = runCatching { fs.resolve(cwd, normalizedRaw) }.getOrNull()
        ?: return LoadedAttachment.Unsupported(rawPath, null, "Invalid path: $rawPath")
    val displayName = fs.fileName(absPath).ifBlank { rawPath }

    if (!fs.exists(absPath)) {
        return LoadedAttachment.Unsupported(displayName, absPath, "File not found: $rawPath")
    }
    if (fs.isDirectory(absPath)) {
        return LoadedAttachment.Unsupported(displayName, absPath, "Path is a directory, not a file")
    }
    if (!fs.isFile(absPath)) {
        return LoadedAttachment.Unsupported(displayName, absPath, "Path is not a regular file")
    }

    val fileSize = runCatching { fs.fileSize(absPath) }.getOrDefault(-1L)
    if (fileSize == 0L) {
        return LoadedAttachment.TextFile(
            displayName = displayName,
            absPath = absPath,
            content = "",
            byteSize = 0,
            lineCount = 0,
        )
    }

    // Read a small header slice first to classify via magic bytes before reading large files.
    val header = readHeaderBytes(absPath, fs, 4096)
        ?: return LoadedAttachment.Unsupported(displayName, absPath, "Failed to read file: $displayName")

    when (val sniff = sniffImageFormat(header)) {
        is ImageSniffResult.Unsupported -> {
            return LoadedAttachment.Unsupported(displayName, absPath, sniff.reason)
        }
        is ImageSniffResult.Supported -> {
            if (fileSize > maxImageReadBytes) {
                return LoadedAttachment.Unsupported(
                    displayName,
                    absPath,
                    "Image '$displayName' (${formatAttachmentBytes(fileSize)}) exceeds ${formatAttachmentBytes(maxImageReadBytes)} limit",
                )
            }
            val fullBytes = readBoundedBytes(absPath, fs, maxImageReadBytes.toInt())
                ?: return LoadedAttachment.Unsupported(
                    displayName,
                    absPath,
                    "Image '$displayName' exceeds ${formatAttachmentBytes(maxImageReadBytes)} limit",
                )
            // Re-sniff on full bytes so APNG `acTL` / JPEG-LS markers past byte 4096 are also caught.
            val fullSniff = sniffImageFormat(fullBytes)
            val confirmedMime = when (fullSniff) {
                is ImageSniffResult.Supported -> fullSniff.mimeType
                is ImageSniffResult.Unsupported -> return LoadedAttachment.Unsupported(displayName, absPath, fullSniff.reason)
                ImageSniffResult.NotImage -> sniff.mimeType
            }
            return buildImageAttachment(
                displayName = displayName,
                absPath = absPath,
                rawBytes = fullBytes,
                detectedMime = confirmedMime,
                maxDimension = maxImageDimension,
                maxBytes = maxImagePayloadBytes,
            )
        }
        ImageSniffResult.NotImage -> Unit
    }

    // Not a recognized image — check if it's a known image extension
    val ext = displayName.substringAfterLast('.', "").lowercase()
    val fallbackMime = when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> null
    }
    if (allowExtensionFallback && fallbackMime != null && fileSize in 1L..maxImagePayloadBytes.toLong()) {
        val fullBytes = readBoundedBytes(absPath, fs, maxImagePayloadBytes)
        if (fullBytes != null) {
            return LoadedAttachment.Image(
                displayName = displayName,
                absPath = absPath,
                imageContent = ImageContent(data = Base64.encode(fullBytes), mimeType = fallbackMime),
                byteSize = fullBytes.size,
            )
        }
    }
    if (ext in KNOWN_IMAGE_EXTENSIONS && looksLikeBinaryBytes(header)) {
        return LoadedAttachment.Unsupported(
            displayName,
            absPath,
            "File '$displayName' has .$ext extension but does not have a valid $ext image header",
        )
    }

    if (looksLikeBinaryBytes(header)) {
        val sizePart = if (fileSize > 0L) " (${formatAttachmentBytes(fileSize)})" else ""
        val extHint = if (ext.isNotEmpty()) ".$ext " else ""
        return LoadedAttachment.Unsupported(
            displayName,
            absPath,
            "Binary ${extHint}file '$displayName'$sizePart cannot be attached directly; reference its path for tools",
        )
    }

    if (fileSize > maxTextBytes.toLong()) {
        return LoadedAttachment.Unsupported(
            displayName,
            absPath,
            "Text file '$displayName' (${formatAttachmentBytes(fileSize)}) exceeds ${formatAttachmentBytes(maxTextBytes.toLong())} inline paste limit; reference its path instead",
        )
    }

    val textBytes = readBoundedBytes(absPath, fs, maxTextBytes)
        ?: return LoadedAttachment.Unsupported(
            displayName,
            absPath,
            "Text file '$displayName' exceeds ${formatAttachmentBytes(maxTextBytes.toLong())} inline paste limit",
        )
    if (looksLikeBinaryBytes(textBytes)) {
        return LoadedAttachment.Unsupported(
            displayName,
            absPath,
            "Binary file '$displayName' (${formatAttachmentBytes(textBytes.size.toLong())}) cannot be pasted as text",
        )
    }

    val content = textBytes.decodeToString()
    val lineCount = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
    return LoadedAttachment.TextFile(
        displayName = displayName,
        absPath = absPath,
        content = content,
        byteSize = textBytes.size,
        lineCount = lineCount,
    )
}

/**
 * Validates and normalizes an in-memory [ClipboardImage] (screenshot / copied image) for LLM submission.
 */
public fun loadClipboardImage(
    clipboardImage: ClipboardImage,
    maxDimension: Int = DEFAULT_MAX_IMAGE_DIMENSION,
    maxBytes: Int = DEFAULT_MAX_IMAGE_PAYLOAD_BYTES,
): LoadedAttachment {
    val rawBytes = clipboardImage.bytes
    if (rawBytes.isEmpty()) {
        return LoadedAttachment.Unsupported("clipboard-image", null, "Clipboard image is empty")
    }
    val sniff = sniffImageFormat(rawBytes)
    val mime = when (sniff) {
        is ImageSniffResult.Supported -> sniff.mimeType
        is ImageSniffResult.Unsupported -> return LoadedAttachment.Unsupported("clipboard-image", null, sniff.reason)
        ImageSniffResult.NotImage -> clipboardImage.mimeType.takeIf {
            it in setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp")
        } ?: return LoadedAttachment.Unsupported("clipboard-image", null, "Clipboard image has an unrecognized format")
    }
    val shortExt = mime.substringAfter('/', "png").replace("jpeg", "jpg")
    return buildImageAttachment(
        displayName = "clipboard.$shortExt",
        absPath = null,
        rawBytes = rawBytes,
        detectedMime = mime,
        maxDimension = maxDimension,
        maxBytes = maxBytes,
    )
}

@OptIn(ExperimentalEncodingApi::class)
private fun buildImageAttachment(
    displayName: String,
    absPath: String?,
    rawBytes: ByteArray,
    detectedMime: String,
    maxDimension: Int,
    maxBytes: Int,
): LoadedAttachment {
    val processed = normalizeImageForModel(
        bytes = rawBytes,
        mimeType = detectedMime,
        maxDimension = maxDimension,
        maxBytes = maxBytes,
    ) ?: return LoadedAttachment.Unsupported(
        displayName = displayName,
        absPath = absPath,
        reason = if (detectedMime == "image/bmp") {
            "BMP image '$displayName' could not be converted to PNG on this platform"
        } else {
            "Image '$displayName' (${formatAttachmentBytes(rawBytes.size.toLong())}) could not be normalized within ${formatAttachmentBytes(maxBytes.toLong())}"
        },
    )
    return LoadedAttachment.Image(
        displayName = displayName,
        absPath = absPath,
        imageContent = ImageContent(data = Base64.encode(processed.bytes), mimeType = processed.mimeType),
        width = processed.width,
        height = processed.height,
        originalWidth = processed.originalWidth,
        originalHeight = processed.originalHeight,
        byteSize = processed.bytes.size,
        wasResized = processed.wasResized,
        wasConverted = processed.wasConverted,
    )
}

public fun formatAttachmentBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> {
        val tenths = (bytes * 10L) / (1024L * 1024L)
        "${tenths / 10}.${tenths % 10}MB"
    }
    bytes >= 1024L -> "${(bytes + 512L) / 1024L}KB"
    else -> "${bytes.coerceAtLeast(0L)}B"
}

private data class PathToken(
    val raw: String,
    val value: String,
    val wasQuoted: Boolean,
)

private fun tryResolveSingleLinePath(
    line: String,
    cwd: String,
    fs: FileSystem,
    homeDir: String,
): ResolvedPastedFile? {
    val strippedPs = stripLeadingPowerShellCall(line)
    val unwrapped = unwrapOuterQuotes(strippedPs)
    val token = PathToken(raw = line, value = unwrapped.first, wasQuoted = unwrapped.second)
    return resolvePathToken(token, cwd, fs, homeDir)
}

private fun stripLeadingPowerShellCall(line: String): String {
    val trimmed = line.trim()
    if (trimmed.length >= 3 && trimmed[0] == '&' && trimmed[1].isWhitespace()) {
        val rest = trimmed.substring(2).trimStart()
        if (rest.isNotEmpty() && (rest[0] == '\'' || rest[0] == '"')) {
            return rest
        }
    }
    return trimmed
}

private fun unwrapOuterQuotes(text: String): Pair<String, Boolean> {
    if (text.length >= 2 && text.first() == '"' && text.last() == '"') {
        val inner = text.substring(1, text.length - 1)
        if ('"' !in inner) return inner to true
    }
    if (text.length >= 2 && text.first() == '\'' && text.last() == '\'') {
        val inner = text.substring(1, text.length - 1)
        if (!hasUnescapedSingleQuote(inner)) {
            return inner.replace("''", "'") to true
        }
    }
    return text to false
}

private fun hasUnescapedSingleQuote(inner: String): Boolean {
    var i = 0
    while (i < inner.length) {
        if (inner[i] == '\'') {
            if (i + 1 < inner.length && inner[i + 1] == '\'') {
                i += 2
                continue
            }
            return true
        }
        i++
    }
    return false
}

private fun splitShellPathTokens(line: String): List<PathToken> {
    val s = stripLeadingPowerShellCall(line)
    val tokens = mutableListOf<PathToken>()
    val cur = StringBuilder()
    var i = 0
    val n = s.length
    var inQuote: Char? = null
    var tokenQuoted = false
    var hasTokenContent = false

    fun flush() {
        if (hasTokenContent) {
            val v = cur.toString()
            tokens += PathToken(raw = v, value = v, wasQuoted = tokenQuoted)
            cur.clear()
            tokenQuoted = false
            hasTokenContent = false
        }
    }

    while (i < n) {
        val ch = s[i]
        when {
            inQuote == '\'' -> {
                if (ch == '\'') {
                    if (i + 1 < n && s[i + 1] == '\'') {
                        cur.append('\'')
                        i += 2
                    } else {
                        inQuote = null
                        i++
                    }
                } else {
                    cur.append(ch)
                    i++
                }
            }
            inQuote == '"' -> {
                if (ch == '"') {
                    inQuote = null
                    i++
                } else if (ch == '\\' && i + 1 < n && s[i + 1] == '"') {
                    cur.append('"')
                    i += 2
                } else {
                    cur.append(ch)
                    i++
                }
            }
            ch.isWhitespace() -> {
                flush()
                i++
            }
            ch == '&' && !hasTokenContent && i + 1 < n && s[i + 1].isWhitespace() -> {
                // Skip repeated PowerShell call operators between dropped files
                i++
            }
            ch == '\'' || ch == '"' -> {
                inQuote = ch
                tokenQuoted = true
                hasTokenContent = true
                i++
            }
            ch == '\\' && i + 1 < n && s[i + 1] in " ()'\"&;$[]" -> {
                cur.append(s[i + 1])
                hasTokenContent = true
                i += 2
            }
            else -> {
                cur.append(ch)
                hasTokenContent = true
                i++
            }
        }
    }
    if (inQuote != null) return emptyList()
    flush()
    return tokens
}

private fun resolvePathToken(
    token: PathToken,
    cwd: String,
    fs: FileSystem,
    homeDir: String,
): ResolvedPastedFile? {
    val rawVal = token.value.trim()
    if (rawVal.isEmpty()) return null

    // Candidate 1: direct normalized path (handles Windows backslashes, file://, ~/)
    val direct = normalizeCandidatePath(rawVal, homeDir)
    if (looksLikeAttachablePath(rawVal, direct, token.wasQuoted)) {
        val abs = runCatching { fs.resolve(cwd, direct) }.getOrNull()
        if (abs != null && fs.exists(abs) && fs.isFile(abs)) {
            return ResolvedPastedFile(displayPath = direct, absPath = abs)
        }
    }

    // Candidate 2: POSIX backslash-unescaped path (e.g. `/Users/me/Screen\ Shot.png` passed to single-line check)
    if ('\\' in rawVal && !looksLikeWindowsDriveOrUnc(rawVal)) {
        val unescaped = unescapePosixPath(rawVal)
        if (unescaped != rawVal) {
            val normalized = normalizeCandidatePath(unescaped, homeDir)
            if (looksLikeAttachablePath(unescaped, normalized, token.wasQuoted)) {
                val abs = runCatching { fs.resolve(cwd, normalized) }.getOrNull()
                if (abs != null && fs.exists(abs) && fs.isFile(abs)) {
                    return ResolvedPastedFile(displayPath = normalized, absPath = abs)
                }
            }
        }
    }
    return null
}

internal fun normalizeCandidatePath(raw: String, homeDir: String = userHomeDir()): String {
    val trimmed = raw.trim()
    if (trimmed.startsWith("file://", ignoreCase = true)) {
        return decodeFileUri(trimmed)
    }
    if (trimmed == "~") return homeDir
    if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
        val base = homeDir.trimEnd('/', '\\')
        return base + trimmed.substring(1)
    }
    return trimmed
}

internal fun decodeFileUri(uri: String): String {
    var rest = uri.substring(7) // after "file://"
    val lower = rest.lowercase()
    if (lower.startsWith("localhost/")) {
        rest = rest.substring("localhost".length)
    }
    val decoded = percentDecodeUtf8(rest)
    // file:///C:/Users/... -> C:/Users/...
    if (decoded.length >= 3 && decoded[0] == '/' && decoded[1].isLetter() && decoded[2] == ':') {
        return decoded.substring(1)
    }
    // file://server/share/file -> //server/share/file (UNC)
    if (!decoded.startsWith("/")) {
        return "//$decoded"
    }
    return decoded
}

private fun percentDecodeUtf8(input: String): String {
    if ('%' !in input) return input
    val len = input.length
    var buf = ByteArray(len * 3)
    var outIdx = 0
    fun ensureCap(needed: Int) {
        if (outIdx + needed > buf.size) {
            buf = buf.copyOf(maxOf(buf.size * 2, outIdx + needed))
        }
    }
    var i = 0
    while (i < len) {
        val ch = input[i]
        if (ch == '%' && i + 2 < len) {
            val hi = hexVal(input[i + 1])
            val lo = hexVal(input[i + 2])
            if (hi >= 0 && lo >= 0) {
                ensureCap(1)
                buf[outIdx++] = ((hi shl 4) or lo).toByte()
                i += 3
                continue
            }
        }
        val code = ch.code
        if (code < 0x80) {
            ensureCap(1)
            buf[outIdx++] = code.toByte()
            i++
        } else {
            val encoded = if (ch.isHighSurrogate() && i + 1 < len && input[i + 1].isLowSurrogate()) {
                val pair = input.substring(i, i + 2).encodeToByteArray()
                i += 2
                pair
            } else {
                i++
                ch.toString().encodeToByteArray()
            }
            ensureCap(encoded.size)
            encoded.copyInto(buf, outIdx)
            outIdx += encoded.size
        }
    }
    return buf.decodeToString(0, outIdx)
}

private fun hexVal(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

private fun looksLikeWindowsDriveOrUnc(path: String): Boolean =
    (path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/')) ||
        path.startsWith("\\\\")

private fun looksLikeAttachablePath(raw: String, decoded: String, wasQuoted: Boolean): Boolean {
    if (wasQuoted) return true
    if (raw.startsWith("file://", ignoreCase = true)) return true
    if (raw.startsWith("~/") || raw.startsWith("~\\")) return true
    if ('/' in decoded || '\\' in decoded) return true
    if (looksLikeWindowsDriveOrUnc(decoded)) return true
    val ext = decoded.substringAfterLast('.', "").lowercase()
    return ext in KNOWN_IMAGE_EXTENSIONS
}

private fun unescapePosixPath(path: String): String {
    val sb = StringBuilder(path.length)
    var i = 0
    while (i < path.length) {
        val ch = path[i]
        if (ch == '\\' && i + 1 < path.length && path[i + 1] in " ()'\"&;$[]\\") {
            sb.append(path[i + 1])
            i += 2
        } else {
            sb.append(ch)
            i++
        }
    }
    return sb.toString()
}

private fun readHeaderBytes(absPath: String, fs: FileSystem, maxBytes: Int): ByteArray? {
    val positioned = fs.positionedFiles()
    if (positioned != null) {
        val buf = ByteArray(maxBytes)
        var total = 0
        runCatching {
            positioned.readChunks(absPath, 0L, buf) { n ->
                total = n
                false
            }
        }.onFailure { return null }
        return if (total == buf.size) buf else buf.copyOf(total)
    }
    val all = runCatching { fs.readBytes(absPath) }.getOrNull() ?: return null
    return if (all.size <= maxBytes) all else all.copyOf(maxBytes)
}

private fun readBoundedBytes(absPath: String, fs: FileSystem, maxBytes: Int): ByteArray? {
    val positioned = fs.positionedFiles()
    if (positioned != null) {
        val chunks = ArrayList<ByteArray>()
        var total = 0
        var exceeded = false
        val buf = ByteArray(minOf(32 * 1024, maxBytes + 1))
        val ok = runCatching {
            positioned.readChunks(absPath, 0L, buf) { n ->
                if (total + n > maxBytes) {
                    exceeded = true
                    false
                } else {
                    chunks.add(buf.copyOf(n))
                    total += n
                    true
                }
            }
        }.isSuccess
        if (!ok || exceeded) return null
        val out = ByteArray(total)
        var offset = 0
        for (c in chunks) {
            c.copyInto(out, offset)
            offset += c.size
        }
        return out
    }
    val all = runCatching { fs.readBytes(absPath) }.getOrNull() ?: return null
    return if (all.size > maxBytes) null else all
}

private fun looksLikeBinaryBytes(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    var suspicious = 0
    val sampleLen = minOf(bytes.size, 4096)
    for (i in 0 until sampleLen) {
        val v = bytes[i].toInt() and 0xFF
        if (v == 0) return true
        if (v < 0x20 && v != 0x09 && v != 0x0A && v != 0x0D && v != 0x0C && v != 0x1B) {
            suspicious++
        }
    }
    return suspicious * 10 > sampleLen
}

private fun isAnimatedPng(bytes: ByteArray): Boolean {
    var offset = 8
    while (offset + 8 <= bytes.size) {
        val chunkLen = readU32BE(bytes, offset)
        val typeOff = offset + 4
        if (matchFourCC(bytes, typeOff, 'a', 'c', 'T', 'L')) return true
        if (matchFourCC(bytes, typeOff, 'I', 'D', 'A', 'T') || matchFourCC(bytes, typeOff, 'I', 'E', 'N', 'D')) return false
        val next = offset.toLong() + 12L + chunkLen
        if (next <= offset.toLong() || next > bytes.size.toLong()) return false
        offset = next.toInt()
    }
    return false
}

private fun isJpegLs(bytes: ByteArray): Boolean {
    var offset = 2
    while (offset + 1 < bytes.size) {
        while (offset < bytes.size && b(bytes, offset) != 0xFF) offset++
        while (offset < bytes.size && b(bytes, offset) == 0xFF) offset++
        if (offset >= bytes.size) break
        val marker = b(bytes, offset)
        offset++
        if (marker == 0xF7) return true // SOF55 (JPEG-LS)
        if (marker == 0xD9 || marker == 0xDA) break
        if (marker in 0xD0..0xD8 || marker == 0x01) continue
        if (offset + 1 >= bytes.size) break
        val segLen = readU16BE(bytes, offset)
        if (segLen < 2) break
        offset += segLen
    }
    return false
}

private fun parsePngDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 24 || !matchFourCC(bytes, 12, 'I', 'H', 'D', 'R')) return null
    val w = readU32BE(bytes, 16).toInt()
    val h = readU32BE(bytes, 20).toInt()
    return if (w > 0 && h > 0) w to h else null
}

private fun parseGifDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 10) return null
    val w = readU16LE(bytes, 6)
    val h = readU16LE(bytes, 8)
    return if (w > 0 && h > 0) w to h else null
}

private fun parseBmpDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 22) return null
    val dibSize = readU32LE(bytes, 14)
    return if (dibSize == 12L) {
        val w = readU16LE(bytes, 18)
        val h = readU16LE(bytes, 20)
        if (w > 0 && h > 0) w to h else null
    } else if (bytes.size >= 26) {
        val w = readS32LE(bytes, 18)
        val h = abs(readS32LE(bytes, 22))
        if (w > 0 && h > 0) w to h else null
    } else {
        null
    }
}

private fun parseWebpDimensions(bytes: ByteArray): Pair<Int, Int>? {
    if (bytes.size < 30) return null
    return when {
        matchFourCC(bytes, 12, 'V', 'P', '8', 'X') -> {
            val w = 1 + (b(bytes, 24) or (b(bytes, 25) shl 8) or (b(bytes, 26) shl 16))
            val h = 1 + (b(bytes, 27) or (b(bytes, 28) shl 8) or (b(bytes, 29) shl 16))
            if (w > 0 && h > 0) w to h else null
        }
        matchFourCC(bytes, 12, 'V', 'P', '8', 'L') -> {
            if (b(bytes, 20) != 0x2F) return null
            val bits = readU32LE(bytes, 21).toInt()
            val w = (bits and 0x3FFF) + 1
            val h = ((bits ushr 14) and 0x3FFF) + 1
            if (w > 0 && h > 0) w to h else null
        }
        matchFourCC(bytes, 12, 'V', 'P', '8', ' ') -> {
            if (b(bytes, 23) != 0x9D || b(bytes, 24) != 0x01 || b(bytes, 25) != 0x2A) return null
            val w = readU16LE(bytes, 26) and 0x3FFF
            val h = readU16LE(bytes, 28) and 0x3FFF
            if (w > 0 && h > 0) w to h else null
        }
        else -> null
    }
}

private fun parseJpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
    var offset = 2
    while (offset + 1 < bytes.size) {
        while (offset < bytes.size && b(bytes, offset) != 0xFF) offset++
        while (offset < bytes.size && b(bytes, offset) == 0xFF) offset++
        if (offset >= bytes.size) break
        val marker = b(bytes, offset)
        offset++
        if (marker == 0xD9 || marker == 0xDA) break
        if (marker in 0xD0..0xD8 || marker == 0x01) continue
        if (offset + 1 >= bytes.size) break
        val segLen = readU16BE(bytes, offset)
        if (segLen < 2) break
        val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
        if (isSof && offset + 6 < bytes.size) {
            val h = readU16BE(bytes, offset + 3)
            val w = readU16BE(bytes, offset + 5)
            return if (w > 0 && h > 0) w to h else null
        }
        offset += segLen
    }
    return null
}

private fun b(bytes: ByteArray, idx: Int): Int = bytes[idx].toInt() and 0xFF

private fun readU16BE(bytes: ByteArray, off: Int): Int = (b(bytes, off) shl 8) or b(bytes, off + 1)

private fun readU16LE(bytes: ByteArray, off: Int): Int = b(bytes, off) or (b(bytes, off + 1) shl 8)

private fun readU32BE(bytes: ByteArray, off: Int): Long =
    (b(bytes, off).toLong() shl 24) or
        (b(bytes, off + 1).toLong() shl 16) or
        (b(bytes, off + 2).toLong() shl 8) or
        b(bytes, off + 3).toLong()

private fun readU32LE(bytes: ByteArray, off: Int): Long =
    b(bytes, off).toLong() or
        (b(bytes, off + 1).toLong() shl 8) or
        (b(bytes, off + 2).toLong() shl 16) or
        (b(bytes, off + 3).toLong() shl 24)

private fun readS32LE(bytes: ByteArray, off: Int): Int = readU32LE(bytes, off).toInt()

private fun matchFourCC(bytes: ByteArray, off: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
    b(bytes, off) == c0.code &&
        b(bytes, off + 1) == c1.code &&
        b(bytes, off + 2) == c2.code &&
        b(bytes, off + 3) == c3.code

private fun asciiFourCC(bytes: ByteArray, off: Int): String =
    charArrayOf(
        b(bytes, off).toChar(),
        b(bytes, off + 1).toChar(),
        b(bytes, off + 2).toChar(),
        b(bytes, off + 3).toChar(),
    ).concatToString()
