package com.karuhundeveloper.androidvps.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.karuhundeveloper.androidvps.core.Rootfs
import com.karuhundeveloper.androidvps.core.ServerController
import com.karuhundeveloper.androidvps.core.ServerState
import com.karuhundeveloper.androidvps.core.ServiceUi
import com.karuhundeveloper.androidvps.core.SvcStatus
import com.karuhundeveloper.androidvps.ui.Divider
import com.karuhundeveloper.androidvps.ui.EmptyHint
import com.karuhundeveloper.androidvps.ui.LogText
import com.karuhundeveloper.androidvps.ui.MetricsPanel
import com.karuhundeveloper.androidvps.ui.Panel
import com.karuhundeveloper.androidvps.ui.PrimaryButton
import com.karuhundeveloper.androidvps.ui.SectionHeader
import com.karuhundeveloper.androidvps.ui.StatusDot
import com.karuhundeveloper.androidvps.ui.StatusPill
import com.karuhundeveloper.androidvps.ui.statusColor
import com.karuhundeveloper.androidvps.ui.statusLabel
import com.karuhundeveloper.androidvps.ui.theme.Accent
import com.karuhundeveloper.androidvps.ui.theme.Danger
import com.karuhundeveloper.androidvps.ui.theme.TextPrimary
import com.karuhundeveloper.androidvps.ui.theme.TextSecondary

@Composable
fun HomeScreen(
    state: ServerState,
    controller: ServerController,
    onServices: () -> Unit,
    onTunnel: () -> Unit,
) {
    val context = LocalContext.current
    val metrics by controller.metrics.state.collectAsStateWithLifecycle()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Header(state)

        MetricsPanel(metrics)

        PrimaryButton(
            text = if (state.running) "Stop server" else "Start server",
            icon = if (state.running) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
            enabled = state.phase is Rootfs.Phase.Ready && (state.stackInstalled || state.services.isNotEmpty()),
            onClick = {
                if (state.running) controller.stopAll() else controller.startAll()
            },
        )

        if (state.running && state.localIp != null) {
            val url = "http://${state.localIp}:8080"
            TextButton(onClick = { openUrl(context, url) }) {
                Text(url, style = MaterialTheme.typography.labelLarge, color = Accent)
            }
        }

        when (val phase = state.phase) {
            is Rootfs.Phase.Ready -> if (!state.stackInstalled) StackCard(state, controller)
            else -> SetupCard(phase, state, controller)
        }

        SectionHeader(
            "Services",
            if (state.services.isNotEmpty()) "Manage" else null,
            onServices,
        )
        Panel {
            if (state.services.isEmpty()) {
                EmptyHint(
                    if (state.phase is Rootfs.Phase.Ready) {
                        "Install the stack to add nginx, PHP, Node.js and MariaDB."
                    } else {
                        "Install Debian first."
                    }
                )
            } else {
                state.services.forEachIndexed { index, service ->
                    if (index > 0) Divider()
                    ServiceLine(service)
                }
            }
        }

        TunnelCard(state, onTunnel)

        SectionHeader("Activity")
        Panel {
            LogText(state.activity.takeLast(8), maxLines = 8)
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun Header(state: ServerState) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "ANDROIDVPS",
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                if (state.running) "Server running" else "Server stopped",
                style = MaterialTheme.typography.headlineSmall,
                color = TextPrimary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                if (state.running) {
                    "Debian is serving on this network."
                } else {
                    "A Debian server, on this phone."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
            )
        }
        Spacer(Modifier.width(12.dp))
        StatusPill(if (state.running) SvcStatus.RUNNING else SvcStatus.STOPPED)
    }
}

