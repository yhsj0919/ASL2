package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/** Detect self-contained Qt installations without executing their launchers. */
final class PrivateQt {
    private final String libraryDir;
    private PrivateQt(String libraryDir) { this.libraryDir = libraryDir; }

    private static final Pattern PREFIX = Pattern.compile(
            "(?m)^[ \\t]*(?:export[ \\t]+)?([a-zA-Z_]\\w*)=[\"']?(/(?:opt|usr/local)/[\\w.+/-]+)[\"']?[ \\t]*$");
    private static final Pattern CHILD = Pattern.compile(
            "\\$(?:\\{(\\w+)\\}|(\\w+))/([\\w.+-]+)/");

    // Desktop entries often point at /usr/bin wrappers. Recognise only a literal
    // install prefix and a matching executable. Never evaluate shell expressions
    // or walk all of /opt during application discovery.
    static PrivateQt detect(GuestFiles.Regular program) {
        try {
            String path = program.resolvedPath();
            int slash = path.lastIndexOf('/');
            if (path.startsWith("/opt/") || path.startsWith("/usr/local/")) {
                var direct = at(program.space(), path.substring(0, slash));
                if (direct != null) return direct;
            }
            byte[] head = program.readPrefix(4096);
            if (head.length < 2 || head[0] != '#' || head[1] != '!') return null;
            String script = new String(head, StandardCharsets.UTF_8);
            var prefix = PREFIX.matcher(script);
            for (int i = 0; i < 4 && prefix.find(); ++i) {
                String base = prefix.group(2);
                if (base.contains("/../") || base.endsWith("/..")) continue;
                var dirs = new java.util.LinkedHashSet<String>();
                var child = CHILD.matcher(script);
                while (dirs.size() < 4 && child.find()) {
                    if (!prefix.group(1).equals(child.group(1) == null ? child.group(2) : child.group(1))) continue;
                    if (!child.group(3).equals("..")) dirs.add(base + "/" + child.group(3));
                }
                dirs.add(base);
                for (String dir : dirs) {
                    var binary = GuestFiles.lookup(program.space(), dir + path.substring(slash), true);
                    if (binary == null || !binary.canExecute()) continue;
                    var bundle = at(program.space(), dir);
                    if (bundle != null) return bundle;
                }
            }
        } catch (IOException ignored) {
            // An unreadable or changing launcher must not hide the desktop entry.
        }
        return null;
    }

    private static PrivateQt at(LinuxSpace space, String dir) throws IOException {
        for (String base : List.of(dir + "/qt", dir)) {
            String plugins = base + "/plugins/platforms/";
            if (GuestFiles.lookup(space, plugins + "libqxcb.so", true) == null) continue;
            for (String suffix : List.of("", "-generic", "-egl", "-xcomposite-egl", "-xcomposite-glx")) {
                if (GuestFiles.lookup(space, plugins + "libqwayland" + suffix + ".so", true) != null)
                    return null;
            }
            return new PrivateQt(base + "/lib/");
        }
        return null;
    }

    // An old private FreeType can shadow the guest SONAME when Qt loads xcb.
    // Only substitute the guest library for this client when its fontconfig
    // imports a symbol missing from the bundle and the guest really exports it.
    String systemFreeType(LinuxSpace space) {
        try {
            String ft = "libfreetype.so.6", fc = "libfontconfig.so.1";
            if (GuestFiles.lookup(space, libraryDir + fc, true) != null) return null;
            var bundled = GuestFiles.lookup(space, libraryDir + ft, true);
            if (bundled == null || symbol(bundled) != Symbol.ABSENT) return null;
            for (String dir : List.of("/usr/lib/aarch64-linux-gnu/", "/usr/lib64/", "/usr/lib/")) {
                if (symbol(GuestFiles.lookup(space, dir + fc, true)) == Symbol.IMPORT
                        && symbol(GuestFiles.lookup(space, dir + ft, true)) == Symbol.EXPORT)
                    return dir + ft;
            }
        } catch (IOException ignored) { /* Unknown ABI or incomplete update: keep the normal loader order. */ }
        return null;
    }

    private enum Symbol { UNKNOWN, ABSENT, IMPORT, EXPORT }
    // ELF64 little-endian AArch64. Check .dynsym and its linked string table,
    // not incidental text in debug sections. Every offset comes from the guest.
    private static Symbol symbol(GuestFiles.Regular file) throws IOException {
        if (file == null) return Symbol.UNKNOWN;
        var b = ByteBuffer.wrap(file.readFully(1024 * 1024)).order(ByteOrder.LITTLE_ENDIAN);
        if (b.limit() < 64 || b.getInt(0) != 0x464c457f || b.get(4) != 2 || b.get(5) != 1
                || b.getShort(18) != 183 || b.getShort(58) != 64) return Symbol.UNKNOWN;
        long offset = b.getLong(40);
        int count = Short.toUnsignedInt(b.getShort(60));
        if (offset < 64 || offset > b.limit() - count * 64) return Symbol.UNKNOWN;
        for (int i = 0; i < count; ++i) {
            int section = (int) offset + i * 64;
            if (b.getInt(section + 4) != 11 || b.getLong(section + 56) != 24) continue;
            int link = b.getInt(section + 40);
            if (link < 0 || link >= count) return Symbol.UNKNOWN;
            int strings = (int) offset + link * 64;
            if (b.getInt(strings + 4) != 3) return Symbol.UNKNOWN;
            long names = b.getLong(strings + 24), length = b.getLong(strings + 32);
            long start = b.getLong(section + 24), size = b.getLong(section + 32);
            if (length <= 0 || names < 0 || names > b.limit() - length || size <= 0
                    || start < 0 || start > b.limit() - size || size % 24 != 0) return Symbol.UNKNOWN;
            byte[] key = "FT_Done_MM_Var\0".getBytes(StandardCharsets.US_ASCII);
            entries: for (int p = (int) start; p < start + size; p += 24) {
                int index = b.getInt(p);
                if (index < 0 || index > length - key.length) continue;
                for (int k = 0; k < key.length; ++k)
                    if (b.get((int) names + index + k) != key[k]) continue entries;
                if (b.getShort(p + 6) == 0) return Symbol.IMPORT;
                int binding = (b.get(p + 4) & 255) >> 4;
                if ((binding == 1 || binding == 2) && (b.get(p + 5) & 3) == 0) return Symbol.EXPORT;
            }
            return Symbol.ABSENT;
        }
        return Symbol.UNKNOWN;
    }
}
