package com.jridder.cloudphotos.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jridder.cloudphotos.CameraUpload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Settings for uploading this phone's camera roll to iCloud Photos. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UploadSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(CameraUpload.settings(context)) }
    var status by remember { mutableStateOf(CameraUpload.status(context)) }
    var canRead by remember { mutableStateOf(CameraUpload.canRead(context)) }
    var askExisting by remember { mutableStateOf(false) }
    var existing by remember { mutableIntStateOf(0) }

    BackHandler(onBack = onBack)

    // Refresh what the background work reports.
    LaunchedEffect(Unit) {
        while (true) {
            status = CameraUpload.status(context)
            canRead = CameraUpload.canRead(context)
            delay(2000)
        }
    }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        canRead = CameraUpload.canRead(context)
        if (canRead) askExisting = true
    }
    LaunchedEffect(askExisting) {
        if (askExisting) {
            // Everything under DCIM (and Screenshots) right now.
            existing = withContext(Dispatchers.IO) { runCatching { CameraUpload.pending(context, since = 0).size }.getOrDefault(0) }
        }
    }

    fun turnOn() {
        if (CameraUpload.canRead(context)) askExisting = true else permissions.launch(CameraUpload.permissions())
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Upload from This Phone") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            Toggle(
                "Upload new photos and videos",
                "Like iCloud Photos on an iPhone: whatever your camera takes goes to iCloud in the background.",
                settings.enabled,
            ) { on ->
                if (on) {
                    turnOn()
                } else {
                    CameraUpload.setEnabled(context, false)
                    settings = CameraUpload.settings(context)
                }
            }
            HorizontalDivider()
            Toggle("Only on Wi-Fi", "Wait for Wi-Fi rather than use mobile data.", settings.wifiOnly, enabled = settings.enabled) {
                CameraUpload.setWifiOnly(context, it)
                settings = CameraUpload.settings(context)
            }
            Toggle("Include screenshots", null, settings.screenshots, enabled = settings.enabled) {
                CameraUpload.setScreenshots(context, it)
                settings = CameraUpload.settings(context)
            }
            HorizontalDivider()

            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (settings.enabled && !canRead) {
                    Text(
                        "Cloud Photos can't see your photos and videos. Allow access to all of them in Settings › Apps › Cloud Photos › Permissions.",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                        )
                    }) { Text("Open Settings") }
                }
                if (settings.enabled) {
                    val ago = System.currentTimeMillis() - status.lastRun * 1000
                    val last = when {
                        status.lastRun == 0L -> "Not checked yet"
                        ago < 60_000 -> "Last checked just now"
                        else -> "Last checked " + DateUtils.getRelativeTimeSpanString(status.lastRun * 1000, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    }
                    Text(last, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        buildString {
                            append("%,d uploaded".format(status.uploaded))
                            if (status.pending > 0) append(" · %,d waiting".format(status.pending))
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    status.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                    OutlinedButton(onClick = { CameraUpload.runNow(context) }) { Text("Upload Now") }
                }
                Text(
                    "Uploads photos and videos from your camera (the DCIM folder), plus screenshots if you choose. " +
                        "iCloud recognizes photos it already has, so nothing is added twice. " +
                        "Photos keep their date and location.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (askExisting) {
        AlertDialog(
            onDismissRequest = { askExisting = false },
            title = { Text("Upload what's already here?") },
            text = {
                Text(
                    if (existing > 0) {
                        "There are %,d photos and videos on this phone already. Upload them too, or only new ones from now on?".format(existing)
                    } else {
                        "Upload photos and videos already on this phone too, or only new ones from now on?"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askExisting = false
                    CameraUpload.setEnabled(context, true, includeExisting = true)
                    settings = CameraUpload.settings(context)
                }) { Text(if (existing > 0) "Upload All %,d".format(existing) else "Upload All") }
            },
            dismissButton = {
                TextButton(onClick = {
                    askExisting = false
                    CameraUpload.setEnabled(context, true, includeExisting = false)
                    settings = CameraUpload.settings(context)
                }) { Text("Only New Ones") }
            },
        )
    }
}

@Composable
private fun Toggle(title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
