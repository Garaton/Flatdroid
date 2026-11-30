package com.garathon.flatdroid.ui.dialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.R
import com.garathon.flatdroid.alpine.programs.AlpineChanges
import com.garathon.flatdroid.ui.theme.FlatdroidTheme
import com.garathon.flatdroid.ui.common.FlatdroidAlertDialog

/**
 * Alpine safe launch found changes ([AlpineChanges]): which files, and the two ways on. Reinstall
 * gives a new Alpine (Flatpaks kept); Keep changes trusts the change after a second question. It
 * can't be dismissed: nothing runs in Alpine until one is chosen.
 */
@Composable
fun AlpineChangedDialog(changes: AlpineChanges.Pending, onReinstall: () -> Unit, onKeep: () -> Unit) {
    FlatdroidAlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.alpine_changed_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.alpine_changed_text, changes.program))
                ChangedPathsList(listOf(PathGroup(null, changes.paths, changes.lines - changes.paths.size)))
            }
        },
        confirmButton = { SafeLaunchButtons(stringResource(R.string.alpine_changed_reinstall), onReinstall, onKeep, onCancel = null) },
    )
}

@Preview
@Composable
private fun AlpineChangedDialogPreview() {
    FlatdroidTheme {
        AlpineChangedDialog(AlpineChanges.Pending("Mousepad", 14, 3, listOf("usr/bin/labwc", "usr/lib/ (12)", "etc/profile.d/x.sh")), {}, {})
    }
}