@Composable
private fun SetupCard(phase: Rootfs.Phase, state: ServerState, controller: ServerController) {
    Panel {
        Text("Set up Debian", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        Text(
            if (state.rootGranted) {
                "A Debian 12 arm64 tree in ${state.rootfsPath}. An existing one (Termux, chroot-distro) " +
                    "is adopted in place and is never downloaded again."
            } else {
                "This build needs root (Magisk/KernelSU/APatch). Grant it in Settings, then the " +
                    "existing Debian at ${state.rootfsPath} is picked up automatically."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
        )
        Spacer(Modifier.height(14.dp))
        when (phase) {
            is Rootfs.Phase.Downloading -> {
                val fraction = if (phase.total > 0) {
                    (phase.bytes.toFloat() / phase.total.toFloat()).coerceIn(0f, 1f)
                } else null
                Text(
                    if (phase.total > 0) {
                        "Downloading ${mb(phase.bytes)} of ${mb(phase.total)}"
                    } else {
                        "Downloading ${mb(phase.bytes)}"
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(10.dp))
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth(),
                        color = Accent,
                        trackColor = TextSecondary.copy(alpha = 0.15f),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Accent,
                        trackColor = TextSecondary.copy(alpha = 0.15f),
                    )
                }
            }
            is Rootfs.Phase.Extracting -> {
                Text(
                    "Unpacking Debian · ${phase.entries} files",
                    style = MaterialTheme.typography.labelLarge,
                    color = TextSecondary,
                )
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                    color = Accent,
                    trackColor = TextSecondary.copy(alpha = 0.15f),
                )
            }
            is Rootfs.Phase.Failed -> {
                Text(phase.message, style = MaterialTheme.typography.bodyMedium, color = Danger)
                Spacer(Modifier.height(12.dp))
                PrimaryButton("Retry", enabled = !state.installing) { controller.installRootfs() }
            }
            else -> {
                PrimaryButton(
                    "Install Debian",
                    enabled = !state.installing,
                ) { controller.installRootfs() }
            }
        }
    }
}

@Composable
private fun StackCard(state: ServerState, controller: ServerController) {
    var maria by rememberSaveable { mutableStateOf(false) }
    Panel {
        Text("Install the stack", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(6.dp))
        Text(
            "nginx on 8080, PHP 8 with SQLite, Node.js on 3000. MariaDB is optional and stays on 127.0.0.1.",
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = maria,
                onCheckedChange = { maria = it },
                modifier = Modifier.semantics {
                    contentDescription = "Include MariaDB in the stack"
                },
                colors = CheckboxDefaults.colors(checkedColor = Accent, checkmarkColor = MaterialTheme.colorScheme.background),
            )
            Text("Include MariaDB", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
        }
        Spacer(Modifier.height(10.dp))
        if (state.stackInstalling) {
            Text(
                "Installing packages…",
                style = MaterialTheme.typography.labelLarge,
                color = TextSecondary,
            )
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = Accent,
                trackColor = TextSecondary.copy(alpha = 0.15f),
            )
        } else {
            PrimaryButton("Install stack") { controller.installStack(maria) }
        }
        if (state.installLog.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            LogText(state.installLog.takeLast(10), maxLines = 10)
        }
    }
}

@Composable
private fun ServiceLine(service: ServiceUi) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(service.status)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(service.label, style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Text(service.detail, style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
        }
        Text(
            statusLabel(service.status),
            style = MaterialTheme.typography.labelSmall,
            color = statusColor(service.status),
        )
    }
}

@Composable
private fun TunnelCard(state: ServerState, onTunnel: () -> Unit) {
    val tunnel = state.services.firstOrNull { it.id == "tunnel" }
    Panel(modifier = Modifier.clickable(onClick = onTunnel)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Cloud, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text("Cloudflare Tunnel", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
            Spacer(Modifier.weight(1f))
            StatusPill(
                when {
                    !state.tokenSet -> SvcStatus.STOPPED
                    tunnel == null -> SvcStatus.STOPPED
                    else -> tunnel.status
                },
                when {
                    !state.tokenSet -> "No token"
                    tunnel == null -> "Idle"
                    else -> statusLabel(tunnel.status)
                },
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (state.tokenSet) {
                tunnel?.message ?: "Token saved. Start the server to connect."
            } else {
                "Paste a tunnel token to publish this server."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
        )
    }
}

private fun mb(bytes: Long): String = "${bytes / 1024 / 1024} MB"

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
