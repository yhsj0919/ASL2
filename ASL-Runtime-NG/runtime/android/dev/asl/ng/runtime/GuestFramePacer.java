package dev.asl.ng.runtime;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;

/**
 * 嵌套桌面静止时，Android 每秒仍会唤醒 UI 和 Wayland 线程 120 次。
 * 只节流空闲时的时钟，帧提交、呈现反馈和释放栅栏仍走原合成器。
 * 普通应用的多窗口没有统一的帧源，不能用单个窗口是否活跃来决定休眠。
 */
public final class GuestFramePacer {
    private static final int ACTIVE_MS = 120;
    // 光标或只请求 wl_surface.frame 的客户端未必会报告新缓冲。保留兜底时钟，
    // 间隔大于合成器刷新率估计的 40 ms 上限，小于其 100 ms 无时钟超时。
    private static final int IDLE_MS = 56;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Choreographer choreographer = Choreographer.getInstance();
    private final Choreographer.VsyncCallback callback;
    private volatile long lastActivity;
    private volatile boolean waiting;
    private final Runnable resume = this::resumeOnMain;

    public GuestFramePacer(Choreographer.VsyncCallback callback) {
        this.callback = callback;
        lastActivity = SystemClock.uptimeMillis();
    }

    /** 可由合成线程或输入线程调用。连续出帧时不往主线程排消息。 */
    public void onActivity() {
        lastActivity = SystemClock.uptimeMillis();
        if (waiting) {
            if (Looper.myLooper() == main.getLooper()) resumeOnMain();
            else main.post(resume);
        }
    }

    private void resumeOnMain() {
        if (!waiting) return;
        waiting = false;
        main.removeCallbacks(resume);
        choreographer.postVsyncCallback(callback);
    }

    /** 在主线程的 vsync 回调内调用。返回休眠状态，以免直出时沿用过期的时间线。 */
    public boolean scheduleNext() {
        if (SystemClock.uptimeMillis() - lastActivity >= ACTIVE_MS) {
            // 先公开等待状态再复查，新帧落在两次检查之间也不会丢掉唤醒。
            waiting = true;
            if (SystemClock.uptimeMillis() - lastActivity >= ACTIVE_MS) {
                main.postDelayed(resume, IDLE_MS);
                return true;
            }
            waiting = false;
        }
        choreographer.postVsyncCallback(callback);
        return false;
    }

    public void stop() {
        waiting = false;
        main.removeCallbacks(resume);
        choreographer.removeVsyncCallback(callback);
    }
}
