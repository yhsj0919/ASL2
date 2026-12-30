"""独立验收包的只读桌面内存采样。例：desktop_memory.py debian --serial DEVICE --count 8

Chrome 的 status 与 smaps、安卓 mtrack 和 DMA-BUF 是不同口径。按同一进程和
启动时钟分组，避免把共享页、重复 FD 或刚好复用的 PID 当成新增分配。
不采集页面、输入、进程启动参数或用户文件。无权限或进程已退出时留空。
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time


APP = "dev.asl.ng.acceptance"
OUT = Path(__file__).resolve().parents[1] / ".stage" / "desktop-memory"

# 仅对受控测试 UID 的图形进程读取映射。/dev/mali0 的虚拟范围不是物理内存。
DETAIL = r"""
for p in "$@"; do
    d=/proc/$p
    [ -r "$d/status" ] || continue
    birth() { sed -E 's/^[0-9]+ \(.*\) //' "$d/stat" | cut -d' ' -f20; }
    b=$(birth)
    [ -n "$b" ] || continue
    echo "PID $p $b"
    grep -E '^(PPid|VmRSS|VmSize|RssFile|RssAnon|RssShmem|Threads):' "$d/status"
    grep -E '^(Rss|Pss|Pss_Anon|Pss_File|Pss_Shmem|SwapPss|Private_Dirty):' "$d/smaps_rollup"
    awk '$NF=="/dev/mali0" {print "MALI",$1,$2}' "$d/maps"
    ls -l "$d/fd" | awk '/ -> /{n++} / -> anon_inode:sync_file$/{s++} END{if(n)print "fds:",n,"\nsync:",s+0}'
    # 快速开关 FD 时有些节点会在枚举后消失。cat 继续读取后续节点，遇到 pos
    # 就清空上一条记录，不能把普通文件的 inode 与另一条记录的 size 拼在一起。
    cat "$d"/fdinfo/* 2>/dev/null | awk '
        /^pos:/{i=s=0} /^ino:/{i=$2} /^size:/{s=$2}
        /^exp_name:/{if(i&&s)print "DMA",i,s;i=s=0}
        /^flags:/{n++} END{if(n)print "fdinfo:",n}'
    echo "END $(birth)"
done
"""


def number(s, pattern):
    m = re.search(pattern, s, re.M)
    return int(m[1].replace(",", "")) if m else None


def detail_rows(raw):
    # 进程在采样中退出时 END 可能只有空值。分块后再匹配，避免吞掉下一个 PID。
    for block in re.split(r"(?=^PID )", raw, flags=re.M):
        m = re.fullmatch(r"PID (\d+) (\d+)\n(.*?)END (\d+)\s*", block, re.S)
        if not m or m[2] != m[4]:
            continue
        data = {k: int(v) for k, v in re.findall(r"^(\w+):\s*(\d+)", m[3], re.M)}
        spans = re.findall(r"^MALI ([\da-f]+)-([\da-f]+) (\S+)", m[3], re.M)
        data["mali_maps"] = len(spans)
        data["mali_tracking"] = sum(mode == "---s" for _, _, mode in spans)
        data["mali_virtual"] = sum(int(b, 16) - int(a, 16) for a, b, _ in spans) // 1024
        refs = re.findall(r"^DMA (\d+) (\d+)$", m[3], re.M)
        buffers = {i: int(size) for i, size in refs}
        data["start"] = int(m[2])
        if "fdinfo" in data:
            data.update(dma_fds=len(refs), dma_unique=len(buffers),
                        dma=sum(buffers.values()) // 1024)
        yield int(m[1]), data, buffers


def sample(adb, uid):
    def run(*cmd, script=None):
        output = subprocess.run([*adb, "shell", "-T", *cmd], timeout=35,
                                input=script.encode() if script else None, check=True,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        return output.stdout.decode("utf-8", "replace").replace("\r", "")

    start = time.monotonic()
    # 对投屏只返回服务端 PID。电脑上的窗口或安卓端的 sh 启动器都不是持有者。
    shell = run("cat /proc/uptime /proc/meminfo; ps -U 2000 -o PID,ARGS | "
                "awk '$2==\"app_process\" && $4==\"com.genymobile.scrcpy.Server\" {print \"CAST\",$1}'")
    row = dict(uptime=float(shell.split()[0]), **{
        k: number(shell, rf"^{k}:\s+(\d+)") for k in
        ("MemAvailable", "SwapFree", "AnonPages", "SUnreclaim", "PageTables", "Shmem")})
    # 受监督的 ELF 在 Android 的 NAME 列显示为 libddexec.so。只看 NAME
    # 会漏掉整棵 Chrome 进程树。宿主用包名，客体用线程名，不读取 argv。
    names = {}
    proc = run(f"ps -U {uid} -o PID,NAME,COMM")
    for line in proc.splitlines():
        cols = line.split(None, 2)
        if len(cols) != 3 or not cols[0].isdigit():
            continue
        name = cols[1] if cols[1] in (APP, APP + ":kde_desktop") else cols[2].strip("[]")
        if name in (APP, APP + ":kde_desktop", "kwin_wayland", "plasmashell", "chrome",
                    "CrRendererMain", "CrGpuMain", "CrUtilityMain"):
            names[int(cols[0])] = name.replace(APP, "host")
    app_buffers, tasks = {}, []
    if names:
        raw = run("run-as", APP, "sh", "-s", "--", *map(str, names), script=DETAIL)
        for pid, data, refs in detail_rows(raw):
            tasks.append(dict(pid=pid, name=names[pid], **data))
            app_buffers.update(refs)
    valid = bool(tasks) and len(tasks) == len(names) and all("dma" in task for task in tasks)
    row.update(tasks=tasks, app_dma=sum(app_buffers.values()) // 1024 if valid else None)
    # mtrack 可含未导出为 dmabuf 的 GPU 私有分配，不能把它再叠加到总 PSS 上。
    for task in tasks:
        if not task["mali_maps"] and not task["name"].startswith("host"):
            continue
        try:
            info = run(f"dumpsys meminfo {task['pid']}")
        except subprocess.CalledProcessError:
            continue
        for key in ("GL", "EGL"):
            task[key] = number(info, rf"^\s*{key} mtrack\s+([\d,]+)")
        task["graphics"] = number(info, r"^\s*Graphics:\s+([\d,]+)")
    row["cast"] = []
    for pid in re.findall(r"^CAST (\d+)$", shell, re.M):
        # 该机有些进程的 fdinfo 不能跨 UID 读取。nr_procs=1 只表示工具可见的
        # 单一持有者，无法据此排除编码器或 SurfaceFlinger 也有引用。
        result = run(f"dmabuf_dump -f {pid} 2>/dev/null || true")
        refs = {}
        for size, holders, inode in re.findall(
                r"(\d+) kB\s+\d+ kB\s+(\d+)\s+(\d+)\s+\S+\s*$", result, re.M):
            refs[inode] = int(size), int(holders)
        row["cast"].append(dict(pid=int(pid), count=len(refs),
                                dma=sum(n for n, _ in refs.values()) if refs else None,
                                common=sum(n for i, (n, _) in refs.items() if i in app_buffers)
                                if valid and refs else None))
    totals = run("dumpsys meminfo | grep -E '^(DMA-BUF:| *GPU:| *Lost RAM:)' || true")
    for key, exp in (("dma", r"^DMA-BUF:\s*([\d,]+)K"),
                     ("gpu", r"^\s*GPU:\s*([\d,]+)K"),
                     ("gpu_private", r"([\d,]+)K private\)"),
                     ("lost", r"Lost RAM:\s*(-?[\d,]+)K")):
        row[key] = number(totals, exp)
    row["sample_s"] = round(time.monotonic() - start, 2)
    return row


def report(path):
    series = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        row = json.loads(line)
        for task in row["tasks"]:
            if task.get("GL") is not None:
                key = task["name"], task["pid"], task["start"]
                series.setdefault(key, []).append((row["uptime"], task["GL"]))
    if not series:
        raise SystemExit("没有可用的 GL mtrack 记录")
    for (name, pid, birth), samples in series.items():
        begin, end = samples[0], samples[-1]
        seconds = end[0] - begin[0]
        rate = f"{(end[1]-begin[1])/1024/seconds:+.3f} MiB/s" if seconds > 0 else "单点"
        print(f"{name} {pid}@{birth}  {len(samples)} 次，{seconds:.1f} 秒，"
              f"GL {begin[1]} → {end[1]} KiB，峰值 {max(v for _, v in samples)} KiB，{rate}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name")
    parser.add_argument("--serial")
    parser.add_argument("--replay", action="store_true", help="只统计已保存采样，各进程独立计算")
    parser.add_argument("--count", type=int, default=1)
    parser.add_argument("--interval", type=float, default=30)
    opts = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", opts.name) or opts.count < 1 or opts.interval < 5:
        parser.error("标签只用字母数字、下划线或横线，次数须为正，重采样间隔至少 5 秒")
    path = OUT / (opts.name + ".jsonl")
    if opts.replay:
        return report(path)
    if not opts.serial:
        parser.error("采集需要 --serial")
    adb = ["adb", "-s", opts.serial]
    pkgs = subprocess.check_output([*adb, "shell", "pm", "list", "packages", "-U", "--user", "0", APP],
                                   timeout=10, encoding="utf-8")
    uid = re.search(r"^package:" + re.escape(APP) + r" uid:(\d+)\s*$", pkgs, re.M)
    if not uid:
        parser.error("未找到独立验收包")
    OUT.mkdir(exist_ok=True, parents=True)
    with path.open("x", encoding="utf-8") as output:
        for i in range(opts.count):
            tick = time.monotonic()
            row = sample(adb, int(uid[1]))
            print(json.dumps(row, separators=(",", ":")), file=output, flush=True)
            print(i, row["uptime"], "KiB available/globalDMA/GPUprivate/appDMA",
                  row["MemAvailable"], row["dma"], row["gpu_private"], row["app_dma"],
                  "cast", [c["dma"] for c in row["cast"]], flush=True)
            if i + 1 < opts.count:
                time.sleep(max(0, tick + opts.interval - time.monotonic()))


if __name__ == "__main__":
    main()
