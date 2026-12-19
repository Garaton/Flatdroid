package com.garathon.flatdroid.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.garathon.flatdroid.ui.theme.DialogMotion

/**
 * Material 3's alert dialog, laid out as it is, that fits a short screen: the text scrolls when it
 * doesn't fit (the title and buttons stay), and in landscape the dialog takes more of the width
 * than Android's narrow default, so the text needs fewer lines. [scrollText] off for a text
 * that scrolls itself (it then gets the height left over).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlatdroidAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    scrollText: Boolean = true,
    properties: DialogProperties = DialogProperties(),
) {
    val configuration = LocalConfiguration.current
    val landscape = configuration.screenWidthDp > configuration.screenHeightDp
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = properties.dismissOnBackPress,
            dismissOnClickOutside = properties.dismissOnClickOutside,
            securePolicy = properties.securePolicy,
            usePlatformDefaultWidth = !landscape,
            decorFitsSystemWindows = properties.decorFitsSystemWindows,
        ),
    ) {
        DialogMotion()
        Surface(
            modifier = modifier.then(
                if (landscape) Modifier.fillMaxWidth(LANDSCAPE_WIDTH).widthIn(max = LANDSCAPE_MAX_WIDTH)
                else Modifier.sizeIn(minWidth = MIN_WIDTH, maxWidth = MAX_WIDTH),
            ),
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
            tonalElevation = AlertDialogDefaults.TonalElevation,
        ) {
            Column(Modifier.padding(PADDING)) {
                title?.let {
                    CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.titleContentColor) {
                        ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                            Box(Modifier.padding(bottom = 16.dp)) { it() }
                        }
                    }
                }
                text?.let {
                    CompositionLocalProvider(LocalContentColor provides AlertDialogDefaults.textContentColor) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                            // The text gives way first: what doesn't fit scrolls.
                            Box(
                                Modifier.weight(1f, fill = false).padding(bottom = 24.dp)
                                    .then(if (scrollText) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                            ) { it() }
                        }
                    }
                }
                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
                    ProvideTextStyle(MaterialTheme.typography.labelLarge) {
                        FlowRow(
                            modifier = Modifier.align(Alignment.End),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            dismissButton?.invoke()
                            confirmButton()
                        }
                    }
                }
            }
        }
    }
}

private val PADDING = 24.dp
private val MIN_WIDTH = 280.dp
private val MAX_WIDTH = 560.dp
private const val LANDSCAPE_WIDTH = 0.6f
private val LANDSCAPE_MAX_WIDTH = 720.dp
