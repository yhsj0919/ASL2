package dev.asl.ng.runtime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

/** Resolve a published immutable component directory once for each launch. */
public final class SharedComponents {
    private SharedComponents() {}

    public static Path root(Context context) {
        return context.getFilesDir().toPath().resolve("drivers");
    }

    public static boolean validVersion(String value) {
        return value != null && value.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}");
    }

    public static List<String> selection(Context context, String component) throws IOException {
        if (!validVersion(component)) throw new IOException("组件名称无效");
        Path marker = root(context).resolve(component + ".selection");
        if (!Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) || Files.size(marker) > 196)
            throw new IOException("组件版本记录无效");
        List<String> versions = Files.readAllLines(marker);
        if (versions.isEmpty() || versions.size() > 2 || versions.stream().anyMatch(v -> !validVersion(v)))
            throw new IOException("组件版本记录无效");
        return List.copyOf(versions);
    }

    public static File resolve(Context context, String component, String legacy, List<String> members) throws IOException {
        var versions = selection(context, component);
        Path parent = root(context);
        for (String version : versions.isEmpty() ? List.of(legacy) : versions) {
            Path directory = parent.resolve(version);
            if (isComplete(directory, members)) return directory.toFile();
        }
        throw new IOException("共享组件不可用 · " + component);
    }

    public static boolean isComplete(Path directory, List<String> members) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        for (String member : members) {
            Path entry = directory.resolve(member).normalize();
            try {
                if (!entry.startsWith(directory) || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(entry) == 0 || !entry.toRealPath().startsWith(directory.toRealPath())) return false;
            } catch (IOException failure) {
                return false;
            }
        }
        return true;
    }
}
