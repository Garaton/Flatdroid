package com.garathon.flatdroid.flatpak

import com.garathon.flatdroid.util.io.Confined
import com.garathon.flatdroid.util.io.readTextUpTo
import java.io.File

/** An installed app or runtime: its ref and deployed directory (with `files/` and `metadata`). */
data class Deployment(
    val ref: FlatpakRef,
    val dir: File,
    val metadata: FlatpakMetadata,
    val kind: String = "runtime",
    /** Its files somewhere else than `<dir>/files`: an Alpine program's ([com.garathon.flatdroid.alpine.programs.AlpineRoot]). */
    val filesDir: File? = null,
) {
    val files: File get() = filesDir ?: File(dir, "files")
    /** The ref Flatpak installs it by: `app/…` or `runtime/…`. */
    val installRef: String get() = "$kind/$ref"
    /** `<kind>/<ID>/<arch>/<branch>`, relative to the installation. */
    val branch: String get() = "$kind/${ref.name}/${ref.arch}/${ref.branch}"
    val export: File get() = File(dir, "export")
}

/** An installed extension and where it is mounted, relative to the guest's /usr or /app. */
data class MountedExtension(
    val deployment: Deployment,
    val guestPath: String,
    val addLdPath: String?,
    /** Its point's `merge-dirs` ([com.garathon.flatdroid.flatpak.ExtensionPoint.mergeDirs]). */
    val mergeDirs: List<String> = emptyList(),
)

/**
 * Reads the Flatpak user installation from the host side (`<rootfs>/root/.local/share/flatpak`),
 * without running Flatpak. Only deployments whose resolved path stays inside the installation are
 * used; Flatpak's links are relative, and anything resolving elsewhere is treated as missing.
 */
class FlatpakInstallation(root: File, private val arch: String) {
    private val root = root.canonicalFile

    /**
     * Installed app IDs (deployed for this architecture), sorted. Flatpak can leave an app's folder
     * without a deployment: after an uninstall, or a deploy that never finished.
     */
    fun appIds(): List<String> =
        File(root, "app").listFiles { f -> f.isDirectory }?.map { it.name }?.filter { isValidId(it) && app(it) != null }?.sorted() ?: emptyList()

    /**
     * Deploys that never finished (a cancelled or killed install or update): Flatpak's temporary
     * `.<commit>-XXXXXX` folders beside the deployments in `<kind>/<ID>/<arch>/<branch>/`, of
     * every architecture. Flatpak never goes back to one; only for when no Flatpak runs.
     */
    fun unfinishedDeploys(): List<File> = listOf("app", "runtime").flatMap { kind ->
        File(root, kind).listFiles().orEmpty().flatMap { id ->
            id.listFiles().orEmpty().flatMap { arch ->
                arch.listFiles().orEmpty().flatMap { branch ->
                    branch.listFiles().orEmpty().filter { UNFINISHED_DEPLOY.matches(it.name) && it.isDirectory && it.canonicalPath == it.path }
                }
            }
        }
    }.sorted()

    /**
     * When the app was installed, in milliseconds since the epoch: its directory's time, which
     * updates don't change and [markInstalled] sets; null if it isn't installed.
     */
    fun installed(id: String): Long? =
        if (isValidId(id)) File(root, "app/$id").lastModified().takeIf { it > 0 } else null

    /**
     * Records that [id] was installed now ([installed]). Flatpak's uninstall can leave the app's
     * directory behind (its architecture's folder, or `current`), so after a reinstall its time
     * alone would still be the first install's. Whether it was set.
     */
    fun markInstalled(id: String, now: Long = System.currentTimeMillis()): Boolean =
        isValidId(id) && File(root, "app/$id").let { it.isDirectory && it.setLastModified(now) }

    /** The app's current deployment (the branch Flatpak marks as current, else the only one). */
    fun app(id: String): Deployment? {
        if (!isValidId(id)) return null
        val appDir = File(root, "app/$id")
        val current = File(appDir, "current")
        val branch = inside(current)?.takeIf { it.parentFile?.name == arch }?.name
            ?: File(appDir, arch).list()?.singleOrNull()
            ?: return null
        return deployment("app", FlatpakRef(id, arch, branch))
    }

    fun runtime(ref: FlatpakRef): Deployment? = deployment("runtime", ref)

    /** The deployment Flatpak installs by [installRef] (`app/<ID>/<arch>/<branch>` or `runtime/…`); null when it isn't deployed. */
    fun byInstallRef(installRef: String): Deployment? {
        val parts = installRef.split('/')
        if (parts.size != 4 || parts[0] != "app" && parts[0] != "runtime") return null
        return deployment(parts[0], FlatpakRef(parts[1], parts[2], parts[3]))
    }

