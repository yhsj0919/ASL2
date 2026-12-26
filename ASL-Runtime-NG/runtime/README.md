# Phase 1 Linux space

The Android runtime interface lives in android/. The application is the sibling ASL2 project. The initial backend reuses the archived ASL ddexec loader and nativeguest hook to establish a measured baseline. Building a new native engine is separate work.

The bundled image is derived from the archive's fixed Ubuntu 26.04.1 ARM64 OCI image. stage-rootfs.py rejects whiteouts and special types. It converts hardlinks to relative symlinks and supplies wrappers for multicalled Coreutils commands because the old hook resolves the executable symlink. Local smoke testing on the Xuanjie device used an isolated ADB shell store. The second session read a marker created by the first session without rewriting it.

| Workload | Nativeguest median | Shroot median |
|---|---:|---:|
| Launch Bash and exit | 15.167 ms | 84.951 ms |
| Launch Bash and run 500 file checks and reads | 31.288 ms | 320.887 ms |

15 alternating trials per workload and backend. Timed on-device from launch to exit, with already imported instances and warm caches. The file workload uses Bash builtins against /etc/os-release. The Shroot reference runs with network none. These measurements omit APK startup and terminal rendering and apply only to the measured workloads. See phase1-timings.csv and benchmark.sh.

## Android device acceptance

The isolated dev.asl.ng.phase1 APK installed and imported Ubuntu 26.04 in app-private storage. NativeGuest reached the guest loader and library mappings, but its PTY process exited with signal 31. The archived terminal compatibility library did not resolve the exit. No file was written through the app terminal. The earlier ADB-shell smoke test and benchmarks use a different process context.

Loader diagnostics in the app showed the stop during glibc initialization before preload constructors. Matching the older host device bind layout did not change the exit. A noninteractive child started from the app also received signal 31 under a diagnostic trace. The trace did not identify the syscall. The debug launch code was removed.

### glibc startup follow-up

An isolated NDK diagnostic child was launched from the test APK before the Ubuntu terminal. On the same device, ARM64 set_tid_address (96) returned, while set_robust_list (99) and rseq (293) each terminated the diagnostic child with signal 31. An ADB run-as trace of the same Ubuntu loader, with glibc.pthread.rseq=0, showed set_tid_address followed by set_robust_list before relocations and preload initialization. Disabling rseq in the APK did not fix the exit. The evidence identifies the early robust-list registration path as the remaining blocker, although the app terminal itself was not traced at the faulting instruction.

The archived terminal compatibility library handles tty and termios calls after preload initialization. It cannot affect the early loader registration. No claim is made that the prior working ASL guest used the exact same libc binary and application process context. The test APK's diagnostic entry and executable were removed after sampling. App terminal write and reentry remain unverified.

### App terminal acceptance after loader fix

The old ASL import path invokes ElfSeccompPatch before installing its guest. NG originally copied the loader and hook while omitting that import step. NG now validates both pinned ARM64 ELF files by SHA-256 and changes only the six known early-loader and libc sites for set_robust_list, rseq and clone3. The sites return ENOSYS, and Android's existing process restrictions stay installed. Installation applies the fix to the temporary root before publishing it. An existing test root receives the same idempotent fix before opening the terminal.

On the Xuanjie tablet, the test APK dev.asl.ng.phase1 reopened its existing Ubuntu 26.04.1 instance. In the app terminal, echo wrote ASL-NG-phase1-ok into /root/phase1-check.txt. exit returned 0. After reopening, cat copied the existing file to /root/phase1-readback.txt, and the readback content matched. The second exit also returned 0. The prior shell benchmark is unchanged and does not measure this app terminal.

### Clean import and app terminal comparison

The separate dev.asl.ng.acceptance package started with no Ubuntu installation. The app imported the pinned Ubuntu 26.04.1 ARM64 image, wrote NG-clean-ubuntu-ok from its terminal, exited with code 0, reopened and read the original file with cat. The readback file matched byte for byte and the second exit was 0.

Twelve alternating samples per backend used the same app, Termux terminal view, Ubuntu image version and Bash workload with already imported roots. First frame means the first view draw after NG_READY appeared in the transcript. File time is measured in the guest for 500 checks and reads of /etc/os-release and excludes startup. Shroot used the archived baseline and network none. These are app-level warm measurements.

