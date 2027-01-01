package dev.asl.ng.driver.venus;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 只接受 APK 清单列出的 Linux ICD 和同批 Android 服务。版本标记绝不解释为路径。 */
public record VenusDriver(String version, String icd, String apiVersion) {
    public static final String SERVER = "libvirgl_test_server.so";
    public static final String RENDERER = "libvirgl_render_server.so";

    public static List<VenusDriver> catalog(InputStream manifest, Path libs) throws IOException {
        // 一份 APK 只装一个 ICD。拒绝混入旧版清单字段或重复定义，避免 Properties 静默覆盖。
        var props = new Properties() {
            @Override public synchronized Object put(Object key, Object value) {
                if (containsKey(key)) throw new IllegalArgumentException("重复字段 " + key);
                return super.put(key, value);
            }
        };
        try {
            props.load(manifest);
        } catch (IllegalArgumentException e) {
            throw new IOException("Venus 清单格式无效", e);
        }
        if (!props.keySet().equals(Set.of("version", "icd", "apiVersion", "sha256", "hostLibraries")))
            throw new IOException("Venus 清单字段不匹配");
        var libraries = new HashSet<String>();
        for (var name : props.getProperty("hostLibraries", "").split(",", -1)) {
            if (!name.matches("lib[A-Za-z0-9_.+-]+[.]so") || !libraries.add(name)
                    || !Files.isRegularFile(libs.resolve(name), NOFOLLOW_LINKS))
                throw new IOException("Venus 宿主组件缺失或重复 " + name);
        }
        if (!libraries.contains(SERVER) || !libraries.contains(RENDERER))
            throw new IOException("Venus 宿主清单不完整");
        String version = props.getProperty("version");
        String file = props.getProperty("icd");
        String api = props.getProperty("apiVersion");
        String digest = props.getProperty("sha256");
        if (!version.matches("[0-9]+[.][0-9]+[.][0-9]+")
                || !file.equals("libvulkan_virtio.so") || libraries.contains(file)
                || !api.matches("[0-9]+[.][0-9]+[.][0-9]+") || !digest.matches("[0-9a-f]{64}")
                || !Files.isRegularFile(libs.resolve(file), NOFOLLOW_LINKS))
            throw new IOException("Venus 客体版本清单无效 " + version);
        return List.of(new VenusDriver(version, file, api));
    }
}
