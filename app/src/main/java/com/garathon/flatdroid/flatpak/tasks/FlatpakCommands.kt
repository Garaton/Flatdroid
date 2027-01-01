package com.garathon.flatdroid.flatpak.tasks

import com.garathon.flatdroid.flatpak.FlatpakInstallation
import com.garathon.flatdroid.flatpak.FlatpakRef
import com.garathon.flatdroid.flatpak.InstalledApps

/** Flatpak commands run in Alpine, all on the user installation (/root/.local/share/flatpak). */
object FlatpakCommands {
    const val FLATPAK = "/usr/bin/flatpak"
    const val FLATHUB_REPO = "https://dl.flathub.org/repo/flathub.flatpakrepo"

    /** Flathub's signing key as remote-add stores it, relative to the rootfs. */
    const val FLATHUB_KEY = "root/.local/share/flatpak/repo/flathub.trustedkeys.gpg"

    val addFlathub = listOf(FLATPAK, "--user", "remote-add", "--if-not-exists", "flathub", FLATHUB_REPO)
    /** The names of the remotes, one per line. */
    val listRemotes = listOf(FLATPAK, "--user", "remotes", "--columns=name")
    val deleteFlathub = listOf(FLATPAK, "--user", "remote-delete", "--force", "flathub")

    fun setLanguages(languages: String) = listOf(FLATPAK, "--user", "config", "--set", "languages", languages)

    /**
     * Vendor GPU runtimes Flatpak would add next to an app's runtime: drivers for host GPUs
     * (NVIDIA's GL) and hardware video decoding (VAAPI). Flatdroid renders in software, so they
     * are masked unless a developer setting allows them. Not `GL.default`: that is Mesa, which
     * does the software OpenGL.
     */
    val GPU_RUNTIME_PATTERNS = listOf(
        "org.freedesktop.Platform.GL.nvidia*",
        "org.freedesktop.Platform.GL32.nvidia*",
        "org.freedesktop.Platform.VAAPI.*",
    )

    /** Keeps refs matching [pattern] from being installed or updated (repeating it is harmless). */
    fun mask(pattern: String) = listOf(FLATPAK, "--user", "mask", pattern)
    /** Fails when no such mask exists. */
    fun unmask(pattern: String) = listOf(FLATPAK, "--user", "mask", "--remove", pattern)

    /**
     * Uninstalls installed runtimes whose ID matches one of [patterns] (shell globs, as for
     * [mask]). Masking only stops new installs and updates, and removing unused runtimes keeps
     * these, since they count as extensions of the runtime they belong to.
     */
    fun uninstallMatching(patterns: List<String>) = listOf(
        "/bin/sh", "-c",
        """
        refs=$($FLATPAK --user list --runtime --columns=ref) || exit 1
        for ref in ${'$'}refs; do
            for pattern in "${'$'}@"; do
                case "${'$'}{ref%%/*}" in
                    ${'$'}pattern) $FLATPAK --user uninstall -y --noninteractive "${'$'}ref" || exit 1; break ;;
                esac
            done
        done
        """.trimIndent(),
        "sh",
    ) + patterns

    // Each ID must pass InstalledApps.isFlatpakId, so it can't be read as an option.
    fun install(ids: List<String>) = listOf(FLATPAK, "--user", "install", "-y", "flathub") + ids.map(::checked)

