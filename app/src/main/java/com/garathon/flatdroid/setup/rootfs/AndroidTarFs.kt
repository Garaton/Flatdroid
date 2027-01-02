package com.garathon.flatdroid.setup.rootfs

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.garathon.flatdroid.util.io.NativeFs
import java.io.File
import java.io.IOException

/** [TarFs] through android.system.Os (java.nio.file needs API 26; minSdk is 24). */
object AndroidTarFs : TarFs {
    override fun symlink(target: String, link: File) = Os.symlink(target, link.path)
    override fun chmod(file: File, mode: Int) = Os.chmod(file.path, mode)
    override fun useOwnGroup(file: File) = Os.lchown(file.path, -1, Os.getgid())
    override fun isSymlink(file: File): Boolean = try {
        OsConstants.S_ISLNK(Os.lstat(file.path).st_mode)
    } catch (_: ErrnoException) {
        false
    }

    override fun deleteAll(file: File): Boolean {
        NativeFs.deleteTree(file)?.let { throw IOException("Could not delete $file: $it") }
        return true
    }
}
