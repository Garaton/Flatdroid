package com.garathon.flatdroid.ui.dialogs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.integrity.ChangedPackage
import com.garathon.flatdroid.ui.common.FlatdroidAlertDialog
import com.garathon.flatdroid.ui.storage.ConfirmDialog
import com.garathon.flatdroid.ui.theme.FlatdroidTheme

/** Changed paths under an optional [title], the first ones only; [more] says how many aren't shown. */
data class PathGroup(val title: String?, val paths: List<String>, val more: Int = 0)

/** The safe launch dialogs' list of changed files: scrolls, selectable so it can be copied. */
@Composable
fun ChangedPathsList(groups: List<PathGroup>) {
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    SelectionContainer {
        Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (group in groups) {
                Column {
                    group.title?.let { Text(it, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold)) }
                    for (path in group.paths) Text(path, style = mono)
                    if (group.more > 0) Text(stringResource(R.string.alpine_changed_more, group.more), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** [packages] as [ChangedPathsList] shows them: one group each, removed paths marked. */
@Composable
fun changedPackageGroups(packages: List<ChangedPackage>): List<PathGroup> = packages.map { p ->
    val kind = stringResource(if (p.app) R.string.files_changed_kind_app else R.string.files_changed_kind_runtime)
    PathGroup(
        stringResource(R.string.files_changed_package, p.name, kind, p.changedCount, p.removedCount),
        p.changed + p.removed.map { stringResource(R.string.files_changed_removed_path, it) },
        more = p.changedCount - p.changed.size + p.removedCount - p.removed.size,
    )
}

/**
 * The buttons of a safe launch dialog: [primary] restores (a reinstall), Keep changes trusts what
 * changed after a second question, in the error color, and [onCancel] when the dialog has one.
 */
@Composable
fun SafeLaunchButtons(primary: String, onPrimary: () -> Unit, onKeep: () -> Unit, onCancel: (() -> Unit)?) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Column(horizontalAlignment = Alignment.End) {
        Button(onClick = onPrimary) { Text(primary) }
        TextButton(onClick = { confirming = true }) { Text(stringResource(R.string.files_changed_keep), color = MaterialTheme.colorScheme.error) }
        onCancel?.let { TextButton(onClick = it) { Text(stringResource(R.string.cancel)) } }
    }
    if (confirming) {
        ConfirmDialog(
            stringResource(R.string.files_changed_keep_title), stringResource(R.string.files_changed_keep_text), stringResource(R.string.files_changed_keep),
            onConfirm = { confirming = false; onKeep() }, onDismiss = { confirming = false },
        )
    }
}

/**
 * The file check found changed files ([packages]): which packages and files, then reinstall
 * ([reinstall] names what follows it), keep the changes, or cancel.
 */
@Composable
fun FilesChangedDialog(
    title: String, text: String, packages: List<ChangedPackage>, reinstall: String,
    onReinstall: () -> Unit, onKeep: () -> Unit, onDismiss: () -> Unit,
) {
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text)
                ChangedPathsList(changedPackageGroups(packages))
            }
        },
        confirmButton = { SafeLaunchButtons(reinstall, onReinstall, onKeep, onDismiss) },
    )
}

@Preview
@Composable
private fun FilesChangedDialogPreview() {
    FlatdroidTheme {
        FilesChangedDialog(
            "Mousepad's files changed", stringResource(R.string.session_files_changed),
            listOf(
                ChangedPackage("org.xfce.mousepad", true, listOf("bin/mousepad"), emptyList(), 1, 0),
                ChangedPackage("org.gnome.Platform", false, listOf("lib/aarch64-linux-gnu/libgtk-3.so.0"), listOf("share/icons/x.png"), 3, 1),
            ),
            stringResource(R.string.session_reinstall), {}, {}, {},
        )
    }
}
