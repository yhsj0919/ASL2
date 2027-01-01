import dev.asl.ng.driver.venus.VenusDriver;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** JDK 17+。在 venus 目录用 javac -encoding UTF-8 -d <临时目录> android/dev/asl/ng/driver/venus/VenusDriver.java
 * tests/VenusDriverTest.java 编译，再运行 java -cp <临时目录> VenusDriverTest。 */
public final class VenusDriverTest {
    private static final String CURRENT = "libvulkan_virtio.so";
    private static final String API = "1.4.363";
    private static final String MANIFEST = """
            hostLibraries=%s,%s
            version=26.3.2
            icd=%s
            apiVersion=%s
            sha256=%s
            """.formatted(VenusDriver.SERVER, VenusDriver.RENDERER, CURRENT, API, "a".repeat(64));

    private static List<VenusDriver> read(Path libs, String manifest) throws IOException {
        return VenusDriver.catalog(new ByteArrayInputStream(manifest.getBytes(StandardCharsets.US_ASCII)), libs);
    }

    private static void reject(Path libs, String test, String manifest) throws IOException {
        try {
            read(libs, manifest);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("错误接受清单 " + test);
    }

    public static void main(String[] args) throws IOException {
        // 此处只验证清单解析。真实 ELF 文件的摘要由打包检查验证。
        Path libs = Files.createTempDirectory("venus-catalog-");
        var names = List.of(VenusDriver.SERVER, VenusDriver.RENDERER, CURRENT, "libvulkan_virtio_other.so");
        try {
            for (var name : names) Files.createFile(libs.resolve(name));
            if (!read(libs, MANIFEST).equals(List.of(new VenusDriver("26.3.2", CURRENT, API))))
                throw new AssertionError("版本或 ICD 绑定错误");
            reject(libs, "多个版本", MANIFEST.replace("26.3.2", "26.3.2,26.3.1"));
            reject(libs, "重复版本字段", MANIFEST + "version=26.3.1");
            reject(libs, "额外清单字段", MANIFEST + "versions=26.3.1");
            reject(libs, "错误的 ICD 文件名", MANIFEST.replace(CURRENT, "libvulkan_virtio_other.so"));
            reject(libs, "ICD 与宿主重名", MANIFEST.replace("hostLibraries=", "hostLibraries=" + CURRENT + ","));
            reject(libs, "非法路径", MANIFEST.replace(CURRENT, "./" + CURRENT));
            reject(libs, "无效版本号", MANIFEST.replace(API, "1.x"));
            reject(libs, "无效摘要", MANIFEST.replace("a".repeat(64), "aa"));
            Files.delete(libs.resolve(VenusDriver.SERVER));
            reject(libs, "宿主缺失", MANIFEST);
            Files.createFile(libs.resolve(VenusDriver.SERVER));
            Files.delete(libs.resolve(CURRENT));
            reject(libs, "ICD 缺失", MANIFEST);
            System.out.println("VenusDriverTest PASS");
        } finally {
            for (var name : names) Files.deleteIfExists(libs.resolve(name));
            Files.delete(libs);
        }
    }
}
