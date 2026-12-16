package com.karuhundeveloper.androidvps.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.karuhundeveloper.androidvps.core.RuntimeKind
import com.karuhundeveloper.androidvps.core.RuntimeUi
import com.karuhundeveloper.androidvps.core.ServerController
import com.karuhundeveloper.androidvps.core.ServerState
import com.karuhundeveloper.androidvps.core.SvcStatus
import com.karuhundeveloper.androidvps.ui.Divider
import com.karuhundeveloper.androidvps.ui.EmptyHint
import com.karuhundeveloper.androidvps.ui.LogText
import com.karuhundeveloper.androidvps.ui.Panel
import com.karuhundeveloper.androidvps.ui.ScreenTitle
import com.karuhundeveloper.androidvps.ui.StatusDot
import com.karuhundeveloper.androidvps.ui.StatusPill
import com.karuhundeveloper.androidvps.ui.statusColor
import com.karuhundeveloper.androidvps.ui.theme.Accent
import com.karuhundeveloper.androidvps.ui.theme.AccentInk
import com.karuhundeveloper.androidvps.ui.theme.Danger
import com.karuhundeveloper.androidvps.ui.theme.Line
import com.karuhundeveloper.androidvps.ui.theme.Surface
import com.karuhundeveloper.androidvps.ui.theme.SurfaceRaised
import com.karuhundeveloper.androidvps.ui.theme.TextPrimary
import com.karuhundeveloper.androidvps.ui.theme.TextSecondary
import kotlinx.coroutines.delay

@Composable
fun ServicesScreen(state: ServerState, controller: ServerController) {
    var mode by rememberSaveable { mutableIntStateOf(0) }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp)) {
            ScreenTitle("Services", "Supervised processes, runtimes, databases and schedules.")
            Spacer(Modifier.height(14.dp))
            SegmentedRow(listOf("Processes", "Runtimes", "Databases", "Schedules"), mode) { mode = it }
        }
        when (mode) {
            0 -> ServicesList(state, controller)
            1 -> RuntimesList(controller)
            2 -> DatabasesList(state, controller)
            else -> SchedulesSection(state, controller)
        }
    }
}

