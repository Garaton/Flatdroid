package com.garathon.flatdroid.ui.settings.app

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.automirrored.outlined.AddToHomeScreen
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.R
import com.garathon.flatdroid.audio.MicStreamer
import com.garathon.flatdroid.camera.AndroidCameras
import com.garathon.flatdroid.flatpak.AppDetails
import com.garathon.flatdroid.flatpak.WebEngine
import com.garathon.flatdroid.settings.AppSettings
import com.garathon.flatdroid.settings.VideoMode
import com.garathon.flatdroid.settings.HomeMode
import com.garathon.flatdroid.settings.Rendering
import com.garathon.flatdroid.settings.Resolution
import com.garathon.flatdroid.ui.common.CheckboxRow
import com.garathon.flatdroid.ui.settings.PermissionAsk
import com.garathon.flatdroid.ui.settings.CameraRows
import com.garathon.flatdroid.ui.settings.ScreenScaleRow
import com.garathon.flatdroid.ui.settings.SettingsPageColumn
import com.garathon.flatdroid.ui.settings.global.Stat
import com.garathon.flatdroid.ui.settings.global.durationText
import com.garathon.flatdroid.ui.settings.homeModeNames
import com.garathon.flatdroid.ui.storage.ConfirmDialog
import com.garathon.flatdroid.ui.common.DropdownRow
import com.garathon.flatdroid.ui.common.IconAction
import com.garathon.flatdroid.ui.common.SettingsCard
import com.garathon.flatdroid.ui.storage.StorageAction
import com.garathon.flatdroid.ui.common.SwitchRow
import com.garathon.flatdroid.ui.common.renderingNames
import com.garathon.flatdroid.ui.common.TextRow
import com.garathon.flatdroid.ui.home.AppIcon
import com.garathon.flatdroid.ui.home.appSubtitle
import com.garathon.flatdroid.ui.storage.StorageBar
import com.garathon.flatdroid.ui.storage.StorageConfirm
import com.garathon.flatdroid.ui.storage.StorageConfirmDialog
import com.garathon.flatdroid.ui.storage.StorageConfirmed
import com.garathon.flatdroid.ui.theme.Spacing
import com.garathon.flatdroid.ui.storage.StorageRow
import com.garathon.flatdroid.ui.storage.StorageSegment
import com.garathon.flatdroid.ui.storage.storageColors
import java.text.DateFormat
import java.util.Date

@Composable
fun AppOverviewPage(s: AppPageState) = SettingsPageColumn(null) {
    var confirmUninstall by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf<OverviewConfirm?>(null) }
    if (confirmUninstall) {
        UninstallDialog(
            s.app.name,
            runtimes = s.app.alpinePackage == null,
            onConfirm = { data, runtimes -> confirmUninstall = false; s.env.onUninstall(data, runtimes) },
            onDismiss = { confirmUninstall = false },
        )
    }
    confirm?.let { what ->
        val data = what == OverviewConfirm.APP_DATA
        ConfirmDialog(
            stringResource(if (data) R.string.app_settings_reset_app_settings_title else R.string.app_reset_flatdroid_title, s.app.name),
            stringResource(if (data) R.string.app_settings_reset_app_settings_text else R.string.app_reset_flatdroid_text),
            stringResource(if (data) R.string.storage_reset_app_data else R.string.app_reset_flatdroid_confirm).removeSuffix("…"),
            onConfirm = { confirm = null; if (data) s.env.onStorage(StorageAction.RESET_SETTINGS) else s.env.onResetFlatdroidSettings() },
            onDismiss = { confirm = null },
        )
    }
    // Side by side where there is room (a phone held sideways, a tablet): what the app is beside
    // what it gets, so the permissions are on the first screen.
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= TWO_COLUMNS) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.row)) {
                AppHeader(s, Modifier.weight(2f))
                Column(Modifier.weight(3f), verticalArrangement = Arrangement.spacedBy(Spacing.row)) { AppAccess(s) }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.row)) {
                AppHeader(s, Modifier.fillMaxWidth())
                AppAccess(s)
            }
        }
    }

    SettingsCard {
        SwitchRow(
            s.settings.continueWhileHidden, { v -> s.editSettings { copy(continueWhileHidden = v) } },
            stringResource(R.string.app_settings_continue_hidden), stringResource(R.string.app_settings_continue_hidden_hint),
        )
    }
    if (s.env.developerOptions) {
        SettingsCard {
            TextRow(
                content = s.draft.environment,
                onChange = { v -> s.edit { copy(environment = v) } },
                title = stringResource(R.string.app_settings_environment),
                hint = stringResource(if (!s.draft.environmentValid) R.string.app_settings_environment_invalid else R.string.app_settings_environment_hint),
                isError = !s.draft.environmentValid,
                developer = true,
                singleLine = false,
                keyboardType = KeyboardType.Ascii,
            )
            TextRow(
                content = s.draft.launchArgs,
                onChange = { v -> s.edit { copy(launchArgs = v) } },
                title = stringResource(R.string.app_settings_launch_args),
                hint = stringResource(R.string.app_settings_launch_args_hint),
                isError = false,
                developer = true,
                singleLine = false,
                minLines = 1,
                keyboardType = KeyboardType.Ascii,
            )
        }
    }
    // The same as on the Storage page, where moving an app's data to another device starts.
    ZipCard(s, R.string.storage_part_app_data, R.string.app_settings_app_data_hint, StorageAction.IMPORT_SETTINGS, StorageAction.EXPORT_SETTINGS, (s.env.storage?.settings ?: 0L) > 0L)
    // Starts a session: only while nothing else runs. Above the danger zone, as the global Overview's Tools card.
    SettingsCard(title = stringResource(R.string.app_settings_terminal), developer = true) {
        Text(stringResource(R.string.app_settings_terminal_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(onClick = s.env.onOpenTerminal, enabled = s.env.canOpenTerminal) {
            Icon(Icons.Filled.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.app_settings_open_terminal), modifier = Modifier.padding(start = Spacing.small))
        }
    }
    SettingsCard(title = stringResource(R.string.settings_section_danger), danger = true) {
        OutlinedButton(onClick = { confirm = OverviewConfirm.APP_DATA }, enabled = s.env.canChangeFiles) {
            Text(stringResource(R.string.storage_reset_app_data), color = MaterialTheme.colorScheme.error)
        }
        OutlinedButton(onClick = { confirm = OverviewConfirm.FLATDROID_SETTINGS }, enabled = s.env.canChangeFiles) {
            Text(stringResource(R.string.app_reset_flatdroid_settings), color = MaterialTheme.colorScheme.error)
        }
        OutlinedButton(onClick = { confirmUninstall = true }, enabled = s.env.canUninstall) {
            Text(stringResource(R.string.uninstall_button), color = MaterialTheme.colorScheme.error)
        }
    }
}

