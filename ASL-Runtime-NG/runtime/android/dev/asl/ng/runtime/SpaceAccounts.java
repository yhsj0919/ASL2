package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Guest account selection. Android continues to run the space under the app UID. */
public final class SpaceAccounts {
    public record Account(String name, long uid, long gid, String home, List<Long> groups) {}
    private static final Object ACCOUNT_CHANGES = new Object();
    private static final String IN_PROGRESS = "ng-new-account-";
    private final LinuxSpace space;

    public SpaceAccounts(LinuxSpace space) { this.space = space; }

    public List<Account> ordinary() throws IOException { return accounts(false); }

    public List<Account> unfinished() throws IOException { return accounts(true); }

    private List<Account> accounts(boolean unfinished) throws IOException {
        var groups = Files.readAllLines(space.guestPath("/etc/group").toPath());
        var accounts = new ArrayList<Account>();
        for (String row : Files.readAllLines(space.guestPath("/etc/passwd").toPath())) {
            String[] fields = row.split(":", -1);
            if (fields.length != 7 || !fields[5].startsWith("/") || fields[5].equals("/")
                    || !(fields[6].equals("/bin/bash") || fields[6].equals("/usr/bin/bash")
                    || fields[6].equals("/bin/sh") || fields[6].equals("/usr/bin/sh"))) continue;
            long uid = number(fields[2]), gid = number(fields[3]);
            if (uid < 1000 || uid >= 65534 || gid < 0 || !space.guestPath(fields[5]).isDirectory()) continue;
            boolean pending = fields[4].startsWith(IN_PROGRESS) &&
                    fields[0].matches("[a-z_][a-z0-9_-]{0,31}") &&
                    fields[4].equals(creationTag(fields[0], false));
            if (pending != unfinished) continue;
            var membership = new java.util.LinkedHashSet<Long>();
            for (String group : groups) {
                var parts = group.split(":", -1);
                if (parts.length != 4 || !List.of(parts[3].split(",")).contains(fields[0])) continue;
                long supplemental = number(parts[2]);
                if (supplemental >= 0 && supplemental != gid) membership.add(supplemental);
            }
            accounts.add(new Account(fields[0], uid, gid, fields[5], List.copyOf(membership)));
        }
        return List.copyOf(accounts);
    }

    // Pair the new user's temporary GECOS with a per-attempt nonce. A name
    // collision alone must never allow a retry to change an existing password.
    private java.nio.file.Path creationFile(String name) throws IOException {
        return space.guestPath("/etc").toPath().resolve(".ng-creating-" + name);
    }

