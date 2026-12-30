package com.syncbridge.android.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.gson.JsonObject
import com.syncbridge.android.MainActivity
import com.syncbridge.android.SyncBridgeApplication
import com.syncbridge.android.core.DeviceDiscovery
import com.syncbridge.android.core.MessageType
import com.syncbridge.android.core.SyncBridgeClient
import com.syncbridge.android.core.SyncMessage
import com.syncbridge.android.core.SyncState
import com.syncbridge.android.core.SyncState.Status
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service that holds the PC connection and runs the features,
 * so they keep working while the app is in the background.
 */
class SyncBridgeService : Service() {

    companion object {
        const val NOTIFICATION_ID = 1
        const val ACTION_CONNECT = "com.syncbridge.CONNECT"
        const val ACTION_DISCONNECT = "com.syncbridge.DISCONNECT"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_PIN = "pin"
        const val EXTRA_NAME = "name"

        @Volatile
        var instance: SyncBridgeService? = null
            private set

        fun start(context: Context, intent: Intent? = null) {
            val i = intent ?: Intent(context, SyncBridgeService::class.java)
            ContextCompat.startForegroundService(context, i)
        }
    }

    private val TAG = "SyncBridgeService"
    val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    lateinit var client: SyncBridgeClient
        private set
    private lateinit var discovery: DeviceDiscovery
    lateinit var clipboardSync: ClipboardSyncService
        private set
    lateinit var callTransfer: CallTransferService
        private set
    lateinit var cameraStream: CameraStreamService
        private set
    lateinit var screenCapture: ScreenCaptureService
        private set

    private var userDisconnected = false
    private var fgTypes = 0

