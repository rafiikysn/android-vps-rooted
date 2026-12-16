package com.karuhundeveloper.androidvps.core

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * On-device layout.
 *
 * cloudflared ships inside the APK as libcloudflared.so and runs from nativeLibraryDir, the
 * only place an app targeting SDK >= 29 may exec from. The Linux tree itself lives outside
 * the sandbox at [rootfsPath] (usually /data/local/debian) and is reached through root only.
 */
class Paths(val ctx: Context) {

    val store = RootfsStore(ctx)

    val libDir: File = File(ctx.applicationInfo.nativeLibraryDir)
    val files: File = ctx.filesDir
    val shared: File = File(files, "shared")
    val sharedProjects: File = File(Environment.getExternalStorageDirectory(), "AndroidVPS/projects")
    val deps: File = File(files, "deps")
    val scripts: File = File(shared, "scripts")
    val logs: File = File(files, "logs")
    val tmp: File = File(ctx.cacheDir, "tmp")

    /** Where the old proot build kept its rootfs; offered as an adoption candidate. */
    val legacyRootfs: File = File(files, "debian")

    /** Active Linux tree, absolute host path. */
    val rootfsPath: String get() = store.path()

    val rootfs: File get() = File(rootfsPath)

    /** True when the configured tree looks like a rootfs, judged from app storage only. */
    val rootfsReady: Boolean get() = File(rootfs, "etc/os-release").exists()

    fun exe(name: String): String = File(libDir, "lib$name.so").path

    /** App-private scratch for install logs and generated service definitions. */
    fun workDir(name: String): File = File(files, "work/$name").also { it.mkdirs() }

    fun ensure() {
        for (dir in listOf(shared, deps, scripts, logs, tmp, File(files, "work"))) dir.mkdirs()
        // Only succeeds after the user grants all-files access; harmless otherwise.
        runCatching { sharedProjects.mkdirs() }
    }
}
