package com.karuhundeveloper.androidvps.core

import android.util.Base64
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Exit code plus merged stdout/stderr of one root command. */
data class RootResult(val code: Int, val lines: List<String>) {
    val text: String get() = lines.joinToString("\n")
    val ok: Boolean get() = code == 0

    fun value(key: String): String? =
        lines.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.trim()
}

/**
 * The only entry point for privileged work.
 *
 * Everything goes through libsu, which keeps one `su` session alive and asks
 * Magisk/KernelSU/APatch for the grant exactly once. No `Runtime.exec("su")` anywhere: a raw
 * su spawn loses the exit code when the root manager rewrites the command and leaks a
 * process per call.
 */
object Root {

    /** True once the root manager has granted this app. Never prompts. */
    fun isRoot(): Boolean = runCatching { Shell.isAppGrantedRoot() == true }.getOrDefault(false)

    /** True when a shell is usable right now (a grant that was revoked returns false). */
    fun hasShell(): Boolean = runCatching {
        val shell = Shell.getShell()
        shell.isRoot && shell.isAlive
    }.getOrDefault(false)

    /**
     * Asks the root manager for a grant, showing the Magisk/KSU/APatch prompt when needed.
     * Blocks while the user answers, so it must not run on the main thread.
     */
    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        if (hasShell()) return@withContext true
        runCatching {
            Shell.getShell().isRoot
        }.getOrDefault(false)
    }

    fun exec(command: String): RootResult = runCatching {
        val result = Shell.cmd(command).exec()
        RootResult(result.code, result.out)
    }.getOrElse { error ->
        RootResult(-1, listOf("!! ${error.message ?: error.javaClass.simpleName}"))
    }

    /** Absolute path or plain token, single-quoted for the root shell. */
    fun q(value: String): String {
        require(!value.contains('\u0000')) { "NUL in path" }
        return "'" + value.replace("'", "'\\''") + "'"
    }

    fun exists(path: String): Boolean =
        exec("[ -e ${q(path)} ] && echo yes").lines.firstOrNull() == "yes"

    fun readText(path: String): String? {
        val result = exec("cat ${q(path)}")
        return if (result.code == 0) result.text else null
    }

    /** Writes a file as root. The payload travels base64-encoded so quotes and $ are safe. */
    fun writeText(path: String, content: String, mode: String = "644"): Boolean {
        val payload = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val dir = path.substringBeforeLast('/', "/")
        val script = buildString {
            append("mkdir -p ${q(dir)} && ")
            append("printf %s ${q(payload)} | base64 -d > ${q(path)} && ")
            append("chmod $mode ${q(path)}")
        }
        return exec(script).ok
    }

    fun mkdirs(path: String): Boolean = exec("mkdir -p ${q(path)}").ok

    fun remove(path: String): Boolean = exec("rm -rf -- ${q(path)}").ok

    /**
     * rm -rf that refuses (exit 3) while anything is still mounted at or below [path], so a
     * bind mount such as /sdcard is never emptied by deleting the rootfs. Exit 4 means the
     * check could not run. Runs in a subshell so `exit` does not close the shared root shell.
     */
    fun removeUnlessMounted(path: String): RootResult = exec(
        """
        (
          t=$(readlink -f ${q(path)} 2>/dev/null)
          [ -n "${'$'}t" ] || t=${q(path)}
          [ "${'$'}t" != / ] || exit 4
          for f in /proc/self/mounts /proc/1/mounts; do
            [ -r "${'$'}f" ] || exit 4
            while read -r _ m _; do
              case "${'$'}m" in "${'$'}t"|"${'$'}t"/*) exit 3 ;; esac
            done < "${'$'}f"
          done
          rm -rf -- "${'$'}t"
        )
        """.trimIndent(),
    )

    fun chmod(path: String, mode: String): Boolean = exec("chmod $mode ${q(path)}").ok

    /**
     * Sends SIGKILL to a pid, its direct children and its process group.
     *
     * The chroot supervisor is started with `setsid`, so its pid is also its group id and a
     * group kill reaches every service it spawned. The child sweep covers processes that
     * daemonised into their own session.
     */
    fun killTree(pid: Int): Int {
        if (pid <= 1) return 0
        val result = exec(
            """
            for round in 1 2 3; do
              for p in /proc/[0-9]*; do
                q=${'$'}{p#/proc/}
                pp=$(sed 's/^.*) //' ${'$'}p/stat 2>/dev/null | cut -d' ' -f2)
                [ "${'$'}pp" = "$pid" ] && kill -9 ${'$'}q 2>/dev/null
              done
              kill -9 -$pid 2>/dev/null
              kill -9 $pid 2>/dev/null
            done
            echo ok
            """.trimIndent(),
        )
        return if (result.ok) 1 else 0
    }

    /**
     * Spawns an interactive root shell for the terminal tab.
     *
     * libsu 5's core module runs a command and hands back its output once it finishes: it has
     * no duplex stream, so a PTY cannot be driven through it. By the time this is called the
     * grant already exists (see [requestRoot]) and libsu reported success; the terminal then
     * spawns the granted `su` binary directly, because a terminal needs byte-level streaming
     * in both directions. Ordinary commands and installs never take this path.
     */
    fun interactiveShell(command: String): Process? {
        if (!hasShell()) return null
        val candidates = listOf("/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/sbin/su")
        val su = candidates.firstOrNull { File(it).exists() } ?: "su"
        return runCatching {
            ProcessBuilder(su, "-c", command)
                .redirectErrorStream(true)
                .start()
        }.getOrNull()
    }
}
