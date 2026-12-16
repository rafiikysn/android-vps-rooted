package com.karuhundeveloper.androidvps.core

import android.util.Base64
import java.io.File

/**
 * Runs commands inside the adopted Linux tree with `chroot`.
 *
 * Replaces the old proot launcher: no ptrace, no fake root, native performance. Each call
 * gets a fresh private mount namespace (see [MountManager]) so an interrupted command cannot
 * leave mounts behind.
 */
class Chroot(private val paths: Paths) {

    /** Shared-storage projects bind their dependency folders; kept for API compatibility. */
    @Volatile
    var extraBinds: (() -> List<String>)? = null

    fun rootfs(): String = paths.rootfsPath

    fun available(): Boolean = Root.exists("${rootfs()}/bin/bash")

    fun quote(value: String): String = Root.q(value)

    /** `cd <workdir> && env K=V … exec <argv>` as one shell line. */
    fun innerScript(argv: List<String>, env: Map<String, String>, workdir: String): String {
        // The su shell carries Android's PATH, so always start from the guest environment and
        // call env by full path. `exec K=V cmd` would look for a program named "K=V".
        val envPrefix = (BASE_ENV + env).entries.joinToString(" ") { (k, v) -> "${k}=${quote(v)}" }
        val command = argv.joinToString(" ") { quote(it) }
        return "cd ${quote(workdir)} 2>/dev/null || cd /; exec /usr/bin/env $envPrefix $command"
    }

    /** Full host-side command line: unshare + mounts + chroot + [inner]. */
    fun commandLine(inner: String, withBinds: Boolean = true): String {
        val rootfs = rootfs()
        val binds = if (withBinds) {
            // Same view the proot build had: app storage shared folder and the opt-in public
            // projects folder are reachable inside the tree at fixed mount points.
            val base = buildList {
                add("${paths.shared.path}:/mnt/shared")
                if (paths.sharedProjects.isDirectory) add("${paths.sharedProjects.path}:/mnt/projects")
                addAll(extraBinds?.invoke().orEmpty())
            }
            MountManager.binds(rootfs, base)
        } else {
            ""
        }
        val script = buildString {
            append(MountManager.prelude(rootfs))
            if (binds.isNotBlank()) append('\n').append(binds)
            append("\nexec chroot ")
            append(quote(rootfs))
            append(" /bin/bash -c ")
            append(quote(inner))
        }
        // No leading `exec`: this string is fed to libsu's long-lived shell, and replacing that
        // shell would kill the root session. The inner `exec chroot` keeps the guest pid.
        return "unshare -m /system/bin/sh -c " + quote(script)
    }

    fun commandLine(argv: List<String>, env: Map<String, String>, workdir: String): String =
        commandLine(innerScript(argv, env, workdir))

    /** Runs a command and returns its exit code. Output arrives line by line at the end. */
    fun run(
        argv: List<String>,
        env: Map<String, String> = emptyMap(),
        workdir: String = "/root",
        onLine: (String) -> Unit,
    ): Int {
        val result = Root.exec(commandLine(argv, env, workdir))
        result.lines.forEach(onLine)
        return result.code
    }

    /** Runs a guest shell snippet (`sh -c`), streaming its output. */
    fun shell(script: String, onLine: (String) -> Unit): Int =
        run(listOf("/bin/sh", "-c", script), onLine = onLine)

    fun execCapture(script: String): Pair<Int, String> {
        val result = Root.exec(commandLine(innerScript(listOf("/bin/sh", "-c", script), emptyMap(), "/root")))
        return result.code to result.text
    }

    /**
     * Starts a long job in the background and returns immediately.
     *
     * Output goes to [logPath] on the host and the exit code to [donePath]. Long installs use
     * this instead of a blocking call so the shared root shell stays free for status probes.
     */
    fun spawn(script: String, logPath: String, donePath: String, tag: String = "vps"): Int {
        val rootfs = rootfs()
        val inner = MountManager.prelude(rootfs) + "\nexec chroot " + quote(rootfs) +
            " /bin/bash -c " + quote(script)
        val hostScript = "unshare -m /system/bin/sh -c " + quote(inner) +
            "; echo \$? > " + quote(donePath)
        val wrapper = buildString {
            append("mkdir -p ").append(quote(File(logPath).parent ?: "/data/local/tmp")).append("; ")
            append("rm -f ").append(quote(logPath)).append(' ').append(quote(donePath)).append("; ")
            append("nohup setsid /system/bin/sh -c ").append(quote(hostScript))
            append(" > ").append(quote(logPath)).append(" 2>&1 < /dev/null &")
            append(" echo \$!")
        }
        val result = Root.exec(wrapper)
        return result.lines.firstOrNull()?.trim()?.toIntOrNull() ?: -1
    }

    /** Lines of [logPath] starting at [fromLine] (0-based). Reads through root. */
    fun readLog(logPath: String, fromLine: Int): List<String> {
        val result = Root.exec("tail -n +${fromLine + 1} ${quote(logPath)} 2>/dev/null | tail -n 400")
        return if (result.code == 0) result.lines else emptyList()
    }

    fun doneCode(donePath: String): Int? =
        Root.exec("cat ${quote(donePath)} 2>/dev/null").lines.firstOrNull()?.trim()?.toIntOrNull()

    /** Writes an asset script into the tree at [innerPath] with the given mode. */
    fun installScript(assetName: String, innerPath: String, mode: String = "755"): Boolean {
        val content = runCatching {
            paths.ctx.assets.open(assetName).bufferedReader().use { it.readText() }
        }.getOrNull() ?: return false
        val target = "${rootfs().trimEnd('/')}/${innerPath.trimStart('/')}"
        return Root.writeText(target, content.replace("\r\n", "\n"), mode)
    }

    fun copyHostFile(source: String, innerPath: String, mode: String = "755"): Boolean {
        val target = "${rootfs().trimEnd('/')}/${innerPath.trimStart('/')}"
        return Root.exec(
            "mkdir -p ${quote(target.substringBeforeLast('/'))} && " +
                "cp ${quote(source)} ${quote(target)} && chmod $mode ${quote(target)}",
        ).ok
    }

    /**
     * Interactive PTY shell. `script` gives bash a real tty so Ctrl+C, vim and top work.
     * The returned process is a root shell running [commandLine], owned by the caller.
     */
    fun openTerminal(argv: List<String>, env: Map<String, String>, workdir: String): Process? {
        val inner = innerScript(argv, env, workdir)
        return Root.interactiveShell(commandLine(inner))
    }

    companion object {
        /** Base environment for guest commands: same as the old proot launcher. */
        val BASE_ENV = mapOf(
            "HOME" to "/root",
            "USER" to "root",
            "LOGNAME" to "root",
            "SHELL" to "/bin/bash",
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "TERM" to "xterm-256color",
            "TMPDIR" to "/tmp",
            "PATH" to "/opt/hermes/venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        )

        fun encode(value: String): String =
            Base64.encodeToString(value.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }
}
