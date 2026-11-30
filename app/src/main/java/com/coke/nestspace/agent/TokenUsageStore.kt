package com.coke.nestspace.agent

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.coke.nestspace.agent.llm.ChatUsage
import com.coke.nestspace.agent.session.AgentSessionDatabase
import com.coke.nestspace.data.LlmConfig
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

data class TokenUsageTotals(
    val requests: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val cachedInputTokens: Long = 0,
    val estimatedRequests: Long = 0
) {
    val totalTokens: Long get() = inputTokens + outputTokens
}

data class TokenUsageModel(
    val id: String,
    val name: String,
    val model: String,
    val totals: TokenUsageTotals
)

data class TokenUsageEntry(
    val at: Long,
    val configId: String,
    val name: String,
    val model: String,
    val kind: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val cachedInputTokens: Long,
    val estimated: Boolean
) {
    val totalTokens: Long get() = inputTokens + outputTokens
}

data class TokenUsageSnapshot(
    val total: TokenUsageTotals,
    val today: TokenUsageTotals,
    val models: List<TokenUsageModel>,
    val recent: List<TokenUsageEntry>,
    val days: Map<String, TokenUsageTotals>
)

/**
 * SQLite-backed request accounting. This store only records and aggregates
 * usage; it is never read by context compression.
 */
class TokenUsageStore private constructor(context: Context) {
    private val database = AgentSessionDatabase.get(context)

    @JvmOverloads
    fun record(
        config: LlmConfig,
        usage: ChatUsage,
        kind: String = "chat",
        sessionId: String? = null
    ) {
        val now = System.currentTimeMillis()
        database.write { db ->
            db.insertWithOnConflict(
                "agent_usage",
                null,
                ContentValues().apply {
                    put("usage_id", UUID.randomUUID().toString())
                    put("request_key", "$kind:$now:${UUID.randomUUID()}")
                    put("session_id", sessionId)
                    put("owner_id", "local")
                    put(
                        "provider_id",
                        config.pluginProviderId()
                            ?: config.protocol.name.lowercase(Locale.US)
                    )
                    put("config_id", config.id)
                    put("config_name", config.name)
                    put("model", config.model)
                    put("purpose", kind)
                    put("input_tokens", usage.inputTokens.toLong())
                    put("output_tokens", usage.outputTokens.toLong())
                    put("reasoning_tokens", usage.reasoningTokens.toLong())
                    put("cached_input_tokens", usage.cachedInputTokens.toLong())
                    put("estimated", if (usage.estimated) 1 else 0)
                    put("created_at", now)
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
            if (sessionId != null && kind == "agent") {
                val watermark = (
                    usage.inputTokens.toLong() +
                        usage.outputTokens.toLong() +
                        usage.cachedInputTokens.toLong()
                    ).coerceAtMost(Int.MAX_VALUE.toLong())
                db.update(
                    "agent_session",
                    ContentValues().apply {
                        put("compression_watermark", watermark)
                        put("updated_at", now)
                    },
                    "session_id=?",
                    arrayOf(sessionId)
                )
            }
        }
    }

    fun snapshot(): TokenUsageSnapshot = database.read { db ->
        val todayStart = todayStartMillis()
        TokenUsageSnapshot(
            total = aggregate(db, null, null),
            today = aggregate(db, "created_at>=?", arrayOf(todayStart.toString())),
            models = models(db),
            recent = recent(db),
            days = days(db)
        )
    }

    fun reset() {
        database.write { db ->
            db.delete("agent_usage", null, null)
        }
    }

    private fun aggregate(
        db: SQLiteDatabase,
        selection: String?,
        args: Array<String>?
    ): TokenUsageTotals {
        val sql = buildString {
            append(
                "SELECT COUNT(*), COALESCE(SUM(input_tokens),0), " +
                    "COALESCE(SUM(output_tokens),0), COALESCE(SUM(reasoning_tokens),0), " +
                    "COALESCE(SUM(cached_input_tokens),0), COALESCE(SUM(estimated),0) " +
                    "FROM agent_usage"
            )
            if (selection != null) append(" WHERE ").append(selection)
        }
        return db.rawQuery(sql, args ?: emptyArray()).use { cursor ->
            cursor.moveToFirst()
            cursor.toTotals()
        }
    }

    private fun models(db: SQLiteDatabase): List<TokenUsageModel> {
        val result = mutableListOf<TokenUsageModel>()
        db.rawQuery(
            """
            SELECT config_id, config_name, model, COUNT(*), COALESCE(SUM(input_tokens),0),
                   COALESCE(SUM(output_tokens),0), COALESCE(SUM(reasoning_tokens),0),
                   COALESCE(SUM(cached_input_tokens),0), COALESCE(SUM(estimated),0)
            FROM agent_usage
            GROUP BY config_id, config_name, model
            ORDER BY SUM(input_tokens + output_tokens) DESC
            """.trimIndent(),
            emptyArray()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                    ?: cursor.getString(2)
                    ?: "unknown"
                result += TokenUsageModel(
                    id = id,
                    name = cursor.getString(1).orEmpty(),
                    model = cursor.getString(2).orEmpty(),
                    totals = cursor.toTotals(offset = 3)
                )
            }
        }
        return result
    }

    private fun recent(db: SQLiteDatabase): List<TokenUsageEntry> {
        val result = mutableListOf<TokenUsageEntry>()
        db.query(
            "agent_usage",
            arrayOf(
                "created_at",
                "config_id",
                "config_name",
                "model",
                "purpose",
                "input_tokens",
                "output_tokens",
                "reasoning_tokens",
                "cached_input_tokens",
                "estimated"
            ),
            null,
            null,
            null,
            null,
            "created_at DESC",
            "100"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += TokenUsageEntry(
                    at = cursor.getLong(0),
                    configId = cursor.getString(1).orEmpty(),
                    name = cursor.getString(2).orEmpty(),
                    model = cursor.getString(3).orEmpty(),
                    kind = cursor.getString(4).orEmpty(),
                    inputTokens = cursor.getLong(5),
                    outputTokens = cursor.getLong(6),
                    reasoningTokens = cursor.getLong(7),
                    cachedInputTokens = cursor.getLong(8),
                    estimated = cursor.getInt(9) != 0
                )
            }
        }
        return result
    }

