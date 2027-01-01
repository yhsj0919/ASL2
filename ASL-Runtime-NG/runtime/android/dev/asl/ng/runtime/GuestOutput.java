package dev.asl.ng.runtime;

import android.view.Display;
import android.util.Log;
import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 只协商当前物理分辨率内的时序。客体降分辨率由 Surface 完成，不能修改安卓全局模式。 */
public final class GuestOutput {
    // 嵌套 KWin 只在启动时创建输出，无线缆时预留一个小的停用槽，不能用主屏
    // 分辨率为它常驻分配一整套交换链。热插拔后尺寸由 xdg configure 重新协商。
    public record Mode(int width, int height, int dpi, int milliHz) {
        public static final Mode PARKED = new Mode(640, 400, 96, 60000);
        public String environment() { return width + "x" + height + "@" + milliHz + "/" + dpi; }
    }

    public static Mode mode(int w, int h, int density, float hz, int requestedEdge, int requestedDpi) {
        int edge = Math.max(1, Math.max(w, h));
        double ratio = (double) renderEdge(requestedEdge, edge) / edge;
        int dpi = requestedDpi >= 96 && requestedDpi <= 384 ? requestedDpi
                : Math.min(384, Math.max(96, Math.round(density * 96f / 160)));
        // Wayland 先按 1/120 报告比例，再以整数逻辑像素配置。按相同的顺序计算
        // Surface 尺寸，避免分数缩放产生一像素差异而强制每帧缩放复制。
        double scale = Math.round(dpi * 120.0 / 96) / 120.0;
        return new Mode(aligned(w * ratio, scale), aligned(h * ratio, scale), dpi,
                hz >= 1 ? Math.round(hz * 1000) : 60000);
    }
    private static int aligned(double pixels, double scale) {
        return Math.max(1, (int)Math.round(Math.round(pixels / scale) * scale));
    }
    // 宿主可以复用 Wayland 目录。双屏切回单屏时不能让旧入口继续请求第二个
    // 输出、向过期的热插拔通道发消息，或给单屏合成器套用双屏提交预算。
    public static void prepareSingle(File session) throws java.io.IOException {
        java.nio.file.Files.deleteIfExists(session.toPath().resolve("bin/kwin_wayland_wrapper"));
    }

