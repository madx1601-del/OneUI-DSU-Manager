package com.oneui.dsumanager

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.oneuix.compose.component.OneuixButton
import io.github.oneuix.compose.component.OneuixCard
import io.github.oneuix.compose.component.OneuixCircularProgressIndicator
import io.github.oneuix.compose.component.OneuixDialog
import io.github.oneuix.compose.component.OneuixDialogButton
import io.github.oneuix.compose.component.OneuixLinearProgressIndicator
import io.github.oneuix.compose.component.OneuixProgressSize
import io.github.oneuix.compose.component.oneuixClickable
import io.github.oneuix.compose.layout.OneuixScaffold
import io.github.oneuix.compose.theme.OneuixMotion
import io.github.oneuix.compose.theme.OneuixTheme
import io.github.oneuix.preference.FooterPreference
import io.github.oneuix.preference.PreferenceDivider
import io.github.oneuix.preference.PreferenceGroup
import io.github.oneuix.preference.PreferenceHeader
import io.github.oneuix.preference.SpinnerEntry
import io.github.oneuix.preference.SpinnerPreference
import io.github.oneuix.preference.SwitchBarPreference
import io.github.oneuix.preference.SwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var onPickedPath: ((String) -> Unit)? = null

    private val pickFileLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val uri = result.data?.data ?: return@registerForActivityResult
                val path = DsuController.resolveUriToPath(this, uri)
                if (!path.isNullOrBlank()) {
                    onPickedPath?.invoke(path)
                } else {
                    Toast.makeText(
                        this,
                        "Could not resolve file path",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            OneuixTheme {
                DsuManagerScreen(
                    context = this,
                    onOpenPicker = { callback ->
                        onPickedPath = callback
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(
                                Intent.EXTRA_MIME_TYPES,
                                arrayOf(
                                    "application/zip",
                                    "application/gzip",
                                    "application/x-gzip",
                                    "application/octet-stream",
                                    "*/*",
                                )
                            )
                        }
                        runCatching { pickFileLauncher.launch(intent) }
                    }
                )
            }
        }
    }
}

