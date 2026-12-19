package dev.rikumi.multiroot;

import android.text.TextUtils;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runs inside the process that Shizuku starts as the shell user (uid 2000,
 * u:r:shell:s0). Hosts both backends: Timer (CVE-2026-98260) and DirtyWrap
 * (CVE-2026-145930).
 */
public class UserService extends IUserService.Stub {

    private static final String TAG = "DirtyWrapService";

    /** Timer (CVE-2026-98260); see native/README.md. */
    private static final String BIN = "/data/local/tmp/timer";
    private static final String LOG = "/data/local/tmp/timer.log";
    private static final String CONF_DIR = "/data/local/tmp/timer-conf";
    private static final String DIRTY_CONF_SUBDIR = "dirty";

    /** DirtyWrap (CVE-2026-145930); see dirtywrap/README.md. */
    private static final String DW_BIN = "/data/local/tmp/dirtywrap";
    private static final String DW_LOG = "/data/local/tmp/dirtywrap.log";

    private static final int MAX_OUTPUT = 20000;

    private Process rootProcess;
    private Writer rootInput;
    private final StringBuilder rootOutput = new StringBuilder();
    private final LinkedBlockingQueue<String> rootLines = new LinkedBlockingQueue<>();
    private volatile boolean readingRootLog = false;

