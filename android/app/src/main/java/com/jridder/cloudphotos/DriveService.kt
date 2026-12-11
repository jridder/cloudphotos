package com.jridder.cloudphotos

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.util.Log
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * iCloud Drive for the "iCloud Drive" app (../../drive), which is what the
 * Files app and every app's open and save screens see. That app is only a
 * front: it passes each request here, where the sign-in and
 * drive_helper.py live. Only apps signed with the same key may connect.
 *
 * Folders list in the background (the Files app shows a spinner, then the
 * items); files download when opened and are cached; a file saved from
 * another app uploads when that app closes it.
 *
 * content://AUTHORITY/roots              the iCloud Drive root (none when signed out)
 * content://AUTHORITY/document/ID        one item
 * content://AUTHORITY/children/ID        a folder's items (extras: loading, error)
 * content://AUTHORITY/thumb/ID           openAssetFile: a photo's thumbnail, if downloaded
 * call(create|rename|move|delete|isChild) changes; a reply with "error" failed
 */
class DriveService : ContentProvider() {

    private data class Item(
        val id: String,
        val parent: String?,
        val name: String,
        val folder: Boolean,
        val size: Long?,
        val modified: Long?,
        val etag: String?,
    ) {
        val mime get() = if (folder) Document.MIME_TYPE_DIR else mimeOf(name)
    }

    private class Listing(val children: List<String>, val at: Long)

    companion object {
        private const val TAG = "CloudPhotosDrive"
        const val TOP = "root"
        const val DRIVE_APP = "com.jridder.iclouddrive"
        private const val NEW = "new:"
        private const val STALE_MS = 20_000L
        private const val ERROR_RETRY_MS = 30_000L
        private const val CACHE_LIMIT = 2L * 1024 * 1024 * 1024

        private val DOCUMENT_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
        )

        fun authority(context: Context) = "${context.packageName}.drive"

        private fun uri(context: Context, vararg path: String): Uri =
            Uri.Builder().scheme("content").authority(authority(context)).apply { path.forEach(::appendPath) }.build()

        // Process-wide, so sign-out can clear it.
        private val items = ConcurrentHashMap<String, Item>()
        private val listings = ConcurrentHashMap<String, Listing>()
        private val loading: MutableSet<String> = ConcurrentHashMap.newKeySet()
        private val errors = ConcurrentHashMap<String, Pair<String, Long>>()

        /** Files made in the Files app that haven't been written yet ("new:…"). */
        private val pending = ConcurrentHashMap<String, Item>()

        /** Ids an upload or move replaced -> the item's new id. */
        private val replaced = ConcurrentHashMap<String, String>()

        /** After signing in or out: show or hide iCloud Drive, and forget what was listed. */
        fun signedInOrOut(context: Context) {
            items.clear()
            listings.clear()
            errors.clear()
            pending.clear()
            replaced.clear()
            File(context.cacheDir, "drive").deleteRecursively()
            context.contentResolver.notifyChange(uri(context, "roots"), null)
        }

        fun mimeOf(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?: Files.mimeType(name).takeIf { it != "application/octet-stream" }
                ?: when (ext) {
                    "pages" -> "application/vnd.apple.pages"
                    "numbers" -> "application/vnd.apple.numbers"
                    "key" -> "application/vnd.apple.keynote"
                    else -> "application/octet-stream"
                }
        }

        /** The iCloud Drive app's launcher (it opens iCloud Drive in the file browser), if installed. */
        fun openDriveIntent(context: Context): Intent? =
            context.packageManager.getLaunchIntentForPackage(DRIVE_APP)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closer by lazy { Handler(HandlerThread("drive-close").apply { start() }.looper) }

    private val app get() = context!!.applicationContext as CloudPhotosApp

    override fun onCreate(): Boolean = true

