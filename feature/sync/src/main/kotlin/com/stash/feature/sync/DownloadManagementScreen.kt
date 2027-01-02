package com.stash.feature.sync

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.data.sync.QueueRunState
import com.stash.core.ui.selection.SelectionAction
import com.stash.core.ui.selection.SelectionScaffoldOverlay
import com.stash.core.ui.selection.SelectionState
import com.stash.core.ui.selection.rememberSelectionState
import com.stash.core.ui.theme.StashTheme
import com.stash.feature.sync.components.DownloadManagementRow

@Composable
fun DownloadManagementScreen(
    onBack: () -> Unit,
    onChooseDownloads: () -> Unit = {},
    viewModel: DownloadManagementViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val selection = rememberSelectionState()

    BackHandler(enabled = selection.isActive) { selection.clear() }
    LaunchedEffect(state.selectedTab, state.active.isEmpty()) {
        if ((state.selectedTab != DownloadManagementTab.QUEUE || state.active.isEmpty()) && selection.isActive) {
            selection.clear()
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.dismissMessage()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                DownloadsHeader(
                    state = state,
                    onBack = onBack,
                    onSelectTab = { tab ->
                        if (tab != DownloadManagementTab.QUEUE) selection.clear()
                        viewModel.selectTab(tab)
                    },
                    onPause = viewModel::pause,
                    onResume = viewModel::resumeDownloads,
                    onChooseDownloads = onChooseDownloads,
                )
                when (state.selectedTab) {
                    DownloadManagementTab.QUEUE -> QueueContent(
                        state = state,
                        selection = selection,
                        onCancel = viewModel::cancel,
                        onRetry = viewModel::retry,
                        onClearQueue = viewModel::clearQueue,
                    )
                    DownloadManagementTab.HISTORY -> HistoryContent(
                        state = state,
                        onRetry = viewModel::retry,
                        onRetryAllFailed = viewModel::retryAllFailed,
                        onClearHistory = viewModel::clearHistory,
                    )
                }
            }
        }

        if (state.selectedTab == DownloadManagementTab.QUEUE) {
            val cancelLabel = stringResource(R.string.sync_downloads_cancel_selected)
            SelectionScaffoldOverlay(
                selection = selection,
                allIds = state.active.map { it.queueId },
                actions = listOf(
                    SelectionAction("cancel_selected", cancelLabel, Icons.Default.Close) {
                        viewModel.cancelSelected(selection.selectedIds.toList())
                        selection.clear()
                    },
                ),
            )
        }
    }
}

@Composable
private fun DownloadsHeader(
    state: DownloadManagementUiState,
    onBack: () -> Unit,
    onSelectTab: (DownloadManagementTab) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onChooseDownloads: () -> Unit,
) {
    val extendedColors = StashTheme.extendedColors
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .size(48.dp)
                .background(extendedColors.glassBackground, CircleShape),
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.sync_back))
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.sync_downloads_title),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = queueStatusText(state),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Button(
            onClick = onChooseDownloads,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Icon(Icons.Default.Checklist, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.sync_downloads_choose_what))
        }
        state.queueButton?.let { button ->
            Spacer(Modifier.height(8.dp))
            QueueActionButton(
                button = button,
                onClick = if (button == QueueButton.PAUSE) onPause else onResume,
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.selectedTab == DownloadManagementTab.QUEUE,
                onClick = { onSelectTab(DownloadManagementTab.QUEUE) },
                label = { Text(stringResource(R.string.sync_downloads_tab_queue, state.active.size)) },
            )
            FilterChip(
                selected = state.selectedTab == DownloadManagementTab.HISTORY,
                onClick = { onSelectTab(DownloadManagementTab.HISTORY) },
                label = { Text(stringResource(R.string.sync_downloads_tab_history, state.history.size)) },
            )
        }
    }
}

/**
 * The line under the title: the counts, then what the queue waits for, e.g.
 * "37 queued · Waiting for Wi-Fi". Out of space says only that.
 */
