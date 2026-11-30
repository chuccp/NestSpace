package com.coke.nestspace.agent.session

import com.coke.nestspace.container.ContainerProcessPool
import com.coke.nestspace.container.HeadlessMirrorWindow
import com.coke.nestspace.core.i18n.AppLanguage
import android.content.Context
import com.coke.nestspace.AppGraph
import com.coke.nestspace.container.control.LivePreview
import com.coke.nestspace.data.AgentMessage
import com.coke.nestspace.data.AppSettingsEvents
import com.coke.nestspace.data.LlmConfig
import com.coke.nestspace.data.LlmConfigStore
import com.coke.nestspace.data.SystemPromptStore
import com.coke.nestspace.agent.AgentToolSettings
import com.coke.nestspace.agent.TokenUsageStore
import com.coke.nestspace.agent.memory.MemoryExtractor
import com.coke.nestspace.agent.memory.MemoryStore
import com.coke.nestspace.agent.memory.SkillDrafter
import com.coke.nestspace.agent.memory.SkillStore
import com.coke.nestspace.agent.replay.ReplayManager
import com.coke.nestspace.agent.AssistantWorkerContext
import com.coke.nestspace.agent.RunSummary
import com.coke.nestspace.features.speech.AssistantSpeech
import com.coke.nestspace.features.speech.TtsSettings
import com.coke.nestspace.integrations.service.AssistantTaskForegroundService
import com.coke.nestspace.agent.tools.ContainerDisplayMode
import com.coke.nestspace.agent.definitions.NestSpaceAgents
import com.coke.nestspace.agent.runtime.NestSpaceAgentRunner
import com.coke.nestspace.agent.sdk.RunMetrics
import com.coke.nestspace.agent.sdk.AgentChatBlock
import com.coke.nestspace.agent.sdk.AgentChatMessage
import com.coke.nestspace.agent.sdk.AgentChatRole
import com.coke.nestspace.agent.sdk.AgentChatTool
import com.coke.nestspace.agent.sdk.TokenEstimator
import com.coke.nestspace.agent.llm.ChatServices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Process-wide assistant conversation.
 *
 * The assistant tab, voice sheet and MCP-triggered prompts share the same
 * app-scoped Session host. Conversation history is loaded from SQLite.
 */
object AgentSessionHost {

    private const val OWNER_ID = "local"
    const val localOwnerId = OWNER_ID

    enum class RunOutcome { COMPLETED, FAILED, CANCELLED }


    private fun welcome(): AgentMessage = AgentMessage(
        AgentMessage.Role.AGENT,
        AppLanguage.tr(
            "你好，我是 NestSpace 助手。\n" +
                "点按圆点说话，或点左下角键盘输入；我会记住上下文，继续追问即可。\n" +
                "请先在 空间设置 → 模型设置 配置可用模型，之后才能执行虚拟空间任务。",
            "Hi, I'm the NestSpace assistant.\n" +
                "Tap the dot to speak, or use the keyboard button; I remember the " +
                "context, so just keep asking.\n" +
                "Configure a model in Space settings → Model settings before running " +
                "virtual-space tasks."
        ),
        welcome = true
    )

    private val _messages = MutableStateFlow(listOf(welcome()))

    /** Replace the language-dependent greeting without touching user messages. */
    fun refreshWelcome() {
        _messages.update { current ->
            when {
                current.isEmpty() -> listOf(welcome())
                current.any { it.welcome } ->
                    current.map { if (it.welcome) welcome() else it }
                else -> current
            }
        }
    }
    val messages: StateFlow<List<AgentMessage>> = _messages

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _activeRunOrigin =
        MutableStateFlow(AgentMessage.Origin.LOCAL)
    val activeRunOrigin: StateFlow<AgentMessage.Origin> = _activeRunOrigin

    private val _lastRunOrigin =
        MutableStateFlow(AgentMessage.Origin.LOCAL)
    val lastRunOrigin: StateFlow<AgentMessage.Origin> = _lastRunOrigin

    /** Partial assistant text for the current model response. */
    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Memory extraction is a second, best-effort model call after the answer.
    // It must not keep the assistant busy or delay the next queued task.
    private val memoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val submitLock = Mutex()

    private val sessionLock = Any()
    @Volatile
    private var initialized = false
    private val ready = CompletableDeferred<Unit>()
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var sessionStore: AgentSessionStore? = null
    @Volatile
    private var oldestLoadedStart: Long? = null
    private val persistedUserMessages = ArrayDeque<String>()

    private val _activeMainState = MutableStateFlow<AgentSessionRecord?>(null)
    val activeMainState: StateFlow<AgentSessionRecord?> = _activeMainState

    private val _viewedSession = MutableStateFlow<AgentSessionRecord?>(null)
    val viewedSession: StateFlow<AgentSessionRecord?> = _viewedSession

