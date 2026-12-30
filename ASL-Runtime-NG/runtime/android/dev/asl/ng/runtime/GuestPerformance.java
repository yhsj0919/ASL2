package dev.asl.ng.runtime;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 供宿主窗口按需采样。每个窗口持有一个实例，在同一后台线程约每秒调用一次。
 * 不开启常驻线程，不运行 shell。关闭监视后直接丢弃实例，避免把后台休眠算进下次读数。
 */
public final class GuestPerformance {
    /**
     * CPU 以占满一个核心为 100%，PSS 按比例分摊当前宿主及其同 UID 可见子进程的共享页。
     * GPU 为设备整体忙碌率。负值表示不可用，首次采样尚无 CPU 时间差。
     */
    public record Snapshot(double cpuPercent, long pssBytes, int gpuPercent, int processCount) {}

    private final File proc;
    private final int root;
    private final long ticksPerSecond;
    private final byte[] scratch = new byte[2048];
    private Map<Integer, Stat> previous = Map.of();
    private long lastTime;
    private long lastPssTime;
    private long pssBytes = -1;
    private boolean sampledPss;
    private File gpu;
    private boolean probed;
    private long nextGraphics;
    private long graphicsBytes = -1;

    /** Android 未开放 GPU 利用率时补充宿主合成进程的图形内存，仅限本进程。
     * 该项由系统收集，更新频率较低，不与 PSS 相加，不能折算为整机 GPU 负载。 */
    public long compositorGraphicsBytes(android.app.ActivityManager manager) {
        long now = System.nanoTime();
        if (nextGraphics != 0 && now - nextGraphics < 0) return graphicsBytes;
        nextGraphics = now + 5_000_000_000L;
        graphicsBytes = -1;
        if (manager == null) return -1;
        try {
            var result = manager.getProcessMemoryInfo(new int[]{root});
            if (result != null && result.length > 0 && result[0] != null) {
                long kb = Long.parseLong(result[0].getMemoryStat("summary.graphics"));
                if (kb > 0) graphicsBytes = Math.multiplyExact(kb, 1024L);
            }
        } catch (RuntimeException unavailable) {
            // 部分机型不提供图形分项，不把它显示为零。
        }
        return graphicsBytes;
    }

    public GuestPerformance() {
        this(Process.myPid(), Os.sysconf(OsConstants._SC_CLK_TCK), new File("/proc"));
    }

    GuestPerformance(int root, long ticksPerSecond, File proc) {
        this.root = root;
        this.ticksPerSecond = ticksPerSecond;
        this.proc = proc;
    }

    public Snapshot sample() {
        return sample(true);
    }

    public Snapshot sample(boolean includeMemory) {
        Map<Integer, Stat> visible = new HashMap<>();
        try {
            String[] names = proc.list();
            if (names == null) includeMemory = false;
            int uid = Process.myUid();
            if (names != null) for (String name : names) {
                if (name.charAt(0) < '1' || name.charAt(0) > '9') continue;
                int pid = Integer.parseInt(name);
                if (pid == root) continue;
                try {
                    File dir = new File(proc, name);
                    if (Os.stat(dir.getPath()).st_uid == uid)
                        visible.put(pid, parse(read(new File(dir, "stat"))));
                } catch (ErrnoException | IOException | RuntimeException ignored) {
                    // 枚举和读 stat 之间可能已经退出。下次按 pid 和启动时间重新建立基线。
                }
            }
        } catch (RuntimeException ignored) {
            // 宿主只允许访问 /proc/self 时，仍可显示当前进程数据。
            includeMemory = false;
        }
        try {
            visible.put(root, parse(read(new File(proc, "self/stat"))));
        } catch (IOException | RuntimeException ignored) { }
        return snapshot(visible, System.nanoTime(), gpuBusy(), includeMemory);
    }

    record Stat(int parent, long ticks, long start, boolean zombie) {}

    static Stat parse(String stat) {
        // comm 可包含空格、换行和右括号。以最后一个右括号为界，从第 3 字段 state 开始编号。
        String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ", 21);
        return new Stat(Integer.parseInt(fields[1]), Long.parseLong(fields[11]) + Long.parseLong(fields[12]),
                Long.parseLong(fields[19]), fields[0].equals("Z"));
    }

