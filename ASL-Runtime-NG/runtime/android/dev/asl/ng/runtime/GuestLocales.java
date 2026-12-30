package dev.asl.ng.runtime;

import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.StructStat;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** NG 只读取客体语言选择和数据，是否生成新语言由安装方决定。 */
public final class GuestLocales {
    private GuestLocales() {}
    private static final Pattern LANG = Pattern.compile(
            "^\\s*(?:export\\s+)?LANG\\s*=\\s*([\"']?)([a-zA-Z0-9_.@-]{1,63})\\1\\s*(?:#.*)?$");

    static final String FALLBACK = ".ng-default-locale";
    static boolean valid(String locale) {
        return locale != null && locale.matches("[a-zA-Z][a-zA-Z0-9_.@-]{0,62}");
    }

    // 初始化方选择语言，NG 只处理 UTF-8 地区数据的检测和生成。
    // 仅接受语言和国家二元组，模板中不能传入路径或任意 shell 参数。
    public static String probe(String id) {
        if (!id.matches("[a-z]{2,3}_[A-Z]{2}")) throw new IllegalArgumentException("无效的语言代码");
        return """
            ng_has_locale() {
                [ "$(LC_ALL=@ID@.UTF-8 locale charmap 2>/dev/null)" = UTF-8 ] &&
                [ "$(LC_ALL=@ID@.UTF-8 locale country_ab2 2>/dev/null)" = @COUNTRY@ ]
            }
            """.replace("@ID@", id).replace("@COUNTRY@", id.substring(id.indexOf('_') + 1));
    }

    public static String generate(String id) {
        // localedef 内部会绕过客体路径转换。将源和临时输出绑定到已打开的目录，
        // 只增加缺失的目录型条目，发行版的归档、已有条目与配置文件不动。
        return probe(id) + """
            export LC_ALL=C
            umask 022
            if ! ng_has_locale; then
                if [ ! -r /usr/share/i18n/locales/@ID@ ] || ! command -v localedef >/dev/null; then
                    echo "当前系统缺少 @ID@ 的可用语言包或本地生成所需的源文件" >&2
                    exit 1
                fi
                # 私有临时目录和输出目录同卷。仅发布完整结果，不写系统语言归档。
                dir=/usr/lib/locale
                mkdir -p "$dir"
                pending=$(mktemp -d "$dir/.asl-locale-XXXXXX")
                trap 'rm -rf -- "$pending"' EXIT
                exec 9<"$pending"
                exec 8</usr/share/i18n
                mkdir "$pending/@ID@.utf8"
                I18NPATH=/proc/self/fd/8/. localedef --no-archive -i @ID@ -f UTF-8 /proc/self/fd/9/@ID@.utf8
                exec 8<&-
                exec 9<&-
                test -s "$pending/@ID@.utf8/LC_CTYPE"
                test -s "$pending/@ID@.utf8/LC_ADDRESS"
                # 不覆盖管理员已有的非空条目，异常中断只会留下未发布的临时目录。
                mv -nT "$pending/@ID@.utf8" "$dir/@ID@.utf8"
                rmdir "$pending"
                trap - EXIT
                ng_has_locale || { echo "语言数据加载失败"; exit 1; }
                echo "已生成 @ID@.UTF-8"
            else
                echo "复用已有 @ID@.UTF-8"
            fi
            """.replace("@ID@", id);
    }

    static String configured(LinuxSpace space) {
        // 配置也可能是托管 inode。只接受字面量，不执行 shell。
        for (String name : List.of("/etc/default/locale", "/etc/locale.conf", "/etc/env.d/02locale")) {
            try {
                var file = GuestFiles.lookup(space, name, true);
                if (file == null) continue;
                for (String line : file.readLines(4096)) {
                    var match = LANG.matcher(line);
                    if (match.matches()) {
                        String lang = match.group(2);
                        if (!lang.matches("(?i)C([.]utf-?8)?|POSIX")) return lang;
                        return fallback(space, lang);
                    }
                }
            } catch (IOException ignored) { /* 继续检查其他原生配置。 */ }
        }
        return fallback(space, "C.UTF-8");
    }

    private static String fallback(LinuxSpace space, String original) {
        try {
            var file = GuestFiles.lookup(space, "/" + FALLBACK, false);
            if (file != null) {
                var values = file.readLines(64);
                if (values.size() == 1 && valid(values.get(0))) return values.get(0);
            }
        } catch (IOException ignored) { /* 老空间没有此项。 */ }
        return original;
    }

