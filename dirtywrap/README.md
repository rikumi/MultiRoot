# DirtyWrap (CVE-2026-145930)

Vendored from [HoneyWhiteCloud/DirtyWrap-Android](https://github.com/HoneyWhiteCloud/DirtyWrap-Android)
(commit `bd601e7`, 2026-12-18), **GPL-2.0** (see `LICENSE`, inherited from
DFRoot / DWRoot). It is built as a separate static binary and shipped as
`app/src/main/assets/dirtywrap`; the app only executes it, so the GPL does not
extend to the app code.

DirtyWrap is the kTLS `sk_msg_clone()` cursor-wrap page-cache write. The chain:

```
shell domain (uid 2000)
 ├─ stage 0  DirtyWrap -> /system/bin/iptables entry <- netd shell payload
 │           netd re-execs iptables-restore -> uid-0 shell on 127.0.0.1:45678 (u:r:netd:s0)
 └─ stage 1  DirtyWrap -> crash_dump64 <- splicehelper (bridge into the crash_dump domain)
             DirtyWrap -> vendor .so <- dfroot.ko, /system/lib64/libc++.so <- shellcode
             init (tid 1) reaps an orphan -> hook -> insmod as u:r:vendor_modprobe:s0
             dfroot.ko -> SELinux permissive -> bootstrap (call_usermodehelper)
```

The app runs only stage 1 (`ksu` below). Stage 0 exists to hand out a root
shell in upstream's interactive `full` mode; loading KernelSU does not need
it, and it only works on devices where netd re-forks `iptables-restore` by
itself.

Upstream verified it on a OnePlus CPH2653 (Android 16, `android15-6.6`). The
other seven embedded KMI modules (android12-5.10 ... android17-6.18, excluding
android15-6.6) are built but **untested on hardware upstream**.

## Changes against upstream

- **KernelSU instead of SukiSU Nova.** `bootstrap` no longer runs an embedded
  SukiSU `ksud` with `--package-name com.sukisu.nova`. It locates the installed
  official KernelSU manager's own ksud
  (`/data/app/*/me.weishu.kernelsu*/lib/arm64/libksud.so`, then
  `/data/local/tmp/ksud`, `/data/adb/ksu/bin/ksud`) and runs `late-load --kmi <kmi> --allow-shell
  --package-name me.weishu.kernelsu`. The 8.7 MB ksud blob is gone, which is
  why the binary is about 1.4 MB instead of 13 MB.
- **A verdict the app can read.** `bootstrap` waits for `kernelsu` to appear in
  `/proc/modules` and appends `KSU_LOADED` or `KSU_MISSING` to `/dev/dfblog`,
  which stage 1 prints at the end. The app uses the last one in the log.
- **`ksu` subcommand**: non-interactive front-end mode. It refuses to start
  when no ksud can be found, runs stage 1 only (no netd shell, so `iptables`
  is never patched and the network is not toggled), and once KernelSU is up
  uses its `su` to switch SELinux back to enforcing.
- **`check` subcommand**: read-only probe (`supported=0|1`) telling whether a
  `dfroot.ko` exists for the kernel's KMI and whether kTLS can be attached.
- **`misc` becomes writable again.** Upstream's `bootstrap` sets `super`,
  `misc`, `steady` and every `*_a`/`*_b` partition read-only (`BLKROSET`) and
  nothing clears that before a real reboot. A soft reboot does not clear it
  either, and on Oplus devices vold's `commitChanges()` (run at the end of
  every boot by `ActivityManagerService`) writes the boot slot to `misc`. A
  soft reboot from KernelSU therefore ended in a reboot with "Checkpoint
  commit failed" (reproduced on an OPPO PKT110). Once the KernelSU late-load
  is done, `bootstrap` makes `misc` writable again and logs the result; the
  other partitions stay read-only until a real reboot, as upstream does.
- `ksud.h` holds the lookup shared by the main binary and `bootstrap`.
- `build/build.sh` is replaced by `Makefile` (upstream's script has a `$$`
  typo that breaks the NDK detection) and the debug info is stripped from the
  binary that goes into the APK.

Everything else (`exp_dw.c`, `elf_parser.c`, `libcxx.S`, `dfroot.c`, the
kernel modules and the freestanding blobs) is upstream's.

## Build

Android NDK **r28c** (`28.2.13676358`) is what upstream builds with. With it,
the unmodified sources reproduce upstream's prebuilt binary byte for byte in
every loaded section.

```sh
make -C dirtywrap            # -> dirtywrap/dirtywrap
make -C dirtywrap install    # also copy it to app/src/main/assets/dirtywrap
```

`ANDROID_NDK_HOME` overrides the NDK path. Rebuilding the `dfroot-*.ko`
modules needs the ddK containers described in upstream's README; the
committed modules are used as-is.

## Command line

```sh
dirtywrap check              # read-only: can this device attempt the chain?
dirtywrap selftest [file]    # diagnostic: kTLS + page-cache write against a scratch file,
                             # no root / no kernel module; used by the app's no-Shizuku probe
dirtywrap ksu [package] [lib] # stage 1 + late-load + SELinux enforcing (what the app runs)
                             # package/lib select the manager and its ksud library;
                             # omitted = auto-detect among the three supported managers
dirtywrap full               # upstream flow: stage 0 + stage 1 + interactive root shell
dirtywrap setup | shell "cmd" | restore
```

## Device notes

- Stage 0 (`setup`, `shell` and `full`) toggles Wi-Fi / airplane mode to make
  netd re-exec `iptables-restore`, and depends on netd doing so by itself. It
  can briefly drop the network, including a wireless adb connection.
- "Log buffer size" must not be Off, or the `libc++` hook never fires.
- The kernel must not force module signatures
  (`CONFIG_MODULE_SIG_FORCE`), and the policy must keep the stock
  `init -> vendor_modprobe` transition.
- After a DirtyWrap root, `super`, `steady` and the `*_a`/`*_b` partitions
  stay read-only until the device really reboots, so writes to them fail in
  that state. Only `misc` is made writable again, which is what lets a soft
  reboot complete.
- Reboot is still the authoritative cleanup: it drops every page-cache patch.