    private fun days(db: SQLiteDatabase): Map<String, TokenUsageTotals> {
        val result = sortedMapOf<String, TokenUsageTotals>()
        db.query(
            "agent_usage",
            arrayOf(
                "created_at",
                "input_tokens",
                "output_tokens",
                "reasoning_tokens",
                "cached_input_tokens",
                "estimated"
            ),
            null,
            null,
            null,
            null,
            "created_at ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val key = dayKey(cursor.getLong(0))
                val previous = result[key] ?: TokenUsageTotals()
                result[key] = TokenUsageTotals(
                    requests = previous.requests + 1,
                    inputTokens = previous.inputTokens + cursor.getLong(1),
                    outputTokens = previous.outputTokens + cursor.getLong(2),
                    reasoningTokens = previous.reasoningTokens + cursor.getLong(3),
                    cachedInputTokens = previous.cachedInputTokens + cursor.getLong(4),
                    estimatedRequests = previous.estimatedRequests +
                        if (cursor.getInt(5) != 0) 1 else 0
                )
            }
        }
        return result
    }

    private fun Cursor.toTotals(offset: Int = 0): TokenUsageTotals =
        TokenUsageTotals(
            requests = getLong(offset),
            inputTokens = getLong(offset + 1),
            outputTokens = getLong(offset + 2),
            reasoningTokens = getLong(offset + 3),
            cachedInputTokens = getLong(offset + 4),
            estimatedRequests = getLong(offset + 5)
        )

    private fun todayStartMillis(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    companion object {
        @Volatile
        private var instance: TokenUsageStore? = null

        fun get(context: Context): TokenUsageStore =
            instance ?: synchronized(this) {
                instance ?: TokenUsageStore(context).also { instance = it }
            }

        fun dayKey(at: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            .format(Date(at))
    }
}
