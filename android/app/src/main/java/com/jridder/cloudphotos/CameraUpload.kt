package com.jridder.cloudphotos

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject

/**
 * Uploads photos and videos taken on this phone to iCloud Photos, as an
 * iPhone does: whatever the camera saves under DCIM (and, if chosen,
 * screenshots) after it was turned on, or everything if "include what's
 * already here" was chosen. iCloud spots files it already has, so a
 * re-upload never makes a second copy.
 */
object CameraUpload {
    private const val PREFS = "camera_upload"
    private const val PERIODIC = "camera-upload"
    private const val TRIGGER = "camera-upload-new-media"
    private const val CHANNEL = "uploads"
    private const val NOTIFICATION = 1

    /** One upload run at a time (the periodic, new-media and manual runs overlap). */
    internal val running = Mutex()

    data class Settings(
        val enabled: Boolean,
        val wifiOnly: Boolean,
        val screenshots: Boolean,
        /** Unix seconds: media added before this isn't uploaded. */
        val since: Long,
    )

    data class Status(val lastRun: Long, val uploaded: Int, val pending: Int, val error: String?)

    fun settings(context: Context): Settings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Settings(
            enabled = p.getBoolean("enabled", false),
            wifiOnly = p.getBoolean("wifi_only", true),
            screenshots = p.getBoolean("screenshots", true),
            since = p.getLong("since", 0),
        )
    }

    fun status(context: Context): Status {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Status(p.getLong("last_run", 0), p.getInt("uploaded_total", 0), p.getInt("pending", 0), p.getString("error", null))
    }

    /** Turns uploading on or off; [includeExisting] also uploads what's already on the phone. */
    fun setEnabled(context: Context, enabled: Boolean, includeExisting: Boolean = false) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit {
            putBoolean("enabled", enabled)
            if (enabled) putLong("since", if (includeExisting) 0 else System.currentTimeMillis() / 1000)
            remove("error")
        }
        schedule(context)
        if (enabled) runNow(context)
    }

    fun setWifiOnly(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("wifi_only", value) }
        schedule(context)
    }

    fun setScreenshots(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean("screenshots", value) }
        runNow(context)
    }

    /** What the app needs to read the camera roll, with locations intact. */
    fun permissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
            add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    fun canRead(context: Context): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        return needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }

    /**
     * Arms the background work for the current settings. [update] replaces
     * what's armed (after a settings change); otherwise, as at every app
     * start, armed work is left alone so the 15-minute clock isn't reset.
     */
    fun schedule(context: Context, update: Boolean = true) {
        val work = WorkManager.getInstance(context)
        val settings = settings(context)
        if (!settings.enabled) {
            work.cancelUniqueWork(PERIODIC)
            work.cancelUniqueWork(TRIGGER)
            return
        }
        work.enqueueUniquePeriodicWork(
            PERIODIC,
            if (update) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<CameraUploadWorker>(15, TimeUnit.MINUTES).setConstraints(constraints(settings)).build(),
        )
        watchForNewMedia(context, rearm = false)
    }

    /**
     * Runs as soon as the camera saves something. Each run arms the next
     * ([rearm]): queued behind the running one, since KEEP would see the
     * running work itself and arm nothing.
     */
    internal fun watchForNewMedia(context: Context, rearm: Boolean) {
        val settings = settings(context)
        if (!settings.enabled) return
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            TRIGGER,
            if (rearm) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CameraUploadWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf("rearm" to true))
                .build(),
        )
    }

    fun runNow(context: Context) {
        val settings = settings(context)
        if (!settings.enabled) return
        WorkManager.getInstance(context).enqueueUniqueWork(
            "camera-upload-now",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<CameraUploadWorker>().setConstraints(constraints(settings)).build(),
        )
    }

    private fun constraints(settings: Settings) = Constraints.Builder()
        .setRequiredNetworkType(if (settings.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .build()

    // ── the camera roll ─────────────────────────────────────────────────────

    data class Item(val uri: Uri, val key: String, val name: String, val video: Boolean, val size: Long)

    /** Camera-roll items not uploaded yet, oldest first ([since] overrides the setting). */
    fun pending(context: Context, since: Long? = null): List<Item> {
        val settings = settings(context).let { if (since != null) it.copy(since = since) else it }
        val done = uploadedKeys(context)
        val out = ArrayList<Item>()
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Files.getContentUri("external")
        }
        val pathColumn = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val folders = buildList {
            add("DCIM/%")
            if (settings.screenshots) {
                add("Pictures/Screenshots/%")
                add("DCIM/Screenshots/%")
            }
        }
        val where = buildString {
            append("(${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?))")
            append(" AND ${MediaStore.MediaColumns.DATE_ADDED} >= ?")
            append(" AND (")
            append(folders.joinToString(" OR ") { "$pathColumn LIKE ?" })
            append(")")
            if (Build.VERSION.SDK_INT >= 29) append(" AND ${MediaStore.MediaColumns.IS_PENDING} = 0")
        }
        val args = buildList {
            add(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString())
            add(MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString())
            add(settings.since.toString())
            folders.forEach { add(if (Build.VERSION.SDK_INT >= 29) it else "%/$it") }
        }.toTypedArray()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
        )
        context.contentResolver.query(collection, projection, where, args, "${MediaStore.MediaColumns.DATE_ADDED} ASC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val video = c.getInt(3) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val uri = ContentUris.withAppendedId(base, id)
                val key = "${if (video) "v" else "i"}$id"
                if (key in done) continue
                out.add(Item(uri, key, c.getString(1) ?: "$key", video, c.getLong(2)))
            }
        }
        return out
    }

    private fun uploadedFile(context: Context) = File(context.filesDir, "camera-uploaded.txt")

    private fun uploadedKeys(context: Context): Set<String> =
        uploadedFile(context).takeIf { it.exists() }?.readLines()?.toHashSet() ?: emptySet()

    internal fun markUploaded(context: Context, key: String) {
        uploadedFile(context).appendText("$key\n")
    }

    internal fun record(context: Context, uploaded: Int, pending: Int, error: String?) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit {
            putLong("last_run", System.currentTimeMillis() / 1000)
            putInt("uploaded_total", p.getInt("uploaded_total", 0) + uploaded)
            putInt("pending", pending)
            if (error == null) remove("error") else putString("error", error)
        }
    }

    // ── notification ────────────────────────────────────────────────────────

    internal fun foregroundInfo(context: Context, done: Int, total: Int): ForegroundInfo {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Uploads to iCloud", NotificationManager.IMPORTANCE_LOW))
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_upload)
            .setContentTitle("Uploading to iCloud Photos")
            .setContentText("$done of $total")
            .setProgress(total, done, false)
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION, notification)
        }
    }
}

class CameraUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as CloudPhotosApp
        if (!CameraUpload.running.tryLock()) {
            if (inputData.getBoolean("rearm", false)) CameraUpload.watchForNewMedia(app, rearm = true)
            return Result.success()
        }
        try {
            return upload(app)
        } finally {
            CameraUpload.running.unlock()
            if (inputData.getBoolean("rearm", false)) CameraUpload.watchForNewMedia(app, rearm = true)
        }
    }

    private suspend fun upload(app: CloudPhotosApp): Result {
        if (!CameraUpload.settings(app).enabled) return Result.success()
        if (!CameraUpload.canRead(app)) {
            CameraUpload.record(app, 0, 0, "Cloud Photos needs permission to see your photos and videos.")
            return Result.success()
        }
        if (!app.account.exists()) return Result.success()
        val items = CameraUpload.pending(app)
        if (items.isEmpty()) {
            CameraUpload.record(app, 0, 0, null)
            return Result.success()
        }

        val helper = app.helper
        try {
            if (!helper.connected) {
                helper.call("connect", JSONObject().put("account", app.account.path).put("session_dir", app.sessionDir.path))
            }
        } catch (e: HelperException) {
            CameraUpload.record(app, 0, items.size, e.message)
            return if (e.code == "needs_signin" || e.code == "not_configured") Result.success() else Result.retry()
        }

        runCatching { setForeground(CameraUpload.foregroundInfo(app, 0, items.size)) }
        val dir = File(app.cacheDir, "camera-upload").apply { mkdirs() }
        var sent = 0
        for ((index, item) in items.withIndex()) {
            if (isStopped) break
            // Keep the location: without the original, Android strips GPS from what apps read.
            val source = if (Build.VERSION.SDK_INT >= 29 &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
            ) {
                MediaStore.setRequireOriginal(item.uri)
            } else {
                item.uri
            }
            val file = File(File(dir, item.key).apply { mkdirs() }, item.name.replace('/', '_'))
            try {
                app.contentResolver.openInputStream(source)?.use { input -> file.outputStream().use { input.copyTo(it) } }
                    ?: continue
                helper.call("import", JSONObject().put("path", file.path))
                CameraUpload.markUploaded(app, item.key)
                sent++
            } catch (e: HelperException) {
                CameraUpload.record(app, sent, items.size - sent, e.message)
                if (sent > 0) app.notifyUploaded(sent)
                return when (e.code) {
                    "needs_signin", "not_connected" -> Result.success()
                    else -> Result.retry()
                }
            } catch (e: java.io.IOException) {
                // Deleted meanwhile, or unreadable: skip it this time.
            } finally {
                file.parentFile?.deleteRecursively()
            }
            runCatching { setForeground(CameraUpload.foregroundInfo(app, index + 1, items.size)) }
        }
        CameraUpload.record(app, sent, CameraUpload.pending(app).size, null)
        if (sent > 0) app.notifyUploaded(sent)
        return Result.success()
    }
}