@Composable
private fun queueStatusText(state: DownloadManagementUiState): String {
    val runState = state.runState
    if (runState is QueueRunState.StorageFull) return stringResource(R.string.downloads_state_storage_full)
    val downloading = state.downloading.size
    val queued = state.queued.size
    val idle = stringResource(R.string.downloads_subtitle_idle)
    // A state only explains songs that wait: "Paused" over an empty queue explained nothing.
    if (downloading + queued == 0) return idle
    val parts = mutableListOf<String>()
    if (downloading > 0) parts += pluralStringResource(R.plurals.downloads_count_downloading, downloading, downloading)
    if (queued > 0) parts += pluralStringResource(R.plurals.downloads_count_queued, queued, queued)
    when (runState) {
        QueueRunState.WaitingForWifi -> parts += stringResource(R.string.downloads_state_wifi)
        QueueRunState.WaitingForConnection -> parts += stringResource(R.string.downloads_state_connection)
        QueueRunState.Paused -> parts += stringResource(R.string.downloads_state_paused)
        is QueueRunState.RetryAt -> {
            val time = android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(java.util.Date(runState.atMs))
            parts += stringResource(R.string.downloads_state_retry_at, time)
        }
        else -> Unit
    }
    return if (parts.isEmpty()) idle else parts.joinToString(" · ")
}

/** Pause, Download now or Resume downloads, in the Retry all button's style. */
@Composable
private fun QueueActionButton(button: QueueButton, onClick: () -> Unit) {
    val (icon, label) = when (button) {
        QueueButton.PAUSE -> Icons.Default.Pause to stringResource(R.string.downloads_pause)
        QueueButton.DOWNLOAD_NOW -> Icons.Default.Download to stringResource(R.string.downloads_download_now)
        QueueButton.RESUME -> Icons.Default.PlayArrow to stringResource(R.string.downloads_resume)
    }
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

/** Retry all failed (N): every failed song back to the queue at once. */
@Composable
private fun RetryAllFailedButton(count: Int, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
    ) {
        Icon(Icons.Default.Refresh, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.downloads_retry_all_failed, count))
    }
}

@Composable
private fun QueueContent(
    state: DownloadManagementUiState,
    selection: SelectionState,
    onCancel: (Long) -> Unit,
    onRetry: (Long) -> Unit,
    onClearQueue: () -> Unit,
) {
    if (!state.isLoading && state.active.isEmpty()) {
        EmptyDownloads(
            title = stringResource(R.string.sync_downloads_empty_queue_title),
            subtitle = stringResource(R.string.sync_downloads_empty_queue_subtitle),
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = if (selection.isActive) 140.dp else 120.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!selection.isActive) {
            item(key = "clear_queue") {
                QueueToolbar(
                    onSelect = { selection.startSelecting() },
                    clearLabel = stringResource(R.string.sync_downloads_clear_queue),
                    onClear = onClearQueue,
                    clearConfirm = stringResource(R.string.sync_downloads_clear_queue_confirm),
                )
            }
        }
        if (state.downloading.isNotEmpty()) {
            item(key = "downloading_label") { SectionLabel(stringResource(R.string.sync_downloads_section_downloading)) }
            items(state.downloading, key = { "active_${it.queueId}" }) { item ->
                DownloadRowCard(item, selection = selection, onCancel = onCancel, onRetry = onRetry)
            }
        }
        if (state.queued.isNotEmpty()) {
            item(key = "queued_label") { SectionLabel(stringResource(R.string.sync_downloads_section_up_next)) }
            itemsIndexed(state.queued, key = { _, item -> "queued_${item.queueId}" }) { index, item ->
                DownloadRowCard(
                    item = item,
                    queuePosition = index + 1,
                    selection = selection,
                    onCancel = onCancel,
                    onRetry = onRetry,
                )
            }
        }
        if (state.waiting.isNotEmpty()) {
            item(key = "waiting_label") { SectionLabel(stringResource(state.waitingLabelRes())) }
            items(state.waiting, key = { "waiting_${it.queueId}" }) { item ->
                DownloadRowCard(item, selection = selection, onCancel = onCancel, onRetry = onRetry)
            }
        }
        if (state.offlineOnly.isNotEmpty()) {
            item(key = "offline_label") { SectionLabel(stringResource(R.string.downloads_offline_section)) }
            items(state.offlineOnly, key = { "offline_${it.queueId}" }) { item ->
                DownloadRowCard(item, selection = selection, onCancel = onCancel, onRetry = onRetry)
            }
        }
    }
}

