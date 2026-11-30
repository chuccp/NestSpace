package com.coke.nestspace.agent.session

import com.coke.nestspace.agent.sdk.AgentChatMessage

enum class AgentSessionKind {
    MAIN,
    SCREEN_READER,
    WORKER
}

enum class AgentSessionRetention {
    DURABLE,
    EPHEMERAL
}

enum class AgentSessionState {
    IDLE,
    QUEUED,
    RUNNING,
    WAITING_FOR_USER,
    STOPPING,
    FAILED,
    CANCELLED,
    INTERRUPTED;

    val isBusy: Boolean
        get() = this == QUEUED ||
            this == RUNNING ||
            this == WAITING_FOR_USER ||
            this == STOPPING
}

data class AgentCompressionSnapshot(
    val contentJson: String?,
    val role: String,
    val start: Long,
    val sourceTokens: Int?,
    val resultTokens: Int?,
    val watermark: Int,
    val model: String?,
    val provider: String?,
    val version: Long,
    val updatedAt: Long?
) {
    val hasSummary: Boolean get() = !contentJson.isNullOrBlank()
}

data class AgentSessionRecord(
    val sessionId: String,
    val agentKey: String,
    val kind: AgentSessionKind,
    val retention: AgentSessionRetention,
    val lane: String,
    val ownerId: String,
    val conversationId: String?,
    val taskId: String?,
    val parentSessionId: String?,
    val creatorSessionId: String?,
    val source: String,
    val title: String,
    val state: AgentSessionState,
    val compression: AgentCompressionSnapshot,
    val nextMessageStart: Long,
    val lastReadStart: Long,
    val draftText: String?,
    val draftUpdatedAt: Long?,
    val archived: Boolean,
    val activeMain: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)

data class StoredAgentMessage(
    val id: Long,
    val sessionId: String,
    val start: Long,
    val offset: Long,
    val message: AgentChatMessage,
    val commandId: String?,
    val createdAt: Long
) {
    val end: Long get() = start + offset
}

data class AgentMessageCursor(
    val sessionId: String,
    val start: Long
)

data class AgentMessagePage(
    val messages: List<StoredAgentMessage>,
    val nextCursor: AgentMessageCursor?,
    val hasMore: Boolean
)

data class AgentCommandMessage(
    val message: StoredAgentMessage,
    val created: Boolean
)

class AgentCommandConflictException : IllegalStateException("command id already has different content")

class AgentSessionBusyException : IllegalStateException("main agent is busy")

class AgentSessionDeletedException(sessionId: String) :
    IllegalStateException("agent session does not exist: $sessionId")

class AgentCompressionException(message: String) : IllegalStateException(message)
