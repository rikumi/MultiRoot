# MultiRoot

<img width="1216" height="2640" alt="1539" src="https://github.com/user-attachments/assets/5e8e7e71-883e-48cb-94e1-5750670e6c1e" />

Android front end for two kernel exploits. Either one ends with **KernelSU**
late-loaded (`u:r:ksu:s0`), and the app picks whichever one the device supports:

| | Timer | DirtyWrap |
|---|---|---|
| Bug | CVE-2026-98260, POSIX CPU timer use-after-free | CVE-2026-145930, kTLS page-cache write |
| Source | `native/timer.c` | `dirtywrap/` (from [DirtyWrap-Android](https://github.com/HoneyWhiteCloud/DirtyWrap-Android)) |
| Needs | a conf for the exact kernel build (`conf/`) | a kernel in the DirtyWrap range with kTLS and one of the embedded KMI modules |
| Gives | a `uid=0` shell, then KernelSU | KernelSU |

Both exploits' sources are included and compiled into
`app/src/main/assets/`, so a fresh clone builds the APK without extra steps.

## Why the app needs Shizuku

An app runs as `untrusted_app` and cannot read `/sys/kernel/tracing`, which
the timer exploit needs for its leak and trigger. MultiRoot therefore starts a
**Shizuku user service**, which Shizuku runs as the shell user (`uid 2000`,
`u:r:shell:s0`). The exploit binaries execute inside that process, so they get
the same environment they would have from `adb shell`.

```
MainActivity (untrusted_app)
  └─ Shizuku user service (uid 2000, u:r:shell:s0)
       ├─ extracts assets/timer and assets/dirtywrap to /data/local/tmp
       ├─ Timer:      timer -> uid=0 shell -> ksud late-load
       └─ DirtyWrap:  dirtywrap ksu -> dfroot.ko -> bootstrap -> ksud late-load
```

## Requirements

- Android 12+ (`minSdk 30`), arm64
- [Shizuku](https://shizuku.rikka.app/) running (start it from the Shizuku app
  via wireless debugging, or over ADB)
- The official [KernelSU](https://github.com/tiann/KernelSU) manager installed;
  its own `ksud` is what gets late-loaded
- A kernel supported by at least one exploit (below)

## The exploits

### Timer (CVE-2026-98260)

The same class of bug as CVE-2026-64560. It is conf-driven: the device
constants live in per-kernel HOCON files (`conf/*.conf`), selected at runtime
by `uname -r`. It gives a root shell (`uid=0`, `u:r:shell:s0`) and then runs
`ksud late-load` from it. Rebuild the binary with the NDK:

```bash
ANDROID_NDK_HOME=/path/to/ndk make -C native
cp native/timer app/src/main/assets/timer
```

### DirtyWrap (CVE-2026-145930)

DirtyWrap turns a kTLS bug into a page-cache write. The chain patches a few
system files so that `init` loads `dfroot.ko` (one module per kernel version,
android12-5.10 to android17-6.18), which switches SELinux to permissive and
runs a bootstrap that late-loads KernelSU. All of it runs as the shell user;
once KernelSU is up, the app's build of the binary puts SELinux back to
enforcing.

No conf is needed, but the kernel must support kTLS and match one of the
embedded modules. Upstream has only verified `android15-6.6` on hardware; the
other modules are built but untested. `dirtywrap/README.md` lists the device
requirements and the changes made to upstream, among them loading KernelSU
instead of SukiSU.

```bash
make -C dirtywrap            # -> dirtywrap/dirtywrap
make -C dirtywrap install    # also copy it to app/src/main/assets/dirtywrap
```

### Choosing one

The **Exploit** entry picks the back end. *Auto* uses Timer when a conf matches
the kernel and falls back to DirtyWrap; Timer and DirtyWrap can also be forced.
Unsupported entries are marked, and **Execute Root** stays disabled when the
selected exploit cannot run on the device.

## Build

Open the project in Android Studio and build, or:

```bash
./gradlew assembleDebug
```

The project needs the Android SDK with platform 37 and build-tools 36. The
Shizuku API and the UI libraries are pulled from Maven.

## Usage

### 1. Start Shizuku

Shizuku has to be running before MultiRoot can do anything: it is the process
that provides the shell user the exploits need. Shizuku stops on every reboot,
so this is the first step each time.

**Wireless debugging (no PC after the first pairing)**

1. Enable developer options: Settings -> About device -> tap *Build number* 7x.
2. Settings -> System -> Developer options -> **Wireless debugging** -> on.
3. Open the Shizuku app -> **Start** -> *Start via wireless debugging*.
4. Allow the notification, then in *Pair device with pairing code* enter the
   6-digit code shown on the phone.
5. Shizuku reports "Shizuku is running" (the notification says the server is up).

**Over USB**

With the phone connected and USB debugging authorised:

```bash
adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh
```

Newer Shizuku releases may not ship that script any more; if it is missing, use
the wireless debugging route above.

Check that the server is up:

```bash
adb shell ps -A | grep shizuku_server
# shell  12345  1  ...  shizuku_server
```

`ps` showing only `moe.shizuku.privileged.api` means the manager app is open but
the server is **not** running; the exploit cannot start until it is.

### 2. First launch

1. Open MultiRoot.
2. When Shizuku asks *Allow MultiRoot to access Shizuku?*, choose
   **Allow all the time**.
3. The card turns **Ready** (Shizuku connected, no root yet) and the exploit
   entries show which ones this device supports. If the card still says
   `Not connected`, press `Shizuku` in the tools row to request again.

### 3. Execute Root

Tap **Execute Root**. The app opens a live log sheet, prepares its binaries and
kernel configuration, then runs the selected exploit. With Timer it first
acquires a root shell; both end with KernelSU loaded. The home screen shows
device, kernel and KernelSU status above this button.

Output is appended as it arrives, so a stage that prints nothing is simply
silent. The sheet can be closed and reopened from **Log** without interrupting
execution; use its copy button to copy the session log.

A root shell is accepted only after the service reports `uid=0(root)`.
KernelSU loading completes when the log reports `KSU_LOADED`; the status card
also checks `su -c id`. If the run fails, the log sheet stays open and cannot
be dismissed, and a primary **Reboot device to retry** button appears below the
log. Inspect the log and reboot before retrying.

### 4. Reboot

Use the `Reboot` pill. It goes through the service (`svc power reboot`), so it
works even when no root shell is open yet. Rebooting is also the only clean way
to remove parked processes and to unload KernelSU.

After rebooting, start again from step 1: Shizuku is stopped and KernelSU is
gone.

The status card reflects what is actually live, detected by running
`su -c id` and checking for `u:r:ksu:s0`:

| card | meaning |
|---|---|
| Not connected | Shizuku is not running / not bound |
| Ready | Shizuku connected, no root yet |
| Root shell | `uid=0`, `u:r:shell:s0` |
| Jailbreak mode | KernelSU loaded, `su` works in `u:r:ksu:s0` |

## Safety

This is a pair of kernel exploits. Read this before pressing anything.

- **Do not kill a parked process.** The timer exploit keeps a process alive
  with the fake credential page pinned in socket buffers. Reaping it can panic
  the kernel. Reboot is the only clean way to remove it.
- **A reboot clears everything**: KernelSU, the root shell and the parked
  processes. That is the intended way to stop.
- **SELinux is permissive while KernelSU is being loaded.** Once it is up, the
  app switches it back to enforcing; if that fails it stays permissive until
  the next reboot.
- **DirtyWrap patches system files in the page cache** (`crash_dump64`, a
  vendor library, `libc++.so`) and loads a kernel module that keeps SELinux
  permissive until KernelSU is up. A reboot drops all of these patches.
- A failed timer attempt leaves a stale timerqueue node; other apps may crash
  until you reboot.
- Only use this on a device you own or are explicitly allowed to modify.

## Layout

```
app/src/main/kotlin/com/kpgc/timerroot/MainActivity.kt  UI and state
app/src/main/java/com/kpgc/timerroot/UserService.java    runs as the shell user
app/src/main/aidl/com/kpgc/timerroot/IUserService.aidl  service interface
app/src/main/assets/timer                                timer exploit binary
app/src/main/assets/dirtywrap                            DirtyWrap binary
app/src/main/assets/conf/                                per-kernel timer confs
native/                                                 timer exploit source
dirtywrap/                                              DirtyWrap source, modules and build
conf/                                                   timer confs, including dirty builds
tools/                                                  conf calibration helpers
```

The app still uses the package name `com.kpgc.timerroot`, so it installs over
an existing TimerRoot installation.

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
API keep their own licenses; `dirtywrap/` is GPL-2.0 and is shipped as a
separate executable.
