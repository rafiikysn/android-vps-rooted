package com.karuhundeveloper.androidvps.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.karuhundeveloper.androidvps.BuildConfig
import com.karuhundeveloper.androidvps.core.AppRelease
import com.karuhundeveloper.androidvps.core.Rootfs
import com.karuhundeveloper.androidvps.core.RuntimeKind
import com.karuhundeveloper.androidvps.core.ServerController
import com.karuhundeveloper.androidvps.core.ServerState
import com.karuhundeveloper.androidvps.core.Updater
import com.karuhundeveloper.androidvps.ui.Panel
import com.karuhundeveloper.androidvps.ui.ScreenTitle
import com.karuhundeveloper.androidvps.ui.SectionHeader
import com.karuhundeveloper.androidvps.ui.bytes
import com.karuhundeveloper.androidvps.ui.theme.Accent
import com.karuhundeveloper.androidvps.ui.theme.AccentInk
import com.karuhundeveloper.androidvps.ui.theme.Danger
import com.karuhundeveloper.androidvps.ui.theme.Line
import com.karuhundeveloper.androidvps.ui.theme.SurfaceRaised
import com.karuhundeveloper.androidvps.ui.theme.TextPrimary
import com.karuhundeveloper.androidvps.ui.theme.TextSecondary
import kotlinx.coroutines.launch
import java.io.File

private const val PHANTOM_COMMAND =
    "adb shell device_config put activity_manager max_phantom_processes 2147483647"

