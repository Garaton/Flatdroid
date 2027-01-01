package com.garathon.flatdroid.viewer

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Window
import kotlin.math.roundToInt

/**
 * The phone display's refresh rates, for the frame rate setting
 * ([com.garathon.flatdroid.settings.UserSettings.chosenFrameRate]): the rates it offers, and the
 * display mode the viewer asks for when a session sends more frames than the display shows now.
 * Android otherwise picks the refresh itself, often 60 on a faster display. From Android 11 the
 * viewer's frames also ask for the frame rate (NativeFrames), which lasts past this.
 */
object DisplayRefresh {
    /** Offered on every display (up to its fastest refresh), below the display's own faster ones. */
    val BASE_RATES = listOf(15, 30, 60)

    /** A display mode: its size and refresh (per second). */
    data class Mode(val id: Int, val width: Int, val height: Int, val refresh: Float)

    /**
     * The frame rates offered: [BASE_RATES] up to the display's fastest of [refreshRates] (60 when
     * unknown), its faster ones and its fastest, and [selected].
     */
    fun frameRates(refreshRates: List<Int>, selected: Int): List<Int> {
        val fastest = refreshRates.maxOrNull() ?: 60
        return (BASE_RATES.filter { it <= fastest } + refreshRates.filter { it > BASE_RATES.last() } + fastest + selected).distinct().sorted()
    }

    /**
     * The mode to ask for to show [rate] frames a second: of [modes] the size of [current], the
     * slowest that refreshes at least that fast, else the fastest. Null when [current] is fast
     * enough or no mode is faster.
     */
    fun modeFor(modes: List<Mode>, current: Mode, rate: Int): Int? {
        if (current.refresh.roundToInt() >= rate) return null
        val sameSize = modes.filter { it.width == current.width && it.height == current.height && it.refresh > current.refresh }
        val mode = sameSize.filter { it.refresh.roundToInt() >= rate }.minByOrNull { it.refresh } ?: sameSize.maxByOrNull { it.refresh }
        return mode?.id
    }

    /** The default display's refresh rates (rounded, each once). */
    fun refreshRates(context: Context): List<Int> =
        modes(display(context)).map { it.refresh.roundToInt() }.distinct().sorted()

    /** The default display's fastest refresh (60 when unknown). */
    fun fastest(context: Context): Int = refreshRates(context).maxOrNull() ?: 60

    /**
     * Asks Android to run the display at [rate] frames a second or faster while [window] shows,
     * when it refreshes slower now (verify on a 90 or 120 Hz display).
     */
    fun ask(window: Window, context: Context, rate: Int) {
        val display = display(context) ?: return
        val current = display.mode.let { Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
        val id = modeFor(modes(display), current, rate) ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = id }
    }

    private fun display(context: Context): Display? =
        context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)

    private fun modes(display: Display?): List<Mode> =
        display?.supportedModes.orEmpty().map { Mode(it.modeId, it.physicalWidth, it.physicalHeight, it.refreshRate) }
}
