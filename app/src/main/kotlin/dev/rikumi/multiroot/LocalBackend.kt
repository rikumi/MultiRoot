package dev.rikumi.multiroot

import android.content.Context
import android.os.IBinder
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Writer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Runs both exploits from the app's own process, with no Shizuku.
 *
 * Implements the same IUserService contract as [UserService] so MainActivity
 * can use either backend through one interface. The binaries live in
 * nativeLibraryDir (apk_data_file), which a targetSdk>=29 app may execute;
 * filesDir is not executable, so stage/log/conf files go there.
 */
class LocalBackend(private val ctx: Context) : IUserService {

    private val dwBin = File(ctx.applicationInfo.nativeLibraryDir, "libdirtywrap.so")
    private val timerBin = File(ctx.applicationInfo.nativeLibraryDir, "libtimer.so")
    private val stage = File(ctx.filesDir, "dwroot")
    private val dwLogFile = File(ctx.filesDir, "dw-log")
    private val timerLogFile = File(ctx.filesDir, "timer.log")
    private val confDir = File(ctx.filesDir, "timer-conf")

    private var rootProcess: Process? = null
    private var rootInput: Writer? = null
    private val rootOutput = StringBuilder()
    private val rootLines = LinkedBlockingQueue<String>()
    private var readingRootLog = false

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

    private fun runBinary(bin: File, vararg args: String): String = try {
        val pb = ProcessBuilder(bin.absolutePath, *args)
            .redirectErrorStream(true)
            .directory(ctx.filesDir)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        out
    } catch (t: Throwable) {
        "start failed: $t"
    }

