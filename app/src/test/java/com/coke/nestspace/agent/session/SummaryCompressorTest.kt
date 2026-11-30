package com.coke.nestspace.agent.session

import com.coke.nestspace.agent.sdk.AgentChatBlock
import com.coke.nestspace.agent.sdk.AgentChatInput
import com.coke.nestspace.agent.sdk.AgentChatMessage
import com.coke.nestspace.agent.sdk.AgentChatResponse
import com.coke.nestspace.agent.sdk.AgentChatRole
import com.coke.nestspace.agent.sdk.AgentChatService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class SummaryCompressorTest {
    @Test
    fun compressesOnlyOldPrefixAndKeepsRecentMessages() = runBlocking {
        var request: AgentChatInput? = null
        val service = AgentChatService { input ->
            request = input
            AgentChatResponse(
                blocks = listOf(AgentChatBlock.Text("condensed facts"))
            )
        }
        val compressor = SummaryCompressor(service)
        val messages = (0 until 10).map { index ->
            StoredAgentMessage(
                id = index.toLong(),
                sessionId = "session-1",
                start = index.toLong(),
                offset = 1,
                message = AgentChatMessage(
                    if (index % 2 == 0) AgentChatRole.USER else AgentChatRole.ASSISTANT,
                    listOf(AgentChatBlock.Text("x".repeat(240)))
                ),
                commandId = null,
                createdAt = 1
            )
        }

        val candidate = compressor.compress(
            SummaryCompressionInput(
                session = session(),
                previousSummary = null,
                messages = messages,
                systemPrompt = "system",
                tools = emptyList(),
                maxOutputTokens = 20,
                contextBudgetTokens = 400,
                model = "test"
            )
        )

        assertNotNull(candidate)
        assertTrue(candidate!!.start >= 5)
        assertTrue(candidate.resultTokens < 400)
        assertEquals("compression", request?.purpose)
        assertTrue(request?.tools?.isEmpty() == true)
    }

    @Test
    fun belowBudgetDoesNotCallModel() = runBlocking {
        var calls = 0
        val compressor = SummaryCompressor(
            AgentChatService {
                calls++
                AgentChatResponse(listOf(AgentChatBlock.Text("unused")))
            }
        )
        val candidate = compressor.compress(
            SummaryCompressionInput(
                session = session(),
                previousSummary = null,
                messages = listOf(
                    StoredAgentMessage(
                        1,
                        "session-1",
                        0,
                        1,
                        AgentChatMessage(
                            AgentChatRole.USER,
                            listOf(AgentChatBlock.Text("hi"))
                        ),
                        null,
                        1
                    )
                ),
                systemPrompt = "system",
                tools = emptyList(),
                maxOutputTokens = 20,
                contextBudgetTokens = 2_000,
                model = "test"
            )
        )

        assertNull(candidate)
        assertEquals(0, calls)
    }

    @Test
    fun previousSummaryCountsTowardCompressionWatermark() = runBlocking {
        var calls = 0
        val compressor = SummaryCompressor(
            AgentChatService {
                calls++
                AgentChatResponse(listOf(AgentChatBlock.Text("merged summary")))
            }
        )
        val candidate = compressor.compress(
            SummaryCompressionInput(
                session = session(watermark = 0),
                previousSummary = AgentChatMessage(
                    AgentChatRole.USER,
                    listOf(AgentChatBlock.Text("旧".repeat(600)))
                ),
                messages = listOf(
                    stored(0, AgentChatRole.USER, "first"),
                    stored(1, AgentChatRole.ASSISTANT, "second")
                ),
                systemPrompt = "system",
                tools = emptyList(),
                maxOutputTokens = 20,
                contextBudgetTokens = 500,
                model = "test"
            )
        )

        assertNotNull(candidate)
        assertEquals(1, calls)
        assertTrue(candidate!!.sourceTokens > 500)
    }

    @Test
    fun keepsToolUseAndToolResultOnTheSameSideOfBoundary() = runBlocking {
        val compressor = SummaryCompressor(
            AgentChatService {
                AgentChatResponse(listOf(AgentChatBlock.Text("tool summary")))
            }
        )
        val messages = listOf(
            stored(0, AgentChatRole.USER, "before"),
            StoredAgentMessage(
                id = 1,
                sessionId = "session-1",
                start = 1,
                offset = 1,
                message = AgentChatMessage(
                    AgentChatRole.ASSISTANT,
                    listOf(
                        AgentChatBlock.ToolUse(
                            "call-1",
                            "test_tool",
                            JSONObject()
                        )
                    )
                ),
                commandId = null,
                createdAt = 1
            ),
            StoredAgentMessage(
                id = 2,
                sessionId = "session-1",
                start = 2,
                offset = 1,
                message = AgentChatMessage(
                    AgentChatRole.USER,
                    listOf(AgentChatBlock.ToolResult("call-1", "result", false))
                ),
                commandId = null,
                createdAt = 1
            ),
            stored(3, AgentChatRole.ASSISTANT, "after")
        )

        val candidate = compressor.compress(
            SummaryCompressionInput(
                session = session(watermark = 2_000),
                previousSummary = null,
                messages = messages,
                systemPrompt = "system",
                tools = emptyList(),
                maxOutputTokens = 20,
                contextBudgetTokens = 400,
                model = "test"
            )
        )

        assertNotNull(candidate)
        assertTrue(candidate!!.start >= 3)
    }

    private fun stored(
        start: Long,
        role: AgentChatRole,
        text: String
    ) = StoredAgentMessage(
        id = start,
        sessionId = "session-1",
        start = start,
        offset = 1,
        message = AgentChatMessage(
            role,
            listOf(AgentChatBlock.Text(text))
        ),
        commandId = null,
        createdAt = 1
    )

    private fun session(watermark: Int = 500) = AgentSessionRecord(
        sessionId = "session-1",
        agentKey = "main",
        kind = AgentSessionKind.MAIN,
        retention = AgentSessionRetention.DURABLE,
        lane = "main",
        ownerId = "local",
        conversationId = "session-1",
        taskId = null,
        parentSessionId = null,
        creatorSessionId = null,
        source = "assistant",
        title = "test",
        state = AgentSessionState.RUNNING,
        compression = AgentCompressionSnapshot(
            contentJson = null,
            role = "user",
            start = 0,
            sourceTokens = null,
            resultTokens = null,
            watermark = watermark,
            model = null,
            provider = null,
            version = 0,
            updatedAt = null
        ),
        nextMessageStart = 10,
        lastReadStart = 0,
        draftText = null,
        draftUpdatedAt = null,
        archived = false,
        activeMain = true,
        createdAt = 1,
        updatedAt = 1
    )
}
