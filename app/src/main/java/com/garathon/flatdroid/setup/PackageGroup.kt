package com.garathon.flatdroid.setup

import androidx.annotation.StringRes
import com.garathon.flatdroid.R
import java.io.File

/**
 * Alpine packages that setup leaves out, added the first time an app needs them (the user is asked
 * at that launch). A group counts as added when its [files] are in the rootfs, so an Alpine that
 * already has them needs nothing; from then on Alpine's updates keep it ([AlpineSetup.updateList]).
 */
enum class PackageGroup(
    private val packages: List<String>,
    val files: List<String>,
    private val downloadMb: Int,
    /** The question before it is added ([com.garathon.flatdroid.ui.dialogs.PackagesDialog]): its title and text (the app's name, the download in MB). */
    @StringRes val questionTitle: Int,
    @StringRes val questionText: Int,
    /** The status while it is added. */
    @StringRes val adding: Int,
) {
    /**
     * Xvnc and Openbox, for an app that only takes X11 (or is set to Force X11): 32 packages, 54 MiB
     * installed. Mesa's DRI driver links (136 KiB, beside the `libgallium` setup has) are for Xvnc's
     * GLX, offered when the session draws through GL ([com.garathon.flatdroid.launcher.LaunchPlan.glx]).
     * They are among [files]: an Alpine that has Xvnc from before (from an older setup, without the
     * group's virtual package) is asked for the group at its next X11 launch, which adds only them.
     */
    X11(
        listOf("tigervnc", "openbox", "mesa-dri-gallium"), listOf("usr/bin/Xvnc", "usr/bin/openbox", "usr/lib/dri/swrast_dri.so"), downloadMb = 14,
        R.string.packages_x11_title, R.string.packages_x11_text, R.string.packages_adding_x11,
    ),

    /**
     * foot, the terminal of an app whose desktop file says `Terminal=true`. Its font is Android's
     * monospace one ([ANDROID_MONOSPACE], with Android's other fonts as fallbacks); a device without
     * it gets DejaVu.
     */
    TERMINAL(
        listOf("foot"), listOf("usr/bin/foot"), downloadMb = 1,
        R.string.packages_terminal_title, R.string.packages_terminal_text, R.string.packages_adding_terminal,
    ),

    /**
     * wayvnc, a Wayland session's VNC server: for a VNC viewer outside Flatdroid, or with the
     * developer setting that puts Wayland sessions back on it (Flatdroid's viewer takes labwc's
     * frames itself). 51 packages on top of setup's (neatvnc brings ffmpeg's libraries), about 62
     * MiB installed. An Alpine set up before it was left out of setup has it: [addedIn], no question.
     */
    VNC(
        listOf("wayvnc"), listOf("usr/bin/wayvnc"), downloadMb = 25,
        R.string.packages_vnc_title, R.string.packages_vnc_text, R.string.packages_adding_vnc,
    );

    /** The packages to add, on a device that has [androidMonospace] or not. */
    fun packages(androidMonospace: Boolean): List<String> =
        if (this == TERMINAL && !androidMonospace) packages + DEJAVU else packages

    /** About how much [packages] download beyond setup's, in MB (Alpine 3.24's index, either architecture). */
    fun downloadMb(androidMonospace: Boolean): Int = if (this == TERMINAL && !androidMonospace) DEJAVU_DOWNLOAD_MB else downloadMb

    /**
     * apk's virtual package that holds the group in Alpine's world, so its packages are Flatdroid's
     * and a package the user adds by name (one of these too) stays the user's: listed as a program,
     * and removable, apk keeping it while the group needs it.
     */
    val virtualName: String get() = ".flatdroid-${name.lowercase()}"

    /** apk's arguments that add the group under [virtualName]. */
    fun addArgs(androidMonospace: Boolean): List<String> = listOf("add", "--virtual", virtualName) + packages(androidMonospace)

    /** Whether the group is in the Alpine at [rootfs]. */
    fun addedIn(rootfs: File): Boolean = files.all { File(rootfs, it).isFile }

    companion object {
        /** Android's monospace font, which foot uses where the device has it. */
        val ANDROID_MONOSPACE = File("/system/fonts/DroidSansMono.ttf")
        /** foot's font where Android has no [ANDROID_MONOSPACE]. */
        const val DEJAVU = "font-dejavu"
        /** The terminal's download with [DEJAVU]. */
        private const val DEJAVU_DOWNLOAD_MB = 7

        /**
         * The groups a session needs: X11 unless it is Wayland, the terminal for a terminal app, and
         * wayvnc for a Wayland session that goes through it ([wayvnc]: an external viewer, or the
         * developer setting).
         */
        fun needed(waylandSession: Boolean, terminal: Boolean, wayvnc: Boolean = false): List<PackageGroup> =
            listOfNotNull(X11.takeIf { !waylandSession }, VNC.takeIf { waylandSession && wayvnc }, TERMINAL.takeIf { terminal })
    }
}
