package com.karuhundeveloper.androidvps.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Interactive login shell inside Debian.
 *
 * The shell runs under `script`, which gives it a real PTY even though the app talks to it
 * through pipes. Line editing, colours, Ctrl+C and curses programs therefore behave normally.
 * ANSI sequences are kept in the buffer and rendered by the terminal view; only the current
 * line is rewritten on `\r` so progress bars do not flood the transcript.
 */
class TerminalSession(
    private val chroot: Chroot,
    private val paths: Paths,
    private val title: String = "AndroidVPS terminal",
    private val workdir: String = "/root",
    private val login: Boolean = true,
    private val env: () -> Map<String, String> = { emptyMap() },
) {
    private val _lines = MutableStateFlow(listOf(title, ""))
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val lock = Any()
    private var process: Process? = null
    private var reader: Thread? = null

    fun pid(): Int? = process?.let { Proc.pidOf(it) }

    fun ensureStarted() {
        synchronized(lock) {
            if (process?.isAlive == true) return
            start()
        }
    }

    fun restart() {
        synchronized(lock) {
            process?.let { p -> Proc.killTree(p) }
            process = null
            _running.value = false
            start()
        }
    }

    private fun start() {
        val rootfs = chroot.rootfs()
        if (!Root.exists("$rootfs/bin/bash")) {
            appendLine("No Debian rootfs at $rootfs.")
            return
        }
        val terminalEnv = env() +
            mapOf("COLUMNS" to "100", "LINES" to "40", "TERM" to "xterm-256color")
        val shell = if (login) "bash -l" else "bash -i"
        val argv = if (Root.exists("$rootfs/usr/bin/script")) {
            listOf("/usr/bin/script", "-q", "-f", "-c", shell, "/dev/null")
        } else {
            listOf("/bin/bash", if (login) "-l" else "-i")
        }
        val started = try {
            chroot.openTerminal(argv, terminalEnv, workdir)
        } catch (e: Exception) {
            appendLine("Cannot start the shell: ${e.message}")
            null
        }
        if (started == null) {
            appendLine("Root is required. Grant it in Magisk/KernelSU/APatch and try again.")
            return
        }
        process = started
        _running.value = true
        appendLine("— new session —")
        reader = Thread({ readLoop(started) }, "avps-terminal").apply {
            isDaemon = true
            start()
        }
    }

    private fun readLoop(p: Process) {
        val buffer = ByteArray(8192)
        try {
            p.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    append(String(buffer, 0, read, Charsets.UTF_8))
                }
            }
        } catch (_: Exception) {
        }
        val code = runCatching { p.waitFor() }.getOrDefault(-1)
        append("\n[shell exited: $code]\n")
        _running.value = false
        synchronized(lock) {
            if (process === p) process = null
        }
    }

    private fun appendLine(text: String) = append("$text\n")

    /**
     * Applies raw PTY output to the line buffer.
     *
     * `\r` rewrites the current line (progress output), `\b` deletes the last character, and
     * `\n` starts a new line. ANSI escape sequences stay in the buffer for the view to parse.
     */
    private fun append(chunk: String) {
        if (chunk.isEmpty()) return
        val text = chunk.replace("\r\n", "\n")
        _lines.update { old ->
            val out = ArrayList<String>(old.size + 8)
            if (old.isEmpty()) out.add("") else out.addAll(old)
            val current = StringBuilder(out.last())
            for (ch in text) {
                when (ch) {
                    '\n' -> {
                        out[out.lastIndex] = current.toString()
                        out.add("")
                        current.setLength(0)
                    }
                    '\r' -> current.setLength(0)
                    '\b' -> if (current.isNotEmpty()) current.setLength(current.length - 1)
                    else -> current.append(ch)
                }
            }
            out[out.lastIndex] = current.toString()
            if (out.size > MAX_LINES) out.subList(0, out.size - MAX_LINES).clear()
            out
        }
    }

    /** Sends one or more lines to the shell. Newlines are converted to carriage returns. */
    fun sendLine(line: String) {
        val text = line.replace("\r\n", "\n").replace('\r', '\n')
        if (text.isEmpty()) {
            write("\r")
            return
        }
        write(text.replace("\n", "\r") + "\r")
    }

    fun sendRaw(data: String) = write(data)

    fun clear() {
        _lines.value = listOf("")
    }

    /** Whole transcript without escape sequences, for the copy action. */
    fun transcript(): String =
        _lines.value.joinToString("\n") { stripAnsi(it) }.trimEnd()

    private fun write(data: String) {
        val p = process ?: return
        try {
            p.outputStream.write(data.toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
        } catch (_: Exception) {
        }
    }

    fun close() {
        synchronized(lock) {
            process?.let { p -> Proc.killTree(p) }
            process = null
            _running.value = false
        }
    }

    companion object {
        private const val MAX_LINES = 2000

        private val ANSI = Regex(
            "\u001B\\][^\u0007]*(?:\u0007|\u001B\\\\)" +
                "|\u001B\\[[0-9;?]*[ -/]*[@-~]" +
                "|\u001B[()][A-Za-z0-9]" +
                "|\u001B[=>]",
        )

        fun stripAnsi(text: String): String = ANSI.replace(text, "")
    }
}
