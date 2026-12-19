package com.garathon.flatdroid.ui.dialogs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.alpine.programs.AlpinePackages
import com.garathon.flatdroid.R
import com.garathon.flatdroid.flatpak.flathub.FlathubLinkApproval
import com.garathon.flatdroid.flatpak.InstalledApps
import com.garathon.flatdroid.session.Sensor
import com.garathon.flatdroid.session.SessionState
import com.garathon.flatdroid.setup.PackageGroup
import com.garathon.flatdroid.ui.common.LogText
import com.garathon.flatdroid.ui.common.rememberFlathubLinksAllowed
import kotlinx.coroutines.launch
import com.garathon.flatdroid.ui.common.FlatdroidAlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Save
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.pluralStringResource
import com.garathon.flatdroid.ui.common.FollowEnd
import com.garathon.flatdroid.ui.common.IconAction
import com.garathon.flatdroid.ui.common.LogTail
import com.garathon.flatdroid.ui.common.SaveAs
import com.garathon.flatdroid.storage.Names
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.garathon.flatdroid.ui.theme.LocalReduceMotion

/** A download is about to start on a metered connection (mobile data, mostly): the user decides, or it waits for Wi-Fi ([onWait]). */
@Composable
fun MobileDataDialog(onDownload: () -> Unit, onWait: () -> Unit, onDismiss: () -> Unit) {
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.mobile_data_title)) },
        text = { Text(stringResource(R.string.mobile_data_text)) },
        confirmButton = { Button(onClick = onDownload) { Text(stringResource(R.string.mobile_data_download)) } },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = onWait) { Text(stringResource(R.string.metered_wait_wifi)) }
            }
        },
    )
}

/**
 * A running download found itself on a metered connection and is paused (FlatpakTaskUi.meteredWait):
 * it goes on here on mobile data, waits for Wi-Fi without the dialog ([onWait]), or goes on on
 * Wi-Fi by itself. Only its buttons close it.
 */
@Composable
fun MeteredPauseDialog(onContinue: () -> Unit, onWait: () -> Unit, onCancel: () -> Unit) {
    FlatdroidAlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.metered_pause_title)) },
        text = { Text(stringResource(R.string.metered_pause_text)) },
        confirmButton = { Button(onClick = onContinue) { Text(stringResource(R.string.metered_continue)) } },
        dismissButton = {
            Row {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) }
                TextButton(onClick = onWait) { Text(stringResource(R.string.metered_wait_wifi)) }
            }
        },
    )
}

/**
 * Typed app IDs to install. Install checks them first and names the ones that can't work: not an
 * app ID at all, or (when Flathub's catalog for this phone is loaded, [inCatalog]) not in it, which
 * would fail the whole install, other apps waiting with it included. IDs installed already
 * ([installed], when the list of installed apps is known) are left out, and named only when
 * nothing else is left.
 */