    /**
     * The remote [installRef] was installed from, as its deployment's `deploy` record names it
     * (Flatpak updates it from there); null when it isn't deployed or the record can't be read.
     */
    fun origin(installRef: String): String? {
        val deploy = File(byInstallRef(installRef)?.dir ?: return null, "deploy")
        val head = ByteArray(DEPLOY_HEAD)
        val read = runCatching {
            deploy.inputStream().use { input ->
                var n = 0
                while (n < head.size) {
                    val got = input.read(head, n, head.size - n)
                    if (got < 0) break
                    n += got
                }
                n
            }
        }.getOrNull() ?: return null
        return deployOrigin(head.copyOf(read))
    }

    /**
     * The app's version as `flatpak info` shows it: the newest release in its AppStream data, which
     * Flatpak copies into the deployment's `deploy` record. Null when the app lists none.
     */
    fun version(id: String): String? {
        val deploy = File(app(id)?.dir ?: return null, "deploy")
        val record = runCatching { deploy.takeIf { it.length() <= DEPLOY_MAX }?.readBytes() }.getOrNull() ?: return null
        return deployString(record, "appdata-version")
    }

    /**
     * The runtimes among [runtimeIds] (directory names under `runtime/`) that no installed app uses:
     * not its runtime, and not an extension mounted under it or under the app, by the rules a launch uses.
     */
    fun unusedRuntimes(runtimeIds: Set<String>): Set<String> {
        val used = usedRuntimeRefs(appIds()).mapTo(HashSet()) { it.name }
        return runtimeIds - used
    }

    /**
     * Installed runtime and extension branches (ID and branch) that Flatpak's `uninstall --unused`
     * would remove: none of the installed apps uses them ([usedRuntimeRefs]) and they aren't pinned.
     * When this is empty there is nothing for it to remove; a mistake only means running it when it
     * wasn't needed.
     */
    fun unusedRuntimeRefs(): List<FlatpakRef> {
        val used = usedRuntimeRefs(appIds()) + pinnedRuntimeRefs()
        return runtimeRefs().filter { it !in used }
    }

    /**
     * The runtime and extension branches that uninstalling [freeing] (with the other apps in the same
     * uninstall, which keep theirs) leaves without a user: used by [freeing], not by any other
     * installed app, and not pinned. These go in the same `flatpak uninstall`, so they are removed
     * with the apps and the repository is pruned once; branches nothing used before stay for the
     * next update's `--unused`.
     */
    fun freedRuntimeRefs(freeing: Collection<String>): List<FlatpakRef> {
        val freed = usedRuntimeRefs(freeing) - usedRuntimeRefs(appIds() - freeing.toSet()) - pinnedRuntimeRefs()
        return runtimeRefs().filter { it in freed }
    }

    /**
     * Installed branches of [appId]'s own extensions (named after it: its translations, its debug
     * files), which nothing else uses: they go with the app even when it keeps its runtimes.
     */
    fun ownExtensionRefs(appId: String): List<FlatpakRef> {
        val app = app(appId) ?: return emptyList()
        return app.metadata.extensionPoints.filter { it.name.startsWith("$appId.") }
            .flatMap { installedBranches(it, app.ref.branch) }.distinct()
    }

    /**
     * The installed runtime and extension branches [appIds] use, as Flatpak counts them: each app's
     * runtime and every installed branch an extension point of the runtime or the app lists (a
     * launch mounts only the first, [extensions]; Flatpak keeps them all, such as GL's `-extra`).
     */
    fun usedRuntimeRefs(appIds: Collection<String>): Set<FlatpakRef> = appIds.flatMapTo(HashSet()) { id ->
        val app = app(id) ?: return@flatMapTo emptyList()
        val runtimeRef = app.metadata.runtime
        val runtime = runtimeRef?.let(::runtime)
        val points = runtime?.let { r -> r.metadata.extensionPoints.map { it to runtimeRef.branch } }.orEmpty() +
            app.metadata.extensionPoints.map { it to app.ref.branch }
        listOfNotNull(runtime?.ref) + points.flatMap { (point, parentBranch) -> installedBranches(point, parentBranch) }
    }

