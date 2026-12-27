"""Check nested command results. An Activity exit of zero alone proves nothing."""
from pathlib import Path
import argparse
import re

HELLO = "478f1304788d0309e8fdbecca76262b4482722e84607f8d782e0507ca13f97d9"


def require(condition, label):
    if not condition:
        raise ValueError(label)


def evidence(folder, distro, tag, case):
    text = (folder / f"{distro}-{tag}-{case}.log").read_text(encoding="utf-8-sig")
    lines = [line.split("NGDockerQA: ", 1)[1].rstrip() for line in text.splitlines()
             if "NGDockerQA: " in line]
    require(f"END {distro} {case} Outcome[kind=EXITED, code=0]" in lines, case)
    return lines


def verify(folder, distro, tag, engine_tag):
    client = evidence(folder, distro, tag, "client")
    for version in ("29.9.3", "v2.4.3", "1.5.3", "v5.8.1", "v0.39.1"):
        require(any(version in line for line in client), version)
    require([s for s in client if s.startswith("rc=") and s != "rc=0"] == ["rc=1"], "client errors")
    require(any("context import ng-copy" in s for s in client), "context")
    require("plugin-round=10" in evidence(folder, distro, tag, "repeat"), "plugin repeat")
    caps = evidence(folder, distro, tag, "caps")
    for test in ("kernel-unshare-fs errno=0", "netlink 0 bind errno=13", "netlink 6 socket errno=13",
                 "netlink 12 socket errno=13"):
        require(test in caps, test)
    rootless = evidence(folder, distro, tag, "rootless")
    require(any("failed to start the child" in line for line in rootless), "rootless result changed")
    engine = evidence(folder, distro, engine_tag, "engine")
    for item in ("daemon-exit=0", "reloaded=sha256:" + HELLO, "verified=" + HELLO,
                 "NG-BUSYBOX-OK", "29.9.3 vfs 0", "wget: socket: Operation not permitted"):
        require(item in engine, item)
    require(len({s for s in engine if s.startswith("verified=")}) == 3, "OCI blobs")
    require(any("cgroup.freeze: permission denied" in s for s in engine), "runc result changed")
    require(engine.count("1000") >= 2, "guest identity")
    for item in ("ANDROID_NG_HTTP_READY 200 body=verified", "HTTP/1.1 200 OK",
                 "ANDROID_NG_HTTP_STOPPED ConnectException"):
        require(engine.count(item) == 2, item)
    require(engine.count("NG-BUSYBOX-READ-OK") == 3, "HTTP body")
    compose = engine[engine.index("COMPOSE_BEGIN"):engine.index("COMPOSE_END")]
    for state in ("Started", "Removed"):
        require(any(line.endswith(" " + state) for line in compose), "Compose " + state)
    require("ANDROID_NG_HTTP_READY 200 body=verified" in compose, "Compose HTTP")
    # Check each result against the matching command, never the echoed argv.
    def check(start, output, code=0):
        for i, line in enumerate(engine):
            if not line.startswith("+ ") or not re.search(start, line):
                continue
            body = []
            for row in engine[i + 1:]:
                if row.startswith("rc="):
                    require(row == f"rc={code}" and (not output or output in body),
                            f"{start}: {row} {body[:2]}")
                    return
                if row.startswith("+ "):
                    break
                body.append(row)
        raise ValueError("no result for " + start)

    check(r"run .*--runtime=ng .*asl-ng-hello:1$", "ASL-NG-OCI-OK-1")
    check(r"logs ng-oci-", "ASL-NG-OCI-OK-1")
    check(r"inspect .*ng-oci-", "exited 0")
    check(r"sh -c exit 37$", "", 37)
    for program, msg in (("ng-c", "NG-C-OK uid=1000 gid=1000"), ("ng-cpp", "NG-CPP-OK sum=29"),
                         ("ng-go", "NG-GO-OK"), ("ng-lua", "NG-LUA-OK\t42"),
                         ("python3.14", "NG-PYTHON-OK"), ("perl", "NG-PERL-OK")):
        check("--entrypoint /" + re.escape(program) + " ", msg)
    for verb in ("create", "inspect", "rm"):
        check("volume " + verb + " ng-qa-", "")
    print(distro, "client, engine, trusted jobs, language checks, HTTP, Compose, shutdown OK")
    require("JRE_BEGIN" in engine, "missing JRE sample")
    check(r"run .*--runtime=ng .*asl-ng-jre:21$", "NG-JAVA-OK aarch64")
    lines = engine[engine.index("JVM_CPU_BEGIN"):engine.index("JVM_CPU_END")]
    for key, val in (("UseSVE", 2), ("MaxVectorSize", 16)):
        require(any(re.search(rf"\b{key}\s*=\s*{val}\b", line) for line in lines), key)
    require("rc=0" in lines and not any("Disabling SVE" in s for s in engine), "JVM flags")
    print(distro, "OpenJDK 21 NgCheck, UseSVE=2, MaxVectorSize=16 OK")
    if distro == "ubuntu":
        direct = evidence(folder, distro, engine_tag, "linux-languages")
        require(not any(s.startswith("rc=") and s != "rc=0" for s in direct), "ordinary Linux command failed")
        for value in ("NG-PYTHON-OK", "NG-PERL-OK", "NG-C-OK uid=1001 gid=1001", "NG-CPP-OK sum=29",
                      "NG-LUA-OK\t42", "NG-GO-OK", "NG-JAVA-OK aarch64"):
            require(value in direct, value)
        for key, val in (("UseSVE", 2), ("MaxVectorSize", 16)):
            require(any(re.search(rf"\b{key}\s*=\s*{val}\b", line) for line in direct), "ordinary " + key)
        print("Ubuntu ordinary user: 7 language checks and JVM flags OK")


