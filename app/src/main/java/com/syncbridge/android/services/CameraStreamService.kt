package com.syncbridge.android.services

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.util.Log
import android.util.Range
import android.util.Size
import com.google.gson.JsonObject
import com.syncbridge.android.core.MessageType
import com.syncbridge.android.core.SyncBridgeClient
import com.syncbridge.android.core.SyncMessage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Streams the phone camera to the PC as JPEG frames (about 720p).
 * The PC companion shows them in a window, and can feed a virtual webcam (pyvirtualcam / OBS).
 * Frames are dropped while the previous one is still being sent, so a slow Wi-Fi
 * lowers the frame rate instead of building up delay.
 */
class CameraStreamService(
    private val context: Context,
    private val client: SyncBridgeClient
) {
    private val TAG = "CameraStream"
    private val TARGET = Size(1280, 720)
    private val TARGET_FPS = 30
    private val JPEG_QUALITY: Byte = 75

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private val sender = Executors.newSingleThreadExecutor()
    private val sending = AtomicBoolean(false)
    @Volatile private var streaming = false
    private var front = false

    @SuppressLint("MissingPermission") // checked by SyncBridgeService
    fun startStream(useFront: Boolean = false) {
        if (streaming) stopStream()
        front = useFront
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = getCameraId(manager, useFront) ?: run {
            Log.e(TAG, "No camera found"); return
        }
        val chars = manager.getCameraCharacteristics(cameraId)
        val size = pickSize(chars)
        val fps = pickFpsRange(chars)

        val thread = HandlerThread("CameraStream").also { it.start() }
        handlerThread = thread
        val handler = Handler(thread.looper)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 3)
        imageReader = reader
        streaming = true

        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (!sending.compareAndSet(false, true)) return@setOnImageAvailableListener
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                sender.execute {
                    try {
                        client.sendBlocking(SyncMessage(MessageType.CameraFrame, JsonObject().apply {
                            addProperty("data", Base64.encodeToString(bytes, Base64.NO_WRAP))
                            addProperty("width", size.width)
                            addProperty("height", size.height)
                            addProperty("codec", "jpeg")
                            addProperty("front", front)
                        }))
                    } finally {
                        sending.set(false)
                    }
                }
            } finally {
                image.close()
            }
        }, handler)

        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!streaming) { camera.close(); return }
                    cameraDevice = camera
                    startCapture(camera, reader, fps, handler)
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close() }
                override fun onError(camera: CameraDevice, error: Int) {
                    Log.e(TAG, "Camera error: $error")
                    camera.close()
                }
            }, handler)
        } catch (e: Exception) {
            Log.e(TAG, "openCamera failed: ${e.message}")
            stopStream()
        }
    }

    @Suppress("DEPRECATION") // createCaptureSession(List) is fine down to API 26
    private fun startCapture(camera: CameraDevice, reader: ImageReader, fps: Range<Int>?, handler: Handler) {
        camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(reader.surface)
                    if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    set(CaptureRequest.JPEG_QUALITY, JPEG_QUALITY)
                }
                try {
                    session.setRepeatingRequest(request.build(), null, handler)
                    Log.d(TAG, "Camera streaming at ${reader.width}x${reader.height}")
                } catch (e: Exception) {
                    Log.e(TAG, "Repeating request failed: ${e.message}")
                }
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "Camera session config failed")
            }
        }, handler)
    }

    private fun pickSize(chars: CameraCharacteristics): Size {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        if (sizes.isEmpty()) return TARGET
        // Closest to 1280x720 by pixel count, preferring 16:9.
        return sizes.minByOrNull {
            val ratioPenalty = if (abs(it.width * 9 - it.height * 16) < it.width) 0 else 400_000
            abs(it.width * it.height - TARGET.width * TARGET.height) + ratioPenalty
        } ?: TARGET
    }

    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.filter { it.upper <= TARGET_FPS }.maxByOrNull { it.upper * 100 + it.lower }
    }

    private fun getCameraId(manager: CameraManager, useFront: Boolean): String? {
        val facing = if (useFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        return manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
        } ?: manager.cameraIdList.firstOrNull()
    }

    fun stopStream() {
        streaming = false
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        imageReader?.close()
        imageReader = null
        handlerThread?.quitSafely()
        handlerThread = null
        Log.d(TAG, "Camera stream stopped")
    }
}