    static Path cache(LinuxSpace space) {
        return space.context().getCacheDir().toPath().resolve("ng-locale-v1-" + space.guestRoot().getName());
    }

    private static String stamp(StructStat st) {
        return st.st_dev + "-" + st.st_ino + "-" + st.st_size + "-" + st.st_mtim.tv_sec + "-"
                + st.st_mtim.tv_nsec + "-" + st.st_ctim.tv_sec + "-" + st.st_ctim.tv_nsec;
    }

    private record Part(String name, int index, String stamp, long size) {}

    private static String source(String relative) { return "/usr/lib/locale/" + relative; }

    private static List<Part> parts(LinuxSpace space) throws IOException {
        var result = new java.util.ArrayList<Part>();
        var archive = GuestFiles.readPublic(space, source("locale-archive"), (file, fd, size) ->
                size == 0 ? null : new Part("locale-archive", -1, stamp(Os.fstat(fd.getFileDescriptor())), size));
        if (archive != null) result.add(archive);
        // RPM 等安装器可能先建不可读的临时 inode 再逐项调整权限。
        // 此时即使请求原生硬链接，也会留下由 NG 管理的引用。只为这些引用
        // 建立目录视图。常规目录和用户自备的 LOCPATH 仍由 libc 自己读取。
        long bytes = 0;
        for (String name : GuestFiles.publicDirectories(space, "usr", "lib", "locale")) {
            if (!GlibcLocaleArchive.isLocale(name)) continue;
            for (int i = 0; i < GlibcLocaleArchive.categoryCount(); i++) {
                String category = GlibcLocaleArchive.category(i);
                if (category == null) continue;
                String relative = name + "/" + category;
                // 快速排除普通文件，不能把预检结果作为读取授权。
                if (!Files.isSymbolicLink(space.guestRoot().toPath().resolve("usr/lib/locale").resolve(relative))) continue;
                final int index = i;
                var part = GuestFiles.readPublic(space, source(relative), (file, fd, size) ->
                        file.managed() ? new Part(relative, index, stamp(Os.fstat(fd.getFileDescriptor())), size) : null);
                if (part == null) continue;
                if (part.size < 12 || part.size > 64L << 20 || (bytes += part.size) > 512L << 20)
                    throw new IOException("托管语言数据大小无效");
                result.add(part);
            }
        }
        return result;
    }

    private static String cacheKey(List<Part> parts) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            for (var part : parts)
                digest.update((part.name + ":" + part.stamp + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void publish(LinuxSpace space, List<Part> parts, Path ready) throws IOException {
        Files.createDirectories(ready.getParent());
        Path pending = Files.createTempDirectory(ready.getParent(), ".extract-");
        try {
            for (var part : parts) {
                var valid = GuestFiles.readPublic(space, source(part.name), (file, fd, size) -> {
                    if (!part.stamp.equals(stamp(Os.fstat(fd.getFileDescriptor())))) return false;
                    try (var input = new ParcelFileDescriptor.AutoCloseInputStream(
                            ParcelFileDescriptor.dup(fd.getFileDescriptor()))) {
                        if (part.index < 0) GlibcLocaleArchive.extract(input.getChannel(), pending);
                        else GlibcLocaleArchive.copyCategory(input.getChannel(), part.index, pending.resolve(part.name));
                    }
                    return part.stamp.equals(stamp(Os.fstat(fd.getFileDescriptor())));
                });
                if (!Boolean.TRUE.equals(valid)) throw new IOException("语言数据已更换");
            }
            try {
                Files.move(pending, ready, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException race) {
                if (!Files.isDirectory(ready, LinkOption.NOFOLLOW_LINKS)) throw race;
            }
        } finally {
            LinuxSpace.removeTree(pending);
        }
    }

    static void attach(LinuxSpace space, Map<String, String> env) {
        env.remove("DDNATV_LOCALE_CACHE");
        if (MuslBridge.required(space.guestRoot().toPath())) return;
        try {
            var inputs = parts(space);
            if (inputs.isEmpty()) return;
            Path ready = cache(space).resolve(cacheKey(inputs));
            if (!Files.isDirectory(ready, LinkOption.NOFOLLOW_LINKS)) publish(space, inputs, ready);
            env.put("DDNATV_LOCALE_CACHE", ready.toString());
        } catch (IOException | java.nio.file.DirectoryIteratorException error) {
            android.util.Log.w("NGLocale", "无法读取语言数据，继续使用客体语言目录", error);
        }
    }
}
