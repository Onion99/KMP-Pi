package dev.pi.cli

import dev.pi.cli.process.LineProcessOptions
import dev.pi.cli.process.spawnStdioLineProcess
import dev.pi.cli.process.unwrapWindowsNpmCmdShim
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public object Utf8EchoTestSubprocess {
    @JvmStatic
    public fun main(args: Array<String>) {
        val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
        val writer = PrintWriter(OutputStreamWriter(System.out, StandardCharsets.UTF_8), true)
        System.err.println("stderr-banner-ok")
        val line = reader.readLine()
        if (line != null) {
            writer.println("ECHO:$line")
        }
    }
}

class JvmStdioLineProcessTest {

    @Test
    fun unwrapWindowsNpmCmdShimExtractsNodeAndJsEntry() {
        val tmpDir = Files.createTempDirectory("pi-shim-test").toFile()
        try {
            val jsDir = File(tmpDir, "node_modules/@openai/codex/bin")
            jsDir.mkdirs()
            val jsFile = File(jsDir, "codex.js")
            jsFile.writeText("console.log('ok');")
            val fakeNode = File(tmpDir, "node.exe")
            fakeNode.writeText("")
            val cmdFile = File(tmpDir, "codex.cmd")
            cmdFile.writeText(
                """
                @ECHO off
                IF EXIST "%dp0%\node.exe" (
                  SET "_prog=%dp0%\node.exe"
                )
                endLocal & goto #_undefined_# 2>NUL || title %COMSPEC% & "%_prog%"  "%dp0%\node_modules\@openai\codex\bin\codex.js" %*
                """.trimIndent(),
            )
            val unwrapped = unwrapWindowsNpmCmdShim(cmdFile, emptyMap())
            assertNotNull(unwrapped)
            assertEquals(2, unwrapped.size)
            assertEquals(fakeNode.absolutePath, unwrapped[0])
            assertEquals(jsFile.absolutePath, unwrapped[1])
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun realJvmSubprocessStreamsUtf8LinesAndClosesCleanly() = runBlocking {
        val javaHome = System.getProperty("java.home")
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val javaBin = File(javaHome, if (isWin) "bin/java.exe" else "bin/java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val debugLines = mutableListOf<String>()

        val proc = spawnStdioLineProcess(
            LineProcessOptions(
                command = javaBin,
                args = listOf(
                    "-Dfile.encoding=UTF-8",
                    "-cp",
                    classpath,
                    Utf8EchoTestSubprocess::class.java.name,
                ),
                debugLogSink = { dir, l -> debugLines += "$dir $l" },
            ),
        )
        try {
            proc.writeLine("你好-KMP-Pi-🚀")
            val echoed = proc.readLine()
            assertEquals("ECHO:你好-KMP-Pi-🚀", echoed)
            val code = proc.exitCode.await()
            assertEquals(0, code)
            assertTrue(debugLines.any { it.startsWith("-> ") })
            assertTrue(debugLines.any { it.startsWith("<- ") })
        } finally {
            proc.close()
            assertFalse(proc.isAlive)
        }
    }
}
