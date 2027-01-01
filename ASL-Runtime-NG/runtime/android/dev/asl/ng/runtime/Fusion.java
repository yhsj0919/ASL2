package dev.asl.ng.runtime;

import java.io.*;
import java.nio.file.Files;
import java.util.*;

/** Native ARM64 Wayland sessions. No shell evaluation of desktop files. */
public final class Fusion {
    private static final String GUEST_DISPLAY = "/run/ng-display";
    private static final String GUEST_GRAPHICS = "/opt/ng-graphics";
    private static final String GUEST_PIXBUF = "/opt/ng-gtk-pixbuf";
    private static final String EGL_MANIFEST = "/usr/share/glvnd/egl_vendor.d/50_ng.json";
    private static final String VK_MANIFEST = "/usr/share/vulkan/icd.d/ng.aarch64.json";
    public enum VideoRequest { AUTO, VA_API, V4L2_M2M }

    @FunctionalInterface
    public interface SessionEnvironment {
        Map<String, String> prepare(VideoRequest request) throws IOException;
    }

    public record App(String id, String title, List<String> args, boolean x11, String icon,
                      Set<String> mimeTypes, int targetIndex, boolean uriTarget) {
        public App(String id, String title, List<String> args, boolean x11, String icon) {
            this(id, title, args, x11, icon, Set.of(), args.size(), false);
        }
    }
    private static final List<String> APP_DIRECTORIES = List.of(
            "/root/.local/share/applications", "/usr/local/share/applications", "/usr/share/applications");
    private static final Map<String, Catalog> CATALOGS = new LinkedHashMap<>(16, 0.75f, true);
    private record Catalog(List<File> directories, List<Long> stamp, List<App> apps, List<android.os.FileObserver> observers) {
        void close() { observers.forEach(android.os.FileObserver::stopWatching); }
    }
    private final LinuxSpace space;
    private final File root;
    private final ComponentVersions.DriverPolicy driverPolicy;
    private final String graphics;

    public Fusion(LinuxSpace space) {
        this(space, ComponentVersions.launchPolicy(space.context()));
    }

    public Fusion(LinuxSpace space, ComponentVersions.DriverPolicy driverPolicy) {
        this(space, driverPolicy, false);
    }

    public Fusion(LinuxSpace space, ComponentVersions.DriverPolicy driverPolicy, boolean manet) {
        this(space, driverPolicy, manet ? "manet" : ComponentVersions.graphicsMode(space.context(),
                space.id(), null, ComponentVersions.availableDrivers(space.context())));
    }

    public Fusion(LinuxSpace space, ComponentVersions.DriverPolicy driverPolicy, String graphics) {
        this.graphics = graphics;
        this.space = space;
        this.driverPolicy = driverPolicy;
        root = space.guestRoot();
    }

    private File inside(String absolute) throws IOException {
        return space.guestPath(absolute);
    }

    // A minimal GTK installation can have the theme and librsvg but no
    // MIME index or loader cache. GTK aborts when even image-missing.svg
    // cannot be read. Use the existing session component in that case.
    private boolean needsSharedPixbuf(String gtkDirectory) throws IOException {
        if (space.isUbuntu()) return true;
        if (!inside(gtkDirectory + "/librsvg-2.so.2").isFile()
                || !inside(gtkDirectory + "/libpng16.so.16").isFile()) return false;
        return inside("/usr/share/mime/mime.cache").length() == 0
                || inside(gtkDirectory + "/gdk-pixbuf-2.0/2.10.0/loaders.cache").length() == 0;
    }

    // A local document may be opened by a sandboxed helper after exec. Only
    // seed metadata for its parent, never a handle or a directory listing.
    private String inputDirectory(List<String> args) {
        for (int i = 1; i < args.size(); ++i) {
            String value = args.get(i);
            try {
                if (value.startsWith("file:/")) {
                    var uri = java.net.URI.create(value);
                    if (uri.getAuthority() != null) continue;
                    value = uri.getPath();
                }
                if (value == null || !value.startsWith("/") || !inside(value).isFile()) continue;
                int end = value.lastIndexOf('/');
                if (end > 0) return value.substring(0, end);
            } catch (IOException | IllegalArgumentException ignored) {
                // A missing or unrecognized argument never changes the launch.
            }
        }
        return null;
    }

    private GuestFiles.Regular resolve(String name) throws IOException {
        for (String dir : List.of("/usr/local/bin/", "/usr/bin/", "/bin/")) {
            var f = GuestFiles.lookup(space, name.startsWith("/") ? name : dir + name, true);
            if (f != null && f.canExecute()) return f;
            if (name.startsWith("/")) break;
        }
        throw new IOException("找不到可执行文件 " + name);
    }

    private boolean isElectronRuntime(GuestFiles.Regular target) throws IOException {
        String path = target.resolvedPath();
        String dir = path.substring(0, path.lastIndexOf('/') + 1);
        // Distribution-independent Electron bundle layout. Only request the
        // supervised launch if the runtime and its resource pack are together.
        return GuestFiles.lookup(space, dir + "resources.pak", true) != null
                && GuestFiles.lookup(space, dir + "v8_context_snapshot.bin", true) != null
                // 部分 Linux ARM64 桌面包只提供用户命名空间沙箱，没有
                // setuid 助手。用成对的 Chromium 资源识别，仍走受监督进程树。
                && (GuestFiles.lookup(space, dir + "chrome-sandbox", true) != null
                    || (GuestFiles.lookup(space, dir + "chrome_100_percent.pak", true) != null
                        && GuestFiles.lookup(space, dir + "chrome_200_percent.pak", true) != null
                        && GuestFiles.lookup(space, dir + "icudtl.dat", true) != null));
    }

    // 原生宿主可在私有组件目录内附带独立的 Chromium 引擎。只检查
    // /opt 下当前安装包的直接组件，避免扫描整个空间或给宿主添加浏览器参数。
    private boolean hasNestedRuntime(GuestFiles.Regular target) throws IOException {
        String path = target.resolvedPath();
        if (!path.matches("/opt/[^/]+/[^/]+")) return false;
        String base = path.substring(0, path.lastIndexOf('/'));
        String[] names = space.guestPath(base).list();
        if (names == null) return false;
        for (String name : names) {
            if (!name.matches("[A-Za-z0-9_+.-]+")) continue;
            String dir = base + "/" + name + "/runtime/";
            if (!new File(space.guestPath(base), name + "/runtime").isDirectory()) continue;
            if (GuestFiles.lookup(space, dir + "v8_context_snapshot.bin", true) != null
                    && GuestFiles.lookup(space, dir + "icudtl.dat", true) != null
                    && GuestFiles.lookup(space, dir + "snapshot_blob.bin", true) != null
                    && GuestFiles.lookup(space, dir + "libEGL.so", true) != null) return true;
        }
        return false;
    }

    // 桌面菜单也必须经过与融合入口相同的受监督启动。只交接系统安装的
    // 或当前用户安装的单一可执行文件，不解释脚本或附加开关。
    public Map<String,String> embeddedLaunchers() throws IOException {
        Map<String,String> result = new java.util.HashMap<>();
        var account = new SpaceAccounts(space).selected();
        for (App app : apps()) {
            if (app.args().size() != 1 || !app.id().matches("[A-Za-z0-9._+-]+[.]desktop")) continue;
            String name = app.args().get(0);
            // Exec 也可仅写命令名。保留原文用于匹配桌面项，resolve 只查客体
            // 固定的 bin 目录，不从工作目录或用户传来的 PATH 查找。
            boolean local = account != null && account.uid() > 0 && name.startsWith(account.home() + "/")
                    && name.matches("/[A-Za-z0-9._+/-]+");
            if (!(local || name.matches("/(opt|usr)/[A-Za-z0-9._+/-]+") || name.matches("[A-Za-z0-9_][A-Za-z0-9._+-]*"))
                    || name.contains("/../")) continue;
            try {
                var program = resolve(name);
                if (local && !program.resolvedPath().startsWith(account.home() + "/")) continue;
                if (isElectronRuntime(program) || hasNestedRuntime(program)) result.put(app.id(), name);
            } catch (IOException ignored) { /* 安装事务中可能暂时没有程序文件。 */ }
        }
        return result;
    }

