# DirtyWrap

<img width="1216" height="2640" alt="1550" src="https://github.com/user-attachments/assets/490fe797-db8e-4de2-aa7f-012a0af76cfd" />

Android front end for **DirtyWrap**, a kernel exploit (CVE-2026-145930) that
ends with **KernelSU** late-loaded (`u:r:ksu:s0`).

The exploit's source is included and compiled into
`app/src/main/assets/dirtywrap`, so a fresh clone builds the APK without extra
steps.

## Execution modes

By default the app runs the exploit **in its own process** — no Shizuku needed.
The kTLS page-cache write primitive works from the `untrusted_app` domain, so
the binary is shipped as a native library and exec'd from `nativeLibraryDir`
(a `filesDir` binary cannot be executed by a targetSdk>=29 app). The stage
files live in the app's own sandbox under `filesDir/dwroot`.

```
MainActivity (untrusted_app)
  └─ exec libdirtywrap.so ksu <stage> <package> <lib>
       └─ dfroot.ko -> bootstrap -> ksud late-load
```

The **Use Shizuku** checkbox switches to the original, more conservative path:
a Shizuku user service running as the shell user (`uid 2000`, `u:r:shell:s0`)
extracts `assets/dirtywrap` to `/data/local/tmp` and runs it there, giving the
same environment as `adb shell`. Only enable this if the in-process mode fails
on your device.

## Requirements

