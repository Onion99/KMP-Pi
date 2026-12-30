package dev.pik.coding

import dev.pik.ai.model.ImageContent
import dev.pik.coding.platform.defaultFileSystem
import dev.pik.coding.platform.normalizeImageForModel
import dev.pik.coding.resources.LoadedAttachment
import dev.pik.coding.resources.detectImageMimeTypeFromBytes
import dev.pik.coding.resources.loadMultimodalFile
import dev.pik.coding.tools.ReadTool
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.Random
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class JvmImageNormalizationTest {
    private fun encodeBuffered(width: Int, height: Int, format: String, noisy: Boolean = false, alpha: Boolean = false): ByteArray {
        val type = if (alpha && format == "png") BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val img = BufferedImage(width, height, type)
        val g = img.createGraphics()
        try {
            g.color = Color(30, 80, 140)
            g.fillRect(0, 0, width, height)
            g.color = Color(240, 200, 60)
            g.fillOval(width / 6, height / 6, width / 2, height / 2)
        } finally {
            g.dispose()
        }
        if (noisy) {
            val rnd = Random(42L)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val rgb = (0xFF shl 24) or (rnd.nextInt(256) shl 16) or (rnd.nextInt(256) shl 8) or rnd.nextInt(256)
                    img.setRGB(x, y, rgb)
                }
            }
        }
        val out = ByteArrayOutputStream()
        assertTrue(ImageIO.write(img, format, out), "Failed to encode $format")
        return out.toByteArray()
    }

    @Test
    fun convertsBmpToPngDownscalesOversizedImagesAndCompressesByteHeavyImages() {
        // 1. Small valid PNG takes zero-copy fast path
        val smallPng = encodeBuffered(320, 200, "png")
        val fast = assertNotNull(normalizeImageForModel(smallPng, "image/png"))
        assertEquals("image/png", fast.mimeType)
        assertEquals(320, fast.width)
        assertEquals(200, fast.height)
        assertFalse(fast.wasResized)
        assertFalse(fast.wasConverted)
        assertTrue(smallPng.contentEquals(fast.bytes))

        // 2. BMP converts cleanly to PNG
        val bmpBytes = encodeBuffered(400, 240, "bmp")
        assertEquals("image/bmp", detectImageMimeTypeFromBytes(bmpBytes))
        val converted = assertNotNull(normalizeImageForModel(bmpBytes, "image/bmp"))
        assertEquals("image/png", converted.mimeType)
        assertEquals("image/png", detectImageMimeTypeFromBytes(converted.bytes))
        assertEquals(400, converted.width)
        assertEquals(240, converted.height)
        assertTrue(converted.wasConverted)
        assertFalse(converted.wasResized)

        // 3. Oversized 3000x2000 PNG downscales proportionally to <= 2000px
        val hugePng = encodeBuffered(3000, 2000, "png")
        val resized = assertNotNull(normalizeImageForModel(hugePng, "image/png", maxDimension = 2000))
        assertTrue(resized.wasResized)
        assertEquals(2000, resized.width)
        assertEquals(1333, resized.height)
        assertEquals(3000, resized.originalWidth)
        assertEquals(2000, resized.originalHeight)
        assertEquals("image/png", detectImageMimeTypeFromBytes(resized.bytes))

        // 4. High-entropy alpha PNG exceeding tight maxBytes falls back cleanly to flattened JPEG
        val noisyPng = encodeBuffered(800, 600, "png", noisy = true, alpha = true)
        assertTrue(noisyPng.size > 200_000, "Noisy PNG should exceed test cap (got ${noisyPng.size})")
        val compressed = assertNotNull(normalizeImageForModel(noisyPng, "image/png", maxDimension = 2000, maxBytes = 150_000))
        assertTrue(compressed.bytes.size <= 150_000, "Compressed image must fit maxBytes (got ${compressed.bytes.size})")
        assertEquals("image/jpeg", compressed.mimeType)
        assertEquals("image/jpeg", detectImageMimeTypeFromBytes(compressed.bytes))
    }

    @Test
    fun loadMultimodalFileAndReadToolConvertBmpAndResizeLargeScreenshotsEndToEnd() = runTest {
        val dir = Files.createTempDirectory("pik-multimodal-test")
        try {
            val bmpFile = dir.resolve("capture.bmp")
            Files.write(bmpFile, encodeBuffered(256, 128, "bmp"))

            val hugeFile = dir.resolve("4k-screen.png")
            Files.write(hugeFile, encodeBuffered(2600, 1300, "png"))

            val fs = defaultFileSystem()
            val bmpLoaded = assertIs<LoadedAttachment.Image>(loadMultimodalFile(bmpFile.toString(), dir.toString(), fs))
            assertEquals("image/png", bmpLoaded.imageContent.mimeType)
            assertTrue(bmpLoaded.wasConverted)
            assertEquals("image/png", detectImageMimeTypeFromBytes(Base64.decode(bmpLoaded.imageContent.data)))

            val readTool = ReadTool(cwd = dir.toString(), fs = fs)
            val bmpToolRes = readTool.execute("tc1", buildJsonObject { put("path", "capture.bmp") }) {}
            val bmpImg = assertIs<ImageContent>(bmpToolRes.content.filterIsInstance<ImageContent>().single())
            assertEquals("image/png", bmpImg.mimeType)

            val hugeToolRes = readTool.execute("tc2", buildJsonObject { put("path", "4k-screen.png") }) {}
            val hugeImg = assertIs<ImageContent>(hugeToolRes.content.filterIsInstance<ImageContent>().single())
            assertEquals("image/png", hugeImg.mimeType)
            assertEquals("true", hugeToolRes.details?.jsonObject?.get("resized")?.toString())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