def verify_web(folder, distro, local_only):
    raw = (folder / f"web-{distro}.log").read_bytes()
    text = raw.decode("utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig")
    ids = re.findall(r"NGDockerQA: ps -q web ([0-9a-f]{64})\b", text)
    require(len(ids) == 2 and ids[0] != ids[1], distro + " container replacement")
    require(re.search(r"WEB_USAGE Usage\(rssKiB=[1-9]\d*, threads=[1-9]\d*, cpuMillis=[1-9]\d*\)", text),
            distro + " process usage")
    for marker in ("WEB_RECREATE_OK", "WEB_CALLBACK_OK"):
        require("NGDockerQA: " + marker in text, distro + " " + marker)
    volumes = re.findall(r"Volume (qa[a-f0-9]{32}_records) Created", text)
    require(len(volumes) == 1 and f"Volume {volumes[0]} Removed" in text, distro + " volume lifecycle")
    print(distro, "local HTTP, callback, volume and metrics OK")
    if not local_only:
        require(re.search(r"WEB_OUTBOUND HTTP/1\.[01] [23]\d\d", text) and
                f"END {distro} web code=0" in text and "TRIAL_ERROR" not in text, distro + " outbound")
        print(distro, "outbound HTTP OK")


def verify_restart(folder, distro, text):
    before = (folder / f"host-{distro}.log").read_text(encoding="utf-8-sig")
    armed = re.search(r"(\d+)\s+\d+ I NGDockerQA: IMAGE #\d+ [0-9.]+ HOST-ARMED", before)
    resumed = re.search(r"(\d+)\s+\d+ I NGDockerQA: IMAGE #\d+ [0-9.]+ HOST-RESUMED", text)
    cycle = re.search(r"id=(build-[a-f0-9]{10}-recover),", before)
    require(armed and resumed and armed[1] != resumed[1], distro + " distinct host processes")
    require(cycle and cycle[0] in text and "HOST-CACHE-HIT" in text and "HOST-CACHE-COLD" not in text,
            distro + " cache checkpoint")
    print(distro, "host restart and cache recovery OK")


