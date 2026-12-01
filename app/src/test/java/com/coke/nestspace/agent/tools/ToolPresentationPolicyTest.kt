package com.coke.nestspace.agent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolPresentationPolicyTest {

    @Test
    fun onlyMainAgentOrUserMayRequestFullscreenApp() {
        assertTrue(
            canOpenAppFullscreen(
                ToolContext("session", Caller.LOCAL_AGENT, agentKey = "main")
            )
        )
        assertFalse(
            canOpenAppFullscreen(
                ToolContext("session", Caller.LOCAL_AGENT, agentKey = "worker")
            )
        )
        assertFalse(
            canOpenAppFullscreen(
                ToolContext("session", Caller.LOCAL_AGENT, agentKey = "screen-reader")
            )
        )
        assertFalse(canOpenAppFullscreen(ToolContext("session", Caller.REMOTE_MCP)))
        assertTrue(canOpenAppFullscreen(ToolContext("session", Caller.USER)))
    }
}
