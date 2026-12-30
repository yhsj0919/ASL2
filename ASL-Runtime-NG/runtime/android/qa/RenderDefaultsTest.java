package dev.asl.ng.runtime;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 在宿主 JDK 上运行，检查一次启动产生的环境及软件渲染标志。 */
public final class RenderDefaultsTest {
    private static final String CPU = "/icd/lvp.json";
    private static final String GPU = "/icd/g2.json";
    private static final Map<String, String> ZINK = Map.of(
            "GALLIUM_DRIVER", "zink", "MESA_LOADER_DRIVER_OVERRIDE", "zink",
            "NG_DEFAULT_GALLIUM", "zink");
    private static final Map<String, String> SOFTWARE = Map.of(
            "LIBGL_ALWAYS_SOFTWARE", "1", "GALLIUM_DRIVER", "llvmpipe",
            "MESA_LOADER_DRIVER_OVERRIDE", "swrast");
    private static int passed;

    private static void check(String name, Map<String, String> provided, List<String> args,
                              boolean userSoftware, String cpuIcd, boolean expectSoftware,
                              Map<String, String> defaults) {
        var env = new HashMap<>(provided);
        var expected = new HashMap<>(defaults);
        expected.putAll(provided);
        boolean software = RenderDefaults.apply(env, args, userSoftware, cpuIcd, GPU, "zink");
        if (software != expectSoftware || !env.equals(expected)) {
            throw new AssertionError(name + " expected " + expectSoftware + " " + expected
                    + ", got " + software + " " + env);
        }
        passed++;
    }

    public static void main(String[] ignored) {
        var app = List.of("app");
        var hardware = new HashMap<>(ZINK);
        hardware.put("VK_ICD_FILENAMES", GPU);
        check("默认", Map.of(), app, false, CPU, false, hardware);
        check("仅 WebGL 软件渲染", Map.of(), List.of("app", "--use-angle=swiftshader-webgl"),
                false, CPU, false, hardware);
        check("文件名", Map.of(), List.of("app", "--", "--disable-gpu"), false, CPU, false, hardware);
        for (String flag : List.of("--disable-gpu", "--use-gl=swiftshader",
                "--use-angle=swiftshader", "--use-vulkan=swiftshader")) {
            check(flag, Map.of(), List.of("app", flag), false, CPU, true, Map.of());
        }

        // 应用只指定软件 GL 时仍允许独立的 Vulkan 客户端使用 G2。
        for (var env : List.of(Map.of("LIBGL_ALWAYS_SOFTWARE", "YeS"),
                Map.of("GALLIUM_DRIVER", "llvmpipe"), Map.of("GALLIUM_DRIVER", "softpipe"),
                Map.of("MESA_LOADER_DRIVER_OVERRIDE", "swrast"),
                Map.of("MESA_LOADER_DRIVER_OVERRIDE", "kms_swrast"))) {
            check(env.toString(), env, app, false, CPU, true, Map.of("VK_ICD_FILENAMES", GPU));
        }
        var software = new HashMap<>(SOFTWARE);
        software.put("VK_ICD_FILENAMES", CPU);
        check("用户选择软件", Map.of(), app, true, CPU, true, software);
        check("用户选择软件且无 CPU ICD", Map.of(), app, true, null, true, SOFTWARE);
        check("用户选择软件且应用指定 GL", Map.of("GALLIUM_DRIVER", "softpipe"),
                app, true, CPU, true, software);
        for (String key : List.of("VK_DRIVER_FILES", "VK_ICD_FILENAMES", "VK_ADD_DRIVER_FILES")) {
            var explicit = Map.of(key, "/app/driver.json");
            check(key, explicit, app, false, CPU, false, ZINK);
            check(key + " 用户选择软件", explicit, app, true, CPU, true, SOFTWARE);
        }
        System.out.println("RenderDefaultsTest PASS " + passed);
    }
}
