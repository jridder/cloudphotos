package com.jridder.cloudphotos

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

sealed interface Screen {
    data object Starting : Screen
    data class SignIn(val reason: String? = null, val error: String? = null, val busy: Boolean = false) : Screen
    data class Code(val error: String? = null, val busy: Boolean = false) : Screen
    data object Library : Screen
}

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val cloudPhotos = app as CloudPhotosApp
    private val helper = cloudPhotos.helper
    private val store = LibraryStore(app.filesDir)
    private val account = cloudPhotos.account
    private val sessionDir = cloudPhotos.sessionDir

    val media = Media(app.cacheDir) { renewLinks(it) }

    private val _screen = MutableStateFlow<Screen>(Screen.Starting)
    val screen: StateFlow<Screen> = _screen

    private val _assets = MutableStateFlow<List<Asset>>(emptyList())
    val assets: StateFlow<List<Asset>> = _assets

    private val _albums = MutableStateFlow<List<Album>>(emptyList())
    val albums: StateFlow<List<Album>> = _albums

    /** Recently Deleted, newest deletion first as far as known. */
    private val _deleted = MutableStateFlow<List<Trashed>>(emptyList())
    val deleted: StateFlow<List<Trashed>> = _deleted

    /** What's happening in the background ("Loading your library…"), or null. */
    private val _status = MutableStateFlow<String?>(null)
    val status: StateFlow<String?> = _status

    private val _appleId = MutableStateFlow<String?>(null)
    val appleId: StateFlow<String?> = _appleId

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    /** Intents to start (share sheets); the activity collects them. */
    private val _intents = Channel<Intent>(Channel.BUFFERED)
    val intents = _intents.receiveAsFlow()

    fun message(text: String) {
        _messages.trySend(text)
    }

    private var syncToken: String? = null
    private var syncing: Job? = null

    init {
        viewModelScope.launch { start() }
        // Camera uploads (and imports) show up through the change feed.
        viewModelScope.launch { cloudPhotos.uploaded.collect { bringIn() } }
    }

    private suspend fun start() {
        val saved = withContext(Dispatchers.IO) { store.load() }
        if (saved != null && account.exists()) {
            syncToken = saved.syncToken
            _appleId.value = saved.appleId
            _assets.value = saved.assets.newestFirst()
            _albums.value = saved.albums
            _deleted.value = saved.deleted.unexpired()
            _screen.value = Screen.Library
        }
        if (!account.exists()) {
            withContext(Dispatchers.IO) { store.clear() }
            _screen.value = Screen.SignIn()
            return
        }
        if (connect()) sync()
    }

    /** Resumes the saved session; false (and the right screen) if that fails. */
    private suspend fun connect(): Boolean {
        _status.value = "Connecting to iCloud…"
        try {
            val result = helper.call("connect", params("account" to account.path, "session_dir" to sessionDir.path))
            _appleId.value = result.optString("apple_id").ifEmpty { null }
            _screen.value = Screen.Library
            return true
        } catch (e: HelperException) {
            when (e.code) {
                "not_configured" -> _screen.value = Screen.SignIn()
                "needs_signin" -> _screen.value = Screen.SignIn(reason = "iCloud needs you to sign in again.")
                else -> {
                    // Offline, most likely: keep showing what's saved.
                    _screen.value = Screen.Library
                    _messages.send("Couldn't reach iCloud. ${e.message}")
                }
            }
            return false
        } finally {
            _status.value = null
        }
    }

    /** Whether the helper has a session, connecting first if need be. */
    private suspend fun connected(): Boolean = helper.connected || connect()

    fun refresh() {
        viewModelScope.launch {
            if (connected()) sync()
        }
    }

    private fun sync(): Job {
        syncing?.takeIf { it.isActive }?.let { return it }
        return viewModelScope.launch {
            try {
                val token = syncToken
                if (token == null) {
                    scan()
                } else {
                    val changes = helper.call("changes", params("since" to token))
                    when {
                        changes.optBoolean("full_scan") -> scan()
                        // Album lists only come with a full scan, as on the desktop.
                        changes.optBoolean("albums_changed") -> {
                            apply(changes)
                            scan()
                        }
                        else -> apply(changes)
                    }
                }
            } catch (e: HelperException) {
                failed(e)
            } finally {
                _status.value = null
            }
        }.also { syncing = it }
    }

    /** New uploads take iCloud a moment to index: look for them a few times. */
    private var bringingIn: Job? = null

    private fun bringIn() {
        bringingIn?.cancel()
        bringingIn = viewModelScope.launch {
            for (wait in listOf(3_000L, 10_000L, 30_000L)) {
                delay(wait)
                if (connected()) sync().join()
            }
        }
    }

    private suspend fun scan() {
        val found = ArrayList<Asset>()
        var albums: List<Album>? = null
        val showAsTheyCome = _assets.value.isEmpty()
        var lastShown = 0L
        _status.value = "Loading your library…"
        val result = helper.call("scan") { event ->
            if (event.optString("event") == "albums") {
                albums = Album.parseAll(event.optJSONArray("albums"))
                return@call
            }
            if (event.optString("event") != "assets") return@call
            val items = event.optJSONArray("items") ?: return@call
            synchronized(found) {
                for (i in 0 until items.length()) Asset.parse(items.getJSONObject(i))?.let(found::add)
                _status.value = "Loading your library… ${"%,d".format(found.size)} items"
                val now = SystemClock.elapsedRealtime()
                if (showAsTheyCome && now - lastShown > 1000) {
                    lastShown = now
                    _assets.value = found.newestFirst()
                }
            }
        }
        val known = knownAssets()
        val trashed = trashedList(result.optJSONArray("recently_deleted"), known)
        val inTrash = trashed.mapTo(HashSet()) { it.asset.id }
        val assets = synchronized(found) { found.filter { it.id !in inTrash }.newestFirst() }
        syncToken = result.optString("sync_token").ifEmpty { null }
        _assets.value = assets
        _deleted.value = trashed.unexpired()
        albums?.let { _albums.value = it }
        save()
    }

    private suspend fun apply(changes: JSONObject) {
        val known = knownAssets()
        val byId = LinkedHashMap<String, Asset>()
        _assets.value.associateByTo(byId) { it.id }
        val trash = LinkedHashMap<String, Trashed>()
        _deleted.value.associateByTo(trash) { it.asset.id }

        val updated = changes.optJSONArray("assets") ?: JSONArray()
        for (i in 0 until updated.length()) {
            Asset.parse(updated.getJSONObject(i))?.let {
                byId[it.id] = it
                trash.remove(it.id) // recovered elsewhere
            }
        }
        for (t in trashedList(changes.optJSONArray("trashed"), known)) {
            byId.remove(t.asset.id)
            trash[t.asset.id] = t
        }
        for (id in ids(changes.optJSONArray("removed"))) {
            byId.remove(id)
            trash.remove(id)
        }
        syncToken = changes.optString("sync_token").ifEmpty { syncToken }
        _assets.value = byId.values.toList().newestFirst()
        _deleted.value = trash.values.toList().unexpired()
        save()
    }

    private fun knownAssets(): Map<String, Asset> =
        _assets.value.associateBy { it.id } + _deleted.value.associate { it.asset.id to it.asset }

    private fun trashedList(array: JSONArray?, known: Map<String, Asset>): List<Trashed> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            when (val item = array.get(i)) {
                is JSONObject -> Trashed.parse(item, known::get)
                is String -> known[item]?.let { Trashed(it, null) }
                else -> null
            }
        }
    }

    private fun List<Trashed>.unexpired(): List<Trashed> {
        val now = System.currentTimeMillis() / 1000.0
        return filter { (it.expires ?: Double.MAX_VALUE) > now }.sortedBy { it.expires ?: Double.MAX_VALUE }
    }

    private suspend fun save() {
        val token = syncToken
        val appleId = _appleId.value
        val assets = _assets.value
        val albums = _albums.value
        val deleted = _deleted.value
        withContext(Dispatchers.IO) { store.save(token, appleId, assets, albums, deleted) }
    }

    /** Fresh download links for [asset]; also kept in the library. */
    private suspend fun renewLinks(asset: Asset): Asset? = freshUrls(asset, stream = false)?.let { urls ->
        val fresh = asset.withUrls(urls)
        withContext(Dispatchers.Main) {
            _assets.value = _assets.value.map { if (it.id == asset.id) fresh else it }
            _deleted.value = _deleted.value.map { if (it.asset.id == asset.id) it.copy(asset = fresh) else it }
        }
        fresh
    }

    private suspend fun freshUrls(asset: Asset, stream: Boolean): JSONObject? = try {
        helper.call(
            "urls",
            JSONObject()
                .put("ids", JSONArray().put(asset.id))
                .put("masters", JSONObject().put(asset.id, asset.master))
                .put("stream", stream),
        ).optJSONObject(asset.id)
    } catch (e: HelperException) {
        null
    }

    /**
     * A fresh link for playing [asset]: [key] "original" for a video,
     * "live" for a Live Photo's motion. Apple's smaller H.264 copy when
     * there is one (any phone decodes it, and it's lighter on data; an
     * iPhone original can be 10-bit Dolby Vision HEVC), else the file
     * itself. Saved links expire within minutes, so it's always fresh.
     */
    suspend fun link(asset: Asset, key: String): String? {
        val urls = freshUrls(asset, stream = true) ?: return asset.resources[key]?.url
        val stream = urls.optString(if (key == "live") "stream_live" else "stream").ifEmpty { null }
        return stream ?: urls.optString(key).ifEmpty { null } ?: asset.resources[key]?.url
    }

    private suspend fun failed(e: HelperException) {
        when (e.code) {
            "needs_signin" -> _screen.value = Screen.SignIn(reason = "iCloud needs you to sign in again.")
            else -> _messages.send(e.message ?: "Something went wrong.")
        }
    }

    // ── changing photos ─────────────────────────────────────────────────────

    private fun replace(asset: Asset) {
        _assets.value = _assets.value.map { if (it.id == asset.id) asset else it }
    }

    fun setFavorite(asset: Asset, value: Boolean) {
        replace(asset.withFavorite(value))
        viewModelScope.launch {
            try {
                if (!connected()) throw HelperException("not_connected", "Not connected to iCloud.")
                helper.call("favorite", params("id" to asset.id, "master" to asset.master, "value" to value))
                save()
            } catch (e: HelperException) {
                replace(asset)
                _messages.send("Couldn't change the favorite: ${e.message}")
            }
        }
    }

    /** Moves [asset] to Recently Deleted (iCloud keeps it 30 days). */
    fun delete(asset: Asset) {
        val before = _assets.value
        _assets.value = before.filter { it.id != asset.id }
        _deleted.value = listOf(Trashed(asset, System.currentTimeMillis() / 1000.0 + 30 * 86400)) + _deleted.value
        viewModelScope.launch {
            try {
                if (!connected()) throw HelperException("not_connected", "Not connected to iCloud.")
                helper.call("delete", params("id" to asset.id, "master" to asset.master))
                save()
            } catch (e: HelperException) {
                _assets.value = before
                _deleted.value = _deleted.value.filter { it.asset.id != asset.id }
                _messages.send("Couldn't delete it: ${e.message}")
            }
        }
    }

    fun recover(item: Trashed) {
        _deleted.value = _deleted.value.filter { it.asset.id != item.asset.id }
        _assets.value = (_assets.value + item.asset).newestFirst()
        viewModelScope.launch {
            try {
                if (!connected()) throw HelperException("not_connected", "Not connected to iCloud.")
                helper.call("recover", params("id" to item.asset.id, "master" to item.asset.master))
                save()
            } catch (e: HelperException) {
                _assets.value = _assets.value.filter { it.id != item.asset.id }
                _deleted.value = listOf(item) + _deleted.value
                _messages.send("Couldn't recover it: ${e.message}")
            }
        }
    }

    /** Removes [item] from Recently Deleted for good. */
    fun purge(item: Trashed) {
        _deleted.value = _deleted.value.filter { it.asset.id != item.asset.id }
        viewModelScope.launch {
            try {
                if (!connected()) throw HelperException("not_connected", "Not connected to iCloud.")
                helper.call("purge", params("id" to item.asset.id, "master" to item.asset.master))
                save()
            } catch (e: HelperException) {
                _deleted.value = listOf(item) + _deleted.value
                _messages.send("Couldn't delete it: ${e.message}")
            }
        }
    }

    // ── to and from the phone ───────────────────────────────────────────────

    private suspend fun original(asset: Asset): File? {
        _status.value = "Downloading ${asset.filename}…"
        try {
            return media.file(asset, "original") ?: run {
                _messages.send("Couldn't download ${asset.filename} from iCloud.")
                null
            }
        } finally {
            _status.value = null
        }
    }

    /** Saves [asset]'s original into the phone's gallery. */
    fun saveToPhone(asset: Asset) {
        viewModelScope.launch {
            val file = original(asset) ?: return@launch
            try {
                withContext(Dispatchers.IO) {
                    Files.saveToPhone(getApplication(), file, asset.filename, (asset.taken * 1000).toLong())
                }
                _messages.send("Saved to Pictures › Cloud Photos")
            } catch (e: Exception) {
                _messages.send("Couldn't save it: ${e.message}")
            }
        }
    }

    fun share(asset: Asset) {
        viewModelScope.launch {
            val file = original(asset) ?: return@launch
            try {
                val (shared, mime) = withContext(Dispatchers.IO) { Files.forSharing(getApplication(), file, asset.filename) }
                _intents.send(Files.shareIntent(getApplication(), shared, mime))
            } catch (e: Exception) {
                _messages.send("Couldn't share it: ${e.message}")
            }
        }
    }

    /** A copy of [asset]'s original, for the editor. */
    suspend fun originalForEditing(asset: Asset): File? = original(asset)

    /** Adds photos and videos from the phone (the picker, or another app's Share). */
    fun importFrom(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            if (!connected()) {
                _messages.send("Connect to iCloud first, then try again.")
                return@launch
            }
            var added = 0
            var duplicates = 0
            var failed = 0
            val dir = File(getApplication<Application>().cacheDir, "import")
            for ((index, uri) in uris.withIndex()) {
                _status.value = "Importing to iCloud · ${index + 1} of ${uris.size}"
                val folder = File(dir, index.toString())
                try {
                    val file = withContext(Dispatchers.IO) { Files.copyIn(getApplication(), uri, folder) }
                    val result = helper.call("import", params("path" to file.path))
                    if (result.optBoolean("duplicate")) duplicates++ else added++
                } catch (e: HelperException) {
                    failed++
                    if (e.code == "needs_signin" || e.code == "not_connected") {
                        failed += uris.size - index - 1
                        break
                    }
                } catch (e: Exception) {
                    failed++
                } finally {
                    withContext(Dispatchers.IO) { folder.deleteRecursively() }
                }
            }
            _status.value = null
            _messages.send(importSummary(added, duplicates, failed))
            if (added > 0) bringIn()
        }
    }

    /** Uploads an edited copy ([file], a JPEG) as a new photo. */
    suspend fun saveEdit(file: File): Boolean {
        _status.value = "Saving to iCloud…"
        try {
            if (!connected()) throw HelperException("not_connected", "Not connected to iCloud.")
            val result = helper.call("upload", params("path" to file.path))
            result.optJSONObject("asset")?.let(Asset::parse)?.let { asset ->
                _assets.value = (_assets.value.filter { it.id != asset.id } + asset).newestFirst()
                save()
            }
            _messages.send("Saved as a new photo")
            bringIn()
            return true
        } catch (e: HelperException) {
            _messages.send("Couldn't save the edit: ${e.message}")
            return false
        } finally {
            _status.value = null
        }
    }

    // ── signing in ──────────────────────────────────────────────────────────

    fun signIn(username: String, password: String) {
        val reason = (_screen.value as? Screen.SignIn)?.reason
        _screen.value = Screen.SignIn(reason = reason, busy = true)
        viewModelScope.launch {
            try {
                val result = helper.call(
                    "signin",
                    params("username" to username.trim(), "password" to password, "account" to account.path, "session_dir" to sessionDir.path),
                )
                if (result.optBoolean("needs_code")) {
                    _screen.value = Screen.Code()
                } else {
                    signedIn(result)
                }
            } catch (e: HelperException) {
                _screen.value = Screen.SignIn(reason = reason, error = e.message)
            }
        }
    }

    fun verify(code: String) {
        _screen.value = Screen.Code(busy = true)
        viewModelScope.launch {
            try {
                signedIn(helper.call("verify", params("code" to code.trim())))
            } catch (e: HelperException) {
                _screen.value = Screen.Code(error = e.message)
            }
        }
    }

    fun cancelCode() {
        _screen.value = Screen.SignIn()
    }

    private suspend fun signedIn(result: JSONObject) {
        val appleId = result.optString("apple_id").ifEmpty { null }
        // Another Apple ID than the saved library's: start over.
        if (appleId != _appleId.value) {
            syncToken = null
            _assets.value = emptyList()
            _albums.value = emptyList()
            _deleted.value = emptyList()
            withContext(Dispatchers.IO) { store.clear() }
        }
        _appleId.value = appleId
        _screen.value = Screen.Library
        DriveService.signedInOrOut(getApplication())
        sync()
        CameraUpload.runNow(getApplication())
    }

    /** iCloud Drive, through the iCloud Drive app; a hint if it isn't installed. */
    fun openDrive() {
        val app = getApplication<CloudPhotosApp>()
        val intent = DriveService.openDriveIntent(app)
        if (intent == null) {
            viewModelScope.launch { _messages.send("Install the iCloud Drive app to see iCloud Drive in the Files app.") }
        } else {
            viewModelScope.launch { _intents.send(intent) }
        }
    }

    fun signOut() {
        viewModelScope.launch {
            syncing?.cancel()
            syncToken = null
            _assets.value = emptyList()
            _albums.value = emptyList()
            _deleted.value = emptyList()
            _appleId.value = null
            CameraUpload.setEnabled(getApplication(), false)
            withContext(Dispatchers.IO) {
                account.delete()
                sessionDir.deleteRecursively()
                store.clear()
                media.clear()
            }
            DriveService.signedInOrOut(getApplication())
            _screen.value = Screen.SignIn()
        }
    }

    private fun params(vararg pairs: Pair<String, Any>) = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } }

    private fun ids(array: JSONArray?): Set<String> = buildSet {
        if (array == null) return@buildSet
        for (i in 0 until array.length()) {
            when (val item = array.get(i)) {
                is JSONObject -> item.optString("id").ifEmpty { null }?.let(::add)
                is String -> add(item)
            }
        }
    }
}

fun importSummary(added: Int, duplicates: Int, failed: Int): String {
    fun items(n: Int) = if (n == 1) "1 item" else "$n items"
    val parts = buildList {
        if (added > 0) add("Imported ${items(added)}")
        if (duplicates > 0) add(if (duplicates == 1) "1 was already in iCloud" else "$duplicates were already in iCloud")
        if (failed > 0) add("${items(failed)} couldn't be imported")
    }
    return parts.joinToString(" · ").ifEmpty { "Nothing to import" }
}
