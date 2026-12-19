package dev.rikumi.multiroot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.io.File
import java.util.zip.ZipFile
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rikka.shizuku.Shizuku
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Close
import top.yukonga.miuix.kmp.icon.extended.Copy
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.preference.CheckboxLocation
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme
import top.yukonga.miuix.kmp.theme.lightColorScheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * Front end for the two kernel exploits shipped with the app: CVE-2026-145930
 * (DirtyWrap, `dirtywrap/`) and CVE-2026-98260 (Timer, `native/`). Both end with
 * KernelSU late-loaded. DirtyWrap is preferred; Timer is the fallback for
 * kernels DirtyWrap cannot handle (e.g. some 6.12 builds).
 *
 * By default the exploits run in the app process. A Shizuku user service
 * (uid 2000, u:r:shell:s0) can be enabled via the checkbox for the more
 * conservative shell-domain path.
 */
class MainActivity : ComponentActivity() {

    private val TAG = "MultiRoot"
    private val REQUEST_CODE = 1001
    private val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    companion object {
        private const val PREFS = "manager"
        private const val PREF_PACKAGE = "package"
        private const val PREF_LIB = "lib"
        private const val PREF_LOCAL = "local_mode" // true = app process, default
        private const val PREF_EXPLOIT = "exploit"
        // Priority order matches the exploit binary's ksu_candidates.
        private val AUTO_MANAGERS = listOf(
            "me.weishu.kernelsu" to "KernelSU",
            "com.sukisu.ultra" to "SukiSU Ultra",
            "com.sukisu.nova" to "SukiSU Nova",
        )
    }

    private enum class Exploit { AUTO, DIRTYWRAP, TIMER }

    // Compose-observable state.
    private val service = mutableStateOf<IUserService?>(null)
    private val bound = mutableStateOf(false)
    private val ksu = mutableStateOf("unknown")
    private val selinux = mutableStateOf("-")
    private val seccomp = mutableStateOf("-")
    private val shizukuRunning = mutableStateOf(false)
    private val shizukuPermission = mutableStateOf(-1)
    private val rootFailed = mutableStateOf(false)
    private val loadingKsu = mutableStateOf(false)
    private val logSheetVisible = mutableStateOf(false)
    private val logLines = mutableStateListOf<String>()
    private var forcedToShizuku = false
    private val dwReady = mutableStateOf(false)
    private val timerReady = mutableStateOf(false)
    private val rootOpen = mutableStateOf(false)
    private val exploit = mutableStateOf(Exploit.AUTO)
    private val dwDetail = mutableStateOf("")
    // Whether dwReady describes this device; it only does once the binary is
    // installed and info() has reported.
    private val supportKnown = mutableStateOf(false)
    // Selected root manager; empty means auto-detect in the exploit binary.
    private val managerPackage = mutableStateOf("")
    private val managerLib = mutableStateOf("")
    // Which manager auto mode would use, detected in priority order.
    private val autoManagerLabel = mutableStateOf("")
    // true: run the exploit from the app process (no Shizuku); false: shell service.
    private val localMode = mutableStateOf(false)

