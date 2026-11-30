package com.coke.nestspace.agent.session

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.coke.nestspace.agent.sdk.AgentChatBlock
import com.coke.nestspace.agent.sdk.AgentChatMessage
import com.coke.nestspace.agent.sdk.AgentChatRole
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AgentSessionStore(
    context: Context,
    private val database: AgentSessionDatabase =
        AgentSessionDatabase.get(context)
) {
    suspend fun get(sessionId: String): AgentSessionRecord? = read { db ->
        db.query(
            "agent_session",
            null,
            "session_id=?",
            arrayOf(sessionId),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.toSession() else null
        }
    }

    suspend fun activeMain(): AgentSessionRecord? = read { db ->
        db.query(
            "agent_session",
            null,
            "is_active_main=1 AND session_kind='MAIN'",
            null,
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.toSession() else null
        }
    }

    suspend fun findByTaskId(taskId: String): AgentSessionRecord? = read { db ->
        db.query(
            "agent_session",
            null,
            "task_id=?",
            arrayOf(taskId),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.toSession() else null
        }
    }

    suspend fun ensureActiveMain(
        ownerId: String,
        title: String
    ): AgentSessionRecord {
        activeMain()?.let { return it }
        return write { db ->
            db.query(
                "agent_session",
                null,
                "is_active_main=1 AND session_kind='MAIN'",
                null,
                null,
                null,
                null,
                "1"
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.toSession()
                } else {
                    insertSession(
                        db = db,
                        agentKey = "main",
                        kind = AgentSessionKind.MAIN,
                        retention = AgentSessionRetention.DURABLE,
                        lane = "main",
                        ownerId = ownerId,
                        source = "assistant",
                        title = title,
                        active = true
                    )
                }
            }
        }
    }

    suspend fun createMain(
        ownerId: String,
        title: String,
        source: String = "assistant"
    ): AgentSessionRecord = write { db ->
        db.query(
            "agent_session",
            arrayOf("state"),
            "is_active_main=1 AND session_kind='MAIN'",
            null,
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst() &&
                AgentSessionState.valueOf(cursor.getString(0)).isBusy
            ) {
                throw AgentSessionBusyException()
            }
        }
        db.update(
            "agent_session",
            ContentValues().apply { put("is_active_main", 0) },
            "is_active_main=1",
            null
        )
        insertSession(
            db = db,
            agentKey = "main",
            kind = AgentSessionKind.MAIN,
            retention = AgentSessionRetention.DURABLE,
            lane = "main",
            ownerId = ownerId,
            source = source,
            title = title,
            active = true
        )
    }

    suspend fun createScreenReader(
        ownerId: String,
        taskId: String,
        title: String
    ): AgentSessionRecord = write { db ->
        insertSession(
            db = db,
            agentKey = "screen-reader",
            kind = AgentSessionKind.SCREEN_READER,
            retention = AgentSessionRetention.EPHEMERAL,
            lane = "screen-reader",
            ownerId = ownerId,
            taskId = taskId,
            source = "screen_reader",
            title = title,
            active = false
        )
    }

    suspend fun createWorker(
        ownerId: String,
        taskId: String,
        creatorSessionId: String?,
        parentSessionId: String?,
        title: String
    ): AgentSessionRecord = write { db ->
        insertSession(
            db = db,
            agentKey = "worker",
            kind = AgentSessionKind.WORKER,
            retention = AgentSessionRetention.EPHEMERAL,
            lane = "worker",
            ownerId = ownerId,
            taskId = taskId,
            creatorSessionId = creatorSessionId,
            parentSessionId = parentSessionId,
            source = "assistant",
            title = title,
            active = false
        )
    }

    suspend fun listMain(ownerId: String, limit: Int = 50): List<AgentSessionRecord> =
        read { db ->
            db.query(
                "agent_session",
                null,
                "owner_id=? AND session_kind='MAIN' AND archived=0",
                arrayOf(ownerId),
                null,
                null,
                "updated_at DESC",
                limit.coerceAtLeast(1).toString()
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(cursor.toSession())
                }
            }
        }

    suspend fun setActiveMain(sessionId: String) {
        write { db ->
            val target = db.query(
                "agent_session",
                arrayOf("session_kind", "state"),
                "session_id=?",
                arrayOf(sessionId),
                null,
                null,
                null,
                "1"
            ).use { cursor ->
                if (!cursor.moveToFirst()) {
                    throw AgentSessionDeletedException(sessionId)
                }
                cursor.getString(0) to cursor.getString(1)
            }
            if (target.first != AgentSessionKind.MAIN.name) {
                throw IllegalArgumentException("Only MAIN sessions can become active")
            }
            val current = db.query(
                "agent_session",
                arrayOf("state"),
                "is_active_main=1 AND session_id<>?",
                arrayOf(sessionId),
                null,
                null,
                null,
                "1"
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            if (current != null &&
                AgentSessionState.valueOf(current).isBusy
            ) {
                throw AgentSessionBusyException()
            }
            db.update(
                "agent_session",
                ContentValues().apply { put("is_active_main", 0) },
                "is_active_main=1",
                null
            )
            db.update(
                "agent_session",
                ContentValues().apply {
                    put("is_active_main", 1)
                    put("updated_at", now())
                },
                "session_id=?",
                arrayOf(sessionId)
            )
        }
    }

    suspend fun updateState(
        sessionId: String,
        state: AgentSessionState
    ) {
        write { db ->
            db.update(
                "agent_session",
                ContentValues().apply {
                    put("state", state.name)
                    put("updated_at", now())
                },
                "session_id=?",
                arrayOf(sessionId)
            )
        }
    }

    suspend fun updateDraft(sessionId: String, text: String) {
        write { db ->
            db.update(
                "agent_session",
                ContentValues().apply {
                    put("draft_text", text)
                    put("draft_updated_at", now())
                    put("updated_at", now())
                },
                "session_id=?",
                arrayOf(sessionId)
            )
        }
    }

    suspend fun markInterrupted(): Int = write { db ->
        db.update(
            "agent_session",
            ContentValues().apply {
                put("state", AgentSessionState.INTERRUPTED.name)
                put("updated_at", now())
            },
            "state IN (?,?,?,?)",
            arrayOf(
                AgentSessionState.QUEUED.name,
                AgentSessionState.RUNNING.name,
                AgentSessionState.WAITING_FOR_USER.name,
                AgentSessionState.STOPPING.name
            )
        )
    }

    suspend fun delete(sessionId: String) {
        write { db ->
            db.delete("agent_session", "session_id=?", arrayOf(sessionId))
        }
    }

    suspend fun clearMainAndCreate(
        sessionId: String,
        ownerId: String,
        title: String
    ): AgentSessionRecord = write { db ->
        val current = db.query(
            "agent_session",
            arrayOf("session_kind", "state"),
            "session_id=?",
            arrayOf(sessionId),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (!cursor.moveToFirst()) {
                throw AgentSessionDeletedException(sessionId)
            }
            cursor.getString(0) to cursor.getString(1)
        }
        if (current.first != AgentSessionKind.MAIN.name ||
            AgentSessionState.valueOf(current.second).isBusy
        ) {
            throw AgentSessionBusyException()
        }
        db.delete("agent_session", "session_id=?", arrayOf(sessionId))
        insertSession(
            db = db,
            agentKey = "main",
            kind = AgentSessionKind.MAIN,
            retention = AgentSessionRetention.DURABLE,
            lane = "main",
            ownerId = ownerId,
            source = "assistant",
            title = title,
            active = true
        )
    }

    suspend fun appendUserCommand(
        sessionId: String,
        text: String,
        commandId: String,
        queuedState: AgentSessionState = AgentSessionState.QUEUED
    ): AgentCommandMessage = write { db ->
        require(text.isNotBlank())
        require(commandId.isNotBlank())
        val candidate = AgentChatMessage(
            AgentChatRole.USER,
            listOf(AgentChatBlock.Text(text.trim()))
        )
        val encoded = AgentChatJsonCodec.encode(candidate)
        db.query(
            "agent_message",
            null,
            "session_id=? AND command_id=?",
            arrayOf(sessionId, commandId),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                val existing = cursor.toStoredMessage()
                if (AgentChatJsonCodec.encode(existing.message) != encoded) {
                    throw AgentCommandConflictException()
                }
                return@write AgentCommandMessage(existing, created = false)
            }
        }
        val session = db.requireSession(sessionId)
        val start = session.nextMessageStart
        val message = insertMessage(
            db = db,
            sessionId = sessionId,
            start = start,
            offset = 1,
            message = candidate,
            commandId = commandId
        )
        updateSessionAfterMessage(
            db = db,
            sessionId = sessionId,
            end = start + 1,
            state = queuedState
        )
        if (start == 0L && session.kind == AgentSessionKind.MAIN) {
            db.update(
                "agent_session",
                ContentValues().apply {
                    put("title", text.trim().replace('\n', ' ').take(80))
                },
                "session_id=?",
                arrayOf(sessionId)
            )
        }
        AgentCommandMessage(message, created = true)
    }

    suspend fun appendMessage(
        sessionId: String,
        message: AgentChatMessage
    ): StoredAgentMessage = write { db ->
        val session = db.requireSession(sessionId)
        val start = session.nextMessageStart
        val offset = message.blocks.size.coerceAtLeast(1).toLong()
        val stored = insertMessage(
            db = db,
            sessionId = sessionId,
            start = start,
            offset = offset,
            message = message,
            commandId = null
        )
        updateSessionAfterMessage(
            db = db,
            sessionId = sessionId,
            end = start + offset,
            state = null
        )
        stored
    }

    suspend fun appendStreamingMessage(
        sessionId: String,
        start: Long,
        message: AgentChatMessage
    ): StoredAgentMessage = write { db ->
        val session = db.requireSession(sessionId)
        val existing = db.query(
            "agent_message",
            null,
            "session_id=? AND start=?",
            arrayOf(sessionId, start.toString()),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.toStoredMessage() else null
        }
        if (existing != null) {
            val nextOffset = maxOf(existing.offset + 1, message.blocks.size.toLong())
            db.update(
                "agent_message",
                ContentValues().apply {
                    put("offset", nextOffset)
                    put("content", AgentChatJsonCodec.encode(message))
                },
                "session_id=? AND start=?",
                arrayOf(sessionId, start.toString())
            )
            updateSessionAfterMessage(
                db = db,
                sessionId = sessionId,
                end = start + nextOffset,
                state = null
            )
            existing.copy(offset = nextOffset, message = message)
        } else {
            if (start < session.nextMessageStart) {
                throw IllegalStateException("message start overlaps existing history")
            }
            val offset = message.blocks.size.coerceAtLeast(1).toLong()
            val stored = insertMessage(
                db = db,
                sessionId = sessionId,
                start = start,
                offset = offset,
                message = message,
                commandId = null
            )
            updateSessionAfterMessage(
                db = db,
                sessionId = sessionId,
                end = start + offset,
                state = null
            )
            stored
        }
    }

    suspend fun loadLatest(
        sessionId: String,
        limit: Int = DEFAULT_PAGE_SIZE
    ): AgentMessagePage = read { db ->
        val requested = limit.coerceAtLeast(1)
        val rows = db.query(
            "agent_message",
            null,
            "session_id=?",
            arrayOf(sessionId),
            null,
            null,
            "start DESC",
            (requested + 1).toString()
        ).use(::readMessagesReversed)
        val page = rows.take(requested).asReversed()
        finishPage(db, sessionId, page)
    }

    suspend fun loadOlder(
        cursor: AgentMessageCursor,
        limit: Int = DEFAULT_PAGE_SIZE
    ): AgentMessagePage = read { db ->
        val requested = limit.coerceAtLeast(1)
        val rows = db.query(
            "agent_message",
            null,
            "session_id=? AND start<?",
            arrayOf(cursor.sessionId, cursor.start.toString()),
            null,
            null,
            "start DESC",
            (requested + 1).toString()
        ).use(::readMessagesReversed)
        val page = rows.take(requested).asReversed()
        finishPage(db, cursor.sessionId, page)
    }

    suspend fun loadModelHistory(
        sessionId: String,
        limit: Int = DEFAULT_HISTORY_MESSAGES
    ): List<AgentChatMessage> = read { db ->
        val session = db.requireSession(sessionId)
        val messages = db.query(
            "agent_message",
            null,
            "session_id=? AND start + offset > ?",
            arrayOf(sessionId, session.compression.start.toString()),
            null,
            null,
            "start DESC",
            limit.coerceAtLeast(1).toString()
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStoredMessage().message)
            }.asReversed()
        }
        if (session.compression.hasSummary) {
            val summary = session.compression.contentJson
            val blocks = summary?.let(AgentChatJsonCodec::decodeBlocks).orEmpty()
            if (blocks.isNotEmpty()) {
                val role = if (
                    session.compression.role.equals("assistant", ignoreCase = true)
                ) {
                    AgentChatRole.ASSISTANT
                } else {
                    AgentChatRole.USER
                }
                listOf(AgentChatMessage(role, blocks)) + messages
            } else {
                messages
            }
        } else {
            messages
        }
    }

    suspend fun updateSummary(
        sessionId: String,
        expectedVersion: Long,
        contentJson: String,
        role: String,
        start: Long,
        sourceTokens: Int,
        resultTokens: Int,
        model: String,
        provider: String?
    ): Boolean = write { db ->
        val values = ContentValues().apply {
            put("compression_summary_content", contentJson)
            put("compression_summary_role", role)
            put("compression_start", start)
            put("compression_source_tokens", sourceTokens)
            put("compression_result_tokens", resultTokens)
            put("compression_watermark", resultTokens)
            put("compression_model", model)
            put("compression_provider", provider)
            put("compression_version", expectedVersion + 1)
            put("compression_updated_at", now())
            put("updated_at", now())
        }
        db.update(
            "agent_session",
            values,
            "session_id=? AND compression_version=?",
            arrayOf(sessionId, expectedVersion.toString())
        ) == 1
    }

    suspend fun transcript(sessionId: String): List<StoredAgentMessage> = read { db ->
        db.query(
            "agent_message",
            null,
            "session_id=?",
            arrayOf(sessionId),
            null,
            null,
            "start ASC"
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStoredMessage())
            }
        }
    }

    private suspend fun <T> read(
        block: (SQLiteDatabase) -> T
    ): T = withContext(Dispatchers.IO) {
        database.read(block)
    }

    private suspend fun <T> write(
        block: (SQLiteDatabase) -> T
    ): T = withContext(Dispatchers.IO) {
        database.write(block)
    }

    private fun insertSession(
        db: SQLiteDatabase,
        agentKey: String,
        kind: AgentSessionKind,
        retention: AgentSessionRetention,
        lane: String,
        ownerId: String,
        source: String,
        title: String,
        active: Boolean,
        taskId: String? = null,
        parentSessionId: String? = null,
        creatorSessionId: String? = null
    ): AgentSessionRecord {
        val time = now()
        val id = UUID.randomUUID().toString()
        val values = ContentValues().apply {
            put("session_id", id)
            put("agent_key", agentKey)
            put("session_kind", kind.name)
            put("is_active_main", if (active) 1 else 0)
            put("retention", retention.name)
            put("lane", lane)
            put("owner_id", ownerId)
            put("conversation_id", id)
            put("task_id", taskId)
            put("parent_session_id", parentSessionId)
            put("creator_session_id", creatorSessionId)
            put("source", source)
            put("title", title.take(256))
            put("state", AgentSessionState.IDLE.name)
            put("compression_summary_role", "user")
            put("compression_start", 0)
            put("compression_watermark", 0)
            put("compression_version", 0)
            put("next_message_start", 0)
            put("last_read_start", 0)
            put("archived", 0)
            put("created_at", time)
            put("updated_at", time)
        }
        require(db.insertOrThrow("agent_session", null, values) > 0)
        return db.requireSession(id)
    }

    private fun insertMessage(
        db: SQLiteDatabase,
        sessionId: String,
        start: Long,
        offset: Long,
        message: AgentChatMessage,
        commandId: String?
    ): StoredAgentMessage {
        val time = now()
        val values = ContentValues().apply {
            put("session_id", sessionId)
            put("start", start)
            put("offset", offset)
            put("role", if (message.role == AgentChatRole.USER) "user" else "assistant")
            put("content", AgentChatJsonCodec.encode(message))
            put("command_id", commandId)
            put("created_at", time)
        }
        val id = db.insertOrThrow("agent_message", null, values)
        return StoredAgentMessage(
            id = id,
            sessionId = sessionId,
            start = start,
            offset = offset,
            message = message,
            commandId = commandId,
            createdAt = time
        )
    }

    private fun updateSessionAfterMessage(
        db: SQLiteDatabase,
        sessionId: String,
        end: Long,
        state: AgentSessionState?
    ) {
        val values = ContentValues().apply {
            put("next_message_start", end)
            put("updated_at", now())
            if (state != null) put("state", state.name)
        }
        db.update(
            "agent_session",
            values,
            "session_id=?",
            arrayOf(sessionId)
        )
    }

    private fun finishPage(
        db: SQLiteDatabase,
        sessionId: String,
        initial: List<StoredAgentMessage>
    ): AgentMessagePage {
        val expanded = expandToolGroups(db, sessionId, initial)
        val earliest = expanded.firstOrNull()?.start
        val hasOlder = if (earliest == null) {
            false
        } else {
            db.query(
                "agent_message",
                arrayOf("id"),
                "session_id=? AND start<?",
                arrayOf(sessionId, earliest.toString()),
                null,
                null,
                null,
                "1"
            ).use { it.moveToFirst() }
        }
        return AgentMessagePage(
            messages = expanded,
            nextCursor = expanded.firstOrNull()?.let {
                AgentMessageCursor(sessionId, it.start)
            },
            hasMore = hasOlder
        )
    }

    private fun expandToolGroups(
        db: SQLiteDatabase,
        sessionId: String,
        page: List<StoredAgentMessage>
    ): List<StoredAgentMessage> {
        if (page.isEmpty()) return page
        val selected = page.associateBy { it.start }.toMutableMap()
        var missing = missingToolIds(selected.values)
        if (missing.isEmpty()) return page

        val all = db.query(
            "agent_message",
            null,
            "session_id=?",
            arrayOf(sessionId),
            null,
            null,
            "start ASC"
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.toStoredMessage())
            }
        }
        val added = mutableListOf<StoredAgentMessage>()
        while (missing.isNotEmpty()) {
            val match = all.firstOrNull { message ->
                toolIds(message).any { it in missing }
            } ?: break
            if (selected.put(match.start, match) == null) added += match
            missing = missingToolIds(selected.values)
        }
        return selected.values.sortedBy { it.start }
    }

    private fun missingToolIds(messages: Collection<StoredAgentMessage>): Set<String> {
        val uses = messages.flatMap { message ->
            message.message.blocks.filterIsInstance<AgentChatBlock.ToolUse>().map { it.id }
        }.toSet()
        val results = messages.flatMap { message ->
            message.message.blocks.filterIsInstance<AgentChatBlock.ToolResult>()
                .map { it.toolUseId }
        }.toSet()
        return results - uses
    }

    private fun toolIds(message: StoredAgentMessage): Set<String> =
        buildSet {
            message.message.blocks.forEach { block ->
                when (block) {
                    is AgentChatBlock.ToolUse -> add(block.id)
                    is AgentChatBlock.ToolResult -> add(block.toolUseId)
                    else -> Unit
                }
            }
        }

    private fun Cursor.toSession(): AgentSessionRecord = AgentSessionRecord(
        sessionId = string("session_id"),
        agentKey = string("agent_key"),
        kind = AgentSessionKind.valueOf(string("session_kind")),
        retention = AgentSessionRetention.valueOf(string("retention")),
        lane = string("lane"),
        ownerId = string("owner_id"),
        conversationId = optionalString("conversation_id"),
        taskId = optionalString("task_id"),
        parentSessionId = optionalString("parent_session_id"),
        creatorSessionId = optionalString("creator_session_id"),
        source = string("source"),
        title = string("title"),
        state = AgentSessionState.valueOf(string("state")),
        compression = AgentCompressionSnapshot(
            contentJson = optionalString("compression_summary_content"),
            role = optionalString("compression_summary_role") ?: "user",
            start = long("compression_start"),
            sourceTokens = optionalInt("compression_source_tokens"),
            resultTokens = optionalInt("compression_result_tokens"),
            watermark = int("compression_watermark"),
            model = optionalString("compression_model"),
            provider = optionalString("compression_provider"),
            version = long("compression_version"),
            updatedAt = optionalLong("compression_updated_at")
        ),
        nextMessageStart = long("next_message_start"),
        lastReadStart = long("last_read_start"),
        draftText = optionalString("draft_text"),
        draftUpdatedAt = optionalLong("draft_updated_at"),
        archived = int("archived") != 0,
        activeMain = int("is_active_main") != 0,
        createdAt = long("created_at"),
        updatedAt = long("updated_at")
    )

    private fun Cursor.toStoredMessage(): StoredAgentMessage = StoredAgentMessage(
        id = long("id"),
        sessionId = string("session_id"),
        start = long("start"),
        offset = long("offset"),
        message = runCatching {
            AgentChatJsonCodec.decode(string("content"))
        }.getOrElse {
            AgentChatMessage(
                role = if (string("role") == "assistant") {
                    AgentChatRole.ASSISTANT
                } else {
                    AgentChatRole.USER
                },
                blocks = listOf(AgentChatBlock.Text(string("content")))
            )
        },
        commandId = optionalString("command_id"),
        createdAt = long("created_at")
    )

    private fun SQLiteDatabase.requireSession(sessionId: String): AgentSessionRecord =
        query(
            "agent_session",
            null,
            "session_id=?",
            arrayOf(sessionId),
            null,
            null,
            null,
            "1"
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                cursor.toSession()
            } else {
                throw AgentSessionDeletedException(sessionId)
            }
        }

    private fun Cursor.string(column: String): String =
        getString(getColumnIndexOrThrow(column))

    private fun Cursor.long(column: String): Long =
        getLong(getColumnIndexOrThrow(column))

    private fun Cursor.int(column: String): Int =
        getInt(getColumnIndexOrThrow(column))

    private fun Cursor.optionalString(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.optionalLong(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    private fun Cursor.optionalInt(column: String): Int? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getInt(index)
    }

    private fun readMessagesReversed(cursor: Cursor): List<StoredAgentMessage> =
        buildList {
            while (cursor.moveToNext()) add(cursor.toStoredMessage())
        }

    private fun now(): Long = System.currentTimeMillis()

    companion object {
        private const val DEFAULT_PAGE_SIZE = 40
        private const val DEFAULT_HISTORY_MESSAGES = 500
    }
}
