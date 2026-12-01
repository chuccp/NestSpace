package com.coke.nestspace.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantPresentationTest {

    @Test
    fun mainAgentPreservesVisibleAppInAutoMode() {
        assertEquals(
            AssistantPresentation.VISIBLE,
            assistantPresentation(mainContext(), currentlyMirrored = false)
        )
    }

    @Test
    fun mainAgentKeepsNewAppMirroredInAutoMode() {
        assertEquals(
            AssistantPresentation.HEADLESS,
            assistantPresentation(mainContext(), currentlyMirrored = true)
        )
    }

    @Test
    fun workerCannotKeepVisibleApp() {
        assertEquals(
            AssistantPresentation.HEADLESS,
            assistantPresentation(workerContext(), currentlyMirrored = false)
        )
    }

    @Test
    fun onlyMainAgentOrUserHonorsExplicitVisibleMode() {
        assertEquals(
            AssistantPresentation.VISIBLE,
            assistantPresentation(
                mainContext(ContainerDisplayMode.VISIBLE),
                currentlyMirrored = true
            )
        )
        assertEquals(
            AssistantPresentation.HEADLESS,
            assistantPresentation(
                workerContext(ContainerDisplayMode.VISIBLE),
                currentlyMirrored = false
            )
        )
    }

    @Test
    fun mirrorAndBackgroundAlwaysUseMirror() {
        assertEquals(
            AssistantPresentation.HEADLESS,
            assistantPresentation(
                mainContext(ContainerDisplayMode.MIRROR),
                currentlyMirrored = false
            )
        )
        assertEquals(
            AssistantPresentation.HEADLESS,
            assistantPresentation(
                mainContext(ContainerDisplayMode.BACKGROUND),
                currentlyMirrored = false
            )
        )
    }

    private fun mainContext(
        displayMode: ContainerDisplayMode = ContainerDisplayMode.AUTO
    ) = ToolContext(
        sessionId = "session",
        caller = Caller.LOCAL_AGENT,
        displayMode = displayMode,
        agentKey = "main"
    )

    private fun workerContext(
        displayMode: ContainerDisplayMode = ContainerDisplayMode.AUTO
    ) = ToolContext(
        sessionId = "session",
        caller = Caller.LOCAL_AGENT,
        displayMode = displayMode,
        agentKey = "worker"
    )
}
