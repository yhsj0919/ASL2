package dev.asl.ng.runtime;

import java.util.Map;
import dev.asl.ng.runtime.GuestPerformance.Stat;

/** 用 JDK 17 和 Android SDK 的 android.jar 编译后执行，使用虚拟时钟和进程树，无需真机权限。 */
public final class GuestPerformanceTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        // 进程名含括号和换行，utime + stime 不应额外计入已退出子进程的时间。
        Stat proc = GuestPerformance.parse("2281 (a ) b\nc) S 1677 1677 0 0 -1 4194624 31451 4524 "
                + "284 133 247 170 207 244 20 0 38 0 93028879 16899723264 53417 18446744073709551615");
        check(proc.equals(new Stat(1677, 417, 93028879, 53417)), "stat 字段错位");

        var sampler = new GuestPerformance(1, 100, 16384);
        var initial = sampler.snapshot(Map.of(
                1, new Stat(0, 400, 1, 10), 2, new Stat(1, 50, 2, 5), 3, new Stat(2, 30, 3, 1),
                4, new Stat(0, 4, 4, 80), 5, new Stat(4, 7, 5, 1)), 0, -1);
        check(initial.processCount() == 3 && initial.rssBytes() == 16 * 16384L, "子树或页大小错误");
        check(initial.cpuPercent() == -1 && initial.gpuPercent() == -1, "无基线显示了虚假读数");
        var load = sampler.snapshot(Map.of(
                1, new Stat(0, 450, 1, 8), 2, new Stat(1, 150, 2, 6), 3, new Stat(2, 1234, 6, 1),
                4, new Stat(5, 10, 4, 4), 5, new Stat(4, 4, 5, 1)), 1_000_000_000L, 27);
        check(load.cpuPercent() == 150 && load.processCount() == 3 && load.gpuPercent() == 27,
                "PID 复用、异常父链或多核统计错误");
        var idle = sampler.snapshot(Map.of(1, new Stat(0, 450, 1, 8)), 2_000_000_000L, 0);
        check(idle.cpuPercent() == 0 && idle.rssBytes() == 8 * 16384L, "退出后仍累积旧值");
        var missing = sampler.snapshot(Map.of(2, new Stat(1, 151, 2, 6)), 3_000_000_000L, -1);
        check(missing.cpuPercent() == -1 && missing.rssBytes() == -1 && missing.processCount() == 0,
                "采样失败被误报为空闲");
        check(GuestPerformance.percent(" 45 %\n", false) == 45, "利用率单位");
        check(GuestPerformance.percent("100\n", true) == 100, "百分比节点");
        for (String text : new String[] {"", "1/5", "101%", "-2%", "100", "40 30 20"}) {
            check(GuestPerformance.percent(text, false) == -1, "不应接受未确认的 GPU 值 " + text);
        }
        System.out.println("PASS GuestPerformance stat tree rss cpu gpu");
    }
}
