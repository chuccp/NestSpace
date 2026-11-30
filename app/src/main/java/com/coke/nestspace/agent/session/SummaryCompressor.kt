package com.coke.nestspace.agent.session

import com.coke.nestspace.agent.sdk.AgentChatBlock
import com.coke.nestspace.agent.sdk.AgentChatMessage
import com.coke.nestspace.agent.sdk.AgentChatOptions
import com.coke.nestspace.agent.sdk.AgentChatRole
import com.coke.nestspace.agent.sdk.AgentChatService
import com.coke.nestspace.agent.sdk.AgentChatTool
import com.coke.nestspace.agent.sdk.TokenEstimator
import com.coke.nestspace.core.i18n.AppLanguage

data class SummaryCompressionInput(
    val session: AgentSessionRecord,
    val previousSummary: AgentChatMessage?,
    val messages: List<StoredAgentMessage>,
    val systemPrompt: String,
    val tools: List<AgentChatTool>,
    val maxOutputTokens: Int,
    val contextBudgetTokens: Int,
    val model: String
)

data class SummaryCompressionCandidate(
    val summary: AgentChatMessage,
    val start: Long,
    val sourceTokens: Int,
    val resultTokens: Int
)

/**
 * The only context compressor used by Agent sessions.
 *
 * The caller supplies the complete context snapshot and commits the returned
 * candidate with [AgentSessionStore.updateSummary] using the captured
 * compression version. This class never writes storage or deletes messages.
 */
class SummaryCompressor(
    private val chatService: AgentChatService
) {
    suspend fun compress(
        input: SummaryCompressionInput
    ): SummaryCompressionCandidate? {
        if (input.messages.isEmpty()) return null
        val fixedTokens = TokenEstimator.estimateText(input.systemPrompt) +
            input.tools.sumOf {
                TokenEstimator.estimateText(it.name) +
                    TokenEstimator.estimateText(it.description) +
                    TokenEstimator.estimateText(it.inputSchema.toString())
            } +
            input.maxOutputTokens.coerceAtLeast(0)
        val summaryOutputTokens = minOf(
            input.maxOutputTokens.coerceAtLeast(1),
            SUMMARY_MAX_OUTPUT_TOKENS
        )
        val currentMessages = listOfNotNull(input.previousSummary) +
            input.messages.map { it.message }
        val currentTokens = fixedTokens +
            TokenEstimator.estimateMessages(currentMessages)
        val triggerTokens = maxOf(
            input.session.compression.watermark,
            currentTokens
        )
        if (triggerTokens <= input.contextBudgetTokens) return null

        var keep = maxOf(2, (input.messages.size * KEEP_RATIO).toInt())
        while (keep > 2) {
            val projected = fixedTokens +
                summaryOutputTokens +
                TokenEstimator.estimateMessages(
                    input.messages.takeLast(keep).map { it.message }
                )
            if (projected < input.contextBudgetTokens) break
            keep--
        }
        var cut = (input.messages.size - keep).coerceAtLeast(1)
        while (cut < input.messages.size &&
            startsWithOrphanToolResult(input.messages[cut].message)
        ) {
            cut++
        }
        if (cut >= input.messages.size) {
            throw AgentCompressionException(
                "No safe message boundary exists below the context budget"
            )
        }
        val dropped = input.messages.take(cut)
        val retained = input.messages.drop(cut)
        val summaryPrompt = buildSummaryPrompt(
            previousSummary = input.previousSummary,
            dropped = dropped
        )
        val response = chatService.chat(
            AgentChatOptions(
                model = input.model,
                maxOutputTokens = summaryOutputTokens,
                temperature = 0.0,
                purpose = "compression"
            ).toInput(
                system = summarySystemPrompt(),
                messages = listOf(
                    AgentChatMessage(
                        AgentChatRole.USER,
                        listOf(AgentChatBlock.Text(summaryPrompt))
                    )
                ),
                tools = emptyList()
            )
        )
        val summaryText = response.text.trim()
        if (summaryText.isBlank()) return null

        val summary = AgentChatMessage(
            AgentChatRole.USER,
            listOf(
                AgentChatBlock.Text(
                    AppLanguage.tr("[历史摘要]\n", "[Conversation summary]\n") +
                        summaryText
                )
            )
        )
        val resultMessages = listOf(summary) + retained.map { it.message }
        val resultTokens = fixedTokens + TokenEstimator.estimateMessages(resultMessages)
        if (resultTokens >= input.contextBudgetTokens) {
            throw AgentCompressionException(
                "Summary did not reduce context below the configured budget"
            )
        }
        return SummaryCompressionCandidate(
            summary = summary,
            start = retained.first().start,
            sourceTokens = currentTokens,
            resultTokens = resultTokens
        )
    }

    private fun startsWithOrphanToolResult(message: AgentChatMessage): Boolean =
        message.blocks.filterIsInstance<AgentChatBlock.ToolResult>().isNotEmpty() &&
            message.blocks.none { it is AgentChatBlock.ToolUse }

    private fun buildSummaryPrompt(
        previousSummary: AgentChatMessage?,
        dropped: List<StoredAgentMessage>
    ): String = buildString {
        appendLine(
            AppLanguage.tr(
                "请合并下面的对话内容，保留关键事实、用户偏好、已完成操作、工具结果、" +
                    "未完成任务和重要约束。不要编造，不要输出标题或解释。",
                "Merge the conversation below. Preserve key facts, user preferences, " +
                    "completed actions, tool results, unfinished work and constraints. " +
                    "Do not invent facts and output only the summary."
            )
        )
        previousSummary?.let {
            appendLine()
            appendLine(AppLanguage.tr("上一份摘要：", "Previous summary:"))
            appendLine(it.text)
        }
        appendLine()
        appendLine(AppLanguage.tr("新增对话：", "New conversation:"))
        dropped.forEach { stored ->
            appendLine(
                "${stored.message.role.name.lowercase()}: " +
                    flatten(stored.message)
            )
        }
    }.trim()

    private fun summarySystemPrompt(): String = AppLanguage.tr(
        "你是上下文摘要器。只输出一段可继续支持当前任务的事实摘要。",
        "You are a context summarizer. Output only a factual summary that can " +
            "support continuation of the current task."
    )

    private fun flatten(message: AgentChatMessage): String = buildString {
        message.blocks.forEach { block ->
            when (block) {
                is AgentChatBlock.Text -> append(block.text)
                is AgentChatBlock.ToolUse ->
                    append("[tool_use ${block.name}] ${block.input}")
                is AgentChatBlock.ToolResult ->
                    append("[tool_result] ${block.content}")
                is AgentChatBlock.Image -> append("[image ${block.mimeType}]")
                is AgentChatBlock.Thinking -> Unit
                is AgentChatBlock.RedactedThinking -> Unit
            }
            append('\n')
        }
    }.trim()

    private companion object {
        const val KEEP_RATIO = 0.5
        const val SUMMARY_MAX_OUTPUT_TOKENS = 2_048
    }
}