    Snapshot snapshot(Map<Integer, Stat> visible, long now, int busy, boolean includeMemory) {
        long elapsed = now - lastTime;
        long ticks = 0;
        boolean changed = false;
        boolean compared = false;
        Map<Integer, Stat> current = new HashMap<>();
        for (var entry : visible.entrySet()) {
            int pid = entry.getKey();
            Stat stat = entry.getValue();
            int ancestor = pid;
            // 同一 UID 可同时有多个 Linux 空间。只沿当前宿主的进程树统计，限制遍历以容忍竞态。
            for (int n = visible.size(); ancestor != root && n > 0; n--) {
                Stat next = visible.get(ancestor);
                if (next == null) break;
                ancestor = next.parent;
            }
            if (ancestor != root || !visible.containsKey(root) || stat.zombie) continue;
            current.put(pid, stat);
            Stat prior = previous.get(pid);
            if (prior == null || prior.start != stat.start || prior.parent != stat.parent) changed = true;
            if (prior != null && prior.start == stat.start && prior.ticks <= stat.ticks) {
                ticks += stat.ticks - prior.ticks;
                compared = true;
            }
        }
        // 2026-12：桌面和多进程应用共享大量库，逐进程 RSS 相加会严重高估。
        // smaps_rollup 会遍历页表，稳定时仅每 5 秒读一次。树变化时立即撤下旧总数，
        // 最多每 2 秒重采，避免高频创建子进程时每帧都扫。收起后停止读取。
        if (changed || current.size() != previous.size()) pssBytes = -1;
        if (!includeMemory || current.isEmpty()) {
            pssBytes = -1;
            sampledPss = false;
        } else if (!sampledPss || now - lastPssTime >= (pssBytes < 0 ? 2_000_000_000L : 5_000_000_000L)) {
            pssBytes = treePss(current);
            lastPssTime = now;
            sampledPss = true;
        }
        previous = current;
        lastTime = now;
        double cpu = compared && elapsed > 0 && ticksPerSecond > 0
                ? ticks * 100_000_000_000.0 / elapsed / ticksPerSecond : -1;
        return new Snapshot(cpu, pssBytes, busy, current.size());
    }

    private long treePss(Map<Integer, Stat> current) {
        long sum = 0;
        try {
            for (var entry : current.entrySet()) {
                File dir = new File(proc, entry.getKey().toString());
                long bytes = parsePss(read(new File(dir, "smaps_rollup")));
                if (bytes < 0) return -1;
                // 读取期间可能退出、换父进程或复用 PID。只发布完整的一轮，
                // 不将部分进程的 PSS 或 RSS 当作整棵树的 PSS。
                Stat after = parse(read(new File(dir, "stat")));
                Stat before = entry.getValue();
                if (after.zombie || after.start != before.start || after.parent != before.parent) return -1;
                sum = Math.addExact(sum, bytes);
            }
            return sum;
        } catch (IOException | RuntimeException unavailable) {
            return -1;
        }
    }

    static long parsePss(String rollup) {
        // 只认完整的 Pss 行。Pss_Anon、Pss_File 等已包含在其中，SwapPss 单独记账。
        int pos = rollup.startsWith("Pss:") ? 0 : rollup.indexOf("\nPss:") + 1;
        if (!rollup.startsWith("Pss:", pos)) return -1;
        int end = rollup.indexOf('\n', pos);
        if (end < 0) return -1;
        String value = rollup.substring(pos + 4, end).trim();
        if (!value.endsWith(" kB")) return -1;
        try {
            long kb = Long.parseLong(value.substring(0, value.length() - 3).trim());
            return kb >= 0 && kb <= Long.MAX_VALUE / 1024 ? kb * 1024 : -1;
        } catch (NumberFormatException bad) {
            return -1;
        }
    }

    // 只认单位明确的忙碌百分比。未开放硬件计数时不能用频率、帧率或显存占用反推。
    private int gpuBusy() {
        if (!probed) {
            probed = true;
            for (String path : new String[] {
                    "/sys/class/misc/mali0/device/utilization",
                    "/sys/class/misc/mali0/device/gpu_busy_percentage",
                    "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage",
                    "/sys/class/drm/card0/device/gpu_busy_percent"}) {
                gpu = new File(path);
                int value = readBusy();
                if (value >= 0) return value;
            }
            gpu = null;
        }
        return gpu == null ? -1 : readBusy();
    }

    private int readBusy() {
        try {
            return percent(read(gpu), !gpu.getName().equals("utilization"));
        } catch (IOException | RuntimeException ignored) {
            return -1;
        }
    }

    static int percent(String raw, boolean percentNode) {
        String value = raw.trim();
        if (value.endsWith("%")) value = value.substring(0, value.length() - 1).trim();
        else if (!percentNode) return -1;
        try {
            int number = Integer.parseInt(value);
            return number >= 0 && number <= 100 ? number : -1;
        } catch (NumberFormatException bad) {
            return -1;
        }
    }

    private String read(File file) throws IOException {
        // procfs/sysfs 文件大小可能报告为 0，直接读一次，复用同一小块内存。
        try (var input = new FileInputStream(file)) {
            int n = input.read(scratch);
            return n <= 0 ? "" : new String(scratch, 0, n, StandardCharsets.US_ASCII);
        }
    }
}
