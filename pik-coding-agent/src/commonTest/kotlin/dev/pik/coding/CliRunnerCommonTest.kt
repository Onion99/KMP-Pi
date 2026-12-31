package dev.pik.coding

import dev.pik.coding.cli.AuthTerminal
import dev.pik.coding.cli.CliHost
import dev.pik.coding.cli.PIK_VERSION
import dev.pik.coding.cli.runCli
import dev.pik.coding.cli.runCliFastOrNull
import dev.pik.coding.i18n.PikI18n
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CliRunnerCommonTest {

    private class FakeCliHost(
        override val isInteractiveTty: Boolean = false,
        private val pipedStdin: String = "",
    ) : CliHost {
        val stdout = StringBuilder()
        val stderr = StringBuilder()

        override val authTerminal: AuthTerminal = object : AuthTerminal {
            override val isInteractive: Boolean get() = isInteractiveTty
            override fun stdout(text: String) {
                stdout.append(text)
            }
            override fun stderr(text: String) {
                stderr.append(text)
            }
            override suspend fun readLine(prompt: String): String? = null
            override suspend fun readSecret(prompt: String): String? = null
            override fun openBrowser(url: String): Boolean = false
        }

        override fun writeStdout(text: String) {
            stdout.append(text)
        }

        override fun writeStderr(text: String) {
            stderr.append(text)
        }

        override suspend fun readInteractiveLine(): String? = null
        override suspend fun readStdinLine(): String? = null
        override suspend fun readPipedStdinText(maxBytes: Int): String = pipedStdin
    }

    @Test
    fun fastPathHandlesVersionHelpSubcommandsAndErrorsAcrossAllTargets() {
        val prev = PikI18n.state
        try {
            val vHost = FakeCliHost()
            assertEquals(0, runCliFastOrNull(listOf("--version"), vHost))
            assertEquals("pik $PIK_VERSION\n", vHost.stdout.toString())

            val enHelpHost = FakeCliHost()
            assertEquals(0, runCliFastOrNull(listOf("--lang", "en", "--help"), enHelpHost))
            assertTrue("UI language" in enHelpHost.stdout.toString())

            val zhHelpHost = FakeCliHost()
            assertEquals(0, runCliFastOrNull(listOf("--lang", "zh", "--help"), zhHelpHost))
            assertTrue("界面语言" in zhHelpHost.stdout.toString())

            for (sub in listOf("auth", "cli", "mcp", "loop")) {
                val subHost = FakeCliHost()
                assertEquals(0, runCliFastOrNull(listOf(sub, "--lang", "en", "help"), subHost))
                assertTrue(subHost.stdout.isNotEmpty(), "Expected help output for subcommand $sub")
            }

            val errHost = FakeCliHost()
            assertEquals(1, runCliFastOrNull(listOf("--definitely-unknown-option"), errHost))
            assertTrue("Unknown option" in errHost.stderr.toString())

            val slowHost = FakeCliHost()
            assertNull(runCliFastOrNull(listOf("--demo", "--mode", "text", "hi"), slowHost))
        } finally {
            PikI18n.restoreState(prev.locale, prev.setting)
        }
    }

    @Test
    fun runCliExecutesOfflineDemoPrintModeAcrossAllTargets() = runTest {
        val prev = PikI18n.state
        try {
            val host = FakeCliHost(isInteractiveTty = false)
            val code = runCli(
                args = listOf(
                    "--demo",
                    "--no-session",
                    "--no-mcp",
                    "--no-tools",
                    "--no-skills",
                    "--no-prompt-templates",
                    "--no-context-files",
                    "--mode",
                    "text",
                    "--lang",
                    "en",
                    "hello desktop",
                ),
                host = host,
            )
            assertEquals(0, code, "Expected exit code 0, stderr=${host.stderr}")
            assertTrue("Pik Offline Demo" in host.stdout.toString(), "Expected demo output, got:\n${host.stdout}")
            assertTrue("hello desktop" in host.stdout.toString(), "Expected echoed prompt, got:\n${host.stdout}")
        } finally {
            PikI18n.restoreState(prev.locale, prev.setting)
        }
    }
}