    private String creationTag(String name, boolean create) throws IOException {
        var file = creationFile(name);
        if (Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(file) < 80) {
            String saved = Files.readString(file);
            if (saved.matches(IN_PROGRESS + "[a-f0-9-]{36}")) return saved;
        }
        if (!create) return null;
        String tag = IN_PROGRESS + java.util.UUID.randomUUID();
        var tmp = Files.createTempFile(file.getParent(), ".ng-new-", ".tmp");
        try {
            Files.writeString(tmp, tag);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return tag;
    }

    private static long number(String text) {
        try {
            long value = Long.parseLong(text);
            return value >= 0 && value < 0xffffffffL ? value : -1;
        } catch (NumberFormatException invalid) { return -1; }
    }

    private java.nio.file.Path selection() throws IOException {
        return space.guestPath("/etc/.ng-default-user").toPath();
    }

    public Account selected() throws IOException {
        var path = selection();
        if (!Files.isRegularFile(path)) return null;
        String name = Files.readString(path).strip();
        return ordinary().stream().filter(user -> user.name().equals(name)).findFirst()
                .orElseThrow(() -> new IOException("默认普通用户已不可用 · " + name));
    }

    public void select(String name) throws IOException {
        synchronized (ACCOUNT_CHANGES) {
            if (ordinary().stream().noneMatch(user -> user.name().equals(name)))
                throw new IOException("找不到可用的普通用户 · " + name);
            var path = selection();
            var pending = Files.createTempFile(path.getParent(), ".ng-user-", ".tmp");
            try {
                Files.writeString(pending, name + "\n");
                Files.move(pending, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(pending);
            }
        }
    }

    // MUSL-05: 无预建 wheel 的最小镜像也要使用账号工具的同一套写回路径。
    // 安装 sudo 后才创建管理组，避免给只有 doas 的系统引入额外授权。
    public void ensureWheel() throws IOException, InterruptedException {
        synchronized (ACCOUNT_CHANGES) {
            if (Files.readAllLines(space.guestPath("/etc/group").toPath()).stream()
                    .anyMatch(line -> line.startsWith("wheel:"))) return;
            try (var process = space.startAccountTool(List.of("/usr/sbin/groupadd", "-r", "wheel"))) {
                String output = new String(process.output().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                if (!process.await().succeeded()) throw new IOException("创建管理组失败 " + output.strip());
            }
        }
    }

    /** 安装方请求给新账号使用系统管理组。只在该镜像确实带 sudo 时补齐 wheel。 */
    public boolean prepareAdministration(boolean useWheel) throws IOException, InterruptedException {
        // 可执行文件可能仅允许执行（04111）或由 NG 托管，不能以宿主可读性推断。
        try (var task = space.startPackageSetup("command -v sudo >/dev/null || exit 42")) {
            task.output().transferTo(java.io.OutputStream.nullOutputStream());
            var result = task.await();
            if (result.kind() == GuestExecution.Kind.EXITED && result.code() == 42) return false;
            if (!result.succeeded()) throw new IOException("无法确认 sudo 状态");
        }
        if (useWheel) {
            ensureWheel();
            // 仅对初始化请求使用 wheel 的系统补充规则。保留管理员已有规则。
            // 部分最小镜像的包只有 includedir，没有主文件或 root 规则。
            try (var task = space.startPackageSetup("""
                    grep -q '^wheel:' /etc/group
                    if [ ! -e /etc/sudoers ]; then
                        test ! -L /etc/sudoers
                        (umask 0227; printf '%s\\n' 'root ALL=(ALL:ALL) ALL' '@includedir /etc/sudoers.d' > /etc/sudoers)
                    fi
                    if [ ! -d /etc/sudoers.d ]; then mkdir -m 0750 /etc/sudoers.d; fi
                    target=/etc/sudoers.d/80-ng-wheel
                    if [ ! -e "$target" ] && [ ! -L "$target" ]; then
                        rule=$(mktemp /etc/sudoers.d/.ng-wheel.XXXXXX)
                        trap 'rm -f "$rule"' EXIT
                        if [ "$(cat /etc/sudoers)" = '@includedir /etc/sudoers.d' ]; then
                            echo 'root ALL=(ALL:ALL) ALL' >> "$rule"
                        fi
                        echo '%wheel ALL=(ALL:ALL) ALL' >> "$rule"
                        chmod 0440 "$rule"
                        visudo -cf "$rule"
                        mv "$rule" "$target"
                    fi
                    grep -Eq '^[@#]includedir[[:space:]]+/etc/sudoers.d' /etc/sudoers ||
                        echo '@includedir /etc/sudoers.d' >> /etc/sudoers
                    visudo -c
                    """)) {
                String output = new String(task.output().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                if (!task.await().succeeded()) throw new IOException("管理组配置未通过校验 " + output.strip());
            }
        }
        space.prepareInstalledSudo();
        return true;
    }

    private boolean usesWheel() throws IOException {
        var groups = Files.readAllLines(space.guestPath("/etc/group").toPath());
        return groups.stream().anyMatch(line -> line.startsWith("wheel:"))
                && (groups.stream().noneMatch(line -> line.startsWith("sudo:"))
                    || Files.isRegularFile(space.guestPath("/etc/sudoers.d/80-ng-wheel").toPath()));
    }

    private void prepareShadowFiles() throws IOException {
        // Android app UIDs cannot open read-only shadow files for update even for guest root.
        for (String file : List.of("/etc/shadow", "/etc/gshadow", "/etc/shadow-", "/etc/gshadow-")) {
            var path = space.guestPath(file).toPath();
            if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                !Files.getPosixFilePermissions(path, java.nio.file.LinkOption.NOFOLLOW_LINKS).contains(java.nio.file.attribute.PosixFilePermission.OWNER_WRITE)) {
                Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        }
    }

    public void createAndSelect(String name) throws IOException, InterruptedException {
        createAndSelect(name, null);
    }

    public void createAndSelect(String name, String password) throws IOException, InterruptedException {
        createAndSelect(name, password, false);
    }

    public void createAndSelect(String name, String password, boolean administrator) throws IOException, InterruptedException {
        if (administrator && password == null) throw new IOException("管理员必须设置密码");
        if (password != null && (password.isBlank() || password.indexOf('\n') >= 0 ||
                password.indexOf('\r') >= 0 || password.indexOf(0) >= 0))
            throw new IOException("密码不能为空或包含换行");
        if (name == null || "root".equals(name) || !name.matches("[a-z_][a-z0-9_-]{0,31}"))
            throw new IOException("用户名需以小写字母或下划线开头，可含数字和短横线");
        synchronized (ACCOUNT_CHANGES) {
            space.prepare();
            boolean retry = unfinished().stream().anyMatch(user -> user.name().equals(name));
            if (retry && password == null) throw new IOException("请重新输入此用户的密码");
            prepareShadowFiles();
            String group = usesWheel() ? "wheel" : "sudo";
            if (!retry) {
                if (Files.readAllLines(space.guestPath("/etc/passwd").toPath()).stream()
                        .anyMatch(row -> row.startsWith(name + ":")))
                    throw new IOException("用户名已存在 · " + name);
                var add = new ArrayList<>(List.of("/usr/sbin/useradd", "-m", "-U", "-s", space.loginShell()));
                if (password != null) add.addAll(List.of("-c", creationTag(name, true)));
                if (administrator) add.addAll(List.of("-G", group));
                add.add(name);
                try (var command = space.startAccountTool(add)) {
                    String output = new String(command.output().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
                    if (!command.await().succeeded()) throw new IOException("无法创建普通用户 · " + output);
                }
            }
            if (password != null) {
                if (retry) {
                    // shadow-utils may commit passwd before shadow and the private group.
                    var pending = unfinished().stream().filter(user -> user.name().equals(name)).findFirst().orElseThrow();
                    String gid = Long.toString(pending.gid());
                    var groups = Files.readAllLines(space.guestPath("/etc/group").toPath());
                    if (groups.stream().noneMatch(row -> row.matches("[^:]+:[^:]*:" + gid + ":.*"))) {
                        try (var command = space.startAccountTool(List.of("/usr/sbin/groupadd", "-g", gid, name))) {
                            command.output().transferTo(java.io.OutputStream.nullOutputStream());
                            if (!command.await().succeeded()) throw new IOException("无法恢复普通用户的主组");
                        }
                    }
                }
                if (administrator && retry) {
                    try (var command = space.startAccountTool(List.of("/usr/sbin/usermod", "-aG", group, name))) {
                        command.output().transferTo(java.io.OutputStream.nullOutputStream());
                        if (!command.await().succeeded()) throw new IOException("无法加入管理组 " + group);
                    }
                }
                prepareShadowFiles();
                try (var command = space.startAccountTool(List.of("/usr/sbin/chpasswd", "-c", "SHA512"))) {
                    byte[] line = (name + ":" + password + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (var input = command.input()) { input.write(line); }
                    finally { java.util.Arrays.fill(line, (byte)0); }
                    command.output().transferTo(java.io.OutputStream.nullOutputStream());
                    if (!command.await().succeeded()) throw new IOException("密码设置失败，未切换默认账号");
                }
                prepareShadowFiles();
                try (var command = space.startAccountTool(List.of("/usr/sbin/usermod", "-c", "", name))) {
                    command.output().transferTo(java.io.OutputStream.nullOutputStream());
                    if (!command.await().succeeded()) throw new IOException("创建尚未完成，请重新输入密码");
                }
                Files.deleteIfExists(creationFile(name));
            }
            select(name);
        }
    }

    public LinuxSpace.Launch launch() throws IOException {
        var launch = space.launch();
        Account account = selected();
        if (account == null) return launch;
        var env = new java.util.LinkedHashMap<String, String>();
        for (String entry : launch.environment()) {
            int split = entry.indexOf('=');
            env.put(entry.substring(0, split), entry.substring(split + 1));
        }
        env.put("NG_UID", Long.toString(account.uid()));
        env.put("NG_GID", Long.toString(account.gid()));
        env.put("NG_GROUPS", account.groups().stream().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(",")));
        env.put("HOME", account.home());
        env.put("PWD", account.home());
        env.put("USER", account.name());
        env.put("LOGNAME", account.name());
        // Bash expands prompt escapes and substitutions. Only display literal login names.
        String promptName = account.name().matches("[A-Za-z0-9_.-]{1,64}") ? account.name() : Long.toString(account.uid());
        env.put("PS1", promptName + ":\\W$ ");
        return new LinuxSpace.Launch(launch.executable(), space.guestPath(account.home()).getPath(),
                launch.arguments(), env.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new));
    }
}
