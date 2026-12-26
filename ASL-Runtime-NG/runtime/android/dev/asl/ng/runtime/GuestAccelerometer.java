package dev.asl.ng.runtime;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** NG transport for an authorized space's accelerometer. Each connection owns a lease. */
public final class GuestAccelerometer implements AutoCloseable {
    public static final String ENVIRONMENT = "NG_ACCEL_SOCKET";
    private final SpaceDevices devices;
    private final LinuxSpace space;
    private final String address = "ng-accel-" + UUID.randomUUID();
    private final LocalServerSocket server;
    private final Set<LocalSocket> connections = new HashSet<>();
    private volatile boolean closed;

    public GuestAccelerometer(android.content.Context context, LinuxSpace space) throws IOException {
        devices = SpaceDevices.get(context);
        this.space = space;
        server = new LocalServerSocket(address);
        new Thread(this::accept, "ng-accelerometer-listen").start();
    }

    public String address() { return address; }

    private void accept() {
        try {
            while (!closed) {
                var socket = server.accept();
                synchronized (connections) {
                    if (closed || connections.size() >= 4) {
                        closeQuietly(socket);
                        continue;
                    }
                    connections.add(socket);
                }
                new Thread(() -> stream(socket), "ng-accelerometer-client").start();
            }
        } catch (IOException error) {
            if (!closed) android.util.Log.w("NGAccel", "Accelerometer listener ended", error);
        } finally {
            close();
        }
    }

    private void stream(LocalSocket socket) {
        try (socket) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            var input = socket.getInputStream();
            var output = socket.getOutputStream();
            int request = input.read();
            if ((request != 'R' && request != 'S') || closed) return;
            try (var lease = devices.openAccelerometer(space)) {
                long previous = 0;
                do {
                    var reading = lease.reading().orElse(null);
                    if (reading == null || reading.sequence() <= previous) {
                        send(output, "WAIT");
                    } else {
                        var sample = reading.sample();
                        long skipped = reading.sequence() - previous - 1;
                        previous = reading.sequence();
                        String response = "SAMPLE " + sample.timestampNanos() + " " + sample.x() + " "
                                + sample.y() + " " + sample.z();
                        if (request == 'S') response += " " + previous + " " + skipped;
                        send(output, response);
                    }
                    request = input.read();
                } while (!closed && (request == 'R' || request == 'S'));
            } catch (NgFailure failure) {
                send(output, "ERR " + failure.code().name());
            }
        } catch (IOException disconnect) {
            // The guest can close its socket without an explicit unsubscribe.
        } finally {
            synchronized (connections) { connections.remove(socket); }
        }
    }

    private static void send(java.io.OutputStream output, String line) throws IOException {
        output.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
    }

    private static void closeQuietly(Closeable socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        synchronized (connections) {
            if (closed) return;
            closed = true;
            try { Os.shutdown(server.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) {}
            try { server.close(); } catch (IOException ignored) {}
            for (var socket : connections) closeQuietly(socket);
        }
    }
}
