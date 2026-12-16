package com.karuhundeveloper.androidvps.core

/**
 * File access to the rootfs through the root shell.
 *
 * The tree lives outside the app sandbox (and is owned by whoever installed it), so a plain
 * `File.writeText()` silently fails there. Every read and write goes through this class
 * instead, where root permissions apply.
 *
 * (Named GuestFs because Windows filesystems fold RootFs.kt into Rootfs.kt.)
 */
class GuestFs(private val paths: Paths) {

    fun abs(relative: String): String {
        val root = paths.rootfsPath.trimEnd('/')
        val rel = relative.trimStart('/')
        return if (rel.isEmpty()) root else "$root/$rel"
    }

    fun exists(relative: String): Boolean = Root.exists(abs(relative))

    fun isDirectory(relative: String): Boolean =
        Root.exec("[ -d ${Root.q(abs(relative))} ] && echo yes").lines.firstOrNull() == "yes"

    fun readText(relative: String): String? = Root.readText(abs(relative))

    fun writeText(relative: String, content: String, mode: String = "644"): Boolean =
        Root.writeText(abs(relative), content, mode)

    fun mkdirs(relative: String): Boolean = Root.mkdirs(abs(relative))

    fun delete(relative: String): Boolean = Root.remove(abs(relative))

    /** Directory names, sorted. Empty when missing. */
    fun list(relative: String): List<String> {
        val result = Root.exec("ls -1 ${Root.q(abs(relative))} 2>/dev/null")
        return if (result.ok) result.lines.map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
    }

    fun versionFile(relative: String): String? =
        readText(relative)?.lineSequence()?.firstOrNull()?.trim()?.ifBlank { null }

    /** True for an executable regular file. */
    fun isExecutable(relative: String): Boolean =
        Root.exec("[ -x ${Root.q(abs(relative))} ] && echo yes").lines.firstOrNull() == "yes"
}
