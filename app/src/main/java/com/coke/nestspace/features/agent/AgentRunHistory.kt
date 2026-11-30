package com.coke.nestspace.features.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.coke.nestspace.agent.RunSummary
import com.coke.nestspace.agent.session.AgentSessionHost
import com.coke.nestspace.agent.session.AgentSessionRecord
import com.coke.nestspace.agent.session.AgentSessionState
import com.coke.nestspace.core.i18n.AppLanguage
import com.coke.nestspace.core.time.formatShortDateTime
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun LastRunCard(
    run: RunSummary,
    onOpenHistory: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onOpenHistory),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.48f)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        AppLanguage.tr("刚刚完成", "Just finished"),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        runStatusLabel(run.status),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        formatRunDuration(run.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                run.summary.trim()
                    .takeIf(String::isNotBlank)
                    ?.let { summary ->
                        Text(
                            summary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.size(26.dp)) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = AppLanguage.tr("关闭汇总", "Dismiss summary"),
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
internal fun RunHistoryScreen(
    busy: Boolean,
    onPreview: (String) -> Unit,
    onRestore: (String) -> Unit
) {
    val sessions by AgentSessionHost.sessions.collectAsState()
    val active by AgentSessionHost.activeMainState.collectAsState()
    var loading by remember { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<AgentSessionRecord?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        loading = true
        AgentSessionHost.refreshSessions()
        loading = false
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                AppLanguage.tr(
                    "选择一段主 Agent 会话，可以恢复为当前会话或删除。",
                    "Choose a main-agent session to restore or delete."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        when {
            loading -> item {
                Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.dp
                    )
                }
            }
            sessions.isEmpty() -> item {
                Text(
                    AppLanguage.tr("还没有历史会话。", "No session history yet."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            else -> items(sessions, key = { it.sessionId }) { session ->
                SessionHistoryCard(
                    session = session,
                    isActive = active?.sessionId == session.sessionId,
                    restoreEnabled = !busy && active?.sessionId != session.sessionId,
                    deleteEnabled = !(busy && active?.sessionId == session.sessionId),
                    onPreview = { onPreview(session.sessionId) },
                    onRestore = { onRestore(session.sessionId) },
                    onDelete = { pendingDelete = session }
                )
            }
        }
    }

    pendingDelete?.let { session ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(AppLanguage.tr("删除这段会话？", "Delete this session?")) },
            text = {
                Text(
                    AppLanguage.tr(
                        "将永久删除“${session.title.take(80)}”及其全部消息。",
                        "This permanently deletes \"${session.title.take(80)}\" and all messages."
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDelete = null
                        scope.launch {
                            AgentSessionHost.deleteSession(session.sessionId)
                        }
                    }
                ) {
                    Text(
                        AppLanguage.tr("删除", "Delete"),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(AppLanguage.tr("取消", "Cancel"))
                }
            }
        )
    }
}

@Composable
private fun SessionHistoryCard(
    session: AgentSessionRecord,
    isActive: Boolean,
    restoreEnabled: Boolean,
    deleteEnabled: Boolean,
    onPreview: () -> Unit,
    onRestore: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    session.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (isActive) {
                        AppLanguage.tr("当前主 Agent", "Current main agent")
                    } else {
                        sessionStateLabel(session.state)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                "${formatShortDateTime(session.updatedAt)} · ${session.sessionId.take(8)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDelete, enabled = deleteEnabled) {
                    Text(
                        AppLanguage.tr("删除", "Delete"),
                        color = MaterialTheme.colorScheme.error
                    )
                }
                TextButton(onClick = onPreview) {
                    Text(AppLanguage.tr("查看", "View"))
                }
            }
            if (!isActive) {
                Button(
                    onClick = onRestore,
                    enabled = restoreEnabled,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(AppLanguage.tr("恢复为主 Agent", "Restore as main"))
                }
            }
            if (!restoreEnabled && !isActive) {
                Text(
                    AppLanguage.tr(
                        "当前任务结束后才能恢复。",
                        "Finish the current task before restoring."
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun sessionStateLabel(state: AgentSessionState): String = when (state) {
    AgentSessionState.IDLE -> AppLanguage.tr("空闲", "Idle")
    AgentSessionState.QUEUED -> AppLanguage.tr("等待中", "Queued")
    AgentSessionState.RUNNING -> AppLanguage.tr("进行中", "Running")
    AgentSessionState.WAITING_FOR_USER -> AppLanguage.tr("等待用户", "Waiting")
    AgentSessionState.STOPPING -> AppLanguage.tr("停止中", "Stopping")
    AgentSessionState.FAILED -> AppLanguage.tr("失败", "Failed")
    AgentSessionState.CANCELLED -> AppLanguage.tr("已停止", "Stopped")
    AgentSessionState.INTERRUPTED -> AppLanguage.tr("已中断", "Interrupted")
}

private fun runStatusLabel(status: String): String = when (status) {
    "done" -> AppLanguage.tr("已完成", "Done")
    "stopped" -> AppLanguage.tr("已停止", "Stopped")
    "error" -> AppLanguage.tr("失败", "Failed")
    "interrupted" -> AppLanguage.tr("中断", "Interrupted")
    "running" -> AppLanguage.tr("进行中", "Running")
    else -> status
}

private fun formatRunDuration(ms: Long): String {
    if (ms <= 0) return "—"
    return when {
        ms < 1_000 -> "${ms}ms"
        ms < 60_000 -> String.format(Locale.US, "%.1fs", ms / 1_000.0)
        else -> "${ms / 60_000}m ${(ms % 60_000) / 1_000}s"
    }
}
