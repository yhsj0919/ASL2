package dev.asl.ng.runtime;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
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
    public record ProcessRow(int pid, int parentPid, String name, double cpuPercent, long pssBytes, int threads) {}

    private final File proc;
    private final int root;
    private final long ticksPerSecond;
    // NG 的加载器和库目录参数有时已超过 2 KiB。复用 4 KiB 读取首段，
    // 截断时只解析完整字段，不为超长命令额外分配或保存原文。
    private final byte[] scratch = new byte[4096];
    private Map<Integer, Stat> previous = Map.of();
    private final Map<Integer, Long> processPss = new HashMap<>();
    private List<ProcessRow> rows = List.of();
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
        return sample(includeMemory, false);
    }

    /** 最近一次采样的不可变明细。未请求明细时清空，不额外枚举进程。 */
    public List<ProcessRow> processes() {
        return rows;
    }

    public Snapshot sample(boolean includeMemory, boolean includeProcesses) {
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
        return snapshot(visible, System.nanoTime(), gpuBusy(), includeMemory, includeProcesses);
    }

    record Stat(int parent, long ticks, long start, boolean zombie, int threads, String comm) {
        Stat(int parent, long ticks, long start, boolean zombie) {
            this(parent, ticks, start, zombie, -1, "");
        }

        boolean sameProcess(Stat other) {
            return other != null && !other.zombie && start == other.start && parent == other.parent;
        }
    }

    static Stat parse(String stat) {
        // comm 可包含空格、换行和右括号。以最后一个右括号为界，从第 3 字段 state 开始编号。
        int end = stat.lastIndexOf(')');
        String[] fields = stat.substring(end + 2).split(" ", 21);
        return new Stat(Integer.parseInt(fields[1]), Long.parseLong(fields[11]) + Long.parseLong(fields[12]),
                Long.parseLong(fields[19]), fields[0].equals("Z"), Integer.parseInt(fields[17]),
                stat.substring(stat.indexOf('(') + 1, end));
    }

    Snapshot snapshot(Map<Integer, Stat> visible, long now, int busy, boolean includeMemory) {
        return snapshot(visible, now, busy, includeMemory, false);
    }

    Snapshot snapshot(Map<Integer, Stat> visible, long now, int busy, boolean includeMemory,
                      boolean includeProcesses) {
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
            if (!stat.sameProcess(prior)) {
                changed = true;
                processPss.remove(pid);
            }
            if (prior != null && prior.start == stat.start && prior.ticks <= stat.ticks) {
                ticks += stat.ticks - prior.ticks;
                compared = true;
            }
        }
        // 2026-12：桌面和多进程应用共享大量库，逐进程 RSS 相加会严重高估。
        // smaps_rollup 会遍历页表，稳定时仅每 5 秒读一次。树变化时立即撤下旧总数，
        // 最多每 2 秒重采，避免高频创建子进程时每帧都扫。收起后停止读取。
        if (changed || current.size() != previous.size()) {
            pssBytes = -1;
            processPss.keySet().retainAll(current.keySet());
        }
        if (!includeMemory || current.isEmpty()) {
            pssBytes = -1;
            processPss.clear();
            sampledPss = false;
        } else if (!sampledPss || now - lastPssTime >= (pssBytes < 0 ? 2_000_000_000L : 5_000_000_000L)) {
            pssBytes = treePss(current);
            lastPssTime = now;
            sampledPss = true;
        }
        if (includeProcesses) {
            var details = new ArrayList<ProcessRow>(current.size());
            for (var entry : current.entrySet()) {
                int pid = entry.getKey();
                Stat stat = entry.getValue(), prior = previous.get(pid);
                long delta = prior != null && stat.start == prior.start ? stat.ticks - prior.ticks : -1;
                details.add(new ProcessRow(pid, stat.parent, processName(pid, stat), cpu(delta, elapsed),
                        processPss.getOrDefault(pid, -1L), stat.threads));
            }
            rows = List.copyOf(details);
        } else {
            rows = List.of();
        }
        previous = current;
        lastTime = now;
        return new Snapshot(compared ? cpu(ticks, elapsed) : -1, pssBytes, busy, current.size());
    }

    private double cpu(long ticks, long elapsed) {
        return ticks >= 0 && elapsed > 0 && ticksPerSecond > 0
                ? ticks * 100_000_000_000.0 / elapsed / ticksPerSecond : -1;
    }

    private long treePss(Map<Integer, Stat> current) {
        long sum = 0;
        // 明细与总数共用一次页表遍历。缺项时其余进程仍有参考价值，但不能发布部分总量。
        processPss.clear();
        for (var entry : current.entrySet()) {
            try {
                File dir = new File(proc, entry.getKey().toString());
                long bytes = parsePss(read(new File(dir, "smaps_rollup")));
                if (bytes < 0) continue;
                // 读取期间可能退出、换父进程或复用 PID。只发布完整的一轮，
                // 不将部分进程的 PSS 或 RSS 当作整棵树的 PSS。
                Stat after = parse(read(new File(dir, "stat")));
                Stat before = entry.getValue();
                if (!before.sameProcess(after)) continue;
                sum = Math.addExact(sum, bytes);
                processPss.put(entry.getKey(), bytes);
            } catch (IOException | RuntimeException unavailable) {
                // 无权读取、进程已退出或总量溢出时，本轮总数不可用。
            }
        }
        return processPss.size() == current.size() ? sum : -1;
    }

    private String processName(int pid, Stat stat) {
        // Android 的独立窗口名含包名和冒号，不能把它当作客体可执行文件解析。
        if (pid == root) return "ASL 宿主";
        if ("libngsession.so".equals(stat.comm)) return "NG 监督器";
        File dir = new File(proc, Integer.toString(pid));
        try {
            String command = read(new File(dir, "cmdline"));
            // 进程可能在枚举后退出，复用同一 PID 的新进程名称不能贴到旧的采样上。
            if (stat.sameProcess(parse(read(new File(dir, "stat"))))) return processLabel(command, stat.comm);
        } catch (IOException | RuntimeException ignored) {
            // 访问受限时只取本次 stat 里的短名。
        }
        return processLabel("", stat.comm);
    }

    private static String executable(String path) {
        if (path.indexOf(':') >= 0 || path.indexOf('?') >= 0 || path.indexOf('=') >= 0) return "";
        String name = path.substring(path.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.length() > 80 || name.startsWith("-") || name.startsWith(".")) return "";
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!Character.isLetterOrDigit(c) && "._+-".indexOf(c) < 0) return "";
        }
        return name;
    }

    private static boolean loader(String name) {
        return name.startsWith("ld-linux-") || name.startsWith("ld-musl-") || name.equals("ld.so");
    }

    static String processLabel(String command, String comm) {
        // NG 动态入口依次传递启动器、加载器路径及其 argv[0]、选项、程序。
        // 只解析完整的 NUL 分隔项。不能直接显示命令行，里面可能带登录链接或凭据。
        int end = command.indexOf('\0');
        String name = end > 0 ? executable(command.substring(0, end)) : "";
        if (name.equals("libddexec.so") || loader(name)) {
            while (end >= 0) {
                int start = end + 1;
                end = command.indexOf('\0', start);
                if (end < 0) break;
                String token = command.substring(start, end);
                if (loader(executable(token))) continue;
                if (token.equals("--library-path") || token.equals("--preload") || token.equals("--argv0")) {
                    end = command.indexOf('\0', end + 1);
                    continue;
                }
                String program = executable(token);
                if (!program.isEmpty()) name = program;
                break;
            }
        }
        if (name.isEmpty()) name = executable(comm);
        if (name.isEmpty()) name = "—";
        // Chromium 系应用共用同一可执行文件，仅将已知角色转换为固定标签。
        int role = command.indexOf("\0--type=");
        if (role >= 0) {
            int start = role + 8;
            int stop = command.indexOf('\0', start);
            if (stop >= 0) name += switch (command.substring(start, stop)) {
                case "renderer" -> " · 渲染";
                case "gpu-process" -> " · GPU";
                case "utility" -> command.contains("\0--utility-sub-type=network.mojom.NetworkService\0")
                        ? " · 网络" : " · 工具";
                // fork 后子进程可能仍持有父进程的 --type，以已更新的线程名为准。
                case "zygote" -> switch (comm) {
                    case "CrRendererMain" -> " · 渲染";
                    case "CrGpuMain" -> " · GPU";
                    default -> " · 孵化";
                };
                default -> "";
            };
        }
        return name;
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