    // KDE 优先读取用户目录，XDG_DATA_DIRS 的系统入口覆盖不了它。私有安装的
    // Electron 因而会在普通桌面进程里找 setuid 助手并退出。仅绑定本会话副本，
    // 由现有启动器按 ID 复核后进入受监督进程树，保留原文件、权限和其他动作。
    private String localDesktopBinds(File session, long uid) throws IOException {
        var account = new SpaceAccounts(space).selected();
        if (account == null || uid <= 0 || account.uid() != uid ||
                !new File(session, "browser-entry.py").isFile()) return "";
        String base = account.home() + "/.local/share/applications/";
        if (!space.guestPath(base).isDirectory()) return "";
        var binds = new StringBuilder();
        for (var item : embeddedLaunchers().entrySet()) {
            String path = base + item.getKey();
            var file = GuestFiles.lookup(space, path, false);
            if (file == null || !file.resolvedPath().equals(path)) continue;
            var lines = new ArrayList<>(file.readLines(262144));
            boolean main = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line.startsWith("[")) main = line.equals("[Desktop Entry]");
                if (!main || !line.startsWith("Exec=")) continue;
                String exec = "Exec=" + item.getValue();
                if (!line.equals(exec) && !line.equals(exec + " %U") && !line.equals(exec + " %u")) break;
                lines.set(i, "Exec=/usr/bin/python3 -I -S /run/ng-display/browser-entry.py send desktop:"
                        + item.getKey() + line.substring(exec.length()));
                File copy = File.createTempFile("entry-", ".desktop", session);
                Files.write(copy.toPath(), lines);
                binds.append('|').append(copy.getPath()).append(':').append(path);
                break;
            }
        }
        return binds.toString();
    }

    public void invalidateApps() {
        synchronized (CATALOGS) {
            Catalog removed = CATALOGS.remove(root.getPath());
            if (removed != null) removed.close();
        }
    }

    public List<App> apps() throws IOException {
        var stamp = new ArrayList<Long>();
        var directories = new ArrayList<File>();
        var paths = new LinkedHashSet<String>();
        var account = new SpaceAccounts(space).selected();
        if (account != null) paths.add(account.home() + "/.local/share/applications");
        paths.addAll(APP_DIRECTORIES);
        for (String path : paths) {
            File directory = inside(path);
            directories.add(directory);
            stamp.add(directory.lastModified());
        }
        File dpkg = inside("/var/lib/dpkg/status");
        stamp.add(dpkg.lastModified());
        stamp.add(dpkg.length());
        long started = android.os.SystemClock.elapsedRealtimeNanos();
        synchronized (CATALOGS) {
            Catalog cached = CATALOGS.get(root.getPath());
            if (cached != null && directories.equals(cached.directories()) && stamp.equals(cached.stamp())) {
                logCatalog(true, cached.apps().size(), started);
                return cached.apps();
            }
            invalidateApps();
            var observers = new ArrayList<android.os.FileObserver>();
            try {
                for (File directory : directories) {
                    if (!directory.isDirectory()) continue;
                    var observer = new android.os.FileObserver(directory, CLOSE_WRITE_MASK) {
                        @Override public void onEvent(int event, String name) { invalidateApps(); }
                    };
                    observer.startWatching();
                    observers.add(observer);
                }
                List<App> result = scanApps(directories);
                CATALOGS.put(root.getPath(), new Catalog(List.copyOf(directories), List.copyOf(stamp), result, List.copyOf(observers)));
                if (CATALOGS.size() > 12) {
                    var iterator = CATALOGS.values().iterator();
                    iterator.next().close();
                    iterator.remove();
                }
                logCatalog(false, result.size(), started);
                return result;
            } catch (RuntimeException failure) {
                observers.forEach(android.os.FileObserver::stopWatching);
                throw failure;
            }
        }
    }

    private static final int CLOSE_WRITE_MASK = android.os.FileObserver.CLOSE_WRITE
            | android.os.FileObserver.CREATE | android.os.FileObserver.DELETE | android.os.FileObserver.MOVED_FROM
            | android.os.FileObserver.MOVED_TO | android.os.FileObserver.DELETE_SELF | android.os.FileObserver.MOVE_SELF;

    private static void logCatalog(boolean cached, int count, long started) {
        android.util.Log.i("NGCatalog", "cached=" + cached + " count=" + count + " us="
                + (android.os.SystemClock.elapsedRealtimeNanos() - started) / 1000);
    }

    private List<App> scanApps(List<File> directories) throws IOException {
        var result = new ArrayList<App>();
        var base = root.getCanonicalFile().toPath();
        Set<String> seen = new HashSet<>();
        for (File directory : directories) {
            File[] entries = directory.listFiles();
            if (entries == null) continue;
            for (File file : entries) {
                if (!file.getName().endsWith(".desktop") || !seen.add(file.getName())) continue;
                try {
                    List<String> lines;
                    if (Files.isSymbolicLink(file.toPath())) {
                        String path = "/" + base.relativize(file.toPath());
                        var entry = GuestFiles.lookup(space, path, false);
                        if (entry == null) continue;
                        lines = entry.readLines(262144);
                    } else {
                        if (!file.isFile() || file.length() > 262144) continue;
                        lines = Files.readAllLines(file.toPath());
                    }
                    Map<String,String> fields = new HashMap<>();
                    boolean active = false;
                    for (String line : lines) {
                        if (line.startsWith("[")) active = line.trim().equals("[Desktop Entry]");
                        int eq = line.indexOf('=');
                        if (active && eq>0) fields.put(line.substring(0,eq),line.substring(eq+1).trim());
                    }
                    if (!"Application".equals(fields.get("Type")) ||
                        List.of("Hidden","NoDisplay","Terminal").stream().anyMatch(k->Boolean.parseBoolean(fields.get(k)))) continue;
                    String title = fields.getOrDefault("Name[zh_CN]", fields.get("Name"));
                    String exec = fields.getOrDefault("Exec","");
                    if (title==null || title.isBlank() || exec.isBlank()) continue;
                    List<String> args = new ArrayList<>();
                    int targetIndex = -1;
                    boolean uriTarget = false;
                    boolean quoted=false,escaped=false;
                    StringBuilder word=new StringBuilder();
                    for(char c : (exec+" ").toCharArray()) {
                        if(escaped){word.append(c);escaped=false;}
                        else if(c==92) escaped=true;
                        else if(c=='"') quoted=!quoted;
                        else if(!quoted && Character.isWhitespace(c)){
                            String value=word.toString();
                            if (targetIndex < 0 && value.matches("%[fFuU]")) {
                                targetIndex = args.size();
                                uriTarget = value.equalsIgnoreCase("%u");
                            }
                            if(!value.isEmpty() && !value.matches("%[fFuUik]"))
                                args.add(value.equals("%c") ? title : value.replace("%%","%"));
                            word.setLength(0);
                        } else word.append(c);
                    }
                    if (args.isEmpty() || quoted || escaped) continue;
                    var program = resolve(args.get(0));
                    boolean x11 = "x11".equalsIgnoreCase(fields.get("X-ASL-Backend"))
                        || List.of("xterm", "uxterm").contains(new File(args.get(0)).getName())
                        || (!fields.containsKey("X-ASL-Backend") && PrivateQt.detect(program) != null);
                    var mimeTypes = new LinkedHashSet<String>();
                    for (String item : fields.getOrDefault("MimeType", "").split(";")) {
                        String type = item.trim().toLowerCase(Locale.ROOT);
                        if (!type.isEmpty()) mimeTypes.add(type);
                    }
                    result.add(new App(file.getName(), title, List.copyOf(args), x11, fields.get("Icon"),
                            Set.copyOf(mimeTypes), targetIndex < 0 ? args.size() : targetIndex, uriTarget));
                } catch(IOException ignored) { /* Skip a broken entry, not the rest of the catalog. */ }
            }
        }
        result.sort(Comparator.comparing(App::title));
        return List.copyOf(result);
    }

    private static final String X11_SESSION = """
        set -eu
        export XAUTHORITY="$1/authority"
        export XENVIRONMENT="${XENVIRONMENT:-$1/xresources}"
        state="$1"
        if [[ "$XDG_RUNTIME_DIR" != /run/ng-display ]]; then state="$XDG_RUNTIME_DIR"; fi
        ready="$state/display"
        shift
        server= redirect= child= ibus=
        cleanup() {
            for pid in "$child" "$ibus" "$redirect" "$server"; do
                if [ -n "$pid" ]; then kill "$pid" 2>/dev/null || true; fi
            done
            wait
        }
        trap cleanup EXIT
        trap 'exit 143' TERM INT HUP
        await_ready() {
            local pid=$1 path=$2
            for ((attempt=0; attempt<100; attempt++)); do
                if [[ -s "$path" ]]; then return; fi
                kill -0 "$pid" 2>/dev/null || break
                sleep .05
            done
            echo "XWayland startup failed: $path" >&2
            return 1
        }
        if [[ ! -d /tmp/.X11-unix ]]; then mkdir -p -m 1777 /tmp/.X11-unix; fi
        # 单个 X 客户端需重定向，多窗口桌面自带窗口管理器。让它接管完整 X 根窗口，
        # 不能再由 redirect 抢占 WM 选择权。保留原来的 Xauthority 和禁用 TCP 监听。
        mode=-fullscreen
        if [[ "${NG_X11_DESKTOP:-}" != 1 ]]; then
            mode=-rootless
            export ASL_XWAYLAND_ROOTLESS_XDG=1 ASL_XWAYLAND_KEEP_HOST_SIZE=1
        fi
        "$NG_X11_SERVER" "$mode" -shm -noreset -nolisten tcp -dpi "$NG_X11_DPI" \
          -auth "$XAUTHORITY" -displayfd 3 3>"$ready" &
        server=$!
        await_ready "$server" "$ready"
        read -r number < "$ready"
        export DISPLAY=":$number" GDK_BACKEND=x11 XDG_SESSION_TYPE=x11
        unset ASL_XWAYLAND_ROOTLESS_XDG ASL_XWAYLAND_KEEP_HOST_SIZE NG_X11_DESKTOP NG_X11_SERVER
        if [[ "$mode" == -rootless ]]; then
            /opt/ng-shared-xwayland/redirect > "$ready.redirect" &
            redirect=$!
            await_ready "$redirect" "$ready.redirect"
            grep -q '^ASL_REDIRECT_READY$' "$ready.redirect"
        fi
        if [[ -n "${ASL_IBUS_SOCKET:-}" && -x /usr/bin/ibus-daemon && -x /usr/bin/python3 ]]; then
            if [[ -x /usr/bin/glib-compile-schemas && -d /usr/share/glib-2.0/schemas ]]; then
                if /usr/bin/glib-compile-schemas --targetdir="$state" /usr/share/glib-2.0/schemas;
                then export GSETTINGS_SCHEMA_DIR="$state"; fi
            fi
            GSETTINGS_BACKEND=memory /usr/bin/dbus-run-session -- /usr/bin/python3 /run/ng-display/x11-ibus.py "$ready.ibus" "$ready.ibus-pid" &
            ibus=$!
            if await_ready "$ibus" "$ready.ibus"; then
                read -r IBUS_ADDRESS < "$ready.ibus" || true
                export IBUS_ADDRESS XMODIFIERS=@im=ibus GTK_IM_MODULE=ibus
            fi
        fi
        # Keep helper processes on their original environment. Clients and their
        # helpers need the same IPC directory even when launched by different windows.
        if [[ -n "${NG_X11_TMP:-}" ]]; then
            export TMPDIR="$NG_X11_TMP"
            unset NG_X11_TMP
        fi
        if [[ -n "${NG_X11_LIBRARIES:-}" ]]; then
            export LD_PRELOAD="${LD_PRELOAD:+$LD_PRELOAD:}$NG_X11_LIBRARIES"
            unset NG_X11_LIBRARIES
        fi
        # Scope the private Qt ABI selection to the client, after XWayland and IBus.
        if [[ -n "${NG_QT_XCB:-}" ]]; then
            export QT_QPA_PLATFORM=xcb
            if [[ -n "${NG_QT_FREETYPE:-}" ]]; then
                export LD_PRELOAD="${LD_PRELOAD:+$LD_PRELOAD:}$NG_QT_FREETYPE"
            fi
            unset NG_QT_XCB NG_QT_FREETYPE
        fi
        if [[ -n "${NG_GTK_PIXBUF:-}" ]]; then
            GDK_PIXBUF_MODULE_FILE="$NG_GTK_PIXBUF/loaders.cache" \
                XDG_DATA_DIRS="$NG_GTK_PIXBUF:${XDG_DATA_DIRS:-/usr/local/share:/usr/share}" \
                LD_LIBRARY_PATH="$NG_GTK_PIXBUF${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}${NG_X11_PRIVATE_LIBS:-}" \
                LD_PRELOAD="${LD_PRELOAD:+$LD_PRELOAD:}$NG_GTK_PIXBUF/libgdk_pixbuf-2.0.so.0" "$@" &
        else
            "$@" &
        fi
        child=$!
        wait "$child"
        """;

    // Public GLib schemas are compiled by the management account. Older
    // Android umasks left the generated cache readable only by guest root.
    private void publishGtkSchemas(File index) throws IOException, InterruptedException {
        if (!Files.isRegularFile(index.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return;
        if ((androidMode(index) & 0777) != 0600) return;
        try (var fix = space.startCommand(List.of("/usr/bin/chmod", "0644",
                "/usr/share/glib-2.0/schemas/gschemas.compiled"), Map.of())) {
            if (!fix.await().succeeded()) throw new IOException("GTK schema cache chmod failed");
        }
    }

    private static int androidMode(File file) throws IOException {
        try { return android.system.Os.lstat(file.getPath()).st_mode; }
        catch (android.system.ErrnoException e) { throw new IOException(e); }
    }

    private void prepareGtkSchemas(String launcher, String guestLibraries) throws InterruptedException {
        try {
            File schemas = inside("/usr/share/glib-2.0/schemas");
            File compiler = inside("/usr/bin/glib-compile-schemas");
            if (!compiler.canExecute() || !schemas.isDirectory()) return;
            synchronized (Fusion.class) {
                File compiled = new File(schemas, "gschemas.compiled");
                File[] sources = schemas.listFiles((directory, name) -> name.endsWith(".xml")
                        || name.endsWith(".gschema.override"));
                if (sources == null || sources.length == 0) return;
                long modified = schemas.lastModified();
                for (File source : sources) modified = Math.max(modified, source.lastModified());
                if (compiled.isFile() && compiled.lastModified() >= modified) {
                    publishGtkSchemas(compiled);
                    return;
                }
                ProcessBuilder command = new ProcessBuilder(launcher, root + "/usr/lib/ld-linux-aarch64.so.1",
                        "ld-linux-aarch64.so.1", "--library-path", guestLibraries, compiler.getPath(),
                        "/usr/share/glib-2.0/schemas").directory(new File(root, "root")).redirectErrorStream(true);
                var environment = command.environment();
                environment.clear();
                for (String entry : space.launch().environment()) {
                    int split = entry.indexOf('=');
                    if (split > 0) environment.put(entry.substring(0, split), entry.substring(split + 1));
                }
                environment.put("DDNATV_REAL_EXE", compiler.getPath());
                environment.put("LD_PRELOAD", space.objectHook().getPath());
                try (var process = space.startSupervised(command); var output = process.output()) {
                    String diagnostics = new String(output.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    var outcome = process.await();
                    if (!outcome.succeeded()) android.util.Log.w("NGFusion", "GTK schema index: " + outcome + " " + diagnostics);
                    else publishGtkSchemas(compiled);
                }
            }
        } catch (IOException error) {
            android.util.Log.w("NGFusion", "Could not prepare GTK schema index", error);
        }
    }

    private void writeXAuthority(File directory) throws IOException {
        byte[] cookie = new byte[16];
        new java.security.SecureRandom().nextBytes(cookie);
        byte[] protocol = "MIT-MAGIC-COOKIE-1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try (var record = new DataOutputStream(new FileOutputStream(new File(directory, "authority")))) {
            writeXAuthorityRecord(record, 65535, new byte[0], protocol, cookie);
            byte[] hostname = space.hostname().getBytes(
                    java.nio.charset.StandardCharsets.UTF_8);
            writeXAuthorityRecord(record, 256, hostname, protocol, cookie);
        }
    }

    private static void writeXAuthorityRecord(DataOutputStream record, int family, byte[] address,
            byte[] protocol, byte[] cookie) throws IOException {
        record.writeShort(family);
        record.writeShort(address.length);
        record.write(address);
        record.writeShort(0); // XWayland assigns the display number after launch.
        record.writeShort(protocol.length);
        record.write(protocol);
        record.writeShort(cookie.length);
        record.write(cookie);
    }
    public GuestExecution.Command start(List<String> args, File session, boolean trace, boolean x11,
            String inputSocket, int dpi, SessionEnvironment clientEnvironment) throws Exception {
        return start(args, session, trace, x11, inputSocket, dpi, -1, clientEnvironment);
    }

    /** Manifest and private loader links must have the same lifetime as the driver lease. */
    private static final class RenderResources implements Closeable {
        private static final List<String> GRAPHICS_ABI = List.of(
                "libgbm.so.1", "libEGL_mesa.so.0", "libGLX_mesa.so.0", "libdrm.so.2");
        final ComponentVersions.DriverLease driver;
        dev.asl.ng.driver.venus.VenusSession venus;
        java.nio.file.Path manifest;
        private java.nio.file.Path provider;
        private java.nio.file.Path paired;
        private java.nio.file.Path pciDevices;
        GuestRuntimeDirectory runtime;
        GuestIpcDirectory ipc;

        RenderResources(ComponentVersions.DriverLease driver) { this.driver = driver; }

        // 设备版本的查询 ABI 随所选物理节点变化。单独放置当前会话的提供库，
        // 避免共享 Mesa 目录中另一种内核接口的同名 SONAME 抢先被解析。
        java.nio.file.Path provider(File session, android.content.Context context, String asset) throws IOException {
            provider = Files.createTempDirectory(session.toPath(), "ng-render-");
            try (var input = context.getAssets().open("ng-drivers/" + asset)) {
                Files.copy(input, provider.resolve("libng-render.so.1"));
            }
            return provider;
        }

        // 受监督图形会话仅授权实际渲染节点，没有宿主 PCI 总线枚举权限。
        // libpci 会把可见但不能 opendir 的目录当成致命错误，直接 exit(1)，
        // 导致原本可用的非 PCI GPU 也无法初始化。在会话内提供只读的空枚举，
        // 不捏造 PCI 设备，不打开宿主 sysfs。将来授权 PCI 时应改为列出已授权设备。
        String scopedPciView(File session) throws IOException {
            pciDevices = Files.createTempDirectory(session.toPath(), "pci-devices-");
            Files.setPosixFilePermissions(pciDevices,
                    java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
            return pciDevices + ":/sys/bus/pci/devices|";
        }

        // 嵌套输出需要同一套 GBM 私有接口和 libdrm 设备发现。只优先这四个
        // SONAME，整目录提前会让 D-Bus 错用驱动内的 expat，找不到符号。
        // 链接只供客体加载器使用，不放到客体可见的 /run/ng-display 下。
        String pairedLibraries(File parent, String lib, String libs) throws IOException {
            if (libs.startsWith(lib + ":")) return libs;
            paired = Files.createTempDirectory(parent.toPath(), "ng-egl-");
            for (String soname : GRAPHICS_ABI) {
                File library = new File(lib, soname);
                if (!library.isFile()) throw new IOException("图形组件缺失 " + soname);
                Files.createSymbolicLink(paired.resolve(soname), library.toPath());
            }
            return paired + ":" + libs;
        }

        @Override public void close() throws IOException {
            try (var release = driver; var directory = runtime; var shared = ipc; var service = venus) {
                try {
                    if (provider != null) {
                        Files.deleteIfExists(provider.resolve("libng-render.so.1"));
                        Files.deleteIfExists(provider);
                    }
                    if (paired != null) {
                        for (String soname : GRAPHICS_ABI) Files.deleteIfExists(paired.resolve(soname));
                        Files.deleteIfExists(paired);
                    }
                } finally {
                    try {
                        if (pciDevices != null) Files.deleteIfExists(pciDevices);
                    } finally {
                        if (manifest != null) Files.deleteIfExists(manifest);
                    }
                }
            }
        }
    }

    public GuestExecution.Command start(List<String> args, File session, boolean trace, boolean x11,
            String inputSocket, int dpi, long expectedUid, SessionEnvironment clientEnvironment) throws Exception {
        long launchStarted = android.os.SystemClock.elapsedRealtimeNanos();
        space.prepare();
        long spaceReady = android.os.SystemClock.elapsedRealtimeNanos();
        var resources = new RenderResources(ComponentVersions.acquireDriver(space.context(), space.id(), driverPolicy, graphics));
        try {
            return start(args, session, trace, x11, inputSocket, dpi, expectedUid,
                    clientEnvironment, launchStarted, spaceReady, resources);
        } catch (Exception | Error failure) {
            try { resources.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private GuestExecution.Command start(List<String> args, File session, boolean trace, boolean x11,
            String inputSocket, int dpi, long expectedUid, SessionEnvironment clientEnvironment, long launchStarted,
            long spaceReady, RenderResources resources) throws Exception {
        long driverReady = android.os.SystemClock.elapsedRealtimeNanos();
        var driverLease = resources.driver;
        File driver = driverLease.getDirectory();
        if (x11 && inputSocket != null) {
            try { space.prepareX11Input(); }
            catch (IOException error) { android.util.Log.w("NGInput", "Could not install IBus input component", error); }
        }
        var program = resolve(args.get(0));
        String target = program.resolvedPath();
        String launcher = space.launchExecutable();
        String lib=driver+"/lib";
        String guestLibraries = root + "/usr/lib/aarch64-linux-gnu:" + root + "/usr/lib64:" + root + "/usr/lib";
        String libs = space.isUbuntu() ? lib + ":" + guestLibraries : guestLibraries + ":" + lib;
        var privateLibraries = GuestLibraries.discover(space);
        libs += privateLibraries.hostSuffix();
        long pathsReady = android.os.SystemClock.elapsedRealtimeNanos();
        String gtkDirectory = null;
        for (String directory : List.of("/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib")) {
            if (inside(directory + "/libgtk-3.so.0").isFile()) {
                gtkDirectory = directory;
                break;
            }
        }
        boolean hasGtk = gtkDirectory != null;
        String gtk = hasGtk && needsSharedPixbuf(gtkDirectory) ? space.sharedGtkPixbuf().getPath() : null;
        if (!x11 && hasGtk) {
            prepareGtkSchemas(launcher, guestLibraries);
            if (gtk != null) libs = gtk + ":" + libs;
        }
        long librariesReady = android.os.SystemClock.elapsedRealtimeNanos();
        // Let the guest exec path handle managed objects and shebangs. The
        // loader must not see internal object names as application paths.
        String interpreter = program.managed() || x11 ? "" : scriptInterpreter(program);
        boolean guestExec = program.managed() || !interpreter.isEmpty();
        boolean useShell = x11 || guestExec;
        String executable = inside(useShell ? "/bin/bash" : target).getPath();
        List<String> cmd=new ArrayList<>(List.of(launcher,root+"/usr/lib/ld-linux-aarch64.so.1",
            "ld-linux-aarch64.so.1","--library-path",libs,"--argv0",useShell ? "/bin/bash" : args.get(0),executable));
        if (x11) {
            File authority = Files.createTempDirectory(session.toPath(), "x11-").toFile();
            writeXAuthority(authority);
            if (inputSocket != null) space.installInputBridge(session);
            Files.writeString(new File(authority, "xresources").toPath(),
                    "Xft.dpi: " + dpi + "\nXTerm*selectToClipboard: true\n"
                    + "XTerm*faceName: monospace:lang=zh-cn\n");
            cmd.addAll(List.of("--noprofile", "--norc", "-c"));
            cmd.addAll(List.of(X11_SESSION, "ng-x11"));
            cmd.add(GUEST_DISPLAY + "/" + authority.getName());
            cmd.add(target);
        } else if (interpreter.equals("/bin/bash") || interpreter.equals("/usr/bin/bash")) {
            cmd.add(target);
        } else if (guestExec) {
            cmd.addAll(List.of("--noprofile", "--norc", "-c", "exec \"$@\"", "ng-launch", target));
        }
        // Browser isolation and device negotiation must not depend on QA tracing.
        var render = RenderLaunch.forCommand(args, driverLease, !x11);
        if (!render.scoped() && !x11 && isElectronRuntime(program) && driverLease.hasRenderProvider())
            render = new RenderLaunch(true, true, true);
        boolean nestedRuntime = !render.scoped() && !x11 && hasNestedRuntime(program);
        if (render.scoped() || nestedRuntime) space.recoverBeforeScopedLaunch(expectedUid);
        long recoveryReady = android.os.SystemClock.elapsedRealtimeNanos();
        int optionIndex = cmd.size();
        cmd.addAll(args.subList(1,args.size()));
        long deadline=android.os.SystemClock.elapsedRealtime()+5000;
        while(!new File(session,"wayland-0").exists() || !new File(session,"droiddeck-display-buffers").exists()){
            if(android.os.SystemClock.elapsedRealtime()>deadline) throw new IOException("Wayland 服务启动超时");
            Thread.sleep(15);
        }
        var accountLaunch = new SpaceAccounts(space).launch();
        ProcessBuilder pb=new ProcessBuilder(cmd).directory(new File(accountLaunch.cwd())).redirectErrorStream(true);
        var env=pb.environment();
        env.clear();
        for(String entry:accountLaunch.environment()){
            int eq=entry.indexOf('=');
            if(eq>0)env.put(entry.substring(0,eq),entry.substring(eq+1));
        }
        if (expectedUid > 0 && !Long.toString(expectedUid).equals(env.get("NG_UID")))
            throw new IOException("空间的默认普通用户已变更，请重新打开应用");
        env.put("DDNATV_REAL_EXE",executable);
        String binds = space.systemBinds();
        binds += "|" + session.getPath() + ":" + GUEST_DISPLAY
                + "|" + driver.getPath() + ":" + GUEST_GRAPHICS;
        if (gtk != null) binds += "|" + gtk + ":" + GUEST_PIXBUF;
        env.put("LD_LIBRARY_PATH",libs);
        String suffix = space.id().distribution() + "-" + space.id().number();
        boolean scoped = render.scoped() || nestedRuntime || (trace && !x11 && space.context().getPackageName().equals("dev.asl.ng.acceptance")
                && new File(space.context().getCacheDir(), "qa-scoped-" + suffix).isFile());
        boolean ordinaryNetwork = !scoped;
        if (scoped) binds = resources.scopedPciView(session) + binds;
        // accountLaunch 已按空间准备网络端点、语言和时区。沿用同一次启动的
        // 结果，避免再做一次跨进程端点查询和语言目录扫描。隔离子树仍移除端点。
        if (!ordinaryNetwork) env.remove("NG_TUN_AUTO");
        env.put("LD_PRELOAD", (ordinaryNetwork && !x11 ? space.networkLibraries() : "")
                + space.sessionPreload(scoped));
        File driverWayland = new File(lib, "libwayland-client.so.0");
        if (!scoped && !x11 && !space.isUbuntu() && driverWayland.isFile()) {
            // Keep the shared ICD paired with the client protocol ABI it was built against.
            env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + driverWayland.getPath());
        }
        if (trace && new File(target).getName().equals("vkcube")) {
            File resizeTrace = new File(space.sharedGraphicsDirectory(), "qa-vk-resize.so");
            if (resizeTrace.isFile()) env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + resizeTrace.getPath());
        }
        long uid = Long.parseLong(env.getOrDefault("NG_UID", "0"));
        boolean needsX11Ipc = false;
        if (x11) {
            env.put("NG_X11_DPI", Integer.toString(dpi));
            // X11 的 GTK 客户端二次 exec 会重设 LD_LIBRARY_PATH，覆盖加载器的
            // 私有目录。客体绝对 RUNPATH 无法直接解析，导致延迟加载 libpulse
            // 时缺少 libpulsecommon，未检查函数指针的调用方会崩溃（退出 139）。
            // 仅在客户端追加已发现的客体目录，不改变 XWayland 和 IBus 的库优先级。
            env.put("NG_X11_PRIVATE_LIBS", privateLibraries.guestSuffix());
            var preload = new java.util.ArrayList<String>();
            if (ordinaryNetwork) {
                binds += "|" + space.tunLibrary() + ":/run/ng-tun.so";
                preload.add("/run/ng-tun.so");
                binds += "|" + space.interfaceLibrary() + ":/run/ng-interfaces.so";
                preload.add("/run/ng-interfaces.so");
            }
            // 普通 glibc 客户端会用 ftok 和本地套接字找到同用户的单实例服务。
            // 新一批会话避开上次异常退出的端点，保留显式 TMPDIR 和受监督会话的语义。
            if (!scoped && uid > 0 && !MuslBridge.required(space.guestRoot().toPath())
                    && "/tmp".equals(env.getOrDefault("TMPDIR", "/tmp"))) {
                binds += "|" + space.context().getApplicationInfo().nativeLibraryDir + "/libng-sysv.so:/run/ng-sysv.so";
                preload.add("/run/ng-sysv.so");
                needsX11Ipc = true;
                // 避免随应用打包的旧 libm 抢先于与系统 libc 配套的数学库。
                for (String base : java.util.List.of("/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib")) {
                    String math = base + "/libm.so.6";
                    if (GuestFiles.lookup(space, math, true) != null) {
                        preload.add(math);
                        break;
                    }
                }
            }
            if (!preload.isEmpty()) env.put("NG_X11_LIBRARIES", String.join(":", preload));
            var qt = PrivateQt.detect(program);
            if (qt != null) {
                env.put("NG_QT_XCB", "1");
                String freeType = qt.systemFreeType(space);
                if (freeType != null) env.put("NG_QT_FREETYPE", freeType);
                android.util.Log.i("NGFusion", "private Qt xcb, guest FreeType=" + (freeType != null));
            }
            if (inputSocket != null) env.put("ASL_IBUS_SOCKET", inputSocket);
        }
        if (uid != 0)
            resources.runtime = GuestRuntimeDirectory.create(space, uid, Long.parseLong(env.get("NG_GID")));
        env.put("XDG_RUNTIME_DIR", resources.runtime == null ? GUEST_DISPLAY : resources.runtime.path);
        env.put("WAYLAND_DISPLAY", resources.runtime == null ? "wayland-0" : GUEST_DISPLAY + "/wayland-0");
        env.put("XDG_SESSION_TYPE","wayland");
        if (hasGtk) {
            if (gtk != null) env.put("NG_GTK_PIXBUF", GUEST_PIXBUF);
            if (!x11 && gtk != null) {
                env.put("GDK_PIXBUF_MODULE_FILE", GUEST_PIXBUF + "/loaders.cache");
                String inputModule = "/usr/lib/aarch64-linux-gnu/gtk-3.0/3.0.0/immodules/im-wayland.so";
                // Wayland 父进程可能派生 GDK_BACKEND=x11 的网页进程。强制继承
                // im-wayland 会在文本框聚焦时对空代理调用 wl_proxy_get_version。
                // 优先沿用发行版模块表，由 GTK 按实际 GdkDisplay 选输入上下文。
                // 精简镜像没有模块表时仅补充发现路径，不强制后代使用该模块。
                if (inside(inputModule).isFile() &&
                        !inside("/usr/lib/aarch64-linux-gnu/gtk-3.0/3.0.0/immodules.cache").isFile()) {
                    File cache = new File(session, "gtk-wayland-immodules.cache");
                    Files.writeString(cache.toPath(), "\"" + inputModule
                            + "\"\n\"wayland\" \"Wayland\" \"gtk30\" \"/usr/share/locale\" \"\"\n");
                    env.put("GTK_IM_MODULE_FILE", GUEST_DISPLAY + "/" + cache.getName());
                }
                env.put("XDG_DATA_DIRS", GUEST_PIXBUF + ":/usr/local/share:/usr/share");
                if (!scoped) env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + gtk + "/libgdk_pixbuf-2.0.so.0");
            }
        }
        env.put("NG_WAYLAND_GRALLOC_DIR", GUEST_DISPLAY);
        env.put("NG_WSI_FIFO_IMAGES","5");
        env.put("MESA_VK_WSI_PRESENT_MODE","fifo");
        var profile = driverLease.getProfile();
        boolean software = "software".equals(profile.getId());
        if (trace) android.util.Log.i("NGGraphics", "driver=" + profile.getId()
                + " node=" + (software ? "none" : profile.getRenderDevice()));
        String vulkan = GUEST_GRAPHICS + "/" + profile.getVulkanIcd();
        String egl = GUEST_GRAPHICS + "/egl.json";
        if (scoped) {
            // Expose only the leased manifests at the standard data locations.
            // Nothing in the distribution's /usr/share is installed or overwritten.
            File vendor = new File(driver, "egl.json");
            if (Files.isRegularFile(vendor.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                    !Files.exists(inside(EGL_MANIFEST).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                binds += "|" + vendor + ":" + EGL_MANIFEST;
                egl = EGL_MANIFEST;
            }
            File source = new File(driver, profile.getVulkanIcd());
            if (!software && profile.getPackagedIcd() == null &&
                    Files.isRegularFile(source.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                    source.length() <= 16384 &&
                    !Files.exists(inside(VK_MANIFEST).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                var manifest = new org.json.JSONObject(Files.readString(source.toPath()));
                var icd = manifest.getJSONObject("ICD");
                String path = icd.getString("library_path");
                if (path.matches("[.]/lib/lib[A-Za-z0-9_-]+[.]so([.][0-9]+)*")) {
                    // In the standard location, the original relative path would
                    // point into /usr/share. Resolve by the leased library name.
                    icd.put("library_path", new File(path).getName());
                    resources.manifest = Files.createTempFile(session.toPath(), "icd-", ".json");
                    Files.writeString(resources.manifest, manifest.toString());
                    binds += "|" + resources.manifest + ":" + VK_MANIFEST;
                    vulkan = VK_MANIFEST;
                }
            }
        }
        File packagedIcd = null;
        // Manet 和 Turnip 都复用共享 Mesa，客体只看见本次选择的独立 ICD 清单。
        // 受监督进程要能从标准目录发现它，不允许占用发行版已有的同名文件。
        if (profile.getPackagedIcd() != null) {
            packagedIcd = new File(space.context().getApplicationInfo().nativeLibraryDir, profile.getPackagedIcd());
            if (!Files.isRegularFile(packagedIcd.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                throw new IOException(profile.getId() + " 驱动未安装");
            String targetLib = GUEST_GRAPHICS + "/lib/" + packagedIcd.getName();
            binds += "|" + packagedIcd + ":" + targetLib;
            var icd = new org.json.JSONObject().put("api_version", profile.getApiVersion()).put("library_path", targetLib);
            resources.manifest = Files.createTempFile(session.toPath(), profile.getId() + "-", ".json");
            if (scoped && !Files.exists(inside(VK_MANIFEST).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                binds += "|" + resources.manifest + ":" + VK_MANIFEST;
                vulkan = VK_MANIFEST;
            } else {
                vulkan = GUEST_DISPLAY + "/" + resources.manifest.getFileName();
            }
            Files.writeString(resources.manifest, new org.json.JSONObject()
                    .put("file_format_version", "1.0.0").put("ICD", icd).toString());
        }
        if (trace && !scoped) env.put("NG_WSI_DEBUG","1");
        File sessionLibraries = null;
        var request = !render.scoped() ? VideoRequest.AUTO
                : render.chromium() ? VideoRequest.VA_API : VideoRequest.V4L2_M2M;
        var client = clientEnvironment.prepare(request);
        if (!x11 && !scoped && "1".equals(client.get("NG_NESTED_OUTPUT")))
            binds += localDesktopBinds(session, uid);
        // 融合进程不继承 Plasma 桌面环境，Qt 默认调色板会把标题栏绘成蓝色。
        // 只在已安装平台主题时提供默认值，保留应用指定的主题及真实桌面身份。
        if (client.containsKey("NG_FUSION_APPEARANCE") && !client.containsKey("QT_QPA_PLATFORMTHEME")) {
            for (String qtBase : new String[]{"/usr/lib/aarch64-linux-gnu", "/usr/lib64", "/usr/lib"}) {
                if (space.guestPath(qtBase + "/qt6/plugins/platformthemes/KDEPlasmaPlatformTheme6.so").isFile()) {
                    env.putIfAbsent("QT_QPA_PLATFORMTHEME", "kde");
                    break;
                }
            }
        }
        // Plasma 登录后才有 XWayland 的 DISPLAY 和授权文件。仅为本次嵌套
        // 桌面提供现有的 IBus 桥，保留原生 Wayland 的输入法选择。
        if (!x11 && !scoped && uid > 0 && "1".equals(client.get("NG_NESTED_OUTPUT"))
                && client.containsKey("ASL_IBUS_SOCKET") && space.guestPath("/usr/bin/ibus-daemon").canExecute()) {
            space.installInputBridge(session);
            env.put("IBUS_ADDRESS", "unix:abstract=" + client.get("ASL_IBUS_SOCKET") + "-bus");
            env.put("XMODIFIERS", "@im=ibus");
            // Qt 5 的 xcb 插件不一定选择 XIM。Qt 6.7+ 优先保留原生 Wayland。
            env.putIfAbsent("QT_IM_MODULES", "wayland;ibus");
            env.putIfAbsent("QT_IM_MODULE", "ibus");
        }
        // 到这里才能区分整桌面 X11 和普通融合窗口，延后选择 IPC 租约。
        if (needsX11Ipc) {
            resources.ipc = GuestIpcDirectory.acquire(space, Math.toIntExact(uid), Integer.parseInt(env.get("NG_GID")),
                    "1".equals(client.get("NG_X11_DESKTOP")));
            env.put("NG_X11_TMP", resources.ipc.path);
        }
        // 嵌套桌面本身使用 Wayland，但会在桌面内再启动 XWayland 和依赖
        // ftok/semop 的 Qt 辅助进程。它们绕过了上面的 X11 启动脚本。
        // 与 X11 整桌面共用同空间同用户的 IPC 租约，不能让运行时目录和临时目录
        // 共用生命周期。保留自定义临时目录和受监督树的 IPC 语义。
        if (!x11 && !scoped && uid > 0 && resources.runtime != null
                && "1".equals(client.get("NG_NESTED_OUTPUT"))
                && !client.containsKey("TMPDIR") && "/tmp".equals(env.getOrDefault("TMPDIR", "/tmp"))
                && !MuslBridge.required(space.guestRoot().toPath())) {
            resources.ipc = GuestIpcDirectory.acquire(space, Math.toIntExact(uid), Integer.parseInt(env.get("NG_GID")), true);
            env.put("TMPDIR", resources.ipc.path);
            // 初始动态加载器早于路径钩子，不能在这里使用 /run 中的客体别名。
            String sysv = space.context().getApplicationInfo().nativeLibraryDir + "/libng-sysv.so";
            env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + sysv);
        }
        // 嵌套合成器要从 linux-dmabuf 的 dev_t 反查可用节点。只有此类会话需要
        // kbase 或 KGSL 设备发现，不能影响软件选择、隔离进程或 X11 客户端。
        if (!x11 && !scoped && !software && "1".equals(client.get("NG_NESTED_OUTPUT"))
                && ("/dev/mali0".equals(profile.getRenderDevice()) || "/dev/kgsl-3d0".equals(profile.getRenderDevice()))) {
            File provider = new File(space.context().getApplicationInfo().nativeLibraryDir, "libngrendernode.so");
            if (!provider.isFile()) throw new IOException("缺少渲染节点兼容组件");
            env.merge("LD_PRELOAD", provider.getPath(), (first, second) -> first + ":" + second);
            env.put("NG_WAYLAND_RENDER_DEVICE", profile.getRenderDevice());
            // 嵌套合成器直接分配 GBM 输出，不经过普通窗口的 WSI。仅为同一
            // 硬件会话提供可选 gralloc 分配，未匹配的布局继续使用原始 BO。
            File gbm = new File(space.context().getApplicationInfo().nativeLibraryDir, "libnggbm.so");
            if (gbm.isFile()) env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + gbm.getPath());
            if (trace && space.context().getPackageName().equals("dev.asl.ng.acceptance"))
                env.put("NG_GBM_TRACE", "1");
            libs = resources.pairedLibraries(space.context().getCodeCacheDir(), lib, libs);
            // 共享 GBM/GLX 静态带入了旧版 XML_* 全局符号，Qt 插件还会加载
            // 发行版的动态 Expat。交叉调用两套解析器会在 XML_ParserFree 崩溃。
            // 让同一加载器优先绑定客体实现，保留 D-Bus 所需的版本化符号。
            if (resources.paired != null && new File(lib, "libexpat.so.1").isFile()) {
                env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":libexpat.so.1");
            }
            env.put("LD_LIBRARY_PATH", libs);
            pb.command().set(pb.command().indexOf("--library-path") + 1, libs);
        }
        if (x11) {
            // 早期共享组件曾依赖 remainderf@GLIBC_2.43。构建时已限制符号版本，
            // 仍需兼容旧组件和发行版之间其他依赖差异。
            // 整桌面不需要多窗口重定向，优先使用客体自带的 Xwayland 及其配套库。
            // 融合窗口仍需共享组件的 rootless 协议，不能改用原版服务器。
            String server = null;
            if ("1".equals(client.get("NG_X11_DESKTOP"))) {
                for (String path : List.of("/usr/bin/Xwayland", "/usr/libexec/Xwayland")) {
                    if (space.hasExecutable(path)) { server = path; break; }
                }
            }
            if (server == null) {
                binds += "|" + space.sharedXWayland().getPath() + ":/opt/ng-shared-xwayland";
                server = "/opt/ng-shared-xwayland/Xwayland";
            }
            env.put("NG_X11_SERVER", server);
        }
        env.put("DDNATV_BINDS", space.bindHostname(env, space.withHostDiscovery(binds)));
        // ld.so 在二次 exec 中也要能找到发行版库。之前只有视频桥携带 fallback
        // 时才补齐 /usr/lib64 等路径，使用系统 FFmpeg 的桌面反而会在加载时退出 127。
        String guestLibraryPath = (gtk != null ? GUEST_PIXBUF + ":" : "") + GUEST_GRAPHICS + "/lib"
                + ":/usr/lib/aarch64-linux-gnu:/usr/lib64:/usr/lib" + privateLibraries.guestSuffix();
        if (scoped && !software && profile.getRenderProvider() != null) {
            var provider = resources.provider(session, space.context(), profile.getRenderProvider());
            libs = provider + ":" + libs;
            guestLibraryPath = GUEST_DISPLAY + "/" + provider.getFileName() + ":" + guestLibraryPath;
            env.put("LD_LIBRARY_PATH", libs);
            pb.command().set(pb.command().indexOf("--library-path") + 1, libs);
        }
        for (var entry : client.entrySet()) {
            // 嵌套桌面客户端由宿主重新启动。只允许调用方选用本次会话的固定工具目录，
            // 保留普通用户原 PATH，不接受任意宿主路径，不向管理进程注入工具。
            if ("NG_SESSION_BIN".equals(entry.getKey())) {
                if (uid > 0 && "1".equals(entry.getValue()) &&
                        Files.isDirectory(session.toPath().resolve("bin"), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    env.put("PATH", GUEST_DISPLAY + "/bin:" + env.get("PATH"));
                continue;
            }
            if ("NG_NESTED_OUTPUT".equals(entry.getKey())) continue;
            String value = entry.getValue();
            if ("WAYLAND_DISPLAY".equals(entry.getKey()) && value.matches("/tmp/asl-kde\\.[a-zA-Z0-9]{8}/wayland-[0-9]+")) {
                // Nested clients negotiate buffers with the guest compositor.
                // The direct Android allocator belongs to the outer display only.
                env.remove("NG_WAYLAND_GRALLOC_DIR");
                env.put("WAYLAND_DISPLAY", value);
            } else if ("LD_LIBRARY_PATH".equals(entry.getKey())) {
                // Only a host-staged directory in this session may extend the private loader path.
                File extension = new File(value).getCanonicalFile();
                if (!extension.isDirectory() || extension.getPath().contains(":")
                        || extension.equals(session.getCanonicalFile())
                        || !extension.toPath().startsWith(session.getCanonicalFile().toPath()))
                    throw new IOException("会话驱动路径无效");
                sessionLibraries = extension;
                String search = extension.getPath() + ":" + libs;
                String guestExtension = GUEST_DISPLAY + "/" + session.getCanonicalFile().toPath().relativize(extension.toPath());
                String guestSearch = guestExtension + ":" + guestLibraryPath;
                // Optional dependencies follow the guest's own libraries. Use the
                // same order for the initial ELF and for subsequent guest execs.
                File fallback = new File(extension, "fallback");
                if (fallback.isDirectory()) {
                    if (!fallback.equals(fallback.getCanonicalFile()))
                        throw new IOException("会话驱动依赖目录无效");
                    search += ":" + fallback.getPath();
                    guestSearch += ":" + guestExtension + "/fallback";
                }
                pb.command().set(pb.command().indexOf("--library-path") + 1, search);
                env.put("LD_LIBRARY_PATH", search);
                if (scoped) env.put("NG_GUEST_LIBRARY_DIRS", guestSearch);
            } else {
                env.putIfAbsent(entry.getKey(), value.startsWith(session.getPath() + "/")
                        ? GUEST_DISPLAY + value.substring(session.getPath().length()) : value);
            }
        }
        if (uid > 0 && "1".equals(client.get("NG_SESSION_BIN")) && client.containsKey("WAYLAND_DISPLAY")) {
            String data = DesktopSession.dataDirs(client.get("WAYLAND_DISPLAY"), env.get("XDG_DATA_DIRS"));
            if (data != null) env.put("XDG_DATA_DIRS", data);
            if (Files.isExecutable(session.toPath().resolve("client-bin/xdg-open")) &&
                    space.hasExecutable("/usr/bin/xdg-open"))
                env.put("PATH", GUEST_DISPLAY + "/client-bin:" + env.get("PATH"));
        }
        // 客体浏览器的子进程也要能解析原版驱动及发行版库。以前只有视频桥提供
        // LD_LIBRARY_PATH 时才生成客体搜索路径，未使用视频桥的启动会丢失它。
        // 保留有视频组件时协商的搜索顺序；此处绝不将宿主路径写进客体环境。
        if (scoped) env.putIfAbsent("NG_GUEST_LIBRARY_DIRS", guestLibraryPath);
        // 等客户端交接完环境再补缺省项，避免先写入的硬件选择挡住显式软件请求。
        String cpuIcd = null;
        if (software) {
            for (String name : List.of("lvp_icd.json", "lvp_icd.aarch64.json")) {
                String path = "/usr/share/vulkan/icd.d/" + name;
                if (GuestFiles.lookup(space, path, true) != null) {
                    cpuIcd = path;
                    break;
                }
            }
        }
        env.putIfAbsent("__EGL_VENDOR_LIBRARY_FILENAMES", egl);
        env.putIfAbsent("LIBGL_DRIVERS_PATH", GUEST_GRAPHICS + "/lib/dri");
        env.putIfAbsent("GBM_BACKENDS_PATH", GUEST_GRAPHICS + "/lib/gbm");
        boolean softwareGl = RenderDefaults.apply(env, args, software, cpuIcd, vulkan, profile.getGallium());
        if (render.scoped() && !render.chromium() && "zink".equals(env.get("NG_DEFAULT_GALLIUM")))
            env.put("NG_HELPER_GALLIUM_AUTO", "zink");
        // VA 桥要核对传入设备的真实 rdev。显示控制器和渲染节点可能并存，
        // 因此只传当前会话已选中的硬件节点，不能用客体提供的环境值代替。
        env.remove("ASL_VA_RENDER_DEVICE");
        // 只有客体真正选择了这次租约的 ICD 才创建服务，显式的软件渲染和应用自带
        // 的 Vulkan 驱动不需要 vtest。关闭或启动失败由 RenderResources 统一回收。
        if (profile.getVenusDriver() != null && !softwareGl && vulkan.equals(env.get("VK_ICD_FILENAMES"))) {
            resources.venus = dev.asl.ng.driver.venus.VenusSession.open(
                    space.context().getApplicationInfo().nativeLibraryDir, session, GUEST_DISPLAY, env,
                    profile.getVenusDriver(), x11, trace);
        }
        boolean videoDevice = sessionLibraries != null && !softwareGl && profile.getRenderDevice() != null;
        if (videoDevice)
            env.put("ASL_VA_RENDER_DEVICE", profile.getRenderDevice());
        // 仅独立包显式采集当前空间的 VA 生命周期。核对首次导出和首次
        // 解码的先后关系时用，普通播放不打印逐帧日志，也不改变租约语义。
        if (videoDevice && "dev.asl.ng.acceptance".equals(space.context().getPackageName())
                && new File(space.context().getCacheDir(), "qa-va-trace-" + suffix).isFile()) {
            env.put("ASL_VA_TRACE_SURFACE", "1");
            env.put("ASL_VA_TRACE_RAW", "1");
        }
        // 软件模式不应套用共享 Mesa 的默认 Mali 设备，尤其是在另一类 GPU 上。
        render.configure(pb.command(), optionIndex, env, profile, videoDevice, softwareGl);
        LinuxSpace.mapAudioEndpoint(env);
        var policy = GuestExecution.Isolation.INHERIT;
        if (scoped) {
            policy = GuestExecution.Isolation.SCOPED_CHILDREN;
            String input = inputDirectory(args);
            if (input != null) env.put("NG_INPUT_DIRECTORY", input);
            // Only host-selected directories may extend this session's Landlock rules.
            env.keySet().removeIf(key -> key.startsWith("NG_SESSION_"));
            env.put("NG_SESSION_DISPLAY", session.getCanonicalPath());
            // 无 setuid 助手的 Chromium 桌面包可能同时启动静态 CLI。
            // 在受限子域注册目录审计，防止静态 ELF 的监听器与之冲突。
            if (render.embedded()) {
                String bundle = target.substring(0, target.lastIndexOf('/') + 1);
                if (GuestFiles.lookup(space, bundle + "chrome-sandbox", true) == null
                        && GuestFiles.lookup(space, bundle + "resources/app.asar", true) != null)
                    env.put("NG_SESSION_CHILD_AUDIT", "1");
            }
            env.put("NG_SESSION_DRIVER", driver.getCanonicalPath());
            // 独立打包的 ICD 不在图形组件目录内。只读映射与会话授权必须使用同一个
            // 宿主文件，否则桌面能加载，受监督客户端却会在 vkCreateInstance 时回退。
            if (packagedIcd != null) env.put("NG_SESSION_ICD", packagedIcd.getCanonicalPath());
            if (profile.getRenderDevice() != null) env.put("NG_SESSION_RENDER_NODE", profile.getRenderDevice());
            // 受监督的直连 Wayland 客户端可在 GBM 设备创建时申请当前会话的
            // 显示缓冲。嵌套客户端交给客体合成器，软件渲染不创建硬件租约。
            env.remove("NG_GBM_DEVICE_CHANNEL");
            env.remove("NG_WAYLAND_RENDER_DEVICE");
            if (!x11 && !softwareGl && profile.getGbmDeviceChannel()
                    && GUEST_DISPLAY.equals(env.get("NG_WAYLAND_GRALLOC_DIR"))
                    && !client.containsKey("WAYLAND_DISPLAY")) {
                File gbm = new File(space.context().getApplicationInfo().nativeLibraryDir, "libnggbm.so");
                if (gbm.isFile()) {
                    env.put("NG_SESSION_GBM", gbm.getCanonicalPath());
                    env.put("NG_WAYLAND_RENDER_DEVICE", profile.getRenderDevice());
                    env.put("NG_GBM_DEVICE_CHANNEL", "1");
                }
            }
            // 不同 ICD 的默认分配器不同。错误的堆会使 BO 只能在进程内使用，
            // 直到第一次跨进程导出才报 EPERM。权限路径仅取自 APK 内的驱动清单。
            String heap = software ? null : profile.getDmaHeap();
            if (heap != null) env.put("NG_SESSION_DMA_HEAP", heap);
            if (sessionLibraries != null) env.put("NG_SESSION_CODEC", sessionLibraries.getPath());
            if (gtk != null) env.put("NG_SESSION_PIXBUF", new File(gtk).getCanonicalPath());
        } else if (trace && new File(space.context().getCacheDir(), "qa-tree-" + suffix).isFile()) {
            policy = GuestExecution.Isolation.MANAGED_TREE;
        }
        GuestExecution.Command guest = GuestExecution.start(space.context(), pb, resources, policy);
        if (trace) {
            long launched = android.os.SystemClock.elapsedRealtimeNanos();
            android.util.Log.i("NGStartTiming", "space=" + space.id() + " app=" + args.get(0)
                    + " driver=" + profile.getId() + " mesaBundle=" + driver.getName()
                    + " spaceUs=" + (spaceReady - launchStarted) / 1000
                    + " librariesUs=" + (librariesReady - spaceReady) / 1000
                    + " driverUs=" + (driverReady - spaceReady) / 1000
                    + " pathsUs=" + (pathsReady - driverReady) / 1000
                    + " gtkUs=" + (librariesReady - pathsReady) / 1000
                    + " commandUs=" + (recoveryReady - librariesReady) / 1000
                    + " sessionUs=" + (launched - librariesReady) / 1000);
        }
        return guest;
    }

    private static String scriptInterpreter(GuestFiles.Regular file) throws IOException {
        String prefix = new String(file.readPrefix(64), java.nio.charset.StandardCharsets.US_ASCII);
        return prefix.startsWith("#!") ? prefix.substring(2).split("\n", 2)[0].strip() : "";
    }
}
