package com.garathon.flatdroid.ui.common

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints

/**
 * A list screen's header: [lead] (an icon or Back), [title] and [actions] in a row with [search]
 * under it, or held sideways ([landscape]) one row of [lead], [search] and [actions] with no title.
 * One layout places both, so turning the phone only moves the search field: in a layout of its
 * own for each orientation it would be a new field, without the focus or the keyboard.
 * [rowPadding] is around the row; [search] brings its own padding.
 */
@Composable
fun SearchHeader(
    landscape: Boolean,
    rowPadding: PaddingValues,
    lead: @Composable () -> Unit,
    title: @Composable () -> Unit,
    actions: @Composable () -> Unit,
    search: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val direction = LocalLayoutDirection.current
    Layout(listOf(lead, title, actions, search), modifier) { (leadSlot, titleSlot, actionsSlot, searchSlot), constraints ->
        val width = constraints.maxWidth
        val start = rowPadding.calculateStartPadding(direction).roundToPx()
        val end = rowPadding.calculateEndPadding(direction).roundToPx()
        val top = rowPadding.calculateTopPadding().roundToPx()
        val bottom = rowPadding.calculateBottomPadding().roundToPx()
        val loose = Constraints(maxWidth = width)
        val leadPlaced = leadSlot.firstOrNull()?.measure(loose)
        val actionsPlaced = actionsSlot.firstOrNull()?.measure(loose)
        // What the row leaves between the lead and the actions: the search's in landscape, the title's otherwise.
        val middle = (width - start - end - (leadPlaced?.width ?: 0) - (actionsPlaced?.width ?: 0)).coerceAtLeast(0)
        val middlePlaced: Placeable?
        val searchPlaced: Placeable?
        if (landscape) {
            middlePlaced = searchSlot.firstOrNull()?.measure(Constraints.fixedWidth(middle))
            searchPlaced = null
        } else {
            middlePlaced = titleSlot.firstOrNull()?.measure(Constraints(maxWidth = middle))
            searchPlaced = searchSlot.firstOrNull()?.measure(Constraints.fixedWidth(width))
        }
        val rowHeight = maxOf(leadPlaced?.height ?: 0, middlePlaced?.height ?: 0, actionsPlaced?.height ?: 0)
        val height = top + rowHeight + bottom + (searchPlaced?.height ?: 0)
        layout(width, height) {
            fun Placeable.centred(x: Int) = placeRelative(x, top + (rowHeight - this.height) / 2)
            var x = start
            leadPlaced?.let { it.centred(x); x += it.width }
            middlePlaced?.centred(x)
            actionsPlaced?.let { it.centred(width - end - it.width) }
            searchPlaced?.placeRelative(0, top + rowHeight + bottom)
        }
    }
}
