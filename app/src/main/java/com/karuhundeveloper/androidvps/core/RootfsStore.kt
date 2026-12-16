package com.karuhundeveloper.androidvps.core

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Where the Linux root filesystem lives.
 *
 * The app never creates its own tree: a rooted phone usually already has Debian from Termux
 * (or another chroot manager), so the path is discovered, adopted and remembered. Every
 * component reads [path] from here — nothing hardcodes a directory.
 */
class RootfsStore(private val ctx: Context) {

    private val file = File(ctx.filesDir, "rootfs_config.json")

    /** Remembered path, or the preferred default when nothing was chosen yet. */
    fun path(): String = stored() ?: DEFAULT

    fun stored(): String? = runCatching {
        if (!file.exists()) return null
        val json = JSONObject(file.readText())
        json.optString("rootfs_path").takeIf { it.startsWith("/") && it.length > 1 }
    }.getOrNull()

    fun save(path: String) {
        val json = JSONObject().put("rootfs_path", path.trimEnd('/')).put(
            "updated_at",
            System.currentTimeMillis(),
        )
        file.writeText(json.toString(2))
    }

    fun clear() = runCatching { file.delete() }.let { }

    /** A directory counts as a rootfs when it has os-release and a working bash. */
    fun isRootfs(path: String): Boolean = Root.exec(
        "[ -f ${Root.q("$path/etc/os-release")} ] && [ -x ${Root.q("$path/bin/bash")} ] && echo yes",
    ).lines.firstOrNull() == "yes"

    fun osName(path: String): String? = Root.exec(
        "grep -m1 '^PRETTY_NAME=' ${Root.q("$path/etc/os-release")} 2>/dev/null | cut -d= -f2-",
    ).text.trim().trim('"').ifBlank { null }

    /** Every known location, default first, that currently holds a valid root filesystem. */
    fun scan(): List<String> = CANDIDATES.filter { isRootfs(it) }

    /**
     * Same list, but built as one root command so a cold start costs a single su round trip
     * instead of one per candidate.
     */
    fun scanFast(): List<String> {
        val script = buildString {
            append("for p in")
            CANDIDATES.forEach { append(' ').append(Root.q(it)) }
            append("; do ")
            append("if [ -f \"\$p/etc/os-release\" ] && [ -x \"\$p/bin/bash\" ]; then echo \"ROOTFS=\$p\"; fi; ")
            append("done; ")
            // Globbed locations are expanded by the shell, so keep them separate.
            for (glob in GLOBS) {
                append("for p in $glob; do ")
                append("[ -f \"\$p/etc/os-release\" ] && [ -x \"\$p/bin/bash\" ] && echo \"ROOTFS=\$p\"; ")
                append("done; ")
            }
            // Name matches from proot-distro are directory names; expand one level up.
            append("true")
        }
        return Root.exec(script).lines
            .filter { it.startsWith("ROOTFS=") }
            .map { it.removePrefix("ROOTFS=").trim() }
            .filter { it.isNotBlank() }
            .distinct()
    }

    companion object {
        const val DEFAULT = "/data/local/debian"

        /** The app's own package name is filled in by the caller when scanning #5. */
        val CANDIDATES = listOf(
            DEFAULT,
            "/data/local/ubuntu",
            "/data/local/arch",
            "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/debian",
            "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/ubuntu",
            "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/alpine",
        )

        private val GLOBS = listOf(
            "/data/local/chroot-distro/*",
            "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/*",
        )
    }
}
