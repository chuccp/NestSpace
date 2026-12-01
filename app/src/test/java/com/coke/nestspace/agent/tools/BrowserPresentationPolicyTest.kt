package com.coke.nestspace.agent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPresentationPolicyTest {

    @Test
    fun localAgentAlwaysUsesHeadlessBrowserPreview() {
        assertTrue(effectiveHeadless(Caller.LOCAL_AGENT, requested = false))
        assertTrue(effectiveHeadless(Caller.LOCAL_AGENT, requested = true))
        assertFalse(effectiveHeadless(Caller.REMOTE_MCP, requested = false))
        assertTrue(effectiveHeadless(Caller.REMOTE_MCP, requested = true))
    }
}
