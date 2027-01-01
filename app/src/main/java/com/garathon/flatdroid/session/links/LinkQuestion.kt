package com.garathon.flatdroid.session.links

import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What an app asked to open, for the bar at the bottom of the viewer: nothing opens until the user
 * taps Open there, and the bar goes by itself after a while. A newer one takes an older one's place.
 */
object LinkQuestion {
    /** [target] opens it. [title] is what counts (a link's host, a file's name), [address] the whole link; null for a file or folder. */
    class Link(val target: Intent, val title: String, val address: String?)

    private val link = MutableStateFlow<Link?>(null)
    val asked: StateFlow<Link?> = link.asStateFlow()

    /** The viewer is on screen, so its bar can ask. What was asked goes with it. */
    @Volatile var canAsk = false
        set(value) {
            field = value
            if (!value) link.value = null
        }

    /** False without a viewer to ask in. */
    fun ask(target: Intent): Boolean {
        val uri = target.data
        if (!canAsk || uri == null) return false
        link.value = if (uri.scheme == "content") Link(target, documentName(uri), null) else Link(target, uri.host?.ifEmpty { null } ?: uri.toString(), uri.toString())
        return true
    }

    /** [of] is answered, or its time is up. */
    fun done(of: Link) {
        link.compareAndSet(of, null)
    }

    /** `…/document/primary:Documents/Flatdroid` is Flatdroid, `…/3/report.pdf` is report.pdf. */
    private fun documentName(uri: Uri): String =
        uri.lastPathSegment.orEmpty().trimEnd('/').substringAfterLast('/').substringAfterLast(':')
}
