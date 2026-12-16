package com.karuhundeveloper.androidvps.core

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.karuhundeveloper.androidvps.service.ServerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SvcStatus { STOPPED, STARTING, RUNNING, ERROR }

data class ServiceUi(
    val id: String,
    val label: String,
    val detail: String,
    val port: Int?,
    val status: SvcStatus = SvcStatus.STOPPED,
    val message: String? = null,
    val logs: List<String> = emptyList(),
    val autoStart: Boolean = false,
    val endpoint: String? = null,
)

data class ServerState(
    val phase: Rootfs.Phase = Rootfs.Phase.Absent,
    val stackInstalled: Boolean = false,
    val installing: Boolean = false,
    val stackInstalling: Boolean = false,
    val installLog: List<String> = emptyList(),
    val running: Boolean = false,
    val services: List<ServiceUi> = emptyList(),
    val activity: List<String> = emptyList(),
    val tokenSet: Boolean = false,
    val localIp: String? = null,
    val webServer: String = "nginx",
    val sshEnabled: Boolean = false,
    val sshPort: Int = 2222,
    val sshPasswordAuth: Boolean = false,
    val mcpEnabled: Boolean = false,
    val mcpPort: Int = 8790,
    val mcpAllowLan: Boolean = false,
    val mcpAllowShell: Boolean = false,
    val mcpRunning: Boolean = false,
    val mcpEndpoint: String? = null,
    val mcpError: String? = null,
    val error: String? = null,
    // Root / chroot state
    val rootGranted: Boolean = false,
    val rootfsPath: String = RootfsStore.DEFAULT,
    val rootfsReady: Boolean = false,
    val chrootPid: Int? = null,
    val rebootAutostart: Boolean = false,
    val candidates: List<String> = emptyList(),
    val adoptPath: String? = null,
)

/** One supervised program. Rendered into `/etc/vps/services.d/<id>.sh`. */
private data class ServiceDef(
    val id: String,
    val label: String,
    val detail: String,
    val port: Int?,
    val argv: List<String>,
    val env: Map<String, String> = emptyMap(),
    val workdir: String = "/root",
    val autoStart: Boolean = false,
    val endpoint: String? = null,
)

class ServerController(private val ctx: Context) {

    val paths = Paths(ctx).also { it.ensure() }
    val chroot = Chroot(paths)
    val fs = GuestFs(paths)
    val rootfs = Rootfs(ctx, paths)
    val lock = ServiceLock(paths)
    val vps = VpsFiles(paths, chroot)
    val prober = Prober(paths)
    val terminal = TerminalSession(chroot, paths)
    val settings = Settings(ctx)

