package dev.asl.ng.runtime;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Measures kernel isolation from the Android app and its NG guest. Results describe the tested context. */
public final class IsolationProbe {
    private IsolationProbe() {}

    public record Observation(String feature, String result, String evidence) {}

    private record Report(GuestExecution.Outcome outcome, String output) {}

    private static <T> FutureTask<T> startReader(Callable<T> action) {
        var task = new FutureTask<>(action);
        var thread = new Thread(task, "ng-isolation-reader");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    // Bound both pipe reads and supervisor exit. A descendant can keep stdout open.
    private static <T> T bounded(GuestExecution.Command command, Callable<T> action)
            throws IOException, InterruptedException {
        var task = startReader(action);
        try {
            return task.get(15, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            command.stop();
            task.cancel(true);
            var cleanup = startReader(command::await);
            try {
                cleanup.get(3, TimeUnit.SECONDS);
            } catch (TimeoutException | ExecutionException failure) {
                cleanup.cancel(true);
                throw new IOException("隔离探针超时，未确认进程回收", failure);
            }
            throw new IOException("隔离探针超时", timeout);
        } catch (ExecutionException failure) {
            throw new IOException("读取隔离探针失败", failure.getCause());
        } finally {
            if (!task.isDone()) task.cancel(true);
        }
    }

    private static Report finish(GuestExecution.Command command) throws IOException, InterruptedException {
        return bounded(command, () -> {
            command.input().close();
            byte[] result = command.output().readNBytes(65537);
            if (result.length > 65536) throw new IOException("NG 隔离能力报告超出长度");
            return new Report(command.await(), new String(result, StandardCharsets.UTF_8).strip());
        });
    }

    private static File executable(Context context) throws IOException {
        File executable = new File(context.getApplicationInfo().nativeLibraryDir, "libngisolation.so");
        if (!executable.canExecute()) throw new IOException("找不到 NG 隔离能力探针");
        return executable;
    }

    public static List<Observation> host(Context context) throws IOException, InterruptedException {
        Path scratch = Files.createTempDirectory(context.getCacheDir().toPath(), "ng-isolation-");
        try (var command = GuestExecution.start(context, new ProcessBuilder(
                executable(context).getPath(), scratch.toString()).directory(context.getCacheDir())
                .redirectErrorStream(true))) {
            return collect(command);
        } finally {
            Files.deleteIfExists(scratch);
        }
    }

    public static List<Observation> guest(Context context, LinuxSpace space)
            throws IOException, InterruptedException {
        Path directory = Files.createTempDirectory(space.guestPath("/tmp").toPath(), "ng-isolation-");
        Path probe = directory.resolve("probe");
        try {
            Files.copy(executable(context).toPath(), probe);
            if (!directory.toFile().setExecutable(true, false) || !probe.toFile().setExecutable(true, false)
                    || !probe.toFile().setReadable(true, false)) throw new IOException("无法执行客体能力探针");
            String scratch = "/tmp/" + directory.getFileName();
            List<Observation> observations;
            try (var command = space.startCommand(List.of("/usr/bin/bash", "-c",
                    "exec \"$1\" \"$2\"", "ng-isolation", scratch + "/probe", scratch), Map.of("LC_ALL", "C"))) {
                observations = new ArrayList<>(collect(command));
            }
            checkSessions(space, observations, scratch + "/probe");
            return List.copyOf(observations);
        } finally {
            Files.deleteIfExists(probe);
            Files.deleteIfExists(directory);
        }
    }

    private static LinuxSpace.Identity ordinaryIdentity(LinuxSpace space) throws IOException {
        var selected = new SpaceAccounts(space).selected();
        return selected == null ? new LinuxSpace.Identity(1001, 1001)
                : new LinuxSpace.Identity(selected.uid(), selected.gid());
    }

    private static void checkSessions(LinuxSpace space, List<Observation> observations, String probe)
            throws IOException, InterruptedException {
        var identity = ordinaryIdentity(space);
        try (var listener = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
             var peer = space.startCommandAs(identity,
                     List.of("/usr/bin/bash", "-c", "echo $$; read -r reply; test \"$reply\" = done"), Map.of())) {
            String pid = bounded(peer, () -> new BufferedReader(
                    new InputStreamReader(peer.output(), StandardCharsets.UTF_8)).readLine());
            if (pid == null || !pid.matches("[1-9][0-9]*")) throw new IOException("隔离对照会话未启动");
            // Compare the same peer and endpoint before and after the restricted child.
            for (var policy : List.of(GuestExecution.Isolation.INHERIT, GuestExecution.Isolation.LOCAL_SCOPE,
                    GuestExecution.Isolation.PRIVATE_NAMESPACES, GuestExecution.Isolation.INHERIT)) {
                var script = """
                        set -eu
                        user=$(id -u)
                        group=$(id -g)
                        if [[ "$user:$group" != "$1:$2" ]]; then
                            echo "unexpected user=$user group=$group expected=$1:$2"
                            exit 2
                        fi
                        if [[ "$5" = PRIVATE_NAMESPACES ]]; then test "$$" = 1; fi
                        expected=no
                        if [[ "$5" = INHERIT ]]; then expected=yes; fi
                        check_access() {
                            kill -0 "$BASHPID"
                            read -r release < /etc/os-release
                            test -n "$release"
                            kill -0 "$3" 2>/dev/null && signal=yes || signal=no
                            { read -r line < "/proc/$3/status"; } 2>/dev/null && proc=yes || proc=no
                            { : <>"/dev/tcp/127.0.0.1/$4"; } 2>/dev/null && tcp=yes || tcp=no
                            if [[ "$signal/$proc/$tcp" != "$expected/$expected/$expected" ]]; then
                                echo "unexpected pid=$BASHPID signal=$signal proc=$proc tcp=$tcp"
                                exit 3
                            fi
                        }
                        check_access "$@"
                        (
                            check_access "$@"
                            (check_access "$@") &
                            wait "$!"
                        ) &
                        wait "$!"
                        sockets=$("$6" --session-sockets "$5")
                        test -n "$sockets"
                        echo "uid=$user gid=$group pid=$$ signal=$signal proc=$proc tcp=$tcp $sockets descendants=ok"
                        """;
                var args = List.of("/usr/bin/bash", "-c", script, "ng-session-isolation",
                        Long.toString(identity.uid()), Long.toString(identity.gid()), pid,
                        Integer.toString(listener.getLocalPort()), policy.name(), probe);
                try (var command = space.startCommandAs(identity, args, Map.of("LC_ALL", "C"), policy)) {
                    var report = finish(command);
                    var result = report.outcome();
                    String output = report.output();
                    if (result.kind() == GuestExecution.Kind.ISOLATION_UNAVAILABLE
                            && policy != GuestExecution.Isolation.INHERIT) {
                        observations.add(new Observation(policy.name(), "unavailable", "errno=" + result.code()));
                    } else if (result.succeeded() && output.endsWith(" descendants=ok")) {
                        observations.add(new Observation(policy.name(), "verified", output));
                    } else {
                        throw new IOException("会话隔离验证失败 " + policy + " " + result + " " + output);
                    }
                }
            }
            peer.input().write("done\n".getBytes(StandardCharsets.UTF_8));
            if (!finish(peer).outcome().succeeded()) throw new IOException("隔离对照会话提前结束");
        }
    }

    // Each generation execs a fresh shell. Hold all three live until Android has
    // checked their parentage, then kill only the root from within that shell.
    private static final String TREE_SCRIPT = """
            set -eu
            uid=$(id -u)
            gid=$(id -g)
            test "$uid:$gid" = "$1:$2"
            kill -0 "$BASHPID"
            if (( $6 > 0 )); then kill -0 "$PPID"; fi
            read -r release < /etc/os-release
            test -n "$release"
            kill -0 "$3" 2>/dev/null && signal=yes || signal=no
            { read -r line < "/proc/$3/status"; } 2>/dev/null && proc=yes || proc=no
            { : <>"/dev/tcp/127.0.0.1/$4"; } 2>/dev/null && tcp=yes || tcp=no
            if [[ "$signal/$proc/$tcp" != "$5/$5/$5" ]]; then
                echo "depth=$6 pid=$BASHPID signal=$signal proc=$proc tcp=$tcp expected=$5"
                exit 3
            fi
            echo "node $6 $BASHPID $uid:$gid $signal/$proc/$tcp"
            if [[ "$5" = yes ]]; then exit 0; fi
            if (( $6 == 2 )); then exec /usr/bin/sleep 30; fi
            /usr/bin/bash -c "$7" ng-tree "$1" "$2" "$3" "$4" "$5" "$(($6+1))" "$7" &
            child=$!
            if (( $6 == 0 )); then
                read -r action
                test "$action" = crash
                kill -KILL "$BASHPID"
                exit 4
            fi
            wait "$child"
            """;

    private static void fixtureAcl(Path path, int id, int grant, int other) throws ErrnoException {
        ByteBuffer data = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(2);
        for (int[] entry : new int[][]{{1,7,-1}, {2,grant,id}, {4,0,-1}, {16,5,-1}, {32,other,-1}})
            data.putShort((short)entry[0]).putShort((short)entry[1]).putInt(entry[2]);
        Os.setxattr(path.toString(), "user.ng.acl.v1", data.array(), 1);
        Os.setxattr(path.toString(), "user.ng.mode.v1",
                ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0750 | other).array(), 1);
    }

    private static Observation metadataTrial(LinuxSpace space, LinuxSpace.Identity user,
                                              Path dir, String binary) throws IOException, InterruptedException {
        Path fonts = dir.resolve("fonts");
        List<Path> entries = List.of(fonts.resolve("allow"), fonts.resolve("deny"), fonts.resolve("change"));
        try {
            int uid = Math.toIntExact(user.uid()), gid = Math.toIntExact(user.gid());
            byte[] owner = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(uid).putInt(gid).array();
            Os.setxattr(dir.toString(), "user.ng.owner.v1", owner, 1);
            Files.createDirectory(fonts);
            Os.chmod(fonts.toString(), 0755);
            for (Path child : entries) {
                Files.createDirectory(child);
                Os.chmod(child.toString(), 0755);
                Path glyph = Files.write(child.resolve("glyph"), new byte[]{42});
                Os.chmod(glyph.toString(), 0644);
            }
            fixtureAcl(entries.get(0), uid, 5, 0);
            fixtureAcl(entries.get(1), uid, 0, 5);
            Os.setxattr(entries.get(2).toString(), "user.ng.owner.v1", owner, 1);
            try (var command = space.startCommandAs(user, List.of(binary, "--metadata"),
                    Map.of("LC_ALL", "C", "XDG_DATA_HOME", "/tmp/" + dir.getFileName()),
                    GuestExecution.Isolation.SCOPED_CHILDREN)) {
                var report = finish(command);
                if (!report.outcome().succeeded() || !report.output().contains("metadata=ok"))
                    throw new IOException("元数据和权限验收失败 " + report);
                return new Observation("guest_metadata", "verified", report.output().trim().replace('\n', ' '));
            }
        } catch (ErrnoException error) {
            throw new IOException("无法设置客体权限测试样本", error);
        } finally {
            for (Path child : entries) {
                Files.deleteIfExists(child.resolve("glyph"));
                Files.deleteIfExists(child);
            }
            Files.deleteIfExists(fonts);
        }
    }

    public static List<Observation> tree(LinuxSpace space) throws IOException, InterruptedException {
        var identity = ordinaryIdentity(space);
        var results = new ArrayList<Observation>();
        String hold = "set -eu; test \"$(id -u):$(id -g)\" = \"$1\"; echo $$; read -r reply; test \"$reply\" = done";
        String ids = identity.uid() + ":" + identity.gid();
        try (var listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
             var peer = space.startCommandAs(identity, List.of("/usr/bin/bash", "-c", hold, "ng-peer", ids), Map.of())) {
            String peerPid = bounded(peer, () -> new BufferedReader(
                    new InputStreamReader(peer.output(), StandardCharsets.UTF_8)).readLine());
            if (peerPid == null || !peerPid.matches("[1-9][0-9]*"))
                throw new IOException("独立对照进程未启动 " + peerPid);
            for (var policy : List.of(GuestExecution.Isolation.INHERIT, GuestExecution.Isolation.SUPERVISED_TREE,
                    GuestExecution.Isolation.INHERIT)) {
                boolean restricted = policy == GuestExecution.Isolation.SUPERVISED_TREE;
                var args = List.of("/usr/bin/bash", "-c", TREE_SCRIPT, "ng-tree",
                        Long.toString(identity.uid()), Long.toString(identity.gid()), peerPid,
                        Integer.toString(listener.getLocalPort()), restricted ? "no" : "yes", "0", TREE_SCRIPT);
                try (var command = space.startCommandAs(identity, args, Map.of("LC_ALL", "C"), policy)) {
                    if (restricted) {
                        results.add(bounded(command, () -> checkTree(command, ids)));
                    } else {
                        Report report = finish(command);
                        if (!report.outcome().succeeded() || !report.output().endsWith(" " + ids + " yes/yes/yes"))
                            throw new IOException("对照访问失败 " + report);
                        results.add(new Observation("control", "verified", "peer=" + peerPid + " " + report.output()));
                    }
                    // Drain each positive control before checking the next policy.
                    listener.setSoTimeout(restricted ? 200 : 2000);
                    try (var connection = listener.accept()) {
                        if (restricted) throw new IOException("受监督进程连接了对照 TCP 端口");
                    } catch (SocketTimeoutException timeout) {
                        if (!restricted) throw new IOException("对照进程未连入 TCP 端口", timeout);
                    }
                }
            }
            peer.input().write("done\n".getBytes(StandardCharsets.UTF_8));
            if (!finish(peer).outcome().succeeded()) throw new IOException("独立对照进程异常退出");
        }
        Path directory = Files.createTempDirectory(space.guestPath("/tmp").toPath(), "ng-tree-");
        Path probe = directory.resolve("probe");
        try {
            Files.copy(executable(space.context()).toPath(), probe);
            if (!directory.toFile().setExecutable(true, false) || !probe.toFile().setExecutable(true, false)
                    || !probe.toFile().setReadable(true, false)) throw new IOException("无法执行嵌套进程验收");
            String binary = "/tmp/" + directory.getFileName() + "/probe";
            var requests = List.of("/usr/bin/bash", "-c", "exec \"$@\"", "ng-tree", binary, "--managed-requests");
            try (var command = space.startCommandAs(identity, requests, Map.of("LC_ALL", "C"),
                    GuestExecution.Isolation.MANAGED_TREE)) {
                var report = finish(command);
                if (!report.outcome().succeeded()) throw new IOException("命名空间事务验收失败 " + report);
                var pending = new HashSet<>(List.of("unshare_files", "unshare_user", "unshare_pid", "unshare_net",
                        "clone_user", "clone_pid_net", "clone_user_pid_net"));
                for (String line : report.output().split("\\R")) {
                    String[] fields = line.split(" ", 3);
                    if (fields.length != 3 || !pending.remove(fields[0])) continue;
                    if (!(fields[1].equals("denied") || fields[1].equals("observed"))
                            || ((fields[1].equals("denied") || fields[0].equals("unshare_files"))
                                && !fields[2].contains("next_fork=ok check=0")))
                        throw new IOException("命名空间请求结果不完整 " + line);
                    results.add(new Observation("managed_" + fields[0], fields[1], fields[2]));
                }
                if (!pending.isEmpty()) throw new IOException("命名空间事务报告缺项 " + pending);
            }
            for (var policy : List.of(GuestExecution.Isolation.SUPERVISED_TREE, GuestExecution.Isolation.SCOPED_CHILDREN)) {
                boolean connected = policy == GuestExecution.Isolation.SCOPED_CHILDREN;
                var args = List.of("/usr/bin/bash", "-c", "exec \"$@\"", "ng-tree",
                        binary, connected ? "--scoped-children" : "--nested-pids",
                        Long.toString(identity.uid()), Long.toString(identity.gid()));
                try (var command = space.startCommandAs(identity, args, Map.of("LC_ALL", "C"), policy)) {
                    var report = finish(command);
                    String output = report.output();
                    if (!report.outcome().succeeded() || !output.contains("level=2 pid=1 ")
                            || output.lines().filter(line -> line.startsWith("outer_access=denied ")).count() != 2
                            || (connected && (!output.contains("parent_tcp_before=ok") ||
                                !output.contains("inherited_connect=EPERM parent_same_fd=ok") ||
                                !output.contains("parent_tcp_after=ok")))
                            || !output.contains("socketpair=ok"))
                        throw new IOException("嵌套进程验收失败 " + policy + " " + report);
                    results.add(new Observation(connected ? "scoped_children" : "nested_pids", "verified",
                            output.replace('\n', ' ')));
                }
            }
            if (space.context().getPackageName().equals("dev.asl.ng.acceptance")) {
                Files.delete(probe);
                try (var stream = space.context().getAssets().open("guest-namespace-test")) {
                    Files.copy(stream, probe);
                }
                if (!probe.toFile().setExecutable(true, false) || !probe.toFile().setReadable(true, false))
                    throw new IOException("无法执行客体标准接口验收");
                try (var command = space.startCommandAs(identity, List.of(binary), Map.of("LC_ALL", "C"),
                        GuestExecution.Isolation.SCOPED_CHILDREN)) {
                    var report = finish(command);
                    String output = report.output();
                    if (!report.outcome().succeeded() || !output.contains("clone_scope=ok") ||
                            !output.contains("unshare_scope=ok") || !output.contains("parent_after=ok") ||
                            !output.contains("namespace_fds=ok") || !output.contains("queued_rights_after_exit=ok") ||
                            !output.contains("shared_root=ok vfork_root=ok raw_paths=denied old_dirfds=denied outer_root=ok") ||
                            !output.contains("guest_caps=ok host_caps=zero regain=denied") ||
                            !output.contains("live_fd_audit=ok directory_reopen=denied") ||
                            !output.contains("kernel_fchmod=EBADF/EPERM mode_unchanged=ok") ||
                            !output.contains("sealed_pid=ok inherited_root=ok child_drop=ok sealed_clone_after_drop=denied") ||
                            !output.contains("guest_namespaces=ok"))
                        throw new IOException("客体标准接口验收失败 " + report);
                    results.add(new Observation("guest_libc", "verified", output.replace('\n', ' ')));
                }
                results.add(metadataTrial(space, identity, directory, binary));
                // Stock util-linux, followed by an exec of the distribution's own shell.
                if (space.guestPath("/usr/bin/unshare").canExecute()) {
                    var args = List.of("/usr/bin/unshare", "--user", "--map-current-user", "--pid", "--net", "--fork",
                            "/usr/bin/bash", "--noprofile", "--norc", "-c",
                            "set -eu; echo \"init=$$ uid=$EUID\"; test $$ = 1; test \"$EUID\" = \"$1\"; " +
                            "(echo \"child=$BASHPID\"; test \"$BASHPID\" = 2); echo exec_ok",
                            "unshare-check", Long.toString(identity.uid()));
                    try (var command = space.startCommandAs(identity, args, Map.of("LC_ALL", "C"),
                            GuestExecution.Isolation.SCOPED_CHILDREN)) {
                        var report = finish(command);
                        if (!report.outcome().succeeded() || !report.output().contains("exec_ok"))
                            throw new IOException("发行版 unshare 验收失败 " + report);
                        results.add(new Observation("util_linux", "verified", report.output().replace('\n', ' ')));
                    }
                }
            }
        } finally {
            Files.deleteIfExists(probe);
            Files.deleteIfExists(directory);
        }
        return List.copyOf(results);
    }

    private static Observation checkTree(GuestExecution.Command command, String ids)
            throws IOException, InterruptedException {
        var reader = new BufferedReader(new InputStreamReader(command.output(), StandardCharsets.UTF_8));
        var pids = new ArrayList<String>();
        for (int depth = 0; depth < 3; depth++) {
            String line = reader.readLine();
            if (line == null) throw new IOException("进程树输出提前结束 depth=" + depth + " " + command.await());
            if (!line.matches("node " + depth + " [1-9][0-9]* " + ids + " no/no/no"))
                throw new IOException("进程树身份或访问控制异常 depth=" + depth + " output=" + line);
            String pid = line.split(" ")[2];
            List<String> status = Files.readAllLines(Path.of("/proc", pid, "status"));
            if (depth > 0 && !status.contains("PPid:\t" + pids.get(depth - 1)))
                throw new IOException("进程树父子关系不匹配 " + line);
            if (status.stream().anyMatch(field -> field.startsWith("State:\tZ")))
                throw new IOException("受监督进程提前退出 " + pid);
            pids.add(pid);
        }
        command.input().write("crash\n".getBytes(StandardCharsets.UTF_8));
        command.input().close();
        var outcome = command.await();
        if (outcome.kind() != GuestExecution.Kind.SIGNALED || outcome.code() != android.system.OsConstants.SIGKILL)
            throw new IOException("主进程未按预期异常退出 " + outcome);
        for (String pid : pids) {
            if (!Files.notExists(Path.of("/proc", pid))) throw new IOException("进程回收失败 " + pid);
        }
        return new Observation("supervised_tree", "verified", "uid:gid=" + ids + " reaped=" + pids
                + " fork_exec=ok parent_signal=yes peer_signal=no peer_proc=no tcp=no root=SIGKILL");
    }

    private static List<Observation> collect(GuestExecution.Command command) throws IOException, InterruptedException {
        var report = finish(command);
        if (!report.outcome().succeeded()) throw new IOException("NG 隔离探针未运行完成 · " + report.outcome());
        var observations = new ArrayList<Observation>();
        var missing = new HashSet<>(List.of("kernel", "identity", "seccomp_baseline", "seccomp",
                "clone_user", "clone_pid_net", "clone_user_pid_net",
                "ns_user", "ns_mnt", "ns_pid", "ns_net", "user", "mnt", "pid", "net",
                "rootless_user", "rootless_mnt", "rootless_pid", "rootless_net", "cgroup_delegation"));
        for (String line : report.output().split("\\R")) {
            String[] fields = line.split(" ", 3);
            if (fields.length < 3 || fields[2].isBlank()) continue;
            if (fields[1].equals("interrupted") || fields[1].equals("failed"))
                throw new IOException("隔离子进程异常 " + line);
            missing.remove(fields[0]);
            observations.add(new Observation(fields[0], fields[1], fields[2]));
        }
        if (!missing.isEmpty()) throw new IOException("NG 隔离探针报告缺项 " + missing);
        return List.copyOf(observations);
    }
}
