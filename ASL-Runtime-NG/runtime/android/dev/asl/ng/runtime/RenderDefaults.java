package dev.asl.ng.runtime;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只提供当前进程的缺省驱动。GL、Vulkan 和视频解码可以各自选后端。 */
final class RenderDefaults {
    private static final Set<String> SOFTWARE_FLAGS = Set.of("--disable-gpu",
            "--use-gl=swiftshader", "--use-angle=swiftshader", "--use-vulkan=swiftshader");

    private static boolean softwareFlag(List<String> args) {
        // 只读启动器的选项，遇到 -- 后的文件名和仅限 WebGL 的选项不改变整个窗口。
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--".equals(arg)) break;
            if (SOFTWARE_FLAGS.contains(arg)) return true;
        }
        return false;
    }

    static boolean apply(Map<String,String> env, List<String> args, boolean userSoftware,
                         String cpuIcd, String hardwareIcd, String gallium) {
        String soft = env.getOrDefault("LIBGL_ALWAYS_SOFTWARE", "");
        String driver = env.getOrDefault("GALLIUM_DRIVER", "");
        String loader = env.getOrDefault("MESA_LOADER_DRIVER_OVERRIDE", "");
        boolean appSoftware = softwareFlag(args);
        boolean software = userSoftware || appSoftware || "1".equals(soft) ||
                "true".equalsIgnoreCase(soft) || "yes".equalsIgnoreCase(soft) || "on".equalsIgnoreCase(soft) ||
                "llvmpipe".equals(driver) || "softpipe".equals(driver) ||
                "swrast".equals(loader) || "kms_swrast".equals(loader);
        if (userSoftware) {
            env.putIfAbsent("LIBGL_ALWAYS_SOFTWARE", "1");
            env.putIfAbsent("GALLIUM_DRIVER", "llvmpipe");
            env.putIfAbsent("MESA_LOADER_DRIVER_OVERRIDE", "swrast");
        } else if (!software && driver.isEmpty() && loader.isEmpty()) {
            env.put("MESA_LOADER_DRIVER_OVERRIDE", gallium);
            env.put("GALLIUM_DRIVER", gallium);
            // exec 后才选择软件 GL 时，客体可据此仅撤销 NG 提供的默认值。
            env.put("NG_DEFAULT_GALLIUM", gallium);
        }
        // VK_DRIVER_FILES 会屏蔽应用内部设置的 VK_ICD_FILENAMES。优先级低的
        // 变量既支持旧加载器，也允许子进程独立替换新旧任一种 ICD 选择。
        if (!env.containsKey("VK_DRIVER_FILES") && !env.containsKey("VK_ICD_FILENAMES")
                && !env.containsKey("VK_ADD_DRIVER_FILES")) {
            if (userSoftware) {
                if (cpuIcd != null) env.put("VK_ICD_FILENAMES", cpuIcd);
            } else if (!appSoftware) {
                env.put("VK_ICD_FILENAMES", hardwareIcd);
            }
        }
        return software;
    }
}
