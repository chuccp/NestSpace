package com.coke.nestspace.features.agent

import com.coke.nestspace.container.ContainerProcessPool
import com.coke.nestspace.container.HeadlessMirrorWindow
import com.coke.nestspace.core.i18n.AppLanguage
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.coke.nestspace.agent.AssistantBridge
import com.coke.nestspace.agent.session.AgentSessionHost
import com.coke.nestspace.agent.AssistantTaskCoordinator
import com.coke.nestspace.agent.AssistantTaskPrimaryAction
import com.coke.nestspace.agent.AssistantTaskUiState
import com.coke.nestspace.agent.assistantTaskGoalForDisplay
import com.coke.nestspace.agent.keepsLivePreviewVisible
import com.coke.nestspace.agent.ChildRunRegistry
import com.coke.nestspace.container.control.ContainerPreviewCapture
import com.coke.nestspace.container.control.LivePreview
import com.coke.nestspace.agent.ToolPermissionLevel
import com.coke.nestspace.features.assistant.FloatingDotOverlay
import com.coke.nestspace.features.browser.BrowserSession
import com.coke.nestspace.features.speech.AssistantSpeech
import com.coke.nestspace.data.AgentMessage
import com.coke.nestspace.data.AppSettingsEvents
import com.coke.nestspace.data.LlmConfig
import com.coke.nestspace.data.ReasoningEffort
import com.coke.nestspace.agent.memory.MemoryStore
import com.coke.nestspace.agent.memory.SkillStore
import com.coke.nestspace.plugins.host.AgentPluginSupport
import com.coke.nestspace.AppGraph
import com.coke.nestspace.agent.task.McpTaskClassifier
import com.coke.nestspace.agent.task.OperationTaskRegistry
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.json.JSONObject

private fun taskIdFromToolMessage(message: AgentMessage): String? {
    if (message.role != AgentMessage.Role.TOOL) return null
    val marker = "${AgentPluginSupport.TOOL_DISPLAY_MARKER} "
    val raw = if (message.text.contains(marker)) {
        message.text.substringAfter(marker)
            .substringAfter('\n', "")
    } else {
        message.text.substringAfter('\n', "")
    }
    val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    if (!json.optBoolean("started") && !json.optBoolean("attached")) return null
    return json.optString("task_id").takeIf(String::isNotBlank)
}

private val taskUuid = Regex(
    "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
        "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
)

private val assistantTaskControlTools = setOf(
    "spawn_agent",
    "agent_task_list",
    "agent_task_status",
    "agent_task_supplement",
    "agent_task_pause",
    "agent_task_resume",
    "agent_task_cancel",
    "agent_task_cancel_queued"
)

private fun isAssistantTaskControlMessage(message: AgentMessage): Boolean {
    if (message.role != AgentMessage.Role.TOOL) return false
    val name = message.text.substringBefore(" -> ")
        .substringBefore('\n')
        .trim()
    return name in assistantTaskControlTools
}