@Composable
private fun DsuManagerScreen(
    context: ComponentActivity,
    onOpenPicker: ((String) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val storageEntries = remember {
        listOf(
            SpinnerEntry("8 GB", "Minimal storage for light testing"),
            SpinnerEntry("16 GB", "Recommended for daily use"),
            SpinnerEntry("32 GB", "Plenty of room for apps & media"),
            SpinnerEntry("64 GB", "Maximum DSU userspace"),
        )
    }
    val storageGbs = remember { listOf(8, 16, 32, 64) }

    var status by remember { mutableStateOf(DsuStatus()) }
    var busy by remember { mutableStateOf(false) }
    var refreshingTile by remember { mutableIntStateOf(-1) }

    var selectedPath by remember { mutableStateOf<String?>(null) }
    var selectedInfo by remember { mutableStateOf<DsuFileInfo?>(null) }
    var selectedStorageIdx by remember { mutableIntStateOf(1) } // Default 16 GB
    var installSticky by remember { mutableStateOf(false) }

    // Progress & logs
    var showProgress by remember { mutableStateOf(false) }
    var progressFraction by remember { mutableStateOf<Float?>(0f) }
    var progressLabel by remember { mutableStateOf("Preparing...") }
    var progressPct by remember { mutableIntStateOf(0) }
    val logs = remember { mutableStateListOf<String>() }
    var lastBytes by remember { mutableLongStateOf(0L) }
    var lastTime by remember { mutableLongStateOf(0L) }

    // Dialogs
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    var showRebootDialog by remember { mutableStateOf(false) }
    var showPartitionsDialog by remember { mutableStateOf(false) }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    fun appendLog(line: String) {
        if (logs.size > 200) logs.removeRange(0, 50)
        logs.add(line)
    }

    fun handlePickedFile(path: String) {
        selectedPath = path
        selectedInfo = null
        scope.launch {
            val info = withContext(Dispatchers.IO) { DsuController.inspectFile(context, path) }
            if (selectedPath == path) selectedInfo = info
        }
    }

    fun refresh(tileIndex: Int = 0) {
        if (busy) return
        busy = true
        refreshingTile = tileIndex
        scope.launch {
            val s = withContext(Dispatchers.IO) { DsuController.fetchStatus(context) }
            status = s
            busy = false
            refreshingTile = -1
        }
    }

    fun applyEnable(enable: Boolean, sticky: Boolean) {
        if (busy || !status.installed) return
        busy = true
        scope.launch {
            var err = ""
            val rc = withContext(Dispatchers.IO) {
                val args = if (enable) "enable ${if (sticky) "1" else "0"}" else "disable"
                DsuController.runHelper(args) { line ->
                    if (line.startsWith("ERROR ")) err = line.removePrefix("ERROR ")
                }
            }
            if (rc == 0) {
                toast(
                    when {
                        !enable -> "DSU disabled"
                        sticky -> "Sticky mode enabled"
                        else -> "One-shot mode enabled"
                    }
                )
            } else {
                toast("Failed: $err")
            }
            status = withContext(Dispatchers.IO) { DsuController.fetchStatus(context) }
            busy = false
        }
    }

    fun runDiscard() {
        if (busy || !status.installed || status.inUse) return
        busy = true
        showProgress = true
        progressFraction = null
        progressLabel = "Discarding DSU..."
        progressPct = 0
        logs.clear()
        appendLog("Discarding DSU slot...")

        scope.launch {
            var err = ""
            val rc = withContext(Dispatchers.IO) {
                DsuController.runHelper("discard") { line ->
                    if (line.startsWith("ERROR ")) err = line.removePrefix("ERROR ")
                    scope.launch(Dispatchers.Main) { appendLog(line) }
                }
            }
            if (rc == 0) {
                progressFraction = 1f
                progressPct = 100
                progressLabel = "DSU discarded"
                toast("DSU discarded")
            } else {
                progressFraction = 0f
                progressLabel = "Failed: $err"
                toast("Failed: $err")
            }
            status = withContext(Dispatchers.IO) { DsuController.fetchStatus(context) }
            busy = false
        }
    }

    fun runInstall(keepUserdata: Boolean) {
        val path = selectedPath ?: return
        val gb = storageGbs[selectedStorageIdx]
        val udBytes = gb * 1024L * 1024L * 1024L
        val sticky = installSticky

        busy = true
        showProgress = true
        progressFraction = 0f
        progressPct = 0
        progressLabel = "Starting installation..."
        logs.clear()
        appendLog("Source: $path")
        appendLog(
            "Mode: " + (if (keepUserdata) "UPDATE (keep userdata)" else "FRESH ($gb GB)") +
                " • " + (if (sticky) "STICKY" else "ONE-SHOT")
        )
        lastBytes = 0L
        lastTime = System.currentTimeMillis()

        scope.launch {
            val ok = withContext(Dispatchers.IO) { DsuController.ensureHelperDeployed(context) }
            if (!ok) {
                progressLabel = "Root access denied"
                toast("Root required")
                busy = false
                return@launch
            }

            var err = ""
            val args = "install ${DsuController.shellQuote(path)} $udBytes " +
                "${if (keepUserdata) "1" else "0"} ${if (sticky) "1" else "0"}"
            val rc = withContext(Dispatchers.IO) {
                DsuController.runHelper(args) { line ->
                    when {
                        line.startsWith("PROGRESS ") -> {
                            val parts = line.split(" ")
                            if (parts.size >= 5) {
                                val stage = parts[1]
                                val part = parts[2]
                                val done = parts[3].toLongOrNull() ?: 0L
                                val total = parts[4].toLongOrNull() ?: 0L
                                val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                                val pct = (frac * 100f).toInt()
                                val now = System.currentTimeMillis()
                                val dt = now - lastTime
                                val speed = if (dt >= 300 && done >= lastBytes) {
                                    val mbps = ((done - lastBytes) / (1024.0 * 1024.0)) / (dt / 1000.0)
                                    lastBytes = done
                                    lastTime = now
                                    String.format(Locale.US, " • %.1f MB/s", mbps)
                                } else ""
                                val lbl = when (stage) {
                                    "backup" -> "Backing up userdata..."
                                    "extract" -> "Extracting $part (${DsuController.formatGiB(done)} / ${DsuController.formatGiB(total)})$speed"
                                    "restore" -> "Restoring userdata (${DsuController.formatGiB(done)} / ${DsuController.formatGiB(total)})$speed"
                                    "userdata" -> "Allocating userdata (${DsuController.formatGiB(total)})..."
                                    else -> "Flashing $part (${DsuController.formatGiB(done)} / ${DsuController.formatGiB(total)})$speed"
                                }
                                scope.launch(Dispatchers.Main) {
                                    progressFraction = if (stage == "userdata") null else frac
                                    progressPct = pct
                                    progressLabel = lbl
                                }
                            }
                        }
                        line.startsWith("LOG ") -> {
                            val msg = line.removePrefix("LOG ")
                            scope.launch(Dispatchers.Main) { appendLog(msg) }
                        }
                        line.startsWith("ERROR ") -> {
                            err = line.removePrefix("ERROR ")
                            scope.launch(Dispatchers.Main) { appendLog(line) }
                        }
                        else -> scope.launch(Dispatchers.Main) { appendLog(line) }
                    }
                }
            }
            if (rc == 0) {
                progressFraction = 1f
                progressPct = 100
                progressLabel = "Installation complete! Ready to reboot."
                selectedPath = null
                selectedInfo = null
                toast("DSU installed & ready!")
            } else {
                progressFraction = 0f
                progressPct = 0
                progressLabel = "Install failed: $err"
                toast("Install failed: $err")
            }
            status = withContext(Dispatchers.IO) { DsuController.fetchStatus(context) }
            busy = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val subtitle = when {
        !status.loaded -> "Checking dynamic_system..."
        !status.hasRoot -> "Root access required"
        status.inUse -> "Booted inside DSU"
        status.installed && status.enabled && status.sticky -> "Ready • Sticky mode"
        status.installed && status.enabled -> "Ready • One-shot boot"
        status.installed -> "Installed • Disabled"
        else -> "No DSU installed"
    }

    OneuixScaffold(
        title = "DSU Manager",
        subtitle = subtitle,
        titleAlignment = Alignment.CenterHorizontally,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 10.dp,
                end = 10.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 28.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Top SwitchBar: Enable / Disable installed DSU
            item {
                SwitchBarPreference(
                    title = if (status.enabled) "DSU Enabled" else "DSU Disabled",
                    summary = when {
                        !status.loaded -> "Checking dynamic_system..."
                        !status.hasRoot -> "Root access required"
                        !status.installed -> "Install a .zip, .img, .img.gz, or OTA ROM zip"
                        status.sticky -> "Sticky mode ON (stays in DSU across reboots)"
                        status.enabled -> "One-shot boot (next reboot enters DSU once)"
                        else -> "Toggle ON to boot into DSU on next reboot"
                    },
                    checked = status.enabled,
                    enabled = status.installed && !busy && !status.inUse,
                    onCheckedChange = { enable -> applyEnable(enable, status.sticky) },
                )
            }

            // System Status: 2 rows, 2 individual rounded OneuixCard tiles per row
            item {
                Column(modifier = Modifier.fillMaxWidth()) {
                    PreferenceHeader(title = "System Status")
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatusTile(
                            label = "Root Access",
                            value = if (!status.loaded) "Checking..." else if (status.hasRoot) "Granted (su)" else "Denied",
                            showSpinner = (!status.loaded && refreshingTile == -1) || (busy && refreshingTile == 0),
                            onClick = { if (!busy) refresh(0) },
                            modifier = Modifier.weight(1f),
                        )
                        StatusTile(
                            label = "DSU Userdata",
                            value = if (status.userdataBytes > 0) DsuController.formatGiB(status.userdataBytes) else "None",
                            showSpinner = busy && refreshingTile == 1,
                            onClick = { if (!busy) refresh(1) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatusTile(
                            label = "Free on /data",
                            value = if (status.dataFreeBytes > 0) DsuController.formatGiB(status.dataFreeBytes) else "—",
                            showSpinner = busy && refreshingTile == 2,
                            onClick = { if (!busy) refresh(2) },
                            modifier = Modifier.weight(1f),
                        )
                        val partList = status.partitions.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        val partDisplay = when {
                            partList.isEmpty() -> "—"
                            partList.size == 1 -> "1 part"
                            else -> "${partList.size} parts"
                        }
                        StatusTile(
                            label = "Partitions",
                            value = partDisplay,
                            showSpinner = busy && refreshingTile == 3,
                            onClick = {
                                if (partList.isNotEmpty()) {
                                    showPartitionsDialog = true
                                } else if (!busy) {
                                    refresh(3)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Install New Image Group
            item {
                val fileObj = selectedPath?.let { File(it) }
                val fileSummary = when {
                    fileObj != null -> {
                        val info = selectedInfo
                        if (info != null) {
                            when (info.format) {
                                "ota_payload" -> "OTA payload • ${info.partitions} (${DsuController.formatGiB(info.osBytes)})"
                                "dsu_zip" -> "DSU zip • ${info.partitions} (${DsuController.formatGiB(info.osBytes)})"
                                "gz" -> "${fileObj.name} • Gzip GSI (${DsuController.formatGiB(info.fileSize)})"
                                else -> "${fileObj.name} • ${DsuController.formatGiB(info.fileSize)}"
                            }
                        } else {
                            val sz = runCatching { if (fileObj.isFile) DsuController.formatGiB(fileObj.length()) else "" }.getOrDefault("")
                            if (sz.isNotEmpty()) "${fileObj.name} • $sz" else fileObj.name
                        }
                    }
                    status.installed -> "DSU installed — tap row to select an update"
                    else -> "Pick a .zip, .img, .img.gz, or OTA ROM zip"
                }

                PreferenceGroup(title = "Install Image") {
                    // Source Image row: button dynamically switches Select <-> red Discard
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .oneuixClickable(enabled = !busy) {
                                onOpenPicker { path -> handlePickedFile(path) }
                            }
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                        ) {
                            Text(
                                text = "Source Image",
                                style = OneuixTheme.typography.bodyLarge,
                                color = OneuixTheme.colors.onSurface,
                                maxLines = 1,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = fileSummary,
                                style = OneuixTheme.typography.bodyMedium,
                                color = OneuixTheme.colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (status.installed) {
                            OneuixDestructiveButton(
                                onClick = { showDiscardDialog = true },
                                enabled = !busy && !status.inUse,
                            ) {
                                Text("Discard", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            OneuixButton(
                                onClick = { onOpenPicker { path -> handlePickedFile(path) } },
                                enabled = !busy,
                            ) {
                                Text("Select", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    PreferenceDivider()
                    // Userdata Size dropdown using Oneuix SpinnerPreference
                    SpinnerPreference(
                        title = "Userdata Size",
                        entries = storageEntries,
                        selectedIndex = selectedStorageIdx,
                        enabled = !busy,
                        onSelect = { selectedStorageIdx = it },
                    )
                    PreferenceDivider()
                    SwitchPreference(
                        title = "Sticky mode",
                        summary = if (status.installed && selectedPath == null) {
                            if (status.sticky) "ON — reboots stay in DSU" else "OFF — one-shot boot to DSU"
                        } else {
                            "Stay in DSU across reboots until discarded"
                        },
                        checked = if (status.installed && selectedPath == null) status.sticky else installSticky,
                        enabled = !busy && !(status.installed && selectedPath == null && status.inUse),
                        onCheckedChange = { checked ->
                            if (status.installed && selectedPath == null) {
                                applyEnable(true, checked)
                            } else {
                                installSticky = checked
                            }
                        },
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                    ) {
                        val showRebootAction = status.installed && selectedPath == null
                        OneuixButton(
                            onClick = {
                                if (busy) return@OneuixButton
                                if (showRebootAction) {
                                    showRebootDialog = true
                                    return@OneuixButton
                                }
                                if (!status.hasRoot) {
                                    toast("Root access is required")
                                    return@OneuixButton
                                }
                                if (selectedPath.isNullOrBlank()) {
                                    toast("Select a .zip, .img, or .img.gz file first")
                                    return@OneuixButton
                                }
                                if (status.inUse) {
                                    toast("Reboot to HyperOS before installing")
                                    return@OneuixButton
                                }
                                val lower = selectedPath!!.lowercase(Locale.US)
                                if (!lower.endsWith(".zip") && !lower.endsWith(".img") && !lower.endsWith(".gz")) {
                                    toast("Only .zip, .img, and .img.gz files are supported")
                                    return@OneuixButton
                                }
                                if (status.installed) {
                                    showUpdateDialog = true
                                } else {
                                    runInstall(keepUserdata = false)
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = if (showRebootAction) "Reboot to DSU" else "Install DSU",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // Progress & Logs Card
            if (showProgress) {
                item {
                    PreferenceGroup(title = "Progress") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = progressLabel,
                                    color = OneuixTheme.colors.onSurface,
                                    style = OneuixTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (progressFraction == null) "..." else "$progressPct%",
                                    color = OneuixTheme.colors.primary,
                                    style = OneuixTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            OneuixLinearProgressIndicator(
                                progress = progressFraction,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(12.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 60.dp, max = 140.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(OneuixTheme.colors.background)
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                            ) {
                                Text(
                                    text = logs.joinToString("\n"),
                                    color = OneuixTheme.colors.onSurfaceVariant,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                )
                            }
                        }
                    }
                }
            }

            item {
                FooterPreference(
                    text = "Uses dynamic_system directly via root helper. Tap any status tile to refresh.",
                )
            }
        }
    }

    // Dialog: Existing DSU — Keep vs Discard Userdata
    if (showUpdateDialog) {
        val udText = if (status.userdataBytes > 0) " (${DsuController.formatGiB(status.userdataBytes)})" else ""
        OneuixDialog(
            onDismissRequest = { showUpdateDialog = false },
            title = "DSU already installed",
            message = "Another DSU is currently installed$udText.\n\n" +
                "• Keep userdata: updates OS partitions and preserves your apps & data (best for ROM updates).\n\n" +
                "• Discard userdata: wipes the old DSU and creates a fresh ${storageEntries[selectedStorageIdx].title} image.",
            buttons = listOf(
                OneuixDialogButton("Cancel") {},
                OneuixDialogButton("Discard", destructive = true) {
                    runInstall(keepUserdata = false)
                },
                OneuixDialogButton("Keep data") {
                    runInstall(keepUserdata = true)
                },
            ),
        )
    }

    // Dialog: Discard DSU
    if (showDiscardDialog) {
        OneuixDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = "Discard DSU?",
            message = "This permanently deletes the installed DSU system and its userdata. HyperOS will not be affected.",
            confirmText = "Discard",
            dismissText = "Cancel",
            destructive = true,
            onConfirm = { runDiscard() },
        )
    }

    // Dialog: Active DSU Partitions
    if (showPartitionsDialog) {
        val partList = status.partitions.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val message = partList.joinToString("\n") { "• $it" }
        OneuixDialog(
            onDismissRequest = { showPartitionsDialog = false },
            title = "Installed Partitions (${partList.size})",
            message = message,
            buttons = listOf(
                OneuixDialogButton("Refresh") { refresh(3) },
                OneuixDialogButton("Close") {},
            ),
        )
    }

    // Dialog: Reboot to DSU
    if (showRebootDialog) {
        val modeDesc = if (status.sticky) {
            "Sticky mode is ON — your device will stay in DSU across reboots until discarded."
        } else {
            "One-shot mode is ON — a normal reboot inside DSU will return you to HyperOS."
        }
        OneuixDialog(
            onDismissRequest = { showRebootDialog = false },
            title = "Reboot to DSU?",
            message = modeDesc,
            confirmText = "Reboot",
            dismissText = "Cancel",
            onConfirm = {
                scope.launch(Dispatchers.IO) {
                    if (!status.enabled) {
                        DsuController.runHelper("enable ${if (status.sticky) "1" else "0"}")
                    }
                    DsuController.runHelper("reboot")
                }
            },
        )
    }
}

/**
 * Oneuix-styled destructive button matching OneuixButton geometry,
 * press recoil (OneuixMotion), no Material ripple, and sesl_functional_red.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OneuixDestructiveButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.95f else 1f,
        animationSpec = tween(
            durationMillis = if (pressed) OneuixMotion.RecoilPressMillis else OneuixMotion.RecoilReleaseMillis,
            easing = if (pressed) OneuixMotion.RecoilPress else OneuixMotion.Elastic50,
        ),
        label = "destructive-recoil",
    )
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        Button(
            onClick = onClick,
            modifier = modifier
                .heightIn(min = OneuixTheme.dimensions.buttonMinHeight)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(RoundedCornerShape(OneuixTheme.dimensions.buttonCornerRadius)),
            enabled = enabled,
            interactionSource = source,
            shape = RoundedCornerShape(OneuixTheme.dimensions.buttonCornerRadius),
            colors = ButtonDefaults.buttonColors(
                containerColor = OneuixTheme.extras.destructive,
                contentColor = Color.White,
            ),
            contentPadding = PaddingValues(
                horizontal = OneuixTheme.dimensions.roundButtonPaddingHorizontal,
                vertical = 12.dp,
            ),
            content = content,
        )
    }
}

@Composable
private fun StatusTile(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showSpinner: Boolean = false,
) {
    OneuixCard(
        modifier = modifier,
        shape = RoundedCornerShape(OneuixTheme.dimensions.groupCornerRadius),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .oneuixClickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Text(
                text = label,
                style = OneuixTheme.typography.bodySmall,
                color = OneuixTheme.colors.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = value,
                    style = OneuixTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = OneuixTheme.colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showSpinner) {
                    Spacer(Modifier.width(8.dp))
                    OneuixCircularProgressIndicator(size = OneuixProgressSize.SmallTitle)
                }
            }
        }
    }
}