def verify_image(folder, distro):
    text = (folder / f"image-{distro}.log").read_text(encoding="utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} image code=0" in text, distro + " image exit")
    if "HOST-RESUMED" in text:
        verify_restart(folder, distro, text)
    ids = re.search(r"IMAGE BUILT sha256:([0-9a-f]{64}) sha256:([0-9a-f]{64})", text)
    require(ids and ids.group(1) != ids.group(2), distro + " two distinct local images")
    pos = 0
    require("Running in " not in text and "legacy builder" not in text, distro + " unexpected classic builder")
    for writer in ("one", "two"):
        require(text.count("SHARED-PRIVATE-" + writer) == 1,
                distro + " shared/private cache writer " + writer)
    for count in (1, 2):
        require(len(re.findall(r"LOCKED-CACHE-EXDEV-" + str(count) + r"\b", text)) == 1,
                distro + " concurrent cache writer " + str(count))
    if "NESTED-OK" not in text:
        print(distro, "nested stdout missing before logcat; checking the independent next-step checkpoint")
    for marker in ("IMAGE PASS snapshot EROFS unmount", "IMAGE PASS activation SIGURG", "IMAGE PASS native snapshot EROFS unmount",
                   "INTERRUPT-42", "RECOVERED-OK", "FILE-BIND-OK", "SECRET-OK", "PINNED-ATTR-OK", "DIR-CURSORS-OK", "DIR-LINKS-OK",
                   "CROSS-PATH-OK", "MEMORY-OK", "SSH-SIGNED-OK", "SSH-LIST-OK", "STEP-CLEAN", "TMPFS-ATTR-OK", "NESTED-CHECKPOINT", "TMPFS-QUOTA-OK", "FIRST-DIRTY-OK",
                   "MMAP-BUDGET-OK", "PARALLEL-BUDGET-OK", "INODE-BUDGET-OK", "MULTIUSER-OK", "EXTRA-GROUP-OK",
                   "WORKDIR /sample/work", "COPY --chmod=0644 BuildWeb.java", "RUN --mount=type=bind",
                   "--mount=type=cache", "jdk.compiler/com.sun.tools.javac.Main", "WORKDIR-EROFS-CACHE-cli", "BUILD-DNS-TCP-OK",
                   "naming to localhost/build-", "CLI-CLASS-cli", "COPY --chmod=0644 BuildWeb.java",
                   "jdk.compiler/com.sun.tools.javac.Main", "WORKDIR-EROFS-CACHE-compose", "BUILD-DNS-TCP-OK", "naming to localhost/build-",
                   "IMAGE BUILT sha256:", "IMAGE compose-postgres-1", "IMAGE compose-postgres-2",
                   "IMAGE PG6-OK-2", "IMAGE PASS java-build"):
        index = text.find(marker, pos)
        require(index >= 0, distro + " missing " + marker)
        pos = index + len(marker)
    require("could not bind IPv6" not in text, distro + " IPv6 bind failed")
    print(distro, "BuildKit, SIGURG, WORKDIR, file bind, secret DAC, SSH signature, native snapshot, nested mounts, pinned/tmpfs attributes, tmpfs first dirty/concurrency/inodes/cursors/dirfd/symlinks, supplementary groups, retry, shared/private/locked cache, EXDEV, javac, DNS/TCP, Compose, HTTP and PostgreSQL IPv6 OK")


def verify_ports(folder, distro):
    text = (folder / f"ports-{distro}.log").read_text(encoding="utf-8-sig")
    checks = re.findall(r"PORTS CHECK (\d+) ports=(\d+) bytes=(\d+)", text)
    expected = [(1, 96), (2, 0), (3, 0), (6, 1), (4, 0), (5, 96)]
    require([(int(i), int(n)) for i, n, _ in checks] == expected, distro + " port lifetime")
    require(all(int(size) > 16384 for _, n, size in checks if n == "96"), distro + " large view")
    for marker in ("established", "rebind 128", "inherited", "ports"):
        require("PORTS PASS " + marker in text, distro + " " + marker)
    require("TRIAL_ERROR" not in text and f"END {distro} ports code=0" in text, distro + " exit")
    print(distro, "96 listeners, dup, TCP stream, 128 rebinds, inheritance and SIGKILL OK")


def verify_packet(folder, distro):
    text = (folder / f"packet-{distro}.log").read_text(encoding="utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} packet code=0" in text, distro + " final state")
    for port in range(18200, 18204):
        require(f"PACKET PASS undeclared {port}" in text, distro + " undeclared port")
    for binding in ('"18204/tcp":[{"HostIp":"::","HostPort":"38204"}]',
                    '"18205/udp":[{"HostIp":"::","HostPort":"38205"}]'):
        require(binding in text, distro + " IPv6 publication")
    require("PACKET PASS-LAN" in text, distro + " missing host acknowledgement")
    print(distro, "four undeclared ports, IPv6 publish metadata and host acknowledgement OK")


