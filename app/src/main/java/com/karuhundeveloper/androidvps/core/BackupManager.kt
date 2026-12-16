package com.karuhundeveloper.androidvps.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class BackupResult(
    val file: File,
    val projects: Int,
    val databases: Int,
    val bytes: Long,
)

/**
 * Archives project files, the project manifest, and MariaDB dumps into one `.tar.gz`.
 *
 * Project dependency folders (`node_modules`, `vendor`, `.git`) are skipped because they are
 * large and reproducible. Restoring overwrites project folders with the archive contents and
 * imports the manifest, so the app regenerates nginx/Caddy/supervisor config afterwards.
 */
class BackupManager(
    private val paths: Paths,
    private val chroot: Chroot,
    private val projects: ProjectManager,
    private val rootfs: Rootfs,
) {
    private val backupDir = File(paths.rootfs, "root/.avps/backups")

    /** Creates a backup inside Debian and returns the host-side file. */
    suspend fun create(onLine: (String) -> Unit = {}): Result<BackupResult> = withContext(Dispatchers.IO) {
        if (!rootfs.installed) return@withContext Result.failure(IllegalStateException("Install Debian first."))
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "avps-$stamp.tar.gz"
        val manifest = File(paths.shared, "backup-manifest.json")
        manifest.writeText(projects.manifestJson())

        val script = """
            set -e
            B=/root/.avps/backups
            rm -rf "${'$'}B/stage"
            mkdir -p "${'$'}B/stage/db"
            cp /mnt/shared/backup-manifest.json "${'$'}B/stage/manifest.json"
            if [ -f /root/.avps/mariadb.cnf ] && command -v mariadb-dump >/dev/null 2>&1; then
              mariadb --defaults-extra-file=/root/.avps/mariadb.cnf -N -e 'show databases' 2>/dev/null \
                | grep -Ev '^(information_schema|performance_schema|mysql|sys)${'$'}' \
                | while IFS= read -r db; do
                    [ -n "${'$'}db" ] || continue
                    mariadb-dump --defaults-extra-file=/root/.avps/mariadb.cnf \
                      --single-transaction --skip-lock-tables "${'$'}db" \
                      > "${'$'}B/stage/db/${'$'}db.sql" 2>/dev/null || rm -f "${'$'}B/stage/db/${'$'}db.sql"
                  done
            fi
            tar -czf "${'$'}B/${name}" \
              --exclude='*/node_modules' --exclude='*/vendor' --exclude='*/.git' \
              --exclude='*/.venv' --exclude='*/venv' \
              -C /root/projects . \
              ${'$'}([ -d /mnt/projects ] && echo "-C /mnt/projects .") \
              -C "${'$'}B/stage" manifest.json db
            echo "DBS=${'$'}(ls -1 "${'$'}B/stage/db" 2>/dev/null | wc -l)"
            rm -rf "${'$'}B/stage"
            ls -1t "${'$'}B"/avps-*.tar.gz 2>/dev/null | tail -n +4 | xargs -r rm -f
        """.trimIndent()

        val output = StringBuilder()
        val code = chroot.shell(script) { line ->
            if (line.isNotBlank()) {
                output.appendLine(line)
                onLine(line)
            }
        }
        val file = File(backupDir, name)
        if (code != 0 || !file.exists()) {
            val detail = output.toString().trim().takeLast(300)
            return@withContext Result.failure(
                IllegalStateException(if (detail.isBlank()) "Backup failed (exit $code)." else detail),
            )
        }

        val dbCount = output.lines()
            .firstOrNull { it.startsWith("DBS=") }
            ?.removePrefix("DBS=")
            ?.trim()
            ?.toIntOrNull() ?: 0
        Result.success(
            BackupResult(
                file = file,
                projects = projects.state.value.size,
                databases = dbCount,
                bytes = file.length(),
            ),
        )
    }

    /**
     * Restores a previously created archive. The archive is staged inside Debian, validated
     * for path traversal, then project folders are replaced and the manifest is imported.
     */
    suspend fun restore(archive: File, onLine: (String) -> Unit = {}): Result<Unit> = withContext(Dispatchers.IO) {
        if (!rootfs.installed) return@withContext Result.failure(IllegalStateException("Install Debian first."))
        val staged = File(paths.shared, "restore.tar.gz")
        runCatching { archive.copyTo(staged, overwrite = true) }
            .getOrElse { return@withContext Result.failure(it) }

        val listing = StringBuilder()
        val listCode = chroot.shell("tar -tzf /mnt/shared/restore.tar.gz") { line ->
            listing.appendLine(line)
        }
        if (listCode != 0) {
            return@withContext Result.failure(IllegalStateException("That file is not a readable .tar.gz archive."))
        }
        val entries = listing.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (entries.any { it.startsWith("/") || it.split('/').contains("..") }) {
            return@withContext Result.failure(IllegalStateException("The archive contains unsafe paths."))
        }
        if (entries.none { it == "./manifest.json" || it == "manifest.json" }) {
            return@withContext Result.failure(IllegalStateException("The archive has no project manifest."))
        }

        val script = """
            set -e
            R=/root/.avps/restore
            rm -rf "${'$'}R"
            mkdir -p "${'$'}R"
            tar -xzf /mnt/shared/restore.tar.gz -C "${'$'}R"
            mkdir -p /root/projects
            for d in "${'$'}R"/*; do
              [ -e "${'$'}d" ] || continue
              name=${'$'}(basename "${'$'}d")
              case "${'$'}name" in
                manifest.json|db) continue ;;
              esac
              mkdir -p "/root/projects/${'$'}name"
              cp -a "${'$'}d/." "/root/projects/${'$'}name/"
              rm -rf "${'$'}d"
            done
            if [ -d "${'$'}R/db" ] && [ -f /root/.avps/mariadb.cnf ] && command -v mariadb >/dev/null 2>&1; then
              for f in "${'$'}R"/db/*.sql; do
                [ -e "${'$'}f" ] || continue
                db=${'$'}(basename "${'$'}f" .sql)
                mariadb --defaults-extra-file=/root/.avps/mariadb.cnf \
                  -e "CREATE DATABASE IF NOT EXISTS \`${'$'}db\`" 2>/dev/null || true
                mariadb --defaults-extra-file=/root/.avps/mariadb.cnf "${'$'}db" < "${'$'}f" 2>/dev/null || true
              done
            fi
        """.trimIndent()

        val output = StringBuilder()
        val code = chroot.shell(script) { line ->
            if (line.isNotBlank()) {
                output.appendLine(line)
                onLine(line)
            }
        }
        if (code != 0) {
            val detail = output.toString().trim().takeLast(300)
            return@withContext Result.failure(
                IllegalStateException(if (detail.isBlank()) "Restore failed (exit $code)." else detail),
            )
        }

        val manifest = File(paths.rootfs, "root/.avps/restore/manifest.json")
        if (!manifest.exists()) {
            return@withContext Result.failure(IllegalStateException("The archive has no project manifest."))
        }
        val error = projects.importManifest(manifest.readText())
        if (error != null) return@withContext Result.failure(IllegalStateException(error))

        // Shared-storage projects are backed up beside internal ones. Move their restored
        // folders to the external root after the manifest says which ones are shared.
        val sharedSlugs = projects.state.value
            .filter { it.storage == ProjectStorage.SHARED }
            .map { it.slug }
        if (sharedSlugs.isNotEmpty()) {
            val move = buildString {
                appendLine("set -e")
                appendLine("mkdir -p /mnt/projects")
                for (slug in sharedSlugs) {
                    val q = shQuote("/root/projects/$slug")
                    val dest = shQuote("/mnt/projects/$slug")
                    appendLine("if [ -d $q ]; then")
                    appendLine("  mkdir -p $dest")
                    appendLine("  cp -a $q/. $dest/")
                    appendLine("  rm -rf $q")
                    appendLine("fi")
                }
            }
            val moveOutput = StringBuilder()
            val moveCode = chroot.shell(move) { line -> if (line.isNotBlank()) moveOutput.appendLine(line) }
            if (moveCode != 0) {
                val detail = moveOutput.toString().trim().takeLast(300)
                return@withContext Result.failure(
                    IllegalStateException(if (detail.isBlank()) "Could not move shared projects." else detail),
                )
            }
        }

        runCatching { File(paths.rootfs, "root/.avps/restore").deleteRecursively() }
        runCatching { staged.delete() }
        Result.success(Unit)
    }

    private fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
