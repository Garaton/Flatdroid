package com.garathon.flatdroid.flatpak

import com.garathon.flatdroid.proot.DevNodes

/** A Flatpak ref without its kind: `name/arch/branch`, e.g. `org.gnome.Platform/aarch64/50`. */
data class FlatpakRef(val name: String, val arch: String, val branch: String) {
    override fun toString() = "$name/$arch/$branch"

    companion object {
        /** Parses `name/arch/branch`, with or without a leading `app/` or `runtime/`. */
        fun parse(text: String): FlatpakRef? {
            val parts = text.trim().removePrefix("app/").removePrefix("runtime/").split('/')
            if (parts.size != 3 || parts.any { it.isEmpty() || it == "." || it == ".." }) return null
            return FlatpakRef(parts[0], parts[1], parts[2])
        }
    }
}

/**
 * An `[Extension <name>]` group: where installed extensions named [name] (or, with
 * [subdirectories], `<name>.<suffix>`) are mounted, relative to /usr for a runtime's extension
 * points and /app for an app's.
 */
data class ExtensionPoint(
    val name: String,
    val directory: String,
    /** Acceptable branches, most preferred first; empty means the parent's branch. */
    val versions: List<String>,
    val subdirectories: Boolean,
    /** Added to LD_LIBRARY_PATH, relative to the mounted extension. */
    val addLdPath: String?,
    /**
     * `merge-dirs`: folders of each mounted extension whose entries are also linked into one
     * folder of that name beside the extensions (plugins found in one place), relative paths.
     */
    val mergeDirs: List<String> = emptyList(),
)

/** The `[Context]` permissions an app asks for: the defaults of its per-app permissions, where the user lets them be. */
data class FlatpakContext(
    val shared: List<String> = emptyList(),
    val sockets: List<String> = emptyList(),
    val devices: List<String> = emptyList(),
    val features: List<String> = emptyList(),
    val filesystems: List<String> = emptyList(),
    val persistent: List<String> = emptyList(),
    /**
     * A program made for an ordinary Linux system (an Alpine program), which opens `/dev/video*`
     * itself: Automatic video gives it the device ([com.garathon.flatdroid.settings.AppSettings.videoFor]).
     * Set by Flatdroid only, never read from a metadata file.
     */
    val readsVideoDevices: Boolean = false,
) {
    /** Asks for Wayland: such an app gets a Wayland session, unless it also takes X11 and is set to Force X11. */
    val wayland: Boolean
        get() = "wayland" in sockets

    /**
     * The app may use a camera. Metadata can't say it: the camera portal needs no declaration, so
     * this is a hint, from what such an app asks for: the `Camera` folders of the pictures and videos
     * directories that camera apps save to. (The PipeWire socket isn't one: apps that open
     * `/dev/video*` themselves ask for it too.)
     */
    val mayUseCamera: Boolean
        get() = filesystems.any { it.substringBefore(':').trimEnd('/') in CAMERA_PATHS }
    /** Asks for X11 (`x11` or `fallback-x11`). */
    val x11: Boolean
        get() = "x11" in sockets || "fallback-x11" in sockets

    /** Asks for both Wayland and X11, so X11 can be forced. */
    val waylandAndX11: Boolean
        get() = wayland && x11
}

/** The `filesystems=` names that hint at a camera: the folders camera apps save to. */
private val CAMERA_PATHS = setOf("xdg-pictures/Camera", "xdg-videos/Camera")

/** The metadata file of an installed app or runtime. */
class FlatpakMetadata(
    private val keyfile: Keyfile,
    /** [FlatpakContext.readsVideoDevices]: Flatdroid's own knowledge of the program, not the file's. */
    private val readsVideoDevices: Boolean = false,
) {
    /** The app or runtime ID. */
    val name: String? get() = keyfile.string(APPLICATION, "name") ?: keyfile.string(RUNTIME, "name")

    /** The runtime an app runs on. */
    val runtime: FlatpakRef? get() = keyfile.string(APPLICATION, "runtime")?.let(FlatpakRef::parse)

    /**
     * The runtime `apply_extra` runs with: the app's or extension's `runtime`, else for an
     * extension the runtime it extends (`[ExtensionOf] ref`); null for `[Extra Data] NoRuntime=true`.
     */
    val extraDataRuntime: FlatpakRef?
        get() = if (keyfile.boolean(EXTRA_DATA, "NoRuntime") == true) null
        else (keyfile.string(APPLICATION, "runtime") ?: keyfile.string(RUNTIME, "runtime") ?: keyfile.string(EXTENSION_OF, "ref"))
            ?.let(FlatpakRef::parse)

    /** The command in /app/bin the app starts with. */
    val command: String? get() = keyfile.string(APPLICATION, "command")

    /** `[Environment]`, unescaped, in file order. */
    val environment: Map<String, String>
        get() = keyfile.group(ENVIRONMENT).keys.associateWith { keyfile.string(ENVIRONMENT, it)!! }

    val context: FlatpakContext
        get() = FlatpakContext(
            shared = keyfile.list(CONTEXT, "shared"),
            sockets = keyfile.list(CONTEXT, "sockets"),
            devices = keyfile.list(CONTEXT, "devices"),
            features = keyfile.list(CONTEXT, "features"),
            filesystems = keyfile.list(CONTEXT, "filesystems"),
            persistent = keyfile.list(CONTEXT, "persistent"),
            readsVideoDevices = readsVideoDevices,
        )

    /** `[Session Bus Policy]`: bus names (a `.*` suffix for the name and those below it) to `see`, `talk`, `own` or `none`. */
    val sessionBusPolicy: Map<String, String>
        get() = keyfile.group(SESSION_BUS_POLICY).keys.associateWith { keyfile.string(SESSION_BUS_POLICY, it)!!.trim() }

    val extensionPoints: List<ExtensionPoint>
        get() = keyfile.groupNames.filter { it.startsWith(EXTENSION) }.mapNotNull { group ->
            val directory = keyfile.string(group, "directory")?.trim('/') ?: return@mapNotNull null
            if (directory.isEmpty() || directory.split('/').any { it == ".." }) return@mapNotNull null
            ExtensionPoint(
                name = group.removePrefix(EXTENSION).trim(),
                directory = directory,
                versions = keyfile.list(group, "versions").ifEmpty { listOfNotNull(keyfile.string(group, "version")) },
                subdirectories = keyfile.boolean(group, "subdirectories") ?: false,
                addLdPath = keyfile.string(group, "add-ld-path")?.trim('/')?.takeIf { it.isNotEmpty() },
                mergeDirs = keyfile.list(group, "merge-dirs").map { it.trim('/') }
                    .filter { dir -> dir.isNotEmpty() && dir.split('/').none { it.isEmpty() || it == "." || it == ".." } }.distinct(),
            )
        }

    companion object {
        private const val APPLICATION = "Application"
        private const val RUNTIME = "Runtime"
        private const val ENVIRONMENT = "Environment"
        private const val CONTEXT = "Context"
        private const val EXTRA_DATA = "Extra Data"
        private const val EXTENSION_OF = "ExtensionOf"
        private const val SESSION_BUS_POLICY = "Session Bus Policy"
        private const val EXTENSION = "Extension "

        fun parse(text: String) = FlatpakMetadata(Keyfile.parse(text))
    }
}
