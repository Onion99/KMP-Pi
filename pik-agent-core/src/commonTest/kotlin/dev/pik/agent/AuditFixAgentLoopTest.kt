package dev.pik.agent

import dev.pik.ai.model.AssistantMessage
import dev.pik.ai.model.KnownApi
import dev.pik.ai.model.KnownProvider
import dev.pik.ai.model.Model
import dev.pik.ai.model.StopReason
import dev.pik.ai.model.TextContent
import dev.pik.ai.model.ToolCall
import dev.pik.ai.model.UserMessage
import dev.pik.ai.stream.AssistantMessageEvent
import dev.pik.ai.stream.AssistantMessageEventStream
import dev.pik.schema.schemaObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AuditFixAgentLoopTest {
    private val model = Model(
        id = "gpt-5",
        name = "GPT-5",
        api = KnownApi.OPENAI_COMPLETIONS,
        provider = KnownProvider.OPENAI,
        baseUrl = "https://api.openai.com/v1",
    )

    @Test
    fun localCancellationInAfterToolCallKeepsLifecycleBalancedAndUpdatesContext() = runTest {
        val tool = object : AgentTool {
            override val name = "echo"
            override val label = "echo"
            override val description = "echo"
            override val parameters: JsonObject = schemaObject {}
            override suspend fun execute(
                toolCallId: String,
                params: JsonObject,
                onUpdate: suspend (AgentToolResult) -> Unit,
            ) = AgentToolResult(content = listOf(TextContent("ok")))
        }

        val events = mutableListOf<AgentEvent>()
        val context = AgentContext(messages = mutableListOf(), tools = listOf(tool))
        var finishTurnCalls = 0
        val config = AgentLoopConfig(
            model = model,
            toolExecution = ToolExecutionMode.SEQUENTIAL,
            afterToolCall = { throw CancellationException("local hook timeout") },
            finishTurn = {
                finishTurnCalls++
                AgentTurnDecision.END
            },
        )
        val streamFn: StreamFn = { m, _, _ ->
            AssistantMessageEventStream().apply {
                val msg = AssistantMessage(
                    content = listOf(
                        ToolCall(id = "tc_1", name = "echo", arguments = buildJsonObject {}),
                        ToolCall(id = "tc_2", name = "echo", arguments = buildJsonObject {}),
                    ),
                    api = m.api,
                    provider = m.provider,
                    model = m.id,
                    stopReason = StopReason.TOOL_USE,
                )
                push(AssistantMessageEvent.Done(StopReason.TOOL_USE, msg))
                end(msg)
            }
        }

        assertFailsWith<CancellationException> {
            runAgentLoop(
                prompts = listOf(UserMessage("go").toAgentMessage()),
                context = context,
                config = config,
                streamFn = streamFn,
                emit = { events += it },
            )
        }

        assertEquals(1, events.count { it is AgentEvent.AgentStart })
        assertEquals(1, events.count { it is AgentEvent.AgentEnd }, "Must emit paired AgentEnd: $events")
        assertEquals(1, events.count { it is AgentEvent.TurnStart })
        assertEquals(1, events.count { it is AgentEvent.TurnEnd }, "Must emit paired TurnEnd: $events")
        assertEquals(2, events.count { it is AgentEvent.ToolExecutionStart })
        assertEquals(2, events.count { it is AgentEvent.ToolExecutionEnd })
        assertEquals(
            events.count { it is AgentEvent.MessageStart },
            events.count { it is AgentEvent.MessageEnd },
            "MessageStart/MessageEnd must be balanced",
        )
        assertEquals(1, finishTurnCalls, "finishTurn must still be invoked on local cancel")

        val agentEnd = events.last { it is AgentEvent.AgentEnd } as AgentEvent.AgentEnd
        val toolResultsInEnd = agentEnd.messages.mapNotNull { it.asToolResultOrNull() }
        assertEquals(listOf("tc_1", "tc_2"), toolResultsInEnd.map { it.toolCallId })
        assertTrue(toolResultsInEnd.all { it.isError })
    }
}
