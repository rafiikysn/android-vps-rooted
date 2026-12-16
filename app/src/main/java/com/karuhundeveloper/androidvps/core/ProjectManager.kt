package com.karuhundeveloper.androidvps.core

import android.content.Context
import android.os.Build
import android.os.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class ProjectRuntime(val label: String, val key: String) {
    PHP("PHP", "php"),
    STATIC("Static", "static"),
    NODE("Node.js", "node"),
    PYTHON("Python", "python"),
    GO("Go", "go"),
    WORKER("Worker", "worker"),
}

enum class ProjectMode(val label: String, val key: String) {
    SITE("Site", "site"),
    DIRECT("Direct", "direct"),
    PM2("PM2", "pm2"),
    SUPERVISOR("Supervisor", "supervisor"),
}

enum class ProjectStorage(val label: String, val key: String) {
    INTERNAL("App storage", "internal"),
    SHARED("Shared storage", "shared"),
}

enum class ProjectChange { CREATED, STARTED, STOPPED, RESTARTED, REMOVED, UPDATED, REFRESHED }

data class Project(
    val id: String,
    val name: String,
    val slug: String,
    val runtime: ProjectRuntime,
    val version: String,
    val path: String,
    val webRoot: String,
    val command: String,
    val port: Int,
    val mode: ProjectMode,
    val enabled: Boolean,
    val gitUrl: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val storage: ProjectStorage = ProjectStorage.INTERNAL,
) {
    val serviceId: String get() = "project:$id"
    val isSite: Boolean get() = mode == ProjectMode.SITE
    val isWorker: Boolean get() = mode == ProjectMode.SUPERVISOR
    val hasProcess: Boolean get() = mode == ProjectMode.DIRECT || mode == ProjectMode.PM2
    val urlPort: Int? get() = if (port in 1024..65535) port else null
}

/**
 * Stores project definitions and generates the configuration that the supervisors need.
 *
 * PHP and static projects are nginx/Caddy virtual hosts. Node, Python and Go projects are
 * supervised processes. Supervisor projects become program blocks for supervisord, which
 * is itself a supervised process. Definitions live in app storage; generated files live
 * inside Debian.
 */
