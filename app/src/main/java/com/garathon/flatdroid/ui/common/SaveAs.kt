package com.garathon.flatdroid.ui.common

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContract
import com.garathon.flatdroid.storage.FolderDocuments

/** Android's "save as" picker for a file named [Input.name], opening in Download where Android allows it (8.0 and newer). */
class SaveAs : ActivityResultContract<SaveAs.Input, Uri?>() {
    data class Input(val name: String, val mimeType: String)

    override fun createIntent(context: Context, input: Input): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(input.mimeType)
            .putExtra(Intent.EXTRA_TITLE, input.name)
            .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) putExtra(DocumentsContract.EXTRA_INITIAL_URI, DOWNLOAD) }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data?.takeIf { resultCode == android.app.Activity.RESULT_OK }

    private companion object {
        /** Internal storage's Download folder, where the picker opens (Android 8 and later). */
        val DOWNLOAD: Uri = DocumentsContract.buildDocumentUri(FolderDocuments.EXTERNAL_STORAGE_AUTHORITY, "primary:Download")
    }
}