| Median | NativeGuest | Shroot |
|---|---:|---:|
| First output | 44.816 ms | 96.841 ms |
| First draw containing command output | 49.666 ms | 102.842 ms |
| 500 file checks and reads | 12.478 ms | 326.566 ms |

[Raw samples](app-terminal-timings.csv)

Debian 13.8 and Fedora 43 booted in their own app-private Shroot stores. App terminal commands reported aarch64 and the expected os-release. Both exited successfully. These smoke tests use Shroot. The official Linux Mint download examined did not provide an ARM64 root filesystem, so Mint remains pending.

The test-only APK assets can be staged with python ASL2/stage.py --acceptance and built with Gradle property ngApplicationId=dev.asl.ng.acceptance. Debian and Fedora OCI manifests are pinned by digest in the archived tar indices.

### Installed legacy ASL comparison

On the same XRing O3 tablet, installed dev.asl used its existing ubuntu-r1-asl-kwin1-xwayland1 environment, reporting Ubuntu 26.04.1 ARM64. Twelve consecutive runs inside its existing interactive terminal each completed 500 checks and reads of /etc/os-release. Median 9.5655 ms, range 9.172 to 17.850 ms. [Raw samples](old-asl-file-timings.csv). The prior NG median is 12.478 ms and Shroot median is 326.566 ms. Those samples alternated backends and started separate sessions. The legacy and NG images have different builds. Legacy first draw was not instrumented.

### Interactive retest

NG completed the identical 500-read workload twice in interactive Bash, six samples per session. Median 8.601 ms. The attempt to collect paired legacy samples after exit hit the completed terminal view and produced no new samples. The installed legacy package is not debuggable and uses its own root. The previous 30% difference is unproven under matching conditions. Legacy first frame remains unmeasured.

NG now caches loader verification within the app process when file identity, size and modification time are available and unchanged. This only reduces launch preparation work, which is outside the timed read loop. No before/after first-frame gain was measured.

### Matched-image comparison against archived ASL

On the XRing O3 tablet, separate dev.asl.ng.legacyqa and dev.asl.ng.acceptance packages used separate app-private roots and the identical Ubuntu 26.04.1 ARM64 bundle (SHA-256 629603eec83456eada86dcf37ead77e6b72dd9c2946ccbcae251b9fe13b08181). The legacy APK was built from the archived ASL project. Its test activity supplies the same import and terminal display harness as NG and calls ASL's archived shell builder. Both use Bash without profiles, fresh PTYs and the same script. The 12 pairs alternated which backend ran first and used already imported roots.

| Median | Archived ASL | NG |
|---|---:|---:|
| Launch preparation | 4.470 ms | 0.231 ms |
| First draw with output, including preparation | 34.691 ms | 34.758 ms |
| 500 file checks and reads | 10.119 ms | 9.620 ms |

The first draw is an Android view draw callback, and timing starts inside the test activity after returning to the selected app. It excludes ADB, app switching and image import. The legacy shell retains its runtime setup and home/DNS configuration. This comparison excludes the legacy dashboard and welcome script. The paired data does not reproduce the earlier 30% NG slowdown. [Samples](legacy-ng-paired-terminal.csv)

Twelve healthy-root cache pairs used the same process and warm storage. The test invalidated the in-memory metadata entry, measured prepare(), then measured an immediate second call. Median 1.620 ms uncached and 0.047 ms cached. The median within-pair saving was 1.583 ms. This is preparation time, with no demonstrated improvement of the same amount in the first draw. [Cache samples](loader-cache-timings.csv)

### Linux space management

Each Ubuntu space gets its own app-private root and home. The default space keeps the original ubuntu-root path. Additional spaces import the same bundled image into individually numbered roots. The app remembers the selected Ubuntu space across restarts. Debian and Fedora retain their independent Shroot stores and terminal entry points. Mint is pending an ARM64 image.

On device under dev.asl.ng.acceptance, created Ubuntu 2, wrote SPACE_TWO to /root/isolation.txt, exited, and switched to Ubuntu 1. The file was initially absent there, then the terminal wrote SPACE_ONE at the same path. Reopening Ubuntu 2 read SPACE_TWO. After restarting the test app, Ubuntu 2 remained selected and its terminal again read SPACE_TWO. Ubuntu 1 still contained SPACE_ONE. Each shell exit returned 0. This verifies normal guest path isolation, not a security boundary between processes sharing an Android app UID.

[Ubuntu 空间重命名、删除及备份恢复真机验收](Ubuntu空间管理.md)
