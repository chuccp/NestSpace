package com.coke.nestspace.agent.session

import com.coke.nestspace.agent.sdk.AgentChatBlock
import com.coke.nestspace.agent.sdk.AgentChatMessage
import com.coke.nestspace.agent.sdk.AgentChatRole
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentChatJsonCodecTest {
    @Test
    fun roundTripsTextAndToolBlocks() {
        val message = AgentChatMessage(
            AgentChatRole.ASSISTANT,
            listOf(
                AgentChatBlock.Text("checking"),
                AgentChatBlock.ToolUse(
                    "call-1",
                    "ui_observe",
                    JSONObject().put("include_screenshot", false)
                ),
                AgentChatBlock.ToolResult("call-1", "ok", false)
            )
        )

        val decoded = AgentChatJsonCodec.decode(
            AgentChatJsonCodec.encode(message)
        )

        assertEquals(AgentChatRole.ASSISTANT, decoded.role)
        assertEquals("checking", decoded.text)
        assertEquals(3, decoded.blocks.size)
        assertTrue(decoded.blocks[1] is AgentChatBlock.ToolUse)
        assertTrue(decoded.blocks[2] is AgentChatBlock.ToolResult)
        assertEquals(
            false,
            (decoded.blocks[1] as AgentChatBlock.ToolUse)
                .input.getBoolean("include_screenshot")
        )
    }
}