def verify_v6(folder, distro):
    names = []
    for phase in ("v6", "resume6"):
        text = (folder / f"{phase}-{distro}.log").read_text(encoding="utf-8-sig")
        match = re.search(rf"V6 stage {phase} (six-[0-9a-f-]+)", text)
        require(match and "TRIAL_ERROR" not in text, distro + " " + phase)
        names.append(match.group(1))
        for expected in ("private-ok", "fd42:85::41 sixhost", "native6", "private denied",
                         "external HTTP/", "PASS " + phase):
            require("V6 " + expected in text, distro + " " + expected)
        final = f"END {distro} resume6 code=0" if phase == "resume6" else f"READY_FOR_FORCE_STOP {distro}"
        require(final in text, distro + " " + final)
    require(names[0] == names[1], distro + " container name changed")
    print(distro, "IPv6 listener, loopback scope, outbound HTTP and host recovery OK")


def verify_dual(folder, distro):
    text = (folder / f"dual-{distro}.log").read_text(encoding="utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} dual code=0" in text, distro + " final state")
    steps = re.findall(r"DUAL PASS (\w+)", text)
    require(steps == "connected restart engine cut absent again".split(), distro + " lifecycle")
    require(text.count("172.30.82.26 fd42:82::26 172.30.82.1 fd42:82::1 [visitor]") == 3,
            distro + " retained addresses, gateways and alias")
    for marker in ("ENGINE_RESTART", "READ_AFTER_DETACH=1", "READ6_AFTER_DETACH=1", "STABLE_FLOW_OK",
                   "/dev/tcp/fd42:82::41/18080: Permission denied"):
        require(marker in text, distro + " " + marker)
    again = text.split("DUAL STEP again", 1)[-1]
    require(re.search(r"fd42:82::41\s+ledger", again) and re.search(r"172\.30\.82\.41\s+STREAM ledger", again)
            and again.count("HTTP/1.1 200") >= 5, distro + " dual-stack reattach")
    print(distro, "dynamic endpoint restore, dual pools, disconnect and surviving flow OK")


def verify_switch(folder, distro):
    text = (folder / f"switch-{distro}.log").read_text(encoding="utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} switch code=0" in text, distro + " final state")
    for marker in ("READY 18080", "SWITCH 172.29.74.17", "SWITCH 172.29.75.22",
                   "IPv4 address unavailable", "nameserver 127.0.0.11", "STREAM example.com", "SWITCH_OK"):
        require(marker in text, distro + " " + marker)
    require(re.findall(r"SWITCH PASS (\d)", text) == list("1234"), distro + " transitions")
    require(text.count("SWITCH client ") == 1, distro + " single client")
    steps = re.split(r"SWITCH STEP [1-4]", text)[1:]
    require(len(steps) == 4, distro + " client transcript")
    for i, step in enumerate(steps):
        if i % 2:
            require(len(re.findall(r"172\.29\.75\.41\s+STREAM ledger", step)) == 2
                    and "HTTP/1.1 200" in step, distro + " DNS and HTTP")
        else:
            require("STREAM ledger" not in step and "/dev/tcp/172.29.75.41/18080: Permission denied" in step,
                    distro + " detached")
    print(distro, "IPAM, DNS, attach, detach and reattach OK")


def verify_native(folder, distro):
    raw = (folder / f"native-{distro}.log").read_bytes()
    text = raw.decode("utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} native-pg code=0" in text, distro + " final state")
    for key in ("web", "db"):
        ids = re.findall(rf"NGDockerQA: ps -q {key} ([0-9a-f]{{64}})\b", text)
        require(len(set(ids)) == (3 if key == "db" else 2), distro + " " + key + " replacement")
        if key == "web":
            require(len(ids) >= 3 and ids[0] == ids[-2] != ids[-1], distro + " surviving web")
    pos = 0
    for marker in ("WEB_OUTBOUND HTTP/1.1 200", "BRIDGE_PORTS_OK",
                   "Three concurrent PostgreSQL backends", "NETWORK frontend getent hosts portal",
                   "NETWORK backend getent hosts api-internal && getent hosts pg-data",
                   "kill -s SIGKILL db", "NETWORK backend getent hosts api-internal && ! getent hosts pg-data",
                   "automatic recovery in progress", "DB_RECOVERED_SAME_WEB", "BRIDGE_RECREATE_OK"):
        pos = text.find(marker, pos)
        require(pos >= 0, distro + " " + marker)
    require("PGlite" not in text and re.search(r"web-1\s+\| PostgreSQL 16\.", text), distro + " PostgreSQL 16")
    events = re.findall(r"BRIDGE_VOLUMES (asl-[0-9a-f]{16}) ([05])\b", text)
    require(len(events) == 3 and events == [(events[0][0], n) for n in "550"], distro + " volumes")
    print(distro, "native PostgreSQL, concurrent JDBC, SIGKILL, WAL recovery and cleanup OK")


