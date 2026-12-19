package com.kpgc.timerroot

import android.content.Context
import android.os.IBinder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/**
 * Runs the DirtyWrap binary from the app's own process, with no Shizuku.
 *
 * Implements the same IUserService contract as [UserService] so MainActivity
 * can use either backend through one interface. The binary lives in
 * nativeLibraryDir (apk_data_file), which a targetSdk>=29 app may execute;
 * filesDir is not executable, so the stage/log files go there and the binary
 * is pointed at them via `ksu <stage> <package> <lib>`.
 */
class LocalBackend(private val ctx: Context) : IUserService {

    private val bin: File = File(ctx.applicationInfo.nativeLibraryDir, "libdirtywrap.so")
    private val stage: File = File(ctx.filesDir, "dwroot")
    private val logFile: File = File(ctx.filesDir, "dw-log")

    override fun asBinder(): IBinder? = null
    override fun destroy() {}
    override fun exit() {}

    private fun sh(cmd: String): String = try {
        val p = ProcessBuilder("/system/bin/sh", "-c", cmd)
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
        p.waitFor()
        if (out.isEmpty()) "unknown" else out
    } catch (t: Throwable) {
        "unknown"
    }

    private fun runBinary(vararg args: String): String = try {
        val pb = ProcessBuilder(bin.absolutePath, *args)
            .redirectErrorStream(true)
            .directory(ctx.filesDir)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use(BufferedReader::readText)
        p.waitFor()
        out
    } catch (t: Throwable) {
        "start failed: $t"
    }

    override fun install(apkPath: String): String = when {
        !bin.exists() -> "install failed: binary missing"
        !bin.canExecute() -> "install failed: binary not executable"
        else -> "installed ${bin.length()} bytes (app process)"
    }

    override fun info(): String {
        val selinux = sh("getenforce")
        val seccomp = sh("grep -m1 Seccomp /proc/self/status | awk '{print \$2}'")
        val ksu = if (sh("/system/bin/su -c id").contains("u:r:ksu:s0")) "active" else "not loaded"
        // The binary can run its own check directly from the app process; the
        // selftest already proved kTLS works in this domain.
        val checkOut = if (bin.canExecute()) runBinary("check") else "binary missing"
        val dw = if (checkOut.contains("ktls=ok")) "ready" else "unsupported"
        return "selinux=$selinux\nseccomp=$seccomp\nksu=$ksu\ndw=$dw\n" +
            "dw_detail=" + checkOut.replace('\n', '|') + "\n"
    }

    override fun runDw(managerPackage: String, managerLib: String): String {
        stage.mkdirs()
        logFile.writeText("")
        val args = mutableListOf(bin.absolutePath, "ksu", stage.absolutePath)
        if (managerPackage.isNotEmpty()) {
            args.add(managerPackage)
            if (managerLib.isNotEmpty()) args.add(managerLib)
        }
        return try {
            ProcessBuilder(args)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                .redirectError(ProcessBuilder.Redirect.appendTo(logFile))
                .directory(ctx.filesDir)
                .start()
            Thread.sleep(2000)
            readDwLog()
        } catch (t: Throwable) {
            "start failed: $t"
        }
    }

    override fun readDwLog(): String = try {
        logFile.readText()
    } catch (t: Throwable) {
        ""
    }

    override fun dwAlive(): Boolean {
        val procs = File("/proc").listFiles { f -> f.name.all(Char::isDigit) } ?: return false
        val target = bin.absolutePath
        for (p in procs) {
            try {
                val cmd = File(p, "cmdline").readBytes().toString(Charsets.UTF_8)
                if (cmd.contains(target, ignoreCase = false)) return true
            } catch (t: Throwable) {
            }
        }
        return false
    }

    override fun rebootDevice(): String {
        // An untrusted app cannot call reboot/svc directly. su may work if the
        // manager already authorized us; otherwise the user must reboot manually.
        val rc = sh("/system/bin/su -c reboot")
        return if (rc.contains("unknown")) "reboot failed: no permission, reboot manually"
        else "rebooting"
    }
}