@Composable
fun InstallDialog(
    onInstall: (List<String>) -> Unit,
    onDismiss: () -> Unit,
    inCatalog: ((String) -> Boolean)? = null,
    installed: Set<String>? = null,
) {
    var id by rememberSaveable { mutableStateOf("") }
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    val typed = InstalledApps.splitIds(id)
    val notIds = typed.filterNot(InstalledApps::isFlatpakId)
    val words = typed.filterNot { installed != null && it in installed }
    val problemText = when (problem) {
        PROBLEM_NOT_ID -> stringResource(R.string.install_not_an_id, notIds.joinToString(", "))
        PROBLEM_UNKNOWN -> stringResource(R.string.install_unknown_id, words.filter { inCatalog != null && !inCatalog(it) }.joinToString(", "))
        PROBLEM_INSTALLED -> stringResource(R.string.install_already_installed, typed.joinToString(", "))
        else -> null
    }
    val submit = {
        problem = when {
            notIds.isNotEmpty() -> PROBLEM_NOT_ID
            inCatalog != null && words.any { !inCatalog(it) } -> PROBLEM_UNKNOWN
            words.isEmpty() && typed.isNotEmpty() -> PROBLEM_INSTALLED
            else -> null
        }
        if (problem == null && words.isNotEmpty()) onInstall(words)
    }
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.install_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.install_text))
                // Flathub links that Android doesn't open in Flatdroid yet: say where to allow them (Android 12 and later).
                val context = LocalContext.current
                if (rememberFlathubLinksAllowed() == false) {
                    // A link to Android's screen for it (Open by default).
                    Text(
                        stringResource(R.string.install_tip_links),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        textDecoration = TextDecoration.Underline,
                        modifier = Modifier.clickable(role = Role.Button) { FlathubLinkApproval.openSettings(context) },
                    )
                }
                OutlinedTextField(
                    value = id,
                    onValueChange = {
                        id = it
                        problem = null
                    },
                    label = { Text(stringResource(R.string.install_id_label)) },
                    placeholder = { Text("org.xfce.mousepad") },
                    singleLine = true,
                    isError = notIds.isNotEmpty() || problemText != null,
                    supportingText = problemText?.let { { Text(it) } },
                    // The keyboard's action key installs, like the button.
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                )
            }
        },
        confirmButton = { Button(onClick = submit, enabled = typed.isNotEmpty() && problemText == null) { Text(stringResource(R.string.install)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Typed Alpine package names to add (the catalog browser's Terminal icon). Install
 * checks they are names; apk itself says which one Alpine doesn't have.
 */
@Composable
fun AlpineInstallDialog(onInstall: (List<String>) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()
    val notNames = words.filterNot(AlpinePackages::isPackageName)
    val submit = { AlpinePackages.parseNames(text)?.let(onInstall) }
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.alpine_install_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.alpine_install_text))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(R.string.alpine_install_label)) },
                    placeholder = { Text("mousepad") },
                    singleLine = true,
                    isError = notNames.isNotEmpty(),
                    supportingText = if (notNames.isEmpty()) null else ({ Text(stringResource(R.string.alpine_install_not_names, notNames.joinToString(", "))) }),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, imeAction = ImeAction.Go,
                    ),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                )
            }
        },
        confirmButton = { Button(onClick = { submit() }, enabled = words.isNotEmpty() && notNames.isEmpty()) { Text(stringResource(R.string.install)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private const val PROBLEM_NOT_ID = "notId"
private const val PROBLEM_UNKNOWN = "unknown"
private const val PROBLEM_INSTALLED = "installed"

/** Asks before downloading Electron for this device, or explains why a swap can't work. */
@Composable
fun ElectronDialog(offer: SessionState.ElectronOffer, appName: String, deviceArch: String, onAccept: () -> Unit, onDismiss: () -> Unit) {
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.electron_title)) },
        text = {
            Text(
                offer.problem?.let { stringResource(R.string.electron_cannot, appName, offer.fromArch, it) }
                    ?: (stringResource(R.string.electron_offer, appName, offer.version ?: "?", offer.fromArch, deviceArch) +
                        if (offer.changed) "\n\n" + stringResource(R.string.electron_changed) else ""),
            )
        },
        confirmButton = {
            if (offer.problem == null) Button(onClick = onAccept) { Text(stringResource(R.string.electron_download)) }
            else TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) }
        },
        dismissButton = { if (offer.problem == null) TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Asks before downloading a [com.garathon.flatdroid.setup.PackageGroup] into Alpine for [appName], with the group's own text.
 * [metered]: on mobile data, which the text says.
 */
@Composable
fun PackagesDialog(offer: SessionState.PackagesOffer, appName: String, downloadMb: Int, metered: Boolean, onAccept: () -> Unit, onDismiss: () -> Unit) {
    val title = offer.group.questionTitle
    val text = offer.group.questionText
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Text(stringResource(text, appName, downloadMb) + if (metered) "\n\n" + stringResource(R.string.packages_metered) else "")
        },
        confirmButton = { Button(onClick = onAccept) { Text(stringResource(R.string.electron_download)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * Before launching an app whose microphone or camera ([sensor]) asks, when Flatdroid can't post the
 * question later (notifications are off): the answer holds for the session. Dismissing it cancels
 * the launch. Never for the screen, which Android asks about at each share.
 */
@Composable
fun UseLaunchDialog(sensor: Sensor, appName: String, onAnswer: (allow: Boolean) -> Unit, onDismiss: () -> Unit) {
    val (title, text) = when (sensor) {
        Sensor.MICROPHONE -> R.string.mic_launch_title to R.string.mic_launch_text
        Sensor.CAMERA -> R.string.camera_launch_title to R.string.camera_launch_text
        Sensor.SCREEN -> throw IllegalArgumentException("the screen is asked about at each share")
    }
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title, appName)) },
        text = { Text(stringResource(text)) },
        confirmButton = { Button(onClick = { onAnswer(true) }) { Text(stringResource(R.string.ask_allow)) } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text(stringResource(R.string.ask_deny)) } },
    )
}