def verify_pg(folder, distro):
    raw = (folder / f"pg-{distro}.log").read_bytes()
    text = raw.decode("utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} pg code=0" in text, distro + " final state")
    for key in ("web", "db"):
        ids = re.findall(rf"NGDockerQA: ps -q {key} ([0-9a-f]{{64}})\b", text)
        require(len(ids) == len(set(ids)) == 2, distro + " " + key + " replacement")
    pos = 0
    for marker in ("Ready for JDBC", "WEB_OUTBOUND HTTP/1.1 200", "BRIDGE_PORTS_OK",
                   "New cluster", "Existing cluster", "BRIDGE_RECREATE_OK"):
        pos = text.find(marker, pos)
        require(pos >= 0, distro + " " + marker)
    require("PGlite" in text and re.search(r"web-1\s+\| PostgreSQL \d+", text), distro + " JDBC")
    events = re.findall(r"BRIDGE_VOLUMES (asl-[0-9a-f]{16}) ([03])\b", text)
    require(len(events) == 3 and events == [(events[0][0], n) for n in "330"], distro + " volumes")
    print(distro, "Compose CLI, JDBC/PGlite, outbound, two ports, replacement and cleanup OK")


def verify_bridge(folder, distro):
    raw = (folder / f"bridge-{distro}.log").read_bytes()
    text = raw.decode("utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig")
    require("TRIAL_ERROR" not in text and f"END {distro} bridge code=0" in text, distro + " final state")
    for key in ("web", "db"):
        ids = re.findall(rf"NGDockerQA: ps -q {key} ([0-9a-f]{{64}})\b", text)
        require(len(ids) == len(set(ids)) == 3, distro + " " + key + " replacement")
    for marker in ("BRIDGE_RECREATE_OK", "BRIDGE_SPLIT_OK", "SQLite 3.46.1 listening"):
        require(marker in text, distro + " " + marker)
    require(text.count("BRIDGE_PORTS_OK") == 2, distro + " both ports")
    events = re.findall(r"BRIDGE_VOLUMES (asl-[0-9a-f]{16}) ([03])\b", text)
    require(len(events) == 5, distro + " volume checkpoints")
    project, other = events[0][0], events[3][0]
    require(project != other and events == [(project, "3"), (project, "3"), (project, "0"),
                                            (other, "3"), (other, "0")], distro + " volume lifecycle")
    print(distro, "two TCP ports, SQLite, three volumes, replacement, split and cleanup OK")


def verify_storage(folder, distro):
    # The dedicated script runs inside the QA helper. Require its own exit
    # status plus every expected observation, including the second container.
    checks = {
        "extra": {"CAP-OK": 2, "ATTR-OK": 2, "ACL-NAMED-OK": 1,
                  "TMPFS-RO-OK": 1, "SHARED-OK": 2, "NG-EXTRA-OK": 1},
        "prop": {"NO-MOUNT-OK": 1, "PROPAGATION-OK": 1, "NG-PROP-OK": 1},
        "native2": {"NG-NATIVE-WRITE": 1, "NG-NATIVE-OK": 1},
        "layer": {"ATTR-OK": 6, "NG-FLAT-OK": 1, "NG-LAYER-OK": 1},
    }
    for name, markers in checks.items():
        raw = (folder / f"{name}-{distro}.log").read_bytes()
        text = raw.decode("utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig")
        lines = [line.split("NGDockerQA: IMAGE ", 1)[1].strip()
                 for line in text.splitlines() if "NGDockerQA: IMAGE " in line]
        require([line for line in lines if line.startswith("QA-RESULT=")] == ["QA-RESULT=0"],
                f"{distro} {name} exit")
        for key, count in markers.items():
            require(lines.count(key) == count, f"{distro} {name} {key} count")
        if name == "native2":
            require(any(line.startswith("native ") and "io.containerd.snapshotter.v1" in line
                        for line in lines), distro + " snapshotter")
            require("Loaded image: ubuntu:24.04" in lines, distro + " native import")
            require("failed to unmount IPC" not in text, distro + " IPC cleanup")


