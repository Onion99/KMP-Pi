package dev.pik.coding

import dev.pik.coding.cli.PIK_VERSION
import dev.pik.coding.cli.runCli
import dev.pik.coding.i18n.EnStrings
import dev.pik.coding.i18n.PikI18n
import dev.pik.coding.i18n.PikLocale
import dev.pik.coding.i18n.ZhStrings
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PikI18nConcurrencyAndCliTest {

    @Test
    fun atomicLocaleSnapshotHasZeroTornReadsUnderMultiThreadContention() {
        val prev = PikI18n.state
        val stop = AtomicBoolean(false)
        val torn = AtomicInteger(0)
        val nonMonotonic = AtomicInteger(0)
        val ready = CountDownLatch(5)
        val start = CountDownLatch(1)
        try {
            // Initialize to explicit (EN, "en") so initial "auto" setting is not confused with a torn read
            PikI18n.setLocale(PikLocale.EN)
            val writer = Thread({
                ready.countDown()
                start.await()
                var flip = false
                while (!stop.get()) {
                    flip = !flip
                    PikI18n.setLocale(if (flip) PikLocale.ZH else PikLocale.EN)
                }
            }, "pik-i18n-writer")
            val readers = (1..4).map { idx ->
                Thread({
                    ready.countDown()
                    start.await()
                    var lastVer = -1L
                    repeat(200_000) {
                        val snap = PikI18n.state
                        val expectedStrings = if (snap.locale == PikLocale.ZH) ZhStrings else EnStrings
                        if (snap.locale.tag != snap.setting || snap.strings !== expectedStrings) {
                            torn.incrementAndGet()
                        }
                        if (snap.version < lastVer) {
                            nonMonotonic.incrementAndGet()
                        }
                        lastVer = snap.version
                    }
                }, "pik-i18n-reader-$idx")
            }
            writer.start()
            readers.forEach { it.start() }
            ready.await()
            start.countDown()
            readers.forEach { it.join() }
            stop.set(true)
            writer.join()
            assertEquals(0, torn.get(), "PikI18n.state must never expose a torn (locale, setting, strings) tuple")
            assertEquals(0, nonMonotonic.get(), "PikI18n.state.version must be monotonically non-decreasing per thread")
        } finally {
            PikI18n.restoreState(prev.locale, prev.setting)
        }
    }

    private fun captureCliRun(args: List<String>): Pair<Int, String> {
        val origOut = System.out
        val origErr = System.err
        val outBuf = ByteArrayOutputStream(4096)
        System.setOut(PrintStream(outBuf, true, StandardCharsets.UTF_8.name()))
        System.setErr(PrintStream(ByteArrayOutputStream(), true, StandardCharsets.UTF_8.name()))
        return try {
            val code = runBlocking { runCli(args) }
            code to outBuf.toString(StandardCharsets.UTF_8.name())
        } finally {
            System.setOut(origOut)
            System.setErr(origErr)
        }
    }

    @Test
    fun cliEarlyPathsHonorAgentDirSubcommandLangAndPriority() {
        val prev = PikI18n.state
        val zhDir = Files.createTempDirectory("pik-cli-zh-").toFile()
        val enDir = Files.createTempDirectory("pik-cli-en-").toFile()
        try {
            File(zhDir, "settings.json").writeText("""{"language":"zh"}""", StandardCharsets.UTF_8)
            File(enDir, "settings.json").writeText("""{"language":"en"}""", StandardCharsets.UTF_8)

            // 1. --version prints version cleanly
            val (vCode, vOut) = captureCliRun(listOf("--version"))
            assertEquals(0, vCode)
            assertTrue("pik $PIK_VERSION" in vOut)

            // 2. --agent-dir zh --help honors settings.json (beats PIK_LANG=en set in Gradle test env!)
            val (hZhCode, hZhOut) = captureCliRun(listOf("--agent-dir", zhDir.absolutePath, "--help"))
            assertEquals(0, hZhCode)
            assertTrue("界面语言" in hZhOut, "settings.json=zh must beat PIK_LANG=en:\n$hZhOut")

            // 3. Explicit --lang en overrides settings.json=zh
            val (hEnCode, hEnOut) = captureCliRun(listOf("--agent-dir", zhDir.absolutePath, "--lang", "en", "--help"))
            assertEquals(0, hEnCode)
            assertTrue("UI language" in hEnOut, "--lang en must override settings.json=zh:\n$hEnOut")

            // 4. Subcommand `pik auth --lang zh help` overrides settings.json=en
            val (aCode, aOut) = captureCliRun(listOf("--agent-dir", enDir.absolutePath, "auth", "--lang", "zh", "help"))
            assertEquals(0, aCode)
            assertTrue("管理服务商认证" in aOut, "auth --lang zh help must output Chinese help:\n$aOut")

            // 5. Subcommand `pik --lang zh cli help` and `pik loop --lang=zh help`
            val (cCode, cOut) = captureCliRun(listOf("--lang", "zh", "cli", "help"))
            assertEquals(0, cCode)
            assertTrue("管理本地订阅制 CLI 后端" in cOut)

            val (lCode, lOut) = captureCliRun(listOf("loop", "--lang=zh", "help"))
            assertEquals(0, lCode)
            assertTrue("自主循环编排" in lOut)
        } finally {
            PikI18n.restoreState(prev.locale, prev.setting)
            zhDir.deleteRecursively()
            enDir.deleteRecursively()
        }
    }
}