- Android 12+ (`minSdk 30`), arm64
- One of [KernelSU](https://github.com/tiann/KernelSU), SukiSU Ultra or
  SukiSU Nova installed; its own `ksud` is what gets late-loaded. The app picks
  one automatically (showing which one) or lets you choose any installed app
  under **Root manager** (a choice without `ksud` is rejected).
- A kernel supported by DirtyWrap (below)
- Shizuku is **optional** — only needed if you enable the **Use Shizuku** checkbox.

## The exploit

DirtyWrap (CVE-2026-145930) turns a kTLS bug into a page-cache write. The chain
patches a few system files so that `init` loads `dfroot.ko` (one module per
kernel version, android12-5.10 to android17-6.18), which switches SELinux to
permissive and runs a bootstrap that late-loads KernelSU. All of it runs as the
shell user; once KernelSU is up, the app's build of the binary puts SELinux
back to enforcing.

No per-device configuration is needed, but the kernel must support kTLS and
match one of the embedded modules. Upstream has only verified `android15-6.6`
on hardware; the other modules are built but untested. The app keeps
**Execute Root** disabled when `dirtywrap check` reports that the device cannot
run the chain. `dirtywrap/README.md` lists the device requirements and the
changes made to upstream, among them loading KernelSU instead of SukiSU.

To rebuild the binary (Android NDK r28c):

```bash
make -C dirtywrap            # -> dirtywrap/dirtywrap
make -C dirtywrap install    # also copy it to app/src/main/assets/dirtywrap
```

## Build

Open the project in Android Studio and build, or:

```bash
./gradlew assembleDebug
```

The project needs the Android SDK with platform 37 and build-tools 36. The
Shizuku API and the UI libraries are pulled from Maven.

## Usage

### 1. First launch

1. Open DirtyWrap. No Shizuku is needed by default — the app runs the exploit
   in its own process.
2. The card turns **App mode** and shows which Root manager auto mode detected.
   Press **Root manager** to pick any installed app instead, or leave it on
   **Auto** (which uses the first installed manager with `ksud`, in the order
   KernelSU / SukiSU Ultra / SukiSU Nova). The app checks that the chosen app
   really contains `ksud` before accepting it.
3. Only if in-process mode fails on your device: enable the **Use Shizuku**
   checkbox and follow the Shizuku setup below.

### 2. Optional: Shizuku mode

Enable **Use Shizuku** to run the exploit as the shell user instead. Shizuku
must be running (it stops on every reboot):

**Wireless debugging (no PC after the first pairing)**

1. Enable developer options: Settings -> About device -> tap *Build number* 7x.
2. Settings -> System -> Developer options -> **Wireless debugging** -> on.
3. Open the Shizuku app -> **Start** -> *Start via wireless debugging*.
4. Allow the notification, then in *Pair device with pairing code* enter the
   6-digit code shown on the phone.
5. Shizuku reports "Shizuku is running".

Then back in DirtyWrap, when Shizuku asks *Allow DirtyWrap to access Shizuku?*,
choose **Allow all the time**. The card turns **Ready** once the service is
bound.

### 3. Execute Root

Tap **Execute Root**. The app opens a live log sheet and runs the exploit; it
ends with KernelSU loaded. In app mode the stage files live in the app's own
sandbox; in Shizuku mode they are extracted to `/data/local/tmp`. The home
screen shows device, kernel and KernelSU status above this button.

Output is appended as it arrives, so a stage that prints nothing is simply
silent. The sheet can be closed and reopened from **Log** without interrupting
execution; use its copy button to copy the session log.

KernelSU loading completes when the log reports `KSU_LOADED`; the status card
also checks `su -c id`. If the run fails, the log sheet stays open and cannot
be dismissed, and a primary **Reboot device to retry** button appears below the
log. Inspect the log and reboot before retrying.

### 4. Reboot

Use the `Reboot` pill. It tries `su -c reboot` and falls back to a manual
reboot if the app is not authorized to reboot (in Shizuku mode it uses
`svc power reboot`). Rebooting is the only clean way to unload KernelSU and
drop the changes the exploit left behind.

After rebooting, KernelSU is gone and you can run the exploit again. In Shizuku
mode you also need to start Shizuku again.

The status card reflects what is actually live, detected by running
`su -c id` and checking for `u:r:ksu:s0`:

| card | meaning |
|---|---|
| App mode | running in-process, no Shizuku (ready / unsupported) |
| Not connected | Shizuku mode: Shizuku not running / not bound |
| Ready | Shizuku mode: connected, no root yet |
| Jailbreak mode | KernelSU loaded, `su` works in `u:r:ksu:s0` |

## Safety

This is a kernel exploit. Read this before pressing anything.

- **A reboot clears everything**: KernelSU and every change the exploit made.
  That is the intended way to stop.
- **SELinux is permissive while KernelSU is being loaded.** Once it is up, the
  app switches it back to enforcing; if that fails it stays permissive until
  the next reboot.
- **DirtyWrap patches system files in the page cache** (`crash_dump64`, a
  vendor library, `libc++.so`) and loads a kernel module that keeps SELinux
  permissive until KernelSU is up. A reboot drops all of these patches.
- After a successful run, `super`, `steady` and the `*_a`/`*_b` partitions stay
  read-only until the device really reboots, so writes to them fail in that
  state.
- Only use this on a device you own or are explicitly allowed to modify.

## Layout

```
app/src/main/kotlin/com/kpgc/timerroot/MainActivity.kt  UI and state
app/src/main/java/com/kpgc/timerroot/UserService.java    runs as the shell user
app/src/main/aidl/com/kpgc/timerroot/IUserService.aidl  service interface
app/src/main/assets/dirtywrap                            DirtyWrap binary
dirtywrap/                                              DirtyWrap source, modules and build
```

The app still uses the package name `com.kpgc.timerroot`, so it installs over
an existing TimerRoot or MultiRoot installation.

## Credits

- DirtyWrap: [HoneyWhiteCloud/DirtyWrap-Android](https://github.com/HoneyWhiteCloud/DirtyWrap-Android)
  (GPL-2.0), built on DFRoot / DWRoot.
- [Shizuku](https://github.com/RikkaApps/Shizuku) and
  [Shizuku-API](https://github.com/RikkaApps/Shizuku-API) (Apache-2.0) by Rikka.
- KernelSU (GPL-2.0) for the late-load path.

## License

MIT for the app code in this repository. The exploit binary and the Shizuku
API keep their own licenses; `dirtywrap/` is GPL-2.0 and is shipped as a
separate executable.