    override fun install(apkPath: String): String {
        try {
            if (confDir.exists()) confDir.listFiles()?.forEach { it.delete() }
            confDir.mkdirs()
            java.util.zip.ZipFile(apkPath).use { z ->
                val entries = z.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.startsWith("assets/conf/")) continue
                    val name = entry.name.substring("assets/conf/".length)
                    if (name.isEmpty() || !name.endsWith(".conf")) continue
                    val dst = File(confDir, name)
                    dst.parentFile?.mkdirs()
                    z.getInputStream(entry).use { input ->
                        FileOutputStream(dst).use { out -> input.copyTo(out) }
                    }
                }
            }
        } catch (t: Throwable) {
            return "install failed: $t"
        }
        return "installed timer=${timerBin.length()} dirtywrap=${dwBin.length()} bytes (app process)"
    }

    /** "--conf <path>" for the conf whose release == uname -r, or "". */
    private fun confArg(): String {
        val release = sh("uname -r")
        if (release.isEmpty() || release == "unknown") return ""
        val files = confDir.listFiles { f -> f.isFile && f.name.endsWith(".conf") } ?: return ""
        for (f in files) {
            if (confRelease(f) == release) return "--conf ${f.absolutePath}"
        }
        val dirtyDir = File(confDir, "dirty")
        val dirty = dirtyDir.listFiles { f -> f.isFile && f.name.endsWith(".conf") } ?: emptyArray()
        for (f in dirty) {
            if (confRelease(f) == release) return "--conf ${f.absolutePath}"
        }
        return ""
    }

    private fun confRelease(f: File): String {
        f.readLines().forEach { line ->
            val kv = line.split("=", limit = 2)
            if (kv.size == 2 && kv[0].trim() == "release") return kv[1].trim().trim('"')
        }
        return ""
    }

    override fun run(args: String): String = runBinary(timerBin, confArg(), args)

    override fun runDetached(args: String): String {
        timerLogFile.writeText("")
        val conf = confArg()
        return try {
            val pb = ProcessBuilder(timerBin.absolutePath, conf, args)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(timerLogFile))
                .redirectError(ProcessBuilder.Redirect.appendTo(timerLogFile))
                .directory(ctx.filesDir)
            pb.start()
            Thread.sleep(2000)
            readLog()
        } catch (t: Throwable) {
            "start failed: $t"
        }
    }

    override fun readLog(): String = try {
        if (readingRootLog) synchronized(rootOutput) { rootOutput.toString() }
        else timerLogFile.readText()
    } catch (t: Throwable) {
        ""
    }

    override fun openRoot(): String {
        if (rootProcess?.isAlive == true) return "root shell already open\n${execRoot("id")}"
        return try {
            synchronized(rootOutput) { rootOutput.setLength(0) }
            readingRootLog = true
            val pb = ProcessBuilder(timerBin.absolutePath, confArg(), "fake")
                .redirectErrorStream(true).directory(ctx.filesDir)
            val proc = pb.start()
            rootProcess = proc
            rootInput = OutputStreamWriter(proc.outputStream)
            Thread {
                try {
                    BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                        lines.forEach { line ->
                            synchronized(rootOutput) { rootOutput.append(line).append('\n') }
                            rootLines.offer(line)
                            if (line.contains("uid=0(root)") || line.contains("ksud missing")) return@useLines
                        }
                    }
                } catch (t: Throwable) {
                }
            }.start()
            val out = StringBuilder("root shell started\n")
            val deadline = System.currentTimeMillis() + 20000
            while (System.currentTimeMillis() < deadline) {
                val line = rootLines.poll(100, TimeUnit.MILLISECONDS) ?: continue
                out.append(line).append('\n')
                if (line.contains("uid=0(root)") || line.contains("ksud missing")) break
            }
            out.toString().trim()
        } catch (t: Throwable) {
            "openRoot failed: $t"
        }
    }

    override fun execRoot(cmd: String): String {
        val input = rootInput ?: return "root shell not open"
        if (rootProcess?.isAlive != true) return "root shell not open"
        return try {
            input.write("$cmd 2>&1\necho __END__\n")
            input.flush()
            val sb = StringBuilder()
            val deadline = System.currentTimeMillis() + 30000
            while (System.currentTimeMillis() < deadline) {
                val line = rootLines.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (line == "__END__") break
                sb.append(line).append('\n')
            }
            sb.toString()
        } catch (t: Throwable) {
            "execRoot failed: $t"
        }
    }

    override fun closeRoot(): String {
        rootProcess?.destroy()
        rootProcess = null
        rootInput = null
        readingRootLog = false
        return "root shell closed"
    }

    override fun info(): String {
        val selinux = sh("getenforce")
        val seccomp = sh("grep -m1 Seccomp /proc/self/status | awk '{print \$2}'")
        val ksu = if (sh("/system/bin/su -c id").contains("u:r:ksu:s0")) "active" else "not loaded"
        val timer = if (confArg().isEmpty()) "unsupported" else "ready"
        val checkOut = if (dwBin.canExecute()) runBinary(dwBin, "check") else "binary missing"
        val dw = if (checkOut.contains("ktls=ok")) "ready" else "unsupported"
        return "selinux=$selinux\nseccomp=$seccomp\nksud=not loaded\nksu=$ksu\ntimer=$timer\ndw=$dw\n" +
            "dw_detail=${checkOut.replace('\n', '|')}\n"
    }

    override fun runDw(managerPackage: String, managerLib: String): String {
        stage.mkdirs()
        dwLogFile.writeText("")
        val args = mutableListOf(dwBin.absolutePath, "ksu", stage.absolutePath)
        if (managerPackage.isNotEmpty()) {
            args.add(managerPackage)
            if (managerLib.isNotEmpty()) args.add(managerLib)
        }
        return try {
            ProcessBuilder(args)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(dwLogFile))
                .redirectError(ProcessBuilder.Redirect.appendTo(dwLogFile))
                .directory(ctx.filesDir)
                .start()
            Thread.sleep(2000)
            readDwLog()
        } catch (t: Throwable) {
            "start failed: $t"
        }
    }

    override fun readDwLog(): String = try {
        dwLogFile.readText()
    } catch (t: Throwable) {
        ""
    }

    override fun dwAlive(): Boolean {
        val procs = File("/proc").listFiles { f -> f.name.all(Char::isDigit) } ?: return false
        val target = dwBin.absolutePath
        return procs.any { p ->
            try {
                File(p, "cmdline").readBytes().toString(Charsets.UTF_8).contains(target)
            } catch (t: Throwable) {
                false
            }
        }
    }

    override fun rebootDevice(): String {
        val rc = sh("/system/bin/su -c reboot")
        return if (rc.contains("unknown")) "reboot failed: no permission, reboot manually" else "rebooting"
    }
}
