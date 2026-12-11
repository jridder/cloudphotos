package com.jridder.cloudphotos

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.jridder.cloudphotos.ui.CloudPhotosTheme
import com.jridder.cloudphotos.ui.CodeScreen
import com.jridder.cloudphotos.ui.LibraryRoot
import com.jridder.cloudphotos.ui.SignInScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val model: LibraryViewModel by viewModels()

    /** Photos another app shared to Cloud Photos, waiting for the library. */
    private val shared = MutableStateFlow<List<Uri>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && intent.getBooleanExtra("selftest", false)) {
            lifecycleScope.launch { Log.i("CloudPhotos", "selftest " + (application as CloudPhotosApp).helper.selftest()) }
        }
        if (savedInstanceState == null) receive(intent)
        lifecycleScope.launch { model.intents.collect { startActivity(it) } }
        setContent {
            CloudPhotosTheme {
                Surface(Modifier.fillMaxSize()) {
                    App(model, shared)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    /** "Share to Cloud Photos" from another app: import what it sent. */
    private fun receive(intent: Intent?) {
        val uris: List<Uri> = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(stream(intent))
            Intent.ACTION_SEND_MULTIPLE -> streams(intent)
            else -> emptyList()
        }
        if (uris.isNotEmpty()) shared.value = shared.value + uris
    }

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streams(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
}

@Composable
private fun App(model: LibraryViewModel, shared: MutableStateFlow<List<Uri>>) {
    val screen by model.screen.collectAsStateWithLifecycle()
    val incoming by shared.collectAsStateWithLifecycle()
    LaunchedEffect(screen, incoming) {
        if (screen == Screen.Library && incoming.isNotEmpty()) {
            model.importFrom(incoming)
            shared.value = emptyList()
        }
    }
    when (val s = screen) {
        Screen.Starting -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        is Screen.SignIn -> SignInScreen(s, onSignIn = model::signIn)
        is Screen.Code -> CodeScreen(s, onVerify = model::verify, onBack = model::cancelCode)
        Screen.Library -> LibraryRoot(model)
    }
}