/** The Overview's content width from which the header and the cards sit side by side. */
private val TWO_COLUMNS = 480.dp

/** The app's icon, name and ID, how much it was used (as the global Overview shows all apps'), its shortcut button, and the web content warning. */
@Composable
private fun AppHeader(s: AppPageState, modifier: Modifier) {
    val storage = s.env.storage
    val context = LocalContext.current
    val measuring = stringResource(R.string.app_settings_measuring)
    val measuringSize = stringResource(R.string.storage_measuring_size)
    // The last measured size stays shown while a new measurement runs.
    fun size(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) }
        ?.let { if (storage?.measuring == true) measuringSize.format(it) else it } ?: measuring

    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        AppIcon(s.app.icon, Modifier.size(96.dp), placeholder = true)
        Text(s.app.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
        Text(appSubtitle(s.app), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(Spacing.small),
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.row),
        ) {
            Stat(size(storage?.total), stringResource(R.string.settings_page_storage))
            Stat(durationText(s.app.usedMillis), stringResource(R.string.app_overview_time_used))
            Stat(s.app.launches.toString(), stringResource(R.string.overview_launches))
        }
        s.env.onAddShortcut?.let { add ->
            OutlinedButton(onClick = add, modifier = Modifier.padding(top = 12.dp)) {
                Icon(Icons.AutoMirrored.Outlined.AddToHomeScreen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.shortcut_add))
            }
        }
        // A Gecko browser only while it runs without its sandbox (its own setting).
        val webContent = when (s.env.webEngine) {
            WebEngine.CHROMIUM -> R.string.app_settings_web_content
            WebEngine.GECKO -> R.string.app_settings_web_content_gecko.takeIf { s.settings.withoutBrowserSandbox }
            null -> null
        }
        if (webContent != null) {
            Text(
                stringResource(webContent), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = Spacing.row),
            )
        }
    }
}

/** What the app gets: its permissions, and what its metadata says. */
@Composable
private fun AppAccess(s: AppPageState) {
    PermissionChips(s)
    AppDetailsCard(s)
}

