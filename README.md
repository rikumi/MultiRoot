# MultiRoot
<img width="1216" height="2640" alt="1555" src="https://github.com/user-attachments/assets/fbf4ccf8-635d-4ad0-979c-6637766e603e" />


Android front end for two kernel exploits. Either one ends with **KernelSU**
late-loaded (`u:r:ksu:s0`). **DirtyWrap is preferred; Timer is the fallback**
for kernels DirtyWrap cannot handle (e.g. some 6.12 builds).

| | DirtyWrap | Timer |
|---|---|---|
| Bug | CVE-2026-145930, kTLS page-cache write | CVE-2026-98260, POSIX CPU timer use-after-free |
| Source | `dirtywrap/` (from [DirtyWrap-Android](https://github.com/HoneyWhiteCloud/DirtyWrap-Android)) | `native/timer.c` |
| Needs | a kernel in the DirtyWrap range with kTLS and one of the embedded KMI modules | a conf for the exact kernel build (`conf/`) |
| Gives | KernelSU | a `uid=0` shell, then KernelSU |

Both exploits' sources are included and compiled into the APK (as native
libraries), so a fresh clone builds without extra steps.

## Execution modes

By default the app runs the exploits **in its own process** — no Shizuku needed.
The kTLS page-cache write primitive works from `untrusted_app`, so the binaries
ship as native libraries and are exec'd from `nativeLibraryDir` (a `filesDir`
binary cannot be executed by a targetSdk>=29 app). Stage/log/conf files live in
the app's own sandbox.

The **Use Shizuku** checkbox switches to the original, more conservative path:
a Shizuku user service running as the shell user (`uid 2000`, `u:r:shell:s0`)
extracts the binaries to `/data/local/tmp` and runs them there, giving the same
environment as `adb shell`. Enable it only if the in-process mode fails.

## Requirements