def verify_build_storage(folder, distro):
    raw = (folder / f"bench-{distro}.log").read_text(encoding="utf-8-sig")
    lines = [line.split("NGDockerQA: IMAGE ", 1)[1].strip()
             for line in raw.splitlines() if "NGDockerQA: IMAGE " in line]
    require("NG-BENCH-OK" in lines and "QA-RESULT=0" in lines, distro + " build exit")
    require(any(line.startswith("native ") and "io.containerd.snapshotter.v1" in line
                for line in lines), distro + " native driver")
    disk = (folder / f"disk-{distro}.log").read_text(encoding="utf-8-sig").splitlines()
    require(len(disk) == 3, distro + " disk samples")
    usage = []
    for phase, row in zip(("start", "afterNative", "afterVfs"), disk):
        key, engine, path, ctr, store, data, location = row.split()
        require(key == phase and path == "var/lib/asl-docker/engine" and
                store == "var/lib/asl-docker/ctr", distro + " disk paths")
        ns = location.split("/")[2]
        require(location == f"run/asl-docker/{ns}/data" and
                f"DISK {phase} {ns}" in lines, distro + " instance")
        usage.append((int(engine), int(ctr) + int(data)))
    start = 0
    for backend, delta in (("native", usage[1][1] - usage[0][1]),
                           ("vfs", usage[2][0] - usage[1][0])):
        elapsed = []
        for mode in ("cold", "warm"):
            prefix = f"TIME {backend} {mode} "
            end, line = next((i, s) for i, s in enumerate(lines) if s.startswith(prefix))
            step = next(s.split()[0] for s in lines[start:end] if " RUN --mount=type=tmpfs" in s)
            require((f"{step} CACHED" in lines[start:end]) == (mode == "warm"),
                    distro + " " + backend + " cache state")
            elapsed.append(int(line.split()[3]))
            start = end + 1
        require(f"RUN-OK {backend}" in lines[start:], distro + " " + backend + " output")
        print(distro, backend, *elapsed, "ms", round(delta / 1024, 1), "MiB")


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("logs", type=Path)
    cli.add_argument("tag")
    cli.add_argument("engine_tag", nargs="?")
    cli.add_argument("--distro", choices=["ubuntu", "debian", "fedora"])
    args = cli.parse_args()
    for distro in ([args.distro] if args.distro else ["ubuntu", "debian", "fedora"]):
        if args.tag == "build-storage":
            verify_build_storage(args.logs, distro)
        elif args.tag == "storage":
            verify_storage(args.logs, distro)
        elif args.tag == "image-restart":
            verify_image(args.logs, distro)
            require("HOST-RESUMED" in (args.logs / f"image-{distro}.log").read_text(encoding="utf-8-sig"),
                    distro + " missing host restart")
        elif args.tag == "image":
            verify_image(args.logs, distro)
        elif args.tag == "ports":
            verify_ports(args.logs, distro)
        elif args.tag == "packet":
            verify_packet(args.logs, distro)
        elif args.tag == "v6":
            verify_v6(args.logs, distro)
        elif args.tag == "dual":
            verify_dual(args.logs, distro)
        elif args.tag == "switch":
            verify_switch(args.logs, distro)
        elif args.tag == "native":
            verify_native(args.logs, distro)
        elif args.tag == "pg":
            verify_pg(args.logs, distro)
        elif args.tag == "bridge":
            verify_bridge(args.logs, distro)
        elif args.tag in ("web", "web-local"):
            verify_web(args.logs, distro, args.tag == "web-local")
        else:
            verify(args.logs, distro, args.tag, args.engine_tag or args.tag)
