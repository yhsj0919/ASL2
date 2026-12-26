package dev.asl.ng.runtime;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.util.Log;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;

/** Synchronizes the guest resolver with the current Android default network. */
final class GuestNetwork {
    private static GuestNetwork instance;
    private final ConnectivityManager manager;
    private final Set<Path> roots = new HashSet<>();

    private GuestNetwork(ConnectivityManager manager) {
        this.manager = manager;
        manager.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                refresh();
            }
        });
    }

    static synchronized void track(Context context, Path root) {
        try {
            if (instance == null) {
                var manager = context.getSystemService(ConnectivityManager.class);
                if (manager == null) return;
                instance = new GuestNetwork(manager);
            }
            instance.add(root);
        } catch (SecurityException error) {
            Log.w("NGNetwork", "Default network unavailable", error);
        }
    }

    private synchronized void add(Path root) {
        if (roots.add(root)) sync(root, manager.getActiveNetwork());
    }

    private synchronized void refresh() {
        var network = manager.getActiveNetwork();
        if (network == null) return;
        roots.removeIf(root -> !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS));
        for (var root : roots) sync(root, network);
    }

    private void sync(Path root, Network network) {
        if (network == null) return;
        var properties = manager.getLinkProperties(network);
        if (properties == null) return;
        var servers = properties.getDnsServers().stream().map(InetAddress::getHostAddress)
                .distinct().limit(3).toList();
        if (servers.isEmpty()) return;
        Path etc = root.resolve("etc");
        if (!Files.isDirectory(etc, LinkOption.NOFOLLOW_LINKS)) return;
        Path resolver = etc.resolve("resolv.conf");
        try {
            String old = Files.isRegularFile(resolver, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readString(resolver) : "";
            var updated = new StringBuilder();
            for (String address : servers) updated.append("nameserver ").append(address).append('\n');
            old.lines().filter(line -> !line.stripLeading().matches("nameserver(?:\\s.*)?"))
                    .forEach(line -> updated.append(line).append('\n'));
            String contents = updated.toString();
            if (old.equals(contents)) return;
            Path pending = Files.createTempFile(etc, ".ng-resolv-", ".tmp");
            try {
                Files.writeString(pending, contents);
                android.system.Os.chmod(pending.toString(), 0644);
                Files.move(pending, resolver, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                Log.i("NGNetwork", root.getFileName() + " resolver updated for " + network);
            } finally {
                Files.deleteIfExists(pending);
            }
        } catch (IOException | android.system.ErrnoException error) {
            Log.w("NGNetwork", "Could not synchronize " + root.getFileName(), error);
        }
    }
}
