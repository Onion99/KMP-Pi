package pi.session

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.WRITE
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import pi.ai.ContentBlock
import pi.ai.Message
import pi.ai.StopReason
import pi.ai.ToolFailure
import pi.session.SessionLogException.Code

class JvmSessionStorageTest {
    @Test
    fun persistsUtf8JsonlAndRepairsATailAcrossReopen() = runBlocking {
        withSessionPath { path ->
            val storage = JvmSessionStorage(path)
            val log = SessionLog.create(storage, "session", "workspace", 1)
            val text = "你好😀\r\n".repeat(2000)
            val first = log.append(log.snapshot().position, "root", 2, Message.User(text))
            val second = log.append(first, "answer", 3, Message.User("answer"))
            val selected = log.setLeaf(second, "root")
            val written = Files.readString(path)
            assertTrue(written.endsWith('\n'))
            assertFalse('\r' in written)
            val records = written.trimEnd().lineSequence().map { Json.parseToJsonElement(it).jsonObject }.toList()
            assertEquals(listOf("header", "entry", "entry", "set_leaf"), records.map { it.getValue("type").jsonPrimitive.content })
            assertEquals(listOf("1", "2", "3"), records.drop(1).map { it.getValue("seq").jsonPrimitive.content })

            val complete = written.replace("\n", "\r\n").encodeToByteArray()
            val tail = """{"type":"set_leaf","seq":4,"leafId":"ans""".encodeToByteArray()
            Files.write(path, complete)
            Files.write(path, tail, APPEND)
            val ready = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path)))
            assertEquals(tail.size.toLong(), ready.discardedTailBytes)
            assertContentEquals(complete, Files.readAllBytes(path))

            val restored = ready.log.snapshot()
            assertEquals(selected, restored.position)
            assertEquals(Message.User(text), restored.activeBranch.single().payload)
            val next = ready.log.append(selected, "branch", 4, Message.User("alternate"))
            val reopened = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path)))
            assertEquals(0L, reopened.discardedTailBytes)
            assertEquals(next, reopened.log.snapshot().position)
            assertEquals(listOf("root", "branch"), reopened.log.snapshot().activeBranch.map { it.id })
        }
    }

    @Test
    fun recoversAnUnconfirmedToolWithAPartialResultAndLeavesTheToolTargetUntouched() = runBlocking {
        withSessionPath { path ->
            val log = SessionLog.create(JvmSessionStorage(path), "session", "workspace", 1)
            val target = path.resolveSibling("target.txt")
            Files.writeString(target, "original")
            try {
                val call = ContentBlock.ToolCall("write-call", "write", buildJsonObject {
                    put("path", target.toString())
                    put("content", "changed")
                })
                val assistant = Message.Assistant(listOf(call), StopReason.ToolUse)
                val intent = log.appendToolIntent(log.snapshot().position, "intent", 2, assistant)
                val committed = Files.readAllBytes(path)
                val tail = """{"type":"entry","seq":2,"id":"result","kind":"tool_result""".encodeToByteArray()
                Files.write(path, tail, APPEND)

                val restored = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path)))
                assertEquals(tail.size.toLong(), restored.discardedTailBytes)
                val snapshot = restored.log.snapshot()
                assertEquals(intent, snapshot.position)
                val projected = SessionProjector.project(snapshot)
                assertEquals(listOf(UnconfirmedToolCall("intent", call)), projected.unconfirmedToolCalls)
                assertEquals(assistant, projected.messages.first())
                val feedback = assertIs<Message.ToolResult>(projected.messages.last())
                assertEquals(call.id, feedback.toolCallId)
                assertEquals(ToolFailure.Kind.OUTCOME_UNKNOWN, feedback.failure?.kind)
                assertContentEquals(committed, Files.readAllBytes(path))
                assertEquals("original", Files.readString(target))
            } finally {
                Files.deleteIfExists(target)
            }
        }
    }

    @Test
    fun competingHandlesCommitExactlyOneAppendAndCanRetryAfterRefreshing() = runBlocking {
        withSessionPath { path ->
            val initial = SessionLog.create(JvmSessionStorage(path), "session", "workspace", 1)
            val alias = path.parent.resolve(".").resolve(path.fileName)
            val contender = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(alias))).log
            val base = initial.snapshot().position
            val results = listOf(
                async { runCatching { initial.append(base, "first", 2, Message.User("first")) } },
                async { runCatching { contender.append(base, "second", 2, Message.User("second")) } },
            ).awaitAll()
            val committed = results.single { it.isSuccess }.getOrThrow()
            val conflict = assertIs<SessionLogException>(results.single { it.isFailure }.exceptionOrNull())
            assertEquals(Code.CONFLICT, conflict.code)
            val stale = if (committed.leafId == "first") contender else initial
            assertEquals(base, stale.snapshot().position)
            assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
                stale.append(base, "still-stale", 3, Message.User("retry"))
            }.code)

            val refreshed = assertIs<SessionOpenResult.Ready>(SessionLog.open(JvmSessionStorage(path))).log
            assertEquals(committed, refreshed.snapshot().position)
            assertEquals(SessionPosition(2, "next"), refreshed.append(committed, "next", 3, Message.User("ok")))
        }
    }

    @Test
    fun usesAnOsFileLockAndNeverOverwritesAnExistingHeader() = runBlocking {
        withSessionPath { path ->
            val storage = JvmSessionStorage(path)
            assertEquals(Code.NOT_FOUND, assertFailsWith<SessionLogException> { SessionLog.open(storage) }.code)
            val log = SessionLog.create(storage, "session", "workspace", 1)
            val original = Files.readAllBytes(path)
            assertEquals(Code.ALREADY_EXISTS, assertFailsWith<SessionLogException> {
                SessionLog.create(JvmSessionStorage(path), "other", "workspace", 2)
            }.code)

            val position = log.snapshot().position
            FileChannel.open(lockPath(path), WRITE).use { channel ->
                channel.lock().use {
                    assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> {
                        log.setLeaf(position, null)
                    }.code)
                    assertEquals(Code.CONFLICT, assertFailsWith<SessionLogException> { SessionLog.open(storage) }.code)
                }
            }
            assertContentEquals(original, Files.readAllBytes(path))
            assertEquals(SessionPosition(1, "root"), log.append(position, "root", 3, Message.User("ok")))
        }
    }

    private suspend fun withSessionPath(action: suspend (Path) -> Unit) {
        val directory = Files.createTempDirectory("pi-session-")
        val file = directory.resolve("conversation.jsonl")
        try {
            action(file)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(lockPath(file))
            Files.delete(directory)
        }
    }

    private fun lockPath(file: Path) = file.resolveSibling(file.fileName.toString() + ".lock")
}