@Composable
fun SettingsScreen(state: ServerState, controller: ServerController) {
    val context = LocalContext.current
    val power = context.getSystemService(PowerManager::class.java)
    var ignoring by remember {
        mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName))
    }
    var confirmReset by remember { mutableStateOf(false) }
    val runtimes by controller.runtimes.state.collectAsStateWithLifecycle()
    val sshInstalled = runtimes.any { it.kind == RuntimeKind.SSH }
    val caddyInstalled = runtimes.any { it.kind == RuntimeKind.CADDY }
    var portText by remember(state.sshPort) { mutableStateOf(state.sshPort.toString()) }
    var mcpPortText by remember(state.mcpPort) { mutableStateOf(state.mcpPort.toString()) }
    var rootfsText by remember(state.rootfsPath) { mutableStateOf(state.rootfsPath) }
    var manifestMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    val exportManifest = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val result = runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(controller.projects.manifestJson().toByteArray())
            } ?: error("Could not open the selected file.")
        }
        manifestMessage = result.fold(
            onSuccess = { "Manifest exported." },
            onFailure = { "Export failed: ${it.message}" },
        )
    }
    val importManifest = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val result = runCatching {
            val text = context.contentResolver.openInputStream(uri)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: error("Could not read the selected file.")
            controller.projects.importManifest(text)
        }
        manifestMessage = result.fold(
            onSuccess = { it ?: "Manifest imported. Check the Projects tab." },
            onFailure = { "Import failed: ${it.message}" },
        )
    }

    var backupBusy by remember { mutableStateOf(false) }
    var backupMessage by remember { mutableStateOf<String?>(null) }
    var pendingBackup by remember { mutableStateOf<File?>(null) }

    val saveBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/gzip"),
    ) { uri ->
        val file = pendingBackup
        pendingBackup = null
        if (uri == null || file == null) return@rememberLauncherForActivityResult
        val result = runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out) }
            } ?: error("Could not open the selected file.")
        }
        backupMessage = result.fold(
            onSuccess = { "Backup saved." },
            onFailure = { "Save failed: ${it.message}" },
        )
    }

    val pickRestore = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null || backupBusy) return@rememberLauncherForActivityResult
        backupBusy = true
        backupMessage = "Restoring…"
        scope.launch {
            val result = runCatching {
                val staged = File(context.cacheDir, "avps-restore.tar.gz")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    staged.outputStream().use { input.copyTo(it) }
                } ?: error("Could not read the selected file.")
                controller.backups.restore(staged).getOrThrow()
            }
            backupBusy = false
            backupMessage = result.fold(
                onSuccess = { "Backup restored. Project files were merged into their folders." },
                onFailure = { "Restore failed: ${it.message}" },
            )
        }
    }

    fun createBackup() {
        if (backupBusy) return
        backupBusy = true
        backupMessage = "Creating backup…"
        scope.launch {
            controller.backups.create().fold(
                onSuccess = { result ->
                    pendingBackup = result.file
                    backupMessage = buildString {
                        append("${result.projects} project(s)")
                        if (result.databases > 0) append(", ${result.databases} database(s)")
                        append(", ${bytes(result.bytes)}. Choose where to save it.")
                    }
                    backupBusy = false
                    saveBackup.launch("androidvps-backup.tar.gz")
                },
                onFailure = {
                    backupBusy = false
                    backupMessage = "Backup failed: ${it.message}"
                },
            )
        }
    }

    val updater = remember { Updater(context) }
    var releases by remember { mutableStateOf(updater.cachedReleases()) }
    var checking by remember { mutableStateOf(false) }
    var updateError by remember { mutableStateOf<String?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var showChangelog by remember { mutableStateOf(false) }
    var changelog by remember { mutableStateOf(updater.cachedChangelog()) }
    var changelogLoading by remember { mutableStateOf(false) }
    val latest = releases.firstOrNull { !it.prerelease && it.apk != null }
    val hasUpdate = latest?.let { updater.isNewer(it.tag) } == true

    fun checkForUpdates() {
        if (checking) return
        checking = true
        updateError = null
        scope.launch {
            runCatching { updater.releases() }
                .onSuccess { releases = it }
                .onFailure { updateError = it.message ?: "Could not reach GitHub." }
            checking = false
        }
    }

    fun downloadAndInstall(release: AppRelease) {
        if (downloading) return
        if (!updater.canInstallPackages()) {
            updateError = "Allow this app to install unknown apps, then tap again."
            updater.requestInstallPermission()
            return
        }
        downloading = true
        progress = 0f
        updateError = null
        scope.launch {
            runCatching { updater.download(release) { value -> progress = value } }
                .onSuccess { apk -> runCatching { updater.install(apk) } }
                .onFailure { updateError = it.message ?: "Download failed." }
            downloading = false
        }
    }

    fun openChangelog() {
        showChangelog = true
        if (changelogLoading) return
        changelogLoading = true
        scope.launch {
            changelog = updater.changelog()
            changelogLoading = false
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        ignoring = power.isIgnoringBatteryOptimizations(context.packageName)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        ScreenTitle("Settings", "Keep the server alive and manage its storage.")

        SectionHeader("Root & boot")
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Root access", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    Text(
                        when {
                            state.rootGranted -> "Granted. Commands run through libsu as real root."
                            else -> "Not granted. This build only works on a rooted phone (Magisk/KernelSU/APatch)."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (state.rootGranted) TextSecondary else Danger,
                    )
                }
                if (!state.rootGranted) {
                    TextButton(onClick = { controller.requestRootAccess() }) {
                        Text("Request", color = Accent)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("Root filesystem", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
            Text(
                state.rootfsPath,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = if (state.rootfsReady) Accent else TextSecondary,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = rootfsText,
                    onValueChange = { rootfsText = it.trim() },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Path", color = TextSecondary) },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Accent,
                        unfocusedBorderColor = Line,
                        focusedContainerColor = SurfaceRaised,
                        unfocusedContainerColor = SurfaceRaised,
                        cursorColor = Accent,
                    ),
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    onClick = { controller.setRootfsPath(rootfsText) },
                    enabled = rootfsText.startsWith("/") && rootfsText.trimEnd('/') != state.rootfsPath,
                ) {
                    Text("Use", color = Accent)
                }
            }
            Text(
                "An existing Debian (for example /data/local/debian from Termux) is adopted in place — " +
                    "nothing is downloaded or moved.",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
            Spacer(Modifier.height(12.dp))
            ToggleRow(
                title = "Auto-start when the phone boots",
                detail = when {
                    !state.rootGranted -> "Needs root: the hook is written to /data/adb/service.d."
                    state.rebootAutostart -> "Active. The chroot starts itself after the next reboot."
                    else -> "Off. Nothing starts until you open the app and press Start server."
                },
                checked = state.rebootAutostart,
                description = "Start the Linux services when the phone boots",
                onCheckedChange = { controller.setRebootAutostart(it) },
            )
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    !state.rootfsReady -> "Rootfs not ready."
                    state.chrootPid != null -> "Chroot running · pid ${state.chrootPid} · mounts live in a private namespace."
                    else -> "Chroot stopped."
                },
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
        }

        SectionHeader("Device")
        Panel {
            Text("Battery optimization", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                if (ignoring) {
                    "Exempt. Android will not freeze the server when the screen is off."
                } else {
                    "Not exempt. Some phones stop background processes after a while."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${context.packageName}"),
                            )
                        )
                    }
                },
                enabled = !ignoring,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = AccentInk),
            ) {
                Text(if (ignoring) "Already exempt" else "Request exemption")
            }
        }

        Panel {
            Text("Phantom process killer", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                "Android 12+ may kill child processes with signal 9 when more than 32 are running. If services die without a log, raise the limit once from a computer with ADB:",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SurfaceRaised)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    PHANTOM_COMMAND,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = TextPrimary,
                )
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { copy(context, PHANTOM_COMMAND) }) {
                    Text("Copy", color = Accent)
                }
            }
        }

        SectionHeader("Server")
        Panel {
            Row {
                Column(Modifier.weight(1f)) {
                    Text("Local address", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    Text(
                        state.localIp?.let { "http://$it:8080" } ?: "Not connected to Wi-Fi",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            TextButton(
                onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "AndroidVPS diagnostics")
                        putExtra(Intent.EXTRA_TEXT, controller.exportLogs())
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "Export logs"))
                    }
                },
            ) {
                Text("Export logs", color = Accent)
            }
        }

        SectionHeader("Projects")
        Panel {
            Text("Project manifest", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                "Export the project list — name, runtime, port, command and web root — as JSON, or import it on another install. Project files are not included.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(6.dp))
            Row {
                TextButton(onClick = { exportManifest.launch("androidvps-projects.json") }) {
                    Text("Export", color = Accent)
                }
                TextButton(
                    onClick = { importManifest.launch(arrayOf("application/json", "text/plain", "*/*")) },
                ) {
                    Text("Import", color = Accent)
                }
            }
            manifestMessage?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            }
        }

        SectionHeader("Backups")
        Panel {
            Text("Project backup", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                "One .tar.gz with every project folder, the manifest, and MariaDB dumps. node_modules, vendor and .git are skipped because they can be reinstalled.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(6.dp))
            Row {
                TextButton(onClick = { createBackup() }, enabled = !backupBusy) {
                    Text(if (backupBusy) "Working…" else "Create backup", color = Accent)
                }
                TextButton(
                    onClick = { pickRestore.launch(arrayOf("application/gzip", "application/x-gzip", "*/*")) },
                    enabled = !backupBusy,
                ) {
                    Text("Restore", color = Accent)
                }
            }
            if (backupBusy) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = Accent,
                    trackColor = TextSecondary.copy(alpha = 0.15f),
                )
            }
            backupMessage?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "Restoring merges files into the project folders and imports the archived manifest. Backups skip node_modules, vendor and .git, so reinstall dependencies if you restore onto a new install.",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
        }

        SectionHeader("Remote access")
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("SSH server", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    Text(
                        when {
                            !sshInstalled -> "Install OpenSSH from Services → Runtimes first."
                            state.sshEnabled -> "Listening on port ${state.sshPort}. Key auth is enabled."
                            else -> "Installed but stopped."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
                Switch(
                    checked = state.sshEnabled,
                    onCheckedChange = { controller.setSshEnabled(it) },
                    modifier = Modifier.semantics {
                        contentDescription = "Enable SSH server"
                    },
                    enabled = sshInstalled,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = AccentInk,
                        checkedTrackColor = Accent,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = SurfaceRaised,
                    ),
                )
            }
            if (sshInstalled) {
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = portText,
                    onValueChange = { raw -> portText = raw.filter { it.isDigit() }.take(5) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Port", color = TextSecondary) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Accent,
                        unfocusedBorderColor = Line,
                        focusedContainerColor = SurfaceRaised,
                        unfocusedContainerColor = SurfaceRaised,
                        cursorColor = Accent,
                    ),
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Password sign-in", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                        Text(
                            if (state.sshPasswordAuth) {
                                "Allowed. Set a root password in the terminal with passwd."
                            } else {
                                "Disabled. Use a key in ~/.ssh/authorized_keys."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                        )
                    }
                    Switch(
                        checked = state.sshPasswordAuth,
                        onCheckedChange = { controller.setSshPasswordAuth(it) },
                        modifier = Modifier.semantics {
                            contentDescription = "Allow SSH password sign-in"
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = AccentInk,
                            checkedTrackColor = Accent,
                            uncheckedThumbColor = TextSecondary,
                            uncheckedTrackColor = SurfaceRaised,
                        ),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Allowed range: 1024–65535. Put your public key in ~/.ssh/authorized_keys.",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                    TextButton(
                        onClick = { portText.toIntOrNull()?.let(controller::setSshPort) },
                        enabled = (portText.toIntOrNull() ?: 0) in 1024..65535 &&
                            portText.toIntOrNull() != state.sshPort,
                    ) {
                        Text("Apply", color = Accent)
                    }
                }
            }
        }

        SectionHeader("MCP server")
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("MCP server", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    Text(
                        when {
                            !state.mcpEnabled -> "Off. Let AI clients manage projects and services over HTTP."
                            state.mcpRunning -> "Listening on ${state.mcpEndpoint ?: "port ${state.mcpPort}"}."
                            else -> "Enabled but not listening. Check the error below."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
                Switch(
                    checked = state.mcpEnabled,
                    onCheckedChange = { controller.setMcpEnabled(it) },
                    modifier = Modifier.semantics {
                        contentDescription = "Enable MCP server"
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = AccentInk,
                        checkedTrackColor = Accent,
                        uncheckedThumbColor = TextSecondary,
                        uncheckedTrackColor = SurfaceRaised,
                    ),
                )
            }
            if (state.mcpEnabled) {
                state.mcpEndpoint?.let { endpoint ->
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            endpoint,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = Accent,
                        )
                        TextButton(onClick = { copy(context, endpoint, "MCP endpoint") }) {
                            Text("Copy", color = TextSecondary)
                        }
                    }
                    Text(
                        "MCP client URL. Add the bearer token below as an Authorization header.",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                }
                state.mcpError?.let { error ->
                    Spacer(Modifier.height(6.dp))
                    Text(error, style = MaterialTheme.typography.labelSmall, color = Danger)
                }
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = mcpPortText,
                    onValueChange = { raw -> mcpPortText = raw.filter { it.isDigit() }.take(5) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Port", color = TextSecondary) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Accent,
                        unfocusedBorderColor = Line,
                        focusedContainerColor = SurfaceRaised,
                        unfocusedContainerColor = SurfaceRaised,
                        cursorColor = Accent,
                    ),
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Allowed range: 1024–65535. Outbound connections are not affected.",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary,
                    )
                    TextButton(
                        onClick = { mcpPortText.toIntOrNull()?.let(controller::setMcpPort) },
                        enabled = (mcpPortText.toIntOrNull() ?: 0) in 1024..65535 &&
                            mcpPortText.toIntOrNull() != state.mcpPort,
                    ) {
                        Text("Apply", color = Accent)
                    }
                }
                Spacer(Modifier.height(10.dp))
                ToggleRow(
                    title = "Allow LAN access",
                    detail = if (state.mcpAllowLan) {
                        "Listening on all interfaces. Any device on the network needs the token."
                    } else {
                        "Loopback only. Use 127.0.0.1 from this phone or an ADB port forward."
                    },
                    checked = state.mcpAllowLan,
                    description = "Allow MCP connections from the local network",
                    onCheckedChange = { controller.setMcpAllowLan(it) },
                )
                Spacer(Modifier.height(10.dp))
                ToggleRow(
                    title = "Shell command tool",
                    detail = if (state.mcpAllowShell) {
                        "run_command can execute anything as root inside Debian. Keep the token private."
                    } else {
                        "Disabled. Management tools can still start and stop projects and services."
                    },
                    checked = state.mcpAllowShell,
                    description = "Allow the MCP shell command tool",
                    onCheckedChange = { controller.setMcpAllowShell(it) },
                )
                Spacer(Modifier.height(12.dp))
                Text("Bearer token", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                Text(
                    "Every request must send this token. Rotate it if you share the endpoint by mistake.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { copy(context, controller.mcpToken(), "MCP token") }) {
                        Text("Copy token", color = Accent)
                    }
                    TextButton(
                        onClick = {
                            val token = controller.regenerateMcpToken()
                            copy(context, token, "MCP token")
                        },
                    ) {
                        Text("New token", color = TextSecondary)
                    }
                }
                Text(
                    "MCP runs while the AndroidVPS process is alive. Keep the server running to stay reachable when the app is in the background.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
        }

        SectionHeader("Web server")
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("nginx", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    Text(
                        "Installed with the stack. Listens on port 8080.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
                RadioButton(
                    selected = state.webServer == "nginx",
                    onClick = { controller.setWebServer("nginx") },
                    modifier = Modifier.semantics {
                        contentDescription = "Use nginx as the web server"
                    },
                    colors = RadioButtonDefaults.colors(selectedColor = Accent, unselectedColor = TextSecondary),
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Caddy", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                    Text(
                        if (caddyInstalled) {
                            "Installed. Uses /etc/caddy/Caddyfile and port 8080."
                        } else {
                            "Install Caddy from Services → Runtimes to use it."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                }
                RadioButton(
                    selected = state.webServer == "caddy",
                    onClick = { controller.setWebServer("caddy") },
                    modifier = Modifier.semantics {
                        contentDescription = "Use Caddy as the web server"
                    },
                    enabled = caddyInstalled,
                    colors = RadioButtonDefaults.colors(selectedColor = Accent, unselectedColor = TextSecondary),
                )
            }
        }

        Panel {
            Text("Debian root filesystem", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                when {
                    state.installing -> "Working…"
                    state.phase is Rootfs.Phase.Ready -> "Installed at ${state.rootfsPath}. Removing it deletes every file inside Debian."
                    else -> "Not installed."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { confirmReset = true },
                enabled = state.phase is Rootfs.Phase.Ready && !state.installing,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SurfaceRaised,
                    contentColor = Danger,
                ),
            ) {
                Text("Remove Debian")
            }
        }

        SectionHeader("Updates")
        Panel {
            Text(
                "AndroidVPS ${updater.currentVersion}",
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                when {
                    checking -> "Checking GitHub releases…"
                    updateError != null -> updateError!!
                    latest == null -> "No release found yet."
                    hasUpdate -> "${latest.name} is available. You have ${updater.currentVersion}."
                    else -> "You are on the latest release."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (updateError != null) Danger else TextSecondary,
            )
            if (hasUpdate && latest != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    buildString {
                        append(latest.tag)
                        latest.apk?.size?.takeIf { it > 0 }?.let {
                            append(" · ")
                            append("%.1f MB".format(it / 1024.0 / 1024.0))
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
            if (downloading) {
                Spacer(Modifier.height(12.dp))
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                    color = Accent,
                    trackColor = TextSecondary.copy(alpha = 0.15f),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Downloading ${(progress * 100).toInt()}%…",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { checkForUpdates() },
                enabled = !checking && !downloading,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(containerColor = SurfaceRaised, contentColor = Accent),
            ) {
                Text(if (checking) "Checking…" else "Check for updates")
            }
            if (hasUpdate && latest != null) {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { downloadAndInstall(latest) },
                    enabled = !downloading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = AccentInk),
                ) {
                    Text(if (downloading) "Downloading…" else "Download and install")
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { openChangelog() }) {
                    Text("Changelog", color = Accent)
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse(
                                        latest?.let {
                                            "https://github.com/rafiikysn/android-vps-rooted/releases/tag/${it.tag}"
                                        } ?: "https://github.com/rafiikysn/android-vps-rooted/releases",
                                    ),
                                ),
                            )
                        }
                    },
                ) {
                    Text("GitHub", color = TextSecondary)
                }
            }
        }

        SectionHeader("About")
        Panel {
            Text("AndroidVPS ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                "Debian runs in a native chroot inside a private mount namespace, started through libsu (Magisk/KernelSU/APatch). No proot, no fake root. cloudflared is bundled from Cloudflare (Apache-2.0). The app itself is GPL-3.0.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
        }
        Spacer(Modifier.height(8.dp))
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("Remove Debian?") },
            text = { Text("Every file, database and site inside Debian will be deleted. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    controller.reset()
                }) {
                    Text("Remove", color = Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = SurfaceRaised,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
        )
    }

    if (showChangelog) {
        AlertDialog(
            onDismissRequest = { showChangelog = false },
            title = { Text("Changelog") },
            text = {
                Column {
                    if (changelogLoading) {
                        Text(
                            "Fetching the latest changelog…",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    SelectionContainer {
                        Text(
                            changelog.ifBlank { "No changelog yet." },
                            modifier = Modifier
                                .heightIn(max = 460.dp)
                                .verticalScroll(rememberScrollState()),
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextSecondary,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showChangelog = false }) {
                    Text("Close", color = Accent)
                }
            },
            containerColor = SurfaceRaised,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
        )
    }
}

private fun copy(context: Context, text: String, label: String = "AndroidVPS") {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}

@Composable
private fun ToggleRow(
    title: String,
    detail: String,
    checked: Boolean,
    description: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.semantics { contentDescription = description },
            colors = SwitchDefaults.colors(
                checkedThumbColor = AccentInk,
                checkedTrackColor = Accent,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = SurfaceRaised,
            ),
        )
    }
}
