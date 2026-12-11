package com.jridder.cloudphotos

import android.content.Context
import android.content.pm.ApplicationInfo
import com.chaquo.python.PyException
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject

class HelperException(val code: String, message: String) : Exception(message)

/** Receives the helper's streamed events; called from Python. */
interface HelperListener {
    fun onEvent(json: String)
}

/**
 * The desktop app's photos_helper.py, run in this process through Chaquopy
 * (see android_bridge.py). Photos calls run one at a time on their own
 * thread; iCloud Drive calls (the Files app) get a second one, so browsing
 * files doesn't wait behind a library scan. The two share the session, as
 * icloud-linux's parallel folder listing does.
 */
class Helper(private val context: Context) {
    private val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "icloud-helper") }.asCoroutineDispatcher()
    private val driveDispatcher = Executors.newFixedThreadPool(2) { Thread(it, "icloud-drive") }.asCoroutineDispatcher()
    private var bridge: PyObject? = null

    @Volatile
    private var onEvent: ((JSONObject) -> Unit)? = null

    /** Whether the helper holds a working session (connect, or a sign-in, went through). */
    @Volatile
    var connected = false
        private set

    /**
     * In debug builds, a fake library in the app's files (fake/library.json,
     * from tests/make_fake_library.py; see android/README.md) stands in for
     * iCloud, for tests and screenshots.
     */
    val fakeDir: File? = context.filesDir.resolve("fake").takeIf {
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && it.resolve("library.json").exists()
    }

    @Synchronized
    private fun bridge(): PyObject = bridge ?: run {
        if (!Python.isStarted()) Python.start(AndroidPlatform(context))
        val module = Python.getInstance().getModule("android_bridge")
        val listener = object : HelperListener {
            override fun onEvent(json: String) {
                onEvent?.invoke(JSONObject(json))
            }
        }
        module.callAttr("start", listener, context.filesDir.absolutePath, TimeZone.getDefault().id, fakeDir?.absolutePath)
        module.also { bridge = it }
    }

    /** Debug builds: loads pyicloud and its dependencies without signing in. */
    suspend fun selftest(): String = withContext(dispatcher) {
        try {
            "OK: " + bridge().callAttr("selftest").toString()
        } catch (e: PyException) {
            "FAILED: ${e.message}"
        }
    }

    /**
     * Calls a helper method (see photos_helper.py's docstring). [events]
     * gets each event the call streams, on the helper's thread, before the
     * call returns.
     */
    suspend fun call(
        method: String,
        params: JSONObject = JSONObject(),
        events: ((JSONObject) -> Unit)? = null,
    ): JSONObject = withContext(dispatcher) {
        onEvent = events
        try {
            invoke(method, params)
        } finally {
            onEvent = null
        }
    }

    /** An iCloud Drive call (drive_helper.py), connecting first if need be. */
    suspend fun drive(method: String, params: JSONObject): JSONObject {
        if (!connected) connect()
        return withContext(driveDispatcher) {
            try {
                invoke(method, params)
            } catch (e: HelperException) {
                if (e.code != "not_connected") throw e
                // Signed in again elsewhere meanwhile, or not yet: once more.
                connect()
                invoke(method, params)
            }
        }
    }

    private val app get() = context.applicationContext as CloudPhotosApp

    /** Resumes the saved session (as the app does on start). */
    suspend fun connect(): JSONObject =
        call("connect", JSONObject().put("account", app.account.path).put("session_dir", app.sessionDir.path))

    private fun invoke(method: String, params: JSONObject): JSONObject {
        try {
            val reply = JSONObject(bridge().callAttr("call", method, params.toString()).toString())
            reply.optJSONObject("error")?.let {
                val code = it.optString("code", "failed")
                if (code == "needs_signin" || code == "not_configured" || code == "not_connected") connected = false
                throw HelperException(code, it.optString("message", "Something went wrong."))
            }
            val result = reply.optJSONObject("result") ?: JSONObject()
            if (method == "connect" || (method in setOf("signin", "verify") && result.has("apple_id"))) connected = true
            return result
        } catch (e: PyException) {
            throw HelperException("failed", e.message ?: "The iCloud helper failed.")
        }
    }
}
