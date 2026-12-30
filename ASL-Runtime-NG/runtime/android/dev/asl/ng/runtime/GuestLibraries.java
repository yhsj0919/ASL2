package dev.asl.ng.runtime;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;

/** 发行版共享库的私有依赖。ld.so 自己读取的绝对 RUNPATH 不经过客体 open。
 * 即使无桌面或声音，依赖 libproxy、libpulse 的普通程序也必须能装载。 */
record GuestLibraries(String hostSuffix, String guestSuffix) {
    static GuestLibraries discover(LinuxSpace space) throws IOException {
        var seen = new HashSet<String>();
        var host = new StringBuilder();
        var guest = new StringBuilder();
        for (String base : List.of("/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib")) {
            // 桌面浏览器可经 GIO/打印组件间接加载 Samba。绝对 RUNPATH 下的
            // libreplace-private-samba.so 同样无法由宿主 ld.so 找到。只在客体
            // 已经安装对应私有库时追加目录，保留系统目录及已有组件的优先级。
            for (String component : List.of("pulseaudio", "libproxy", "samba")) {
                String directory = base + "/" + component;
                var path = space.guestPath(directory);
                if (component.equals("samba") && !new java.io.File(path, "libreplace-private-samba.so").isFile()) continue;
                if (!path.isDirectory() || !seen.add(path.getPath())) continue;
                if (path.getPath().contains(":")) throw new IOException("库路径不能包含冒号");
                host.append(':').append(path.getPath());
                guest.append(':').append(directory);
            }
        }
        return new GuestLibraries(host.toString(), guest.toString());
    }
}