    // Plasma 通过 PATH 找 wrapper。只在本次显示会话请求两个嵌套窗口，保留原来的
    // socket、XWayland 和会话恢复参数，不替换发行版可执行文件。
    private static void prepareDual(File session, String prefix) throws java.io.IOException {
        var bin = java.nio.file.Files.createDirectories(session.toPath().resolve("bin"));
        var entry = bin.resolve("kwin_wayland_wrapper");
        java.nio.file.Files.writeString(entry, """
                #!/bin/sh
                printf '%s%s %s\\n' 'SESSION_PREFIX' "$XDG_RUNTIME_DIR" "$DBUS_SESSION_BUS_ADDRESS" >&2
                # exec 保留 PID。由 NG 的 GBM 层识别本次双输出合成器，含 wrapper 重启的实例。
                export NG_GBM_DUAL_PARENT=$$
                exec /usr/bin/kwin_wayland_wrapper --output-count 2 "$@"
                """.replace("SESSION_PREFIX", prefix));
        java.nio.file.Files.setPosixFilePermissions(entry,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    // 仅释放 Android Surface 会留下仍可接收窗口的虚拟输出。让桌面自己停用
    // 输出，KWin 才能按工作区、全屏及最大化状态迁移窗口，不逐个改应用坐标。
    public static final class Hotplug implements AutoCloseable {
        private final String prefix = "NG_OUTPUT_" + java.util.UUID.randomUUID() + "=";
        private final java.util.concurrent.ScheduledExecutorService queue =
                Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "ng-output"));
        private final Fusion runtime;
        private final File session;
        private final int dpi;
        private final long uid;
        private final Runnable park;
        private Map<String,String> env;
        private Mode target;
        private volatile int generation;
        private volatile GuestExecution.Command active;
        public Hotplug(Fusion runtime, File session, int dpi, long uid, Runnable park) throws java.io.IOException {
            prepareDual(session, prefix);
            this.runtime = runtime;
            this.session = session;
            this.dpi = dpi;
            this.uid = uid;
            this.park = park;
        }

        public synchronized boolean consume(String line) {
            if (!line.startsWith(prefix)) return false;
            String[] args = line.substring(prefix.length()).split(" ", 2);
            if (args.length != 2 || queue.isShutdown()) return true;
            // 每个 Plasma 会话有自己的 mktemp 运行目录。不能把 KScreen 请求发到
            // 外层 /run/ng-display/wayland-0，或复用其他空间的总线。
            var desktop = DesktopSession.environment(args[0] + "/wayland-0", args[1], "", "");
            if (desktop.isEmpty()) return true;
            desktop.put("QT_QPA_PLATFORM", "wayland");
            desktop.put("XDG_CURRENT_DESKTOP", "KDE");
            env = Map.copyOf(desktop);
            schedule(1200);
            return true;
        }

        public synchronized void configure(Mode mode) {
            if (java.util.Objects.equals(target, mode)) return;
            target = mode;
            if (env != null) schedule(100);
        }
        private void schedule(long ms) {
            if (queue.isShutdown()) return;
            int request = ++generation;
            var mode = target;
            var vars = env;
            queue.schedule(() -> apply(request, mode, vars, 0), ms, TimeUnit.MILLISECONDS);
        }
        private void apply(int request, Mode mode, Map<String,String> vars, int attempt) {
            if (generation != request) return;
            // 外层 fractional_scale 决定嵌套窗口的缓冲尺寸。KWin 还会独立恢复
            // WL-1 上次的桌面缩放，换屏时须在同一次布局提交中更新，否则
            // 例如 720p → 1080p/144 DPI 时，缓冲正确但应用仍以 1 倍显示。
            var command = mode == null
                    ? List.of("/usr/bin/kscreen-doctor", "output.WL-1.disable")
                    : List.of("/usr/bin/kscreen-doctor", "output.WL-1.enable",
                            "output.WL-1.scale." + (mode.dpi() / 96.0));
            String option = mode == null ? "disable" : "enable " + mode.environment();
            try (var child = runtime.start(command,
                    session, false, false, null, dpi, uid, ignored -> vars)) {
                active = child;
                if (generation != request) return;
                // 独立的超时任务避免 KScreen 卡住后挡住下一次重连。正常退出后不再发信号。
                java.util.concurrent.CompletableFuture.delayedExecutor(5, TimeUnit.SECONDS).execute(() -> {
                    if (active == child) child.stop();
                });
                child.output().transferTo(java.io.OutputStream.nullOutputStream());
                var result = child.await();
                Log.i("NGOutput", "WL-1 " + option + " " + result);
                if (result.succeeded()) {
                    // 先把窗口迁回主屏再收缩副屏。反过来 KWin 会把普通窗口缩到
                    // 预留画布大小，尤其从 2 倍缩放拔屏时会改变应用保存的窗口尺寸。
                    if (mode == null && request == generation) park.run();
                    return;
                }
            } catch (Exception e) {
                if (request == generation) Log.w("NGOutput", "KScreen " + option, e);
            } finally {
                active = null;
            }
            synchronized (this) {
                if (attempt < 3 && generation == request && !queue.isShutdown())
                    queue.schedule(() -> apply(request, mode, vars, attempt + 1), 800, TimeUnit.MILLISECONDS);
            }
        }
        @Override public synchronized void close() {
            generation++;
            queue.shutdownNow();
            var child = active;
            if (child != null) child.stop();
        }
    }
    private GuestOutput() {}

    // 扩展桌面有两条独立直出层。只有副屏提交刷新率偏好时，Android 可能连内屏也
    // 选到副屏的档位。保存内屏接入前的实际快档，重连时也只在当前模式仍能无缝
    // 切回该档时复用。各屏可用档位独立，副屏频率不参与计算。这个请求不能当作
    // wl_output 的实测频率，最终节拍始终由 Android 的实际回调决定。
    public static float primaryLayerRate(float active, float previous, float... alternatives) {
        if (!Float.isFinite(active) || active <= 0) return 0;
        if (!Float.isFinite(previous) || previous <= active) return active;
        for (float hz : alternatives) {
            if (Math.abs(hz - previous) < 0.01f) return hz;
        }
        return active;
    }

    public static int preferredMode(Display display, int hz) {
        if (display.getDisplayId() == Display.DEFAULT_DISPLAY || hz <= 0) return 0;
        Display.Mode current = display.getMode();
        // 只有一个可用档位时，指定它不会改变外屏，却会在窗口树上额外产生
        // Exact 请求。虚拟显示与内屏共用 Android 的呈现时钟时，这可能把
        // 内屏一起锁到外屏档位。保留副屏直出层自身的时序和正常多档选择。
        boolean selectable = false;
        int preferred = 0;
        float best = 0.6f;
        for (Display.Mode mode : display.getSupportedModes()) {
            if (current.getPhysicalWidth() != mode.getPhysicalWidth() ||
                    current.getPhysicalHeight() != mode.getPhysicalHeight()) continue;
            if (Math.abs(mode.getRefreshRate() - current.getRefreshRate()) > 0.01f) selectable = true;
            // 接纳 59.94 等分数刷新率，优先离请求最近的档位。
            float delta = Math.abs(mode.getRefreshRate() - hz);
            if (delta < best) {
                best = delta;
                preferred = mode.getModeId();
            }
        }
        return selectable ? preferred : 0;
    }

    public static int renderEdge(int requested, int nativeEdge) {
        return requested >= 640 && requested <= nativeEdge ? requested : nativeEdge;
    }
}
