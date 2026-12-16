package com.karuhundeveloper.androidvps.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

enum class RuntimeKind(val label: String, val key: String) {
    PHP("PHP", "php"),
    NODE("Node.js", "node"),
    GO("Go", "go"),
    PYTHON("Python", "python"),
    HERMES("Hermes AI", "hermes"),
    NINEROUTER("9Router", "9router"),
    CADDY("Caddy", "caddy"),
    MARIADB("MariaDB", "mariadb"),
    POSTGRES("PostgreSQL", "postgres"),
    SSH("OpenSSH", "ssh"),
    SUPERVISOR("Supervisor", "supervisor"),
}

data class RuntimeUi(
    val id: String,
    val kind: RuntimeKind,
    val version: String,
    val label: String,
    val installed: Boolean,
    val isDefault: Boolean = false,
    val detail: String = "",
    val port: Int? = null,
)

/**
 * Installs and removes language runtimes and AI services inside the Debian rootfs.
 *
 * Every install runs inside the chroot (after the mount namespace is ready) and streams its
 * output to [log]. State comes from [Prober], i.e. from files and binaries in the tree, so an
 * install done by hand in the terminal shows up as Installed without reinstalling.
 */
class RuntimeManager(
    private val ctx: Context,
    private val paths: Paths,
    private val chroot: Chroot,
    private val rootfs: Rootfs,
    private val fs: GuestFs,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = ctx.getSharedPreferences("avps_runtimes", Context.MODE_PRIVATE)

    private val _runtimes = MutableStateFlow<List<RuntimeUi>>(emptyList())
    private val _busy = MutableStateFlow<String?>(null)
    private val _log = MutableStateFlow<List<String>>(emptyList())

    val state: StateFlow<List<RuntimeUi>> = _runtimes.asStateFlow()
    val busy: StateFlow<String?> = _busy.asStateFlow()
    val log: StateFlow<List<String>> = _log.asStateFlow()

    @Volatile
    private var lastProbe: Probe? = null

    /** Called after a default version changes so running services can be restarted. */
    var onDefaultChanged: ((RuntimeKind) -> Unit)? = null

    /** Called after any successful install or removal so the service list can be rebuilt. */
    var onChanged: (() -> Unit)? = null

    /** Called when Hermes/9Router finished installing, so their service entry can be added. */
    var onServiceInstalled: ((RuntimeKind) -> Unit)? = null

    fun refresh(probe: Probe? = lastProbe) {
        if (probe != null) lastProbe = probe
        _runtimes.value = detect(lastProbe)
    }

    fun catalog(): List<RuntimeUi> {
        val installed = _runtimes.value
        val result = installed.toMutableList()
        for (kind in RuntimeKind.entries) {
            for (version in available(kind)) {
                if (installed.none { it.kind == kind && it.version == version }) {
                    result += RuntimeUi(
                        id = idOf(kind, version),
                        kind = kind,
                        version = version,
                        label = labelOf(kind, version),
                        installed = false,
                        detail = "Not installed",
                    )
                }
            }
        }
        return result.sortedWith(compareBy({ it.kind.ordinal }, { it.version }))
    }

    fun availableVersions(kind: RuntimeKind): List<String> = available(kind)

    fun installed(kind: RuntimeKind): List<String> =
        _runtimes.value.filter { it.kind == kind }.map { it.version }

    fun isInstalled(kind: RuntimeKind): Boolean = _runtimes.value.any { it.kind == kind }

    fun defaultVersion(kind: RuntimeKind): String? = prefs.getString("default_${kind.key}", null)

    fun setDefault(kind: RuntimeKind, version: String) {
        prefs.edit().putString("default_${kind.key}", version).apply()
        if (kind == RuntimeKind.PHP || kind == RuntimeKind.NODE || kind == RuntimeKind.GO) {
            scope.launch {
                runGuestScript(kind, "default", version)
                onDefaultChanged?.invoke(kind)
            }
        }
        refresh()
    }

    fun install(kind: RuntimeKind, version: String) {
        if (_busy.value != null || !rootfs.installed) return
        scope.launch {
            _busy.value = idOf(kind, version)
            _log.value = emptyList()
            append("Installing ${labelOf(kind, version)}…")
            val ok = when (kind) {
                RuntimeKind.HERMES -> installHermes()
                RuntimeKind.NINEROUTER -> installNineRouter()
                else -> runGuestScript(kind, "install", version)
            }
            if (ok) {
                refresh(Prober(paths).probe())
                if (kind == RuntimeKind.PHP || kind == RuntimeKind.NODE || kind == RuntimeKind.GO ||
                    kind == RuntimeKind.PYTHON
                ) {
                    val detected = installed(kind).lastOrNull()
                    if (defaultVersion(kind) == null && detected != null) {
                        prefs.edit().putString("default_${kind.key}", detected).apply()
                        if (kind != RuntimeKind.PYTHON) runGuestScript(kind, "default", detected)
                        onDefaultChanged?.invoke(kind)
                    }
                }
                onServiceInstalled?.invoke(kind)
            }
            append(if (ok) "${labelOf(kind, version)} ready." else "Install failed. Check the log above.")
            if (ok) onChanged?.invoke()
            _busy.value = null
            refresh(Prober(paths).probe())
        }
    }

    fun uninstall(kind: RuntimeKind, version: String) {
        if (_busy.value != null || !rootfs.installed) return
        scope.launch {
            _busy.value = idOf(kind, version)
            _log.value = emptyList()
            append("Removing ${labelOf(kind, version)}…")
            val ok = when (kind) {
                RuntimeKind.HERMES -> removeTree("/opt/hermes")
                RuntimeKind.NINEROUTER -> removeNineRouter()
                else -> runGuestScript(kind, "uninstall", version)
            }
            if (ok && defaultVersion(kind) == version) {
                prefs.edit().remove("default_${kind.key}").apply()
            }
            append(if (ok) "Removed." else "Remove failed.")
            if (ok) onChanged?.invoke()
            _busy.value = null
            refresh(Prober(paths).probe())
        }
    }

    fun phpSocket(version: String): String = "/run/php/php$version-fpm.sock"

    fun nodeBin(version: String): String {
        val v = if (version.startsWith("v")) version else "v$version"
        return "/root/.nvm/versions/node/$v/bin/node"
    }

    fun pythonBin(): String = if (fs.exists("opt/hermes/venv/bin/python3")) {
        "/opt/hermes/venv/bin/python3"
    } else {
        "/usr/bin/python3"
    }

    // ---- installers ---------------------------------------------------------------------

    private suspend fun installHermes(): Boolean {
        val script = installAsset("scripts/install_hermes.sh", "/etc/vps/install_hermes.sh")
            ?: return false
        return streamInstall(RuntimeKind.HERMES, "bash $script")
    }

    private suspend fun installNineRouter(): Boolean {
        val script = installAsset("scripts/install_9router.sh", "/etc/vps/install_9router.sh")
            ?: return false
        return streamInstall(RuntimeKind.NINEROUTER, "bash $script")
    }

    private fun removeNineRouter(): Boolean {
        val result = chroot.run(listOf("/bin/bash", "-c", NINE_ROUTER_REMOVE)) { line ->
            if (line.isNotBlank()) append(line)
        }
        return result == 0
    }

    private fun removeTree(path: String): Boolean =
        Root.exec("rm -rf ${Root.q(paths.rootfsPath.trimEnd('/') + path)}").ok

    /** Copies an asset script into the tree and returns its guest path. */
    private fun installAsset(asset: String, guestPath: String): String? {
        if (!chroot.installScript(asset, guestPath, "755")) {
            append("!! Could not install $asset into the rootfs.")
            return null
        }
        return guestPath
    }

    /**
     * Starts a long install and tails its log.
     *
     * The job is detached (its own session) so a 20-minute apt/npm run does not hold the
     * shared root shell hostage — status probes and the Stop button stay responsive.
     */
    private suspend fun streamInstall(kind: RuntimeKind, command: String): Boolean {
        val work = paths.workDir("install-${kind.key}")
        val logFile = File(work, "install.log").path
        val doneFile = File(work, "install.rc").path
        val pid = chroot.spawn(command, logFile, doneFile, kind.key)
        if (pid <= 0) {
            append("!! Could not start the installer.")
            return false
        }
        append("Installer started (pid $pid).")
        var read = 0
        var quiet = 0
        while (scope.isActive) {
            delay(700)
            val lines = chroot.readLog(logFile, read)
            if (lines.isNotEmpty()) {
                read += lines.size
                quiet = 0
                lines.forEach(::append)
            } else {
                quiet++
                if (quiet == 40) append("… still working (large download?)")
            }
            val code = chroot.doneCode(doneFile)
            if (code != null) {
                chroot.readLog(logFile, read).forEach(::append)
                append("Installer exited with code $code.")
                return code == 0
            }
            if (quiet > 900) {
                append("!! Installer produced no exit code after ~10 minutes of silence.")
                return false
            }
        }
        return false
    }

    /** Runs runtime.sh inside the chroot, streaming through the same log tail. */
    private suspend fun runGuestScript(kind: RuntimeKind, action: String, version: String): Boolean {
        val script = installAsset("scripts/runtime.sh", "/etc/vps/runtime.sh") ?: return false
        val command = buildString {
            append("export DEBIAN_FRONTEND=noninteractive; ")
            append("bash ").append(script).append(' ').append(kind.key).append(' ')
            append(action).append(' ').append(version)
        }
        return streamInstall(kind, command)
    }

    private fun append(line: String) {
        val clean = line.trimEnd()
        if (clean.isEmpty()) return
        _log.update { (it + clean).takeLast(400) }
    }

    // ---- detection ----------------------------------------------------------------------

    private fun detect(probe: Probe?): List<RuntimeUi> {
        if (probe == null || !probe.rootfsReady) return emptyList()
        val list = mutableListOf<RuntimeUi>()

        for (version in probe.phpVersions) {
            list += RuntimeUi(
                id = idOf(RuntimeKind.PHP, version),
                kind = RuntimeKind.PHP,
                version = version,
                label = "PHP $version",
                installed = true,
                isDefault = defaultVersion(RuntimeKind.PHP) == version,
                detail = "/usr/sbin/php-fpm$version",
            )
        }
        for (version in probe.nodeVersions) {
            list += RuntimeUi(
                id = idOf(RuntimeKind.NODE, version),
                kind = RuntimeKind.NODE,
                version = version,
                label = "Node $version",
                installed = true,
                isDefault = defaultVersion(RuntimeKind.NODE) == version,
                detail = "/root/.nvm/versions/node/v$version/bin/node",
            )
        }
        for (version in probe.goVersions) {
            list += RuntimeUi(
                id = idOf(RuntimeKind.GO, version),
                kind = RuntimeKind.GO,
                version = version,
                label = "Go $version",
                installed = true,
                isDefault = defaultVersion(RuntimeKind.GO) == version,
                detail = "/root/.gvm/versions/go$version",
            )
        }
        probe.pythonVersion?.let { version ->
            list += RuntimeUi(
                id = idOf(RuntimeKind.PYTHON, version),
                kind = RuntimeKind.PYTHON,
                version = version,
                label = if (version == "system") "Python 3" else "Python $version",
                installed = true,
                isDefault = defaultVersion(RuntimeKind.PYTHON) == version ||
                    defaultVersion(RuntimeKind.PYTHON) == null,
                detail = "/usr/bin/python3 · venv + pip",
            )
        }
        probe.hermesVersion?.let { version ->
            list += RuntimeUi(
                id = idOf(RuntimeKind.HERMES, version),
                kind = RuntimeKind.HERMES,
                version = version,
                label = "Hermes AI $version",
                installed = true,
                detail = "/opt/hermes · port 8642",
                port = 8642,
            )
        }
        probe.nineRouterVersion?.let { version ->
            list += RuntimeUi(
                id = idOf(RuntimeKind.NINEROUTER, version),
                kind = RuntimeKind.NINEROUTER,
                version = version,
                label = "9Router $version",
                installed = true,
                detail = "/opt/9router · port 20128",
                port = 20128,
            )
        }
        if (probe.hasCaddy) {
            list += RuntimeUi("caddy", RuntimeKind.CADDY, "2.10.0", "Caddy", true, detail = "/usr/local/bin/caddy")
        }
        if (probe.hasMariaDb) {
            list += RuntimeUi("mariadb", RuntimeKind.MARIADB, "system", "MariaDB", true, detail = "/usr/sbin/mariadbd")
        }
        if (probe.hasSsh) {
            list += RuntimeUi("ssh", RuntimeKind.SSH, "system", "OpenSSH", true, detail = "/usr/sbin/sshd")
        }
        if (probe.hasSupervisor) {
            list += RuntimeUi("supervisor", RuntimeKind.SUPERVISOR, "system", "Supervisor", true, detail = "/usr/bin/supervisord")
        }
        return list
    }

    private fun available(kind: RuntimeKind): List<String> = when (kind) {
        RuntimeKind.PHP -> listOf("8.1", "8.2", "8.3", "8.4", "8.5", "8.6")
        RuntimeKind.NODE -> listOf("18", "20", "22", "24")
        RuntimeKind.GO -> listOf("1.22.12", "1.23.6", "1.24.4")
        RuntimeKind.PYTHON -> listOf("system")
        RuntimeKind.HERMES, RuntimeKind.NINEROUTER -> listOf("latest")
        RuntimeKind.CADDY -> listOf("2.10.0")
        RuntimeKind.MARIADB, RuntimeKind.POSTGRES, RuntimeKind.SSH, RuntimeKind.SUPERVISOR -> listOf("")
    }

    private fun idOf(kind: RuntimeKind, version: String): String = "${kind.key}:$version"

    private fun labelOf(kind: RuntimeKind, version: String): String = when (kind) {
        RuntimeKind.PHP -> "PHP $version"
        RuntimeKind.NODE -> "Node $version"
        RuntimeKind.GO -> "Go $version"
        RuntimeKind.PYTHON -> "Python 3 (system)"
        RuntimeKind.HERMES -> "Hermes AI"
        RuntimeKind.NINEROUTER -> "9Router"
        RuntimeKind.CADDY -> "Caddy"
        RuntimeKind.MARIADB -> "MariaDB"
        RuntimeKind.POSTGRES -> "PostgreSQL"
        RuntimeKind.SSH -> "OpenSSH"
        RuntimeKind.SUPERVISOR -> "Supervisor"
    }

    companion object {
        private val NINE_ROUTER_REMOVE = """
            set +e
            P=""
            for c in /usr/local/bin/9router /usr/bin/9router /root/.nvm/versions/node/*/bin/9router; do
              [ -x "${'$'}c" ] && P="${'$'}c" && break
            done
            if [ -n "${'$'}P" ]; then
              NP="${'$'}{P%/bin/9router}/bin/npm"
              [ -x "${'$'}NP" ] || NP=$(command -v npm)
              [ -n "${'$'}NP" ] && "${'$'}NP" uninstall -g 9router
            fi
            rm -rf /opt/9router
            echo "9Router removed"
        """.trimIndent()
    }
}
