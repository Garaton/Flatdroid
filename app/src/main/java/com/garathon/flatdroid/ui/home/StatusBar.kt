package com.garathon.flatdroid.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.tasks.Failure
import com.garathon.flatdroid.flatpak.tasks.FlatpakTask
import com.garathon.flatdroid.flatpak.tasks.FlatpakTaskUi
import com.garathon.flatdroid.session.SessionState
import com.garathon.flatdroid.session.SessionUi
import com.garathon.flatdroid.ui.common.IconAction
import com.garathon.flatdroid.ui.common.BusyLine
import com.garathon.flatdroid.ui.common.FlatdroidAlertDialog

/**
 * What the bottom bar says now: a Flatpak task under way or finished, or how the last session
 * ended or why it couldn't start. One line (two for an error), a progress line along its top
 * edge, the way to cancel or dismiss, and the log at the far right.
 */
private data class BarContent(
    val title: String,
    /** What it is doing now, or the error; under the title. */
    val detail: String?,
    val failed: Boolean,
    /** A task under way: its progress, or null when it can't say how far. */
    val running: Boolean,
    val progress: Float?,
    val onClose: () -> Unit,
    val closeEnabled: Boolean,
    val onLog: (() -> Unit)?,
)

/**
 * The bottom bar for [task] (shown first) and the outcome of the session [session], then the
 * oldest of [failures] when it has nothing else to say; it comes up from the bottom when there is
 * something to say and goes away when there isn't. The log is offered with developer options, and
 * always for a failure. Above it, the waiting tasks and how many failures the bar doesn't show,
 * tapped for a list of both.
 */
