package dev.asl.ng.runtime;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** NativeGuest launch, result and process-tree cleanup shared by PTY and pipe clients. */
public final class GuestExecution {
    public enum Kind { START_FAILED, EXITED, SIGNALED, STOPPED, REAP_FAILED, INTERRUPTED, ISOLATION_UNAVAILABLE }
    /** A requested policy must be established before starting the guest. */
    public enum Isolation {
        INHERIT,
        /** Require LOCAL_SCOPE plus new Linux user, PID, network and mount namespaces. */
        PRIVATE_NAMESPACES,
        /** Offline pipe command. Keep host PID numbers and allow only private Unix socket pairs. */
        LOCAL_SCOPE,
        /** Supervised command tree with offline, inherited kernel restrictions. */
        SUPERVISED_TREE,
        /** Pipe command with a connected parent. NG child domains start offline. */
        SCOPED_CHILDREN,
        /** Supervise the application's process lifetime with ordinary device and network access. */
        MANAGED_TREE
    }
    public record Outcome(Kind kind, int code) {
        public boolean succeeded() { return kind == Kind.EXITED && code == 0; }
    }

    public static final class Command implements AutoCloseable {
        private final Process process;
        private final FutureTask<Outcome> outcome;
        private boolean stopping;

        private Command(Process process, GuestExecution execution, AutoCloseable resources) {
            this.process = process;
            outcome = new FutureTask<>(() -> {
                try {
                    return execution.finish(process.waitFor());
                } finally {
                    if (resources != null) {
                        try { resources.close(); }
                        catch (Exception error) { android.util.Log.w("NGGuest", "Could not release command resources", error); }
                    }
                }
            });
            new Thread(outcome, "ng-command-reaper").start();
        }

        public boolean isAlive() { return process.isAlive(); }
        public InputStream output() { return process.getInputStream(); }
        public OutputStream input() { return process.getOutputStream(); }

        public Outcome await() throws InterruptedException {
            try {
                return outcome.get();
            } catch (ExecutionException failure) {
                throw new IllegalStateException("无法读取 NG 进程结果", failure.getCause());
            }
        }

        public synchronized void stop() {
            if (stopping || !process.isAlive()) return;
            stopping = true;
            process.destroy();
        }

        @Override public void close() { stop(); }
    }

    private final LinuxSpace.Launch launch;
    private final Path report;
    private boolean stopRequested;

    private GuestExecution(LinuxSpace.Launch launch, Path report) {
        this.launch = launch;
        this.report = report;
    }

    public static GuestExecution prepare(Context context, LinuxSpace.Launch guest) throws IOException {
        return prepare(context, guest, Isolation.INHERIT);
    }

    private static GuestExecution prepare(Context context, LinuxSpace.Launch guest, Isolation isolation)
            throws IOException {
        File supervisor = new File(context.getApplicationInfo().nativeLibraryDir, "libngsession.so");
        if (!supervisor.canExecute()) throw new IOException("找不到 NG 会话启动器");
        if (!new File(guest.cwd()).isDirectory()) throw new IOException("客体工作目录不可用");
        Path report = Files.createTempFile(context.getCacheDir().toPath(), "ng-session-", ".result");
        var arguments = new ArrayList<>(List.of(supervisor.getPath(), report.toString()));
        switch (isolation) {
            case PRIVATE_NAMESPACES -> arguments.add("--private-namespaces");
            case LOCAL_SCOPE -> arguments.add("--local-scope");
            case SUPERVISED_TREE -> arguments.add("--supervised-tree");
            case SCOPED_CHILDREN -> arguments.add("--scoped-children");
            case MANAGED_TREE -> arguments.add("--managed-tree");
            case INHERIT -> { }
        }
        arguments.addAll(List.of(guest.arguments()));
        String[] environment = guest.environment().clone();
        for (int i = 0; i < environment.length; i++) {
            if (environment[i].startsWith("LD_PRELOAD=") || environment[i].startsWith("LD_LIBRARY_PATH="))
                environment[i] = "NG_SESSION_" + environment[i];
        }
        return new GuestExecution(new LinuxSpace.Launch(supervisor.getPath(), guest.cwd(),
                arguments.toArray(String[]::new), environment), report);
    }

    public LinuxSpace.Launch launch() { return launch; }

    public static Command start(Context context, LinuxSpace.Launch guest) throws IOException {
        var builder = new ProcessBuilder(guest.arguments()).directory(new File(guest.cwd())).redirectErrorStream(true);
        var environment = builder.environment();
        environment.clear();
        for (String entry : guest.environment()) {
            int split = entry.indexOf('=');
            environment.put(entry.substring(0, split), entry.substring(split + 1));
        }
        return start(context, builder);
    }

    // The caller builds the guest environment. Only the executable and loader variables
    // are changed for the supervisor; the pipe and redirection settings stay with the request.
    static Command start(Context context, ProcessBuilder builder) throws IOException {
        return start(context, builder, null);
    }

    static Command start(Context context, ProcessBuilder builder, AutoCloseable resources) throws IOException {
        return start(context, builder, resources, Isolation.INHERIT);
    }

    static Command start(Context context, ProcessBuilder builder, AutoCloseable resources, Isolation isolation)
            throws IOException {
        String[] args = builder.command().toArray(String[]::new);
        File cwd = builder.directory();
        String[] env = builder.environment().entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue()).toArray(String[]::new);
        var execution = prepare(context, new LinuxSpace.Launch(args[0],
                cwd == null ? "." : cwd.getPath(), args, env), isolation);
        builder.command(execution.launch().arguments());
        var supervisorEnv = builder.environment();
        supervisorEnv.clear();
        for (String entry : execution.launch().environment()) {
            int split = entry.indexOf('=');
            supervisorEnv.put(entry.substring(0, split), entry.substring(split + 1));
        }
        try {
            return new Command(builder.start(), execution, resources);
        } catch (IOException | RuntimeException failure) {
            execution.discard();
            throw failure;
        }
    }

    public void stop(int pid) throws ErrnoException {
        if (stopRequested || pid <= 0) return;
        try {
            Os.kill(pid, OsConstants.SIGTERM);
        } catch (ErrnoException error) {
            if (error.errno != OsConstants.ESRCH) throw error;
        }
        stopRequested = true;
    }

    public Outcome finish(int terminalStatus) {
        try {
            String[] fields = Files.readString(report).strip().split(" ", 2);
            if (fields.length == 2) return new Outcome(Kind.valueOf(fields[0]), Integer.parseInt(fields[1]));
        } catch (IOException | IllegalArgumentException ignored) {
            // No complete report is possible if the supervisor was itself interrupted.
        } finally {
            discard();
        }
        return new Outcome(Kind.INTERRUPTED, terminalStatus);
    }

    public void discard() {
        try {
            Files.deleteIfExists(report);
        } catch (IOException ignored) {}
    }
}