@Composable
private fun QueueToolbar(
    onSelect: () -> Unit,
    clearLabel: String,
    onClear: () -> Unit,
    clearConfirm: String,
) {
    var asking by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onSelect) {
            Icon(Icons.Default.Checklist, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.sync_downloads_select))
        }
        TextButton(onClick = { asking = true }) { Text(clearLabel) }
    }
    if (asking) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.sync_downloads_clear_confirm_title, clearLabel)) },
            text = { Text(clearConfirm) },
            confirmButton = {
                TextButton(onClick = { asking = false; onClear() }) { Text(clearLabel) }
            },
            dismissButton = {
                TextButton(onClick = { asking = false }) { Text(stringResource(R.string.sync_downloads_keep)) }
            },
        )
    }
}

@Composable
private fun HistoryContent(
    state: DownloadManagementUiState,
    onRetry: (Long) -> Unit,
    onRetryAllFailed: () -> Unit,
    onClearHistory: () -> Unit,
) {
    if (!state.isLoading && state.history.isEmpty()) {
        EmptyDownloads(
            title = stringResource(R.string.sync_downloads_empty_history_title),
            subtitle = stringResource(R.string.sync_downloads_empty_history_subtitle),
        )
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "clear_history") {
            ClearButton(label = stringResource(R.string.sync_downloads_clear_history), onClick = onClearHistory)
        }
        if (state.retryableFailedCount > 0) {
            item(key = "retry_all_failed") {
                RetryAllFailedButton(count = state.retryableFailedCount, onClick = onRetryAllFailed)
            }
        }
        item(key = "recent_label") { SectionLabel(stringResource(R.string.sync_downloads_section_recent)) }
        items(state.history, key = { "history_${it.queueId}" }) { item ->
            DownloadRowCard(item, onCancel = {}, onRetry = onRetry)
        }
    }
}

@Composable
private fun DownloadRowCard(
    item: DownloadManagementItem,
    queuePosition: Int? = null,
    selection: SelectionState? = null,
    onCancel: (Long) -> Unit,
    onRetry: (Long) -> Unit,
) {
    val extendedColors = StashTheme.extendedColors
    val isSelecting = selection?.isActive == true
    val isSelected = selection?.isSelected(item.queueId) == true
    Surface(
        shape = MaterialTheme.shapes.large,
        color = extendedColors.glassBackground,
        border = androidx.compose.foundation.BorderStroke(
            width = if (isSelected) 1.dp else 0.5.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f) else extendedColors.glassBorder,
        ),
    ) {
        DownloadManagementRow(
            item = item,
            queuePosition = queuePosition,
            onCancel = onCancel,
            onRetry = onRetry,
            selectionActive = isSelecting,
            selected = isSelected,
            onToggleSelect = selection?.let { s -> { s.toggle(item.queueId) } },
            onLongPress = selection?.let { s -> { if (!s.isActive) s.enter(item.queueId) } },
        )
    }
}

/**
 * A quiet text button at the end of the list's first line. With [confirm] it asks
 * first: clearing can't be undone.
 */
@Composable
private fun ClearButton(label: String, onClick: () -> Unit, confirm: String? = null) {
    var asking by remember { mutableStateOf(false) }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        androidx.compose.material3.TextButton(onClick = { if (confirm == null) onClick() else asking = true }) { Text(label) }
    }
    if (asking && confirm != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.sync_downloads_clear_confirm_title, label)) },
            text = { Text(confirm) },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = { asking = false; onClick() }) { Text(label) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { asking = false }) { Text(stringResource(R.string.sync_downloads_keep)) }
            },
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        modifier = Modifier.padding(top = 4.dp),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun EmptyDownloads(title: String, subtitle: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(64.dp),
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
            )
            Spacer(Modifier.height(16.dp))
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
