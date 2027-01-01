package com.garathon.flatdroid.storage

import android.content.Intent
import android.os.Build
import android.provider.DocumentsContract
import com.garathon.flatdroid.flatpak.InstalledApps

/**
 * A folder on the device as a document Android's Files app opens: in an app's private home,
 * [HomesProvider]'s; in shared storage, Android's own external storage provider's. Anything else
 * (an app's own root, Flatdroid's other files) has none. Before Android 10 the provider's root opens
 * instead ([view]).
 */
object FolderDocuments {
    const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    /** The provider's authority and document ID for [path], or null. [homesRoot] holds `<app ID>/home`; [storageRoot] is shared storage. */
    fun of(path: String, homesRoot: String, storageRoot: String): Pair<String, String>? {
        if (path.split('/').any { it == "." || it == ".." }) return null
        relative(path, homesRoot)?.let { rest ->
            val appId = rest.substringBefore('/')
            val inApp = rest.substringAfter('/', "")
            if (!InstalledApps.isValidId(appId)) return null
            if (inApp != "home" && !inApp.startsWith("home/")) return null
            val inHome = inApp.removePrefix("home").removePrefix("/")
            return HomesProvider.AUTHORITY to (if (inHome.isEmpty()) appId else HomeDocuments.child(appId, inHome))
        }
        relative(path, storageRoot)?.let { rest -> return EXTERNAL_STORAGE_AUTHORITY to "primary:$rest" }
        return null
    }

    /**
     * Shows [document] of [authority] in Android's Files app. Before Android 10 nothing opens a folder
     * link (Android 7 offers no app for it, the Files app crashes on it in 8 and 9): the provider's
     * root ([rootOf]) opens there instead, viewed as a root in Android 8 and 9, and in Android 7
     * through the browse action its Storage settings use (which 9 refuses).
     */
    fun view(authority: String, document: String): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return Intent(Intent.ACTION_VIEW).setDataAndType(DocumentsContract.buildDocumentUri(authority, document), DocumentsContract.Document.MIME_TYPE_DIR)
        }
        val root = DocumentsContract.buildRootUri(authority, requireNotNull(rootOf(authority)) { "no root known for $authority" })
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Intent(Intent.ACTION_VIEW).setDataAndType(root, DocumentsContract.Root.MIME_TYPE_ITEM)
        else Intent(ACTION_BROWSE).setData(root)
    }

    /** Android's Files app on a root (`DocumentsContract.ACTION_BROWSE`, hidden from apps). */
    private const val ACTION_BROWSE = "android.provider.action.BROWSE"

    /** The root of [authority] that holds its folders, or null for one this doesn't know. */
    fun rootOf(authority: String): String? = when (authority) {
        EXTERNAL_STORAGE_AUTHORITY -> "primary"
        HomesProvider.AUTHORITY -> HomeDocuments.ROOT
        else -> null
    }

    /** [path] below [root] ("" for the root itself), or null when it isn't. */
    private fun relative(path: String, root: String): String? {
        val base = root.trimEnd('/')
        if (path == base) return ""
        return path.removePrefix("$base/").takeIf { it != path }?.trimEnd('/')
    }
}