    private val _sessions = MutableStateFlow<List<AgentSessionRecord>>(emptyList())
    val sessions: StateFlow<List<AgentSessionRecord>> = _sessions

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(sessionLock) {
            if (initialized) return
            val app = context.applicationContext
            if (appContext != null) return
            appContext = app
            val store = AgentSessionStore(app)
            sessionStore = store
            scope.launch(Dispatchers.IO) {
                runCatching {
                    store.markInterrupted()
                    store.ensureActiveMain(
                        ownerId = OWNER_ID,
                        title = AppLanguage.tr("主 Agent", "Main agent")
                    )
                }.onSuccess { session ->
                    _activeMainState.value = session
                    _viewedSession.value = session
                loadSessionMessages(store, session.sessionId)
                _sessions.value = store.listMain("local")
                    initialized = true
                    ready.complete(Unit)
                }.onFailure { error ->
                    ready.completeExceptionally(error)
                }
            }
        }
    }

    private fun awaitReady() {
        if (initialized) return
        appContext?.let(::initialize) ?: return
        runBlocking { ready.await() }
    }

    fun createNewMain(): AgentSessionRecord? {
        awaitReady()
        val store = sessionStore ?: return null
        if (_busy.value) return null
        return runBlocking(Dispatchers.IO) {
            val session = store.createMain(
                ownerId = OWNER_ID,
                title = AppLanguage.tr("主 Agent", "Main agent")
            )
            _activeMainState.value = session
            _viewedSession.value = session
            _sessions.value = store.listMain(OWNER_ID)
            loadSessionMessages(store, session.sessionId)
            session
        }.also {
            LivePreview.clear()
            _lastRun.value = null
        }
    }

    fun clearActiveConversation(): AgentSessionRecord? {
        awaitReady()
        val store = sessionStore ?: return null
        val current = _activeMainState.value ?: return null
        if (_busy.value) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                val replacement = store.clearMainAndCreate(
                    sessionId = current.sessionId,
                    ownerId = OWNER_ID,
                    title = AppLanguage.tr("主 Agent", "Main agent")
                )
                _activeMainState.value = replacement
                _viewedSession.value = replacement
                _sessions.value = store.listMain(OWNER_ID)
                _messages.value = listOf(welcome())
                replacement
            }
        }.getOrNull()
    }

    fun createScreenReaderSession(
        context: Context,
        taskId: String,
        title: String
    ): AgentSessionRecord {
        initialize(context)
        awaitReady()
        val store = requireNotNull(sessionStore)
        return runBlocking(Dispatchers.IO) {
            store.createScreenReader(OWNER_ID, taskId, title)
        }
    }

    fun createWorkerSession(
        context: Context,
        taskId: String,
        creatorSessionId: String?,
        title: String
    ): AgentSessionRecord {
        initialize(context)
        awaitReady()
        val store = requireNotNull(sessionStore)
        return runBlocking(Dispatchers.IO) {
            store.createWorker(
                ownerId = OWNER_ID,
                taskId = taskId,
                creatorSessionId = creatorSessionId,
                parentSessionId = creatorSessionId,
                title = title
            )
        }
    }

    fun updateSessionState(sessionId: String, state: AgentSessionState) {
        awaitReady()
        val store = sessionStore ?: return
        runCatching {
            runBlocking(Dispatchers.IO) {
                store.updateState(sessionId, state)
                refreshActiveSession(store, sessionId)
            }
        }
    }

    fun appendSessionMessage(
        sessionId: String,
        message: AgentMessage
    ) {
        awaitReady()
        val store = sessionStore ?: return
        runCatching {
            runBlocking(Dispatchers.IO) {
                store.appendMessage(sessionId, uiMessageToChat(message))
            }
        }
        if (_viewedSession.value?.sessionId == sessionId) {
            _messages.update { it + message }
        }
    }

    fun appendSessionCommand(
        sessionId: String,
        text: String,
        commandId: String
    ): Boolean {
        awaitReady()
        val store = sessionStore ?: return false
        return runCatching {
            runBlocking(Dispatchers.IO) {
                store.appendUserCommand(
                    sessionId = sessionId,
                    text = text,
                    commandId = commandId,
                    queuedState = AgentSessionState.QUEUED
                )
            }
            true
        }.getOrDefault(false)
    }

    suspend fun persistRunHistory(
        sessionId: String,
        prior: List<AgentChatMessage>,
        latest: List<AgentChatMessage>,
        currentInput: String
    ) {
        awaitReady()
        val store = sessionStore
            ?: throw AgentSessionDeletedException(sessionId)
        persistNewHistory(
            store = store,
            sessionId = sessionId,
            prior = prior,
            latest = latest,
            persistedUserTexts = setOf(currentInput)
        )
    }

    fun restoreMainSession(sessionId: String): Boolean {
        awaitReady()
        val store = sessionStore ?: return false
        if (_busy.value) return false
        return runCatching {
            runBlocking(Dispatchers.IO) {
                store.setActiveMain(sessionId)
                val session = store.get(sessionId)
                    ?: throw AgentSessionDeletedException(sessionId)
                _activeMainState.value = session
                _viewedSession.value = session
                _sessions.value = store.listMain(OWNER_ID)
                loadSessionMessages(store, sessionId)
            }
            LivePreview.clear()
            _lastRun.value = null
            true
        }.getOrDefault(false)
    }

    fun previewSession(sessionId: String): Boolean {
        awaitReady()
        val store = sessionStore ?: return false
        return runCatching {
            runBlocking(Dispatchers.IO) {
                val session = store.get(sessionId)
                    ?: throw AgentSessionDeletedException(sessionId)
                if (session.kind != AgentSessionKind.MAIN ||
                    session.retention != AgentSessionRetention.DURABLE
                ) {
                    throw IllegalArgumentException("Session is not durable")
                }
                _viewedSession.value = session
                loadSessionMessages(store, sessionId)
            }
            LivePreview.clear()
            true
        }.getOrDefault(false)
    }

    fun refreshSessions() {
        awaitReady()
        val store = sessionStore ?: return
        _sessions.value = runBlocking(Dispatchers.IO) {
            store.listMain(OWNER_ID)
        }
    }

    suspend fun loadTaskMessages(
        taskId: String,
        sessionId: String? = null
    ): List<AgentMessage> {
        awaitReady()
        val store = sessionStore ?: return emptyList()
        val session = if (sessionId != null) {
            store.get(sessionId)
        } else {
            store.findByTaskId(taskId)
        } ?: return emptyList()
        if (session.kind != AgentSessionKind.WORKER &&
            session.kind != AgentSessionKind.SCREEN_READER
        ) {
            return emptyList()
        }
        return withContext(Dispatchers.IO) {
            storedMessagesToUi(store.loadLatest(session.sessionId, limit = 160).messages)
        }
    }

    fun saveDraft(text: String) {
        val store = sessionStore ?: return
        val session = _viewedSession.value ?: return
        if (session.retention != AgentSessionRetention.DURABLE) return
        scope.launch(Dispatchers.IO) {
            runCatching { store.updateDraft(session.sessionId, text) }
        }
    }

    fun deleteSession(sessionId: String): Boolean {
        awaitReady()
        val store = sessionStore ?: return false
        if (_busy.value && _activeMainState.value?.sessionId == sessionId) return false
        return runCatching {
            runBlocking(Dispatchers.IO) {
                if (_activeMainState.value?.sessionId == sessionId) {
                    store.delete(sessionId)
                    val replacement = store.ensureActiveMain(
                        OWNER_ID,
                        AppLanguage.tr("主 Agent", "Main agent")
                    )
                    _activeMainState.value = replacement
                    _viewedSession.value = replacement
                    loadSessionMessages(store, replacement.sessionId)
                } else {
                    store.delete(sessionId)
                    if (_viewedSession.value?.sessionId == sessionId) {
                        val active = _activeMainState.value
                        _viewedSession.value = active
                        if (active != null) {
                            loadSessionMessages(store, active.sessionId)
                        }
                    }
                }
                _sessions.value = store.listMain(OWNER_ID)
            }
            true
        }.getOrDefault(false)
    }

    suspend fun loadOlderMessages(): Boolean {
        awaitReady()
        val store = sessionStore ?: return false
        val session = _viewedSession.value ?: return false
        if (session.kind != AgentSessionKind.MAIN ||
            session.retention != AgentSessionRetention.DURABLE
        ) {
            return false
        }
        val storedStart = oldestLoadedStart ?: return false
        return runCatching {
            val page = withContext(Dispatchers.IO) {
                store.loadOlder(AgentMessageCursor(session.sessionId, storedStart))
            }
            val older = storedMessagesToUi(page.messages)
            if (older.isNotEmpty()) {
                _messages.update { older + it }
                oldestLoadedStart = page.messages.firstOrNull()?.start
            }
            page.hasMore
        }.getOrDefault(false)
    }

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var runContext: Context? = null

    private data class PendingTask(
        val context: Context,
        val sessionId: String,
        val text: String,
        val origin: AgentMessage.Origin,
        val displayMode: ContainerDisplayMode,
        val parentTaskId: String?,
        val onFinished: ((RunOutcome, String?) -> Unit)?
    )

    private val stateLock = Any()
    private val pendingTasks = ArrayDeque<PendingTask>()
    private val steeringQueue = ArrayDeque<String>()
    private val _queuedSteering = MutableStateFlow(0)

    /** Number of follow-up messages waiting for the next model step. */
    val queuedSteering: StateFlow<Int> = _queuedSteering

    private val _lastRun = MutableStateFlow<RunSummary?>(null)

    /** Metrics from the most recently completed run. */
    val lastRun: StateFlow<RunSummary?> = _lastRun

    fun dismissLastRun() {
        _lastRun.value = null
    }

    /**
     * Submit a user turn.
     *
     * While a run is active, [queueIfBusy] false treats the text as steering:
     * it is injected before the next model step, or answered immediately if
     * the run has nothing left to do. [queueIfBusy] true is used by scheduled
     * tasks and MCP clients: their task waits for the current run to finish
     * instead of failing.
     */
    fun submit(
        context: Context,
        command: String,
        queueIfBusy: Boolean = false,
        origin: AgentMessage.Origin = AgentMessage.Origin.LOCAL,
        displayMode: ContainerDisplayMode = ContainerDisplayMode.AUTO,
        parentTaskId: String? = null,
        commandId: String = UUID.randomUUID().toString(),
        onFinished: ((RunOutcome, String?) -> Unit)? = null
    ): Boolean {
        val text = command.trim()
        if (text.isBlank()) return false
        val app = context.applicationContext
        initialize(app)
        awaitReady()
        val store = requireNotNull(sessionStore)
        val session = requireNotNull(_activeMainState.value)
        val stored = runCatching {
            runBlocking(Dispatchers.IO) {
                store.appendUserCommand(
                    sessionId = session.sessionId,
                    text = text,
                    commandId = commandId,
                    queuedState = if (_busy.value) session.state else AgentSessionState.QUEUED
                )
            }
        }.getOrElse {
            if (it is AgentCommandConflictException) return false
            throw it
        }
        if (!stored.created) {
            runBlocking(Dispatchers.IO) {
                refreshActiveSession(store, session.sessionId)
            }
            return true
        }
        synchronized(stateLock) {
            persistedUserMessages.addLast(text)
        }
        _messages.update {
            it + AgentMessage(AgentMessage.Role.USER, text, origin = origin)
        }
        runBlocking(Dispatchers.IO) {
            refreshActiveSession(store, session.sessionId)
        }
        AssistantTaskForegroundService.ensureStarted(app)
        synchronized(stateLock) {
            if (_busy.value) {
                if (queueIfBusy) {
                    pendingTasks.addLast(
                        PendingTask(
                            app,
                            session.sessionId,
                            text,
                            origin,
                            displayMode,
                            parentTaskId,
                            onFinished
                        )
                    )
                } else {
                    steeringQueue.addLast(text)
                    _queuedSteering.value = steeringQueue.size
                }
                return true
            }
            _busy.value = true
        }
        startJob(
            app,
            session.sessionId,
            text,
            origin,
            displayMode,
            parentTaskId,
            onFinished
        )
        return true
    }

    /** Add a steering message to the active run. Returns false when idle. */
    fun steer(text: String): Boolean {
        val value = text.trim()
        if (value.isBlank()) return false
        synchronized(stateLock) {
            if (!_busy.value) return false
            steeringQueue.addLast(value)
            _queuedSteering.value = steeringQueue.size
        }
        return true
    }

    fun clearSteering(): Int {
        synchronized(stateLock) {
            val count = steeringQueue.size
            steeringQueue.clear()
            _queuedSteering.value = 0
            return count
        }
    }

    private fun startJob(
        app: Context,
        sessionId: String,
        text: String,
        origin: AgentMessage.Origin,
        displayMode: ContainerDisplayMode,
        parentTaskId: String?,
        onFinished: ((RunOutcome, String?) -> Unit)?
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            submitLock.withLock {
                executeRun(
                    app,
                    sessionId,
                    text,
                    origin,
                    displayMode,
                    parentTaskId,
                    onFinished
                )
            }
        }
        synchronized(stateLock) { currentJob = job }
        job.invokeOnCompletion {
            synchronized(stateLock) {
                if (currentJob === job) currentJob = null
            }
        }
        if (!job.start()) {
            synchronized(stateLock) {
                currentJob = null
                _busy.value = false
            }
            runCatching { onFinished?.invoke(RunOutcome.FAILED, null) }
        }
    }

    private suspend fun executeRun(
        app: Context,
        sessionId: String,
        text: String,
        origin: AgentMessage.Origin,
        displayMode: ContainerDisplayMode,
        parentTaskId: String?,
        onFinished: ((RunOutcome, String?) -> Unit)?
    ) {
        runContext = app
        _activeRunOrigin.value = origin
        LivePreview.clear()
        _lastRun.value = null
        _streamingText.value = ""
        val runStartedAt = System.currentTimeMillis()
        val metrics = RunMetrics()
        val store = requireNotNull(sessionStore)
        var outcome = RunOutcome.FAILED
        var answer: String? = null
        var runFailed = false
        var finalRawHistory: List<AgentChatMessage>? = null
        val consumedSteering = mutableListOf<String>()
        val usedSkills = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        try {
            withContext(Dispatchers.IO) {
                store.updateState(sessionId, AgentSessionState.RUNNING)
                refreshActiveSession(store, sessionId)
            }
            currentCoroutineContext().ensureActive()
            val state = LlmConfigStore(app).load()
            val config = state.configs.firstOrNull { it.id == state.activeId }
                ?: state.configs.firstOrNull()
            var priorAssistantAnswer: String? = null

            if (config != null && config.isConfigured) {
                val runtime = NestSpaceAgentRunner.runtime(
                    AppGraph.registry(app),
                    NestSpaceAgents.mainKey
                )
                val memoryContext = withContext(Dispatchers.IO) {
                    MemoryStore(app).contextFor(text)
                }
                val skillIndex = withContext(Dispatchers.IO) {
                    SkillStore(app).enabledIndex()
                }
                val workerContext = withContext(Dispatchers.IO) {
                    AssistantWorkerContext.forOwner(OWNER_ID)
                }
                val priorHistory = prepareHistoryForSession(
                    context = app,
                    config = config,
                    sessionId = sessionId,
                    currentInput = text,
                    memoryContext = memoryContext,
                    skillIndex = skillIndex,
                    workerContext = workerContext
                )
                priorAssistantAnswer = priorHistory.asReversed()
                    .firstOrNull { it.role == AgentChatRole.ASSISTANT }
                    ?.text
                    ?.takeIf { it.isNotBlank() }
                    ?.take(1_500)
                ReplayManager.begin(text)
                val trace = runtime.run(
                    config = config,
                    command = text,
                    sessionId = sessionId,
                    ownerId = OWNER_ID,
                    parentTaskId = parentTaskId,
                    displayMode = displayMode,
                    history = priorHistory,
                    memoryContext = memoryContext,
                    skillIndex = skillIndex,
                    workerContext = workerContext,
                    onToolCall = { name, args ->
                        _streamingText.value = ""
                        ReplayManager.record(name, args)
                    },
                    onMessage = { message ->
                        val alreadyPersisted =
                            message.role == AgentMessage.Role.USER &&
                                consumePersistedUserMessage(message.text)
                        if (!alreadyPersisted) {
                            _messages.update { it + message.copy(origin = origin) }
                        }
                    },
                    onHistory = { finalRawHistory = it },
                    steeringProvider = {
                        drainSteering().also { consumedSteering += it }
                    },
                    metrics = metrics,
                    onTextDelta = { delta ->
                        _streamingText.update { it + delta }
                    },
                    onSkillUsed = { id -> usedSkills += id }
                )
                runFailed = trace.any { it.role == AgentMessage.Role.ERROR }
                answer = trace.lastOrNull { it.role == AgentMessage.Role.AGENT }?.text
                    ?: trace.lastOrNull { it.role == AgentMessage.Role.ERROR }?.text
                withContext(Dispatchers.IO) {
                    persistNewHistory(
                        store = store,
                        sessionId = sessionId,
                        prior = priorHistory,
                        latest = finalRawHistory.orEmpty(),
                        persistedUserTexts = buildSet {
                            add(text)
                            addAll(consumedSteering)
                        }
                    )
                    if (runFailed && !answer.isNullOrBlank() &&
                        finalRawHistory.orEmpty().none { it.text == answer }
                    ) {
                        store.appendMessage(
                            sessionId,
                            chatText(AgentChatRole.ASSISTANT, answer)
                        )
                    }
                }
            } else {
                val message = AppLanguage.tr(
                    "尚未配置可用模型，请先在 空间设置 → 模型设置 中完成配置。",
                    "No model is configured. Set one up in Space settings → Model settings."
                )
                _messages.update {
                    it + AgentMessage(
                        AgentMessage.Role.ERROR,
                        message,
                        origin = origin
                    )
                }
                withContext(Dispatchers.IO) {
                    store.appendMessage(
                        sessionId,
                        chatText(AgentChatRole.ASSISTANT, message)
                    )
                    store.updateState(sessionId, AgentSessionState.FAILED)
                    refreshActiveSession(store, sessionId)
                }
                answer = message
                runFailed = true
            }
            currentCoroutineContext().ensureActive()
            val finalState = if (runFailed) {
                AgentSessionState.FAILED
            } else {
                AgentSessionState.IDLE
            }
            _lastRun.value = withContext(NonCancellable + Dispatchers.IO) {
                store.updateState(sessionId, finalState)
                refreshActiveSession(store, sessionId)
                RunSummary(
                    id = UUID.randomUUID().toString(),
                    command = text,
                    startedAt = runStartedAt,
                    endedAt = System.currentTimeMillis(),
                    status = if (runFailed) {
                        "error"
                    } else {
                        "done"
                    },
                    summary = answer.orEmpty(),
                    eventCount = _messages.value.size,
                    modelRequests = metrics.snapshot().modelRequests,
                    toolCalls = metrics.snapshot().toolCalls,
                    inputTokens = metrics.snapshot().inputTokens,
                    outputTokens = metrics.snapshot().outputTokens,
                    reasoningTokens = metrics.snapshot().reasoningTokens,
                    cachedInputTokens = metrics.snapshot().cachedInputTokens,
                    hasMetrics = true
                )
            }
            if (runFailed) {
                ReplayManager.abort()
                outcome = RunOutcome.FAILED
            } else {
                ReplayManager.complete()
                outcome = RunOutcome.COMPLETED
                showPendingMemoryCards(app, runStartedAt, origin)
                showPendingSkillCards(app, runStartedAt, origin)
                val replay = ReplayManager.last()
                if (config?.isConfigured == true &&
                    replay != null &&
                    SkillDrafter.eligible(replay.steps.map { it.name })
                ) {
                    scheduleSkillDraft(
                        app = app,
                        config = config,
                        goal = text,
                        answer = answer,
                        toolNames = replay.steps.map { it.name },
                    runStartedAt = runStartedAt,
                    origin = origin
                    )
                }
                val memoryContext = listOfNotNull(
                    priorAssistantAnswer?.let { "上一轮助手回复：\n$it" },
                    answer?.let { "本轮助手回复：\n$it" }
                ).joinToString("\n\n")
                scheduleMemoryExtraction(
                    app,
                    config,
                    text,
                    consumedSteering,
                    memoryContext,
                    runStartedAt,
                    origin
                )
            }
        } catch (cancelled: CancellationException) {
            val summary = buildStopSummary(text)
            _messages.update {
                it + AgentMessage(
                    AgentMessage.Role.AGENT,
                    summary,
                    origin = origin
                )
            }
            withContext(NonCancellable + Dispatchers.IO) {
                store.appendMessage(
                    sessionId,
                    chatText(AgentChatRole.ASSISTANT, summary)
                )
                store.updateState(sessionId, AgentSessionState.CANCELLED)
                refreshActiveSession(store, sessionId)
            }
            answer = summary
            ReplayManager.abort()
            outcome = RunOutcome.CANCELLED
            _lastRun.value = RunSummary(
                id = UUID.randomUUID().toString(),
                command = text,
                startedAt = runStartedAt,
                endedAt = System.currentTimeMillis(),
                status = "stopped",
                summary = summary,
                eventCount = _messages.value.size,
                hasMetrics = true
            )
            throw cancelled
        } catch (t: Throwable) {
            val message = AppLanguage.tr(
                "助手执行失败：${t.message ?: t.javaClass.simpleName}",
                "Assistant failed: ${t.message ?: t.javaClass.simpleName}"
            )
            withContext(NonCancellable + Dispatchers.IO) {
                store.appendMessage(
                    sessionId,
                    chatText(AgentChatRole.ASSISTANT, message)
                )
                store.updateState(sessionId, AgentSessionState.FAILED)
                refreshActiveSession(store, sessionId)
            }
            _lastRun.value = RunSummary(
                id = UUID.randomUUID().toString(),
                command = text,
                startedAt = runStartedAt,
                endedAt = System.currentTimeMillis(),
                status = "error",
                summary = message,
                eventCount = _messages.value.size,
                hasMetrics = true
            )
            _messages.update {
                it + AgentMessage(
                    AgentMessage.Role.ERROR,
                    message,
                    origin = origin
                )
            }
            answer = message
            ReplayManager.abort()
            outcome = RunOutcome.FAILED
        } finally {
            _streamingText.value = ""
            _lastRunOrigin.value = origin
            if (usedSkills.isNotEmpty() && outcome != RunOutcome.CANCELLED) {
                val success = outcome == RunOutcome.COMPLETED
                memoryScope.launch {
                    val store = SkillStore(app)
                    usedSkills.forEach { store.recordOutcome(it, success) }
                }
            }
            advanceAfterRun(app, onFinished, outcome, answer)
        }
    }

    private fun scheduleSkillDraft(
        app: Context,
        config: LlmConfig,
        goal: String,
        answer: String?,
        toolNames: List<String>,
        runStartedAt: Long,
        origin: AgentMessage.Origin
    ) {
        memoryScope.launch {
            val existing = runCatching { SkillStore(app).list() }.getOrDefault(emptyList())
            val draft = runCatching {
                SkillDrafter.draft(
                    context = app,
                    config = config,
                    goal = goal,
                    answer = answer.orEmpty(),
                    toolNames = toolNames,
                    existing = existing
                )
            }.getOrNull()
            if (draft != null) {
                AppSettingsEvents.notifyChanged()
                showPendingSkillCards(app, runStartedAt, origin)
            }
        }
    }

    private fun scheduleMemoryExtraction(
        app: Context,
        config: LlmConfig?,
        command: String,
        steering: List<String>,
        contextSummary: String?,
        runStartedAt: Long,
        origin: AgentMessage.Origin
    ) {
        if (config?.isConfigured != true) return
        val utterances = listOf(command) + steering
        if (!MemoryExtractor.mightContainMemory(utterances.joinToString("\n"))) return
        memoryScope.launch {
            runCatching {
                MemoryExtractor.extract(
                    app,
                    config,
                    utterances,
                    contextSummary = contextSummary
                )
            }
            showPendingMemoryCards(app, runStartedAt, origin)
        }
    }

    /** Persist the enable/ignore state on the inline skill card across tab switches. */
    fun resolveSkillCard(id: String, enabled: Boolean) {
        val decision = if (enabled) "enabled" else "ignored"
        _messages.update { current ->
            current.map {
                if (it.pendingSkillId == id && it.skillDecision == null) {
                    it.copy(skillDecision = decision)
                } else {
                    it
                }
            }
        }
    }

    fun dismissSkillCard(id: String) {
        _messages.update { current ->
            current.filterNot { it.pendingSkillId == id }
        }
    }

    /** Persist the confirm/ignore state on the inline card across tab switches. */
    fun resolveMemoryCard(id: String, approved: Boolean) {
        val decision = if (approved) "approved" else "ignored"
        _messages.update { current ->
            current.map {
                if (it.pendingMemoryId == id && it.memoryDecision == null) {
                    it.copy(memoryDecision = decision)
                } else {
                    it
                }
            }
        }
    }

    /**
     * Pending procedures are confirmed in the conversation, not in settings.
     * Add one card per pending memory created by this run; a memory id already
     * present in the transcript is never duplicated.
     */
    private fun showPendingMemoryCards(
        app: Context,
        runStartedAt: Long,
        origin: AgentMessage.Origin
    ) {
        memoryScope.launch {
            val pending = runCatching {
                MemoryStore(app).list().filter {
                    !it.approved && it.createdAt >= runStartedAt
                }
            }.getOrDefault(emptyList())
            if (pending.isEmpty()) return@launch
            _messages.update { current ->
                val shown = current.mapNotNull { it.pendingMemoryId }.toSet()
                val fresh = pending.filter { it.id !in shown }
                if (fresh.isEmpty()) {
                    current
                } else {
                    current + fresh.map {
                        AgentMessage(
                            AgentMessage.Role.AGENT,
                            it.content,
                            origin = origin,
                            pendingMemoryId = it.id
                        )
                    }
                }
            }
        }
    }

    /**
     * Newly saved skills are disabled by default. Offer to enable them right in
     * the conversation instead of sending the user back to settings.
     */
    private fun showPendingSkillCards(
        app: Context,
        runStartedAt: Long,
        origin: AgentMessage.Origin
    ) {
        memoryScope.launch {
            val pending = runCatching {
                SkillStore(app).list().filter {
                    !it.builtIn && !it.enabled && it.createdAt >= runStartedAt
                }
            }.getOrDefault(emptyList())
            if (pending.isEmpty()) return@launch
            _messages.update { current ->
                val shown = current.mapNotNull { it.pendingSkillId }.toSet()
                val fresh = pending.filter { it.id !in shown }
                if (fresh.isEmpty()) {
                    current
                } else {
                    current + fresh.map {
                        AgentMessage(
                            AgentMessage.Role.AGENT,
                            "${it.name}：${it.description.ifBlank { it.body.take(240) }}",
                            origin = origin,
                            pendingSkillId = it.id
                        )
                    }
                }
            }
        }
    }

    private fun advanceAfterRun(
        app: Context,
        onFinished: ((RunOutcome, String?) -> Unit)?,
        outcome: RunOutcome,
        answer: String?
    ) {
        speakFinalResult(app, outcome, answer)
        val next: PendingTask?
        synchronized(stateLock) {
            currentJob = null
            // A message that arrived after the runtime's last drain still
            // deserves an answer: promote it to a follow-up run.
            val leftovers = drainSteeringLocked()
            if (leftovers.isNotEmpty()) {
                val sessionId = _activeMainState.value?.sessionId.orEmpty()
                pendingTasks.addFirst(
                    PendingTask(
                        app,
                        sessionId,
                        leftovers.joinToString("\n\n"),
                        AgentMessage.Origin.LOCAL,
                        ContainerDisplayMode.AUTO,
                        null,
                        null
                    )
                )
            }
            next = pendingTasks.removeFirstOrNull()
            if (next == null) _busy.value = false
        }
        runCatching { onFinished?.invoke(outcome, answer) }
        if (next != null) {
            startJob(
                next.context,
                next.sessionId,
                next.text,
                next.origin,
                next.displayMode,
                next.parentTaskId,
                next.onFinished
            )
        } else {
            // Start the grace period only after the whole assistant task has
            // finished. Tool completion is not task completion, and a queued
            // follow-up must be able to use the existing mirror.
            HeadlessMirrorWindow.scheduleAutoClose()
        }
    }

    private fun speakFinalResult(
        app: Context,
        outcome: RunOutcome,
        answer: String?
    ) {
        if (outcome != RunOutcome.COMPLETED || answer.isNullOrBlank()) return
        val config = TtsSettings.load(app)
        if (!config.enabled) return
        memoryScope.launch {
            runCatching {
                AssistantSpeech.speak(
                    context = app,
                    text = answer,
                    providerId = config.providerId,
                    interrupt = true
                )
            }
        }
    }

    private fun drainSteering(): List<String> = synchronized(stateLock) {
        drainSteeringLocked()
    }

    private fun drainSteeringLocked(): List<String> {
        if (steeringQueue.isEmpty()) return emptyList()
        val items = steeringQueue.toList()
        steeringQueue.clear()
        _queuedSteering.value = 0
        return items
    }

    /** Stop the current run. The run's stop summary is appended by [submit]. */
    fun cancel(): Boolean {
        val job = currentJob ?: return false
        val app = runContext
        _activeMainState.value?.let { session ->
            updateSessionState(session.sessionId, AgentSessionState.STOPPING)
        }
        synchronized(stateLock) {
            steeringQueue.clear()
            _queuedSteering.value = 0
        }
        _streamingText.value = ""
        job.cancel(CancellationException("user stopped"))
        // A tool can be blocked in a Binder call to a stalled container main
        // thread. Closing that slot makes the call fail fast instead of
        // leaving the stop button waiting for the full tool timeout.
        if (app != null) {
            memoryScope.launch {
                val slot = ContainerProcessPool.lastSlot()
                if (slot != null) ContainerProcessPool.closeSlot(app, slot)
                HeadlessMirrorWindow.hide()
            }
        }
        return true
    }

    fun append(message: AgentMessage) {
        val sessionId = _viewedSession.value?.sessionId
        if (sessionId != null) {
            appendSessionMessage(sessionId, message)
        } else {
            _messages.update { it + message }
        }
    }

    private suspend fun loadSessionMessages(
        store: AgentSessionStore,
        sessionId: String
    ) {
        val page = store.loadLatest(sessionId)
        oldestLoadedStart = page.messages.firstOrNull()?.start
        val loaded = storedMessagesToUi(page.messages)
        _messages.value = loaded.ifEmpty { listOf(welcome()) }
    }

    suspend fun prepareHistoryForSession(
        context: Context,
        config: LlmConfig,
        sessionId: String,
        currentInput: String,
        memoryContext: String?,
        skillIndex: String?,
        workerContext: String?
    ): List<AgentChatMessage> {
        awaitReady()
        val store = sessionStore
            ?: throw AgentSessionDeletedException(sessionId)
        val session = store.get(sessionId)
            ?: throw AgentSessionDeletedException(sessionId)
        val budget = config.contextTokens.coerceAtLeast(1)
        val systemPrompt = buildString {
            append(SystemPromptStore(context).load())
            memoryContext?.takeIf(String::isNotBlank)?.let { append("\n\n").append(it) }
            skillIndex?.takeIf(String::isNotBlank)?.let { append("\n\n").append(it) }
            workerContext?.takeIf(String::isNotBlank)?.let { append("\n\n").append(it) }
        }
        val tools = AgentToolSettings.availableToolSpecs(AppGraph.registry(context))
            .map {
                AgentChatTool(
                    name = it.name,
                    description = it.description,
                    inputSchema = it.inputSchema
                )
            }
        val usageStore = TokenUsageStore.get(context)
        val compressor = SummaryCompressor(
            ChatServices.create(config) { usage, purpose ->
                usageStore.record(
                    config,
                    usage,
                    kind = purpose,
                    sessionId = sessionId
                )
            }
        )
        val previousSummary = session.compression.contentJson?.let { encoded ->
            runCatching { AgentChatJsonCodec.decodeBlocks(encoded) }.getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?.let {
                    AgentChatMessage(
                        if (session.compression.role == "assistant") {
                            AgentChatRole.ASSISTANT
                        } else {
                            AgentChatRole.USER
                        },
                        it
                    )
                }
        }
        val storedMessages = store.transcript(sessionId)
            .filter {
                it.start + it.offset > session.compression.start
            }
        val candidate = try {
            compressor.compress(
                SummaryCompressionInput(
                    session = session,
                    previousSummary = previousSummary,
                    messages = storedMessages,
                    systemPrompt = systemPrompt,
                    tools = tools,
                    maxOutputTokens = config.maxTokens,
                    contextBudgetTokens = budget,
                    model = config.model
                )
            )
        } catch (error: AgentCompressionException) {
            throw error
        }
        if (candidate != null) {
            val committed = store.updateSummary(
                sessionId = sessionId,
                expectedVersion = session.compression.version,
                contentJson = AgentChatJsonCodec.encode(candidate.summary),
                role = "user",
                start = candidate.start,
                sourceTokens = candidate.sourceTokens,
                resultTokens = candidate.resultTokens,
                model = config.model,
                provider = config.protocol.name.lowercase()
            )
            if (!committed) {
                val current = store.get(sessionId)
                    ?: throw AgentSessionDeletedException(sessionId)
                if (current.compression.watermark > budget) {
                    throw AgentCompressionException(
                        "Compression snapshot changed and still exceeds the context budget"
                    )
                }
            }
            return withoutCurrentInput(
                store.loadModelHistory(sessionId),
                currentInput
            )
        }
        val history = store.loadModelHistory(sessionId)
        val fixed = TokenEstimator.estimateText(systemPrompt) +
            tools.sumOf {
                TokenEstimator.estimateText(it.name) +
                    TokenEstimator.estimateText(it.description) +
                    TokenEstimator.estimateText(it.inputSchema.toString())
            } +
            config.maxTokens
        val estimated = fixed + TokenEstimator.estimateMessages(history)
        if (maxOf(session.compression.watermark, estimated) > budget) {
            throw AgentCompressionException("Context exceeds budget and summary failed")
        }
        return withoutCurrentInput(history, currentInput)
    }

    private fun withoutCurrentInput(
        history: List<AgentChatMessage>,
        currentInput: String
    ): List<AgentChatMessage> {
        val last = history.lastOrNull() ?: return history
        val isCurrent = last.role == AgentChatRole.USER &&
            last.blocks.size == 1 &&
            (last.blocks.single() as? AgentChatBlock.Text)?.text == currentInput
        return if (isCurrent) history.dropLast(1) else history
    }

    private suspend fun persistNewHistory(
        store: AgentSessionStore,
        sessionId: String,
        prior: List<AgentChatMessage>,
        latest: List<AgentChatMessage>,
        persistedUserTexts: Set<String>
    ) {
        if (latest.isEmpty()) return
        var common = 0
        while (common < prior.size && common < latest.size &&
            AgentChatJsonCodec.encode(prior[common]) ==
            AgentChatJsonCodec.encode(latest[common])
        ) {
            common++
        }
        latest.drop(common).forEach { message ->
            val alreadyStoredCommand =
                message.role == AgentChatRole.USER &&
                    message.blocks.size == 1 &&
                    (message.blocks.single() as? AgentChatBlock.Text)
                        ?.text
                        ?.let { it in persistedUserTexts } == true
            if (!alreadyStoredCommand) {
                store.appendMessage(sessionId, message)
            }
        }
    }

    private fun storedMessagesToUi(messages: List<StoredAgentMessage>): List<AgentMessage> {
        val toolNames = messages
            .flatMap { it.message.blocks }
            .filterIsInstance<AgentChatBlock.ToolUse>()
            .associate { it.id to it.name }
        return messages.flatMap { stored ->
            val toolResults = stored.message.blocks
                .filterIsInstance<AgentChatBlock.ToolResult>()
            if (toolResults.isNotEmpty()) {
                return@flatMap toolResults.map { result ->
                    AgentMessage(
                        AgentMessage.Role.TOOL,
                        "${toolNames[result.toolUseId] ?: "tool"} -> " +
                            "${if (result.isError) "error" else "ok"}\n" +
                            result.content.take(4_000)
                    )
                }
            }
            val text = stored.message.text
            if (text.isBlank()) return@flatMap emptyList()
            listOf(
                AgentMessage(
                    if (stored.message.role == AgentChatRole.ASSISTANT) {
                        AgentMessage.Role.AGENT
                    } else {
                        AgentMessage.Role.USER
                    },
                    text
                )
            )
        }
    }

    private fun uiMessageToChat(message: AgentMessage): AgentChatMessage =
        chatText(
            if (message.role == AgentMessage.Role.USER ||
                message.role == AgentMessage.Role.TOOL
            ) {
                AgentChatRole.USER
            } else {
                AgentChatRole.ASSISTANT
            },
            message.text
        )

    private fun chatText(role: AgentChatRole, text: String): AgentChatMessage =
        AgentChatMessage(
            role,
            listOf(AgentChatBlock.Text(text))
        )

    private fun consumePersistedUserMessage(text: String): Boolean =
        synchronized(stateLock) {
            val index = persistedUserMessages.indexOfFirst { it == text }
            if (index >= 0) {
                persistedUserMessages.removeAt(index)
                true
            } else {
                false
            }
        }

    private suspend fun refreshActiveSession(
        store: AgentSessionStore,
        sessionId: String
    ) {
        store.get(sessionId)?.let { session ->
            if (session.activeMain) {
                _activeMainState.value = session
            }
            if (_viewedSession.value?.sessionId == sessionId || session.activeMain) {
                _viewedSession.value = session
            }
            _sessions.value = store.listMain("local")
        }
    }

    private fun buildStopSummary(command: String): String = AppLanguage.tr(
        "已停止当前任务。\n目标：${command.take(240)}",
        "Current task stopped.\nGoal: ${command.take(240)}"
    )
}