/**
 * Output lines, selectable so they can be copied into a bug report. Only the log's end is shown
 * ([LogTail]): Copy all copies the whole log (its end when it is too long for the clipboard), and
 * Save writes all of it to a file the user picks.
 */
@Composable
fun LogDialog(title: String, lines: List<String>, onDismiss: () -> Unit) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val reduceMotion = LocalReduceMotion.current
    val context = LocalContext.current
    val tail = remember(lines) { LogTail.of(lines) }
    val saver = rememberLauncherForActivityResult(SaveAs()) { uri -> if (uri != null) scope.launch { saveLog(context, uri, lines) } }
    // Opens at the end, where the latest output is, and follows it there.
    FollowEnd(scroll)
    FlatdroidAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (tail.hidden > 0) pluralStringResource(R.plurals.log_hidden_lines, tail.hidden, tail.hidden) else "",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    IconAction(Icons.Filled.Save, R.string.log_save, { saver.launch(SaveAs.Input("$title ${Names.timestamp()}.txt", "text/plain")) })
                    IconAction(Icons.Filled.ContentCopy, R.string.log_copy_all, { copyLog(context, title, lines) })
                }
                LogText(tail.text.ifEmpty { "—" }, scroll, Modifier.heightIn(max = 480.dp))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { scope.launch { if (reduceMotion) scroll.scrollTo(0) else scroll.animateScrollTo(0) } }) { Text(stringResource(R.string.log_top)) }
                TextButton(onClick = { scope.launch { if (reduceMotion) scroll.scrollTo(scroll.maxValue) else scroll.animateScrollTo(scroll.maxValue) } }) { Text(stringResource(R.string.log_bottom)) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dismiss)) } },
        // The log scrolls itself, with the buttons to its top and end.
        scrollText = false,
    )
}

/**
 * The whole log on Android's clipboard, or as much of its end as fits: Android takes about 1 MB
 * at most through it ([MAX_COPY_CHARS]).
 */
private fun copyLog(context: Context, label: String, lines: List<String>) {
    val text = lines.joinToString("\n").let { if (it.length > MAX_COPY_CHARS) it.substring(it.length - MAX_COPY_CHARS) else it }
    try {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
    } catch (_: RuntimeException) {
        Toast.makeText(context, R.string.viewer_copy_too_large, Toast.LENGTH_LONG).show()
    }
}

/** All of [lines] into the file at [uri], off the main thread; a toast when it can't be written. */
private suspend fun saveLog(context: Context, uri: Uri, lines: List<String>) {
    val saved = withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openOutputStream(uri, "wt")!!.bufferedWriter().use { out -> lines.forEach { out.write(it); out.write("\n") } }
        }.isSuccess
    }
    if (!saved) Toast.makeText(context, R.string.log_save_failed, Toast.LENGTH_LONG).show()
}

/** Two bytes a character in the clipboard's transaction, with room to spare under its 1 MB. */
private const val MAX_COPY_CHARS = 200_000

