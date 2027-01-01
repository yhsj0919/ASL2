package dev.asl.ng.driver.venus;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 一个图形进程树使用一条私有 vtest 通道。即便桌面与其受监督子程序共用
 * Wayland 目录，也不能复用或删除对方的监听地址。客体只拿到已授权目录的别名。 */
public final class VenusSession implements Closeable {
    private static final String TAG = "NGVenus";
    private final Path endpoint;
    private final Process host;
    private boolean closed;

    private VenusSession(Path endpoint, Process host) {
        this.endpoint = endpoint;
        this.host = host;
    }

    public static VenusSession open(String libs, File display, String guestDisplay, Map<String,String> env,
                                    VenusDriver driver, boolean x11, boolean trace) throws IOException {
        String name = "v-" + UUID.randomUUID().toString().substring(0, 12);
        Path endpoint = display.toPath().resolve(name);
        if (endpoint.toString().getBytes(StandardCharsets.UTF_8).length >= 108)
            throw new IOException("Venus 会话套接字路径过长");
        var builder = new ProcessBuilder(libs + "/" + VenusDriver.SERVER, "--venus", "--no-virgl",
                "--socket-path", endpoint.toString()).directory(display).redirectErrorStream(true);
        // 仅传宿主自身的环境。不能将用户空间的 LD_PRELOAD、ICD 或其他搜索路径带入安卓服务。
        builder.environment().put("LD_LIBRARY_PATH", libs);
        builder.environment().put("RENDER_SERVER_EXEC_PATH", libs + "/" + VenusDriver.RENDERER);
        builder.environment().put("TMPDIR", display.getPath());
        if (!trace) builder.redirectOutput(new File("/dev/null"));
        var service = new VenusSession(endpoint, builder.start());
        try {
            if (trace) service.diagnostics();
            service.awaitReady();
            env.put("VN_DEBUG", "vtest");
            env.put("VTEST_SOCKET_NAME", guestDisplay + "/" + name);
            if (x11) env.putIfAbsent("LIBGL_KOPPER_DRI2", "1");
            if (trace) Log.i(TAG, "ready version=" + driver.version() + " icd=" + driver.icd() + " endpoint=" + name);
            return service;
        } catch (IOException | RuntimeException e) {
            try { service.close(); } catch (IOException failure) { e.addSuppressed(failure); }
            throw e;
        }
    }

    private void diagnostics() {
        Thread reader = new Thread(() -> {
            try (var stream = host.getInputStream()) {
                byte[] bytes = new byte[1024];
                int n, remaining = 24;
                while ((n = stream.read(bytes)) != -1) {
                    if (remaining-- > 0) Log.i(TAG, new String(bytes, 0, n, StandardCharsets.UTF_8).trim());
                }
            } catch (IOException ignored) { /* 服务已退出 */ }
        }, "ng-venus-log");
        reader.setDaemon(true);
        reader.start();
    }

    private void awaitReady() throws IOException {
        // 不用探测连接，vtest 收到连接就会派生一个真实渲染进程。
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (host.isAlive()) {
            try {
                if (!OsConstants.S_ISSOCK(Os.lstat(endpoint.toString()).st_mode))
                    throw new IOException("Venus 端点类型错误");
                return;
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.ENOENT) throw new IOException(e);
            }
            if (System.nanoTime() >= until) throw new IOException("Venus 服务未就绪");
            try { Thread.sleep(8); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
        }
        throw new IOException("Venus 服务启动退出 " + host.exitValue());
    }

    @Override public synchronized void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            host.destroy();
            if (!host.waitFor(350, TimeUnit.MILLISECONDS)) host.destroyForcibly();
        } catch (InterruptedException e) {
            host.destroyForcibly();
            Thread.currentThread().interrupt();
        } finally {
            Files.deleteIfExists(endpoint);
        }
    }
}
