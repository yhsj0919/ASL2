package dev.asl.ng.runtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.Closeable

/** One camera lease. The host owns the grant, the guest must renew demand while reading. */
internal class GuestCamera(private val context: Context, private var front: Boolean) : Closeable {
    private val main = Handler(Looper.getMainLooper())
    private val manager = requireNotNull(context.getSystemService(CameraManager::class.java))
    private var reader: ImageReader? = null
    private var device: CameraDevice? = null
    @Volatile private var closed = false
    @Volatile private var frame: ByteArray? = null
    @Volatile private var demandUntil = 0L
    private val standby = ByteArrayOutputStream().use { output ->
        val image = Bitmap.createBitmap(640, 480, Bitmap.Config.RGB_565)
        try {
            image.compress(Bitmap.CompressFormat.JPEG, 60, output)
            output.toByteArray()
        } finally {
            image.recycle()
        }
    }

    fun frame(): ByteArray = frame?.takeIf { wanted() } ?: standby

    fun request(active: Boolean) {
        if (closed) return
        demandUntil = if (active) SystemClock.elapsedRealtime() + 2000 else 0
        main.post(update)
    }

    private fun wanted() = !closed && SystemClock.elapsedRealtime() < demandUntil &&
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    // Camera2 callbacks and device ownership run on the same looper. An unresponsive
    // publisher cannot keep a device open once it stops reporting consumer demand.
    private val update = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!wanted()) {
                stopDevice()
                return
            }
            if (reader == null) {
                try {
                    open()
                } catch (error: Exception) {
                    stopDevice()
                    Log.w("NGCamera", "Camera unavailable", error)
                }
            }
            if (!closed) main.postDelayed(this, 500)
        }
    }

    fun switchTo(next: Boolean) {
        if (next == front || closed) return
        front = next
        stopDevice()
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun open() {
        val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
        } ?: return
        val sizes = manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG)
        val size = sizes?.minByOrNull { kotlin.math.abs(it.width * it.height - 640 * 480) }
            ?: return
        val images = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        reader = images
        images.setOnImageAvailableListener({ source ->
            if (source !== reader) return@setOnImageAvailableListener
            source.acquireLatestImage()?.use { image ->
                val bytes = image.planes[0].buffer
                frame = ByteArray(bytes.remaining()).also { bytes.get(it) }
            }
        }, main)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!wanted() || reader !== images) { camera.close(); return }
                device = camera
                try {
                    start(camera, images)
                } catch (error: Exception) {
                    Log.w("NGCamera", "Camera session unavailable", error)
                    stopDevice()
                }
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close(); if (reader === images) stopDevice() }
            override fun onError(camera: CameraDevice, error: Int) { camera.close(); if (reader === images) stopDevice() }
        }, main)
    }

    @Suppress("DEPRECATION")
    private fun start(camera: CameraDevice, images: ImageReader) {
        camera.createCaptureSession(listOf(images.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!wanted() || reader !== images) { session.close(); return }
                try {
                    val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                    request.addTarget(images.surface)
                    session.setRepeatingRequest(request.build(), null, main)
                } catch (error: Exception) {
                    Log.w("NGCamera", "Camera capture unavailable", error)
                    stopDevice()
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) { if (reader === images) stopDevice() }
        }, main)
    }

    private fun stopDevice() {
        val camera = device
        val images = reader
        device = null
        reader = null
        frame = null
        camera?.close()
        images?.close()
    }

    override fun close() {
        if (closed) return
        closed = true
        main.removeCallbacks(update)
        stopDevice()
    }
}
