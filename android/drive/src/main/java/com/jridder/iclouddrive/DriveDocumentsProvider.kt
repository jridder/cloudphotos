package com.jridder.iclouddrive

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.ContentObserver
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

/**
 * iCloud Drive in the Files app and every app's open and save screens.
 * Each request goes on to Cloud Photos' DriveService, which has the
 * sign-in; this app only gives iCloud Drive its own name and icon there.
 */
class DriveDocumentsProvider : DocumentsProvider() {

    companion object {
        const val AUTHORITY = "com.jridder.iclouddrive.documents"
        const val ROOT_ID = "icloud"
        const val TOP = "root"
        private const val SERVICE = "com.jridder.cloudphotos.drive"

        private val ROOT_COLUMNS = arrayOf(
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY,
            Root.COLUMN_FLAGS, Root.COLUMN_ICON,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )

        private fun service(vararg path: String): Uri =
            Uri.Builder().scheme("content").authority(SERVICE).apply { path.forEach(::appendPath) }.build()

        /** Whether Cloud Photos (and so iCloud Drive) is installed. */
        fun available(context: Context) = context.packageManager.resolveContentProvider(SERVICE, 0) != null
    }

    /** Service URIs being watched -> the URI here to tell the Files app about. */
    private val watching = ConcurrentHashMap<Uri, Uri>()
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    private val resolver get() = context!!.contentResolver

    override fun onCreate(): Boolean = true

    // ── reading ─────────────────────────────────────────────────────────────

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cursor = MatrixCursor(projection ?: ROOT_COLUMNS)
        val here = DocumentsContract.buildRootsUri(AUTHORITY)
        cursor.setNotificationUri(resolver, here)
        if (!available(context!!)) return cursor
        watch(service("roots"), here)
        resolver.query(service("roots"), null, null, null, null)?.use { from ->
            while (from.moveToNext()) {
                val row = cursor.newRow()
                copy(from, row, cursor.columnNames)
                row.add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            }
        }
        return cursor
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        forward(service("document", documentId), projection, null)

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val here = DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId)
        val from = service("children", parentDocumentId)
        watch(from, here)
        return forward(from, projection, here)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        ask("isChild", parentDocumentId, Bundle().apply { putString("id", documentId) }).getBoolean("result")

    override fun getDocumentType(documentId: String): String =
        queryDocument(documentId, arrayOf(Document.COLUMN_MIME_TYPE)).use { c ->
            if (c.moveToFirst()) c.getString(0) else throw FileNotFoundException(documentId)
        }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        resolver.openFileDescriptor(service("document", documentId), mode, signal)
            ?: throw FileNotFoundException(documentId)

    override fun openDocumentThumbnail(documentId: String, sizeHint: Point?, signal: CancellationSignal?): AssetFileDescriptor =
        resolver.openAssetFileDescriptor(service("thumb", documentId), "r", signal)
            ?: throw FileNotFoundException(documentId)

    // ── changes ─────────────────────────────────────────────────────────────

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
        ask("create", parentDocumentId, Bundle().apply {
            putString("mime", mimeType)
            putString("name", displayName)
        }).getString("id")!!

    override fun renameDocument(documentId: String, displayName: String): String? =
        ask("rename", documentId, Bundle().apply { putString("name", displayName) }).getString("id")
            ?.takeIf { it != documentId }

    override fun moveDocument(sourceDocumentId: String, sourceParentDocumentId: String, targetParentDocumentId: String): String =
        ask("move", sourceDocumentId, Bundle().apply { putString("target", targetParentDocumentId) }).getString("id")!!

    override fun deleteDocument(documentId: String) {
        ask("delete", documentId, Bundle())
    }

    override fun removeDocument(documentId: String, parentDocumentId: String) = deleteDocument(documentId)

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun ask(method: String, arg: String, extras: Bundle): Bundle {
        if (!available(context!!)) throw IllegalStateException("Install Cloud Photos to use iCloud Drive.")
        val reply = resolver.call(service(), method, arg, extras) ?: throw IllegalStateException("Cloud Photos didn't answer.")
        reply.getString("error")?.let { error ->
            throw if (reply.getBoolean("notFound")) FileNotFoundException(error) else IllegalStateException(error)
        }
        return reply
    }

    /** The service's rows (and loading/error extras) as this provider's. */
    private fun forward(from: Uri, projection: Array<out String>?, notify: Uri?): Cursor {
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        notify?.let { cursor.setNotificationUri(resolver, it) }
        val source = resolver.query(from, null, null, null, null) ?: throw FileNotFoundException(from.toString())
        source.use { c ->
            while (c.moveToNext()) copy(c, cursor.newRow(), cursor.columnNames)
            cursor.extras = Bundle(c.extras ?: Bundle.EMPTY)
        }
        return cursor
    }

    private fun copy(from: Cursor, row: MatrixCursor.RowBuilder, columns: Array<String>) {
        for (column in columns) {
            val i = from.getColumnIndex(column)
            if (i < 0) continue
            when (from.getType(i)) {
                Cursor.FIELD_TYPE_INTEGER -> row.add(column, from.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> row.add(column, from.getDouble(i))
                Cursor.FIELD_TYPE_NULL -> row.add(column, null)
                else -> row.add(column, from.getString(i))
            }
        }
    }

    /** When the service says [from] changed, tell the Files app [here] did. */
    private fun watch(from: Uri, here: Uri) {
        if (watching.putIfAbsent(from, here) != null) return
        resolver.registerContentObserver(from, false, object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                resolver.notifyChange(here, null)
            }
        })
    }
}