    /** Every installed branch of [point]'s extensions that it lists (its parent's branch when it lists none). */
    private fun installedBranches(point: ExtensionPoint, parentBranch: String): List<FlatpakRef> {
        val versions = point.versions.ifEmpty { listOf(parentBranch) }
        val names = File(root, "runtime").list().orEmpty().filter { name ->
            if (point.subdirectories) name.startsWith(point.name + ".") else name == point.name
        }
        return names.flatMap { name -> versions.map { FlatpakRef(name, arch, it) } }.filter { runtime(it) != null }
    }

    /**
     * Runtimes Flatpak keeps although nothing uses them: those installed on their own are pinned
     * (`xa.pinned` in the repository's configuration, `flatpak pin`).
     */
    fun pinnedRuntimeRefs(): Set<FlatpakRef> {
        val config = try {
            File(root, "repo/config").readTextUpTo()?.let(Keyfile::parse)
        } catch (_: Exception) {
            null
        } ?: return emptySet()
        return config.list("core", "xa.pinned").filter { it.startsWith("runtime/") }.mapNotNullTo(HashSet(), FlatpakRef::parse)
    }

    /** Every installed runtime and extension branch for this architecture, sorted. */
    fun runtimeRefs(): List<FlatpakRef> = File(root, "runtime").list().orEmpty().sorted().flatMap { name ->
        File(root, "runtime/$name/$arch").list().orEmpty().sorted()
            .map { branch -> FlatpakRef(name, arch, branch) }
            .filter { runtime(it) != null }
    }

    /**
     * The deployments a launch of [appId] uses: the app, its runtime, and the extensions mounted
     * under each (GL, codecs, locales, …). Used to baseline and to check files; a deployment's
     * `dir.name` is its OSTree commit, which changes on update, so each has its own baseline.
     */
    fun deploymentsFor(appId: String): List<Deployment> {
        val app = app(appId) ?: return emptyList()
        val runtimeRef = app.metadata.runtime ?: return listOf(app)
        val runtime = runtime(runtimeRef) ?: return listOf(app)
        val extensions = extensions(runtime.metadata.extensionPoints, runtimeRef.branch) +
            extensions(app.metadata.extensionPoints, app.ref.branch)
        return listOf(app, runtime) + extensions.map { it.deployment }
    }

    /**
     * Flathub refs to reinstall to restore every deployment [appId] uses — the app, its runtime and
     * their extensions — so a reinstall after the file check flags a change restores the changed
     * extension too, not only the app and base runtime. `deploymentsFor` returns the app first and
     * the runtime and extensions (all runtime-type refs) after it.
     */
    fun reinstallRefsFor(appId: String): List<String> = deploymentsFor(appId).map { it.installRef }.distinct()

    /**
     * Installed extensions for [points] of a parent on [parentBranch]: for each point, the first of
     * its versions that is installed (or the parent's branch when it lists none). With
     * subdirectories, every installed `<point>.<suffix>` is mounted at `<directory>/<suffix>`.
     */
    fun extensions(points: List<ExtensionPoint>, parentBranch: String): List<MountedExtension> {
        val runtimes = File(root, "runtime").list()?.toList() ?: emptyList()
        val mounted = mutableListOf<MountedExtension>()
        for (point in points) {
            val versions = point.versions.ifEmpty { listOf(parentBranch) }
            val names = if (point.subdirectories) {
                runtimes.filter { it.startsWith(point.name + ".") }.sorted()
            } else {
                listOf(point.name).filter { it in runtimes }
            }
            for (name in names) {
                val deployment = versions.firstNotNullOfOrNull { runtime(FlatpakRef(name, arch, it)) } ?: continue
                val guest = if (point.subdirectories) "${point.directory}/${name.removePrefix(point.name + ".")}" else point.directory
                mounted += MountedExtension(deployment, guest, point.addLdPath, point.mergeDirs)
            }
        }
        return mounted
    }

    private fun deployment(kind: String, ref: FlatpakRef): Deployment? {
        if (!isValidId(ref.name) || !isValidId(ref.branch) || !isValidId(ref.arch)) return null
        val dir = inside(File(root, "$kind/${ref.name}/${ref.arch}/${ref.branch}/active")) ?: return null
        val metadata = try {
            FlatpakMetadata.parse(File(dir, "metadata").readTextUpTo() ?: return null)
        } catch (_: Exception) {
            return null
        }
        if (!File(dir, "files").isDirectory) return null
        return Deployment(ref, dir, metadata, kind)
    }

    /** [file], a path in this installation, as Flatpak in Alpine sees it. */
    fun alpinePath(file: File): String = ALPINE_PATH + file.path.removePrefix(root.path)

