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
    private final boolean manet;

    public Fusion(LinuxSpace space) {
        this(space, ComponentVersions.DriverPolicy.FOLLOW_BUNDLED);
    }

    public Fusion(LinuxSpace space, ComponentVersions.DriverPolicy driverPolicy) {
        this(space, driverPolicy, false);
    }

    public Fusion(LinuxSpace space, ComponentVersions.DriverPolicy driverPolicy, boolean manet) {
        this.manet = manet;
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
                && GuestFiles.lookup(space, dir + "chrome-sandbox", true) != null;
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
                    resolve(args.get(0));
                    boolean x11 = "x11".equalsIgnoreCase(fields.get("X-ASL-Backend"))
                        || List.of("xterm", "uxterm").contains(new File(args.get(0)).getName());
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
        if [[ "$0" == ng-x11-session ]]; then export NG_UNIX_SESSION=$$; fi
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
        mkdir -p /tmp/.X11-unix
        ASL_XWAYLAND_ROOTLESS_XDG=1 ASL_XWAYLAND_KEEP_HOST_SIZE=1 \
          /opt/ng-shared-xwayland/Xwayland -rootless -shm -noreset -nolisten tcp -dpi "$NG_X11_DPI" \
          -auth "$XAUTHORITY" -displayfd 3 3>"$ready" &
        server=$!
        await_ready "$server" "$ready"
        read -r number < "$ready"
        export DISPLAY=":$number" GDK_BACKEND=x11 XDG_SESSION_TYPE=x11
        /opt/ng-shared-xwayland/redirect > "$ready.redirect" &
        redirect=$!
        await_ready "$redirect" "$ready.redirect"
        grep -q '^ASL_REDIRECT_READY$' "$ready.redirect"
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
        if [[ -n "${NG_GTK_PIXBUF:-}" ]]; then
            GDK_PIXBUF_MODULE_FILE="$NG_GTK_PIXBUF/loaders.cache" \
                XDG_DATA_DIRS="$NG_GTK_PIXBUF:${XDG_DATA_DIRS:-/usr/local/share:/usr/share}" \
                LD_LIBRARY_PATH="$NG_GTK_PIXBUF${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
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

    private static void writeXAuthority(File directory) throws IOException {
        byte[] cookie = new byte[16];
        new java.security.SecureRandom().nextBytes(cookie);
        byte[] protocol = "MIT-MAGIC-COOKIE-1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try (var record = new DataOutputStream(new FileOutputStream(new File(directory, "authority")))) {
            writeXAuthorityRecord(record, 65535, new byte[0], protocol, cookie);
            byte[] hostname = android.system.Os.uname().nodename.getBytes(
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

    /** Own the relocated manifest for exactly as long as this driver lease. */
    private static final class RenderResources implements Closeable {
        final ComponentVersions.DriverLease driver;
        java.nio.file.Path manifest;
        GuestRuntimeDirectory runtime;

        RenderResources(ComponentVersions.DriverLease driver) { this.driver = driver; }

        @Override public void close() throws IOException {
            try (var release = driver; var directory = runtime) {
                if (manifest != null) Files.deleteIfExists(manifest);
            }
        }
    }

    public GuestExecution.Command start(List<String> args, File session, boolean trace, boolean x11,
            String inputSocket, int dpi, long expectedUid, SessionEnvironment clientEnvironment) throws Exception {
        long launchStarted = android.os.SystemClock.elapsedRealtimeNanos();
        space.prepare();
        long spaceReady = android.os.SystemClock.elapsedRealtimeNanos();
        var resources = new RenderResources(ComponentVersions.acquireDriver(space.context(), space.id(), driverPolicy));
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
        var driverLease = resources.driver;
        File driver = driverLease.getDirectory();
        if (x11 && inputSocket != null) {
            try { space.prepareX11Input(); }
            catch (IOException error) { android.util.Log.w("NGInput", "Could not install IBus input component", error); }
        }
        var program = resolve(args.get(0));
        String target = program.resolvedPath();
        String launcher=space.launch().executable();
        String lib=driver+"/lib";
        String guestLibraries = root + "/usr/lib/aarch64-linux-gnu:" + root + "/usr/lib64:" + root + "/usr/lib";
        String libs = space.isUbuntu() ? lib + ":" + guestLibraries : guestLibraries + ":" + lib;
        File pulseLibraries = inside("/usr/lib/aarch64-linux-gnu/pulseaudio");
        if (pulseLibraries.isDirectory()) libs += ":" + pulseLibraries.getPath();
        File proxyLibraries = inside("/usr/lib/aarch64-linux-gnu/libproxy");
        if (proxyLibraries.isDirectory()) libs += ":" + proxyLibraries.getPath();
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
        File xwayland = x11 ? space.sharedXWayland() : null;
        if (x11) {
            File authority = Files.createTempDirectory(session.toPath(), "x11-").toFile();
            writeXAuthority(authority);
            if (inputSocket != null) space.installInputBridge(session);
            Files.writeString(new File(authority, "xresources").toPath(),
                    "Xft.dpi: " + dpi + "\nXTerm*selectToClipboard: true\n"
                    + "XTerm*faceName: monospace:lang=zh-cn\n");
            cmd.addAll(List.of("--noprofile", "--norc", "-c"));
            // A private kernel session identifies the ordinary-user X11
            // clients and their IM daemon without trusting an Android UID alone.
            if (inputSocket != null && inside("/usr/bin/setsid").canExecute()) {
                cmd.addAll(List.of("exec /usr/bin/setsid /bin/bash --noprofile --norc -c \"$@\"",
                        "ng-x11", X11_SESSION, "ng-x11-session"));
            } else {
                cmd.addAll(List.of(X11_SESSION, "ng-x11"));
            }
            cmd.add(GUEST_DISPLAY + "/" + authority.getName());
            cmd.add(target);
        } else if (interpreter.equals("/bin/bash") || interpreter.equals("/usr/bin/bash")) {
            cmd.add(target);
        } else if (guestExec) {
            cmd.addAll(List.of("--noprofile", "--norc", "-c", "exec \"$@\"", "ng-launch", target));
        }
        // Browser isolation and device negotiation must not depend on QA tracing.
        var render = RenderLaunch.forCommand(args, driverLease, !x11);
        if (!render.scoped() && !x11 && isElectronRuntime(program)
                && new File(driver, "lib/libng-render.so.1").isFile())
            render = new RenderLaunch(true, true);
        if (render.scoped()) space.recoverBeforeScopedLaunch(expectedUid);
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
        if (xwayland != null) binds += "|" + xwayland.getPath() + ":/opt/ng-shared-xwayland";
        env.put("LD_LIBRARY_PATH",libs);
        String suffix = space.id().distribution() + "-" + space.id().number();
        boolean scoped = render.scoped() || (trace && !x11 && space.context().getPackageName().equals("dev.asl.ng.acceptance")
                && new File(space.context().getCacheDir(), "qa-scoped-" + suffix).isFile());
        env.put("LD_PRELOAD", space.sessionPreload(scoped));
        File driverWayland = new File(lib, "libwayland-client.so.0");
        if (!scoped && !x11 && !space.isUbuntu() && driverWayland.isFile()) {
            // Keep the shared ICD paired with the client protocol ABI it was built against.
            env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + driverWayland.getPath());
        }
        if (trace && new File(target).getName().equals("vkcube")) {
            File resizeTrace = new File(space.sharedGraphicsDirectory(), "qa-vk-resize.so");
            if (resizeTrace.isFile()) env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + resizeTrace.getPath());
        }
        if (x11) {
            env.put("NG_X11_DPI", Integer.toString(dpi));
            if (inputSocket != null) env.put("ASL_IBUS_SOCKET", inputSocket);
        }
        long uid = Long.parseLong(env.getOrDefault("NG_UID", "0"));
        if (uid != 0)
            resources.runtime = GuestRuntimeDirectory.create(space, uid, Long.parseLong(env.get("NG_GID")));
        env.put("XDG_RUNTIME_DIR", resources.runtime == null ? GUEST_DISPLAY : resources.runtime.path);
        space.applyLocale(env);
        env.put("WAYLAND_DISPLAY", resources.runtime == null ? "wayland-0" : GUEST_DISPLAY + "/wayland-0");
        env.put("XDG_SESSION_TYPE","wayland");
        if (hasGtk) {
            if (gtk != null) env.put("NG_GTK_PIXBUF", GUEST_PIXBUF);
            if (!x11 && gtk != null) {
                env.put("GDK_PIXBUF_MODULE_FILE", GUEST_PIXBUF + "/loaders.cache");
                String inputModule = "/usr/lib/aarch64-linux-gnu/gtk-3.0/3.0.0/immodules/im-wayland.so";
                if (inside(inputModule).isFile()) {
                    File cache = new File(session, "gtk-wayland-immodules.cache");
                    Files.writeString(cache.toPath(), "\"" + inputModule
                            + "\"\n\"wayland\" \"Wayland\" \"gtk30\" \"/usr/share/locale\" \"\"\n");
                    env.put("GTK_IM_MODULE_FILE", GUEST_DISPLAY + "/" + cache.getName());
                    env.put("GTK_IM_MODULE", "wayland");
                }
                env.put("XDG_DATA_DIRS", GUEST_PIXBUF + ":/usr/local/share:/usr/share");
                if (!scoped) env.put("LD_PRELOAD", env.get("LD_PRELOAD") + ":" + gtk + "/libgdk_pixbuf-2.0.so.0");
            }
        }
        env.put("NG_WAYLAND_GRALLOC_DIR", GUEST_DISPLAY);
        env.put("NG_WSI_FIFO_IMAGES","5");
        env.put("MESA_VK_WSI_PRESENT_MODE","fifo");
        var profile = driverLease.getProfile();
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
            if (Files.isRegularFile(source.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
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
        if (manet) {
            File library = new File(space.context().getApplicationInfo().nativeLibraryDir, "libvulkan_manet.so");
            if (!library.isFile()) throw new IOException("Manet 驱动未安装");
            String targetLib = GUEST_GRAPHICS + "/lib/libvulkan_manet.so";
            binds += "|" + library + ":" + targetLib;
            var icd = new org.json.JSONObject().put("api_version", "1.4.363").put("library_path", targetLib);
            if (resources.manifest == null) {
                resources.manifest = Files.createTempFile(session.toPath(), "manet-", ".json");
                vulkan = GUEST_DISPLAY + "/" + resources.manifest.getFileName();
            }
            Files.writeString(resources.manifest, new org.json.JSONObject()
                    .put("file_format_version", "1.0.0").put("ICD", icd).toString());
        }
        env.put("DDNATV_BINDS", space.withHostDiscovery(binds));
        env.put("VK_DRIVER_FILES", vulkan);
        env.put("__EGL_VENDOR_LIBRARY_FILENAMES", egl);
        env.put("LIBGL_DRIVERS_PATH", GUEST_GRAPHICS + "/lib/dri");
        env.put("GBM_BACKENDS_PATH", GUEST_GRAPHICS + "/lib/gbm");
        env.put("MESA_LOADER_DRIVER_OVERRIDE",profile.getGallium());
        env.put("GALLIUM_DRIVER", profile.getGallium());
        // Only a helper without a GPU lease may use Mesa's offscreen
        // default. The presentation owner still selects hardware.
        if (render.scoped() && !render.chromium() && "zink".equals(profile.getGallium()))
            env.put("NG_HELPER_GALLIUM_AUTO", profile.getGallium());
        if (trace && !scoped) env.put("NG_WSI_DEBUG","1");
        File sessionLibraries = null;
        var request = !render.scoped() ? VideoRequest.AUTO
                : render.chromium() ? VideoRequest.VA_API : VideoRequest.V4L2_M2M;
        for (var entry : clientEnvironment.prepare(request).entrySet()) {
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
                String guestSearch = guestExtension + ":" + (gtk != null ? GUEST_PIXBUF + ":" : "")
                        + GUEST_GRAPHICS + "/lib";
                if (pulseLibraries.isDirectory()) guestSearch += ":/usr/lib/aarch64-linux-gnu/pulseaudio";
                if (proxyLibraries.isDirectory()) guestSearch += ":/usr/lib/aarch64-linux-gnu/libproxy";
                // Optional dependencies follow the guest's own libraries. Use the
                // same order for the initial ELF and for subsequent guest execs.
                File fallback = new File(extension, "fallback");
                if (fallback.isDirectory()) {
                    if (!fallback.equals(fallback.getCanonicalFile()))
                        throw new IOException("会话驱动依赖目录无效");
                    search += ":" + fallback.getPath();
                    guestSearch += ":/usr/lib/aarch64-linux-gnu:/usr/lib64:/usr/lib:" + guestExtension + "/fallback";
                }
                pb.command().set(pb.command().indexOf("--library-path") + 1, search);
                env.put("LD_LIBRARY_PATH", search);
                if (scoped) env.put("NG_GUEST_LIBRARY_DIRS", guestSearch);
            } else {
                env.putIfAbsent(entry.getKey(), value.startsWith(session.getPath() + "/")
                        ? GUEST_DISPLAY + value.substring(session.getPath().length()) : value);
            }
        }
        render.configure(pb.command(), optionIndex, env, profile, sessionLibraries != null);
        LinuxSpace.mapAudioEndpoint(env);
        var policy = GuestExecution.Isolation.INHERIT;
        if (scoped) {
            policy = GuestExecution.Isolation.SCOPED_CHILDREN;
            String input = inputDirectory(args);
            if (input != null) env.put("NG_INPUT_DIRECTORY", input);
            // Only host-selected directories may extend this session's Landlock rules.
            env.keySet().removeIf(key -> key.startsWith("NG_SESSION_"));
            env.put("NG_SESSION_DISPLAY", session.getCanonicalPath());
            env.put("NG_SESSION_DRIVER", driver.getCanonicalPath());
            env.put("NG_SESSION_RENDER_NODE", profile.getRenderDevice());
            if (profile.getDmaHeap() != null) env.put("NG_SESSION_DMA_HEAP", profile.getDmaHeap());
            if (sessionLibraries != null) env.put("NG_SESSION_CODEC", sessionLibraries.getPath());
            if (gtk != null) env.put("NG_SESSION_PIXBUF", new File(gtk).getCanonicalPath());
        } else if (trace && new File(space.context().getCacheDir(), "qa-tree-" + suffix).isFile()) {
            policy = GuestExecution.Isolation.MANAGED_TREE;
        }
        GuestExecution.Command guest = GuestExecution.start(space.context(), pb, resources, policy);
        if (trace) {
            long launched = android.os.SystemClock.elapsedRealtimeNanos();
            android.util.Log.i("NGStartTiming", "space=" + space.id() + " app=" + args.get(0)
                    + " driver=" + driver.getName()
                    + " spaceUs=" + (spaceReady - launchStarted) / 1000
                    + " librariesUs=" + (librariesReady - spaceReady) / 1000
                    + " sessionUs=" + (launched - librariesReady) / 1000);
        }
        return guest;
    }

    private static String scriptInterpreter(GuestFiles.Regular file) throws IOException {
        String prefix = new String(file.readPrefix(64), java.nio.charset.StandardCharsets.US_ASCII);
        return prefix.startsWith("#!") ? prefix.substring(2).split("\n", 2)[0].strip() : "";
    }
}






