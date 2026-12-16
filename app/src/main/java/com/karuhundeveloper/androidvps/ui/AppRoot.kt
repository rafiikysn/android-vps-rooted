package com.karuhundeveloper.androidvps.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.karuhundeveloper.androidvps.core.ServerController
import com.karuhundeveloper.androidvps.ui.screens.HomeScreen
import com.karuhundeveloper.androidvps.ui.screens.ProjectTerminalScreen
import com.karuhundeveloper.androidvps.ui.screens.ProjectsScreen
import com.karuhundeveloper.androidvps.ui.screens.ServicesScreen
import com.karuhundeveloper.androidvps.ui.screens.SettingsScreen
import com.karuhundeveloper.androidvps.ui.screens.TerminalScreen
import com.karuhundeveloper.androidvps.ui.screens.TunnelScreen
import com.karuhundeveloper.androidvps.ui.theme.Accent
import com.karuhundeveloper.androidvps.ui.theme.AccentInk
import com.karuhundeveloper.androidvps.ui.theme.Ink
import com.karuhundeveloper.androidvps.ui.theme.Line
import com.karuhundeveloper.androidvps.ui.theme.SurfaceRaised
import com.karuhundeveloper.androidvps.ui.theme.TextPrimary
import com.karuhundeveloper.androidvps.ui.theme.TextSecondary

private data class Tab(val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("Home", Icons.Outlined.Home),
    Tab("Services", Icons.Outlined.Dns),
    Tab("Projects", Icons.Outlined.Folder),
    Tab("Terminal", Icons.Outlined.Terminal),
    Tab("Tunnel", Icons.Outlined.Cloud),
    Tab("Settings", Icons.Outlined.Settings),
)

@Composable
fun AppRoot(controller: ServerController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val projects by controller.projects.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var projectTerminalId by rememberSaveable { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val terminalProject = projectTerminalId?.let { id -> projects.firstOrNull { it.id == id } }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    Scaffold(
        containerColor = Ink,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (!imeVisible && terminalProject == null) {
                Column {
                    HorizontalDivider(color = Line)
                    NavigationBar(
                        modifier = Modifier.navigationBarsPadding(),
                        containerColor = Ink,
                        tonalElevation = 0.dp,
                    ) {
                        tabs.forEachIndexed { index, item ->
                            NavigationBarItem(
                                selected = tab == index,
                                onClick = { tab = index },
                                icon = { Icon(item.icon, contentDescription = item.label) },
                                label = {
                                    Text(item.label, style = MaterialTheme.typography.labelSmall)
                                },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = AccentInk,
                                    selectedTextColor = Accent,
                                    indicatorColor = Accent,
                                    unselectedIconColor = TextSecondary,
                                    unselectedTextColor = TextSecondary,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).statusBarsPadding()) {
            if (terminalProject != null) {
                ProjectTerminalScreen(
                    controller = controller,
                    project = terminalProject,
                    onClose = { projectTerminalId = null },
                )
            } else {
                when (tab) {
                    0 -> HomeScreen(
                        state = state,
                        controller = controller,
                        onServices = { tab = 1 },
                        onTunnel = { tab = 4 },
                    )
                    1 -> ServicesScreen(state, controller)
                    2 -> ProjectsScreen(state, controller, onTerminal = { projectTerminalId = it.id })
                    3 -> TerminalScreen(controller)
                    4 -> TunnelScreen(state, controller)
                    else -> SettingsScreen(state, controller)
                }
            }
        }
    }

    // Adoption dialog: an existing tree (Termux proot-distro, chroot-distro, an older build)
    // is offered in place. Nothing is downloaded or moved when it is adopted.
    val candidates = state.candidates
    if (candidates.isNotEmpty()) {
        var selected by remember(candidates) { mutableStateOf(candidates.first()) }
        AlertDialog(
            onDismissRequest = { controller.dismissAdoption() },
            title = { Text("Existing Linux found") },
            text = {
                Column {
                    Text(
                        "AndroidVPS found a root filesystem. It will be used where it is — " +
                            "no download, no copy.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                    )
                    Spacer(Modifier.height(10.dp))
                    candidates.forEach { path ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp)
                                .clickable { selected = path },
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected == path, onClick = { selected = path })
                            Text(
                                path,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                color = TextPrimary,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { controller.adopt(selected) }) {
                    Text("Use this", color = Accent)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        controller.dismissAdoption()
                        controller.installRootfs()
                    }) {
                        Text("Download new", color = TextSecondary)
                    }
                    TextButton(onClick = { controller.dismissAdoption() }) {
                        Text("Later", color = TextSecondary)
                    }
                }
            },
            containerColor = SurfaceRaised,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
        )
    }
}