    private val secrets by lazy {
        val key = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            ctx,
            "avps_secrets",
            key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    val runtimes = RuntimeManager(ctx, paths, chroot, rootfs, fs)
    val projects = ProjectManager(ctx, paths, chroot, runtimes, rootfs)
    val schedules = ScheduleManager(paths, chroot, rootfs)
    val databases = DatabaseManager(ctx, paths, chroot)
    val backups = BackupManager(paths, chroot, projects, rootfs)
    val tunnels = TunnelManager(ctx, paths, secrets)
    val health = HealthMonitor(projects)
    val metrics = MetricsSampler(paths) { serverRootPids() }
    val mcp = McpServer(this)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val projectTerminals = mutableMapOf<String, TerminalSession>()
    private var stackJob: Job? = null
    private var rootfsJob: Job? = null
    private var probeJob: Job? = null
    private val starting = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    var lastProbe: Probe = Probe()

    private val _state = MutableStateFlow(
        ServerState(
            tokenSet = token().isNotBlank(),
            localIp = localIp(),
            webServer = settings.webServer,
            sshEnabled = settings.sshEnabled,
            sshPort = settings.sshPort,
            sshPasswordAuth = settings.sshPasswordAuth,
            mcpEnabled = settings.mcpEnabled,
            mcpPort = settings.mcpPort,
            mcpAllowLan = settings.mcpAllowLan,
            mcpAllowShell = settings.mcpAllowShell,
            rootfsPath = paths.rootfsPath,
            activity = listOf("Starting up. Checking root access…"),
        ),
    )
    val state: StateFlow<ServerState> = _state.asStateFlow()

    init {
        runtimes.onDefaultChanged = { kind ->
            if (kind == RuntimeKind.PHP) prepareRuntime()
        }
        runtimes.onChanged = {
            scope.launch {
                refreshState()
                databases.refresh()
            }
        }
        runtimes.onServiceInstalled = { kind ->
            if (kind == RuntimeKind.HERMES || kind == RuntimeKind.NINEROUTER) {
                vps.setEnabled(kind.key, true)
                scope.launch { refreshState() }
            }
        }
        projects.onChanged = { change, id -> handleProjectChange(change, id) }
        projects.onStopService = { id -> stopService(id) }
        chroot.extraBinds = { projects.dependencyBinds() }
        schedules.onChanged = {
            reconcile()
            if (_state.value.running) startService("cron")
        }
        tunnels.onApplied = { if (_state.value.running) startService("tunnel") }
        tunnels.onConnectorToken = { token -> setToken(token) }
        metrics.start(scope)
        health.start(scope) { _state.value.running }
        scope.launch { bootstrap() }
        startProbeLoop()
    }

    // ---- boot sequence ------------------------------------------------------------------

    /** Root check, rootfs adoption, then the first status scan. */
    private suspend fun bootstrap() {
        val granted = Root.requestRoot()
        _state.update { it.copy(rootGranted = granted) }
        if (!granted) {
            logActivity("Root is required. Grant it in Magisk/KernelSU/APatch, then reopen the app.")
            _state.update { it.copy(phase = Rootfs.Phase.Absent) }
            return
        }
        adoptConfiguredRootfs()
        refreshState()
    }

    /**
     * Chooses the tree to run.
     *
     * Priority 1 is the remembered path; then /data/local/debian, adopted silently because
     * that is where Termux users already keep Debian. Other finds are offered in a dialog.
     */
    suspend fun adoptConfiguredRootfs() {
        val stored = paths.store.stored()
        if (stored != null && paths.store.isRootfs(stored)) {
            adopt(stored, announce = false)
            return
        }
        if (paths.store.isRootfs(RootfsStore.DEFAULT)) {
            adopt(RootfsStore.DEFAULT, announce = true)
            return
        }
        val found = withContext(Dispatchers.IO) {
            val scanned = paths.store.scanFast().toMutableList()
            if (paths.legacyRootfs.isDirectory) scanned += paths.legacyRootfs.path
            scanned.distinct()
        }
        if (found.isEmpty()) {
            _state.update {
                it.copy(phase = Rootfs.Phase.Absent, rootfsReady = false, candidates = emptyList())
            }
            logActivity("No Linux tree found. Download Debian 12 arm64 to ${RootfsStore.DEFAULT}.")
            return
        }
        _state.update {
            it.copy(
                candidates = found,
                adoptPath = found.first(),
                phase = Rootfs.Phase.Absent,
                rootfsReady = false,
            )
        }
        logActivity("Found ${found.size} existing rootfs. Pick one to adopt.")
    }

    /** Adopts an existing tree: no download, no reinstall, all files stay where they are. */
    fun adopt(path: String) = adopt(path, announce = true)

    private fun adopt(path: String, announce: Boolean) {
        val clean = path.trimEnd('/')
        paths.store.save(clean)
        rootfs.refreshInstalled()
        vps.ensureLayout()
        vps.installScripts()
        prepareAppWritable()
        _state.update {
            it.copy(
                rootfsPath = clean,
                rootfsReady = true,
                phase = Rootfs.Phase.Ready,
                candidates = emptyList(),
                adoptPath = null,
                stackInstalled = fs.exists("root/.avps-stack"),
            )
        }
        if (announce) logActivity("Using existing Debian at $clean")
        scope.launch {
            // Probe first: service definitions are written from the fresh probe, so a tree
            // that already has Hermes/9Router gets their entries on the very first pass.
            refreshState()
            projects.ensureConfigs()
        }
    }

    fun dismissAdoption() {
        _state.update { it.copy(candidates = emptyList(), adoptPath = null) }
    }

    /** Menu action: ask the root manager again after the user granted/denied it. */
    fun requestRootAccess() {
        _state.update { it.copy(activity = it.activity + "Requesting root access…") }
        scope.launch { bootstrap() }
    }

    /** Fresh download into the configured path when nothing usable exists. */
    fun installRootfs() {
        if (rootfsJob?.isActive == true || _state.value.installing) return
        rootfsJob = scope.launch {
            val granted = Root.requestRoot()
            if (!granted) {
                _state.update { it.copy(error = "Root is required to install Debian into /data/local.") }
                return@launch
            }
            val target = paths.store.stored() ?: RootfsStore.DEFAULT
            _state.update { it.copy(installing = true, error = null) }
            logActivity("Installing Debian 12 arm64 in $target…")
            try {
                rootfs.install(target) { phase -> _state.update { it.copy(phase = phase) } }
                _state.update { it.copy(installing = false, phase = Rootfs.Phase.Ready) }
                adopt(target, announce = false)
                logActivity("Debian installed in $target")
                runtimes.refresh(lastProbe)
                projects.ensureConfigs()
                reconcile()
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        installing = false,
                        phase = Rootfs.Phase.Failed(e.message ?: "Install failed"),
                        error = e.message,
                    )
                }
                logActivity("Install failed: ${e.message}")
            }
        }
    }

    /** Installs nginx + PHP-FPM + Node demo + optional MariaDB inside the adopted tree. */
    fun installStack(withMariaDb: Boolean) {
        if (stackJob?.isActive == true || !rootfs.installed) return
        stackJob = scope.launch {
            _state.update { it.copy(stackInstalling = true, installLog = emptyList(), error = null) }
            logActivity("Installing stack…")
            val script = chroot.installScript("scripts/install-stack.sh", "/etc/vps/install-stack.sh")
            if (!script) {
                _state.update { it.copy(stackInstalling = false) }
                logActivity("Could not stage the stack installer")
                return@launch
            }
            val work = paths.workDir("stack")
            val logFile = File(work, "stack.log").path
            val doneFile = File(work, "stack.rc").path
            val env = if (withMariaDb) "AVPS_MARIADB=1 " else "AVPS_MARIADB=0 "
            chroot.spawn("${env}bash /etc/vps/install-stack.sh", logFile, doneFile)
            var read = 0
            var code: Int? = null
            while (isActive && code == null) {
                delay(700)
                val lines = chroot.readLog(logFile, read)
                if (lines.isNotEmpty()) {
                    read += lines.size
                    lines.forEach(::appendInstall)
                }
                code = chroot.doneCode(doneFile)
            }
            flushInstall()
            if (code == 0) {
                fs.writeText("root/.avps-stack", "1\n")
                prepareRuntime()
                appendInstall("Stack ready.")
                _state.update { it.copy(stackInstalling = false, stackInstalled = true) }
                logActivity("Stack installed")
                refreshState()
                projects.ensureConfigs()
                reconcile()
            } else {
                appendInstall("Installer exited with code ${code ?: -1}")
                _state.update { it.copy(stackInstalling = false) }
                logActivity("Stack install failed ($code)")
            }
        }
    }

    // ---- supervisor ---------------------------------------------------------------------

    /**
     * Starts the chroot supervisor.
     *
     * One `unshare -m` process mounts the tree, writes `chroot.pid` and execs
     * `/etc/vps/start-all.sh`, which starts every service marked `=1` in services.conf and
     * then keeps the namespace alive. The app never starts daemons itself: if it is killed,
     * the server keeps running exactly as it would after a reboot.
     */
    fun startAll() {
        scope.launch {
            if (!ensureReady()) return@launch
            if (!starting.compareAndSet(false, true)) return@launch
            try {
                if (lock.runningPid() != null) {
                    _state.update { it.copy(running = true) }
                    logActivity("Server already running (pid ${lock.readPid()})")
                    refreshState()
                    return@launch
                }
                rootfs.refresh()
                vps.installScripts()
                ensureServiceDefs()
                prepareRuntime()
                projects.ensureConfigs()
                schedules.writeCronFiles()
                _state.update { it.copy(running = true, localIp = localIp(), error = null) }
                ServerService.start(ctx)
                val pid = launchSupervisor()
                if (pid <= 0) {
                    _state.update { it.copy(running = false, error = "Could not start the chroot supervisor") }
                    logActivity("Supervisor failed to start. Check the boot log in the tree.")
                    ServerService.stop(ctx)
                    return@launch
                }
                logActivity("Chroot supervisor started (pid $pid)")
                delay(1_200)
                refreshState()
            } finally {
                starting.set(false)
            }
        }
    }

    fun stopAll() {
        scope.launch {
            val pid = lock.readPid()
            lock.stop()
            terminal.close()
            closeProjectTerminals()
            health.clear()
            _state.update {
                it.copy(
                    running = false,
                    chrootPid = null,
                    services = it.services.map { service -> service.copy(status = SvcStatus.STOPPED) },
                )
            }
            ServerService.stop(ctx)
            logActivity(if (pid != null) "Server stopped (killed pid $pid)" else "Server stopped")
            refreshState()
        }
    }

    fun startService(id: String) {
        scope.launch {
            if (!ensureReady()) return@launch
            if (lock.runningPid() == null) {
                startAll()
                delay(2_500)
            }
            val result = chroot.run(listOf("/bin/bash", "/etc/vps/ctl.sh", "start", id)) { line ->
                if (line.isNotBlank()) logActivity("$id: ${line.take(140)}")
            }
            if (result != 0) logActivity("$id did not start (exit $result)")
            refreshState()
        }
    }

    fun stopService(id: String) {
        scope.launch {
            chroot.run(listOf("/bin/bash", "/etc/vps/ctl.sh", "stop", id)) { line ->
                if (line.isNotBlank()) logActivity("$id: ${line.take(140)}")
            }
            refreshState()
        }
    }

    /** Toggles one service's boot flag and writes services.conf immediately. */
    fun setAutoStart(id: String, enabled: Boolean) {
        vps.setEnabled(id, enabled)
        _state.update { state ->
            state.copy(services = state.services.map { if (it.id == id) it.copy(autoStart = enabled) else it })
        }
        logActivity("${if (enabled) "Auto-start on" else "Auto-start off"} for $id")
    }

    /** Global reboot switch: writes /data/adb/service.d/vps_autostart.sh. */
    fun setRebootAutostart(enabled: Boolean) {
        scope.launch {
            if (!ensureReady()) return@launch
            val result = vps.setRebootAutostart(enabled)
            result.onSuccess {
                _state.update { it.copy(rebootAutostart = enabled) }
                logActivity(
                    if (enabled) {
                        "Boot autostart enabled. Active from the next reboot."
                    } else {
                        "Boot autostart disabled. Nothing starts after a reboot."
                    },
                )
            }.onFailure { error ->
                _state.update { it.copy(error = error.message) }
                logActivity("Boot autostart failed: ${error.message}")
            }
        }
    }

    private fun launchSupervisor(): Int {
        val rootfsPath = paths.rootfsPath.trimEnd('/')
        val bootLog = "$rootfsPath/etc/vps/boot.log"
        val command = MountManager.supervisorCommand(
            rootfsPath,
            shared = paths.shared.path,
            projects = paths.sharedProjects.path.takeIf { paths.sharedProjects.isDirectory },
        )
        Root.mkdirs("$rootfsPath/etc/vps/run")
        Root.exec("rm -f ${Root.q("$rootfsPath/etc/vps/chroot.pid")}")
        val hasSetsid = Root.exec("command -v setsid >/dev/null && echo yes").lines.firstOrNull() == "yes"
        val launcher = if (hasSetsid) "nohup setsid /system/bin/sh -c " else "nohup /system/bin/sh -c "
        val wrapper = launcher + Root.q(command) +
            " > " + Root.q(bootLog) + " 2>&1 < /dev/null & echo \$!"
        val pid = Root.exec(wrapper).lines.firstOrNull()?.trim()?.toIntOrNull() ?: -1
        // The supervisor writes chroot.pid itself; fall back to the launcher pid if it did not.
        if (pid > 0 && Root.readText("$rootfsPath/etc/vps/chroot.pid") == null) {
            Root.writeText("$rootfsPath/etc/vps/chroot.pid", "$pid\n")
        }
        return pid
    }

    // ---- runtime / service definitions ---------------------------------------------------

    private var defsSignature: String? = null

    /**
     * Writes one definition file per service under `/etc/vps/services.d/` and fills in new
     * ids in `services.conf`.
     *
     * Called from the 5-second probe loop, so it is a no-op unless something that affects a
     * definition actually changed (installed runtime, port setting, project list, token).
     */
    private fun ensureServiceDefs() {
        if (!rootfs.installed) return
        val probe = lastProbe
        val signature = buildString {
            append(probe.osName).append('|')
            append(probe.phpVersions).append(probe.nodeVersions).append('|')
            append(probe.hasNginx).append(probe.hasSsh).append(probe.hasMariaDb)
            append(probe.hasCaddy).append(probe.hasCron).append(probe.hasSupervisor)
            append(probe.hasAppDemo).append(probe.hasPostgres).append('|')
            append(probe.hermesVersion).append(probe.nineRouterVersion).append('|')
            append(settings.webServer).append(settings.sshPort).append(settings.sshPasswordAuth)
            append(token().isNotBlank()).append(schedules.cronInstalled).append('|')
            for (project in projects.state.value) {
                append(project.id).append(project.enabled).append(project.port)
                append(project.version).append(project.command).append(project.path).append(';')
            }
        }
        if (signature == defsSignature) return
        val defaults = linkedMapOf<String, Boolean>()
        fun define(
            id: String,
            label: String,
            command: String,
            workdir: String,
            port: Int?,
            autoStart: Boolean,
            env: Map<String, String> = emptyMap(),
        ) {
            vps.writeServiceDef(id, label, command, workdir, port, env)
            defaults[id] = autoStart
        }

        val webId = if (settings.webServer == "caddy" && probe.hasCaddy) "caddy" else "nginx"
        if (webId == "caddy") {
            define(
                "caddy", "Caddy",
                "/usr/local/bin/caddy run --config /etc/caddy/Caddyfile --adapter caddyfile",
                "/", 8080, true,
            )
        } else if (probe.hasNginx) {
            define("nginx", "nginx", "/usr/sbin/nginx -g 'daemon off;'", "/", 8080, true)
        }
        phpBinary(probe)?.let { php ->
            define("php", "PHP-FPM", "$php -F -R", "/", null, true)
        }
        if (probe.hasAppDemo) {
            val node = if (probe.hasUsrLocalNode) "/usr/local/bin/node" else "/usr/bin/node"
            define("node", "Node.js", "$node /root/app/server.js", "/root/app", 3000, true)
        }
        if (probe.hasMariaDb) {
            define(
                "mariadb", "MariaDB",
                "/usr/sbin/mariadbd --user=root --datadir=/var/lib/mysql " +
                    "--socket=/run/mysqld/mysqld.sock --port=3306 --bind-address=127.0.0.1 " +
                    "--innodb-use-native-aio=0",
                "/", 3306, false,
            )
        }
        if (probe.hasSsh) {
            define(
                "ssh", "OpenSSH",
                "/usr/sbin/sshd -D -p ${settings.sshPort} -o UsePAM=no -o PermitRootLogin=yes " +
                    "-o StrictModes=no -o PasswordAuthentication=" +
                    (if (settings.sshPasswordAuth) "yes" else "no"),
                "/", settings.sshPort, true,
            )
        }
        if (probe.hasCron && schedules.cronInstalled) {
            define("cron", "Cron", "/usr/sbin/cron -f", "/", null, true)
        }
        if (probe.hasSupervisor && projects.state.value.any { it.enabled && it.isWorker }) {
            define(
                "supervisord", "Supervisor",
                "/usr/bin/supervisord -n -c /etc/supervisor/supervisord.conf", "/", null, true,
            )
        }
        probe.hermesVersion?.let {
            define(
                "hermes", "Hermes AI",
                "${probe.hermesBin} serve --host 0.0.0.0 --port 8642",
                "/root", 8642, true,
                env = mapOf("HOME" to "/root", "HERMES_HOME" to "/root/.hermes"),
            )
        }
        probe.nineRouterVersion?.let {
            define(
                "9router", "9Router", probe.nineRouterBin ?: "9router", "/root", 20128, true,
                env = mapOf(
                    "PORT" to "20128",
                    "HOST" to "0.0.0.0",
                    "HOME" to "/root",
                ) + if (Root.exists("${paths.rootfsPath.trimEnd('/')}/opt/9router/data")) {
                    // Only the app's installer uses this folder; manual installs keep their own.
                    mapOf("NINEROUTER_DATA_DIR" to "/opt/9router/data")
                } else {
                    emptyMap()
                },
            )
        }
        if (token().isNotBlank() && File(paths.exe("cloudflared")).exists()) {
            chroot.copyHostFile(paths.exe("cloudflared"), "/usr/local/bin/cloudflared")
            define(
                "tunnel", "Cloudflare Tunnel",
                "/usr/local/bin/cloudflared tunnel --no-autoupdate run --token ${token()}",
                "/", null, true,
            )
        }
        // Project processes are ordinary supervised services too.
        for (project in projects.state.value.filter { it.enabled && it.hasProcess }) {
            val argv = projects.processArgv(project)
            if (argv.isEmpty()) continue
            vps.writeServiceDef(
                id = project.serviceId,
                label = project.name,
                command = argv.joinToString(" ") { Root.q(it) },
                workdir = project.path,
                port = project.port,
                env = projects.processEnv(project),
            )
            defaults[project.serviceId] = true
        }
        vps.applyDefaults(defaults)
        defsSignature = signature
    }

    private fun phpBinary(probe: Probe): String? {
        val version = runtimes.defaultVersion(RuntimeKind.PHP)
        if (version != null && probe.phpVersions.contains(version)) return "/usr/sbin/php-fpm$version"
        val any = probe.phpVersions.maxOrNull() ?: return null
        return "/usr/sbin/php-fpm$any"
    }

    /**
     * Hands the app ownership of the folders whose config the Kotlin generators write directly
     * (nginx/Caddy vhosts, supervisor programs, cron files, project scaffolding).
     *
     * They live inside a root-owned tree, so without this a `File.writeText()` would fail with
     * EACCES. Chowning to the app uid keeps the tree root-owned while letting the generators
     * work unchanged, and root-created files are re-chowned on every adoption.
     */
    private fun prepareAppWritable() {
        val root = paths.rootfsPath.trimEnd('/')
        val uid = android.os.Process.myUid()
        val dirs = listOf(
            "etc/nginx/conf.d", "etc/caddy/conf.d", "etc/supervisor/conf.d", "etc/cron.d",
            "root/.avps", "root/app", "var/www/html", "root/projects", "var/log/nginx",
        )
        val script = buildString {
            append("chmod o+x ").append(Root.q(root)).append("; ")
            for (dir in dirs) {
                val path = Root.q("$root/$dir")
                append("mkdir -p ").append(path).append("; ")
                append("chown -R $uid:$uid ").append(path).append(" 2>/dev/null; ")
                append("chmod -R u+rwX ").append(path).append(" 2>/dev/null; ")
            }
            append("true")
        }
        Root.exec(script)
    }

    private fun prepareRuntime() {
        if (!rootfs.installed) return
        for (dir in listOf(
            "run/php", "run/mysqld", "run/postgresql", "run/sshd", "var/log/nginx",
            "var/log/postgresql", "var/www/html", "var/lib/mysql", "root/app",
            "etc/nginx/conf.d", "etc/caddy/conf.d", "root/.avps/workers", "root/.avps/logs",
            "root/.avps/logs/jobs", "root/.avps/jobs", "etc/supervisor/conf.d", "etc/cron.d",
            "etc/vps/run", "var/log/avps",
        )) {
            fs.mkdirs(dir)
        }
        syncPhpSocket()
        ensureCaddyImport()
    }

    private fun ensureCaddyImport() {
        val text = fs.readText("etc/caddy/Caddyfile") ?: return
        if (!text.contains("import /etc/caddy/conf.d/*.caddy")) {
            fs.writeText("etc/caddy/Caddyfile", text.trimEnd() + "\nimport /etc/caddy/conf.d/*.caddy\n")
        }
    }

    /** nginx points at /run/php/php-fpm.sock; keep it linked to the default PHP version. */
    private fun syncPhpSocket() {
        val version = runtimes.defaultVersion(RuntimeKind.PHP) ?: return
        chroot.shell(
            "mkdir -p /run/php; rm -f /run/php/php-fpm.sock; " +
                "ln -sf /run/php/php$version-fpm.sock /run/php/php-fpm.sock",
        ) { }
    }

    private fun handleProjectChange(change: ProjectChange, projectId: String?) {
        ensureServiceDefs()
        reconcile()
        when (change) {
            ProjectChange.REMOVED -> projectId?.let { closeProjectTerminal(it) }
            ProjectChange.REFRESHED -> closeProjectTerminals()
            else -> Unit
        }
        if (_state.value.running) {
            when (change) {
                ProjectChange.STOPPED, ProjectChange.REMOVED -> projectId?.let { stopService(it) }
                ProjectChange.RESTARTED -> {
                    if (projectId != null) {
                        stopService(projectId)
                        startService(projectId)
                    }
                }
                else -> Unit
            }
        }
        if (_state.value.running) {
            reloadWebServer()
            reloadSupervisor()
        }
    }

    private var reloadJob: Job? = null

    /** Ask the active web server to reread its vhost directory. */
    private fun reloadWebServer() {
        if (!_state.value.running) return
        reloadJob?.cancel()
        reloadJob = scope.launch {
            if (settings.webServer == "caddy") {
                chroot.run(
                    listOf(
                        "/usr/local/bin/caddy", "reload", "--config", "/etc/caddy/Caddyfile",
                        "--adapter", "caddyfile",
                    ),
                ) { line -> if (line.isNotBlank()) logActivity("caddy: ${line.take(140)}") }
            } else {
                var failed: String? = null
                val test = chroot.run(listOf("/usr/sbin/nginx", "-t")) { line ->
                    if (line.contains("emerg") || line.contains("error")) failed = line
                }
                if (test == 0) {
                    chroot.run(listOf("/usr/sbin/nginx", "-s", "reload")) { line ->
                        if (line.isNotBlank()) logActivity("nginx: ${line.take(140)}")
                    }
                } else {
                    logActivity("nginx config test failed: ${failed ?: "exit $test"}")
                }
            }
        }
    }

    /** supervisord only rereads program blocks when told to. */
    private fun reloadSupervisor() {
        if (!projects.state.value.any { it.enabled && it.isWorker }) return
        if (!_state.value.services.any { it.id == "supervisord" && it.status == SvcStatus.RUNNING }) return
        scope.launch {
            delay(1_500)
            chroot.run(listOf("/usr/bin/supervisorctl", "update")) { line ->
                if (line.isNotBlank()) logActivity("supervisor: ${line.take(140)}")
            }
        }
    }

    // ---- probing ------------------------------------------------------------------------

    private fun startProbeLoop() {
        if (probeJob?.isActive == true) return
        probeJob = scope.launch {
            while (isActive) {
                refreshState()
                delay(PROBE_INTERVAL)
            }
        }
    }

    /** Reads files, pids and ports; every UI state change comes from here. */
    suspend fun refreshState() {
        if (!Root.hasShell()) return
        val probe = withContext(Dispatchers.IO) { prober.probe() }
        lastProbe = probe
        rootfs.installed = probe.rootfsReady
        runtimes.refresh(probe)
        // Definitions follow the probe: Hermes/9Router show up in Processes the moment they
        // are installed, and a service removed by hand disappears on the next refresh.
        ensureServiceDefs()
        val defs = buildDefs(probe)
        val existing = _state.value.services.associateBy { it.id }
        val services = defs.map { def ->
            val running = probe.isRunning(def.id)
            val previous = existing[def.id]
            ServiceUi(
                id = def.id,
                label = def.label,
                detail = def.detail,
                port = def.port,
                status = if (running) SvcStatus.RUNNING else SvcStatus.STOPPED,
                message = previous?.message,
                logs = previous?.logs.orEmpty(),
                autoStart = probe.isEnabled(def.id) || (probe.flags[def.id] == null && def.autoStart),
                endpoint = def.endpoint,
            )
        }
        _state.update {
            it.copy(
                services = services,
                running = probe.chrootPid != null,
                chrootPid = probe.chrootPid,
                rootfsPath = probe.rootfsPath,
                rootfsReady = probe.rootfsReady,
                phase = if (probe.rootfsReady) Rootfs.Phase.Ready else it.phase,
                rebootAutostart = probe.rebootAutostart,
                stackInstalled = if (probe.rootfsReady) fs.exists("root/.avps-stack") else false,
                localIp = localIp(),
            )
        }
    }

    private fun buildDefs(probe: Probe): List<ServiceDef> {
        if (!probe.rootfsReady) return emptyList()
        val defs = mutableListOf<ServiceDef>()
        if (settings.webServer == "caddy" && probe.hasCaddy) {
            defs += ServiceDef("caddy", "Caddy", "Web server · port 8080", 8080, listOf("caddy"))
        } else if (probe.hasNginx) {
            defs += ServiceDef("nginx", "nginx", "Web server · port 8080", 8080, listOf("nginx"), autoStart = true)
        }
        phpBinary(probe)?.let { bin ->
            val ver = runtimes.defaultVersion(RuntimeKind.PHP) ?: "default"
            defs += ServiceDef(
                "php", "PHP-FPM", "FastCGI · /run/php/php$ver-fpm.sock", null, listOf(bin),
                autoStart = true,
            )
        }
        if (probe.hasAppDemo) {
            defs += ServiceDef("node", "Node.js", "Demo app · port 3000", 3000, listOf("node"), autoStart = true)
        }
        if (probe.hasMariaDb) {
            defs += ServiceDef("mariadb", "MariaDB", "SQL · port 3306", 3306, listOf("mariadbd"))
        }
        if (probe.hasPostgres) {
            defs += ServiceDef("postgres", "PostgreSQL", "SQL · port 5432", 5432, listOf("postgres"))
        }
        if (schedules.cronInstalled && schedules.jobs.value.any { it.enabled }) {
            defs += ServiceDef("cron", "Cron", "Scheduled jobs", null, listOf("cron"), autoStart = true)
        }
        if (probe.hasSsh) {
            defs += ServiceDef(
                "ssh", "OpenSSH", "Remote shell · port ${settings.sshPort}", settings.sshPort,
                listOf("sshd"), autoStart = true,
            )
        }
        if (projects.state.value.any { it.enabled && it.isWorker } && probe.hasSupervisor) {
            defs += ServiceDef("supervisord", "Supervisor", "Workers", null, listOf("supervisord"), autoStart = true)
        }
        probe.hermesVersion?.let { version ->
            defs += ServiceDef(
                "hermes", "Hermes AI", "Nous Research agent · port 8642", 8642,
                listOfNotNull(probe.hermesBin), autoStart = true,
                endpoint = "http://127.0.0.1:8642",
            )
        }
        probe.nineRouterVersion?.let { version ->
            defs += ServiceDef(
                "9router", "9Router", "AI router · port 20128 ($version)", 20128,
                listOf("9router"), autoStart = true,
                endpoint = "http://127.0.0.1:20128",
            )
        }
        if (token().isNotBlank()) {
            defs += ServiceDef("tunnel", "Cloudflare Tunnel", "Connector · token", null, listOf("cloudflared"), autoStart = true)
        }
        for (project in projects.state.value.filter { it.enabled && it.hasProcess }) {
            defs += ServiceDef(
                id = project.serviceId,
                label = project.name,
                detail = "${project.runtime.label} · port ${project.port}",
                port = project.port,
                argv = projects.processArgv(project),
                env = projects.processEnv(project),
                workdir = project.path,
                autoStart = true,
            )
        }
        return defs
    }

    fun reconcile() {
        ensureServiceDefs()
        _state.update { state ->
            state.copy(services = buildDefs(lastProbe).map { def ->
                val running = lastProbe.isRunning(def.id)
                state.services.firstOrNull { it.id == def.id }?.copy(
                    label = def.label,
                    detail = def.detail,
                    port = def.port,
                    status = if (running) SvcStatus.RUNNING else SvcStatus.STOPPED,
                ) ?: ServiceUi(
                    id = def.id,
                    label = def.label,
                    detail = def.detail,
                    port = def.port,
                    autoStart = lastProbe.isEnabled(def.id) || def.autoStart,
                    endpoint = def.endpoint,
                )
            })
        }
    }

    // ---- settings / misc ----------------------------------------------------------------

    private suspend fun ensureReady(): Boolean {
        if (!Root.hasShell()) {
            val granted = Root.requestRoot()
            _state.update { it.copy(rootGranted = granted) }
            if (!granted) {
                logActivity("Root is required.")
                return false
            }
        }
        if (!rootfs.refreshInstalled()) {
            _state.update { it.copy(rootfsReady = false) }
            logActivity("No Debian rootfs at ${paths.rootfsPath}.")
            return false
        }
        _state.update { it.copy(rootfsReady = true, rootfsPath = paths.rootfsPath) }
        return true
    }

    fun setRootfsPath(path: String) {
        val clean = path.trimEnd('/')
        if (!Root.exists("$clean/etc/os-release")) {
            _state.update { it.copy(error = "$clean has no /etc/os-release") }
            return
        }
        adopt(clean)
    }

    fun token(): String = runCatching { secrets.getString("cf_token", "").orEmpty() }.getOrDefault("")

    fun setToken(value: String) {
        val token = value.trim()
        runCatching { secrets.edit().putString("cf_token", token).apply() }
        _state.update { it.copy(tokenSet = token.isNotBlank()) }
        ensureServiceDefs()
        reconcile()
        if (token.isNotBlank() && _state.value.running) startService("tunnel")
    }

    fun setWebServer(value: String) {
        if (value == settings.webServer) return
        settings.webServer = value
        _state.update { it.copy(webServer = value) }
        ensureServiceDefs()
        reconcile()
        if (_state.value.running) {
            stopService(if (value == "caddy") "nginx" else "caddy")
            startService(value)
        }
        logActivity("Web server set to $value")
    }

    fun setSshEnabled(enabled: Boolean) {
        settings.sshEnabled = enabled
        _state.update { it.copy(sshEnabled = enabled) }
        ensureServiceDefs()
        reconcile()
        if (!enabled) stopService("ssh") else if (_state.value.running) startService("ssh")
        logActivity(if (enabled) "SSH enabled" else "SSH disabled")
    }

    fun setSshPasswordAuth(enabled: Boolean) {
        settings.sshPasswordAuth = enabled
        _state.update { it.copy(sshPasswordAuth = enabled) }
        ensureServiceDefs()
        if (settings.sshEnabled && _state.value.running) {
            stopService("ssh")
            startService("ssh")
        }
    }

    fun setSshPort(port: Int) {
        val safe = port.coerceIn(1024, 65535)
        settings.sshPort = safe
        _state.update { it.copy(sshPort = safe) }
        ensureServiceDefs()
        if (settings.sshEnabled && _state.value.running) {
            stopService("ssh")
            startService("ssh")
        }
    }

    fun mcpToken(): String {
        val existing = runCatching { secrets.getString("mcp_token", "").orEmpty() }.getOrDefault("")
        if (existing.isNotBlank()) return existing
        return regenerateMcpToken()
    }

    fun regenerateMcpToken(): String {
        val random = ByteArray(32)
        java.security.SecureRandom().nextBytes(random)
        val token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(random)
        runCatching { secrets.edit().putString("mcp_token", token).apply() }
        return token
    }

    fun setMcpEnabled(enabled: Boolean) {
        settings.mcpEnabled = enabled
        _state.update { it.copy(mcpEnabled = enabled) }
        if (enabled) {
            startMcp()
            logActivity("MCP server enabled")
        } else {
            stopMcp()
            logActivity("MCP server disabled")
        }
    }

    fun setMcpPort(port: Int) {
        val safe = port.coerceIn(1024, 65535)
        if (safe == settings.mcpPort) return
        settings.mcpPort = safe
        _state.update { it.copy(mcpPort = safe) }
        if (settings.mcpEnabled) startMcp()
    }

    fun setMcpAllowLan(enabled: Boolean) {
        if (enabled == settings.mcpAllowLan) return
        settings.mcpAllowLan = enabled
        _state.update { it.copy(mcpAllowLan = enabled) }
        if (settings.mcpEnabled) startMcp()
        logActivity(if (enabled) "MCP server opened to the LAN" else "MCP server is loopback-only")
    }

    fun setMcpAllowShell(enabled: Boolean) {
        settings.mcpAllowShell = enabled
        _state.update { it.copy(mcpAllowShell = enabled) }
        logActivity(if (enabled) "MCP shell tool enabled" else "MCP shell tool disabled")
    }

    private fun startMcp() {
        val error = mcp.start(settings.mcpPort, settings.mcpAllowLan)
        _state.update {
            it.copy(mcpRunning = mcp.running.value, mcpEndpoint = mcp.endpoint.value, mcpError = error)
        }
    }

    private fun stopMcp() {
        mcp.stop()
        _state.update { it.copy(mcpRunning = false, mcpEndpoint = null, mcpError = null) }
    }

    /** Wipes the active tree. Only offered while the server is stopped. */
    fun reset() {
        stopAll()
        closeProjectTerminals()
        val target = paths.rootfsPath.trimEnd('/')
        rootfsJob = scope.launch {
            _state.update { it.copy(installing = true, phase = Rootfs.Phase.Absent) }
            lock.stop()
            val removed = Root.removeUnlessMounted(target)
            if (!removed.ok) {
                _state.update { it.copy(installing = false) }
                logActivity(
                    if (removed.code == 3) "Not removed: something is still mounted in $target. Reboot and retry."
                    else "Could not remove $target",
                )
                refreshState()
                return@launch
            }
            projects.clear()
            Root.exec("rm -rf ${Root.q("$target.staging")}")
            runCatching { File(paths.tmp, "debian-arm64.tar.xz").delete() }
            rootfs.installed = false
            _state.update {
                ServerState(
                    tokenSet = token().isNotBlank(),
                    localIp = localIp(),
                    rootfsPath = paths.rootfsPath,
                    rootGranted = it.rootGranted,
                    activity = listOf("Root filesystem removed."),
                )
            }
            logActivity("Removed $target")
            refreshState()
        }
    }

    fun exportLogs(): String = buildString {
        appendLine("AndroidVPS diagnostics")
        appendLine("root=${Root.isRoot()} rootfs=${paths.rootfsPath} ready=${lastProbe.rootfsReady}")
        appendLine("chrootPid=${lastProbe.chrootPid} rebootAutostart=${lastProbe.rebootAutostart}")
        appendLine("os=${lastProbe.osName}")
        appendLine("ip=${_state.value.localIp}")
        appendLine()
        appendLine("== services ==")
        for (service in _state.value.services) {
            appendLine(
                "${service.id} status=${service.status} port=${service.port} " +
                    "autostart=${service.autoStart} pid=${lastProbe.servicePids[service.id]}",
            )
        }
        appendLine()
        appendLine("== boot log ==")
        Root.readText("${paths.rootfsPath.trimEnd('/')}/etc/vps/boot.log")?.lines()
            ?.takeLast(60)?.forEach { appendLine(it) }
        appendLine()
        appendLine("== activity ==")
        _state.value.activity.forEach(::appendLine)
        appendLine()
        appendLine("== install ==")
        _state.value.installLog.forEach(::appendLine)
        appendLine()
        appendLine("== projects ==")
        for (project in projects.state.value) {
            appendLine(
                "${project.name} runtime=${project.runtime.key} version=${project.version} " +
                    "mode=${project.mode.key} port=${project.port} enabled=${project.enabled} path=${project.path}",
            )
        }
    }

    // ---- project terminals --------------------------------------------------------------

    fun projectTerminal(project: Project): TerminalSession = synchronized(projectTerminals) {
        projectTerminals.getOrPut(project.id) {
            TerminalSession(
                chroot = chroot,
                paths = paths,
                title = "Project terminal · ${project.name}",
                workdir = project.path,
                login = false,
                env = { projects.find(project.id)?.let { projects.processEnv(it) } ?: emptyMap() },
            )
        }
    }

    fun closeProjectTerminal(id: String) {
        synchronized(projectTerminals) { projectTerminals.remove(id)?.close() }
    }

    private fun closeProjectTerminals() {
        synchronized(projectTerminals) {
            projectTerminals.values.forEach { it.close() }
            projectTerminals.clear()
        }
    }

    /** Roots for the CPU sampler: the app process plus every guest process we can see. */
    private fun serverRootPids(): List<Int> = buildList {
        add(android.os.Process.myPid())
        lastProbe.chrootPid?.let { add(it) }
        lastProbe.servicePids.values.forEach { add(it) }
    }

    private fun localIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    private fun logActivity(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        _state.update { it.copy(activity = (it.activity + "$time  $message").takeLast(200)) }
    }

    private val installBuffer = ArrayList<String>()
    private var lastInstallPublish = 0L

    private fun appendInstall(line: String) {
        synchronized(installBuffer) {
            installBuffer += line
            val now = System.currentTimeMillis()
            if (now - lastInstallPublish < 200) return
            lastInstallPublish = now
            val chunk = installBuffer.toList()
            installBuffer.clear()
            _state.update { it.copy(installLog = (it.installLog + chunk).takeLast(600)) }
        }
    }

    private fun flushInstall() {
        synchronized(installBuffer) {
            if (installBuffer.isEmpty()) return
            val chunk = installBuffer.toList()
            installBuffer.clear()
            _state.update { it.copy(installLog = (it.installLog + chunk).takeLast(600)) }
        }
    }

    companion object {
        private const val PROBE_INTERVAL = 5_000L
    }
}