    /** [file] resolved, or null if it doesn't exist or resolves outside the installation. */
    private fun inside(file: File): File? = Confined.resolve(file, root)?.takeIf { it.exists() && it != root }

    private fun isValidId(part: String) = part.isNotEmpty() && part != "." && part != ".." && '/' !in part && ':' !in part

    companion object {
        /** The installation inside Alpine (Flatpak's user installation of Alpine's root). */
        const val ALPINE_PATH = "/root/.local/share/flatpak"

        /** A remote's name as Flatdroid passes it to Flatpak: no `-` first, so it can't be taken for an option. */
        val REMOTE = Regex("[A-Za-z0-9_][A-Za-z0-9._-]*")

        /** How much of a `deploy` record [origin] reads: the remote's name comes first. */
        private const val DEPLOY_HEAD = 512

        /**
         * The origin in the start of a `deploy` record ([head]): a GVariant `(ssasta{sv})`, whose
         * first member, the remote's name, begins the file and ends with a NUL. Null unless that is
         * a remote's name ([REMOTE]).
         */
        fun deployOrigin(head: ByteArray): String? {
            val end = head.indexOf(0)
            if (end <= 0) return null
            return String(head, 0, end, Charsets.UTF_8).takeIf(REMOTE::matches)
        }

        /** The most of a `deploy` record [version] reads (its AppStream names and summaries in every language). */
        private const val DEPLOY_MAX = 1L shl 20

        /**
         * The string [key] holds in a `deploy` record's metadata ([record], all of it): the last
         * member of its GVariant `(ssasta{sv})`. Null when the key is missing, isn't a string, or
         * the record is malformed.
         */
        fun deployString(record: ByteArray, key: String): String? {
            val tuple = Frames(record, 0, record.size)
            // Framing offsets of the three variable-sized members before the last, first member last.
            val listEnd = tuple.offset(2) ?: return null
            val metadataStart = align(align(listEnd, 8) + 8, 8)
            val metadataEnd = record.size - 3 * tuple.width
            if (metadataStart >= metadataEnd) return null
            val dict = Frames(record, metadataStart, metadataEnd)
            val tableStart = metadataStart + (dict.offset(0) ?: return null)
            if (tableStart !in metadataStart..metadataEnd || (metadataEnd - tableStart) % dict.width != 0) return null
            var entryStart = metadataStart
            for (i in 0 until (metadataEnd - tableStart) / dict.width) {
                val entryEnd = metadataStart + (dict.read(tableStart + i * dict.width) ?: return null)
                if (entryEnd !in entryStart..tableStart) return null
                val entry = Frames(record, entryStart, entryEnd)
                val keyEnd = entryStart + (entry.offset(0) ?: return null)
                val valueEnd = entryEnd - entry.width
                if (keyEnd < entryStart + 1 || keyEnd > valueEnd) return null
                if (String(record, entryStart, keyEnd - entryStart - 1, Charsets.UTF_8) == key) {
                    // A variant: the value, a NUL, then its type.
                    val valueStart = align(keyEnd, 8)
                    if (valueStart + 3 > valueEnd || record[valueEnd - 1] != 's'.code.toByte() || record[valueEnd - 2] != 0.toByte()) return null
                    val text = valueEnd - 2
                    if (record[text - 1] != 0.toByte()) return null
                    return String(record, valueStart, text - 1 - valueStart, Charsets.UTF_8)
                }
                entryStart = align(entryEnd, 8)
            }
            return null
        }

        private fun align(at: Int, to: Int) = (at + to - 1) / to * to

        /** A GVariant container's framing offsets, as wide as its size needs, read from its end. */
        private class Frames(val bytes: ByteArray, val start: Int, val end: Int) {
            val width = (end - start).let { if (it <= 0xff) 1 else if (it <= 0xffff) 2 else 4 }

            /** The [index]th offset from the end (0 is the last), relative to [start]. */
            fun offset(index: Int): Int? = read(end - (index + 1) * width)

            fun read(at: Int): Int? {
                if (at < start || at + width > end) return null
                var value = 0L
                for (i in width - 1 downTo 0) value = value shl 8 or (bytes[at + i].toLong() and 0xff)
                return value.takeIf { it <= end - start }?.toInt()
            }
        }

        /** Flatpak's temporary deploy folder: the deployment's name (its commit, with a locale's subpaths) and mkdtemp's six characters. */
        private val UNFINISHED_DEPLOY = Regex("""\.[0-9a-f]{64}(-[^/]+)?-[A-Za-z0-9]{6}""")
    }
}