/** What the app's metadata says about it. */
@Composable
private fun AppDetailsCard(s: AppPageState) {
    val details = s.env.details ?: return
    SettingsCard(title = stringResource(R.string.app_overview_details)) {
        val display = stringResource(
            when (details.display) {
                AppDetails.Display.WAYLAND_AND_X11 -> R.string.app_detail_display_both
                AppDetails.Display.WAYLAND -> R.string.app_detail_display_wayland
                AppDetails.Display.X11 -> R.string.app_detail_display_x11
                AppDetails.Display.NONE -> R.string.app_detail_display_none
            }
        )
        val rows = listOfNotNull(
            details.version?.let { R.string.app_detail_version to it },
            details.runtime?.let { R.string.app_detail_runtime to it },
            R.string.app_detail_display to display,
            details.installed?.let { R.string.app_detail_installed to DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) },
            details.sockets.takeIf { it.isNotEmpty() }?.let { R.string.app_detail_sockets to it.joinToString(", ") },
            details.devices.takeIf { it.isNotEmpty() }?.let { R.string.app_detail_devices to it.joinToString(", ") },
            details.filesystems.takeIf { it.isNotEmpty() }?.let { R.string.app_detail_files to it.joinToString(", ") },
            details.shared.takeIf { it.isNotEmpty() }?.let { R.string.app_detail_shared to it.joinToString(", ") },
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((label, value) in rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(84.dp))
                    Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

private enum class OverviewConfirm { APP_DATA, FLATDROID_SETTINGS }

/**
 * What the app's metadata asks for and Flatdroid controls (network, sound, all devices, files),
 * and the camera and microphone when they are on. What the app is granted is filled and bold, what
 * it asks for and doesn't get is outlined.
 */
@Composable
private fun PermissionChips(s: AppPageState) {
    val app = s.app
    val settings = s.settings
    val context = LocalContext.current
    val network = settings.networkOn(app.requestsNetwork)
    val audio = settings.audioOn(app.requestsAudio)
    val files = settings.homeMode == HomeMode.SHARED || settings.homeMode == HomeMode.ANDROID || settings.sdcard
    val chips = buildList {
        if (app.requestsNetwork) add(stringResource(R.string.app_settings_network) to network)
        if (app.requestsAudio) add(stringResource(R.string.app_settings_audio) to audio)
        if (app.requestsAllDevices) add(stringResource(R.string.permission_all_devices) to (!s.env.limitDevices || settings.wholeDev))
        if (app.requestsFiles) add(stringResource(R.string.permission_files) to files)
        if (settings.microphoneOn(app.requestsAudio)) add(stringResource(R.string.app_settings_microphone) to true)
        val video = settings.videoFor(app.takesVideoDevices, app.mayUseCamera) != null
        if (video && settings.cameraOn && s.env.hasCamera) add(stringResource(R.string.app_settings_camera) to true)
        if (video && settings.screenOn) add(stringResource(R.string.app_settings_screen) to true)
    }
    SettingsCard(title = stringResource(R.string.app_overview_asks)) {
        if (chips.isEmpty()) {
            Text(stringResource(R.string.app_overview_asks_nothing), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, granted) in chips) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (granted) FontWeight.Bold else FontWeight.Normal,
                        color = if (granted) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.medium)
                            .background(if (granted) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                            .then(if (granted) Modifier else Modifier.border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.medium))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
fun AppHomePage(s: AppPageState) = SettingsPageColumn(R.string.app_page_home) {
    val defaults = s.settings.defaults
    val names = homeModeNames()
    val mode = s.settings.homeMode
    SettingsCard {
        DropdownRow(
            selected = mode,
            // Android's storage as the home needs All files access; it stays listed while chosen, so the choice shows.
            options = HomeMode.entries.filter { it != HomeMode.ANDROID || s.env.broadAccess || mode == HomeMode.ANDROID },
            onSelect = { v -> s.editSettings { copy(homeModeChoice = v.takeIf { it != defaults.homeMode }) } },
            label = names::getValue,
            title = stringResource(R.string.app_page_home),
            hint = when (mode) {
                HomeMode.SHARED -> stringResource(R.string.app_settings_home_shared_hint, s.env.sharedHome)
                HomeMode.PRIVATE -> stringResource(R.string.app_settings_home_private_hint)
                HomeMode.TEMPORARY -> stringResource(R.string.app_settings_home_temporary_hint)
                HomeMode.ANDROID -> stringResource(R.string.app_settings_home_android_hint)
            },
            onReset = if (s.settings.homeModeChoice != null) ({ s.editSettings { copy(homeModeChoice = null) } }) else null,
            resettable = true,
        )
        SwitchRow(
            s.settings.sdcard && s.env.broadAccess, { v -> s.editSettings { copy(sdcard = v) } },
            stringResource(R.string.app_settings_sdcard),
            stringResource(
                when {
                    !s.env.broadAccess -> R.string.app_settings_sdcard_needs_access
                    else -> R.string.app_settings_sdcard_hint
                }
            ),
            enabled = s.env.broadAccess && mode != HomeMode.ANDROID,
        )
        SwitchRow(
            s.settings.shareHiddenFiles, { v -> s.editSettings { copy(shareHiddenFiles = v) } },
            stringResource(R.string.app_settings_share_hidden), stringResource(R.string.app_settings_share_hidden_hint),
            developer = true,
        )
    }
    // The same as on the Storage page, for an app with its own home.
    if (mode == HomeMode.PRIVATE) {
        ZipCard(s, R.string.storage_home_files, R.string.app_settings_app_home_hint, StorageAction.COPY_INTO_HOME, StorageAction.DOWNLOAD_FROM_HOME, (s.env.storage?.privateHome ?: 0L) > 0L)
    }
}

/**
 * A card with [title] and [hint] that imports ([import], confirmed first when it replaces what is
 * there, [StorageConfirm.ASKS_FIRST]) and exports ([export], while [hasFiles]).
 */
@Composable
private fun ZipCard(s: AppPageState, title: Int, hint: Int, import: StorageAction, export: StorageAction, hasFiles: Boolean) {
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    confirm?.let { key ->
        StorageConfirmDialog(
            key, { s.app.name }, null, null,
            confirmed = StorageConfirmed(onAppAction = { _, action -> s.env.onStorage(action) }, onGlobal = {}),
            onDismiss = { confirm = null },
        )
    }
    SettingsCard(title = stringResource(title)) {
        Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.small)) {
            OutlinedButton(onClick = { if (import in StorageConfirm.ASKS_FIRST) confirm = StorageConfirm.app(s.app.id, import) else s.env.onStorage(import) }, enabled = s.env.canChangeFiles) {
                Icon(Icons.Filled.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.storage_import), modifier = Modifier.padding(start = Spacing.small))
            }
            OutlinedButton(onClick = { s.env.onStorage(export) }, enabled = hasFiles) {
                Icon(Icons.Filled.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Text(stringResource(R.string.storage_export), modifier = Modifier.padding(start = Spacing.small))
            }
        }
    }
}

@Composable
fun AppDisplayPage(s: AppPageState) = SettingsPageColumn(R.string.app_page_display) {
    val app = s.app
    val customLabel = stringResource(R.string.app_settings_custom)
    val percentLabel = stringResource(R.string.app_settings_resolution_percent)
    SettingsCard {
        DropdownRow(
            selected = s.settings.resolution,
            options = Resolution.entries,
            onSelect = { v -> s.editSettings { copy(resolutionChoice = v.takeIf { it != defaults.resolution }) } },
            label = { it.percent?.let { p -> percentLabel.format(p) } ?: customLabel },
            title = stringResource(R.string.app_settings_resolution),
            hint = stringResource(R.string.app_settings_resolution_hint),
        )
        if (s.settings.resolution == Resolution.CUSTOM) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SizeField(s.draft.width, stringResource(R.string.app_settings_width), !s.draft.widthValid, Modifier.width(120.dp)) { v -> s.edit { copy(width = v) } }
                Text("×")
                SizeField(s.draft.height, stringResource(R.string.app_settings_height), !s.draft.heightValid, Modifier.width(120.dp)) { v -> s.edit { copy(height = v) } }
            }
            if (!s.draft.widthValid || !s.draft.heightValid) {
                Text(
                    stringResource(R.string.app_settings_custom_invalid, AppSettings.MIN_SIZE, AppSettings.MAX_SIZE),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        // The compositor scales; Xvnc can't. A terminal app's terminal is a Wayland window.
        if (app.wayland || app.terminal) {
            DropdownRow(
                selected = s.settings.interfaceSize,
                options = AppSettings.INTERFACE_SIZES,
                onSelect = { v -> s.editSettings { copy(interfaceSizeChoice = v.takeIf { it != defaults.interfaceSize }) } },
                label = { percentLabel.format(it) },
                title = stringResource(R.string.app_settings_interface_size),
                hint = stringResource(R.string.app_settings_interface_size_hint),
                enabled = !s.settings.forceX11 || app.terminal
            )
        }
        val renderingNames = renderingNames()
        DropdownRow(
            selected = s.settings.rendering,
            options = Rendering.entries,
            onSelect = { v -> s.editSettings { copy(renderingChoice = v.takeIf { it != defaults.rendering }) } },
            label = { renderingNames.getValue(it) },
            title = stringResource(R.string.app_settings_rendering),
            hint = stringResource(R.string.app_settings_rendering_hint),
        )
        // Only for apps that ask for Wayland as well as X11, and not in a terminal (always Wayland).
        if (app.waylandAndX11 && !app.terminal) {
            SwitchRow(
                s.settings.forceX11 && app.waylandAndX11, { v -> s.editSettings { copy(forceX11 = v) } },
                stringResource(R.string.app_settings_force_x11),
                stringResource(if (app.waylandAndX11) R.string.app_settings_force_x11_hint else R.string.app_settings_force_x11_unavailable),
            )
        }
        val forcedX11 = s.settings.forceX11 && app.waylandAndX11 && !app.terminal
        // An X11 app runs on Xwayland in a Wayland session, or on its own X server (Xvnc). An app
        // that also takes Wayland is X11 only with Force X11: shown, off until then.
        if (!app.terminal && (app.waylandAndX11 || !app.wayland)) {
            SwitchRow(
                s.settings.standaloneX(s.env.externalViewer),
                { v -> s.editSettings { copy(standaloneXChoice = v.takeIf { it != s.env.externalViewer }) } },
                stringResource(R.string.app_settings_standalone_x),
                stringResource(R.string.app_settings_standalone_x_hint),
                enabled = forcedX11 || !app.wayland,
                developer = true,
                onReset = if (s.settings.standaloneXChoice != null) ({ s.editSettings { copy(standaloneXChoice = null) } }) else null,
            )
        }
        // A Wayland session's own X11, for programs the app starts that take only X11.
        if (app.wayland || app.terminal) {
            SwitchRow(
                s.settings.offersX11, { v -> s.editSettings { copy(xwayland = v.takeIf { it != s.settings.defaults.x11 }) } },
                stringResource(R.string.app_settings_xwayland),
                stringResource(R.string.app_settings_xwayland_hint),
                enabled = !forcedX11,
                developer = true,
                onReset = if (s.settings.xwayland != null) ({ s.editSettings { copy(xwayland = null) } }) else null,
            )
        }
    }
}

@Composable
fun AppPermissionsPage(s: AppPageState) = SettingsPageColumn(R.string.app_page_permissions) {
    val app = s.app
    val defaults = s.settings.defaults
    val context = LocalContext.current
    var micRefused by rememberSaveable { mutableStateOf(false) }
    var cameraRefused by rememberSaveable { mutableStateOf(false) }
    val fromMetadata = defaults.permissionsFromMetadata
    val audioDefault = s.settings.defaultOn(app.requestsAudio)
    val networkDefault = s.settings.defaultOn(app.requestsNetwork)
    val audio = s.settings.audioOn(app.requestsAudio)
    val network = s.settings.networkOn(app.requestsNetwork)

    SettingsCard {
        SwitchRow(
            network, { v -> s.editSettings { copy(network = v.takeIf { it != networkDefault }) } },
            stringResource(R.string.app_settings_network),
            stringResource(
                when {
                    !app.requestsNetwork -> R.string.app_settings_network_not_requested
                    fromMetadata -> R.string.app_settings_network_requested
                    else -> R.string.app_settings_network_requested_off
                }
            ),
            onReset = if (s.settings.network != null) ({ s.editSettings { copy(network = null) } }) else null,
        )
        SwitchRow(
            audio, { v -> s.editSettings { copy(audio = v.takeIf { it != audioDefault }) } },
            stringResource(R.string.app_settings_audio),
            stringResource(
                when {
                    !app.requestsAudio -> R.string.app_settings_audio_not_requested
                    fromMetadata -> R.string.app_settings_audio_requested
                    else -> R.string.app_settings_audio_requested_off
                }
            ),
            onReset = if (s.settings.audio != null) ({ s.editSettings { copy(audio = null) } }) else null,
        )
        // On by default for an app that asks for sound, and for a hint that it uses a camera. Each
        // asks when the app uses it; Android's permission is asked at the first Allow, or when
        // "Always allow" is turned on (which shows off while Android's permission is missing).
        val micDefault = audioDefault
        val micSet = s.settings.microphone
        val micOn = micSet ?: micDefault
        SwitchRow(
            micOn, { on -> s.editSettings { copy(microphone = on.takeIf { it != micDefault }) } },
            stringResource(R.string.app_settings_microphone),
            stringResource(R.string.app_settings_microphone_hint),
            enabled = audio,
            onReset = if (micSet != null && micSet != micDefault) ({ s.editSettings { copy(microphone = null) } }) else null,
        )
        fun setMicAlways(on: Boolean) = s.editSettings { copy(alwaysAllowMicrophone = on) }
        SwitchRow(
            s.settings.alwaysAllowMicrophone && MicStreamer.hasPermission(context),
            { on ->
                micRefused = false
                if (!on || MicStreamer.hasPermission(context)) setMicAlways(on) else s.env.onRequestMicrophone()
            },
            stringResource(R.string.app_settings_always_allow_microphone),
            stringResource(if (micRefused) R.string.app_settings_microphone_android_denied else R.string.app_settings_always_allow_microphone_hint),
            enabled = audio && micOn,
        )

        // How the camera and the screen reach the app, for either.
        val cameraOn = s.settings.cameraOn && s.env.hasCamera
        val videoOn = cameraOn || s.settings.screenOn
        val videoMode = s.settings.videoMode
        val videoNames = mapOf(
            VideoMode.AUTOMATIC to stringResource(R.string.app_settings_video_automatic),
            VideoMode.DEVICE to stringResource(R.string.app_settings_video_device),
            VideoMode.PORTAL to stringResource(R.string.app_settings_video_portal),
        )
        // What Automatic picks for this app, or what the chosen mode is for.
        val videoDetail = when (videoMode) {
            VideoMode.AUTOMATIC -> when (s.settings.videoFor(app.takesVideoDevices, app.mayUseCamera)) {
                VideoMode.DEVICE -> R.string.app_settings_video_automatic_device
                VideoMode.PORTAL -> R.string.app_settings_video_automatic_portal
                else -> R.string.app_settings_video_automatic_none
            }
            VideoMode.DEVICE -> R.string.app_settings_video_device_hint
            VideoMode.PORTAL -> R.string.app_settings_video_portal_hint
        }
        DropdownRow(
            selected = videoMode,
            options = VideoMode.entries,
            onSelect = { v -> s.editSettings { copy(videoModeChoice = v.takeIf { it != VideoMode.AUTOMATIC }) } },
            label = { videoNames.getValue(it) },
            title = stringResource(R.string.app_settings_video),
            hint = if (!videoOn) stringResource(R.string.app_settings_video_off)
            else stringResource(R.string.app_settings_video_hint) + stringResource(videoDetail),
            enabled = videoOn,
            onReset = if (s.settings.videoModeChoice != null) ({ s.editSettings { copy(videoModeChoice = null) } }) else null,
            resettable = true,
        )
        // Off by default when the security level doesn't grant asked permissions.
        val cameraDefault = defaults.permissionsFromMetadata
        SwitchRow(
            cameraOn, { on -> s.editSettings { copy(camera = on.takeIf { it != cameraDefault }) } },
            stringResource(R.string.app_settings_camera),
            stringResource(if (s.env.hasCamera) R.string.app_settings_camera_hint else R.string.app_settings_camera_none),
            enabled = s.env.hasCamera,
            onReset = if (s.settings.camera != null) ({ s.editSettings { copy(camera = null) } }) else null,
        )
        fun setCameraAlways(on: Boolean) = s.editSettings { copy(alwaysAllowCamera = on) }
        SwitchRow(
            s.settings.alwaysAllowCamera && AndroidCameras.hasPermission(context),
            { on ->
                cameraRefused = false
                if (!on || AndroidCameras.hasPermission(context)) setCameraAlways(on) else s.env.onRequestCamera()
            },
            stringResource(R.string.app_settings_always_allow_camera),
            stringResource(if (cameraRefused) R.string.app_settings_camera_android_denied else R.string.app_settings_always_allow_camera_hint),
            enabled = cameraOn,
        )
        // Off by default at every level, and only while the app runs hidden too.
        SwitchRow(
            s.settings.screenOn, { on -> s.editSettings { copy(screen = on) } },
            stringResource(R.string.app_settings_screen),
            stringResource(if (s.settings.continueWhileHidden) R.string.app_settings_screen_hint else R.string.app_settings_screen_needs_hidden),
            enabled = s.settings.continueWhileHidden,
            onReset = if (s.settings.screen) ({ s.editSettings { copy(screen = false) } }) else null,
        )
        // Android's answer, which may come to a window rebuilt by a rotation meanwhile.
        val answer = s.env.permissionAnswer
        LaunchedEffect(answer) {
            if (answer != null) {
                when (answer.ask) {
                    PermissionAsk.MICROPHONE -> if (answer.granted) setMicAlways(true) else micRefused = true
                    PermissionAsk.CAMERA -> if (answer.granted) setCameraAlways(true) else cameraRefused = true
                }
                s.env.onPermissionHandled()
            }
        }
        SwitchRow(
            s.settings.sendsNotifications, { v -> s.editSettings { copy(notifications = v.takeIf { it != defaults.notifications }) } },
            stringResource(R.string.app_settings_notifications),
            stringResource(R.string.app_settings_notifications_hint),
            onReset = if (s.settings.notifications != null) ({ s.editSettings { copy(notifications = null) } }) else null,
        )
        SwitchRow(
            s.settings.sharesClipboard, { v -> s.editSettings { copy(clipboard = v.takeIf { it != defaults.clipboard }) } },
            stringResource(R.string.app_settings_clipboard),
            stringResource(R.string.app_settings_clipboard_hint),
            onReset = if (s.settings.clipboard != null) ({ s.editSettings { copy(clipboard = null) } }) else null,
        )
        if (s.env.webEngine == WebEngine.GECKO) {
            SwitchRow(
                s.settings.withoutBrowserSandbox, { v -> s.editSettings { copy(withoutBrowserSandbox = v) } },
                stringResource(R.string.app_settings_browser_sandbox),
                stringResource(R.string.app_settings_browser_sandbox_hint),
                onReset = if (!s.settings.withoutBrowserSandbox) ({ s.editSettings { copy(withoutBrowserSandbox = true) } }) else null,
            )
        }
        // Any app, whether or not it asks for all devices; off by default.
        SwitchRow(
            s.settings.wholeDev, { v -> s.editSettings { copy(wholeDev = v) } },
            stringResource(R.string.app_settings_whole_dev), stringResource(R.string.app_settings_whole_dev_hint),
            developer = true,
            onReset = if (s.settings.wholeDev) ({ s.editSettings { copy(wholeDev = false) } }) else null,
        )
    }
}

/**
 * The developer overrides of what Flatdroid sets for every app: the system call filter (the
 * security level's choice), the camera's frame rate and size and the screen's size (Flatdroid's Audio and video settings).
 * Each shows the value in effect; the arrow beside an override removes it.
 */
@Composable
fun AppOverridesPage(s: AppPageState) = SettingsPageColumn(R.string.app_page_overrides) {
    val defaults = s.settings.defaults

    SettingsCard {
        SwitchRow(
            s.settings.blocksExtraSyscalls, { v -> s.editSettings { copy(blockExtraSyscalls = v.takeIf { it != defaults.blockExtraSyscalls }) } },
            stringResource(R.string.app_settings_extra_syscalls),
            stringResource(R.string.app_settings_extra_syscalls_hint),
            developer = true,
            onReset = if (s.settings.blockExtraSyscalls != null) ({ s.editSettings { copy(blockExtraSyscalls = null) } }) else null,
        )
        // The camera's settings need the app's camera and one on the phone.
        val cameraOn = s.settings.cameraOn
        val cameraEnabled = cameraOn && s.env.hasCamera
        CameraRows(
            rate = s.settings.cameraFrameRate,
            resolution = s.settings.cameraResolution,
            resolutions = s.env.cameraResolutions,
            enabled = cameraEnabled,
            rateHint = stringResource(if (cameraOn) R.string.app_settings_camera_frame_rate_hint else R.string.app_overrides_camera_off),
            resolutionHint = stringResource(if (cameraOn) R.string.app_settings_camera_resolution_hint else R.string.app_overrides_camera_off),
            onRate = { rate, size ->
                s.editSettings {
                    copy(
                        cameraFrameRateOverride = rate.takeIf { it != defaults.cameraFrameRate },
                        cameraResolutionOverride = size.takeIf { it != defaults.cameraResolution },
                    )
                }
            },
            onResolution = { v -> s.editSettings { copy(cameraResolutionOverride = v.takeIf { it != defaults.cameraResolution }) } },
            developer = true,
            onResetRate = if (s.settings.cameraFrameRateOverride != null) ({ s.editSettings { copy(cameraFrameRateOverride = null) } }) else null,
            onResetResolution = if (s.settings.cameraResolutionOverride != null) ({ s.editSettings { copy(cameraResolutionOverride = null) } }) else null,
            resettable = true,
        )
        ScreenScaleRow(
            scale = s.settings.screenScale,
            hint = stringResource(if (s.settings.screenOn) R.string.app_settings_screen_resolution_hint else R.string.app_overrides_screen_off),
            onSelect = { v -> s.editSettings { copy(screenScaleOverride = v.takeIf { it != defaults.screenScale }) } },
            enabled = s.settings.screenOn,
            developer = true,
            onReset = if (s.settings.screenScaleOverride != null) ({ s.editSettings { copy(screenScaleOverride = null) } }) else null,
            resettable = true,
        )
    }
}

/**
 * What the app takes: the size bar, then its app home (copy files in and out, import, export,
 * open in Android's Files app), its app data (import, export) and its cache (clear); resetting
 * the home or the data is in the danger group at the end. These take effect at once.
 */
@Composable
fun AppStoragePage(s: AppPageState) = SettingsPageColumn(R.string.app_page_storage) {
    val env = s.env
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    confirm?.let { key ->
        StorageConfirmDialog(
            key, { s.app.name }, null, null,
            confirmed = StorageConfirmed(onAppAction = { _, action -> env.onStorage(action) }, onGlobal = {}),
            onDismiss = { confirm = null },
        )
    }
    val storage = env.storage
    val context = LocalContext.current
    val measuring = stringResource(R.string.app_settings_measuring)
    val measuringSize = stringResource(R.string.storage_measuring_size)
    // The last measured size stays shown while a new measurement runs.
    fun size(bytes: Long?) = bytes?.let { Formatter.formatShortFileSize(context, it) }
        ?.let { if (storage?.measuring == true) measuringSize.format(it) else it } ?: measuring
    val colors = storageColors()
    val hasHome = (storage?.privateHome ?: 0L) > 0L
    val hasData = (storage?.settings ?: 0L) > 0L
    val canChange = env.canChangeFiles

    SettingsCard {
        Text(stringResource(R.string.app_settings_app_storage, size(storage?.total)), style = MaterialTheme.typography.titleMedium)
        StorageBar(
            listOf(
                StorageSegment(R.string.storage_part_apps, storage?.app, colors[1]),
                StorageSegment(R.string.storage_part_app_data, storage?.settings, colors[2]),
                StorageSegment(R.string.storage_part_home, storage?.privateHome, colors[3]),
                StorageSegment(R.string.storage_part_cache, storage?.cache, colors[4]),
            ),
        )
        Column {
            StorageRow(stringResource(R.string.storage_part_home), size(storage?.privateHome)) {
                IconAction(Icons.Filled.FolderOpen, R.string.storage_open_in_files, { env.onOpenHome() }, enabled = hasHome)
                IconAction(Icons.Filled.UploadFile, R.string.storage_import, { confirm = StorageConfirm.app(s.app.id, StorageAction.IMPORT_HOME) }, enabled = canChange)
                IconAction(Icons.Filled.SaveAlt, R.string.storage_export, { env.onStorage(StorageAction.EXPORT_HOME) }, enabled = hasHome)
            }
            StorageRow(stringResource(R.string.storage_part_app_data), size(storage?.settings)) {
                IconAction(Icons.Filled.UploadFile, R.string.storage_import, { confirm = StorageConfirm.app(s.app.id, StorageAction.IMPORT_SETTINGS) }, enabled = canChange)
                IconAction(Icons.Filled.SaveAlt, R.string.storage_export, { env.onStorage(StorageAction.EXPORT_SETTINGS) }, enabled = hasData)
            }
            StorageRow(stringResource(R.string.storage_part_cache), size(storage?.cache)) {
                IconAction(Icons.Filled.DeleteSweep, R.string.app_settings_clear_cache, { env.onStorage(StorageAction.CLEAR_CACHE) }, enabled = canChange && (storage?.cache ?: 0L) > 0L)
            }
        }
    }

    ZipCard(s, R.string.storage_home_files, R.string.app_settings_app_home_hint, StorageAction.COPY_INTO_HOME, StorageAction.DOWNLOAD_FROM_HOME, hasHome)

    SettingsCard(title = stringResource(R.string.settings_section_danger), danger = true) {
        OutlinedButton(onClick = { confirm = StorageConfirm.app(s.app.id, StorageAction.RESET_HOME) }, enabled = canChange && hasHome) {
            Text(stringResource(R.string.storage_reset_home), color = MaterialTheme.colorScheme.error)
        }
        OutlinedButton(onClick = { confirm = StorageConfirm.app(s.app.id, StorageAction.RESET_SETTINGS) }, enabled = canChange && hasData) {
            Text(stringResource(R.string.storage_reset_app_data), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun SizeField(value: String, label: String, isError: Boolean, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter(Char::isDigit).take(4)) },
        label = { Text(label) },
        isError = isError,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier,
    )
}

@Composable
internal fun UninstallDialog(
    name: String,
    onConfirm: (deleteData: Boolean, keepRuntimes: Boolean) -> Unit,
    onDismiss: () -> Unit,
    /** A Flatpak's runtimes may stay; an Alpine program's package removes only what nothing else needs. */
    runtimes: Boolean = true,
) {
    var deleteData by rememberSaveable { mutableStateOf(false) }
    var keepRuntimes by rememberSaveable { mutableStateOf(false) }
    ConfirmDialog(
        title = stringResource(R.string.uninstall_title, name),
        text = stringResource(if (runtimes) R.string.uninstall_text else R.string.uninstall_alpine_text),
        confirm = stringResource(R.string.uninstall_confirm),
        onConfirm = { onConfirm(deleteData, keepRuntimes) },
        onDismiss = onDismiss,
    ) {
        CheckboxRow(deleteData, { deleteData = it }, stringResource(R.string.uninstall_delete_data))
        if (runtimes) CheckboxRow(keepRuntimes, { keepRuntimes = it }, stringResource(R.string.uninstall_keep_runtimes))
    }
}
