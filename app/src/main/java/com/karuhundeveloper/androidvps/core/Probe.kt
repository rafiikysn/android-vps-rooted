package com.karuhundeveloper.androidvps.core

import java.net.InetSocketAddress
import java.net.Socket

/**
 * One snapshot of everything the UI reports as Installed / Stopped / Running.
 *
 * The source of truth is the filesystem, `/proc` and TCP ports — never SharedPreferences.
 * A fresh install of the APK over an existing tree therefore shows the real state on first
 * launch, and a tree started by `/data/adb/service.d` is recognised as Running.
 */
data class Probe(
    val ran: Boolean = false,
    val rootfsPath: String = RootfsStore.DEFAULT,
    val rootfsReady: Boolean = false,
    val osName: String? = null,
    val chrootPid: Int? = null,
    val servicePids: Map<String, Int> = emptyMap(),
    val portsUp: Set<Int> = emptySet(),
    val definitions: Set<String> = emptySet(),
    val flags: Map<String, Boolean> = emptyMap(),
    val phpVersions: List<String> = emptyList(),
    val nodeVersions: List<String> = emptyList(),
    val goVersions: List<String> = emptyList(),
    val pythonVersion: String? = null,
    val hermesVersion: String? = null,
    val nineRouterVersion: String? = null,
    val hermesBin: String? = null,
    val nineRouterBin: String? = null,
    val installedBins: Set<String> = emptySet(),
    val rebootAutostart: Boolean = false,
    val hasAppDemo: Boolean = false,
    val hasUsrLocalNode: Boolean = false,
) {
    val hasNginx get() = "nginx" in installedBins
    val hasSsh get() = "ssh" in installedBins
    val hasMariaDb get() = "mariadb" in installedBins
    val hasCaddy get() = "caddy" in installedBins
    val hasSupervisor get() = "supervisor" in installedBins
    val hasCron get() = "cron" in installedBins
    val hasPostgres get() = "postgres" in installedBins

    fun isRunning(id: String): Boolean =
        servicePids.containsKey(id) || (KnownPorts.portOf(id)?.let { it in portsUp } == true)

    fun isEnabled(id: String): Boolean = flags[id] == true
}

object KnownPorts {
    private val byId = mapOf(
        "nginx" to 8080,
        "caddy" to 8080,
        "node" to 3000,
        "mariadb" to 3306,
        "postgres" to 5432,
        "ssh" to 2222,
        "hermes" to 8642,
        "9router" to 20128,
    )

    fun portOf(id: String): Int? = byId[id]

    fun all(): Set<Int> = byId.values.toSet()
}

class Prober(private val paths: Paths) {

    fun probe(): Probe {
        if (!Root.hasShell()) return Probe(rootfsPath = paths.rootfsPath)
        val rootfs = paths.rootfsPath
        val script = probeScript(rootfs)
        val result = Root.exec(script)
        if (!result.ok) return Probe(rootfsPath = rootfs)

        val ready = result.value("ready") == "1"
        val ports = if (ready) listeningPorts() else emptySet()

        val flags = linkedMapOf<String, Boolean>()
        val servicePids = linkedMapOf<String, Int>()
        val definitions = mutableSetOf<String>()
        val bins = mutableSetOf<String>()
        val php = mutableListOf<String>()
        val node = mutableListOf<String>()
        val go = mutableListOf<String>()

        for (line in result.lines) {
            val key = line.substringBefore('=', "")
            val value = line.substringAfter('=', "").trim()
            if (key.isEmpty()) continue
            when {
                key == "pid" || key.startsWith("pid.") ->
                    value.toIntOrNull()?.let { pid -> servicePids[key.removePrefix("pid.")] = pid }
                key == "chroot" -> Unit
                key.startsWith("def.") -> definitions += key.removePrefix("def.")
                key.startsWith("flag.") -> flags[key.removePrefix("flag.")] = value == "1"
                key.startsWith("has.") -> bins += key.removePrefix("has.")
                key == "rt.php" -> if (value.isNotEmpty()) php += value
                key == "rt.node" -> if (value.isNotEmpty()) node += value
                key == "rt.go" -> if (value.isNotEmpty()) go += value
            }
        }

        return Probe(
            ran = true,
            rootfsPath = rootfs,
            rootfsReady = ready,
            osName = result.value("os"),
            chrootPid = result.value("chroot")?.toIntOrNull(),
            servicePids = servicePids,
            portsUp = ports,
            definitions = definitions,
            flags = flags,
            phpVersions = php.sorted(),
            nodeVersions = node.sortedBy { it.toDoubleOrNull() ?: 0.0 },
            goVersions = go.sorted(),
            pythonVersion = result.value("python")?.ifBlank { null },
            hermesVersion = result.value("hermes")?.ifBlank { null },
            nineRouterVersion = result.value("ninrouter")?.ifBlank { null },
            hermesBin = result.value("hermesbin")?.ifBlank { null },
            nineRouterBin = result.value("ninebin")?.ifBlank { null },
            installedBins = bins,
            rebootAutostart = result.value("boot") == "1",
            hasAppDemo = result.value("appdemo") == "1",
            hasUsrLocalNode = result.value("nodeusrlocal") == "1",
        )
    }

