package com.garathon.flatdroid.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.session.AlpineShell
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.InstalledApp
import com.garathon.flatdroid.session.SessionState
import com.garathon.flatdroid.ui.common.IconAction
import com.garathon.flatdroid.ui.common.BusySpinner
import com.garathon.flatdroid.ui.theme.motion

/**
 * The app that starts or runs, pinned above the list in the shape of a list row: its icon and
 * name, and under the name what it is doing now (its ID once it runs). On the right, instead of
 * the gear and the last opened time: while it starts, a dial (with developer options a tap on it
 * shows the log), skipping the file check while that runs, and stop; once it runs, the log (with
 * developer options), stop, open, and for an external viewer its address and password.
 * [large] is the bigger one of a phone held sideways.
 */
@Composable
fun RunningRow(
    state: SessionState,
    app: InstalledApp?,
    fromRow: Boolean,
    developerOptions: Boolean,
    onOpen: (SessionState.Running) -> Unit,
    onStop: () -> Unit,
    onLog: () -> Unit,
    onSkipCheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val appId = state.appIdOrNull ?: return
    var viewerInfo by rememberSaveable { mutableStateOf(false) }
    if (viewerInfo && state is SessionState.Running && state.socket == null) {
        ExternalViewerDialog(state, onDismiss = { viewerInfo = false })
    }
    val colors = MaterialTheme.colorScheme
    // As a list row's: a share of the highlight, the colors the theme's at each draw.
    val highlight = remember { Animatable(if (fromRow) 0f else 1f) }
    val fade = motion(tween<Float>(300))
    LaunchedEffect(Unit) { if (fromRow) highlight.animateTo(1f, fade) }
    Column(modifier.fillMaxWidth().drawBehind { drawRect(lerp(colors.surface, colors.secondaryContainer, highlight.value)) }) {
        Row(
            Modifier.fillMaxWidth().height(ROW_HEIGHT).padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Alpine's shell has no app icon: a terminal's, on a tile of the theme's colors.
            if (appId == AlpineShell.ID) {
                Box(
                    Modifier.size(48.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Terminal, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(32.dp))
                }
            } else {
                AppIcon(app?.icon, Modifier.size(48.dp), placeholder = app != null)
            }
            Column(Modifier.weight(1f)) {
                Text(app?.name ?: if (appId == AlpineShell.ID) stringResource(R.string.alpine_shell) else appId, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when (state) {
                        is SessionState.Starting -> state.detail
                        is SessionState.Preparing -> state.detail
                        is SessionState.Stopping -> stringResource(R.string.session_stopping_short)
                        is SessionState.Running -> if (state.opening) stringResource(R.string.session_opening) else app?.let { appSubtitle(it) } ?: appId
                        else -> app?.let { appSubtitle(it) } ?: appId
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            when (state) {
                is SessionState.Starting, is SessionState.Preparing, is SessionState.Stopping -> {
                    Dial(
                        fraction = (state as? SessionState.Preparing)?.fraction ?: (state as? SessionState.Starting)?.fraction,
                        onClick = onLog.takeIf { developerOptions },
                    )
                    if (state is SessionState.Starting && state.skippable) IconAction(Icons.Filled.SkipNext, R.string.session_skip_check, onSkipCheck, size = ICON)
                    if (state !is SessionState.Stopping) IconAction(Icons.Filled.PowerSettingsNew, R.string.session_stop, onStop, size = ICON)
                }
                is SessionState.Running -> {
                    if (developerOptions) IconAction(Icons.Filled.Info, R.string.show_log, onLog, size = ICON)
                    if (state.socket == null) IconAction(Icons.Filled.Link, R.string.session_external_title, { viewerInfo = true }, size = ICON)
                    IconAction(Icons.Filled.PowerSettingsNew, R.string.session_stop, onStop, size = ICON)
                    IconAction(Icons.AutoMirrored.Filled.OpenInNew, if (state.socket != null) R.string.session_open_app else R.string.session_open_viewer, { onOpen(state) }, size = ICON)
                }
                else -> Unit
            }
        }
        // As a list row has one, so the two are the same height.
        HorizontalDivider()
    }
}

/** The size of the icon buttons of a row (the dial, stop, open, the gear of a list row). */
internal val ICON = 36.dp

/** The spinning dial of something under way (a progress ring when it knows how far it is); tappable when [onClick] is set. */
@Composable
private fun Dial(fraction: Float?, onClick: (() -> Unit)?) {
    Box(
        Modifier.size(ICON).clip(CircleShape).then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (fraction != null) CircularProgressIndicator(progress = { fraction }, modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
        else BusySpinner(Modifier.size(24.dp), strokeWidth = 3.dp)
    }
}
