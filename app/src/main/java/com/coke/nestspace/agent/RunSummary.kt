package com.coke.nestspace.agent

/** Ephemeral summary card for the Run that just completed. */
data class RunSummary(
    val id: String,
    val command: String,
    val startedAt: Long,
    val endedAt: Long,
    val status: String,
    val summary: String,
    val eventCount: Int,
    val modelRequests: Int = 0,
    val toolCalls: Int = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val cachedInputTokens: Long = 0,
    val firstFeedbackMs: Long = 0,
    val hasMetrics: Boolean = false
) {
    val durationMs: Long get() = (endedAt - startedAt).coerceAtLeast(0)
    val totalTokens: Long get() = inputTokens + outputTokens
}
