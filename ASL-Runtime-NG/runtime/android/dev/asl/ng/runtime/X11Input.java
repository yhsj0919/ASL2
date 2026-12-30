package dev.asl.ng.runtime;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Private connection to the guest IBus engine for one XWayland session. */
public final class X11Input implements AutoCloseable {
    public final String socketName = "ng-ibus-" + UUID.randomUUID();
    private final LocalServerSocket server;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile LocalSocket socket;
    private volatile boolean closed;
    private int pendingHit;
    private Consumer<String> hitResult;

    public X11Input(Consumer<Boolean> focus, Consumer<String> clipboard) throws IOException {
        server = new LocalServerSocket(socketName);
        new Thread(() -> readMessages(focus, clipboard), "ng-ibus-focus").start();
    }

    private void readMessages(Consumer<Boolean> focus, Consumer<String> clipboard) {
        try (LocalSocket client = server.accept()) {
            if (client.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket = client;
            if (closed) return;
            var input = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            for (String line; (line = input.readLine()) != null;) {
                if (line.equals("focus") || line.equals("blur") || line.equals("native-focus")) {
                    boolean active = !line.equals("blur");
                    main.post(() -> { if (!closed) focus.accept(active); });
                } else if (line.startsWith("hit ")) {
                    String[] fields = line.split(" ", 3);
                    if (fields.length != 3) continue;
                    int serial;
                    try { serial = Integer.parseInt(fields[1]); }
                    catch (NumberFormatException malformed) { continue; }
                    main.post(() -> {
                        if (closed || serial != pendingHit || hitResult == null) return;
                        var result = hitResult;
                        hitResult = null;
                        result.accept(fields[2]);
                    });
                } else if (line.startsWith("clipboard ") && line.length() <= 393226) {
                    String text = new String(java.util.HexFormat.of().parseHex(line.substring(10)),
                            StandardCharsets.UTF_8);
                    main.post(() -> { if (!closed) clipboard.accept(text); });
                }
            }
        } catch (IOException error) {
            if (!closed) Log.w("NGInput", "IBus bridge disconnected", error);
        } finally {
            socket = null;
            main.post(() -> { if (!closed) focus.accept(false); });
        }
    }

    public boolean sendClipboard(String text) { return send("clipboard", text); }

    // XIM 的焦点属于整个窗口。客体侧另行查询这次点按是否落在编辑区。
    public void hit(int serial, float x, float y, Consumer<String> result) {
        // 重绘后的光标可能稍晚到达，主副窗都只重试一次，过期结果交给宿主丢弃。
        queryHit(serial, x, y, first -> {
            if (!"unknown".equals(first)) result.accept(first);
            else main.postDelayed(() -> {
                if (!closed && serial == pendingHit) queryHit(serial, x, y, result);
            }, 120);
        });
    }

    private void queryHit(int serial, float x, float y, Consumer<String> result) {
        pendingHit = serial;
        hitResult = result;
        if (!write("hit " + serial + " " + x + " " + y + "\n")) {
            hitResult = null;
            result.accept("unknown");
        }
    }

    public void send(String text, boolean preedit) { send(preedit ? "preedit" : "commit", text); }

    private boolean send(String action, String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > 65536) return false;
        var line = new StringBuilder(action).append(' ');
        for (byte value : utf8) {
            line.append(Character.forDigit((value & 255) >> 4, 16));
            line.append(Character.forDigit(value & 15, 16));
        }
        return write(line.append('\n').toString());
    }

    private boolean write(String line) {
        LocalSocket target = socket;
        if (closed || target == null) return false;
        writer.execute(() -> {
            try { target.getOutputStream().write(line.getBytes(StandardCharsets.US_ASCII)); }
            catch (IOException error) { if (!closed) Log.w("NGInput", "IBus write failed", error); }
        });
        return true;
    }

    @Override public void close() {
        closed = true;
        hitResult = null;
        writer.shutdownNow();
        try { Os.shutdown(server.getFileDescriptor(), OsConstants.SHUT_RDWR); }
        catch (android.system.ErrnoException ignored) {}
        try { server.close(); }
        catch (IOException ignored) {}
        try { if (socket != null) socket.close(); }
        catch (IOException ignored) {}
    }
}
