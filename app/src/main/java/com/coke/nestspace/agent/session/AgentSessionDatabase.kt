package com.coke.nestspace.agent.session

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The single SQLiteOpenHelper for Agent sessions, messages, usage and tasks.
 */
internal class AgentSessionDatabase private constructor(
    context: Context
) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {
    private val writeLock = ReentrantLock()

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout=$BUSY_TIMEOUT_MS", emptyArray()).use {
            it.moveToFirst()
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE agent_session (
                session_id TEXT PRIMARY KEY NOT NULL,
                agent_key TEXT NOT NULL,
                session_kind TEXT NOT NULL,
                is_active_main INTEGER NOT NULL DEFAULT 0,
                retention TEXT NOT NULL,
                lane TEXT NOT NULL,
                owner_id TEXT NOT NULL,
                conversation_id TEXT,
                task_id TEXT,
                parent_session_id TEXT,
                creator_session_id TEXT,
                source TEXT NOT NULL,
                title TEXT NOT NULL,
                state TEXT NOT NULL,
                compression_summary_content TEXT,
                compression_summary_role TEXT,
                compression_start INTEGER NOT NULL DEFAULT 0,
                compression_source_tokens INTEGER,
                compression_result_tokens INTEGER,
                compression_watermark INTEGER NOT NULL DEFAULT 0,
                compression_model TEXT,
                compression_provider TEXT,
                compression_version INTEGER NOT NULL DEFAULT 0,
                compression_updated_at INTEGER,
                next_message_start INTEGER NOT NULL DEFAULT 0,
                last_read_start INTEGER NOT NULL DEFAULT 0,
                draft_text TEXT,
                draft_updated_at INTEGER,
                archived INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                CHECK (is_active_main = 0 OR session_kind = 'MAIN')
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX ux_agent_session_active_main
            ON agent_session(is_active_main)
            WHERE is_active_main = 1
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX ix_agent_session_owner_kind_updated
            ON agent_session(owner_id, session_kind, updated_at DESC)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX ux_agent_session_task
            ON agent_session(task_id)
            WHERE task_id IS NOT NULL
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX ix_agent_session_creator
            ON agent_session(creator_session_id, created_at DESC)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE agent_message (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                start INTEGER NOT NULL,
                offset INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                command_id TEXT,
                created_at INTEGER NOT NULL,
                UNIQUE(session_id, start),
                CHECK(offset > 0),
                CHECK(role IN ('user', 'assistant')),
                FOREIGN KEY(session_id) REFERENCES agent_session(session_id)
                    ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX ux_agent_message_command
            ON agent_message(session_id, command_id)
            WHERE command_id IS NOT NULL
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX ix_agent_message_end
            ON agent_message(session_id, start + offset)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE agent_usage (
                usage_id TEXT PRIMARY KEY NOT NULL,
                request_key TEXT NOT NULL UNIQUE,
                session_id TEXT,
                owner_id TEXT,
                provider_id TEXT,
                config_id TEXT,
                config_name TEXT,
                model TEXT NOT NULL,
                purpose TEXT NOT NULL,
                input_tokens INTEGER NOT NULL,
                output_tokens INTEGER NOT NULL,
                reasoning_tokens INTEGER NOT NULL,
                cached_input_tokens INTEGER NOT NULL,
                estimated INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                FOREIGN KEY(session_id) REFERENCES agent_session(session_id)
                    ON DELETE SET NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX ix_agent_usage_owner_created ON agent_usage(owner_id, created_at DESC)"
        )
        db.execSQL(
            "CREATE INDEX ix_agent_usage_session_created ON agent_usage(session_id, created_at DESC)"
        )
        db.execSQL(
            "CREATE INDEX ix_agent_usage_config_created ON agent_usage(config_id, model, created_at DESC)"
        )
        createOperationTasks(db)
    }

    override fun onUpgrade(
        db: SQLiteDatabase,
        oldVersion: Int,
        newVersion: Int
    ) = Unit

    fun <T> read(block: (SQLiteDatabase) -> T): T =
        block(readableDatabase)

    fun <T> write(block: (SQLiteDatabase) -> T): T =
        writeLock.withLock {
            val db = writableDatabase
            db.beginTransaction()
            try {
                block(db).also { db.setTransactionSuccessful() }
            } finally {
                db.endTransaction()
            }
        }

    private fun createOperationTasks(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE operation_tasks (
                task_id TEXT PRIMARY KEY NOT NULL,
                request_id TEXT,
                request_hash TEXT,
                owner_id TEXT NOT NULL,
                parent_task_id TEXT,
                kind TEXT NOT NULL,
                title TEXT NOT NULL,
                replace_key TEXT,
                state TEXT NOT NULL,
                progress_percent INTEGER,
                progress_current INTEGER,
                progress_total INTEGER,
                bytes_per_second INTEGER,
                eta_seconds INTEGER,
                message TEXT NOT NULL,
                result TEXT,
                error TEXT,
                cleanup_error TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                finished_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX operation_tasks_owner_request
            ON operation_tasks(owner_id, request_id)
            WHERE request_id IS NOT NULL
            """.trimIndent()
        )
    }

    companion object {
        private const val DATABASE_NAME = "agent_sessions.db"
        private const val DATABASE_VERSION = 1
        private const val BUSY_TIMEOUT_MS = 5_000
        private val lock = Any()

        @Volatile
        private var instance: AgentSessionDatabase? = null

        fun get(context: Context): AgentSessionDatabase =
            instance ?: synchronized(lock) {
                instance ?: AgentSessionDatabase(context).also { instance = it }
            }
    }
}