private fun userFacingAssistantText(text: String): String {
    val lower = text.lowercase()
    val hasTaskDetails = lower.contains("task id") ||
        lower.contains("task_id") ||
        text.contains("任务 ID", ignoreCase = true)
    if (!hasTaskDetails) return text
    return text.lineSequence()
        .filterNot { line ->
            val value = line.trim()
            val normalized = value.removePrefix("**").removeSuffix("**").trim()
            val idHeader = normalized.startsWith("Task ID", ignoreCase = true) ||
                normalized.startsWith("任务 ID", ignoreCase = true)
            idHeader || taskUuid.matches(normalized)
        }
        .joinToString("\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}

/**
 * Conversation surface for the on-device agent.
 *
 * The visual language follows current desktop agent clients: a quiet
 * assistant identity header, an editorial transcript, collapsible tool
 * activity, and a composer that owns model + reasoning controls.
 */
@Composable
internal fun AgentScreen(
    messages: List<AgentMessage>,
    llmConfig: LlmConfig,
    llmConfigs: List<LlmConfig>,
    activeLlmId: String,
    busy: Boolean,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onClear: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenMcpTasks: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenModelSettings: () -> Unit,
    permissionLevel: ToolPermissionLevel,
    onPermissionLevelChange: (ToolPermissionLevel) -> Unit,
    onOpenPermissionSettings: () -> Unit,
    onOpenChildRuns: () -> Unit,
    onSelectModel: (String) -> Unit,
    onReasoningEffortChange: (ReasoningEffort) -> Unit
) {
    var input by remember { mutableStateOf(AssistantBridge.currentInput.value) }
    val listState = rememberLazyListState()
    var followLatest by remember { mutableStateOf(true) }
    var loadingOlder by remember { mutableStateOf(false) }
    var noMoreOlder by remember { mutableStateOf(false) }
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.isScrollInProgress
        }
            .distinctUntilChanged()
            .collect { (firstIndex, scrolling) ->
                if (!scrolling || firstIndex != 0 || loadingOlder || noMoreOlder) {
                    return@collect
                }
                loadingOlder = true
                val beforeCount = AgentSessionHost.messages.value.size
                val beforeOffset = listState.firstVisibleItemScrollOffset
                val hasMore = AgentSessionHost.loadOlderMessages()
                withFrameNanos { }
                val added = AgentSessionHost.messages.value.size - beforeCount
                if (added > 0) {
                    listState.scrollToItem(added + firstIndex, beforeOffset)
                }
                noMoreOlder = !hasMore
                loadingOlder = false
            }
    }
    LaunchedEffect(listState) {
        snapshotFlow {
            val layout = listState.layoutInfo
            Triple(
                layout.totalItemsCount,
                layout.visibleItemsInfo.lastOrNull()?.index ?: -1,
                listState.isScrollInProgress
            )
        }.collect { (total, lastVisible, scrolling) ->
            if (total > 0 && lastVisible >= total - 2) {
                followLatest = true
            } else if (scrolling) {
                followLatest = false
            }
        }
    }
    val focusRequester = remember { FocusRequester() }
    val injectedText by AssistantBridge.pendingText.collectAsState()
    val clearVersion by AssistantBridge.clearInput.collectAsState()
    val activeChildCount by ChildRunRegistry.activeCount.collectAsState()
    val queuedSteering by AgentSessionHost.queuedSteering.collectAsState()
    val liveFrame by LivePreview.frame.collectAsState()
    val lastRun by AgentSessionHost.lastRun.collectAsState()
    val lastRunOrigin by AgentSessionHost.lastRunOrigin.collectAsState()
    val activeRunOrigin by AgentSessionHost.activeRunOrigin.collectAsState()
    val streamingText by AgentSessionHost.streamingText.collectAsState()
    val activeAgentSession by AgentSessionHost.activeMainState.collectAsState()
    val viewedAgentSession by AgentSessionHost.viewedSession.collectAsState()
    val historyReadOnly =
        viewedAgentSession != null &&
            activeAgentSession?.sessionId != viewedAgentSession?.sessionId
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    LaunchedEffect(viewedAgentSession?.sessionId) {
        followLatest = true
        input = viewedAgentSession?.draftText.orEmpty()
        AssistantBridge.updateInput(input)
    }
    LaunchedEffect(input) {
        delay(300)
        AgentSessionHost.saveDraft(input)
    }
    val downloads by BrowserSession.downloadsFlow.collectAsState()
    val operationTasks by OperationTaskRegistry.tasksFlow.collectAsState()
    val assistantTasks = remember(operationTasks) {
        AssistantTaskCoordinator.list(source = "assistant")
    }
    val workerPreviewActive = assistantTasks.any { it.uiState.keepsLivePreviewVisible }
    val livePreviewActive = busy || workerPreviewActive
    val mirrorSlot = remember(operationTasks) {
        HeadlessMirrorWindow.activeSlot().takeIf { it >= 0 }
            ?: ContainerProcessPool.lastSlot()
    }
    var showLivePreview by remember { mutableStateOf(false) }
    var showTaskOverlay by remember { mutableStateOf(false) }

    LaunchedEffect(injectedText) {
        val text = injectedText ?: return@LaunchedEffect
        input = text
        AssistantBridge.updateInput(text)
        AssistantBridge.consumePending()
    }
    LaunchedEffect(clearVersion) {
        if (clearVersion > 0) {
            input = ""
            AssistantBridge.updateInput("")
        }
    }
    LaunchedEffect(lastRun?.id) {
        val run = lastRun ?: return@LaunchedEffect
        delay(5_000)
        if (AgentSessionHost.lastRun.value?.id == run.id) {
            AgentSessionHost.dismissLastRun()
        }
    }
    DisposableEffect(Unit) {
        AssistantBridge.setScreenAttached(true)
        onDispose { AssistantBridge.setScreenAttached(false) }
    }

    val context = LocalContext.current
    val memoryScope = rememberCoroutineScope()
    fun resolveMemory(id: String, approve: Boolean) {
        memoryScope.launch {
            val store = MemoryStore(context)
            val ok = withContext(Dispatchers.IO) {
                if (approve) store.approve(id) else store.forget(id)
            }
            // Ignoring an already-deleted entry is still a resolved card.
            if (ok || !approve) {
                AgentSessionHost.resolveMemoryCard(id, approve)
                AppSettingsEvents.notifyChanged()
            }
        }
    }

    fun resolveSkill(id: String, enabled: Boolean) {
        memoryScope.launch {
            val store = SkillStore(context)
            val ok = withContext(Dispatchers.IO) {
                if (enabled) store.setEnabled(id, true) else store.delete(id)
            }
            if (ok || !enabled) {
                AgentSessionHost.resolveSkillCard(id, enabled)
                AppSettingsEvents.notifyChanged()
            }
        }
    }

    LaunchedEffect(liveFrame?.slot, liveFrame?.kind, livePreviewActive) {
        val frame = liveFrame ?: return@LaunchedEffect
        if (!livePreviewActive || frame.kind != LivePreview.KIND_CONTAINER) {
            return@LaunchedEffect
        }
        val slot = frame.slot
        while (isActive) {
            delay(1_500)
            val alive = withContext(Dispatchers.IO) {
                ContainerProcessPool.isProcessAlive(context, slot)
            }
            if (!alive) break
            ContainerPreviewCapture.capture(
                context = context,
                slot = slot,
                label = frame.label,
                rejectBlank = true
            )
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeVersion by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resumeVersion += 1
                    FloatingDotOverlay.setAssistantPageVisible(context, true)
                    HeadlessMirrorWindow.setAssistantVisible(true)
                }
                Lifecycle.Event.ON_PAUSE ->
                    FloatingDotOverlay.setAssistantPageVisible(context, false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            resumeVersion += 1
            FloatingDotOverlay.setAssistantPageVisible(context, true)
            HeadlessMirrorWindow.setAssistantVisible(true)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            FloatingDotOverlay.setAssistantPageVisible(context, false)
            HeadlessMirrorWindow.setAssistantVisible(false)
        }
    }

    val externalTaskBusy = !historyReadOnly && busy &&
        activeRunOrigin == AgentMessage.Origin.MCP
    val conversationBusy = !historyReadOnly && busy && !externalTaskBusy
    val displayMessages = remember(messages) {
        val visible = messages.filterNot {
            it.welcome ||
                it.origin == AgentMessage.Origin.MCP ||
                isAssistantTaskControlMessage(it)
        }
        visible.dropWhile { it.role == AgentMessage.Role.ERROR }
    }
    val inlineTaskIds = remember(displayMessages) {
        displayMessages.mapNotNull(::taskIdFromToolMessage).toSet()
    }
    val mcpTaskIds = remember(operationTasks) {
        operationTasks
            .filter { McpTaskClassifier.isMcpTask(it, operationTasks) }
            .mapTo(HashSet()) { it.id }
    }
    val runningTaskCount = assistantTasks.count {
        it.uiState == AssistantTaskUiState.RUNNING
    }
    val waitingTaskCount = assistantTasks.count {
        it.uiState == AssistantTaskUiState.WAITING
    }
    val visibleAssistantTasks = remember(operationTasks) {
        assistantTasks
            .filter { it.uiState != AssistantTaskUiState.FINISHED }
    }
    val hasConversationContent = displayMessages.any {
        it.role == AgentMessage.Role.USER ||
            it.role == AgentMessage.Role.AGENT ||
            it.role == AgentMessage.Role.TOOL
    }
    val showWelcome = !hasConversationContent && !conversationBusy
    LaunchedEffect(
        viewedAgentSession?.sessionId,
        resumeVersion,
        hasConversationContent
    ) {
        if (!hasConversationContent) return@LaunchedEffect
        followLatest = true
        val itemCount = snapshotFlow { listState.layoutInfo.totalItemsCount }
            .first { it > 0 }
        listState.scrollToItem(itemCount - 1)
    }
    val visibleDownloads = downloads.filter {
        it.taskId == null ||
            (it.taskId !in inlineTaskIds && it.taskId !in mcpTaskIds)
    }.take(2)
    val visibleOperationTasks = remember(
        operationTasks,
        downloads,
        inlineTaskIds,
        mcpTaskIds
    ) {
        operationTasks
            .filterNot { task ->
                task.id in mcpTaskIds ||
                    task.id in inlineTaskIds ||
                    task.kind == "assistant_worker" ||
                    task.kind == "tool_call" ||
                    downloads.any { it.taskId == task.id }
            }
            .filter { task ->
                when (task.kind) {
                    "browser_download" ->
                        task.state == OperationTaskRegistry.State.FAILED &&
                            task.message == "interrupted"
                    else -> true
                }
            }
            .take(2)
    }

    LaunchedEffect(
        displayMessages.size,
        conversationBusy,
        if (externalTaskBusy) 0 else streamingText.length,
        visibleDownloads.size,
        visibleOperationTasks.size
    ) {
        if (!showWelcome && followLatest) {
            val count = displayMessages.size + if (conversationBusy) 1 else 0 +
                visibleDownloads.size + visibleOperationTasks.size
            if (count > 0) listState.animateScrollToItem(count - 1)
        }
    }

    fun submit() {
        if (historyReadOnly) return
        val text = input.trim()
        if (text.isEmpty()) return
        onSend(text)
        input = ""
        AssistantBridge.updateInput("")
    }

    val clearConversation = {
        input = ""
        AssistantBridge.updateInput("")
        onClear()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
            .background(
                Brush.verticalGradient(
                    listOf(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.045f),
                        MaterialTheme.colorScheme.surface,
                        MaterialTheme.colorScheme.surface
                    )
                )
            )
    ) {
        if (!imeVisible) {
            AgentHeader(
                llmConfig = llmConfig,
                busy = busy,
                externalTaskBusy = externalTaskBusy,
                sessionState = viewedAgentSession?.state,
                historyReadOnly = historyReadOnly,
                onClear = clearConversation,
                onOpenHistory = onOpenHistory,
                runningTaskCount = runningTaskCount,
                waitingTaskCount = waitingTaskCount,
                onOpenTasks = { showTaskOverlay = true },
                onOpenSettings = onOpenSettings
            )
        }
        if (visibleAssistantTasks.isNotEmpty()) {
            AssistantTaskSummary(
                tasks = visibleAssistantTasks,
                onOpenTasks = { showTaskOverlay = true }
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (showWelcome) {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        WelcomeState(
                            configured = llmConfig.isConfigured,
                            onConfigure = onOpenModelSettings,
                            modifier = Modifier.fillMaxSize(),
                            onSuggestion = {
                                input = it
                                AssistantBridge.updateInput(it)
                                focusRequester.requestFocus()
                            }
                        )
                    }
                    visibleDownloads.forEach { download ->
                        DownloadProgressCard(
                            download = download,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            onCancel = download.taskId?.let { taskId ->
                                {
                                    OperationTaskRegistry.requestCancel(
                                        taskId,
                                        "user cancelled"
                                    )
                                }
                            }
                        )
                    }
                    visibleOperationTasks.forEach { task ->
                        OperationTaskStatusCard(
                            task = task,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            onCancel = if (task.terminal) null else {
                                {
                                    OperationTaskRegistry.requestCancel(
                                        task.id,
                                        "user cancelled"
                                    )
                                }
                            },
                            onDismiss = if (task.terminal) {
                                { OperationTaskRegistry.dismiss(task.id) }
                            } else {
                                null
                            },
                            onOpenMirror = mirrorSlot?.let { slot ->
                                {
                                    memoryScope.launch {
                                        HeadlessMirrorWindow.promoteToPanel(context, slot)
                                    }
                                }
                            }
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    items(displayMessages) { message ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val pendingSkillId = message.pendingSkillId
                            val pendingId = message.pendingMemoryId
                            if (pendingSkillId != null) {
                                PendingSkillCard(
                                    text = message.text,
                                    decision = message.skillDecision,
                                    onEnable = { resolveSkill(pendingSkillId, enabled = true) },
                                    onIgnore = { resolveSkill(pendingSkillId, enabled = false) },
                                    onDismiss = {
                                        AgentSessionHost.dismissSkillCard(pendingSkillId)
                                    }
                                )
                            } else if (pendingId != null) {
                                PendingMemoryCard(
                                    text = message.text,
                                    decision = message.memoryDecision,
                                    onConfirm = { resolveMemory(pendingId, approve = true) },
                                    onIgnore = { resolveMemory(pendingId, approve = false) }
                                )
                            } else {
                                when (message.role) {
                                    AgentMessage.Role.USER -> UserMessage(message.text)
                                    AgentMessage.Role.AGENT ->
                                        AssistantMessage(userFacingAssistantText(message.text))
                                    AgentMessage.Role.TOOL -> ToolActivityCard(message.text)
                                    AgentMessage.Role.ERROR -> ErrorMessage(message.text)
                                }
                            }
                            taskIdFromToolMessage(message)?.let { taskId ->
                                val operationTask = operationTasks.firstOrNull {
                                    it.id == taskId
                                }
                                if (operationTask?.kind == "assistant_worker" ||
                                    operationTask?.kind == "tool_call"
                                ) {
                                    return@let
                                }
                                if (operationTask != null &&
                                    McpTaskClassifier.isMcpTask(
                                        operationTask,
                                        operationTasks
                                    )
                                ) {
                                    return@let
                                }
                                val download = downloads.firstOrNull {
                                    it.taskId == taskId
                                }
                                if (download != null) {
                                    DownloadProgressCard(
                                        download = download,
                                        onCancel = if (
                                            download.state == "downloading" ||
                                            download.state == "cancelling"
                                        ) {
                                            {
                                                OperationTaskRegistry.requestCancel(
                                                    taskId,
                                                    "user cancelled"
                                                )
                                            }
                                        } else {
                                            null
                                        }
                                    )
                                } else {
                                    operationTask?.let { task ->
                                        OperationTaskStatusCard(
                                            task = task,
                                            onCancel = if (task.terminal) null else {
                                                {
                                                    OperationTaskRegistry.requestCancel(
                                                        task.id,
                                                        "user cancelled"
                                                    )
                                                }
                                            },
                                            onDismiss = if (task.terminal) {
                                                { OperationTaskRegistry.dismiss(task.id) }
                                            } else {
                                                null
                                            },
                                            onOpenMirror = mirrorSlot?.let { slot ->
                                                {
                                                    memoryScope.launch {
                                                        HeadlessMirrorWindow.promoteToPanel(
                                                            context,
                                                            slot
                                                        )
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (!externalTaskBusy && streamingText.isNotBlank()) {
                        item {
                            AssistantMessage(
                                streamingText.trimEnd() + " ▍",
                                showSpeechButton = false
                            )
                        }
                    } else if (conversationBusy) {
                        item { ThinkingRow(displayMessages.lastOrNull()) }
                    }
                    items(visibleDownloads, key = { "download:${it.id}" }) { download ->
                        DownloadProgressCard(
                            download = download,
                            onCancel = download.taskId?.let { taskId ->
                                {
                                    OperationTaskRegistry.requestCancel(
                                        taskId,
                                        "user cancelled"
                                    )
                                }
                            }
                        )
                    }
                    items(
                        visibleOperationTasks,
                        key = { "operation:${it.id}" }
                    ) { task ->
                        OperationTaskStatusCard(
                            task = task,
                            onCancel = if (task.terminal) null else {
                                {
                                    OperationTaskRegistry.requestCancel(
                                        task.id,
                                        "user cancelled"
                                    )
                                }
                            },
                            onDismiss = if (task.terminal) {
                                { OperationTaskRegistry.dismiss(task.id) }
                            } else {
                                null
                            },
                            onOpenMirror = mirrorSlot?.let { slot ->
                                {
                                    memoryScope.launch {
                                        HeadlessMirrorWindow.promoteToPanel(context, slot)
                                    }
                                }
                            }
                        )
                    }
                    item { Spacer(Modifier.height(2.dp)) }
                }
            }
            if (activeChildCount > 0) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 12.dp, end = 16.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(onClick = onOpenChildRuns),
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shadowElevation = 5.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.AccountTree,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            AppLanguage.tr(
                                "子任务 $activeChildCount",
                                "$activeChildCount child tasks"
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
            if (livePreviewActive && liveFrame != null) {
                val frame = liveFrame!!
                val modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp, bottom = 10.dp)
                if (frame.kind == LivePreview.KIND_BROWSER) {
                    LivePreviewBrowserCard(
                        frame = frame,
                        modifier = modifier,
                        onOpen = { showLivePreview = true },
                        onClose = { LivePreview.clear() }
                    )
                } else {
                    LivePreviewCard(
                        frame = frame,
                        modifier = modifier,
                        onOpen = { showLivePreview = true },
                        onClose = { LivePreview.clear() }
                    )
                }
            }
        }

        if (!busy &&
            lastRun != null &&
            lastRunOrigin != AgentMessage.Origin.MCP
        ) {
            LastRunCard(
                run = lastRun!!,
                onOpenHistory = onOpenHistory,
                onDismiss = { AgentSessionHost.dismissLastRun() }
            )
        }

        if (llmConfig.isConfigured) {
            Composer(
                input = input,
                onInputChange = {
                    input = it
                    AssistantBridge.updateInput(it)
                },
                onSend = ::submit,
                onStop = onStop,
                busy = busy,
                readOnly = historyReadOnly,
                queuedSteering = queuedSteering,
                config = llmConfig,
                configs = llmConfigs,
                activeLlmId = activeLlmId,
                onSelectModel = onSelectModel,
                onOpenSettings = onOpenModelSettings,
                permissionLevel = permissionLevel,
                onPermissionLevelChange = onPermissionLevelChange,
                onOpenPermissionSettings = onOpenPermissionSettings,
                onReasoningEffortChange = onReasoningEffortChange,
                focusRequester = focusRequester
            )
        }
    }

    if (showLivePreview && liveFrame != null) {
        LivePreviewDialog(
            frame = liveFrame!!,
            onDismiss = {
                AssistantSpeech.stop()
                showLivePreview = false
            }
        )
    }

    if (showTaskOverlay) {
        AssistantTaskDialog(
            tasks = assistantTasks,
            onDismiss = {
                AssistantSpeech.stop()
                showTaskOverlay = false
            },
            onOpenHistory = {
                AssistantSpeech.stop()
                showTaskOverlay = false
                onOpenMcpTasks()
            }
        )
    }

}

internal fun assistantTaskUiLabel(state: AssistantTaskUiState): String = when (state) {
    AssistantTaskUiState.WAITING -> AppLanguage.tr("排队中", "Waiting")
    AssistantTaskUiState.RUNNING -> AppLanguage.tr("正在处理", "Working")
    AssistantTaskUiState.PAUSED -> AppLanguage.tr("已暂停", "Paused")
    AssistantTaskUiState.NEEDS_ATTENTION -> AppLanguage.tr("需要你处理", "Needs you")
    AssistantTaskUiState.CANCELLING -> AppLanguage.tr("正在取消", "Cancelling")
    AssistantTaskUiState.FINISHED -> AppLanguage.tr("已结束", "Finished")
}
