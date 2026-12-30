package com.syncbridge.android

import android.Manifest
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.syncbridge.android.core.SyncState
import com.syncbridge.android.services.SyncBridgeService
import com.syncbridge.android.ui.SyncBridgeApp
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var pendingAfterPermission: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val action = pendingAfterPermission
            pendingAfterPermission = null
            if (result.values.all { it }) action?.invoke()
            else if (action != null) Toast.makeText(this, "Permission needed for this feature", Toast.LENGTH_SHORT).show()
        }

    private val screenLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                SyncBridgeService.instance?.startScreenMirror(result.resultCode, data)
            } else {
                Toast.makeText(this, "Screen mirroring was not allowed", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Notifications only matter on Android 13+, and the service runs without them.
        if (Build.VERSION.SDK_INT >= 33) withPermissions(Manifest.permission.POST_NOTIFICATIONS) {}
        SyncBridgeService.start(this)

        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF1E3A8A))) {
                SyncBridgeApp(
                    onConnect = { host, port, pin, name -> connect(host, port, pin, name) },
                    onDisconnect = { disconnect() },
                    onCamera = { on, front -> toggleCamera(on, front) },
                    onAudio = { on -> toggleAudio(on) },
                    onScreen = { on -> toggleScreen(on) },
                    onClipboard = { on -> SyncBridgeService.instance?.setClipboard(on) },
                    onSendClipboard = { SyncBridgeService.instance?.clipboardSync?.sendCurrent() }
                )
            }
        }

        // The PC can ask for screen mirroring; consent has to come from this screen.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SyncState.screenRequests.collect { toggleScreen(true) }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Android only lets us read the clipboard while focused: push any new copy now.
        if (hasFocus && SyncState.connection.value.status == SyncState.Status.Connected &&
            SyncState.features.value.clipboard
        ) {
            SyncBridgeService.instance?.clipboardSync?.sendCurrent()
        }
    }

    private fun connect(host: String, port: Int, pin: String, name: String) {
        val intent = android.content.Intent(this, SyncBridgeService::class.java)
            .setAction(SyncBridgeService.ACTION_CONNECT)
            .putExtra(SyncBridgeService.EXTRA_HOST, host)
            .putExtra(SyncBridgeService.EXTRA_PORT, port)
            .putExtra(SyncBridgeService.EXTRA_PIN, pin)
            .putExtra(SyncBridgeService.EXTRA_NAME, name)
        SyncBridgeService.start(this, intent)
    }

    private fun disconnect() {
        SyncBridgeService.start(
            this, android.content.Intent(this, SyncBridgeService::class.java)
                .setAction(SyncBridgeService.ACTION_DISCONNECT)
        )
    }

    private fun toggleCamera(on: Boolean, front: Boolean) {
        val svc = SyncBridgeService.instance ?: return
        if (!on) { svc.stopCamera(); return }
        withPermissions(Manifest.permission.CAMERA) { svc.startCamera(front) }
    }

    private fun toggleAudio(on: Boolean) {
        val svc = SyncBridgeService.instance ?: return
        if (!on) { svc.stopAudio(); return }
        withPermissions(Manifest.permission.RECORD_AUDIO) { svc.startAudio() }
    }

    private fun toggleScreen(on: Boolean) {
        val svc = SyncBridgeService.instance ?: return
        if (!on) { svc.stopScreenMirror(); return }
        val pm = getSystemService(MediaProjectionManager::class.java)
        screenLauncher.launch(pm.createScreenCaptureIntent())
    }

    private fun withPermissions(vararg perms: String, action: () -> Unit) {
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) action()
        else {
            pendingAfterPermission = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }
}
