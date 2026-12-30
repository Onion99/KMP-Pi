package dev.pik.mcp

import dev.pik.mcp.client.McpClient
import dev.pik.mcp.client.McpClientOptions
import dev.pik.mcp.protocol.JsonRpcRequest
import dev.pik.mcp.protocol.JsonRpcSuccessResponse
import dev.pik.mcp.protocol.LATEST_PROTOCOL_VERSION
import dev.pik.mcp.protocol.McpContentBlock
import dev.pik.mcp.protocol.encodeJsonRpcMessageToString
import dev.pik.mcp.protocol.parseJsonRpcMessage
import dev.pik.mcp.transport.StdioTransportOptions
import dev.pik.mcp.transport.createStdioTransport
import dev.pik.mcp.transport.resolveJvmStdioCommand
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Tiny child-process stdio MCP server invoked by [JvmStdioTransportTest] to verify real OS pipe framing.
 */
object MockStdioMcpServer {
    @JvmStatic
    fun main(args: Array<String>) {
        val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val msg = parseJsonRpcMessage(line)
            if (msg is JsonRpcRequest) {
                val response = when (msg.method) {
                    "initialize" -> JsonRpcSuccessResponse(
                        msg.id,
                        buildJsonObject {
                            put("protocolVersion", LATEST_PROTOCOL_VERSION)
                            put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                            put("serverInfo", buildJsonObject { put("name", "jvm-stdio-mock"); put("version", "1.0") })
                        },
                    )
                    "tools/list" -> JsonRpcSuccessResponse(
                        msg.id,
                        buildJsonObject {
                            put("tools", buildJsonArray {
                                add(buildJsonObject {
                                    put("name", "echo")
                                    put("description", "Echoes message")
                                    put("inputSchema", buildJsonObject {
                                        put("type", "object")
                                        put("properties", buildJsonObject {
                                            put("msg", buildJsonObject { put("type", "string") })
                                        })
                                    })
                                })
                            })
                        },
                    )
                    "tools/call" -> {
                        val txt = msg.params?.get("arguments")?.jsonObject?.get("msg")?.jsonPrimitive?.contentOrNull.orEmpty()
                        JsonRpcSuccessResponse(
                            msg.id,
                            buildJsonObject {
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "stdio-echo:$txt")
                                    })
                                })
                            },
                        )
                    }
                    else -> JsonRpcSuccessResponse(msg.id, buildJsonObject {})
                }
                println(encodeJsonRpcMessageToString(response))
                System.out.flush()
            }
        }
    }
}

class JvmStdioTransportTest {
    @Test
    fun connectsAndCallsRealSubprocessStdioMcpServer() = runBlocking {
        val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + "java").absolutePath
        val classpath = System.getProperty("java.class.path")
        val transport = createStdioTransport(
            StdioTransportOptions(
                command = javaBin,
                args = listOf("-cp", classpath, MockStdioMcpServer::class.java.name),
            ),
        )
        val client = McpClient(McpClientOptions(requestTimeoutMs = 15_000L))
        try {
            client.connect(transport)
            assertEquals("jvm-stdio-mock", client.serverInfo?.name)
            val tools = client.listTools()
            assertEquals(listOf("echo"), tools.map { it.name })
            val res = client.callTool("echo", buildJsonObject { put("msg", "hello-pipe") })
            assertEquals("stdio-echo:hello-pipe", (res.content.first() as McpContentBlock.Text).text)
        } finally {
            client.close()
        }
    }

    @Test
    fun resolvesAndLaunchesWindowsCmdWrapperOnPath() = runBlocking {
        val isWin = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        if (!isWin) return@runBlocking

        val tmpDir = Files.createTempDirectory("pik-mcp-cmd-test-").toFile()
        try {
            val javaBin = File(System.getProperty("java.home"), "bin" + File.separator + "java.exe").absolutePath
            val classpath = System.getProperty("java.class.path")
            val cmdFile = File(tmpDir, "mock-mcp-srv.cmd")
            cmdFile.writeText("@echo off\r\n\"$javaBin\" -cp \"$classpath\" ${MockStdioMcpServer::class.java.name}\r\n")

            val pathEnv = tmpDir.absolutePath + File.pathSeparator + System.getenv("PATH").orEmpty()
            val resolved = resolveJvmStdioCommand("mock-mcp-srv", null, mapOf("PATH" to pathEnv))
            assertTrue(resolved.equals(cmdFile.absolutePath, ignoreCase = true), "Expected .cmd resolution on PATH, got: $resolved")

            val transport = createStdioTransport(
                StdioTransportOptions(
                    command = "mock-mcp-srv",
                    args = emptyList(),
                    env = mapOf("PATH" to pathEnv),
                ),
            )
            val client = McpClient(McpClientOptions(requestTimeoutMs = 15_000L))
            try {
                client.connect(transport)
                assertEquals("jvm-stdio-mock", client.serverInfo?.name)
                val res = client.callTool("echo", buildJsonObject { put("msg", "via-cmd") })
                assertEquals("stdio-echo:via-cmd", (res.content.first() as McpContentBlock.Text).text)
            } finally {
                client.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
