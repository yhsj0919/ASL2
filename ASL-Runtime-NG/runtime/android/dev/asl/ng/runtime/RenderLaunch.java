package dev.asl.ng.runtime;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Runtime-side negotiation of public Linux browser launch options.
 * Does not edit installed executables, profiles or desktop files. */
record RenderLaunch(boolean scoped, boolean chromium, boolean embedded) {
    RenderLaunch(boolean scoped, boolean chromium) { this(scoped, chromium, false); }
    static RenderLaunch forCommand(List<String> args, ComponentVersions.DriverLease driver,
                                   boolean supported) {
        if (!supported || !driver.hasRenderProvider())
            return new RenderLaunch(false, false);
        return switch (new File(args.get(0)).getName()) {
            case "google-chrome", "google-chrome-stable", "chromium", "chromium-browser" ->
                new RenderLaunch(true, true);
            case "firefox", "firefox-esr" -> new RenderLaunch(true, false);
            default -> new RenderLaunch(false, false);
        };
    }

    private static boolean has(List<String> args, String option) {
        return args.stream().anyMatch(s -> s.equals(option) || s.startsWith(option + "="));
    }

    void configure(List<String> args, int start, Map<String,String> env,
                   ComponentVersions.DriverProfile profile, boolean video, boolean softwareGl) {
        if (!scoped) return;
        env.put("NG_RENDER_PROVIDER", "1");
        if (!chromium) {
            env.putIfAbsent("MOZ_ENABLE_WAYLAND", "1");
            if (video) env.putIfAbsent("MOZ_DRM_DEVICE", profile.getRenderDevice());
            if (video && profile.getVideoEnvironment() != null)
                env.put(profile.getVideoEnvironment(), "1");
            return;
        }
        // The initial GPU driver probe must return to a single thread.
        if (!softwareGl) {
            env.putIfAbsent("ZINK_SYNC_CACHE", "true");
            env.putIfAbsent("ZINK_DEBUG", "flushsync,nobgc,nopc");
            env.putIfAbsent("GALLIUM_THREAD", "0");
            env.putIfAbsent("mesa_glthread", "false");
            env.putIfAbsent("MESA_SHADER_CACHE_DISABLE", "true");
        }
        List<String> options = new ArrayList<>();
        // 非 DRM 的 Mali 节点上，部分 Electron 在 GBM 导出失败后自动加载
        // SwiftShader。其工作线程早于沙箱初始化，导致 GPU 子进程反复退出。
        // 仅避免自动回退，保留显式渲染选择、应用自己的 CPU 绘制和沙箱检查。
        if (embedded && "/dev/mali0".equals(profile.getRenderDevice()) && !softwareGl
                && !has(args, "--use-gl") && !has(args, "--use-angle") && !has(args, "--use-vulkan")
                && !has(args, "--enable-unsafe-swiftshader") && !has(args, "--disable-software-rasterizer")) {
            options.add("--disable-software-rasterizer");
        }
        if (!has(args, "--ozone-platform")) options.add("--ozone-platform=wayland");
        if (!has(args, "--disable-wayland-ime")) {
            if (!has(args, "--enable-wayland-ime")) options.add("--enable-wayland-ime");
            if (!has(args, "--wayland-text-input-version")) options.add("--wayland-text-input-version=3");
        }
        if (!has(args, "--gpu-sandbox-failures-fatal")) options.add("--gpu-sandbox-failures-fatal");
        if (!has(args, "--render-node-override")) {
            if (!softwareGl && profile.getRenderDevice() != null)
                options.add("--render-node-override=" + profile.getRenderDevice());
            if (video && !has(args, "--hardware-video-device-path"))
                options.add("--hardware-video-device-path=" + profile.getRenderDevice());
        }
        args.addAll(start, options);
    }
}