    // Set once install() succeeded for the bound service, so that refreshes
    // do not extract the APK again.
    private var prepared = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service.value = IUserService.Stub.asInterface(binder)
            bound.value = true
            addLog("user service connected")
            refreshDetails()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service.value = null
            bound.value = false
            prepared = false
            supportKnown.value = false
            rootOpen.value = false
            addLog("user service disconnected")
            refreshDetails()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "onCreate")
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        managerPackage.value = prefs.getString(PREF_PACKAGE, "") ?: ""
        managerLib.value = prefs.getString(PREF_LIB, "") ?: ""
        exploit.value = try {
            Exploit.valueOf(prefs.getString(PREF_EXPLOIT, "AUTO") ?: "AUTO")
        } catch (t: Throwable) {
            Exploit.AUTO
        }
        // Default to running in the app process (no Shizuku). The checkbox
        // opt-in below switches to the Shizuku shell service.
        localMode.value = prefs.getBoolean(PREF_LOCAL, true)
        if (localMode.value) {
            service.value = LocalBackend(this)
            bound.value = true
            addLog("app mode: exploit runs in the app process (no Shizuku)")
        }
        setContent {
            MiuixTheme(
                colors = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
            ) {
                DirtyWrapApp()
            }
        }
        addLog("DirtyWrap ready")
        refreshDetails()
        if (!localMode.value && safePing() && safePermission() == 0) bindService()
    }

    override fun onResume() {
        super.onResume()
        refreshDetails()
        detectAutoManager()
    }

    // -------------------------------------------------------------- UI

    @Composable
    private fun DirtyWrapApp() {
        val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = stringResource(R.string.app_name),
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { paddingValues ->
            MainContent(scrollBehavior, paddingValues)
            // OverlayBottomSheet registers with the Scaffold's popup host.
            LogSheet()
        }
    }

    @Composable
    private fun MainContent(
        scrollBehavior: ScrollBehavior,
        scaffoldPadding: PaddingValues,
    ) {
        LazyColumn(
            modifier = Modifier
                .scrollEndHaptic()
                .overScrollVertical()
                .fillMaxHeight()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .imePadding(),
            contentPadding = pageContentPadding(scaffoldPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "controls") {
                ControlPanel()
            }
            item(key = "run") {
                RunButton()
            }
            item(key = "tools") {
                Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    ExploitPreference()
                    CheckboxPreference(
                        title = stringResource(R.string.pref_mode),
                        summary = stringResource(
                            if (timerOnly()) R.string.pref_mode_timer_required
                            else R.string.pref_mode_summary
                        ),
                        checked = !localMode.value || timerOnly(),
                        onCheckedChange = { setShizukuMode(it) },
                        checkboxLocation = CheckboxLocation.End,
                        enabled = !timerOnly(),
                    )
                    ArrowPreference(
                        title = stringResource(R.string.pref_manager),
                        summary = managerSummary(),
                        onClick = ::showManagerPicker,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.pref_shizuku),
                        summary = if (shizukuRunning.value) {
                            stringResource(
                                if (bound.value) R.string.pref_shizuku_running_bound
                                else R.string.pref_shizuku_running_unbound
                            )
                        } else {
                            stringResource(R.string.pref_shizuku_start)
                        },
                        onClick = ::showShizuku,
                    )
                    ArrowPreference(
                        title = stringResource(R.string.pref_log),
                        summary = stringResource(R.string.pref_log_summary),
                        onClick = { logSheetVisible.value = true },
                    )
                }
            }
            item(key = "reboot") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { if (!loadingKsu.value) confirmReboot() },
                    showIndication = true,
                    pressFeedbackType = PressFeedbackType.Tilt,
                ) {
                    ArrowPreference(
                        title = stringResource(R.string.action_reboot),
                        summary = stringResource(R.string.summary_reboot),
                        onClick = { if (!loadingKsu.value) confirmReboot() },
                    )
                }
            }
            item(key = "hint") {
                Text(
                    text = stringResource(
                        if (!supportKnown.value || dwReady.value || timerReady.value) R.string.hint_first_run
                        else R.string.hint_unsupported
                    ),
                    fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp),
                )
            }
        }
    }

    @Composable
    private fun ControlPanel() {
        Column {
            ActivationStatusCard()
            DeviceInfoCard()
        }
    }

    @Composable
    private fun ActivationStatusCard() {
        val state = statusState()
        val backgroundColor = when (state.kind) {
            StatusKind.OK -> if (MiuixTheme.isDynamicColor) {
                MiuixTheme.colorScheme.secondaryContainer
            } else if (isSystemInDarkTheme()) Color(0xFF1A3825) else Color(0xFFDFFAE4)

            StatusKind.MISSING -> MiuixTheme.colorScheme.errorContainer
            else -> if (MiuixTheme.isDynamicColor) {
                MiuixTheme.colorScheme.tertiaryContainer
            } else if (isSystemInDarkTheme()) Color(0xFF3E2F1B) else Color(0xFFFFF0DB)
        }
        val icon: ImageVector = when (state.kind) {
            StatusKind.OK -> Icons.Rounded.CheckCircleOutline
            StatusKind.MISSING -> Icons.Rounded.RemoveCircleOutline
            else -> Icons.Rounded.ErrorOutline
        }
        val tint = when (state.kind) {
            StatusKind.OK -> Color(0xFF36D167)
            StatusKind.MISSING -> Color(0xFFF72727)
            else -> Color(0xFFF5A623)
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(color = backgroundColor),
            onClick = ::ensureShizuku,
            showIndication = true,
            pressFeedbackType = PressFeedbackType.Tilt,
        ) {
            Box(modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp)) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .offset(x = 27.dp, y = 31.dp)
                        .size(110.dp),
                )
                Column(
                    modifier = Modifier.padding(start = 16.dp, top = 14.dp, end = 120.dp, bottom = 14.dp),
                ) {
                    Text(text = state.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(1.dp))
                    Text(text = state.summary, fontSize = 15.sp)
                }
            }
        }
    }

    @Composable
    private fun DeviceInfoCard() {
        Card(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp)
                .pointerInput(Unit) { detectTapGestures(onLongPress = { runSelfTest() }) },
            insideMargin = PaddingValues(16.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DeviceInfoItem(stringResource(R.string.info_device), Build.MODEL)
                DeviceInfoItem(stringResource(R.string.info_kernel), System.getProperty("os.version") ?: "?")
                DeviceInfoItem(
                    stringResource(R.string.info_kernelsu),
                    if (ksu.value == "active") stringResource(R.string.info_kernelsu_active) else ksu.value
                )
            }
        }
    }

    @Composable
    private fun DeviceInfoItem(title: String, value: String) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = title, fontSize = 14.sp,
                color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            Text(text = value, fontSize = 14.sp, modifier = Modifier.weight(1f),
                textAlign = TextAlign.End)
        }
    }

    @Composable
    private fun RunButton() {
        TextButton(
            text = if (ksu.value == "active") stringResource(R.string.action_rooted)
            else if (loadingKsu.value) stringResource(R.string.action_running)
            else stringResource(R.string.action_get_root),
            enabled = !loadingKsu.value && !rootFailed.value
                && ksu.value != "active"
                && activeExploit() != null,
            colors = ButtonDefaults.textButtonColorsPrimary(),
            onClick = ::runRoot,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    private fun LogSheet() {
        OverlayBottomSheet(
            show = logSheetVisible.value || rootFailed.value,
            title = stringResource(R.string.pref_log),
            allowDismiss = !rootFailed.value,
            onDismissRequest = { if (!rootFailed.value) logSheetVisible.value = false },
            startAction = {
                IconButton(onClick = ::copyLog) {
                    Icon(
                        imageVector = MiuixIcons.Copy,
                        contentDescription = stringResource(R.string.action_copy),
                        tint = MiuixTheme.colorScheme.onBackground,
                    )
                }
            },
            endAction = {
                IconButton(
                    enabled = !rootFailed.value,
                    onClick = { if (!rootFailed.value) logSheetVisible.value = false },
                ) {
                    Icon(
                        imageVector = MiuixIcons.Close,
                        contentDescription = stringResource(R.string.action_close)
                    )
                }
            },
            content = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 240.dp, max = 520.dp)
                        .navigationBarsPadding(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LogPanel(
                        lines = logLines.toList(),
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                    if (rootFailed.value) {
                        TextButton(
                            text = stringResource(R.string.action_reboot_retry),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                            onClick = ::confirmReboot,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
        )
    }

    @Composable
    private fun LogPanel(lines: List<String>, modifier: Modifier = Modifier) {
        val listState = rememberLazyListState()
        LaunchedEffect(lines.size) {
            if (lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex)
        }
        Column(
            modifier = modifier
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                .background(Color(0xFF0B1220))
                .padding(12.dp),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().fillMaxHeight().padding(top = 8.dp),
            ) {
                items(lines) { line ->
                    Text(
                        text = line.trimEnd('\r', '\n'),
                        color = logColor(line),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        }
    }

    /**
     * Log level colors, matching GhostLock: "[+]" marks progress, "[-]" a
     * failure and "[!]" a warning; anything else stays neutral.
     */
    private fun logColor(line: String): Color = when {
        line.trimStart().startsWith("[+]") -> Color(0xFF36D167)
        line.trimStart().startsWith("[-]") -> Color(0xFFF72727)
        line.trimStart().startsWith("[!]") -> Color(0xFFF5A623)
        else -> Color(0xFFD1D5DB)
    }

    @Composable
    private fun pageContentPadding(
        scaffoldPadding: PaddingValues,
        top: Dp = 8.dp,
        bottom: Dp = 12.dp,
        horizontalMin: Dp = 12.dp,
    ): PaddingValues {
        val horizontal = horizontalMin
        return PaddingValues(
            start = horizontal,
            end = horizontal,
            top = scaffoldPadding.calculateTopPadding() + top,
            bottom = scaffoldPadding.calculateBottomPadding() + bottom,
        )
    }

    // -------------------------------------------------------------- status

    private enum class StatusKind { OK, MISSING, WARN, FAILED }

    private data class StatusState(val kind: StatusKind, val title: String, val summary: String)

    @Composable
    private fun statusState(): StatusState {
        return when {
            ksu.value == "active" -> StatusState(
                StatusKind.OK,
                stringResource(R.string.status_jailbreak_title),
                stringResource(R.string.status_jailbreak_summary),
            )
            localMode.value -> StatusState(
                if (dwReady.value) StatusKind.WARN else StatusKind.FAILED,
                stringResource(R.string.status_app_title),
                stringResource(
                    if (dwReady.value) R.string.status_app_ready
                    else R.string.status_app_unsupported
                ),
            )
            // Timer support alone is a valid device; only report unsupported
            // when neither exploit can run.
            supportKnown.value && !dwReady.value && !timerReady.value -> StatusState(
                StatusKind.FAILED,
                stringResource(R.string.status_unsupported_title),
                stringResource(R.string.status_unsupported_summary),
            )
            shizukuRunning.value && bound.value -> StatusState(
                StatusKind.WARN,
                stringResource(R.string.status_ready_title),
                stringResource(R.string.status_ready_summary),
            )
            else -> StatusState(
                StatusKind.MISSING,
                stringResource(R.string.status_not_connected_title),
                if (shizukuRunning.value) {
                    if (shizukuPermission.value == 0) stringResource(R.string.status_connecting)
                    else stringResource(R.string.status_grant_permission)
                } else {
                    stringResource(R.string.status_start_shizuku)
                },
            )
        }
    }

    private fun refreshDetails() {
        shizukuRunning.value = safePing()
        shizukuPermission.value = safePermission()
        val s = service.value ?: return
        Thread {
            try {
                // Which exploits this device can use is decided by the binary
                // on disk, so it has to be in place first.
                if (!prepared) prepared = s.install(packageCodePath).startsWith("installed ")
                parseInfo(s.info())
            } catch (t: Throwable) {
                Log.i(TAG, "info failed: $t")
            }
        }.start()
    }

    private fun parseInfo(raw: String) {
        var support = false
        for (line in raw.split("\n")) {
            val eq = line.indexOf('=')
            if (eq < 0) continue
            val key = line.substring(0, eq)
            val value = line.substring(eq + 1).trim()
            when (key) {
                "selinux" -> selinux.value = value
                "seccomp" -> seccomp.value = value
                "ksu" -> ksu.value = value
                "timer" -> timerReady.value = value == "ready"
                "dw" -> {
                    dwReady.value = value == "ready"
                    support = true
                }
                "dw_detail" -> if (value != dwDetail.value) {
                    dwDetail.value = value
                    addLog("check: $value")
                }
            }
        }
        supportKnown.value = support
        forceShizukuForTimer()
    }

    // -------------------------------------------------------------- actions

    private fun safePing(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    private fun safePermission(): Int = try {
        Shizuku.checkSelfPermission()
    } catch (t: Throwable) {
        -1
    }

    /** Clicking the top status card drives the device toward a Shizuku
     *  connection: launch the manager when it is not running, ask for the
     *  permission, then bind the user service. */
    private fun ensureShizuku() {
        if (localMode.value) {
            refreshDetails()
            return
        }
        if (!safePing()) {
            launchShizuku()
            return
        }
        if (safePermission() != 0) {
            try {
                Shizuku.requestPermission(REQUEST_CODE)
                addLog("permission requested")
            } catch (t: Throwable) {
                addLog("request failed: $t")
            }
            return
        }
        if (!bound.value) {
            bindService()
        }
    }

    private fun launchShizuku() {
        try {
            val intent: Intent? = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (intent != null) {
                startActivity(intent)
                addLog("opening Shizuku manager")
            } else {
                toast(getString(R.string.toast_shizuku_not_installed))
            }
        } catch (t: Throwable) {
            toast(getString(R.string.toast_shizuku_launch_failed))
            addLog("open Shizuku failed: $t")
        }
    }

    private fun showShizuku() {
        val sb = StringBuilder()
        try {
            sb.append("running: ").append(Shizuku.pingBinder()).append('\n')
            sb.append("permission: ").append(Shizuku.checkSelfPermission()).append('\n')
            sb.append("pre-v11: ").append(Shizuku.isPreV11()).append('\n')
            sb.append("bound: ").append(bound.value)
        } catch (t: Throwable) {
            sb.append("Shizuku not available: ").append(t)
        }
        addLog(sb.toString())
        logSheetVisible.value = true
        if (safePing() && safePermission() != 0) {
            try {
                Shizuku.requestPermission(REQUEST_CODE)
                addLog("permission requested")
            } catch (t: Throwable) {
                addLog("request failed: $t")
            }
        } else if (safePing() && !bound.value) {
            bindService()
        }
    }

    /** Diagnostic: exercise the exploit primitive in this very process, no
     *  Shizuku involved. The binary runs from nativeLibraryDir (apk_data_file),
     *  which - unlike filesDir - is executable by a targetSdk>=29 app. */
    private fun runSelfTest() {
        if (loadingKsu.value) return
        logSheetVisible.value = true
        addLog("=== self test (app process, no Shizuku) ===")
        Thread {
            try {
                val bin = File(applicationInfo.nativeLibraryDir, "libdirtywrap.so")
                addLog("binary: ${bin.absolutePath} exists=${bin.exists()} exec=${bin.canExecute()}")
                val scratch = File(filesDir, "dw-selftest")
                val pb = ProcessBuilder(bin.absolutePath, "selftest", scratch.absolutePath)
                    .redirectErrorStream(true)
                val p = pb.start()
                val out = p.inputStream.bufferedReader().use { it.readText() }
                val rc = p.waitFor()
                runOnUiThread {
                    if (out.isNotBlank()) addLog(out.trimEnd())
                    addLog("self test exit=$rc")
                }
            } catch (t: Throwable) {
                runOnUiThread { addLog("self test failed: $t") }
            }
        }.start()
    }

    /** Checkbox is "use Shizuku"; local mode is the inverse. */
    private fun setShizukuMode(useShizuku: Boolean) {
        if (loadingKsu.value) return
        val next = !useShizuku
        localMode.value = next
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(PREF_LOCAL, next).apply()
        service.value = null
        bound.value = false
        prepared = false
        supportKnown.value = false
        if (next) {
            service.value = LocalBackend(this)
            bound.value = true
            addLog("app mode: exploit runs in the app process (no Shizuku)")
        } else {
            addLog("Shizuku mode")
            if (safePing() && safePermission() == 0) bindService()
        }
        refreshDetails()
    }

    @Composable
    private fun managerSummary(): String {
        if (managerPackage.value.isEmpty()) {
            return stringResource(R.string.pref_manager_auto, autoManagerLabel.value)
        }
        return stringResource(R.string.pref_manager_selected, appLabel(managerPackage.value))
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
    } catch (t: Throwable) {
        pkg
    }

    /** Timer needs /sys/kernel/tracing which untrusted_app cannot read, so it
     *  must run in the Shizuku shell domain. When it is the only supported
     *  exploit, Shizuku is mandatory. */
    private fun timerOnly(): Boolean = supportKnown.value && timerReady.value && !dwReady.value

    private fun forceShizukuForTimer() {
        if (forcedToShizuku || !localMode.value || !timerOnly()) return
        forcedToShizuku = true
        localMode.value = false
        service.value = null
        bound.value = false
        prepared = false
        rootOpen.value = false
        addLog("Timer is the only supported exploit; switching to Shizuku mode")
        if (safePing() && safePermission() == 0) bindService()
    }

    /** Which exploit to run. DirtyWrap is preferred; Timer is the fallback. */
    private fun activeExploit(): Exploit? = when (exploit.value) {
        Exploit.DIRTYWRAP -> if (dwReady.value) Exploit.DIRTYWRAP else null
        Exploit.TIMER -> if (timerReady.value) Exploit.TIMER else null
        Exploit.AUTO -> when {
            dwReady.value -> Exploit.DIRTYWRAP
            timerReady.value -> Exploit.TIMER
            else -> null
        }
    }

    @Composable
    private fun ExploitPreference() {
        @Composable
        fun entry(name: String, ready: Boolean) =
            if (supportKnown.value && !ready) stringResource(R.string.exploit_unsupported, name) else name
        val dw = stringResource(R.string.exploit_dirtywrap)
        val timer = stringResource(R.string.exploit_timer)
        OverlayDropdownPreference(
            items = listOf(
                stringResource(R.string.exploit_auto),
                entry(dw, dwReady.value),
                entry(timer, timerReady.value),
            ),
            selectedIndex = exploit.value.ordinal,
            title = stringResource(R.string.pref_exploit),
            summary = if (exploit.value != Exploit.AUTO) null else when (activeExploit()) {
                Exploit.DIRTYWRAP -> dw
                Exploit.TIMER -> timer
                else -> stringResource(
                    if (supportKnown.value) R.string.exploit_auto_unsupported else R.string.exploit_auto_unknown
                )
            },
            onSelectedIndexChange = { index ->
                exploit.value = Exploit.entries[index]
                getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(PREF_EXPLOIT, exploit.value.name).apply()
            },
        )
    }

    private fun saveManager(pkg: String, lib: String) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_PACKAGE, pkg)
            .putString(PREF_LIB, lib)
            .apply()
    }

    /** Pick any installed app; ksud is verified inside it before the choice
     *  is accepted. */
    private fun showManagerPicker() {
        val installed = try {
            packageManager.getInstalledPackages(0).map { info ->
                val label = info.applicationInfo?.loadLabel(packageManager)?.toString()
                    ?: info.packageName
                info.packageName to label
            }
        } catch (t: Throwable) {
            emptyList()
        }.sortedBy { it.second.lowercase() }
        if (installed.isEmpty()) {
            toast(getString(R.string.toast_manager_none))
            return
        }
        val labels = mutableListOf(getString(R.string.pref_manager_auto, autoManagerLabel.value))
        val packages = mutableListOf("")
        for ((pkg, label) in installed) {
            labels.add("$label  ($pkg)")
            packages.add(pkg)
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.pref_manager)
            .setItems(labels.toTypedArray()) { _, which ->
                val pkg = packages[which]
                if (pkg.isEmpty()) {
                    saveManager("", "")
                    managerPackage.value = ""
                    managerLib.value = ""
                    toast(getString(R.string.toast_manager_auto))
                } else {
                    Thread {
                        val lib = findKsudLibrary(pkg)
                        runOnUiThread {
                            if (lib == null) {
                                toast(getString(R.string.toast_manager_no_ksud))
                            } else {
                                saveManager(pkg, lib)
                                managerPackage.value = pkg
                                managerLib.value = lib
                                toast(getString(R.string.toast_manager_selected, appLabel(pkg)))
                            }
                        }
                    }.start()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    /** Auto mode uses the first installed manager (in priority order) whose
     *  app actually contains ksud. Detect it so the UI can show which one. */
    private fun detectAutoManager() {
        Thread {
            val label = AUTO_MANAGERS.firstOrNull { (pkg, _) ->
                findKsudLibrary(pkg) != null
            }?.second ?: getString(R.string.manager_none)
            runOnUiThread { autoManagerLabel.value = label }
        }.start()
    }

    /** Name of the arm64 native library containing ksud, or null. Some builds
     *  rename it, so fall back to looking for the late-load command string. */
    private fun findKsudLibrary(pkg: String): String? = try {
        val apk = packageManager.getApplicationInfo(pkg, 0).sourceDir ?: return null
        ZipFile(apk).use { zf ->
            val libs = mutableListOf<String>()
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.name.startsWith("lib/arm64-v8a/") && entry.name.endsWith(".so"))
                    libs.add(entry.name.substringAfterLast('/'))
            }
            if ("libksud.so" in libs) return "libksud.so"
            val needle = "late-load".toByteArray(Charsets.US_ASCII)
            for (name in libs) {
                zf.getInputStream(zf.getEntry("lib/arm64-v8a/$name")).use { input ->
                    if (streamContains(input, needle)) return name
                }
            }
            null
        }
    } catch (t: Throwable) {
        Log.i(TAG, "ksud probe failed for $pkg: $t")
        null
    }

    private fun streamContains(input: java.io.InputStream, needle: ByteArray): Boolean {
        var matched = 0
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return false
            for (i in 0 until n) {
                if (buf[i] == needle[matched]) {
                    if (++matched == needle.size) return true
                } else {
                    matched = if (buf[i] == needle[0]) 1 else 0
                }
            }
        }
    }

    /** Run blocking service calls on the worker while streaming their output. */
    private fun <T> waitingStage(label: String, readOutput: (() -> String)? = null, action: () -> T): T {
        addLog(label)
        if (readOutput == null) return action()
        var previous = ""
        val ticker = Executors.newSingleThreadScheduledExecutor()
        ticker.scheduleAtFixedRate({
            try {
                val output = readOutput.invoke()
                if (output != previous) {
                    val delta = if (output.startsWith(previous)) output.substring(previous.length) else output
                    previous = output
                    if (delta.isNotBlank()) addLog(delta.trimEnd())
                }
            } catch (t: Throwable) { Log.i(TAG, "log poll failed: $t") }
        }, 1, 1, TimeUnit.SECONDS)
        return try { action() } finally { ticker.shutdownNow() }
    }

    private fun runRoot() {
        logSheetVisible.value = true
        if (loadingKsu.value || rootFailed.value) return
        if (!localMode.value && (!safePing() || safePermission() != 0)) {
            addLog(getString(R.string.toast_start_shizuku_first))
            ensureShizuku()
            return
        }
        loadingKsu.value = true
        if (!localMode.value && !bound.value) bindService()
        Thread {
            try {
                val s = waitingStage(getString(R.string.toast_connecting)) {
                    val deadline = SystemClock.elapsedRealtime() + 15000
                    var connected: IUserService? = null
                    while (SystemClock.elapsedRealtime() < deadline) {
                        connected = service.value
                        if (connected != null) break
                        Thread.sleep(100)
                    }
                    checkNotNull(connected) { "Shizuku connection timed out" }
                }
                val prepared = waitingStage(getString(R.string.toast_preparing)) {
                    s.install(packageCodePath)
                }
                addLog(prepared)
                check(prepared.startsWith("installed ")) { prepared }
                this.prepared = true
                parseInfo(s.info())
                val target = activeExploit()
                if (target == null) {
                    // Nothing was run, so there is nothing to clean up by rebooting.
                    addLog(getString(R.string.toast_exploit_unsupported))
                    toast(getString(R.string.toast_exploit_unsupported))
                    return@Thread
                }
                when (target) {
                    Exploit.DIRTYWRAP -> {
                        addLog(getString(R.string.log_dirtywrap))
                        runDirtywrap(s)
                    }
                    Exploit.TIMER -> runTimer(s)
                    Exploit.AUTO -> Unit // never reached
                }
            } catch (t: Throwable) {
                addLog("Root failed: $t")
                runOnUiThread {
                    // Nothing ran, so there is nothing a reboot would clean up.
                    rootFailed.value = t !is CleanFailure
                    logSheetVisible.value = true
                }
            } finally {
                runOnUiThread {
                    loadingKsu.value = false
                    refreshDetails()
                }
            }
        }.start()
    }

    /** A failure that ran nothing and left nothing behind, so retrying needs
     *  no reboot. */
    private class CleanFailure(message: String) : Exception(message)

    /** The verdict of the DirtyWrap bootstrap, or null while it has not
     *  decided. /dev/dfblog also holds the lines of earlier runs of this boot,
     *  so the last KSU_* marker in the log is the one that counts. */
    private fun dwVerdict(text: String): Boolean? {
        val loaded = text.lastIndexOf("KSU_LOADED")
        val missing = text.lastIndexOf("KSU_MISSING")
        return when {
            loaded > missing -> true
            missing > loaded -> false
            else -> null
        }
    }

    /** Log markers after which the DirtyWrap chain cannot succeed. */
    private fun dwFatalMarker(text: String): String? = when {
        text.contains("stage 1 returned") -> "Stage 1 failed"
        text.contains("DEVICE NOT VULNERABLE") -> "Kernel is not vulnerable to DirtyWrap"
        text.contains("kTLS unavailable") -> "kTLS unavailable"
        text.contains("Unsupported kernel") -> "No dfroot.ko for this kernel's KMI"
        else -> null
    }

    /** DirtyWrap: one detached process runs the whole chain and prints
     *  KSU_LOADED or KSU_MISSING. After that it still switches SELinux back
     *  to enforcing, so keep streaming until it exits. */
    private fun runDirtywrap(s: IUserService) {
        if (ksu.value == "active") {
            addLog(getString(R.string.toast_ksu_loaded))
            return
        }
        var previous = ""
        fun appendOutput(output: String) {
            if (output == previous) return
            val delta = if (output.startsWith(previous)) output.substring(previous.length) else output
            previous = output
            if (delta.isNotBlank()) addLog(delta.trimEnd())
        }
        appendOutput(s.runDw(managerPackage.value, managerLib.value))
        val start = SystemClock.elapsedRealtime()
        var loaded = false
        while (true) {
            val tail = s.readDwLog()
            appendOutput(tail)
            // The binary reports these before it patches anything.
            when {
                tail.contains("[-] ksud missing") -> throw CleanFailure("Install the KernelSU manager first")
                tail.contains("[-] stage1 file preparation failed") -> throw CleanFailure("Could not write the stage files")
            }
            // Markers of this run are checked before the verdict, which can
            // still be the one of an earlier run in this boot.
            dwFatalMarker(tail)?.let { error("$it; reboot before retrying") }
            if (!loaded) {
                when (dwVerdict(tail)) {
                    false -> error("KernelSU module not loaded; reboot before retrying")
                    true -> {
                        loaded = true
                        parseInfo(s.info())
                    }
                    null -> Unit
                }
            }
            if (SystemClock.elapsedRealtime() - start >= 180000) {
                error("DirtyWrap timed out after 180s; reboot before retrying")
            }
            // A process that has exited will not print anything more.
            if (!s.dwAlive()) {
                if (loaded) {
                    addLog(getString(R.string.toast_ksu_loaded))
                    return
                }
                error("DirtyWrap exited without loading KernelSU; reboot before retrying")
            }
            Thread.sleep(1000)
        }
    }

    /** Log markers after which the Timer chain cannot succeed. */
    private fun fatalMarker(text: String): String? = when {
        text.contains("base calibration failed") -> "Base calibration failed"
        text.contains("page event ids not found") -> "Tracefs page events not found"
        text.contains("cred leak failed") -> "Cred leak failed"
        text.contains("ksud missing") -> "ksud not found on device"
        text.contains("KSU_MISSING") -> "KernelSU module not loaded"
        else -> null
    }

    /** Timer: a uid-0 shell through the UAF, then ksud late-loaded from it. */
    private fun runTimer(s: IUserService) {
        if (!rootOpen.value) {
            val out = waitingStage(getString(R.string.log_root_shell), { s.readLog() }) { s.openRoot() }
            addLog(out)
            fatalMarker(out)?.let { error("$it; reboot before retrying") }
            check(out.contains("uid=0(root)")) { "Root shell did not report uid=0" }
            runOnUiThread { rootOpen.value = true }
        }
        if (ksu.value != "active") runKsu(s)
        else addLog(getString(R.string.toast_ksu_loaded))
    }

    private fun runKsu(s: IUserService) {
        var previous = ""
        fun appendOutput(output: String) {
            if (output == previous) return
            val delta = if (output.startsWith(previous)) output.substring(previous.length) else output
            previous = output
            if (delta.isNotBlank()) addLog(delta.trimEnd())
        }
        appendOutput(waitingStage(getString(R.string.action_load_ksu)) { s.runDetached("fake") })
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < 90000) {
            val tail = s.readLog()
            appendOutput(tail)
            if (tail.contains("KSU_LOADED")) {
                parseInfo(s.info())
                addLog(getString(R.string.toast_ksu_loaded))
                return
            }
            check(!tail.contains("selinux write failed")) { "SELinux stage failed; reboot before retrying" }
            check(!tail.contains("parking without reap")) { "Process parked before loading ksud; reboot before retrying" }
            fatalMarker(tail)?.let { error("$it; reboot before retrying") }
            Thread.sleep(1000)
        }
        error("KernelSU timed out after 90s; reboot before retrying")
    }

    private fun confirmReboot() {
        android.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_reboot_title))
            .setMessage(getString(R.string.dialog_reboot_message))
            .setPositiveButton(getString(R.string.action_reboot)) { _, _ ->
                val s = service.value
                if (s == null) {
                    toast(getString(R.string.toast_bind_first))
                    return@setPositiveButton
                }
                Thread {
                    try {
                        val result = s.rebootDevice()
                        runOnUiThread { toast(result) }
                    } catch (t: Throwable) {
                        runOnUiThread { toast(getString(R.string.toast_reboot_failed, t)) }
                    }
                }.start()
            }
            .setNegativeButton(getString(R.string.action_cancel), null)
            .show()
    }

    // -------------------------------------------------------------- plumbing

    private fun bindService() {
        try {
            Shizuku.bindUserService(serviceArgs(), connection)
            addLog("binding user service...")
        } catch (t: Throwable) {
            addLog("bind failed: $t")
        }
    }

    private fun serviceArgs(): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(
            ComponentName(packageName, UserService::class.java.name),
        ).daemon(false)
            .processNameSuffix("dirtywrap")
            .debuggable(false)
            .version(8)

    private fun copyLog() {
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("DirtyWrap", logLines.joinToString("\n")))
            addLog("log copied")
        } catch (t: Throwable) {
            addLog("copy failed: $t")
        }
    }

    private fun addLog(text: String) {
        Log.i(TAG, text.replace('\n', ' '))
        runOnUiThread {
            for (line in text.split("\n")) {
                logLines.add(line)
            }
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
