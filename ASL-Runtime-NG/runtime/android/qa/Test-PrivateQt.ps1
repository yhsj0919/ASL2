# Offline JDK 17+ check. Only the Android guest file access layer is stubbed.
$ErrorActionPreference = 'Stop'
$source = Join-Path $PSScriptRoot '../dev/asl/ng/runtime/PrivateQt.java'
$temp = [System.IO.Path]::GetTempPath()
$dir = New-Item -ItemType Directory -Path (Join-Path $temp ('ng-private-qt-' + [guid]::NewGuid().ToString('N')))
try {
    $check = Join-Path $dir.FullName 'PrivateQtCheck.java'
    $fixture = @'
package dev.asl.ng.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class LinuxSpace {
    final Map<String, byte[]> files = new HashMap<>();

    GuestFiles.Regular put(String path, String text) {
        files.put(path, text.getBytes(StandardCharsets.UTF_8));
        return GuestFiles.lookup(this, path, true);
    }
}

final class GuestFiles {
    record Regular(LinuxSpace space, String resolvedPath, byte[] data) {
        String guestPath() { return resolvedPath; }
        boolean canExecute() { return true; }
        boolean managed() { return true; }
        byte[] readPrefix(int limit) throws IOException { return Arrays.copyOf(data, Math.min(limit, data.length)); }
        byte[] readFully(int limit) throws IOException {
            if (data.length > limit) throw new IOException("File too large");
            return data;
        }
        List<String> readLines(int limit) throws IOException {
            return new String(readFully(limit), StandardCharsets.UTF_8).lines().toList();
        }
    }

    static Regular lookup(LinuxSpace space, String path, boolean followLinks) {
        byte[] data = space.files.get(path);
        return data == null ? null : new Regular(space, path, data);
    }
}

public final class PrivateQtCheck {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var space = new LinuxSpace();
        String platforms = "/opt/test/bin/qt/plugins/platforms/";
        var executable = space.put("/opt/test/bin/foo", "\177ELF");
        var wrapper = space.put("/usr/bin/foo", """
                #!/bin/sh
                prefix=/opt/test
                app=foo
                exec "${prefix}/bin/${app}" "$@"
                """);
        check(PrivateQt.detect(executable) == null, "No private platform plugins");
        space.put(platforms + "libqxcb.so", "\177ELF");
        for (var program : List.of(executable, wrapper)) {
            var qt = PrivateQt.detect(program);
            check(qt != null, "Expected X11 for " + program.resolvedPath());
            check(qt.systemFreeType(space) == null, "Unexpected FreeType preload");
        }
        space.put("/opt/test/bin/qt/lib/libfreetype.so.6", "\177ELF");
        space.put("/usr/lib/aarch64-linux-gnu/libfontconfig.so.1", "FT_Done_MM_Var\0");
        space.put("/usr/lib/aarch64-linux-gnu/libfreetype.so.6", "FT_Done_MM_Var\0");
        check(PrivateQt.detect(wrapper).systemFreeType(space) == null,
                "Truncated ELF or incidental symbol text enabled a preload");

        var unrelated = space.put("/usr/bin/other", "#!/bin/sh\nexec /usr/bin/true\n");
        check(PrivateQt.detect(unrelated) == null, "Unrelated shell script");
        var marker = Path.of(args[0], "ng-qt-marker");
        space.put("/opt/test/bin/dynamic", "\177ELF");
        var dynamic = space.put("/usr/bin/dynamic", """
                #!/bin/sh
                prefix=$(echo executed > '%s'; printf /opt/test)
                app=foo
                exec "${prefix}/bin/${app}" "$@"
                """.formatted(marker.toString().replace('\\', '/')));
        check(PrivateQt.detect(dynamic) == null, "Command substitution in prefix");
        check(!Files.exists(marker), "Executed a guest command");

        space.put(platforms + "libqwayland-generic.so", "\177ELF");
        check(PrivateQt.detect(executable) == null, "Direct binary supports Wayland");
        check(PrivateQt.detect(wrapper) == null, "Wrapped binary supports Wayland");
        System.out.println("Private Qt launch checks passed");
    }
}
'@
    [System.IO.File]::WriteAllText($check, $fixture)
    & javac --release 17 -encoding UTF-8 -d $dir.FullName -classpath $dir.FullName $source $check
    if ($LASTEXITCODE) { throw "PrivateQt compilation failed ($LASTEXITCODE)" }
    & java -cp $dir.FullName dev.asl.ng.runtime.PrivateQtCheck $dir.FullName
    if ($LASTEXITCODE) { throw "PrivateQt checks failed ($LASTEXITCODE)" }
} finally {
    $resolved = (Resolve-Path -LiteralPath $dir.FullName).ProviderPath
    if ((Split-Path -Parent $resolved) -eq (Resolve-Path -LiteralPath $temp).ProviderPath.TrimEnd('\', '/') -and
        (Split-Path -Leaf $resolved) -match '^ng-private-qt-[0-9a-f]{32}$') {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