    /**
     * [apps] and [runtimes] (branches of this architecture) in one transaction, without the refs
     * Flatpak would add as related: those of a runtime include extensions other runtimes still use
     * (a runtime's `autodelete` codecs went with it), so [runtimes] lists every one to remove,
     * the apps' own extensions too. Apps go by their full ref: by ID alone, the same app installed
     * for another architecture or branch makes Flatpak ask which to remove, and the task fails.
     */
    fun uninstall(apps: List<FlatpakRef>, runtimes: List<FlatpakRef>) =
        listOf(FLATPAK, "--user", "uninstall", "-y", "--no-related") + apps.map { "app/${checked(it.name)}/${it.arch}/${it.branch}" } +
            runtimes.map { "runtime/${checked(it.name)}/${it.arch}/${it.branch}" }
    /** Every installed branch of the runtime [id] (its ID is matched exactly: IDs have no glob characters). */
    fun uninstallRuntime(id: String) = uninstallMatching(listOf(checked(id)))
    val update = listOf(FLATPAK, "--user", "update", "-y")
    /** Only Flathub's catalog (AppStream data), nothing installed changes. */
    val updateCatalog = listOf(FLATPAK, "--user", "update", "--appstream", "flathub")
    /** Flathub's remote, which installs by ID and the catalog use. */
    const val FLATHUB = "flathub"
    /** Re-deploys [refs] (IDs or full refs) from [remote], the one they were installed from, replacing their files. */
    fun reinstall(remote: String, refs: List<String>): List<String> {
        require(FlatpakInstallation.REMOTE.matches(remote)) { "Not a remote's name: $remote" }
        return listOf(FLATPAK, "--user", "install", "--reinstall", "-y", remote) + refs
    }
    /**
     * Uninstalls exactly [refs] (full refs) to install them again at once: runtimes apps use too
     * (`--force-remove`), nothing related to them, and no app's data.
     */
    fun uninstallForReinstall(refs: List<String>) =
        listOf(FLATPAK, "--user", "uninstall", "-y", "--noninteractive", "--force-remove", "--no-related") +
            refs.map { require(it.startsWith("app/") || it.startsWith("runtime/")) { "Not a Flatpak ref: $it" }; it }
    /**
     * Removes [paths] (unfinished deploys, [com.garathon.flatdroid.flatpak.FlatpakInstallation.unfinishedDeploys],
     * as Alpine sees them) inside Alpine, so link2symlink counts their links down, then their
     * branch, architecture and ID folders where those are left empty.
     */
    fun removeUnfinishedDeploys(paths: List<String>) = listOf(
        "/bin/sh", "-c",
        """
        for d do
            rm -rf -- "${'$'}d" || exit 1
            rmdir -- "${'$'}{d%/*}" "${'$'}{d%/*/*}" "${'$'}{d%/*/*/*}" 2>/dev/null
        done
        exit 0
        """.trimIndent(),
        "sh",
    ) + paths.map { require(it.startsWith("${FlatpakInstallation.ALPINE_PATH}/") && "/../" !in "$it/") { "Not in the installation: $it" }; it }

    private val LOST_BUNDLE = Regex("While fetching \\S+/deltas/\\S+: \\[\\d+]")

    /** Whether a failed command's [output] says that the connection broke over a bundle of files (a static delta's part, up to 32 MB). */
    fun lostBundle(output: String): Boolean = LOST_BUNDLE.containsMatchIn(output)

    /**
     * An install or update [command] that downloads file by file: OSTree starts a bundle from zero
     * after a break, but keeps each file it has, and [RepoFile] goes on with a large one.
     */
    fun withoutBundles(command: List<String>): List<String> {
        val at = command.indexOfFirst { it == "install" || it == "update" }
        return if (at < 0) command else command.take(at + 1) + "--no-static-deltas" + command.drop(at + 1)
    }

    /** Removes runtimes and extensions no installed app uses any more. */
    val uninstallUnused = listOf(FLATPAK, "--user", "uninstall", "-y", "--unused")

    /**
     * Makes the repository consistent after a removal that stopped part way: deletes the remote
     * refs (`flathub:app/…`, `flathub:runtime/…`) of anything not installed (installed refs also
     * have a `deploy/…` ref), then every object no ref points to. A half-removed runtime's commit is
     * otherwise kept by its remote ref, and installing it again fails instead of downloading it.
     */
    val cleanRepository = listOf(
        "/bin/sh", "-c",
        """
        repo=/root/.local/share/flatpak/repo
        refs=$(/usr/bin/ostree --repo=${'$'}repo refs) || exit 1
        for ref in ${'$'}refs; do
            case ${'$'}ref in
                *:app/*|*:runtime/*)
                    printf '%s\n' "${'$'}refs" | grep -qxF "deploy/${'$'}{ref#*:}" ||
                        /usr/bin/ostree --repo=${'$'}repo refs --delete "${'$'}ref" || exit 1 ;;
            esac
        done
        exec /usr/bin/ostree --repo=${'$'}repo prune --refs-only
        """.trimIndent(),
    )

    private fun checked(id: String): String {
        require(InstalledApps.isFlatpakId(id)) { "Not a Flatpak app ID: $id" }
        return id
    }
}
