package dev.asl.audio;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.ArrayList;
import java.util.function.Consumer;

/** Private PulseAudio playback endpoint with an optional demand-driven PCM microphone source. */
public final class PulseEndpoint implements AutoCloseable {
    private Process daemon;
    private boolean closed;
    private volatile int playbackStarts;

    public synchronized String start(Context context, File session) throws IOException {
        return start(context, session, null);
    }

    public static File microphonePipe(File session) { return new File(session, "desktop-mic.pcm"); }

    public synchronized String start(Context context, File session, Consumer<Boolean> demand) throws IOException {
        if (closed) throw new IOException("桌面会话已结束");
        File socket = new File(session, "desktop-pulse.sock");
        if (daemon != null && daemon.isAlive() && isSocket(socket)) return "unix:" + socket;
        File modules = sharedModules(context);
        Files.deleteIfExists(socket.toPath());
        File config = new File(session, "desktop-pulse.pa");
        Files.writeString(config.toPath(),
                "load-module module-native-protocol-unix auth-anonymous=1 auth-cookie-enabled=0 socket=" + socket
                + "\nload-module module-aaudio-classic-sink sink_name=ASL\nset-default-sink ASL\n"
                + (demand == null ? "" : "load-module module-pipe-source source_name=asl_microphone file="
                + microphonePipe(session) + " format=s16le rate=48000 channels=1\nset-default-source asl_microphone\n"));
        String nativeDir = context.getApplicationInfo().nativeLibraryDir;
        var command = new ProcessBuilder("/system/bin/linker64", nativeDir + "/libpulseaudio.so",
                "--disable-shm=true", "--fail=true", "-n", "--file=" + config,
                "--daemonize=false", "--use-pid-file=false", "--exit-idle-time=-1",
                "--dl-search-path=" + modules, demand == null ? "--log-level=info" : "--log-level=debug")
                .directory(session).redirectErrorStream(true);
        if (demand == null) command.redirectOutput(new File(session, "desktop-pulse.log"));
        command.environment().put("LD_LIBRARY_PATH", nativeDir + ":" + modules);
        command.environment().put("HOME", session.getPath());
        command.environment().put("TMPDIR", session.getPath());
        Process child = command.start();
        daemon = child;
        if (demand != null) new Thread(() -> monitorSource(child, demand), "ng-pulse-source").start();
        try {
            long deadline = android.os.SystemClock.elapsedRealtime() + 3000;
            while (child.isAlive() && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (ready(socket, session, demand)) return "unix:" + socket;
                Thread.sleep(20);
            }
            throw new IOException("桌面音频服务未就绪");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("等待桌面音频服务时中断", error);
        } finally {
            if (!ready(socket, session, demand)) child.destroy();
        }
    }

    private static File sharedModules(Context context) throws IOException {
        String apkRevision = Integer.toUnsignedString(context.getApplicationInfo().sourceDir.hashCode(), 16);
        var root = context.getFilesDir().toPath().resolve("audio-components");
        Files.createDirectories(root);
        var destination = root.resolve("pulse-" + apkRevision);
        var names = List.of("libprotocol-native.so", "module-native-protocol-unix.so",
                "module-aaudio-classic-sink.so", "module-pipe-source.so");
        if (!Files.isDirectory(destination)) {
            var pending = Files.createTempDirectory(root, ".pulse-pending-");
            try {
                for (String name : names) {
                    try (var asset = context.getAssets().open("asl-pulse/" + name)) {
                        Files.copy(asset, pending.resolve(name));
                    }
                    if (Files.size(pending.resolve(name)) == 0) throw new IOException("音频模块为空 · " + name);
                }
                try {
                    Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException error) {
                    if (!Files.isDirectory(destination)) throw error;
                }
            } finally {
                for (String name : names) Files.deleteIfExists(pending.resolve(name));
                Files.deleteIfExists(pending);
            }
        }
        for (String name : names) {
            if (!Files.isRegularFile(destination.resolve(name)) || Files.size(destination.resolve(name)) == 0)
                throw new IOException("音频模块缺失 · " + name);
        }
        android.util.Log.i("NGPulse", "audio component=" + destination.getFileName());
        return destination.toFile();
    }

    private static boolean ready(File socket, File session, Consumer<Boolean> demand) {
        return isSocket(socket) && (demand == null || microphonePipe(session).exists());
    }

    public int playbackStarts() { return playbackStarts; }

    private void monitorSource(Process child, Consumer<Boolean> demand) {
        try (var lines = new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream()))) {
            for (String line; (line = lines.readLine()) != null;) {
                if (line.contains("source.c: asl_microphone: state: ")) {
                    android.util.Log.i("NGPulse", line);
                    demand.accept(line.stripTrailing().endsWith(" -> RUNNING"));
                } else if (line.contains("sink.c: ASL: state: ") && line.stripTrailing().endsWith(" -> RUNNING"))
                    playbackStarts++;
                else if (line.startsWith("E:")) android.util.Log.w("NGPulse", line);
            }
        } catch (IOException error) {
            if (child.isAlive()) android.util.Log.w("NGPulse", "Microphone endpoint monitor failed", error);
        } finally {
            demand.accept(false);
        }
    }

    private static boolean isSocket(File file) {
        try {
            return android.system.OsConstants.S_ISSOCK(android.system.Os.lstat(file.getPath()).st_mode);
        } catch (android.system.ErrnoException ignored) {
            return false;
        }
    }

    @Override public synchronized void close() {
        closed = true;
        if (daemon == null) return;
        daemon.destroy();
        try {
            if (!daemon.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
                daemon.destroyForcibly();
                daemon.waitFor(1, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException interrupted) {
            daemon.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }
}
