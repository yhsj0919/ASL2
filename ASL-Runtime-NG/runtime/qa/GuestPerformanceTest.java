package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import dev.asl.ng.runtime.GuestPerformance.Stat;

/** 用 JDK 17 和 Android SDK 的 android.jar 编译后执行，使用虚拟时钟和进程树，无需真机权限。 */
public final class GuestPerformanceTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void process(Path root, int pid, int parent, long start, int pss) throws IOException {
        Path dir = Files.createDirectories(root.resolve(Integer.toString(pid)));
        Files.writeString(dir.resolve("stat"), pid + " (guest) S " + parent
                + " 1677 0 0 -1 4194624 31451 4524 284 133 247 170 207 244 20 0 38 0 "
                + start + " 16899723264 53417\n");
        Files.writeString(dir.resolve("smaps_rollup"), "1234-5678 ---p [rollup]\nRss:   99999 kB\n"
                + "Pss:    " + pss + " kB\nPss_Dirty: 90 kB\nSwapPss: 20 kB\n");
    }

    private static void sampleTree(Path root) throws IOException {
        process(root, 1, 0, 1, 10);
        process(root, 2, 1, 2, 5);
        process(root, 3, 2, 3, 1);
        var sampler = new GuestPerformance(1, 100, root.toFile());
        var initial = sampler.snapshot(Map.of(
                1, new Stat(0, 400, 1, false), 2, new Stat(1, 50, 2, false), 3, new Stat(2, 30, 3, false),
                4, new Stat(0, 4, 4, false), 5, new Stat(4, 7, 5, false), 6, new Stat(1, 0, 5, true)), 0, -1, true);
        check(initial.processCount() == 3 && initial.pssBytes() == 16 * 1024L, "子树或 PSS 单位错误");
        check(initial.cpuPercent() == -1 && initial.gpuPercent() == -1, "无基线显示了虚假读数");
        var load = sampler.snapshot(Map.of(
                1, new Stat(0, 450, 1, false), 2, new Stat(1, 150, 2, false), 3, new Stat(2, 1234, 6, false),
                4, new Stat(5, 10, 4, false), 5, new Stat(4, 4, 5, false)), 1_000_000_000L, 27, true);
        check(load.cpuPercent() == 150 && load.processCount() == 3 && load.gpuPercent() == 27,
                "PID 复用、异常父链或多核统计错误");
        check(load.pssBytes() == -1, "PID 复用后仍显示旧值");
        var alone = Map.of(1, new Stat(0, 450, 1, false));
        var idle = sampler.snapshot(alone, 2_000_000_000L, 0, true);
        check(idle.cpuPercent() == 0 && idle.pssBytes() == 10 * 1024L, "退出后仍累积旧值");
        process(root, 1, 0, 1, 20);
        check(sampler.snapshot(alone, 6_000_000_000L, 0, true).pssBytes() == 10 * 1024L, "重复扫页表");
        check(sampler.snapshot(alone, 7_000_000_000L, 0, true).pssBytes() == 20 * 1024L, "稳定期未刷新");
        check(sampler.snapshot(alone, 8_000_000_000L, 0, false).pssBytes() == -1, "收起后仍统计");
        process(root, 1, 0, 1, 25);
        check(sampler.snapshot(alone, 9_000_000_000L, 0, true).pssBytes() == 25 * 1024L, "重新展开未重采");
        var pair = Map.of(1, alone.get(1), 2, new Stat(1, 55, 2, false));
        process(root, 2, 1, 77, 50);
        check(sampler.snapshot(pair, 11_000_000_000L, 0, true).pssBytes() == -1, "误计复用 PID 的其他进程");
        process(root, 2, 1, 2, 50);
        Files.delete(root.resolve("2/smaps_rollup"));
        check(sampler.snapshot(pair, 13_000_000_000L, 0, true).pssBytes() == -1, "PSS 读不全时显示了部分值");
        process(root, 2, 1, 2, 50);
        check(sampler.snapshot(pair, 15_000_000_000L, 0, true).pssBytes() == 75 * 1024L, "失败后未重采");
        var missing = sampler.snapshot(Map.of(2, new Stat(1, 151, 2, false)), 16_000_000_000L, -1, true);
        check(missing.cpuPercent() == -1 && missing.pssBytes() == -1 && missing.processCount() == 0,
                "采样失败被误报为空闲");
    }

    public static void main(String[] args) throws IOException {
        // 进程名含括号和换行，utime + stime 不应额外计入已退出子进程的时间。
        Stat proc = GuestPerformance.parse("2281 (a ) b\nc) S 1677 1677 0 0 -1 4194624 31451 4524 "
                + "284 133 247 170 207 244 20 0 38 0 93028879 16899723264 53417 18446744073709551615");
        check(proc.equals(new Stat(1677, 417, 93028879, false)), "stat 字段错位");
        for (String text : new String[]{"", "Pss_Dirty: 50 kB\nSwapPss: 1 kB\n", "Pss: 4 MB\n",
                "Pss: 50 kB", "Pss: -3 kB\n", "Pss: 9223372036854775807 kB\n"}) {
            check(GuestPerformance.parsePss(text) == -1, "错误的 PSS 读数 " + text);
        }
        Path root = Files.createTempDirectory("ng-performance");
        try {
            sampleTree(root);
        } finally {
            for (String pid : new String[]{"1", "2", "3"}) {
                Files.deleteIfExists(root.resolve(pid + "/stat"));
                Files.deleteIfExists(root.resolve(pid + "/smaps_rollup"));
                Files.deleteIfExists(root.resolve(pid));
            }
            Files.delete(root);
        }
        check(GuestPerformance.percent(" 45 %\n", false) == 45, "利用率单位");
        check(GuestPerformance.percent("100\n", true) == 100, "百分比节点");
        for (String text : new String[] {"", "1/5", "101%", "-2%", "100", "40 30 20"}) {
            check(GuestPerformance.percent(text, false) == -1, "不应接受未确认的 GPU 值 " + text);
        }
        System.out.println("PASS GuestPerformance stat tree pss refresh pid-reuse partial cpu gpu");
    }
}
