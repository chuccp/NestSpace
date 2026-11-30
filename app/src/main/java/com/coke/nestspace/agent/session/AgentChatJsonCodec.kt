package com.coke.nestspace.agent.session

import com.coke.nestspace.agent.sdk.AgentChatBlock
import com.coke.nestspace.agent.sdk.AgentChatMessage
import com.coke.nestspace.agent.sdk.AgentChatRole
import org.json.JSONArray
import org.json.JSONObject

internal object AgentChatJsonCodec {
    fun encode(message: AgentChatMessage): String = JSONObject()
        .put("role", message.role.name.lowercase())
        .put(
            "blocks",
            JSONArray().apply {
                message.blocks.forEach { block ->
                    put(
                        when (block) {
                            is AgentChatBlock.Text -> JSONObject()
                                .put("type", "text")
                                .put("text", block.text)
                            is AgentChatBlock.ToolUse -> JSONObject()
                                .put("type", "tool_use")
                                .put("id", block.id)
                                .put("name", block.name)
                                .put("input", block.input)
                            is AgentChatBlock.ToolResult -> JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", block.toolUseId)
                                .put("content", block.content)
                                .put("is_error", block.isError)
                            is AgentChatBlock.Image -> JSONObject()
                                .put("type", "image")
                                .put("data", block.data)
                                .put("mime_type", block.mimeType)
                            is AgentChatBlock.Thinking -> JSONObject()
                                .put("type", "thinking")
                                .put("thinking", block.thinking)
                                .put("signature", block.signature)
                            is AgentChatBlock.RedactedThinking -> JSONObject()
                                .put("type", "redacted_thinking")
                                .put("data", block.data)
                        }
                    )
                }
            }
        )
        .toString()

    fun decode(json: String): AgentChatMessage {
        val root = JSONObject(json)
        val role = when (root.optString("role").lowercase()) {
            "assistant" -> AgentChatRole.ASSISTANT
            else -> AgentChatRole.USER
        }
        val blocks = buildList {
            val array = root.optJSONArray("blocks") ?: JSONArray()
            for (index in 0 until array.length()) {
                val block = array.optJSONObject(index) ?: continue
                add(
                    when (block.optString("type")) {
                        "tool_use" -> AgentChatBlock.ToolUse(
                            id = block.optString("id"),
                            name = block.optString("name"),
                            input = block.optJSONObject("input") ?: JSONObject()
                        )
                        "tool_result" -> AgentChatBlock.ToolResult(
                            toolUseId = block.optString("tool_use_id"),
                            content = block.optString("content"),
                            isError = block.optBoolean("is_error")
                        )
                        "image" -> AgentChatBlock.Image(
                            data = block.optString("data"),
                            mimeType = block.optString("mime_type", "image/png")
                        )
                        "thinking" -> AgentChatBlock.Thinking(
                            thinking = block.optString("thinking"),
                            signature = block.optString("signature").takeIf(String::isNotBlank)
                        )
                        "redacted_thinking" -> AgentChatBlock.RedactedThinking(
                            data = block.optString("data")
                        )
                        else -> AgentChatBlock.Text(block.optString("text"))
                    }
                )
            }
        }
        return AgentChatMessage(role, blocks)
    }

    fun encodeBlocks(blocks: List<AgentChatBlock>): String =
        encode(AgentChatMessage(AgentChatRole.USER, blocks))

    fun decodeBlocks(json: String): List<AgentChatBlock> = decode(json).blocks
}
