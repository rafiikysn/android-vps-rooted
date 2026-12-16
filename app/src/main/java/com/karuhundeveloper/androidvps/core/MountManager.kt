package com.karuhundeveloper.androidvps.core

/**
 * Bind mounts a chroot needs.
 *
 * Every mount happens inside a private mount namespace created with `unshare -m`. Nothing is
 * ever mounted in the host namespace: if the app or the supervisor dies, the kernel drops the
 * whole namespace and the phone is not left with a half-mounted Debian that breaks OTA
 * updates or the next boot.
 */
object MountManager {

    /** Shell lines that prepare [rootfs] for chroot. Runs inside `unshare -m`. */
    fun prelude(rootfs: String): String {
        val r = Root.q(rootfs)
        val rel = listOf(
            "proc", "sys", "dev", "dev/pts", "dev/fd", "run", "run/sshd", "tmp", "etc/vps/run",
        ).joinToString(" ") { Root.q("$rootfs/$it") }
        return """
            mount --make-rprivate / 2>/dev/null || true
            mkdir -p $rel
            mount -t proc proc $r/proc 2>/dev/null || mount --bind /proc $r/proc 2>/dev/null || true
            mount -t sysfs sysfs $r/sys 2>/dev/null || mount --bind /sys $r/sys 2>/dev/null || true
            mount --bind /dev $r/dev 2>/dev/null || true
            mount --bind /dev/pts $r/dev/pts 2>/dev/null || true
            mount --bind /proc/self/fd $r/dev/fd 2>/dev/null || true
            printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > $r/etc/resolv.conf 2>/dev/null || true
        """.trimIndent()
    }

    /** Extra bind mounts a project asked for (`host:guest`). Used by shared-storage projects. */
    fun binds(rootfs: String, extra: List<String>): String = extra.joinToString("\n") { bind ->
        val host = bind.substringBefore(':')
        val guest = bind.substringAfter(':', host)
        val target = if (guest.startsWith("/")) "$rootfs$guest" else "$rootfs/$guest"
        "mkdir -p ${Root.q(target)} 2>/dev/null; mount --bind ${Root.q(host)} ${Root.q(target)} 2>/dev/null || true"
    }

    /**
     * Wraps [inner] (a shell command run as root inside the namespace) so it sees the mounts.
     * `unshare -m` is what keeps the mounts out of the host namespace.
     */
    fun wrap(rootfs: String, inner: String): String =
        "exec unshare -m /system/bin/sh -c " + Root.q("${prelude(rootfs)}\n$inner")

    /**
     * Startup command for the long-lived supervisor: mounts, pid file, then start-all.sh.
     *
     * The shared folders are bound here too, so projects that live on shared storage still
     * resolve `/mnt/shared` and `/mnt/projects` when the tree is started at boot.
     */
    fun supervisorCommand(rootfs: String, shared: String? = null, projects: String? = null): String {
        val pidFile = Root.q("$rootfs/etc/vps/chroot.pid")
        val extra = buildString {
            if (shared != null) {
                append("mkdir -p ").append(Root.q("$rootfs/mnt/shared")).append(" 2>/dev/null\n")
                append("mount --bind ").append(Root.q(shared)).append(' ')
                    .append(Root.q("$rootfs/mnt/shared")).append(" 2>/dev/null || true\n")
            }
            if (projects != null) {
                append("mkdir -p ").append(Root.q("$rootfs/mnt/projects")).append(" 2>/dev/null\n")
                append("mount --bind ").append(Root.q(projects)).append(' ')
                    .append(Root.q("$rootfs/mnt/projects")).append(" 2>/dev/null || true\n")
            }
        }
        val inner = buildString {
            if (extra.isNotBlank()) append(extra)
            append("echo ${'$'}${'$'} > $pidFile\n")
            append("exec chroot ${Root.q(rootfs)} /bin/bash -c 'exec /etc/vps/start-all.sh'")
        }
        return wrap(rootfs, inner)
    }
}