@Composable
private fun SegmentedRow(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Surface)
            .border(1.dp, Line, RoundedCornerShape(10.dp))
            .padding(4.dp),
    ) {
        labels.forEachIndexed { index, label ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (index == selected) Accent else Color.Transparent)
                    .selectable(selected = index == selected, role = Role.Tab) { onSelect(index) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (index == selected) AccentInk else TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ServicesList(state: ServerState, controller: ServerController) {
    var expanded by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    if (state.services.isEmpty()) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Panel {
                EmptyHint(
                    when {
                        !state.rootGranted -> "Root access is required. Open Settings and grant it in Magisk/KernelSU/APatch."
                        !state.rootfsReady -> "No Debian tree found at ${state.rootfsPath}. Set it up from Home."
                        else -> "No services available yet. Install the stack from Home."
                    },
                )
            }
        }
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(state.services, key = { it.id }) { service ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(service.status, 10.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(service.label, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                        Text(service.detail, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                    }
                    StatusPill(service.status)
                }

                if (service.message != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        service.message,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (service.status == SvcStatus.ERROR) Danger else TextSecondary,
                    )
                }

                service.endpoint?.let { endpoint ->
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            endpoint,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = Accent,
                            maxLines = 1,
                        )
                        TextButton(onClick = { copy(context, endpoint, "Endpoint") }) {
                            Text("Copy", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-start", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                        Text(
                            if (service.autoStart) {
                                "Starts when the tree comes up (boot or Start server)."
                            } else {
                                "Manual only."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                        )
                    }
                    Switch(
                        checked = service.autoStart,
                        onCheckedChange = { controller.setAutoStart(service.id, it) },
                        modifier = Modifier.semantics {
                            contentDescription = "Auto-start ${service.label}"
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = AccentInk,
                            checkedTrackColor = Accent,
                            uncheckedThumbColor = TextSecondary,
                            uncheckedTrackColor = SurfaceRaised,
                        ),
                    )
                }

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        statusText(service.status),
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor(service.status),
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = {
                        expanded = if (expanded == service.id) null else service.id
                    }) {
                        Text(
                            if (expanded == service.id) "Hide logs" else "Logs",
                            style = MaterialTheme.typography.labelLarge,
                            color = TextSecondary,
                        )
                    }
                    Spacer(Modifier.width(6.dp))
                    if (service.status == SvcStatus.RUNNING || service.status == SvcStatus.STARTING) {
                        FilledIconButton(
                            onClick = { controller.stopService(service.id) },
                            modifier = Modifier.size(48.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = SurfaceRaised,
                                contentColor = Danger,
                            ),
                        ) {
                            Icon(
                                Icons.Outlined.Stop,
                                contentDescription = "Stop ${service.label}",
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        FilledIconButton(
                            onClick = { controller.startService(service.id) },
                            modifier = Modifier.size(48.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = Accent,
                                contentColor = AccentInk,
                            ),
                        ) {
                            Icon(
                                Icons.Outlined.PlayArrow,
                                contentDescription = "Start ${service.label}",
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                if (expanded == service.id) {
                    Spacer(Modifier.height(12.dp))
                    Divider()
                    Spacer(Modifier.height(12.dp))
                    LogText(service.logs.takeLast(40), maxLines = 40)
                }
            }
        }
    }
}

@Composable
private fun RuntimesList(controller: ServerController) {
    val runtimes by controller.runtimes.state.collectAsStateWithLifecycle()
    val busy by controller.runtimes.busy.collectAsStateWithLifecycle()
    val log by controller.runtimes.log.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var dialogKind by remember { mutableStateOf<String?>(null) }

    // Jump to the operation log as soon as an install starts, then keep it in view.
    LaunchedEffect(busy, log.size) {
        if (busy != null && log.isNotEmpty()) {
            delay(120)
            runCatching { listState.animateScrollToItem(RuntimeKind.entries.size) }
        }
    }

    if (!controller.rootfs.installed) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Panel { EmptyHint("Adopt or install Debian from Home before adding runtimes.") }
        }
        return
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(RuntimeKind.entries, key = { it.name }) { kind ->
            RuntimeCard(
                kind = kind,
                entries = runtimes.filter { it.kind == kind },
                busyId = busy,
                controller = controller,
                onInstallStarted = { dialogKind = kind.label },
            )
        }
        if (log.isNotEmpty()) {
            item {
                Panel {
                    Text(
                        if (busy != null) "Working…" else "Last operation",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                    )
                    if (busy != null) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = Accent,
                            trackColor = TextSecondary.copy(alpha = 0.15f),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    LogText(log.takeLast(14), maxLines = 14)
                }
            }
        }
    }

    // Streaming install dialog: progress bar plus the full chroot output.
    if (dialogKind != null) {
        AlertDialog(
            onDismissRequest = { if (busy == null) dialogKind = null },
            title = { Text(if (busy != null) "Installing $dialogKind" else "$dialogKind install finished") },
            text = {
                Column {
                    if (busy != null) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = Accent,
                            trackColor = TextSecondary.copy(alpha = 0.15f),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Running inside Debian at ${controller.paths.rootfsPath}. " +
                                "This can take several minutes; the log below streams from the chroot.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    LogText(log.takeLast(200), maxLines = 18)
                }
            },
            confirmButton = {
                TextButton(onClick = { dialogKind = null }, enabled = busy == null) {
                    Text(if (busy == null) "Close" else "Working…", color = Accent)
                }
            },
            containerColor = SurfaceRaised,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuntimeCard(
    kind: RuntimeKind,
    entries: List<RuntimeUi>,
    busyId: String?,
    controller: ServerController,
    onInstallStarted: () -> Unit,
) {
    val busy = busyId != null
    val default = controller.runtimes.defaultVersion(kind)
    val available = controller.runtimes.availableVersions(kind)
        .filter { version -> entries.none { it.version == version } }

    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(kind.label, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.weight(1f))
            if (default != null) {
                Text(
                    "default $default",
                    style = MaterialTheme.typography.labelSmall,
                    color = Accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(Accent.copy(alpha = 0.12f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            } else if (entries.isEmpty()) {
                Text("not installed", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
            }
        }

        if (entries.isEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(description(kind), style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }

        entries.forEachIndexed { index, entry ->
            if (index > 0) Divider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(entry.label, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                    Text(
                        entry.detail,
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = TextSecondary,
                        maxLines = 1,
                    )
                }
                if (supportsDefault(kind)) {
                    if (entry.version == default) {
                        Text("default", style = MaterialTheme.typography.labelSmall, color = Accent)
                    } else {
                        TextButton(
                            onClick = { controller.runtimes.setDefault(kind, entry.version) },
                            enabled = !busy,
                        ) {
                            Text("Set default", style = MaterialTheme.typography.labelSmall, color = Accent)
                        }
                    }
                }
                TextButton(
                    onClick = { controller.runtimes.uninstall(kind, entry.version) },
                    enabled = !busy,
                ) {
                    Text("Remove", style = MaterialTheme.typography.labelSmall, color = Danger)
                }
            }
        }

        if (available.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                available.forEach { version ->
                    val id = "${kind.key}:$version"
                    val installing = busyId == id
                    OutlinedButton(
                        onClick = {
                            onInstallStarted()
                            controller.runtimes.install(kind, version)
                        },
                        enabled = !busy,
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            when {
                                installing -> "Installing…"
                                kind == RuntimeKind.HERMES -> "Install Hermes"
                                kind == RuntimeKind.NINEROUTER -> "Install 9Router"
                                version.isBlank() || version == "latest" || version == "system" -> "Install"
                                else -> "Install $version"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (installing) TextSecondary else Accent,
                        )
                    }
                }
            }
        }

        if (busyId != null && busyId.startsWith("${kind.key}:")) {
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = Accent,
                trackColor = TextSecondary.copy(alpha = 0.15f),
            )
        }
    }
}

@Composable
private fun DatabasesList(state: ServerState, controller: ServerController) {
    LazyColumn(
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            DatabasesSection(state, controller)
        }
    }
}

private fun supportsDefault(kind: RuntimeKind): Boolean = when (kind) {
    RuntimeKind.PHP, RuntimeKind.NODE, RuntimeKind.GO, RuntimeKind.PYTHON -> true
    else -> false
}

private fun description(kind: RuntimeKind): String = when (kind) {
    RuntimeKind.PHP -> "Install several PHP versions side by side from the Sury repository. The default one runs PHP-FPM."
    RuntimeKind.NODE -> "Node versions come from nvm. The stack's Node 22 at /usr/local/bin/node keeps running the demo app."
    RuntimeKind.GO -> "Official Go arm64 tarballs, kept in a GVM-style directory."
    RuntimeKind.PYTHON -> "Debian's Python 3 with venv and pip. One click, then projects can use virtualenvs."
    RuntimeKind.HERMES -> "Nous Research Hermes Agent in /opt/hermes, served on port 8642. Installs Python, a venv and the agent inside the chroot."
    RuntimeKind.NINEROUTER -> "9Router: a local AI router (Node.js) on port 20128, reachable from this phone and the LAN."
    RuntimeKind.CADDY -> "A second web server. Switch to it in Settings; nginx stays installed."
    RuntimeKind.MARIADB -> "MySQL-compatible database, bound to 127.0.0.1."
    RuntimeKind.POSTGRES -> "Supervised SQL on 127.0.0.1:5432. Credentials are in /root/.avps/postgres.cnf."
    RuntimeKind.SSH -> "OpenSSH server for remote shell access. Enable and set the port in Settings."
    RuntimeKind.SUPERVISOR -> "Runs Laravel queue workers and other long-lived commands for projects."
}

private fun statusText(status: SvcStatus): String = when (status) {
    SvcStatus.RUNNING -> "Process is up"
    SvcStatus.STARTING -> "Starting"
    SvcStatus.ERROR -> "Process failed"
    SvcStatus.STOPPED -> "Stopped"
}

private fun copy(context: Context, text: String, label: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
}
