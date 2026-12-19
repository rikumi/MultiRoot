# DirtyWrap

<img width="1216" height="2640" alt="1550" src="https://github.com/user-attachments/assets/490fe797-db8e-4de2-aa7f-012a0af76cfd" />

Android front end for **DirtyWrap**, a kernel exploit (CVE-2026-145930) that
ends with **KernelSU** late-loaded (`u:r:ksu:s0`).

The exploit's source is included and compiled into
`app/src/main/assets/dirtywrap`, so a fresh clone builds the APK without extra
steps.

## Why the app needs Shizuku

The DirtyWrap chain has to start as the shell user, which an app
(`untrusted_app`) is not. The app therefore starts a **Shizuku user service**,
which Shizuku runs as the shell user (`uid 2000`, `u:r:shell:s0`). The exploit
binary executes inside that process, so it gets the same environment it would
have from `adb shell`.

```
MainActivity (untrusted_app)
  └─ Shizuku user service (uid 2000, u:r:shell:s0)
       ├─ extracts assets/dirtywrap to /data/local/tmp
       └─ dirtywrap ksu -> dfroot.ko -> bootstrap -> ksud late-load
```

## Requirements

- Android 12+ (`minSdk 30`), arm64
- [Shizuku](https://shizuku.rikka.app/) running (start it from the Shizuku app
  via wireless debugging, or over ADB)
- One of [KernelSU](https://github.com/tiann/KernelSU), SukiSU Ultra or
  SukiSU Nova installed; its own `ksud` is what gets late-loaded. The app picks
  one automatically or lets you choose it under **Root manager** (a manager
  without `ksud` is rejected).
- A kernel supported by DirtyWrap (below)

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

### 1. Start Shizuku

Shizuku has to be running before DirtyWrap can do anything: it is the process
that provides the shell user the exploit needs. Shizuku stops on every reboot,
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

1. Open DirtyWrap.
2. When Shizuku asks *Allow DirtyWrap to access Shizuku?*, choose
   **Allow all the time**.
3. The card turns **Ready** (Shizuku connected, no root yet). If the card still
   says `Not connected`, press `Shizuku` in the tools row to request again.
4. Optional: press **Root manager** and pick any installed app, or leave it on
   **Auto** (which searches KernelSU / SukiSU Ultra / SukiSU Nova). The app
   checks that the chosen app really contains `ksud` before accepting it.

### 3. Execute Root

Tap **Execute Root**. The app opens a live log sheet, extracts the exploit to
`/data/local/tmp`, then runs it; it ends with KernelSU loaded. The home screen
shows device, kernel and KernelSU status above this button.

Output is appended as it arrives, so a stage that prints nothing is simply
silent. The sheet can be closed and reopened from **Log** without interrupting
execution; use its copy button to copy the session log.

KernelSU loading completes when the log reports `KSU_LOADED`; the status card
also checks `su -c id`. If the run fails, the log sheet stays open and cannot
be dismissed, and a primary **Reboot device to retry** button appears below the
log. Inspect the log and reboot before retrying.

### 4. Reboot

Use the `Reboot` pill. It goes through the service (`svc power reboot`).
Rebooting is also the only clean way to unload KernelSU and to drop the changes
the exploit left behind.

After rebooting, start again from step 1: Shizuku is stopped and KernelSU is
gone.

The status card reflects what is actually live, detected by running
`su -c id` and checking for `u:r:ksu:s0`:

| card | meaning |
|---|---|
| Not connected | Shizuku is not running / not bound |
| Ready | Shizuku connected, no root yet |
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