class ProjectManager(
    private val ctx: Context,
    private val paths: Paths,
    private val chroot: Chroot,
    private val runtimes: RuntimeManager,
    private val rootfs: Rootfs,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manifest = File(paths.files, "projects.json")

    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    private val _busy = MutableStateFlow<String?>(null)
    private val _log = MutableStateFlow<List<String>>(emptyList())
    private val _diskUsage = MutableStateFlow<Map<String, Long>>(emptyMap())

    val state: StateFlow<List<Project>> = _projects.asStateFlow()
    val busy: StateFlow<String?> = _busy.asStateFlow()
    val log: StateFlow<List<String>> = _log.asStateFlow()

    /** Bytes used by each project directory, keyed by slug. */
    val diskUsage: StateFlow<Map<String, Long>> = _diskUsage.asStateFlow()

    /** Called after the project list or a project's generated files change. */
    var onChanged: ((ProjectChange, String?) -> Unit)? = null

    /** Stops a supervised project process before its definition is rewritten or removed. */
    var onStopService: ((String) -> Unit)? = null

    init {
        load()
        ensureConfigs()
    }

    fun create(
        name: String,
        runtime: ProjectRuntime,
        version: String,
        mode: ProjectMode,
        port: Int,
        webRoot: String,
        command: String,
        gitUrl: String,
        storage: ProjectStorage = ProjectStorage.INTERNAL,
    ): String? {
        if (!rootfs.installed) return "Install Debian first."
        if (storage == ProjectStorage.SHARED) {
            if (!sharedStorageSupported()) return "Shared storage needs Android 11 or newer."
            if (!sharedStorageReady()) {
                return "Allow all-files access in Settings → Projects first."
            }
            if (!paths.sharedProjects.exists() && !paths.sharedProjects.mkdirs()) {
                return "Could not create ${paths.sharedProjects.path}."
            }
        }
        val cleanName = name.trim()
        if (cleanName.isBlank()) return "Give the project a name."
        if (cleanName.length > 48) return "Keep the name under 48 characters."

        val normalizedMode = normalizeMode(runtime, mode)
        val safePort = if (normalizedMode == ProjectMode.SUPERVISOR) 0 else port
        if (normalizedMode != ProjectMode.SUPERVISOR) {
            if (safePort !in 1024..65535) return "Port must be between 1024 and 65535."
            if (safePort in RESERVED_PORTS) return "Port $safePort is reserved."
            if (_projects.value.any { it.port == safePort }) return "Port $safePort is already used by a project."
        }
        val safeWebRoot = sanitizeWebRoot(webRoot, runtime)
        if (safeWebRoot == null) return "Web root must stay inside the project."
        val cleanCommand = command.trim().ifBlank { defaultCommand(runtime, normalizedMode) }
        if (normalizedMode != ProjectMode.SITE && cleanCommand.isBlank()) {
            return "Add a start command for this project."
        }
        if (normalizedMode == ProjectMode.PM2 && !pm2Available(version)) {
            return "Install Node $version from Runtimes first; PM2 comes with it."
        }

        val slug = uniqueSlug(cleanName)
        val project = Project(
            id = UUID.randomUUID().toString().take(8),
            name = cleanName,
            slug = slug,
            runtime = runtime,
            version = version.trim(),
            path = guestProjectPath(slug, storage),
            webRoot = safeWebRoot,
            command = cleanCommand,
            port = safePort,
            mode = normalizedMode,
            enabled = false,
            gitUrl = gitUrl.trim(),
            storage = storage,
        )

        val dir = projectDir(project)
        if (!dir.exists() && !dir.mkdirs()) return "Could not create ${project.path}."
        if (project.gitUrl.isBlank()) scaffold(project, dir)
        _projects.update { it + project }
        save()
        append("Created ${project.name} at ${project.path}")
        onChanged?.invoke(ProjectChange.CREATED, project.id)
        if (project.gitUrl.isNotBlank()) clone(project)
        return null
    }

    /**
     * Rewrites a project in place. The running process is stopped first, then the new
     * command, port, runtime, or mode is applied and started again.
     */
    fun update(
        id: String,
        name: String,
        version: String,
        mode: ProjectMode,
        port: Int,
        webRoot: String,
        command: String,
    ): String? {
        val existing = find(id) ?: return "Project no longer exists."
        if (!rootfs.installed) return "Install Debian first."
        val cleanName = name.trim()
        if (cleanName.isBlank()) return "Give the project a name."
        if (cleanName.length > 48) return "Keep the name under 48 characters."

        val normalizedMode = normalizeMode(existing.runtime, mode)
        val safePort = if (normalizedMode == ProjectMode.SUPERVISOR) 0 else port
        if (normalizedMode != ProjectMode.SUPERVISOR) {
            if (safePort !in 1024..65535) return "Port must be between 1024 and 65535."
            if (safePort in RESERVED_PORTS) return "Port $safePort is reserved."
            if (_projects.value.any { it.id != id && it.port == safePort }) {
                return "Port $safePort is already used by a project."
            }
        }
        val safeWebRoot = sanitizeWebRoot(webRoot, existing.runtime)
            ?: return "Web root must stay inside the project."
        val cleanCommand = command.trim().ifBlank { defaultCommand(existing.runtime, normalizedMode) }
        if (normalizedMode != ProjectMode.SITE && cleanCommand.isBlank()) {
            return "Add a start command for this project."
        }
        if (normalizedMode == ProjectMode.PM2 && !pm2Available(version)) {
            return "Install Node $version from Runtimes first; PM2 comes with it."
        }

        // Kill the old process before its definition and generated files change.
        if (existing.enabled && existing.hasProcess) onStopService?.invoke(existing.serviceId)
        removeSite(existing)
        removeWorker(existing)
        File(projectDir(existing), "ecosystem.config.js").delete()

        val updated = existing.copy(
            name = cleanName,
            version = version.trim(),
            mode = normalizedMode,
            port = safePort,
            webRoot = safeWebRoot,
            command = cleanCommand,
        )
        update(updated)
        ensureConfig(updated)
        append("Updated ${updated.name}")
        onChanged?.invoke(ProjectChange.UPDATED, updated.id)
        return null
    }

    fun start(id: String) {
        val project = find(id) ?: return
        if (!rootfs.installed) return
        rotateLogs(project)
        update(project.copy(enabled = true))
        ensureConfig(project.copy(enabled = true))
        append("Started ${project.name}")
        onChanged?.invoke(ProjectChange.STARTED, id)
    }

    fun stop(id: String) {
        val project = find(id) ?: return
        update(project.copy(enabled = false))
        removeConfig(project)
        append("Stopped ${project.name}")
        onChanged?.invoke(ProjectChange.STOPPED, id)
    }

    fun restart(id: String) {
        val project = find(id) ?: return
        if (!project.enabled) {
            start(id)
            return
        }
        ensureConfig(project)
        append("Restarted ${project.name}")
        onChanged?.invoke(ProjectChange.RESTARTED, id)
    }

    fun remove(id: String) {
        val project = find(id) ?: return
        // The command must be gone before the definition disappears from the list.
        if (project.enabled && project.hasProcess) onStopService?.invoke(project.serviceId)
        removeConfig(project)
        removeWorker(project)
        _projects.update { list -> list.filterNot { it.id == id } }
        save()
        runCatching { File(paths.deps, project.slug).deleteRecursively() }
        append("Removed ${project.name}; files left in ${project.path}")
        onChanged?.invoke(ProjectChange.REMOVED, id)
    }

    fun find(id: String): Project? = _projects.value.firstOrNull { it.id == id }

    /** Drops every definition when the Debian root filesystem is removed. */
    fun clear() {
        _projects.value = emptyList()
        _log.value = emptyList()
        manifest.delete()
        runCatching { paths.deps.deleteRecursively() }
    }

    fun nextPort(): Int {
        val used = _projects.value.map { it.port }.toSet() + RESERVED_PORTS
        return (8081..8999).firstOrNull { it !in used } ?: 8090
    }

    /**
     * Measures project directories with `du` inside Debian. Walking the tree from Android
     * would follow symlinks and miss the guest's view, so the guest tool is the source of truth.
     */
    fun refreshDiskUsage() {
        if (!rootfs.installed) return
        scope.launch {
            val usage = mutableMapOf<String, Long>()
            runCatching {
                chroot.run(
                    listOf("/bin/sh", "-c", "du -sk /root/projects/* /mnt/projects/* 2>/dev/null"),
                ) { line ->
                    val parts = line.trim().split(Regex("\\s+"), limit = 2)
                    if (parts.size == 2) {
                        val kb = parts[0].toLongOrNull()
                        if (kb != null) usage[parts[1].substringAfterLast('/')] = kb * 1024
                    }
                }
            }
            _diskUsage.value = usage.toMap()
        }
    }

    /** Rewrites generated config for every project. Safe to call after a rootfs or stack install. */
    fun ensureConfigs() {
        if (!rootfs.installed) return
        for (project in _projects.value) ensureConfig(project)
    }

    private fun ensureConfig(project: Project) {
        if (!rootfs.installed) return
        if (project.isSite) {
            if (project.enabled) writeSite(project) else removeSite(project)
        } else {
            removeSite(project)
        }
        if (project.isWorker) {
            if (project.enabled) writeWorker(project) else removeWorker(project)
        } else {
            removeWorker(project)
        }
        if (project.mode == ProjectMode.PM2 && project.enabled) writeEcosystem(project)
    }

    private fun removeConfig(project: Project) {
        removeSite(project)
        removeWorker(project)
    }

    private fun writeSite(project: Project) {
        writeNginxSite(project)
        writeCaddySite(project)
    }

    private fun writeNginxSite(project: Project) {
        val dir = File(paths.rootfs, "etc/nginx/conf.d")
        dir.mkdirs()
        val root = guestWebRoot(project)
        val tryFiles = if (project.runtime == ProjectRuntime.PHP) {
            "try_files \$uri \$uri/ /index.php?\$query_string;"
        } else {
            "try_files \$uri \$uri/ =404;"
        }
        val php = if (project.runtime == ProjectRuntime.PHP) {
            """
            location ~ \.php$ {
                include snippets/fastcgi-php.conf;
                fastcgi_pass unix:/run/php/php-fpm.sock;
                fastcgi_read_timeout 120s;
            }
            """.trimIndent()
        } else {
            ""
        }
        val body = """
            server {
                listen ${project.port};
                listen [::]:${project.port};
                server_name _;
                root $root;
                index index.php index.html;
                client_max_body_size 64m;

                location / {
                    $tryFiles
                }

            $php

                location ~ /\.ht {
                    deny all;
                }
            }
        """.trimIndent()
        File(dir, "avps-${project.slug}.conf").writeText(body + "\n")
    }

    private fun writeCaddySite(project: Project) {
        val dir = File(paths.rootfs, "etc/caddy/conf.d")
        dir.mkdirs()
        val root = guestWebRoot(project)
        val php = if (project.runtime == ProjectRuntime.PHP) {
            "\tphp_fastcgi unix//run/php/php-fpm.sock\n"
        } else {
            ""
        }
        val body = buildString {
            appendLine(":${project.port} {")
            appendLine("\troot * $root")
            appendLine("\tencode gzip")
            append(php)
            appendLine("\tfile_server")
            appendLine("}")
        }
        File(dir, "avps-${project.slug}.caddy").writeText(body)
    }

    private fun removeSite(project: Project) {
        File(paths.rootfs, "etc/nginx/conf.d/avps-${project.slug}.conf").delete()
        File(paths.rootfs, "etc/caddy/conf.d/avps-${project.slug}.caddy").delete()
    }

    private fun writeEcosystem(project: Project) {
        val dir = projectDir(project)
        dir.mkdirs()
        val parts = splitCommand(render(project))
        val script = jsString(parts.firstOrNull() ?: "npm")
        val args = jsString(parts.drop(1).joinToString(" "))
        val env = processEnv(project)
        val envJs = env.entries.joinToString(",\n      ") { (k, v) -> "${jsString(k)}: ${jsString(v)}" }
        val body = """
            module.exports = {
              apps: [{
                name: ${jsString(project.slug)},
                script: $script,
                args: $args,
                interpreter: 'none',
                cwd: ${jsString(project.path)},
                env: {
                  $envJs
                },
                autorestart: true,
                max_restarts: 10,
                restart_delay: 1000
              }]
            }
        """.trimIndent()
        File(dir, "ecosystem.config.js").writeText(body + "\n")
    }

    private fun writeWorker(project: Project) {
        val workerDir = File(paths.rootfs, "root/.avps/workers")
        val logDir = File(paths.rootfs, "root/.avps/logs")
        val confDir = File(paths.rootfs, "etc/supervisor/conf.d")
        workerDir.mkdirs()
        logDir.mkdirs()
        confDir.mkdirs()

        val env = processEnv(project)
        val exports = env.entries.joinToString("\n") { (k, v) -> "export $k=${shQuote(v)}" }
        val script = buildString {
            appendLine("#!/bin/sh")
            appendLine("cd ${shQuote(project.path)} || exit 1")
            appendLine(exports)
            appendLine("exec /bin/sh -c ${shQuote(render(project))}")
        }
        File(workerDir, "${project.slug}.sh").writeText(script)
        File(workerDir, "${project.slug}.sh").setExecutable(true)

        val conf = """
            [program:avps-${project.slug}]
            command=/bin/sh /root/.avps/workers/${project.slug}.sh
            directory=${project.path}
            autostart=true
            autorestart=true
            startsecs=3
            stopasgroup=true
            killasgroup=true
            stdout_logfile=/root/.avps/logs/${project.slug}.log
            stderr_logfile=/root/.avps/logs/${project.slug}.err.log
            stdout_logfile_maxbytes=1MB
            stderr_logfile_maxbytes=1MB
        """.trimIndent()
        File(confDir, "avps-${project.slug}.conf").writeText(conf + "\n")
    }

    private fun removeWorker(project: Project) {
        File(paths.rootfs, "etc/supervisor/conf.d/avps-${project.slug}.conf").delete()
        File(paths.rootfs, "root/.avps/workers/${project.slug}.sh").delete()
    }

    fun processArgv(project: Project): List<String> = when (project.mode) {
        ProjectMode.PM2 -> {
            val bin = if (project.version.isBlank()) {
                "pm2-runtime"
            } else {
                "/root/.nvm/versions/node/v${project.version}/bin/pm2-runtime"
            }
            listOf(bin, "start", "ecosystem.config.js")
        }
        else -> listOf("/bin/sh", "-c", "cd ${shQuote(project.path)} && ${render(project)}")
    }

    /** Expands the placeholders that project commands may use. */
    private fun render(project: Project): String = project.command
        .replace("{port}", project.port.toString())
        .replace("{host}", "0.0.0.0")
        .replace("{webroot}", guestWebRoot(project))

    fun processEnv(project: Project): Map<String, String> {
        val extraPath = when (project.runtime) {
            ProjectRuntime.NODE -> if (project.version.isBlank()) {
                ""
            } else {
                "/root/.nvm/versions/node/v${project.version}/bin"
            }
            ProjectRuntime.GO -> "/root/.gvm/versions/go${project.version}/bin"
            ProjectRuntime.PYTHON -> File(paths.rootfs, "root/.local/share/uv/python")
                .listFiles()
                ?.firstOrNull { it.name.contains(project.version) }
                ?.let { "/root/.local/share/uv/python/${it.name}/bin" }
                .orEmpty()
            else -> ""
        }
        val path = listOfNotNull(
            extraPath.takeIf { it.isNotBlank() },
            "/root/.local/bin",
            "/usr/local/sbin",
            "/usr/local/bin",
            "/usr/sbin",
            "/usr/bin",
            "/sbin",
            "/bin",
        ).joinToString(":")
        return buildMap {
            put("PATH", path)
            put("HOST", "0.0.0.0")
            put("PORT", project.port.toString())
            put("NODE_ENV", "production")
            if (project.runtime == ProjectRuntime.PHP && project.version.isNotBlank()) {
                put("PHP_BIN", "/usr/bin/php${project.version}")
            }
        }
    }

    fun readLogs(project: Project): List<String> {
        rotateLogs(project)
        val files = when {
            project.isWorker -> listOf(
                File(paths.rootfs, "root/.avps/logs/${project.slug}.log"),
                File(paths.rootfs, "root/.avps/logs/${project.slug}.err.log"),
            )
            project.isSite -> listOf(File(paths.rootfs, "var/log/nginx/error.log"))
            else -> emptyList()
        }
        val lines = ArrayList<String>()
        for (file in files) {
            if (!file.exists()) continue
            runCatching { file.useLines { it.toList() } }
                .getOrDefault(emptyList())
                .takeLast(80)
                .forEach { lines += it }
        }
        return lines.takeLast(80)
    }

    fun pm2Available(version: String): Boolean =
        File(paths.rootfs, "root/.nvm/versions/node/v$version/bin/pm2-runtime").exists()

    private fun rotateLogs(project: Project) {
        val dir = File(paths.rootfs, "root/.avps/logs")
        Logs.rotate(File(dir, "${project.slug}.log"))
        Logs.rotate(File(dir, "${project.slug}.err.log"))
    }

    fun runtimeVersions(runtime: ProjectRuntime): List<String> = when (runtime) {
        ProjectRuntime.PHP -> runtimes.installed(RuntimeKind.PHP)
        ProjectRuntime.NODE -> runtimes.installed(RuntimeKind.NODE)
        ProjectRuntime.PYTHON -> runtimes.installed(RuntimeKind.PYTHON)
        ProjectRuntime.GO -> runtimes.installed(RuntimeKind.GO)
        ProjectRuntime.STATIC, ProjectRuntime.WORKER -> listOf("")
    }

    fun defaultVersion(runtime: ProjectRuntime): String = when (runtime) {
        ProjectRuntime.PHP -> runtimes.defaultVersion(RuntimeKind.PHP)
        ProjectRuntime.NODE -> runtimes.defaultVersion(RuntimeKind.NODE)
        ProjectRuntime.PYTHON -> runtimes.installed(RuntimeKind.PYTHON).lastOrNull()
        ProjectRuntime.GO -> runtimes.defaultVersion(RuntimeKind.GO)
        ProjectRuntime.STATIC, ProjectRuntime.WORKER -> ""
    }.orEmpty()

    private fun clone(project: Project) {
        if (_busy.value != null) return
        scope.launch {
            _busy.value = project.id
            _log.value = emptyList()
            append("Cloning ${project.gitUrl}…")
            val rc = runCatching {
                chroot.run(
                    listOf(
                        "/usr/bin/git", "clone", "--depth", "1", "--",
                        project.gitUrl, project.path,
                    ),
                ) { line -> append(line) }
            }.getOrElse { error ->
                append("!! ${error.message}")
                -1
            }
            if (rc == 0) {
                append("Clone finished.")
            } else {
                append("Clone failed. The folder is ready for manual files.")
            }
            _busy.value = null
            onChanged?.invoke(ProjectChange.UPDATED, project.id)
        }
    }

    private fun scaffold(project: Project, dir: File) {
        when (project.runtime) {
            ProjectRuntime.PHP -> {
                val public = File(dir, project.webRoot)
                public.mkdirs()
                File(public, "index.php").writeText(
                    """
                    <!doctype html>
                    <html lang="en">
                    <head><meta charset="utf-8"><title>${project.name}</title>
                    <style>body{font-family:system-ui;background:#0b0c0e;color:#f2f4f7;padding:40px}
                    code{color:#e3a455}</style></head>
                    <body><h1>${project.name}</h1>
                    <p>PHP <code><?php echo PHP_VERSION; ?></code> is serving this project.</p>
                    </body></html>
                    """.trimIndent(),
                )
            }
            ProjectRuntime.STATIC -> {
                val public = File(dir, project.webRoot)
                public.mkdirs()
                File(public, "index.html").writeText(
                    """
                    <!doctype html>
                    <html lang="en">
                    <head><meta charset="utf-8"><title>${project.name}</title>
                    <style>body{font-family:system-ui;background:#0b0c0e;color:#f2f4f7;padding:40px}
                    code{color:#e3a455}</style></head>
                    <body><h1>${project.name}</h1><p>Static site is live.</p></body></html>
                    """.trimIndent(),
                )
            }
            ProjectRuntime.NODE -> {
                File(dir, "package.json").writeText(
                    """
                    {
                      "name": "${project.slug}",
                      "private": true,
                      "version": "0.1.0",
                      "scripts": { "start": "node server.js" }
                    }
                    """.trimIndent() + "\n",
                )
                File(dir, "server.js").writeText(
                    """
                    const http = require('http');
                    const port = Number(process.env.PORT || 3000);
                    const server = http.createServer((req, res) => {
                      res.writeHead(200, { 'Content-Type': 'application/json' });
                      res.end(JSON.stringify({
                        app: '${project.name}',
                        runtime: 'node ' + process.version,
                        path: req.url
                      }, null, 2));
                    });
                    server.listen(port, '0.0.0.0', () => {
                      console.log('${project.name} listening on ' + port);
                    });
                    """.trimIndent() + "\n",
                )
            }
            ProjectRuntime.PYTHON -> {
                File(dir, "app.py").writeText(
                    """
                    import json, os
                    from http.server import BaseHTTPRequestHandler, HTTPServer

                    class Handler(BaseHTTPRequestHandler):
                        def do_GET(self):
                            body = json.dumps({"app": "${project.name}", "path": self.path}).encode()
                            self.send_response(200)
                            self.send_header("Content-Type", "application/json")
                            self.send_header("Content-Length", str(len(body)))
                            self.end_headers()
                            self.wfile.write(body)

                    port = int(os.environ.get("PORT", "3000"))
                    print(f"${project.name} listening on {port}", flush=True)
                    HTTPServer(("0.0.0.0", port), Handler).serve_forever()
                    """.trimIndent() + "\n",
                )
            }
            ProjectRuntime.GO -> {
                File(dir, "go.mod").writeText("module ${project.slug}\n\ngo 1.22\n")
                File(dir, "main.go").writeText(
                    """
                    package main

                    import (
                    	"encoding/json"
                    	"fmt"
                    	"net/http"
                    	"os"
                    )

                    func main() {
                    	port := os.Getenv("PORT")
                    	if port == "" {
                    		port = "3000"
                    	}
                    	http.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
                    		w.Header().Set("Content-Type", "application/json")
                    		json.NewEncoder(w).Encode(map[string]string{"app": "${project.name}", "path": r.URL.Path})
                    	})
                    	fmt.Println("${project.name} listening on " + port)
                    	http.ListenAndServe("0.0.0.0:"+port, nil)
                    }
                    """.trimIndent() + "\n",
                )
            }
            ProjectRuntime.WORKER -> Unit
        }
    }

    private fun defaultCommand(runtime: ProjectRuntime, mode: ProjectMode): String = when (runtime) {
        ProjectRuntime.NODE -> "node server.js"
        ProjectRuntime.PYTHON -> "python3 app.py"
        ProjectRuntime.GO -> "go run ."
        ProjectRuntime.PHP ->
            if (mode == ProjectMode.DIRECT) "\"\$PHP_BIN\" -S 0.0.0.0:{port} -t {webroot}" else ""
        ProjectRuntime.WORKER, ProjectRuntime.STATIC -> ""
    }

    private fun normalizeMode(runtime: ProjectRuntime, mode: ProjectMode): ProjectMode = when (runtime) {
        ProjectRuntime.PHP ->
            if (mode == ProjectMode.DIRECT) ProjectMode.DIRECT else ProjectMode.SITE
        ProjectRuntime.STATIC -> ProjectMode.SITE
        ProjectRuntime.WORKER -> ProjectMode.SUPERVISOR
        ProjectRuntime.NODE -> if (mode == ProjectMode.PM2) ProjectMode.PM2 else ProjectMode.DIRECT
        ProjectRuntime.PYTHON, ProjectRuntime.GO -> ProjectMode.DIRECT
    }

    private fun sanitizeWebRoot(value: String, runtime: ProjectRuntime): String? {
        if (runtime != ProjectRuntime.PHP && runtime != ProjectRuntime.STATIC) return "."
        val clean = value.trim().trim('/').ifBlank { if (runtime == ProjectRuntime.PHP) "public" else "." }
        if (clean.split('/').any { it == ".." }) return null
        return clean
    }

    private fun guestWebRoot(project: Project): String {
        val base = project.path.trimEnd('/')
        return if (project.webRoot == ".") base else "$base/${project.webRoot}"
    }

    /** Android-side directory that holds the project files. */
    fun projectDir(project: Project): File =
        if (project.storage == ProjectStorage.SHARED) {
            File(paths.sharedProjects, project.slug)
        } else {
            File(paths.rootfs, "root/projects/${project.slug}")
        }

    /** Human-readable host path for the project folder. */
    fun hostPath(project: Project): String = projectDir(project).path

    /**
     * Extra bind mounts for projects on shared storage.
     *
     * Android's shared storage (FUSE) does not support symlinks, so `python -m venv` cannot
     * create `.venv/lib64` and npm cannot create the `.bin` shims. Those folders are
     * therefore kept in app storage and bind-mounted over the paths inside the project.
     * Project files stay on shared storage; only the dependency trees move.
     */
    fun dependencyBinds(): List<String> {
        val binds = mutableListOf<String>()
        for (project in _projects.value) {
            if (project.storage != ProjectStorage.SHARED) continue
            val root = File(paths.deps, project.slug)
            val base = project.path.trimEnd('/')
            val dir = projectDir(project)
            // Do not resurrect a project folder the user deleted from a file manager.
            if (!dir.isDirectory) continue
            for (name in DEPENDENCY_DIRS) {
                val host = File(root, name)
                if (!host.exists() && !host.mkdirs()) continue
                // proot needs the bind target to exist in the guest. The placeholder is
                // created on shared storage and then hidden by the mount.
                val target = File(dir, name)
                if (!target.exists()) target.mkdirs()
                binds += "${host.path}:$base/$name"
            }
        }
        return binds
    }

    fun sharedStorageSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun sharedStorageReady(): Boolean =
        sharedStorageSupported() && Environment.isExternalStorageManager()

    fun sharedProjectRoot(): String = paths.sharedProjects.path

    private fun guestProjectPath(slug: String, storage: ProjectStorage): String =
        if (storage == ProjectStorage.SHARED) "/mnt/projects/$slug" else "/root/projects/$slug"

    private fun uniqueSlug(name: String): String {
        val base = name.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "project" }
            .take(32)
        var slug = base
        var n = 2
        val used = _projects.value.map { it.slug }.toSet()
        while (slug in used) {
            slug = "$base-$n"
            n++
        }
        return slug
    }

    private fun splitCommand(command: String): List<String> {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return emptyList()
        val firstSpace = trimmed.indexOf(' ')
        return if (firstSpace < 0) listOf(trimmed)
        else listOf(trimmed.substring(0, firstSpace), trimmed.substring(firstSpace + 1))
    }

    private fun update(project: Project) {
        _projects.update { list -> list.map { if (it.id == project.id) project else it } }
        save()
    }

    /**
     * Exports the project definitions as JSON. Project files are not included; this is a
     * portable manifest for another install or for version control.
     */
    fun manifestJson(): String =
        if (manifest.exists()) manifest.readText() else buildManifest(_projects.value)

    /**
     * Replaces the project list with an imported manifest after validating ports and slugs.
     * Running processes are stopped and generated configs are rewritten. Returns an error
     * message, or null on success.
     */
    fun importManifest(text: String): String? {
        if (!rootfs.installed) return "Install Debian first."
        val imported = runCatching { parse(text) }
            .getOrElse { return "That file is not a valid AndroidVPS manifest." }
        if (imported.isEmpty()) return "The manifest has no projects."
        if (imported.any { it.name.isBlank() || it.slug.isBlank() }) {
            return "The manifest has a project without a name or folder."
        }
        if (imported.map { it.slug }.distinct().size != imported.size) {
            return "The manifest has duplicate project folders."
        }
        if (imported.any { !it.slug.matches(SLUG_PATTERN) }) {
            return "The manifest has an invalid project folder name."
        }
        if (imported.any { it.path != guestProjectPath(it.slug, it.storage) }) {
            return "The manifest points a project outside the project folders."
        }
        if (imported.any { it.storage == ProjectStorage.SHARED } && !sharedStorageReady()) {
            return "This manifest uses shared storage. Allow all-files access in Settings → Projects first."
        }
        val ports = imported.filter { it.mode != ProjectMode.SUPERVISOR }.map { it.port }
        if (ports.any { it !in 1024..65535 || it in RESERVED_PORTS }) {
            return "The manifest has an invalid or reserved port."
        }
        if (ports.distinct().size != ports.size) {
            return "Two projects in the manifest use the same port."
        }

        for (project in _projects.value) {
            if (project.enabled && project.hasProcess) onStopService?.invoke(project.serviceId)
            removeSite(project)
            removeWorker(project)
        }
        _projects.value = imported
        save()
        ensureConfigs()
        _diskUsage.value = emptyMap()
        append("Imported ${imported.size} project(s) from a manifest")
        onChanged?.invoke(ProjectChange.REFRESHED, null)
        return null
    }

    private fun buildManifest(list: List<Project>): String {
        val array = JSONArray()
        for (p in list) {
            array.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("slug", p.slug)
                    put("runtime", p.runtime.key)
                    put("version", p.version)
                    put("path", p.path)
                    put("webRoot", p.webRoot)
                    put("command", p.command)
                    put("port", p.port)
                    put("mode", p.mode.key)
                    put("enabled", p.enabled)
                    put("gitUrl", p.gitUrl)
                    put("createdAt", p.createdAt)
                    put("storage", p.storage.key)
                },
            )
        }
        return array.toString(2)
    }

    private fun parse(text: String): List<Project> {
        val array = JSONArray(text)
        val list = ArrayList<Project>()
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            val runtime = ProjectRuntime.entries.firstOrNull { it.key == o.optString("runtime") }
                ?: ProjectRuntime.STATIC
            val mode = ProjectMode.entries.firstOrNull { it.key == o.optString("mode") }
                ?: ProjectMode.SITE
            val path = o.optString("path", "/root/projects/${o.getString("slug")}")
            val storage = ProjectStorage.entries.firstOrNull { it.key == o.optString("storage") }
                ?: if (path.startsWith("/mnt/projects/")) ProjectStorage.SHARED else ProjectStorage.INTERNAL
            list += Project(
                id = o.getString("id"),
                name = o.getString("name"),
                slug = o.getString("slug"),
                runtime = runtime,
                version = o.optString("version"),
                path = path,
                webRoot = o.optString("webRoot", "."),
                command = o.optString("command"),
                port = o.optInt("port"),
                mode = mode,
                enabled = o.optBoolean("enabled", false),
                gitUrl = o.optString("gitUrl"),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                storage = storage,
            )
        }
        return list
    }

    private fun load() {
        if (!manifest.exists()) return
        try {
            _projects.value = parse(manifest.readText())
        } catch (e: Exception) {
            append("Could not read projects.json: ${e.message}")
        }
    }

    private fun save() {
        runCatching {
            val text = buildManifest(_projects.value)
            val tmp = File(paths.files, "projects.json.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(manifest)) {
                manifest.writeText(text)
                tmp.delete()
            }
        }.onFailure { append("Could not save projects: ${it.message}") }
    }

    private fun append(line: String) {
        val clean = line.trimEnd()
        if (clean.isEmpty()) return
        _log.update { (it + clean).takeLast(300) }
    }

    private fun jsString(value: String): String =
        "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

    private fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    companion object {
        private val RESERVED_PORTS = setOf(8080, 3000, 2222, 3306, 5432, 2019)
        private val SLUG_PATTERN = Regex("[a-z0-9][a-z0-9-]{0,47}")

        /** Folders that need symlink support, so they live in app storage for shared projects. */
        private val DEPENDENCY_DIRS = listOf("node_modules", ".venv", "venv")
    }
}
