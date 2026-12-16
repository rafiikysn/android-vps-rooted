package com.karuhundeveloper.androidvps.core

/**
 * The `chroot.pid` lock inside the rootfs.
 *
 * Two things can start the tree: the app and `/data/adb/service.d/vps_autostart.sh`. Both
 * write this file, so whoever comes second sees a live pid and backs off instead of mounting
 * the same tree twice.
 */
class ServiceLock(private val paths: Paths) {

    private val etc: String get() = paths.rootfsPath.trimEnd('/') + "/etc/vps"

    val pidPath: String get() = "$etc/chroot.pid"

    fun readPid(): Int? =
        Root.exec("cat ${Root.q(pidPath)} 2>/dev/null").lines.firstOrNull()?.trim()?.toIntOrNull()

    /** A pid counts only when the process still exists and is our supervisor. */
    fun isAlive(pid: Int?): Boolean {
        if (pid == null || pid <= 1) return false
        val result = Root.exec(
            "[ -d /proc/$pid ] && tr '\\0' ' ' < /proc/$pid/cmdline 2>/dev/null | " +
                "grep -qE 'start-all|chroot' && echo alive",
        )
        return result.lines.any { it.trim() == "alive" }
    }

    fun runningPid(): Int? = readPid()?.takeIf { isAlive(it) }

    fun writePid(pid: Int): Boolean = Root.writeText(pidPath, "$pid\n")

    fun clear(): Boolean = Root.exec("rm -f ${Root.q(pidPath)}").ok

    /** Stops the supervisor and everything it spawned, then drops the lock file. */
    fun stop(): Boolean {
        val pid = readPid()
        var stopped = false
        // Services started from the UI via ctl.sh live in their own mount namespace, so they
        // are not children of the supervisor. Their pid files are the index of what to kill.
        for ((_, child) in servicePids()) {
            Root.killTree(child)
            stopped = true
        }
        if (pid != null && pid > 1) {
            Root.killTree(pid)
            stopped = true
        }
        clear()
        Root.exec("rm -f ${Root.q("$etc/run")}/*.pid 2>/dev/null; true")
        return stopped
    }

    /** `<id> -> pid` for every run/<id>.pid that still points at a live process. */
    fun servicePids(): Map<String, Int> {
        val result = Root.exec(
            "for f in ${Root.q("$etc/run")}/*.pid; do " +
                "[ -f \"\$f\" ] || continue; " +
                "p=\$(cat \"\$f\" 2>/dev/null); " +
                "[ -n \"\$p\" ] && [ -d \"/proc/\$p\" ] && echo \"\${f##*/}=\$p\"; " +
                "done",
        )
        return result.lines.mapNotNull { line ->
            val name = line.substringBeforeLast('.', "").trim()
            val value = line.substringAfterLast('=', "").trim().toIntOrNull()
            if (name.isEmpty() || value == null) null else name to value
        }.toMap()
    }
}