    @SuppressLint("HardwareIds")
    override fun onCreate() {
        super.onCreate()
        instance = this
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android"
        client = SyncBridgeClient(scope, deviceId, Build.MODEL ?: "Android")
        discovery = DeviceDiscovery(this)
        clipboardSync = ClipboardSyncService(this, client, scope)
        callTransfer = CallTransferService(this, client, scope)
        cameraStream = CameraStreamService(this, client)
        screenCapture = ScreenCaptureService(this, client, scope)

        promoteForeground(0)

        discovery.onDeviceFound = { host ->
            val prefs = Prefs(this)
            val pin = prefs.pin
            // Auto-connect only to a PC we paired with before (PIN saved) and not after a manual disconnect.
            if (!client.isConnected && !userDisconnected && pin.isNotEmpty() &&
                SyncState.connection.value.status != Status.Connecting
            ) {
                connect(host.host, host.port, pin, host.name)
            }
        }

        scope.launch {
            client.messages.collect { handleMessage(it) }
        }

        client.onDisconnected = {
            stopFeatures()
            SyncState.setConnection(SyncState.Connection(Status.Searching, message = "Disconnected"))
            updateNotification("Disconnected, searching for PC…")
            if (!userDisconnected) scheduleReconnect()
        }

        SyncState.setConnection(SyncState.Connection(Status.Searching))
        discovery.startDiscovery()
        // Try the last PC we used, in case discovery is blocked on this network.
        val prefs = Prefs(this)
        if (prefs.lastHost.isNotEmpty() && prefs.pin.isNotEmpty()) {
            connect(prefs.lastHost, prefs.lastPort, prefs.pin, prefs.lastName)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteForeground(fgTypes)
        when (intent?.action) {
            ACTION_CONNECT -> {
                val host = intent.getStringExtra(EXTRA_HOST).orEmpty()
                val port = intent.getIntExtra(EXTRA_PORT, SyncBridgeClient.DEFAULT_PORT)
                val pin = intent.getStringExtra(EXTRA_PIN).orEmpty()
                val name = intent.getStringExtra(EXTRA_NAME).orEmpty()
                if (host.isNotEmpty()) connect(host, port, pin, name)
            }
            ACTION_DISCONNECT -> {
                userDisconnected = true
                stopFeatures()
                client.disconnect(notify = false)
                SyncState.setConnection(SyncState.Connection(Status.Idle, message = "Disconnected"))
                updateNotification("Not connected")
            }
        }
        return START_STICKY
    }

    fun connect(host: String, port: Int, pin: String, name: String = "") {
        userDisconnected = false
        SyncState.setConnection(SyncState.Connection(Status.Connecting, name, host))
        scope.launch {
            val error = client.connect(host, port, pin)
            if (error == null) {
                val label = name.ifEmpty { host }
                Prefs(this@SyncBridgeService).saveLastPc(host, port, pin, name)
                SyncState.setConnection(SyncState.Connection(Status.Connected, label, host))
                updateNotification("Connected to $label")
                if (SyncState.features.value.clipboard) clipboardSync.start()
            } else {
                SyncState.setConnection(SyncState.Connection(Status.Failed, name, host, error))
                updateNotification("Could not connect: $error")
            }
        }
    }

    private fun scheduleReconnect() {
        scope.launch {
            delay(3000)
            val prefs = Prefs(this@SyncBridgeService)
            if (!client.isConnected && !userDisconnected && prefs.lastHost.isNotEmpty()) {
                connect(prefs.lastHost, prefs.lastPort, prefs.pin, prefs.lastName)
            }
        }
    }

    private fun handleMessage(msg: SyncMessage) {
        val payload = msg.payload?.takeIf { it.isJsonObject }?.asJsonObject
        when (msg.type) {
            MessageType.ClipboardSync -> payload?.let { clipboardSync.handleIncoming(it) }
            MessageType.CallTransfer -> {
                if (payload?.get("action")?.asString == "chunk")
                    callTransfer.playIncomingChunk(payload.get("data")?.asString ?: "")
            }
            MessageType.ScreenRequest -> {
                when (payload?.get("action")?.asString) {
                    "startMirror" -> SyncState.requestScreen()
                    "stopMirror" -> stopScreenMirror()
                }
            }
            MessageType.CameraStart -> startCamera(payload?.get("front")?.asBoolean ?: false)
            MessageType.CameraStop -> stopCamera()
            MessageType.Ping -> scope.launch { client.send(SyncMessage(MessageType.Pong, null)) }
            else -> Log.d(TAG, "Unhandled message ${msg.type}")
        }
    }

    // ── Features ───────────────────────────────────────────────────────────

    fun setClipboard(on: Boolean) {
        SyncState.updateFeatures { it.copy(clipboard = on) }
        if (on && client.isConnected) clipboardSync.start() else clipboardSync.stop()
    }

    fun startCamera(front: Boolean) {
        if (!hasPermission(Manifest.permission.CAMERA)) return
        promoteForeground(fgTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        cameraStream.startStream(front)
        SyncState.updateFeatures { it.copy(camera = true, frontCamera = front) }
        scope.launch { client.send(SyncMessage(MessageType.CameraStart, JsonObject().apply { addProperty("front", front) })) }
    }

    fun stopCamera() {
        cameraStream.stopStream()
        SyncState.updateFeatures { it.copy(camera = false) }
        promoteForeground(fgTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA.inv())
    }

    fun startAudio() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) return
        promoteForeground(fgTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        callTransfer.startCallTransfer()
        SyncState.updateFeatures { it.copy(audio = true) }
    }

    fun stopAudio() {
        callTransfer.stopCallTransfer()
        SyncState.updateFeatures { it.copy(audio = false) }
        promoteForeground(fgTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv())
    }

    /** Call with the result of the MediaProjection consent dialog. */
    fun startScreenMirror(resultCode: Int, data: Intent) {
        // Android 14 requires the mediaProjection foreground type before getMediaProjection().
        promoteForeground(fgTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        screenCapture.startCapture(resultCode, data) { stopScreenMirror() }
        SyncState.updateFeatures { it.copy(screen = true) }
    }

    fun stopScreenMirror() {
        screenCapture.stopCapture()
        SyncState.updateFeatures { it.copy(screen = false) }
        promoteForeground(fgTypes and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION.inv())
    }

    private fun stopFeatures() {
        clipboardSync.stop()
        if (SyncState.features.value.camera) stopCamera()
        if (SyncState.features.value.audio) stopAudio()
        if (SyncState.features.value.screen) stopScreenMirror()
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ── Foreground / notification ──────────────────────────────────────────

    private fun promoteForeground(extraTypes: Int) {
        fgTypes = extraTypes
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        val text = when (SyncState.connection.value.status) {
            Status.Connected -> "Connected to ${SyncState.connection.value.pcName}"
            else -> "Searching for PC…"
        }
        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), base or extraTypes)
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
        }
    }

    private fun buildNotification(status: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val disconnect = PendingIntent.getService(
            this, 1, Intent(this, SyncBridgeService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, SyncBridgeApplication.CHANNEL_ID)
            .setContentTitle("SyncBridge")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(open)
            .addAction(0, "Disconnect", disconnect)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun updateNotification(status: String) {
        if (Build.VERSION.SDK_INT >= 33 && !hasPermission(Manifest.permission.POST_NOTIFICATIONS)) return
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(status))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopFeatures()
        discovery.stopDiscovery()
        client.disconnect(notify = false)
        scope.cancel()
        instance = null
        SyncState.setConnection(SyncState.Connection(Status.Idle))
        super.onDestroy()
    }
}
