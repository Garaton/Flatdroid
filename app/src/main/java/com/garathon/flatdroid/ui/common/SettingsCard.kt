package com.garathon.flatdroid.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.garathon.flatdroid.ui.theme.Spacing

/**
 * A group of settings: [content] in an outlined card, with an optional [title] on top. [danger] colors the
 * title and the outline as a warning; [developer] puts the developer wrench before the title, for a
 * card that is a developer setting as a whole. Every settings page is built from these.
 */
@Composable
fun SettingsCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    danger: Boolean = false,
    developer: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (developer && !LocalDeveloperOptions.current) return
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
        color = Color.Transparent,
        border = BorderStroke(1.dp, if (danger) colors.error.copy(alpha = 0.6f) else colors.outlineVariant),
    ) {
        Column(Modifier.padding(Spacing.card), verticalArrangement = Arrangement.spacedBy(Spacing.row)) {
            title?.let {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (developer) DeveloperMark()
                    Text(it, style = sectionTitleStyle(), color = if (danger) colors.error else colors.primary)
                }
            }
            content()
        }
    }
}
