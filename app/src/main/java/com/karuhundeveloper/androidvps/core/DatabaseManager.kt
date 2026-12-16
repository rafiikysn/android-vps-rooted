package com.karuhundeveloper.androidvps.core

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.random.Random

data class DatabaseCredentials(
    val name: String,
    val user: String,
    val password: String,
    val host: String = "127.0.0.1",
    val port: Int = 3306,
) {
    val url: String get() = "mysql://$user:$password@$host:$port/$name"
}

data class DatabaseState(
    val installed: Boolean = false,
    val running: Boolean = false,
    val databases: List<String> = emptyList(),
    val credentials: List<DatabaseCredentials> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val log: List<String> = emptyList(),
)

/**
 * Creates and removes MariaDB databases and their app users through the guest client.
 * The server binds to 127.0.0.1; databases are never exposed by the tunnel automatically.
 */
class DatabaseManager(
    private val ctx: Context,
    private val paths: Paths,
    private val chroot: Chroot,
) {
    private val _state = MutableStateFlow(DatabaseState(installed = installed()))
    val state: StateFlow<DatabaseState> = _state.asStateFlow()

    private val secrets by lazy {
        val key = MasterKey.Builder(ctx)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            ctx,
            "avps_databases",
            key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    init {
        _state.value = _state.value.copy(credentials = loadCredentials())
    }

    fun installed(): Boolean = File(paths.rootfs, "usr/sbin/mariadbd").exists()

    suspend fun refresh(): Unit = withContext(Dispatchers.IO) {
        val installed = installed()
        if (!installed) {
            _state.value = DatabaseState(installed = false, credentials = loadCredentials())
            return@withContext
        }
        _state.value = _state.value.copy(installed = true, busy = true, error = null)
        var failure: String? = null
        val lines = mutableListOf<String>()
        val code = runSql(
            "SELECT schema_name FROM information_schema.schemata " +
                "WHERE schema_name NOT IN ('information_schema','performance_schema','mysql','sys') " +
                "ORDER BY schema_name;",
            lines = lines,
        ) { failure = it }
        val databases = lines
            .map { it.trim() }
            .filter { it.isNotBlank() && !it.contains("ERROR") }
        _state.value = _state.value.copy(
            installed = true,
            running = code == 0,
            databases = if (code == 0) databases else _state.value.databases,
            credentials = loadCredentials(),
            busy = false,
            error = if (code == 0) null else failure ?: "MariaDB is not running.",
        )
    }

    suspend fun create(name: String, user: String, password: String): String? =
        withContext(Dispatchers.IO) {
            val db = name.trim()
            val dbUser = user.trim()
            if (!validName(db)) return@withContext "Use letters, digits and _ (max 32)."
            if (!validName(dbUser)) return@withContext "User must be letters, digits and _ (max 32)."
            if (password.length < 8) return@withContext "Use a password with at least 8 characters."
            if (_state.value.databases.any { it == db }) return@withContext "Database $db already exists."

            _state.value = _state.value.copy(busy = true, error = null, message = null)
            val escapedPassword = password.replace("\\", "\\\\").replace("'", "''")
            val sql = """
                CREATE DATABASE `$db` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
                CREATE USER '$dbUser'@'localhost' IDENTIFIED BY '$escapedPassword';
                GRANT ALL PRIVILEGES ON `$db`.* TO '$dbUser'@'localhost';
                FLUSH PRIVILEGES;
            """.trimIndent()
            var failure: String? = null
            val log = mutableListOf<String>()
            val code = runSql(sql, lines = log) { failure = it }
            if (code == 0) {
                val credentials = loadCredentials().filterNot { it.name == db } +
                    DatabaseCredentials(name = db, user = dbUser, password = password)
                saveCredentials(credentials)
                _state.value = _state.value.copy(
                    busy = false,
                    message = "Created $db.",
                    log = log.takeLast(12),
                )
                refresh()
                null
            } else {
                _state.value = _state.value.copy(
                    busy = false,
                    error = failure ?: "MariaDB rejected the statement.",
                    log = log.takeLast(12),
                )
                _state.value.error
            }
        }

    suspend fun drop(name: String): String? = withContext(Dispatchers.IO) {
        if (!validName(name)) return@withContext "Invalid database name."
        val credentials = loadCredentials().firstOrNull { it.name == name }
        _state.value = _state.value.copy(busy = true, error = null, message = null)
        val sql = buildString {
            appendLine("DROP DATABASE IF EXISTS `$name`;")
            if (credentials != null) {
                appendLine("DROP USER IF EXISTS '${credentials.user}'@'localhost';")
            }
            appendLine("FLUSH PRIVILEGES;")
        }
        var failure: String? = null
        val log = mutableListOf<String>()
        val code = runSql(sql, lines = log) { failure = it }
        if (code == 0) {
            saveCredentials(loadCredentials().filterNot { it.name == name })
            _state.value = _state.value.copy(
                busy = false,
                message = "Removed $name.",
                log = log.takeLast(12),
            )
            refresh()
            null
        } else {
            _state.value = _state.value.copy(
                busy = false,
                error = failure ?: "MariaDB rejected the statement.",
                log = log.takeLast(12),
            )
            _state.value.error
        }
    }

    fun generatePassword(): String {
        val alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return buildString {
            repeat(18) { append(alphabet[Random.nextInt(alphabet.length)]) }
        }
    }

    private fun runSql(
        sql: String,
        lines: MutableList<String>,
        onError: (String) -> Unit,
    ): Int = runCatching {
        chroot.run(
            listOf(
                "/usr/bin/mariadb",
                "--defaults-extra-file=/root/.avps/mariadb.cnf",
                "-N", "-B", "-e", sql,
            ),
            onLine = { line ->
                lines += line
                if (line.contains("ERROR", ignoreCase = true)) onError(line.trim())
            },
        )
    }.getOrElse { error ->
        onError(error.message ?: "Could not start the MariaDB client.")
        -1
    }

    private fun validName(value: String): Boolean =
        value.length in 1..32 && value.all { it.isLetterOrDigit() || it == '_' }

    private fun loadCredentials(): List<DatabaseCredentials> = runCatching {
        val raw = secrets.getString("databases", "").orEmpty()
        if (raw.isBlank()) return@runCatching emptyList()
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                add(
                    DatabaseCredentials(
                        name = item.optString("name"),
                        user = item.optString("user"),
                        password = item.optString("password"),
                        host = item.optString("host", "127.0.0.1"),
                        port = item.optInt("port", 3306),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun saveCredentials(list: List<DatabaseCredentials>) {
        val array = JSONArray()
        for (item in list) {
            array.put(
                JSONObject()
                    .put("name", item.name)
                    .put("user", item.user)
                    .put("password", item.password)
                    .put("host", item.host)
                    .put("port", item.port),
            )
        }
        runCatching { secrets.edit().putString("databases", array.toString()).apply() }
    }
}
