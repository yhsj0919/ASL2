package dev.asl.ng.runtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.util.Range
import android.util.Size
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.io.Closeable

/** One camera lease. The host owns the grant, the guest must renew demand while reading. */
internal class GuestCamera(private val context: Context, val front: Boolean, val requestedHeight: Int = 1080) : Closeable {
    companion object {
        // 只给独立包的单次方向验收使用，不改系统旋转锁定或用户设置。
        @Volatile internal var testRotation: Int? = null
        // Camera2 在同一进程内重复打开设备会夺走前一会话的相机。NG 默认仅
        // 租出一路，避免在不支持并发摄像的设备上前后摄也互相踢下线。
        private val arbiter = CameraArbiter<GuestCamera>()
        private const val QA = "dev.asl.ng.acceptance"

        private fun lens(manager: CameraManager, front: Boolean): String? {
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            return manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing
            }
        }

        fun profiles(context: Context, front: Boolean): List<Size> {
            val manager = context.getSystemService(CameraManager::class.java) ?: return emptyList()
            val id = lens(manager, front) ?: return emptyList()
            val config = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
            // 只列出镜头实际报告的普通 YUV 视频流。I420 的两个色度平面也要满足
            // GStreamer 的 4 字节行对齐。相同高度优先常用比例，避免选到超宽裁切模式。
            val sizes = config.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().filter {
                it.width % 8 == 0 && it.height % 8 == 0 && it.height >= 480
            }
            return sizes.sortedWith(compareByDescending<Size> { it.height }.thenBy {
                when {
                    it.width * 9 == it.height * 16 -> 0
                    it.width * 3 == it.height * 4 -> 1
                    else -> 2
                }
            }.thenByDescending { it.width }).distinctBy { it.height }
        }
    }

    private external fun packI420(y: ByteBuffer, ys: Int, yp: Int, u: ByteBuffer, us: Int, up: Int,
        v: ByteBuffer, vs: Int, vp: Int, width: Int, height: Int, rotation: Int,
        dst: ByteArray, outWidth: Int, outHeight: Int): Boolean

    private val main = Handler(Looper.getMainLooper())
    private val manager = requireNotNull(context.getSystemService(CameraManager::class.java))
    private val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
    private val qa = context.packageName == QA
    // 同一轮验收的两个设备节点共用角度，不能被第一个枚举的镜头单独消费。
    private fun displayDegrees() = (if (qa) testRotation else null) ?: ((display?.rotation ?: 0) * 90)

    // 发送给客体的是未镜像的像素，自拍镜像由预览应用决定。传感器固定在机身上，
    // 前后摄朝向相反，旋转方向也相反。每帧读显示方向，连 180 度翻转也能跟随。
    private fun angle(front: Boolean, sensor: Int): Int {
        val degrees = displayDegrees()
        return (sensor + (if (front) degrees else -degrees) + 360) % 360
    }
    private fun select(front: Boolean): Size {
        val sizes = profiles(context, front)
        return sizes.firstOrNull { it.height <= requestedHeight } ?: sizes.last()
    }
    private val initial = select(front)
    private val initialSensor = manager.getCameraCharacteristics(requireNotNull(lens(manager, front)))
        .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
    // 裸帧的宽高属于协商格式，横竖切换要通知发布端换流，不能在同一流内交换。
    // 180° 翻转无需换流，仍由逐帧旋转处理，避免拉伸或重复添加黑边。
    private fun orientedSize() = if (angle(front, initialSensor) % 180 == 0) initial else Size(initial.height, initial.width)
    val outputSize = orientedSize()
    fun requiresResize() = outputSize != orientedSize()
    private val format = ImageFormat.YUV_420_888
    private fun rate(info: CameraCharacteristics, size: Size): Range<Int>? {
        val nanos = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputMinFrameDuration(format, size) ?: 0L
        val limit = if (nanos <= 0L) 30 else ((1_000_000_000L + nanos / 2) / nanos).toInt().coerceIn(1, 30)
        val rates = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        return rates.filter { it.upper <= limit }.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
    }
    val fps = rate(manager.getCameraCharacteristics(requireNotNull(lens(manager, front))), initial)?.upper ?: 30
    private val available = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val frameLock = Any()
    private var reader: ImageReader? = null
    private var sensor = 0
    private var device: CameraDevice? = null
    private var openingOrOpen = false
    internal var waiting = false
        private set
    private val tag = Integer.toHexString(System.identityHashCode(this))
    @Volatile var closed = false
        private set
    @Volatile private var demandUntil = 0L
    private val pixels by lazy { ByteArray(outputSize.width * outputSize.height * 3 / 2) }
    private var black = false
    private var lastAngle = -1
    @Volatile internal var converted = 0
        private set
    init { System.loadLibrary("ngcamera") }

    // 单个后台写者独占缓冲。慢消费者只取最新图像，不堆队列，不重复编码 JPEG。
    // 空闲期间仅以低频黑帧维持视频源可发现，不能把上一帧泄露给下一位订阅者。
    fun blankFrame(): ByteArray {
        if (!black) {
            val plane = outputSize.width * outputSize.height
            pixels.fill(16, 0, plane)
            pixels.fill(128.toByte(), plane)
            black = true
        }
        return pixels
    }

    suspend fun frame(): ByteArray? {
        if (wanted() || black) {
            val signal = kotlinx.coroutines.withTimeoutOrNull(500) { available.receive() }
            if (signal == null && wanted()) return null
        }
        if (closed) return null
        if (!wanted()) return blankFrame()
        synchronized(frameLock) {
            val source = reader ?: return null
            source.acquireLatestImage()?.use { image ->
                val (y, u, v) = image.planes
                val rotation = angle(front, sensor)
                check(packI420(y.buffer.slice(), y.rowStride, y.pixelStride,
                    u.buffer.slice(), u.rowStride, u.pixelStride, v.buffer.slice(), v.rowStride, v.pixelStride,
                    image.width, image.height, rotation, pixels, outputSize.width, outputSize.height))
                black = false
                if (qa) converted++
                if (qa && (converted % 150 == 1 || rotation != lastAngle)) {
                    lastAngle = rotation
                    Log.i("NGCamera", "I420 front=$front frames=$converted input=${image.width}x${image.height} " +
                        "sensor=$sensor display=${displayDegrees()} cw=$rotation output=$outputSize fps=$fps lease=$tag")
                }
                return pixels
            }
        }
        return null
    }

    fun request(active: Boolean) {
        if (closed || (!active && demandUntil == 0L)) return
        demandUntil = if (active) SystemClock.elapsedRealtime() + 2000 else 0
        if (Looper.myLooper() == main.looper) update.run() else main.post(update)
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
            if (!openingOrOpen) {
                if (!arbiter.acquire(this@GuestCamera)) {
                    if (qa && !waiting) Log.i("NGCamera", "waiting lease=$tag")
                    waiting = true
                    main.postDelayed(this, 100)
                    return
                }
                waiting = false
                openingOrOpen = true
                try {
                    open()
                } catch (error: Exception) {
                    // openCamera 同步失败时不会再有 onClosed。
                    openingOrOpen = false
                    stopDevice()
                    Log.w("NGCamera", "Camera unavailable", error)
                }
            }
            if (!closed) main.postDelayed(this, 500)
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun open() {
        var delivered = 0
        val id = checkNotNull(lens(manager, front))
        val info = manager.getCameraCharacteristics(id)
        val size = select(front)
        val images = ImageReader.newInstance(size.width, size.height, format, 3)
        synchronized(frameLock) {
            sensor = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            reader = images
        }
        images.setOnImageAvailableListener({ source ->
            if (source !== reader) return@setOnImageAvailableListener
            available.trySend(Unit)
            if (qa && ++delivered % 150 == 1)
                Log.i("NGCamera", "Camera2 front=$front frames=$delivered size=$size")
        }, main)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (!wanted() || reader !== images) { camera.close(); return }
                device = camera
                if (qa) Log.i("NGCamera", "opened lease=$tag id=$id")
                try {
                    start(camera, images)
                } catch (error: Exception) {
                    Log.w("NGCamera", "Camera session unavailable", error)
                    stopDevice()
                }
            }
            // close() 是异步的，必须等框架确认旧设备已关闭再放行下一空间。
            // 即使打开期间撤权、onOpened 到来时窗口已销毁也沿用这一条释放路径。
            override fun onClosed(camera: CameraDevice) {
                if (reader === images) stopDevice()
                openingOrOpen = false
                arbiter.release(this@GuestCamera)
                if (qa) Log.i("NGCamera", "released lease=$tag id=$id")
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
                    val info = manager.getCameraCharacteristics(camera.id)
                    rate(info, Size(images.width, images.height))?.let {
                        request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                    }
                    // 旋转在转 I420 时统一执行，关闭系统的自动旋转裁切，避免重复旋转。
                    if (android.os.Build.VERSION.SDK_INT >= 31 &&
                        info.availableCaptureRequestKeys?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP) == true)
                        request.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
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
        // 排队者也需要取消。若只回收成功打开的 CameraDevice，已经退出的
        // 队首会让后续空间一直等不到镜头。
        if (!openingOrOpen) arbiter.release(this)
        waiting = false
        val camera = device
        val images = synchronized(frameLock) { reader.also { reader = null } }
        device = null
        available.trySend(Unit)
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
