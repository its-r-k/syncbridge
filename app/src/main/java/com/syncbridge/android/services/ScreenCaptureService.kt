package com.syncbridge.android.services

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import com.google.gson.JsonObject
import com.syncbridge.android.core.MessageType
import com.syncbridge.android.core.SyncBridgeClient
import com.syncbridge.android.core.SyncMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

/**
 * Mirrors the phone screen to the PC as JPEG frames (half resolution, up to ~15 fps).
 * Needs the user's consent each time through the system MediaProjection dialog,
 * which MainActivity shows. View only: the PC cannot control the phone.
 */
class ScreenCaptureService(
    private val context: Context,
    private val client: SyncBridgeClient,
    private val scope: CoroutineScope
) {
    private val TAG = "ScreenCapture"
    private val TARGET_FPS = 15
    private val JPEG_QUALITY = 60

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var captureJob: Job? = null
    @Volatile private var streaming = false

    fun startCapture(resultCode: Int, data: Intent, onStopped: () -> Unit) {
        if (streaming) stopCapture()
        val metrics = context.resources.displayMetrics
        // Half resolution, even numbers, to keep bandwidth sane.
        val width = (metrics.widthPixels / 2) and 1.inv()
        val height = (metrics.heightPixels / 2) and 1.inv()

        val pm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            pm.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed: ${e.message}"); null
        } ?: return
        mediaProjection = projection

        val thread = HandlerThread("ScreenCapture").also { it.start() }
        handlerThread = thread
        val handler = Handler(thread.looper)

        // Android 14 requires a callback before createVirtualDisplay.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (streaming) onStopped()
            }
        }, handler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "SyncBridgeMirror", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler
        )

        streaming = true
        captureJob = scope.launch(Dispatchers.IO) { streamLoop(width, height) }
        scope.launch {
            client.send(SyncMessage(MessageType.ScreenAck, JsonObject().apply {
                addProperty("width", width); addProperty("height", height)
            }))
        }
        Log.d(TAG, "Screen capture started at ${width}x${height}")
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.streamLoop(width: Int, height: Int) {
        val interval = 1000L / TARGET_FPS
        val out = ByteArrayOutputStream()
        while (streaming && isActive) {
            val started = System.currentTimeMillis()
            try {
                val image = imageReader?.acquireLatestImage()
                if (image != null) {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * width
                    val padded = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                    padded.copyPixelsFromBuffer(plane.buffer)
                    image.close()
                    val bmp = if (padded.width != width) Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() } else padded

                    out.reset()
                    bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    bmp.recycle()
                    client.sendBlocking(SyncMessage(MessageType.ScreenFrame, JsonObject().apply {
                        addProperty("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                        addProperty("width", width)
                        addProperty("height", height)
                        addProperty("codec", "jpeg")
                    }))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Frame error: ${e.message}")
            }
            val wait = interval - (System.currentTimeMillis() - started)
            if (wait > 0) delay(wait)
        }
    }

    fun stopCapture() {
        streaming = false
        captureJob?.cancel()
        captureJob = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        handlerThread?.quitSafely()
        handlerThread = null
        Log.d(TAG, "Screen capture stopped")
    }
}
