package com.jridder.cloudphotos

import android.app.Application
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

class CloudPhotosApp : Application() {
    /** One per process: it holds the signed-in iCloud session. */
    val helper by lazy { Helper(this) }

    /** The saved Apple ID (written by the helper's sign-in) and session. */
    val account get() = File(filesDir, "account.json")
    val sessionDir get() = File(filesDir, "session")

    private val _uploaded = MutableSharedFlow<Int>(extraBufferCapacity = 8)

    /** Photos sent to iCloud in the background (camera uploads): the count. */
    val uploaded: SharedFlow<Int> = _uploaded

    fun notifyUploaded(count: Int) {
        _uploaded.tryEmit(count)
    }

    override fun onCreate() {
        super.onCreate()
        CameraUpload.schedule(this, update = false)
    }
}
