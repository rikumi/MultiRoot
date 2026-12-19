package com.kpgc.timerroot;

import android.text.TextUtils;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runs inside the process that Shizuku starts as the shell user (uid 2000,
 * u:r:shell:s0), which is where the DirtyWrap chain expects to start from.
 */
public class UserService extends IUserService.Stub {

    private static final String TAG = "DirtyWrapService";

    /** DirtyWrap (CVE-2026-145930); see dirtywrap/README.md. */
    private static final String DW_BIN = "/data/local/tmp/dirtywrap";
    private static final String DW_LOG = "/data/local/tmp/dirtywrap.log";
    private static final int MAX_OUTPUT = 20000;

    public UserService() {
    }

    public UserService(android.content.Context context) {
    }

    @Override
    public void destroy() {
        System.exit(0);
    }

    @Override
    public void exit() {
        destroy();
    }

    @Override
    public String install(String apk) {
        try (ZipFile zf = new ZipFile(apk)) {
            String failure = extractBinary(zf, "assets/dirtywrap", DW_BIN);
            if (failure != null) {
                return failure;
            }
            return "installed " + new File(DW_BIN).length() + " bytes (uid="
                    + android.system.Os.getuid() + ")";
        } catch (Throwable t) {
            return "install failed: " + t;
        }
    }

    /**
     * Copies an executable asset to {@code dest} and returns null, or a
     * failure message. The old binary may still be mapped by a running
     * chain, so it is replaced by a rename instead of being written in place
     * (ETXTBSY).
     */
    private static String extractBinary(ZipFile zf, String entryName, String dest) {
        ZipEntry entry = zf.getEntry(entryName);
        if (entry == null) {
            return entryName + " not found in " + zf.getName();
        }
        String tmp = dest + ".new";
        try (InputStream in = zf.getInputStream(entry);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            return "install failed: could not extract " + entryName + ": " + e;
        }
        try {
            Process move = Runtime.getRuntime().exec(new String[]{"/system/bin/sh",
                    "-c", "chmod 755 " + tmp + " && mv -f " + tmp + " " + dest});
            if (move.waitFor() != 0) {
                return "install failed: could not publish " + dest;
            }
        } catch (Throwable t) {
            return "install failed: could not publish " + dest + ": " + t;
        }
        return null;
    }

    /** Starts the DirtyWrap chain detached, so that it survives this process
     *  and keeps a log file. */
    @Override
    public String runDw(String managerPackage, String managerLib) {
        try {
            // The front end validates these, but this call crosses a process
            // boundary, so allow only characters safe inside a shell command.
            if (managerPackage == null || !managerPackage.matches("[A-Za-z0-9._]+"))
                managerPackage = "";
            if (managerLib == null || !managerLib.matches("[A-Za-z0-9._-]+"))
                managerLib = "";
            try (FileOutputStream ignored = new FileOutputStream(DW_LOG)) { }
            String args = managerPackage.isEmpty() ? "" : " " + managerPackage;
            if (!managerLib.isEmpty())
                args += " " + managerLib;
            String cmd = "cd /data/local/tmp && setsid " + DW_BIN + " ksu" + args
                    + " >" + DW_LOG + " 2>&1 </dev/null &";
            Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            Thread.sleep(2000);
            return readDwLog();
        } catch (Throwable t) {
            return "start failed: " + t;
        }
    }

    @Override
    public String readDwLog() {
        try (FileInputStream in = new FileInputStream(DW_LOG)) {
            return readAll(in);
        } catch (Throwable t) {
            return "";
        }
    }

    /** Whether the DirtyWrap process started by {@link #runDw()} still runs.
     *  Only processes of the shell user can be inspected, which is the only
     *  one it runs as. */
    @Override
    public boolean dwAlive() {
        File[] procs = new File("/proc").listFiles((d, name) -> TextUtils.isDigitsOnly(name));
        if (procs == null) {
            return false;
        }
        for (File p : procs) {
            try (FileInputStream in = new FileInputStream(new File(p, "cmdline"))) {
                byte[] first = new byte[DW_BIN.length()];
                int n = 0;
                while (n < first.length) {
                    int r = in.read(first, n, first.length - n);
                    if (r < 0) break;
                    n += r;
                }
                if (n == first.length && DW_BIN.equals(new String(first, "UTF-8"))) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** SELinux / Seccomp / KernelSU, and whether DirtyWrap can run here. */
    @Override
    public String info() {
        String selinux = execOut("getenforce");
        String seccomp = execOut("grep -m1 Seccomp /proc/self/status | awk '{print $2}'");
        String ksu = execOut("/system/bin/su -c id").contains("u:r:ksu:s0")
                ? "active" : "not loaded";
        // DirtyWrap needs a dfroot.ko for this kernel's KMI and a usable kTLS.
        // Keep the check output so the UI can explain why a device is rejected.
        String dwOut = new File(DW_BIN).canExecute() ? execOut(DW_BIN + " check") : "binary missing";
        String dw = dwOut.contains("ktls=ok") ? "ready" : "unsupported";
        return "selinux=" + selinux + "\nseccomp=" + seccomp
                + "\nksu=" + ksu + "\ndw=" + dw + "\n"
                + "dw_detail=" + dwOut.replace('\n', '|') + "\n";
    }

    @Override
    public String rebootDevice() {
        int rc = execCode("/system/bin/svc power reboot");
        if (rc != 0) {
            rc = execCode("/system/bin/su -c reboot");
        }
        if (rc != 0) {
            rc = execCode("/system/bin/reboot");
        }
        return rc == 0 ? "rebooting" : "reboot failed (rc=" + rc + ")";
    }

    private int execCode(String cmd) {
        try {
            Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true).start();
            return p.waitFor();
        } catch (Throwable t) {
            return -1;
        }
    }

    private String execOut(String cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String text = readAll(p.getInputStream()).trim();
            p.waitFor();
            return text.isEmpty() ? "unknown" : text;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            total += n;
            if (total > MAX_OUTPUT) {
                break;
            }
        }
        return bos.toString("UTF-8");
    }
}