    /** TCP connect on loopback: a bound port means the process is listen()ing. */
    private fun listeningPorts(): Set<Int> = KnownPorts.all().filter { port ->
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 250)
            }
            true
        }.getOrDefault(false)
    }.toSet()

    private fun probeScript(rootfs: String): String {
        val r = Root.q(rootfs)
        val v = Root.q("$rootfs/etc/vps")
        return """
            R=$r
            V=$v
            [ -f "${'$'}R/etc/os-release" ] && [ -x "${'$'}R/bin/bash" ] && echo "ready=1"
            [ -f "${'$'}R/etc/os-release" ] && echo "os=$(sed -n 's/^PRETTY_NAME=//p' "${'$'}R/etc/os-release" 2>/dev/null | head -n1 | tr -d '\"')"
            CPID=$(cat "${'$'}V/chroot.pid" 2>/dev/null)
            [ -n "${'$'}CPID" ] && [ -d "/proc/${'$'}CPID" ] && echo "chroot=${'$'}CPID"
            [ -f "${'$'}V/autostart.enabled" ] && echo "boot=1"
            for f in "${'$'}V"/run/*.pid; do
              [ -f "${'$'}f" ] || continue
              id=${'$'}{f##*/}; id=${'$'}{id%.pid}
              pid=$(cat "${'$'}f" 2>/dev/null)
              [ -n "${'$'}pid" ] && [ -d "/proc/${'$'}pid" ] && echo "pid.${'$'}id=${'$'}pid"
            done
            for f in "${'$'}V"/services.d/*.sh; do
              [ -f "${'$'}f" ] || continue
              id=${'$'}{f##*/}; echo "def.${'$'}{id%.sh}=1"
            done
            if [ -f "${'$'}V/services.conf" ]; then
              while IFS='=' read -r k val; do
                case "${'$'}k" in ''|'#'*) continue;; esac
                [ "${'$'}val" = "1" ] && echo "flag.${'$'}k=1" || echo "flag.${'$'}k=0"
              done < "${'$'}V/services.conf"
            fi
            [ -x "${'$'}R/usr/sbin/nginx" ] && echo "has.nginx=1"
            [ -x "${'$'}R/usr/sbin/sshd" ] && echo "has.ssh=1"
            [ -x "${'$'}R/usr/sbin/mariadbd" ] && echo "has.mariadb=1"
            [ -x "${'$'}R/usr/local/bin/caddy" ] && echo "has.caddy=1"
            [ -x "${'$'}R/usr/bin/supervisord" ] && echo "has.supervisor=1"
            [ -x "${'$'}R/usr/bin/cron" ] && echo "has.cron=1"
            for f in "${'$'}R"/var/lib/postgresql/*/main/PG_VERSION; do
              [ -f "${'$'}f" ] && echo "has.postgres=1"
            done
            [ -f "${'$'}R/root/app/server.js" ] && echo "appdemo=1"
            [ -x "${'$'}R/usr/local/bin/node" ] && echo "nodeusrlocal=1"
            for d in "${'$'}R"/etc/php/*/; do
              [ -f "${'$'}d/fpm/php-fpm.conf" ] || continue
              echo "rt.php=$(basename "${'$'}d")"
            done
            for d in "${'$'}R"/root/.nvm/versions/node/*/; do
              [ -x "${'$'}d/bin/node" ] || continue
              n=$(basename "${'$'}d"); echo "rt.node=${'$'}{n#v}"
            done
            for d in "${'$'}R"/root/.gvm/versions/go*/; do
              [ -x "${'$'}d/bin/go" ] || continue
              n=$(basename "${'$'}d"); echo "rt.go=${'$'}{n#go}"
            done
            if [ -f "${'$'}R/root/.avps/python.version" ]; then
              echo "python=$(head -n1 "${'$'}R/root/.avps/python.version" 2>/dev/null)"
            elif [ -x "${'$'}R/usr/bin/python3" ]; then
              echo "python=system"
            fi
            # Binaries are searched too, so manual installs are detected. -L covers symlinks
            # whose absolute target only resolves inside the chroot.
            for p in /opt/hermes/venv/bin/hermes /usr/local/bin/hermes /root/.local/bin/hermes /root/.hermes/hermes-agent/venv/bin/hermes; do
              { [ -x "${'$'}R${'$'}p" ] || [ -L "${'$'}R${'$'}p" ]; } || continue
              v=${'$'}(head -n1 "${'$'}R/opt/hermes/.hermes_version" 2>/dev/null)
              echo "hermes=${'$'}{v:-manual}"; echo "hermesbin=${'$'}p"; break
            done
            for f in "${'$'}R"/usr/local/bin/9router "${'$'}R"/usr/bin/9router "${'$'}R"/root/.npm-global/bin/9router "${'$'}R"/root/.nvm/versions/node/*/bin/9router; do
              { [ -x "${'$'}f" ] || [ -L "${'$'}f" ]; } || continue
              v=${'$'}(head -n1 "${'$'}R/opt/9router/.9router_version" 2>/dev/null)
              echo "ninrouter=${'$'}{v:-manual}"; echo "ninebin=${'$'}{f#"${'$'}R"}"; break
            done
            echo "done=1"
        """.trimIndent()
    }
}