@Composable
fun StatusBar(
    task: FlatpakTaskUi,
    session: SessionUi,
    describe: (FlatpakTask) -> String,
    developerOptions: Boolean,
    onCancelTask: () -> Unit,
    onDismissTask: () -> Unit,
    onTaskLog: () -> Unit,
    onDismissSession: () -> Unit,
    onSessionLog: () -> Unit,
    onClearQueue: () -> Unit,
    modifier: Modifier = Modifier,
    onUnqueue: (FlatpakTask) -> Unit = {},
    /** Takes one app out of a waiting install or uninstall of several. */
    onUnqueueApp: (FlatpakTask, String) -> Unit = { _, _ -> },
    /** An app's name for the waiting tasks (its ID when unknown). */
    queuedName: (String) -> String = { it },
    failures: List<Failure> = emptyList(),
    onDismissFailure: (Failure) -> Unit = {},
    onFailureLog: (Failure) -> Unit = {},
) {
    var manage by remember { mutableStateOf(false) }
    val barFree = task.running == null && task.finished == null && !(session.state is SessionState.Idle && session.message != null)
    // Failures the bar doesn't show: all of them while it shows something else, the rest behind the oldest otherwise.
    val unseen = failures.size - if (barFree && failures.isNotEmpty()) 1 else 0
    Column(modifier) {
        // Tasks waiting for the running task or app, and failures not on the bar, above what runs;
        // tapped, a list to remove the waiting tasks from and read or close the failures.
        AnimatedSlot((task.queue to unseen).takeIf { (queue, count) -> queue.isNotEmpty() || count > 0 }, from = Alignment.Bottom) { (queue, count) ->
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().clickable { manage = true }) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (queue.isNotEmpty()) {
                        Icon(Icons.Filled.Schedule, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(
                            stringResource(R.string.task_queued, queue.map { queuedLabel(it, queuedName) }.joinToString(", ")),
                            style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                    }
                    if (count > 0) {
                        Icon(Icons.Filled.Error, contentDescription = null, modifier = Modifier.size(20.dp))
                        Text(
                            stringResource(R.string.task_failed_count, count), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                            modifier = if (queue.isEmpty()) Modifier.weight(1f).padding(vertical = 12.dp) else Modifier.padding(end = 4.dp),
                        )
                    }
                    if (queue.isNotEmpty()) IconAction(Icons.Filled.Close, R.string.task_queue_clear, onClearQueue, size = 36.dp)
                }
            }
        }
        // Emptied while it was open: the next waiting task or failure doesn't open it by itself.
        val listed = task.queue.isNotEmpty() || failures.isNotEmpty()
        LaunchedEffect(listed) { if (!listed) manage = false }
        if (manage && listed) {
            val both = task.queue.isNotEmpty() && failures.isNotEmpty()
            FlatdroidAlertDialog(
                onDismissRequest = { manage = false },
                title = {
                    Text(
                        stringResource(
                            when {
                                both -> R.string.task_list_title
                                failures.isNotEmpty() -> R.string.task_failures_title
                                else -> R.string.task_queue_title
                            },
                        ),
                    )
                },
                text = {
                    Column {
                        if (both) SectionHeader(R.string.task_failures_title)
                        for (failure in failures) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                                    Text(failureTitle(failure, describe))
                                    failureDetail(failure)?.let {
                                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                IconAction(Icons.Filled.Info, R.string.show_log, { onFailureLog(failure) }, size = 36.dp)
                                IconAction(Icons.Filled.Close, R.string.dismiss, { onDismissFailure(failure) }, size = 36.dp)
                            }
                        }
                        if (both) SectionHeader(R.string.task_waiting_header)
                        task.queue.forEachIndexed { i, waiting ->
                            // An install, uninstall or Alpine add of several: its apps (packages) below it, each removable on its own.
                            val apps = when (waiting) {
                                is FlatpakTask.Install -> waiting.appIds
                                is FlatpakTask.Uninstall -> waiting.appIds
                                is FlatpakTask.AlpineInstall -> waiting.packages
                                is FlatpakTask.AlpineRemove -> waiting.appIds
                                else -> null
                            }
                            if (apps != null && apps.size > 1) {
                                val group = when (waiting) {
                                    is FlatpakTask.Install -> R.string.queued_install_group
                                    is FlatpakTask.AlpineInstall -> R.string.queued_alpine_install_group
                                    is FlatpakTask.AlpineRemove -> R.string.queued_alpine_remove_group
                                    else -> R.string.queued_uninstall_group
                                }
                                Text(
                                    "${i + 1}. ${stringResource(group)}",
                                    modifier = Modifier.heightIn(min = 36.dp).wrapContentHeight(Alignment.CenterVertically),
                                )
                                for (id in apps) {
                                    Row(Modifier.padding(start = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            when (waiting) {
                                                is FlatpakTask.AlpineInstall -> id
                                                is FlatpakTask.AlpineRemove -> waiting.programs.first { it.appId == id }.packageName
                                                else -> queuedName(id)
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconAction(Icons.Filled.Close, R.string.task_queue_remove, { onUnqueueApp(waiting, id) }, size = 36.dp)
                                    }
                                }
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${i + 1}. ${queuedLabel(waiting, queuedName)}", modifier = Modifier.weight(1f))
                                    IconAction(Icons.Filled.Close, R.string.task_queue_remove, { onUnqueue(waiting) }, size = 36.dp)
                                }
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { manage = false }) { Text(stringResource(R.string.dismiss)) } },
                dismissButton = if (task.queue.isEmpty()) null else {
                    { TextButton(onClick = { onClearQueue(); manage = false }) { Text(stringResource(R.string.task_queue_clear_all)) } }
                },
            )
        }
        TaskAndSessionBar(
            task, session, describe, developerOptions, onCancelTask, onDismissTask, onTaskLog, onDismissSession, onSessionLog,
            failures.firstOrNull().takeIf { barFree }, onDismissFailure, onFailureLog,
        )
    }
}

@Composable
private fun SectionHeader(text: Int) = Text(
    stringResource(text), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
)

/** What failed, as the bar and the list title it. */
@Composable
private fun failureTitle(failure: Failure, describe: (FlatpakTask) -> String): String = when (failure) {
    is Failure.Task -> stringResource(R.string.task_failed_title, describe(failure.task))
    is Failure.Session -> failure.message
}

private fun failureDetail(failure: Failure): String? = (failure as? Failure.Task)?.error

/** A waiting task as the queue shows it: what it will do, with app names ([name]) where it has apps. */
@Composable
private fun queuedLabel(task: FlatpakTask, name: (String) -> String): String = when (task) {
    is FlatpakTask.Install -> stringResource(R.string.queued_install, task.appIds.joinToString(", ", transform = name))
    is FlatpakTask.Uninstall -> stringResource(R.string.queued_uninstall, task.appIds.joinToString(", ", transform = name))
    is FlatpakTask.Reinstall -> stringResource(R.string.queued_reinstall, name(task.appId))
    is FlatpakTask.RemoveRuntime -> stringResource(R.string.queued_remove_runtime, task.runtimeId)
    FlatpakTask.UpdateAll -> stringResource(R.string.queued_update_all)
    FlatpakTask.RefreshCatalog -> stringResource(R.string.queued_refresh_catalog)
    FlatpakTask.ReinstallAll -> stringResource(R.string.queued_reinstall_all)
    FlatpakTask.BaselineAll -> stringResource(R.string.queued_baseline_all)
    FlatpakTask.Repair -> stringResource(R.string.queued_repair)
    is FlatpakTask.Restore -> stringResource(R.string.task_restoring)
    is FlatpakTask.AlpineInstall -> stringResource(R.string.queued_alpine_install, task.packages.joinToString(", "))
    is FlatpakTask.AlpineRemove -> stringResource(R.string.queued_alpine_remove, task.packages.joinToString(", "))
}

@Composable
private fun TaskAndSessionBar(
    task: FlatpakTaskUi,
    session: SessionUi,
    describe: (FlatpakTask) -> String,
    developerOptions: Boolean,
    onCancelTask: () -> Unit,
    onDismissTask: () -> Unit,
    onTaskLog: () -> Unit,
    onDismissSession: () -> Unit,
    onSessionLog: () -> Unit,
    /** The oldest failure, when the bar has nothing else to say. */
    failure: Failure?,
    onDismissFailure: (Failure) -> Unit,
    onFailureLog: (Failure) -> Unit,
    modifier: Modifier = Modifier,
) {
    val running = task.running
    val finished = task.finished
    val content: BarContent? = when {
        running != null -> {
            BarContent(task.phase ?: describe(running), task.detail(LocalContext.current), false, true, task.fraction, onCancelTask, !task.cancelling, onTaskLog.takeIf { developerOptions })
        }
        finished != null ->
            BarContent(stringResource(R.string.task_done, describe(finished)), null, false, false, null, onDismissTask, true, onTaskLog.takeIf { developerOptions })
        session.state is SessionState.Idle && session.message != null ->
            BarContent(session.message, null, false, false, null, onDismissSession, true, onSessionLog.takeIf { developerOptions })
        failure != null ->
            BarContent(failureTitle(failure, describe), failureDetail(failure), true, false, null, { onDismissFailure(failure) }, true, { onFailureLog(failure) })
        else -> null
    }
    AnimatedSlot(content, from = Alignment.Bottom, modifier = modifier) { bar ->
        val colors = MaterialTheme.colorScheme
        Surface(
            color = if (bar.failed) colors.errorContainer else colors.secondaryContainer,
            contentColor = if (bar.failed) colors.onErrorContainer else colors.onSecondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                if (bar.running) {
                    val progress = bar.progress
                    if (progress != null) LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(0.dp))
                    else BusyLine(Modifier.fillMaxWidth(), background = if (bar.failed) colors.errorContainer else colors.secondaryContainer)
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!bar.running) Icon(if (bar.failed) Icons.Filled.Error else Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(20.dp))
                    Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                        Text(bar.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        bar.detail?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, maxLines = if (bar.failed) 2 else 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    // The log is always left of cancel or dismiss, as the running app's is left of its icons.
                    bar.onLog?.let { IconAction(Icons.Filled.Info, R.string.show_log, it, size = 36.dp) }
                    IconAction(
                        if (bar.running) Icons.Filled.Cancel else Icons.Filled.Close,
                        if (bar.running) R.string.cancel else R.string.dismiss,
                        bar.onClose, enabled = bar.closeEnabled, size = 36.dp,
                    )
                }
            }
        }
    }
}
