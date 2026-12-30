package dev.asl.ng.runtime;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Runtime-side negotiation of public Linux browser launch options.
 * Does not edit installed executables, profiles or desktop files. */
record RenderLaunch(boolean scoped, boolean chromium) {
    static RenderLaunch forCommand(List<String> args, ComponentVersions.DriverLease driver,
                                   boolean supported) {
        if (!supported || !new File(driver.getDirectory(), "lib/libng-render.so.1").isFile())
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
        if (!has(args, "--ozone-platform")) options.add("--ozone-platform=wayland");
        if (!has(args, "--disable-wayland-ime")) {
            if (!has(args, "--enable-wayland-ime")) options.add("--enable-wayland-ime");
            if (!has(args, "--wayland-text-input-version")) options.add("--wayland-text-input-version=3");
        }
        if (!has(args, "--gpu-sandbox-failures-fatal")) options.add("--gpu-sandbox-failures-fatal");
        if (!has(args, "--render-node-override")) {
            if (!softwareGl) options.add("--render-node-override=" + profile.getRenderDevice());
            if (video && !has(args, "--hardware-video-device-path"))
                options.add("--hardware-video-device-path=" + profile.getRenderDevice());
        }
        args.addAll(start, options);
    }
}