    // ── reading ─────────────────────────────────────────────────────────────

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val segments = uri.pathSegments
        return when (segments.firstOrNull()) {
            "roots" -> roots(uri)
            "document" -> MatrixCursor(projection ?: DOCUMENT_COLUMNS).also { addRow(it, item(segments[1])) }
            "children" -> children(segments[1], projection)
            else -> null
        }
    }

    private fun roots(uri: Uri): Cursor {
        val cursor = MatrixCursor(arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_FLAGS))
        cursor.setNotificationUri(context!!.contentResolver, uri)
        val account = app.account
        if (!account.exists()) return cursor // not signed in: no iCloud Drive
        val appleId = runCatching { JSONObject(account.readText()).optString("username") }.getOrNull()
        cursor.newRow()
            .add(Root.COLUMN_ROOT_ID, "icloud")
            .add(Root.COLUMN_DOCUMENT_ID, TOP)
            .add(Root.COLUMN_TITLE, "iCloud Drive")
            .add(Root.COLUMN_SUMMARY, appleId?.ifEmpty { null })
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
        return cursor
    }

    private fun children(parentId: String, projection: Array<out String>?): Cursor {
        val parent = resolve(parentId)
        val cursor = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        cursor.setNotificationUri(context!!.contentResolver, uri(context!!, "children", parentId))
        val listing = listings[parent]
        listing?.children?.mapNotNull { items[it] }?.forEach { addRow(cursor, it) }
        pending.values.filter { it.parent == parent }.forEach { addRow(cursor, it) }

        val now = System.currentTimeMillis()
        val error = errors[parent]?.takeIf { now - it.second < ERROR_RETRY_MS }
        val extras = Bundle()
        when {
            error != null && listing == null -> extras.putString(DocumentsContract.EXTRA_ERROR, error.first)
            listing == null -> {
                extras.putBoolean(DocumentsContract.EXTRA_LOADING, true)
                load(parent)
            }
            now - listing.at > STALE_MS -> load(parent) // shows what's known, updates when it arrives
        }
        cursor.extras = extras
        return cursor
    }

    override fun getType(uri: Uri): String? =
        if (uri.pathSegments.firstOrNull() == "document") runCatching { item(uri.pathSegments[1]).mime }.getOrNull() else null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openFile(uri, mode, null)

    override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (uri.pathSegments.firstOrNull() != "document") throw FileNotFoundException(uri.toString())
        val item = item(uri.pathSegments[1])
        if (item.folder) throw FileNotFoundException("${item.name} is a folder")
        val writing = mode.contains('w') || mode.contains('a')
        if (!writing) {
            return ParcelFileDescriptor.open(download(item), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        // Saving from another app: write locally, upload once it's closed.
        val dir = File(context!!.cacheDir, "drive-out/${UUID.randomUUID()}").apply { mkdirs() }
        val file = File(dir, item.name)
        if (!item.id.startsWith(NEW) && (mode.contains('r') || mode.contains('a')) && !mode.contains('t')) {
            download(item).copyTo(file, overwrite = true)
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode), closer) { e ->
            if (e == null) {
                upload(item, file)
            } else {
                Log.w(TAG, "Not uploading ${item.name}: ${e.message}")
                dir.deleteRecursively()
            }
        }
    }

    override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor? {
        if (uri.pathSegments.firstOrNull() != "thumb") {
            return AssetFileDescriptor(openFile(uri, mode, signal), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
        // Only for photos already downloaded: fetching every photo in a
        // folder just for thumbnails would be slow and use a lot of data.
        val item = item(uri.pathSegments[1])
        val file = cached(item)?.takeIf { item.mime.startsWith("image/") } ?: throw FileNotFoundException("No thumbnail")
        return AssetFileDescriptor(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? = openAssetFile(uri, mode, null)

    // ── changes ─────────────────────────────────────────────────────────────

    /** create, rename, move, delete and isChild; failures come back as {error, notFound}. */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val x = extras ?: Bundle()
        return try {
            when (method) {
                "create" -> Bundle().apply { putString("id", create(arg!!, x.getString("mime")!!, x.getString("name")!!)) }
                "rename" -> Bundle().apply { putString("id", rename(arg!!, x.getString("name")!!)) }
                "move" -> Bundle().apply { putString("id", move(arg!!, x.getString("target")!!)) }
                "delete" -> Bundle().also { delete(arg!!) }
                "isChild" -> Bundle().apply { putBoolean("result", isChild(arg!!, x.getString("id")!!)) }
                else -> Bundle().apply { putString("error", "Unknown request $method") }
            }
        } catch (e: FileNotFoundException) {
            Bundle().apply {
                putString("error", e.message ?: "That item is no longer in iCloud Drive.")
                putBoolean("notFound", true)
            }
        } catch (e: Exception) {
            Bundle().apply { putString("error", e.message ?: "Couldn't reach iCloud.") }
        }
    }

    private fun create(parentId: String, mimeType: String, displayName: String): String {
        val parent = resolve(parentId)
        val name = uniqueName(parent, withExtension(displayName, mimeType))
        if (mimeType == Document.MIME_TYPE_DIR) {
            val made = parse(drive("drive_mkdir", JSONObject().put("parent", parent).put("name", name)))
            changed(parent)
            return made.id
        }
        val id = NEW + UUID.randomUUID()
        pending[id] = Item(id, parent, name, false, 0, System.currentTimeMillis(), null)
        notifyChildren(parent)
        return id
    }

    private fun rename(documentId: String, displayName: String): String {
        val item = item(documentId)
        if (item.id.startsWith(NEW)) {
            pending[item.id] = item.copy(name = displayName)
            notifyChildren(item.parent)
            return item.id
        }
        val renamed = parse(drive("drive_rename", JSONObject().put("id", item.id).put("parent", item.parent).put("name", displayName)))
        if (renamed.id != item.id) replaced[item.id] = renamed.id
        changed(item.parent)
        return renamed.id
    }

    private fun move(documentId: String, targetId: String): String {
        val item = item(documentId)
        val target = resolve(targetId)
        if (item.id.startsWith(NEW)) {
            pending[item.id] = item.copy(parent = target)
            notifyChildren(item.parent)
            notifyChildren(target)
            return item.id
        }
        val moved = parse(drive("drive_move", JSONObject().put("id", item.id).put("parent", item.parent).put("to", target)))
        if (moved.id != item.id) replaced[item.id] = moved.id
        changed(item.parent)
        changed(target)
        return moved.id
    }

    private fun delete(documentId: String) {
        val item = item(documentId)
        if (pending.remove(item.id) == null) {
            drive("drive_delete", JSONObject().put("id", item.id).put("parent", item.parent))
            items.remove(item.id)
        }
        changed(item.parent)
    }

    private fun isChild(parentId: String, documentId: String): Boolean {
        val parent = resolve(parentId)
        var id: String? = resolve(documentId)
        var hops = 0
        while (id != null && hops++ < 64) {
            if (id == parent) return true
            id = (items[id] ?: pending[id])?.parent
        }
        return parent == TOP
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun resolve(id: String): String {
        var current = id
        var hops = 0
        while (hops++ < 16) current = replaced[current] ?: return current
        return current
    }

    private fun item(documentId: String): Item {
        val id = resolve(documentId)
        if (id == TOP) return Item(TOP, null, "iCloud Drive", true, null, null, null)
        pending[id]?.let { return it }
        items[id]?.let { return it }
        // Not listed in this run (the Files app kept a link to it): ask iCloud.
        return parse(drive("drive_item", JSONObject().put("id", id)))
    }

    /** A helper call from a Files-app thread (they may block). */
    private fun drive(method: String, params: JSONObject): JSONObject = try {
        runBlocking { app.helper.drive(method, params) }
    } catch (e: HelperException) {
        Log.w(TAG, "$method: ${e.code} ${e.message}")
        throw when (e.code) {
            "not_found" -> FileNotFoundException(e.message)
            else -> IllegalStateException(message(e))
        }
    }

    private fun message(e: HelperException) = when (e.code) {
        "needs_signin", "not_configured" -> "Open Cloud Photos and sign in to see iCloud Drive."
        else -> e.message ?: "Couldn't reach iCloud."
    }

    private fun parse(o: JSONObject): Item {
        val item = Item(
            id = o.getString("id"),
            parent = if (o.isNull("parent")) null else o.optString("parent").ifEmpty { null },
            name = o.optString("name"),
            folder = o.optBoolean("folder"),
            size = if (o.isNull("size")) null else o.optLong("size"),
            modified = if (o.isNull("modified")) null else o.optLong("modified"),
            etag = o.optString("etag").ifEmpty { null },
        )
        if (item.id != TOP) items[item.id] = item
        return item
    }

    private fun load(parent: String) {
        if (!loading.add(parent)) return
        scope.launch {
            try {
                val result = app.helper.drive("drive_list", JSONObject().put("id", parent))
                val children = result.getJSONArray("items")
                val ids = (0 until children.length()).map { parse(children.getJSONObject(it)).id }
                listings[parent] = Listing(ids, System.currentTimeMillis())
                errors.remove(parent)
            } catch (e: HelperException) {
                Log.w(TAG, "drive_list $parent: ${e.code} ${e.message}")
                if (e.code == "not_found") listings.remove(parent)
                errors[parent] = message(e) to System.currentTimeMillis()
            } catch (e: Exception) {
                Log.w(TAG, "drive_list $parent", e)
                errors[parent] = "Couldn't list this folder." to System.currentTimeMillis()
            } finally {
                loading.remove(parent)
                notifyChildren(parent)
            }
        }
    }

    /** After a change in [parent]: list it again. */
    private fun changed(parent: String?) {
        val folder = parent ?: TOP
        listings[folder]?.let { listings[folder] = Listing(it.children, 0) }
        load(folder)
        notifyChildren(folder)
    }

    private fun notifyChildren(parent: String?) {
        val context = context ?: return
        context.contentResolver.notifyChange(uri(context, "children", parent ?: TOP), null)
    }

    private fun addRow(cursor: MatrixCursor, item: Item) {
        val flags = when {
            item.id == TOP -> Document.FLAG_DIR_SUPPORTS_CREATE
            item.folder -> Document.FLAG_DIR_SUPPORTS_CREATE or Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_REMOVE
            else -> Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE or Document.FLAG_SUPPORTS_REMOVE or
                (if (item.mime.startsWith("image/") && cached(item) != null) Document.FLAG_SUPPORTS_THUMBNAIL else 0)
        }
        cursor.newRow()
            .add(Document.COLUMN_DOCUMENT_ID, item.id)
            .add(Document.COLUMN_DISPLAY_NAME, item.name)
            .add(Document.COLUMN_MIME_TYPE, item.mime)
            .add(Document.COLUMN_SIZE, item.size)
            .add(Document.COLUMN_LAST_MODIFIED, item.modified)
            .add(Document.COLUMN_FLAGS, flags)
    }

    private fun cacheDir(item: Item): File {
        val digest = MessageDigest.getInstance("SHA-1").digest(item.id.toByteArray())
        return File(context!!.cacheDir, "drive/" + digest.joinToString("") { "%02x".format(it) })
    }

    /** The downloaded copy, if it's still the current version. */
    private fun cached(item: Item): File? {
        val dir = cacheDir(item)
        val file = File(dir, item.name)
        val etag = File(dir, ".etag").takeIf { it.exists() }?.readText()
        return file.takeIf { it.exists() && etag == (item.etag ?: "") }
    }

    private fun download(item: Item): File {
        cached(item)?.let {
            it.setLastModified(System.currentTimeMillis())
            return it
        }
        val dir = cacheDir(item).apply {
            deleteRecursively()
            mkdirs()
        }
        val file = File(dir, item.name)
        drive("drive_download", JSONObject().put("id", item.id).put("parent", item.parent).put("path", file.path))
        File(dir, ".etag").writeText(item.etag ?: "")
        trimCache()
        return file
    }

    private fun upload(item: Item, file: File) {
        scope.launch {
            try {
                val params = JSONObject().put("parent", item.parent ?: TOP).put("name", item.name).put("path", file.path)
                if (!item.id.startsWith(NEW)) params.put("replace", item.id)
                val saved = parse(app.helper.drive("drive_upload", params))
                if (saved.id != item.id) {
                    replaced[item.id] = saved.id
                    items.remove(item.id)
                }
                pending.remove(item.id)
                // Keep what was written as the cached copy.
                val dir = cacheDir(saved).apply {
                    deleteRecursively()
                    mkdirs()
                }
                if (file.renameTo(File(dir, saved.name))) File(dir, ".etag").writeText(saved.etag ?: "")
            } catch (e: Exception) {
                Log.w(TAG, "Upload of ${item.name} failed", e)
                Notices.uploadFailed(app, item.name, (e as? HelperException)?.let(::message) ?: e.message)
            } finally {
                file.parentFile?.deleteRecursively()
                changed(item.parent)
            }
        }
    }

    private fun trimCache() {
        val top = File(context!!.cacheDir, "drive")
        val dirs = top.listFiles()?.filter { it.isDirectory } ?: return
        var total = dirs.sumOf { d -> d.walk().filter { it.isFile }.sumOf { it.length() } }
        for (dir in dirs.sortedBy { it.walk().maxOfOrNull { f -> f.lastModified() } ?: 0 }) {
            if (total <= CACHE_LIMIT) break
            total -= dir.walk().filter { it.isFile }.sumOf { it.length() }
            dir.deleteRecursively()
        }
    }

    private fun uniqueName(parent: String, name: String): String {
        val taken = (listings[parent]?.children?.mapNotNull { items[it]?.name } ?: emptyList()) +
            pending.values.filter { it.parent == parent }.map { it.name }
        if (name !in taken) return name
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var n = 2
        while ("$stem $n$ext" in taken) n++
        return "$stem $n$ext"
    }

    private fun withExtension(name: String, mime: String): String {
        if (mime == Document.MIME_TYPE_DIR || name.contains('.')) return name
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: return name
        return "$name.$ext"
    }
}

/** Telling you about a save to iCloud Drive that didn't go through. */
internal object Notices {
    private const val CHANNEL = "drive"
    private var next = 1000

    fun uploadFailed(context: Context, name: String, reason: String?) {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                android.app.NotificationChannel(CHANNEL, "iCloud Drive", android.app.NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val notification = androidx.core.app.NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_icloud_drive)
            .setContentTitle("Couldn't save $name to iCloud Drive")
            .setContentText(reason ?: "Try again.")
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(next++, notification) }
    }
}
