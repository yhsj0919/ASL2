import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import java.util.concurrent.atomic.AtomicLong;

/** ADB 独立验收用。只消费副屏缓冲，不录屏、不编码，不映射或保存像素。
 * 用于隔离 scrcpy 编码负载。消费者回调数不能代替 SF 逐层呈现时间。 */
public final class NgPanelSink {
    public static void main(String[] args) throws Exception {
        if (args.length != 4 && args.length != 5)
            throw new IllegalArgumentException("width height density seconds [requestedHz]");
        int w = Integer.parseInt(args[0]), h = Integer.parseInt(args[1]);
        int dpi = Integer.parseInt(args[2]), seconds = Integer.parseInt(args[3]);
        if (seconds < 1 || seconds > 900) throw new IllegalArgumentException("duration");
        float hz = args.length == 5 ? Float.parseFloat(args[4]) : 0;
        if (!Float.isFinite(hz) || hz < 0) throw new IllegalArgumentException("requestedHz");
        Looper.prepareMainLooper();
        Class<?> activity = Class.forName("android.app.ActivityThread");
        Object thread = activity.getMethod("systemMain").invoke(null);
        Context system = (Context)activity.getMethod("getSystemContext").invoke(thread);
        Context context = system.createPackageContext("com.android.shell", 0);
        DisplayManager manager = context.getSystemService(DisplayManager.class);
        HandlerThread worker = new HandlerThread("panel-consumer");
        worker.start();
        AtomicLong frames = new AtomicLong();
        try (ImageReader reader = ImageReader.newInstance(w, h, ImageFormat.PRIVATE, 4,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)) {
            reader.setOnImageAvailableListener(r -> {
                try (Image image = r.acquireNextImage()) {
                    if (image != null) frames.incrementAndGet();
                }
            }, new Handler(worker.getLooper()));
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC |
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION |
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY |
                    // 与 adb 的独立扩展屏使用相同显示组策略，允许独立包在此启动 Activity。
                    DisplayManager.class.getField("VIRTUAL_DISPLAY_FLAG_TRUSTED").getInt(null) |
                    DisplayManager.class.getField("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP").getInt(null) |
                    DisplayManager.class.getField("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED").getInt(null);
            // 可选频率只描述测试显示器。系统可能取整或拒绝，验收读取创建后的实际档位，
            // 不通过应用设置传入目标值。未传参时保持既有系统默认屏的对照条件。
            VirtualDisplay vd = hz == 0
                    ? manager.createVirtualDisplay("ASL2-QA-Sink", w, h, dpi, reader.getSurface(), flags)
                    : manager.createVirtualDisplay(new VirtualDisplayConfig.Builder("ASL2-QA-Sink", w, h, dpi)
                            .setSurface(reader.getSurface()).setFlags(flags).setRequestedRefreshRate(hz).build());
            if (vd == null) throw new IllegalStateException("Cannot create virtual display");
            try {
                System.out.println("Display " + vd.getDisplay().getDisplayId() + " " +
                        w + "x" + h + " at " + vd.getDisplay().getRefreshRate());
                SystemClock.sleep(seconds * 1000L);
            } finally {
                vd.release();
                reader.setOnImageAvailableListener(null, null);
                System.out.println("Buffers consumed " + frames.get());
            }
        } finally {
            worker.quitSafely();
            worker.join();
        }
    }
}