- Android 12+ (`minSdk 30`), arm64
- The official [KernelSU](https://github.com/tiann/KernelSU), SukiSU Ultra or
  SukiSU Nova manager installed; its own `ksud` is what gets late-loaded. The
  app picks one automatically or lets you choose under **Root manager**.
- A kernel supported by at least one exploit (below)
- Shizuku is **optional** — only needed if you enable the **Use Shizuku** checkbox.

## The exploits

### DirtyWrap (CVE-2026-145930)

DirtyWrap turns a kTLS bug into a page-cache write. The chain patches a few
system files so that `init` loads `dfroot.ko` (one module per kernel version,
android12-5.10 to android17-6.18), which switches SELinux to permissive and
runs a bootstrap that late-loads KernelSU. Once KernelSU is up, the app's build
of the binary puts SELinux back to enforcing.

No conf is needed, but the kernel must support kTLS and match one of the
embedded modules. `dirtywrap/README.md` lists the device requirements and the
changes made to upstream.

```bash
make -C dirtywrap            # -> dirtywrap/dirtywrap
make -C dirtywrap install    # also copy it to app/src/main/assets/dirtywrap
```

### Timer (CVE-2026-98260)

The same class of bug as CVE-2026-64560. It is conf-driven: the device
constants live in per-kernel HOCON files (`conf/*.conf`), selected at runtime
by `uname -r`. It gives a root shell (`uid=0`, `u:r:shell:s0`) and then runs
`ksud late-load` from it. Rebuild the binary with the NDK:

```bash
ANDROID_NDK_HOME=/path/to/ndk make -C native
cp native/timer app/src/main/assets/timer
```

`timer-firmware-adapt-skill.md` documents deriving a conf for a new kernel from
its boot image (kallsyms, BTF, disassembly). The OPPO Pad mini (OPD2515) kernel
`6.12.69-android16-6-g5fd39602326e-ab16372235-4k` is supported via a conf
derived from the upstream timer-extract kbuild header.

### Choosing one

The **Exploit** entry picks the back end. *Auto* (default) uses DirtyWrap when
the device supports it, then falls back to Timer; either can be forced.
Unsupported entries are marked, and **Execute Root** stays disabled when the
selected exploit cannot run on the device.

## Build

Open the project in Android Studio and build, or:

```bash
./gradlew assembleRelease
```

The project needs the Android SDK with platform 37 and build-tools 36. The
Shizuku API and the UI libraries are pulled from Maven.

## Usage

### 1. First launch

1. Open MultiRoot. No Shizuku is needed by default — the app runs the exploits
   in its own process.
2. The card shows which exploit is active (DirtyWrap preferred, Timer fallback)
   and, under **Root manager**, which manager auto mode detected.
3. Optional: enable **Use Shizuku** to run as the shell user instead. Start
   Shizuku (from the Shizuku app via wireless debugging, or over ADB) and grant
   MultiRoot access when asked.

### 2. Execute Root

Tap **Execute Root**. The app opens a live log sheet, prepares its binaries and
kernel configuration, then runs the selected exploit. With Timer it first
acquires a root shell; both end with KernelSU loaded. The home screen shows
device, kernel and KernelSU status above this button.

Output is appended as it arrives. The sheet can be closed and reopened from
**Log** without interrupting execution; use its copy button to copy the log.

A root shell is accepted only after the service reports `uid=0(root)`.
KernelSU loading completes when the log reports `KSU_LOADED`. If the run fails,
the log sheet stays open and a **Reboot device to retry** button appears.

### 3. Reboot

Use the `Reboot` pill. Rebooting is the only clean way to remove parked
processes and unload KernelSU. After rebooting KernelSU is gone; in Shizuku
mode you also need to start Shizuku again.

The status card reflects what is live (`su -c id` checking `u:r:ksu:s0`):

| card | meaning |
|---|---|
| App mode | running in-process, no Shizuku (ready / unsupported) |
| Not connected | Shizuku mode: Shizuku not running / not bound |
| Ready | Shizuku mode: connected, no root yet |
| Root shell | `uid=0`, `u:r:shell:s0` |
| Jailbreak mode | KernelSU loaded, `su` works in `u:r:ksu:s0` |

## Safety

This is a pair of kernel exploits. Read this before pressing anything.

- **Do not kill a parked process.** The timer exploit keeps a process alive
  with the fake credential page pinned in socket buffers. Reaping it can panic
  the kernel. Reboot is the only clean way to remove it.
- **A reboot clears everything**: KernelSU, the root shell and parked processes.
  That is the intended way to stop.
- **SELinux is permissive while KernelSU is being loaded.** Once it is up, the
  app switches it back to enforcing; if that fails it stays permissive until
  the next reboot.
- **DirtyWrap patches system files in the page cache** and loads a kernel
  module that keeps SELinux permissive until KernelSU is up. A reboot drops all
  of these patches.
- A failed timer attempt leaves a stale timerqueue node; other apps may crash
  until you reboot.
- Only use this on a device you own or are explicitly allowed to modify.

## Layout

```
app/src/main/kotlin/dev/rikumi/multiroot/MainActivity.kt   UI and state
app/src/main/kotlin/dev/rikumi/multiroot/LocalBackend.kt   in-process backend
app/src/main/java/dev/rikumi/multiroot/UserService.java    shell-user backend
app/src/main/aidl/dev/rikumi/multiroot/IUserService.aidl  service interface
app/src/main/jniLibs/arm64-v8a/                          timer + dirtywrap binaries
app/src/main/assets/conf/                                per-kernel timer confs
native/                                                 timer exploit source
dirtywrap/                                              DirtyWrap source, modules and build
conf/                                                   timer confs
tools/                                                  conf calibration helpers
```

The app uses the package name `dev.rikumi.multiroot`. This is a new
package name, so it installs alongside any older TimerRoot / DirtyWrap build.

## Credits

- Timer exploit: [YuKongA/CVE-2026-98260](https://github.com/YuKongA/CVE-2026-98260)
  (MIT), based on work by woshigenm and the other 98260 ports.
- DirtyWrap: [HoneyWhiteCloud/DirtyWrap-Android](https://github.com/HoneyWhiteCloud/DirtyWrap-Android)
  (GPL-2.0), built on DFRoot / DWRoot.
- [Shizuku](https://github.com/RikkaApps/Shizuku) and
  [Shizuku-API](https://github.com/RikkaApps/Shizuku-API) (Apache-2.0) by Rikka.
- KernelSU (GPL-2.0) for the late-load path.

## License

MIT for the app code in this repository. The exploit binaries and the Shizuku
API keep their own licenses; `dirtywrap/` and `native/` are GPL-2.0 and are
shipped as separate executables.
