package com.jridder.iclouddrive

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast

/**
 * The app icon, and what Google's Files app opens when you tap iCloud
 * Drive under "Other storage" (it can't browse other apps' files itself):
 * iCloud Drive in Android's own file browser. Before you've signed in, Cloud
 * Photos, to sign in.
 */
class OpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        open()
        finish()
    }

    private fun open() {
        if (!DriveDocumentsProvider.available(this)) {
            Toast.makeText(this, "iCloud Drive needs the Cloud Photos app, which holds your iCloud sign-in.", Toast.LENGTH_LONG).show()
            return
        }
        val signedIn = contentResolver.query(DocumentsContract.buildRootsUri(DriveDocumentsProvider.AUTHORITY), null, null, null, null)
            ?.use { it.count > 0 } ?: false
        if (!signedIn) {
            Toast.makeText(this, "Sign in to Cloud Photos to see iCloud Drive.", Toast.LENGTH_LONG).show()
            packageManager.getLaunchIntentForPackage("com.jridder.cloudphotos")?.let { startActivity(it) }
            return
        }
        val root = DocumentsContract.buildRootUri(DriveDocumentsProvider.AUTHORITY, DriveDocumentsProvider.ROOT_ID)
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(root, "vnd.android.document/root")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: ActivityNotFoundException) {
            // No file browser that opens at a root: the system picker, starting here.
            startActivity(
                Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(DriveDocumentsProvider.AUTHORITY, DriveDocumentsProvider.TOP))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