    private static final Pattern KSU_VERSION = Pattern.compile("version=(ksud[^\\n]*)");
    private static final String[] FATAL_MARKERS = { "ksud missing" };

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
            String failure = extractBinary(zf, "assets/timer", BIN);
            if (failure != null) return failure;
            failure = extractBinary(zf, "assets/dirtywrap", DW_BIN);
            if (failure != null) return failure;
            int confCount = 0;
            File confDir = new File(CONF_DIR);
            deleteRecursively(confDir);
            confDir.mkdirs();
            java.util.Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory() || !e.getName().startsWith("assets/conf/")) continue;
                String name = e.getName().substring("assets/conf/".length());
                if (name.isEmpty() || !name.endsWith(".conf")) continue;
                File dst = new File(confDir, name);
                dst.getParentFile().mkdirs();
                try (InputStream in = zf.getInputStream(e); FileOutputStream out = new FileOutputStream(dst)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                confCount++;
            }
            return "installed " + new File(BIN).length() + " bytes, " + confCount
                    + " confs, dirtywrap " + new File(DW_BIN).length() + " bytes (uid="
                    + android.system.Os.getuid() + ")";
        } catch (Throwable t) {
            return "install failed: " + t;
        }
    }

    private static String extractBinary(ZipFile zf, String entryName, String dest) {
        ZipEntry entry = zf.getEntry(entryName);
        if (entry == null) return entryName + " not found in " + zf.getName();
        String tmp = dest + ".new";
        try (InputStream in = zf.getInputStream(entry); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (IOException e) {
            return "install failed: could not extract " + entryName + ": " + e;
        }
        try {
            Process move = Runtime.getRuntime().exec(new String[]{"/system/bin/sh",
                    "-c", "chmod 755 " + tmp + " && mv -f " + tmp + " " + dest});
            if (move.waitFor() != 0) return "install failed: could not publish " + dest;
        } catch (Throwable t) {
            return "install failed: could not publish " + dest + ": " + t;
        }
        return null;
    }

    private static void deleteRecursively(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        f.delete();
    }

    /** Returns "--conf <path>" for the conf matching this kernel, or "". */
    private String confArg() {
        String release;
        try {
            release = execOut("uname -r").trim();
        } catch (Throwable t) {
            return "";
        }
        if (release.isEmpty() || release.equals("unknown")) return "";
        File dir = new File(CONF_DIR);
        File[] files = dir.listFiles((d, name) -> name.endsWith(".conf"));
        if (files != null) {
            for (File f : files) {
                if (release.equals(confRelease(f))) {
                    Log.i(TAG, "using conf " + f);
                    return "--conf " + f.getAbsolutePath();
                }
            }
        }
        File dirtyDir = new File(dir, DIRTY_CONF_SUBDIR);
        File[] dirty = dirtyDir.listFiles((d, name) -> name.endsWith(".conf"));
        if (dirty != null) {
            for (File f : dirty) {
                if (release.equals(confRelease(f)) && deviceIdentityMatches(f)) {
                    Log.i(TAG, "using dirty conf " + f);
                    return "--conf " + f.getAbsolutePath();
                }
            }
        }
        Log.w(TAG, "no conf matched uname -r = " + release);
        return "";
    }

    private static String confRelease(File f) {
        for (String line : readLines(f)) {
            String[] kv = line.split("=", 2);
            if (kv.length == 2 && kv[0].trim().equals("release")) {
                return kv[1].trim().replace("\"", "");
            }
        }
        return "";
    }

    private static boolean deviceIdentityMatches(File conf) {
        Map<String, String> fields = readConfFields(conf);
        String model = fields.get("device_model");
        String fingerprint = fields.get("fingerprint");
        if (model != null && !model.equals(execOut("getprop ro.product.model").trim())) return false;
        if (fingerprint != null && !fingerprint.equals(execOut("getprop ro.build.fingerprint").trim())) return false;
        return true;
    }

    private static Map<String, String> readConfFields(File conf) {
        Map<String, String> out = new HashMap<>();
        for (String line : readLines(conf)) {
            String[] kv = line.split("=", 2);
            if (kv.length == 2) out.put(kv[0].trim(), kv[1].trim().replace("\"", ""));
        }
        return out;
    }

    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(f)))) {
            String line;
            while ((line = r.readLine()) != null) out.add(line);
        } catch (Throwable ignored) {
        }
        return out;
    }

    @Override
    public String run(String args) {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/sh", "-c", BIN + " " + confArg() + " " + args + " 2>&1");
            pb.directory(new File("/data/local/tmp"));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String text = readAll(p.getInputStream());
            if (!p.waitFor(90, TimeUnit.SECONDS)) {
                return text + "\n[timeout] still running after 90s - do not kill it, reboot to clean up";
            }
            return text;
        } catch (Throwable t) {
            return "run failed: " + t;
        }
    }

    @Override
    public String runDetached(String args) {
        try {
            readingRootLog = false;
            try (FileOutputStream ignored = new FileOutputStream(LOG)) { }
            String cmd = "cd /data/local/tmp && setsid " + BIN + " " + confArg()
                    + " " + args + " >" + LOG + " 2>&1 </dev/null &";
            Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            Thread.sleep(2000);
            return readLog();
        } catch (Throwable t) {
            return "start failed: " + t;
        }
    }

    @Override
    public String readLog() {
        if (readingRootLog) {
            synchronized (rootOutput) { return rootOutput.toString(); }
        }
        try (FileInputStream in = new FileInputStream(LOG)) {
            return readAll(in);
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public String openRoot() {
        if (rootProcess != null && rootProcess.isAlive()) {
            return "root shell already open\n" + execRoot("id");
        }
        try {
            synchronized (rootOutput) { rootOutput.setLength(0); }
            readingRootLog = true;
            ProcessBuilder pb = new ProcessBuilder(
                    "/system/bin/sh", "-c", BIN + " " + confArg() + " fake");
            pb.directory(new File("/data/local/tmp"));
            pb.redirectErrorStream(true);
            rootProcess = pb.start();
            rootInput = new OutputStreamWriter(rootProcess.getOutputStream());
            final Process proc = rootProcess;
            new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        synchronized (rootOutput) { rootOutput.append(line).append('\n'); }
                        rootLines.offer(line);
                        if (line.contains("uid=0(root)") || hasFatalMarker(line)) break;
                    }
                } catch (Throwable ignored) {
                }
            }).start();
            StringBuilder out = new StringBuilder("root shell started\n");
            long deadline = System.currentTimeMillis() + 20000;
            while (System.currentTimeMillis() < deadline) {
                String line = rootLines.poll(100, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                out.append(line).append('\n');
                if (line.contains("uid=0(root)") || hasFatalMarker(line)) break;
            }
            return out.toString().trim();
        } catch (Throwable t) {
            return "openRoot failed: " + t;
        }
    }

    @Override
    public String execRoot(String cmd) {
        if (rootProcess == null || !rootProcess.isAlive()) return "root shell not open";
        try {
            rootInput.write(cmd + " 2>&1\necho __END__\n");
            rootInput.flush();
            StringBuilder sb = new StringBuilder();
            long deadline = System.currentTimeMillis() + 30000;
            while (System.currentTimeMillis() < deadline) {
                String line = rootLines.poll(200, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                if (line.equals("__END__")) break;
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return "execRoot failed: " + t;
        }
    }

    @Override
    public String closeRoot() {
        if (rootProcess != null) rootProcess.destroy();
        rootProcess = null;
        rootInput = null;
        readingRootLog = false;
        return "root shell closed";
    }

    @Override
    public String runDw(String managerPackage, String managerLib) {
        try {
            if (managerPackage == null || !managerPackage.matches("[A-Za-z0-9._]+")) managerPackage = "";
            if (managerLib == null || !managerLib.matches("[A-Za-z0-9._-]+")) managerLib = "";
            try (FileOutputStream ignored = new FileOutputStream(DW_LOG)) { }
            String args = managerPackage.isEmpty() ? "" : " " + managerPackage;
            if (!managerLib.isEmpty()) args += " " + managerLib;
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

    @Override
    public boolean dwAlive() {
        File[] procs = new File("/proc").listFiles((d, name) -> TextUtils.isDigitsOnly(name));
        if (procs == null) return false;
        for (File p : procs) {
            try (FileInputStream in = new FileInputStream(new File(p, "cmdline"))) {
                byte[] first = new byte[DW_BIN.length()];
                int n = 0;
                while (n < first.length) {
                    int r = in.read(first, n, first.length - n);
                    if (r < 0) break;
                    n += r;
                }
                if (n == first.length && DW_BIN.equals(new String(first, "UTF-8"))) return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    @Override
    public String info() {
        String selinux = execOut("getenforce");
        String seccomp = execOut("grep -m1 Seccomp /proc/self/status | awk '{print $2}'");
        String ksud = "not loaded";
        Matcher m = KSU_VERSION.matcher(readLog());
        if (m.find()) ksud = m.group(1).trim();
        else if (selinux.contains("Permissive")) ksud = "missing";
        String ksu = execOut("/system/bin/su -c id").contains("u:r:ksu:s0") ? "active" : "not loaded";
        String timer = confArg().isEmpty() ? "unsupported" : "ready";
        String checkOut = new File(DW_BIN).canExecute() ? execOut(DW_BIN + " check") : "binary missing";
        String dw = checkOut.contains("ktls=ok") ? "ready" : "unsupported";
        return "selinux=" + selinux + "\nseccomp=" + seccomp + "\nksud=" + ksud
                + "\nksu=" + ksu + "\ntimer=" + timer + "\ndw=" + dw + "\n"
                + "dw_detail=" + checkOut.replace('\n', '|') + "\n";
    }

    @Override
    public String rebootDevice() {
        int rc = execCode("/system/bin/svc power reboot");
        if (rc != 0) rc = execCode("/system/bin/su -c reboot");
        if (rc != 0) rc = execCode("/system/bin/reboot");
        return rc == 0 ? "rebooting" : "reboot failed (rc=" + rc + ")";
    }

    private static boolean hasFatalMarker(String line) {
        for (String marker : FATAL_MARKERS) if (line.contains(marker)) return true;
        return false;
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

    private static String execOut(String cmd) {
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
            if (total > MAX_OUTPUT) break;
        }
        return bos.toString("UTF-8");
    }
}
