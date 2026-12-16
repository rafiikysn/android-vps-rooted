package com.karuhundeveloper.androidvps.core

import com.karuhundeveloper.androidvps.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Minimal Model Context Protocol server over HTTP.
 *
 * The transport is the Streamable HTTP shape used by current MCP clients: JSON-RPC requests
 * are POSTed to `/mcp` and answered with a JSON body. Server-initiated SSE is not offered, so
 * GET returns 405. Every request needs `Authorization: Bearer <token>`.
 *
 * The server is deliberately stateless and binds to loopback unless the user opts into LAN
 * access. It is meant for a local AI client on the same phone, laptop, or home network.
 */
class McpServer(private val controller: ServerController) {

    private val _running = MutableStateFlow(false)
    private val _endpoint = MutableStateFlow<String?>(null)
    private val _error = MutableStateFlow<String?>(null)

    val running: StateFlow<Boolean> = _running.asStateFlow()
    val endpoint: StateFlow<String?> = _endpoint.asStateFlow()
    val error: StateFlow<String?> = _error.asStateFlow()

    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool = Executors.newCachedThreadPool()

    @Synchronized
    fun start(port: Int, allowLan: Boolean): String? {
        stop()
        return try {
            val address = InetAddress.getByName(if (allowLan) "0.0.0.0" else "127.0.0.1")
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(address, port), 32)
            }
            server = socket
            pool = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "avps-mcp").apply { isDaemon = true }
            }
            acceptThread = Thread({
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.execute { handle(client) }
                }
            }, "avps-mcp-accept").apply {
                isDaemon = true
                start()
            }
            val host = if (allowLan) controller.state.value.localIp ?: "0.0.0.0" else "127.0.0.1"
            _running.value = true
            _endpoint.value = "http://$host:$port/mcp"
            _error.value = null
            null
        } catch (e: Exception) {
            _running.value = false
            _endpoint.value = null
            _error.value = e.message ?: "Could not start MCP"
            e.message ?: "Could not start MCP"
        }
    }

    @Synchronized
    fun stop() {
        runCatching { server?.close() }
        server = null
        acceptThread = null
        runCatching { pool.shutdownNow() }
        _running.value = false
        _endpoint.value = null
    }

    // ---------------------------------------------------------------------------------------
    // HTTP

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            try {
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return respond(output, 400, errorBody(-32600, "Bad request"))
                val method = parts[0].uppercase()
                val path = parts[1].substringBefore('?')

                val headers = buildMap {
                    while (true) {
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            put(line.substring(0, colon).trim().lowercase(), line.substring(colon + 1).trim())
                        }
                    }
                }

                if (path != "/mcp" && path != "/") {
                    return respond(output, 404, errorBody(-32601, "Use POST /mcp"))
                }
                if (method == "OPTIONS") {
                    return respond(output, 204, "")
                }
                if (method == "GET") {
                    return respond(output, 405, errorBody(-32601, "This server does not offer an SSE stream. POST JSON-RPC to /mcp."))
                }
                if (method == "DELETE") {
                    return respond(output, 200, "")
                }
                if (method != "POST") {
                    return respond(output, 405, errorBody(-32600, "Method not allowed"))
                }

                val token = controller.mcpToken()
                val provided = headers["authorization"].orEmpty()
                    .removePrefix("Bearer ").removePrefix("bearer ").trim()
                if (token.isBlank() || !constantTimeEquals(token, provided)) {
                    return respond(
                        output,
                        401,
                        errorBody(-32001, "Missing or invalid bearer token"),
                        mapOf("WWW-Authenticate" to "Bearer"),
                    )
                }

                val length = headers["content-length"]?.toIntOrNull() ?: 0
                if (length < 0 || length > 1_048_576) {
                    return respond(output, 413, errorBody(-32600, "Request body is too large"))
                }
                val body = readBody(input, length)
                val request = runCatching { JSONObject(body) }.getOrNull()
                    ?: return respond(output, 400, errorBody(-32700, "Invalid JSON"))

                if (!request.has("id") || request.isNull("id")) {
                    handleNotification(request)
                    return respond(output, 202, "")
                }

                val response = dispatch(request)
                respond(output, 200, response.toString())
            } catch (e: Exception) {
                runCatching { respond(output, 500, errorBody(-32603, e.message ?: "Internal error")) }
            }
        }
    }

    private fun readLine(input: InputStream, limit: Int = 8192): String? {
        val builder = StringBuilder()
        while (true) {
            val next = input.read()
            if (next == -1) return if (builder.isEmpty()) null else builder.toString()
            if (next == '\n'.code) {
                if (builder.endsWith("\r")) builder.setLength(builder.length - 1)
                return builder.toString()
            }
            if (builder.length >= limit) return null
            builder.append(next.toChar())
        }
    }

    private fun readBody(input: InputStream, length: Int): String {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(bytes, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return String(bytes, 0, offset, Charsets.UTF_8)
    }

    private fun respond(
        output: OutputStream,
        status: Int,
        body: String,
        extra: Map<String, String> = emptyMap(),
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            else -> "Internal Server Error"
        }
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, MCP-Protocol-Version, Mcp-Session-Id\r\n")
            append("Access-Control-Allow-Methods: POST, GET, DELETE, OPTIONS\r\n")
            append("Access-Control-Expose-Headers: Mcp-Session-Id\r\n")
            for ((key, value) in extra) append("$key: $value\r\n")
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) output.write(bytes)
        output.flush()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun errorBody(code: Int, message: String): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    // ---------------------------------------------------------------------------------------
    // JSON-RPC

    private fun dispatch(request: JSONObject): JSONObject {
        val id = request.opt("id")
        val method = request.optString("method")
        return try {
            val result = when (method) {
                "initialize" -> initialize(request.optJSONObject("params") ?: JSONObject())
                "ping" -> JSONObject()
                "tools/list" -> toolsList()
                "tools/call" -> toolsCall(request.optJSONObject("params") ?: JSONObject())
                else -> throw RpcError(-32601, "Unknown method: $method")
            }
            JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL).put("result", result)
        } catch (e: RpcError) {
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id ?: JSONObject.NULL)
                .put("error", JSONObject().put("code", e.code).put("message", e.message))
        }
    }

    private fun handleNotification(request: JSONObject) {
        // notifications/initialized and notifications/cancelled need no work here.
        when (request.optString("method")) {
            "notifications/initialized" -> Unit
            else -> Unit
        }
    }

    private fun initialize(params: JSONObject): JSONObject {
        val supported = setOf("2025-06-18", "2025-03-26", "2024-11-05")
        val requested = params.optString("protocolVersion")
        val version = if (requested in supported) requested else "2025-06-18"
        return JSONObject()
            .put("protocolVersion", version)
            .put(
                "capabilities",
                JSONObject().put("tools", JSONObject().put("listChanged", false)),
            )
            .put(
                "serverInfo",
                JSONObject()
                    .put("name", "androidvps")
                    .put("version", BuildConfig.VERSION_NAME),
            )
            .put(
                "instructions",
                "AndroidVPS controls a Debian userland and its web stack on an Android phone. " +
                    "Use list_projects, list_services, and get_server_status to inspect state. " +
                    "Start/stop tools change live services; shell access is opt-in.",
            )
    }

    // ---------------------------------------------------------------------------------------
    // Tools

    private fun toolsList(): JSONObject {
        val tools = JSONArray()
            .put(
                tool(
                    "get_server_status",
                    "Summary of the AndroidVPS host: Debian phase, server state, services, projects, and schedules.",
                    noArgs(),
                ),
            )
            .put(tool("list_services", "List supervised services with their status and ports.", noArgs()))
            .put(
                tool(
                    "start_service",
                    "Start one supervised service by id (for example nginx, php, mariadb, cron).",
                    objectSchema(Field("id", "Service id from list_services.")),
                ),
            )
            .put(
                tool(
                    "stop_service",
                    "Stop one supervised service by id.",
                    objectSchema(Field("id", "Service id from list_services.")),
                ),
            )
            .put(tool("list_projects", "List projects with runtime, version, mode, port, storage, and status.", noArgs()))
            .put(
                tool(
                    "start_project",
                    "Start a project. Accepts its id, slug, or display name.",
                    objectSchema(Field("project", "Project id, slug, or name.")),
                ),
            )
            .put(
                tool(
                    "stop_project",
                    "Stop a project. Accepts its id, slug, or display name.",
                    objectSchema(Field("project", "Project id, slug, or name.")),
                ),
            )
            .put(
                tool(
                    "restart_project",
                    "Restart a project. Accepts its id, slug, or display name.",
                    objectSchema(Field("project", "Project id, slug, or name.")),
                ),
            )
            .put(
                tool(
                    "project_logs",
                    "Recent log lines for a project (up to 80 lines).",
                    objectSchema(Field("project", "Project id, slug, or name.")),
                ),
            )
            .put(
                tool(
                    "start_server",
                    "Start the AndroidVPS server and every enabled service.",
                    noArgs(),
                ),
            )
            .put(tool("stop_server", "Stop the AndroidVPS server and all supervised services.", noArgs()))
            .put(tool("list_schedules", "List cron-backed scheduled jobs.", noArgs()))
            .put(
                tool(
                    "run_schedule",
                    "Run a scheduled job now and return its result.",
                    objectSchema(Field("job", "Job id or name.")),
                ),
            )
            .put(
                tool(
                    "schedule_logs",
                    "Recent output from a scheduled job.",
                    objectSchema(Field("job", "Job id or name.")),
                ),
            )
            .put(
                tool(
                    "set_schedule_enabled",
                    "Pause or resume a scheduled job.",
                    objectSchema(
                        Field("job", "Job id or name."),
                        Field("enabled", "true to enable, false to pause.", type = "boolean"),
                    ),
                ),
            )
        if (controller.settings.mcpAllowShell) {
            tools.put(
                tool(
                    "run_command",
                    "Run a shell command as root inside Debian and return its output. " +
                        "Only available while the shell tool is enabled in Settings.",
                    objectSchema(
                        Field("command", "Shell command to run in /root."),
                        Field(
                            "timeout_seconds",
                            "Optional timeout, 1-300 seconds (default 60).",
                            required = false,
                        ),
                    ),
                    annotations = JSONObject()
                        .put("readOnlyHint", false)
                        .put("destructiveHint", true)
                        .put("openWorldHint", true),
                ),
            )
        }
        return JSONObject().put("tools", tools)
    }

    private fun toolsCall(params: JSONObject): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        return try {
            val result = when (name) {
                "get_server_status" -> serverStatus()
                "list_services" -> listServices()
                "start_service" -> serviceAction(args, start = true)
                "stop_service" -> serviceAction(args, start = false)
                "list_projects" -> listProjects()
                "start_project" -> projectAction(args, "start")
                "stop_project" -> projectAction(args, "stop")
                "restart_project" -> projectAction(args, "restart")
                "project_logs" -> projectLogs(args)
                "start_server" -> startServer()
                "stop_server" -> stopServer()
                "list_schedules" -> listSchedules()
                "run_schedule" -> runSchedule(args)
                "schedule_logs" -> scheduleLogs(args)
                "set_schedule_enabled" -> setScheduleEnabled(args)
                "run_command" -> runCommand(args)
                else -> throw RpcError(-32602, "Unknown tool: $name")
            }
            textResult(result, isError = false)
        } catch (e: RpcError) {
            throw e
        } catch (e: Exception) {
            textResult(e.message ?: "Tool failed", isError = true)
        }
    }

    private fun textResult(text: String, isError: Boolean): JSONObject =
        JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("isError", isError)

    private fun serverStatus(): String {
        val state = controller.state.value
        val json = JSONObject()
            .put("debianInstalled", controller.rootfs.installed)
            .put("stackInstalled", state.stackInstalled)
            .put("serverRunning", state.running)
            .put("phase", state.phase.toString())
            .put("localIp", state.localIp ?: JSONObject.NULL)
            .put("webServer", state.webServer)
            .put("sshEnabled", state.sshEnabled)
            .put("sshPort", state.sshPort)
            .put("projectCount", controller.projects.state.value.size)
            .put("scheduleCount", controller.schedules.jobs.value.size)
            .put("mcp", JSONObject().put("endpoint", _endpoint.value ?: JSONObject.NULL).put("allowLan", controller.settings.mcpAllowLan).put("shellTool", controller.settings.mcpAllowShell))
            .put("services", serviceArray())
        return json.toString(2)
    }

    private fun listServices(): String = serviceArray().toString(2)

    private fun serviceArray(): JSONArray {
        val array = JSONArray()
        for (service in controller.state.value.services) {
            array.put(
                JSONObject()
                    .put("id", service.id)
                    .put("label", service.label)
                    .put("detail", service.detail)
                    .put("status", service.status.name.lowercase())
                    .put("port", service.port ?: JSONObject.NULL)
                    .put("message", service.message ?: JSONObject.NULL),
            )
        }
        return array
    }

    private fun serviceAction(args: JSONObject, start: Boolean): String {
        val id = args.optString("id").trim()
        if (id.isEmpty()) throw RpcError(-32602, "id is required")
        val known = controller.state.value.services.any { it.id == id }
        if (!known) throw RpcError(-32602, "Unknown service: $id")
        if (start) controller.startService(id) else controller.stopService(id)
        return if (start) "Started $id" else "Stopped $id"
    }

    private fun listProjects(): String {
        val services = controller.state.value.services
        val array = JSONArray()
        for (project in controller.projects.state.value) {
            val service = services.firstOrNull { it.id == project.serviceId }
            array.put(
                JSONObject()
                    .put("id", project.id)
                    .put("name", project.name)
                    .put("slug", project.slug)
                    .put("runtime", project.runtime.label)
                    .put("version", project.version)
                    .put("mode", project.mode.label)
                    .put("port", if (project.urlPort != null) project.port else JSONObject.NULL)
                    .put("enabled", project.enabled)
                    .put("status", service?.status?.name?.lowercase() ?: "stopped")
                    .put("url", project.urlPort?.let { "http://${controller.state.value.localIp ?: "127.0.0.1"}:$it" } ?: JSONObject.NULL)
                    .put("path", project.path)
                    .put("hostPath", controller.projects.hostPath(project))
                    .put("storage", project.storage.key),
            )
        }
        return array.toString(2)
    }

    private fun findProject(value: String): Project {
        val needle = value.trim()
        if (needle.isEmpty()) throw RpcError(-32602, "project is required")
        return controller.projects.state.value.firstOrNull {
            it.id == needle || it.slug == needle || it.name.equals(needle, ignoreCase = true)
        } ?: throw RpcError(-32602, "Unknown project: $needle")
    }

    private fun projectAction(args: JSONObject, action: String): String {
        val project = findProject(args.optString("project"))
        when (action) {
            "start" -> controller.projects.start(project.id)
            "stop" -> controller.projects.stop(project.id)
            "restart" -> controller.projects.restart(project.id)
        }
        return "${action.replaceFirstChar { it.uppercase() }} ${project.name}"
    }

    private fun projectLogs(args: JSONObject): String {
        val project = findProject(args.optString("project"))
        val lines = controller.projects.readLogs(project)
        return if (lines.isEmpty()) "No logs for ${project.name}." else lines.joinToString("\n")
    }

    private fun startServer(): String {
        if (!controller.rootfs.installed) throw RpcError(-32602, "Debian is not installed")
        if (controller.state.value.running) return "Server is already running."
        controller.startAll()
        return "Server starting."
    }

    private fun stopServer(): String {
        if (!controller.state.value.running) return "Server is already stopped."
        controller.stopAll()
        return "Server stopped."
    }

    private fun listSchedules(): String {
        val array = JSONArray()
        for (job in controller.schedules.jobs.value) {
            array.put(
                JSONObject()
                    .put("id", job.id)
                    .put("name", job.name)
                    .put("schedule", job.schedule)
                    .put("command", job.command)
                    .put("workdir", job.workdir)
                    .put("enabled", job.enabled),
            )
        }
        return array.toString(2)
    }

    private fun findSchedule(value: String): ScheduledJob {
        val needle = value.trim()
        if (needle.isEmpty()) throw RpcError(-32602, "job is required")
        return controller.schedules.jobs.value.firstOrNull {
            it.id == needle || it.name.equals(needle, ignoreCase = true)
        } ?: throw RpcError(-32602, "Unknown job: $needle")
    }

    private fun runSchedule(args: JSONObject): String {
        val job = findSchedule(args.optString("job"))
        return runBlocking { controller.schedules.runNow(job.id) }
    }

    private fun scheduleLogs(args: JSONObject): String {
        val job = findSchedule(args.optString("job"))
        val lines = controller.schedules.readLog(job.id, 80)
        return if (lines.isEmpty()) "No output for ${job.name}." else lines.joinToString("\n")
    }

    private fun setScheduleEnabled(args: JSONObject): String {
        val job = findSchedule(args.optString("job"))
        if (!args.has("enabled")) throw RpcError(-32602, "enabled is required")
        val enabled = args.optBoolean("enabled")
        controller.schedules.setEnabled(job.id, enabled)
        return "${job.name} ${if (enabled) "enabled" else "paused"}."
    }

    private fun runCommand(args: JSONObject): String {
        if (!controller.settings.mcpAllowShell) {
            throw RpcError(-32602, "The shell tool is disabled in Settings → MCP server.")
        }
        val command = args.optString("command").trim()
        if (command.isEmpty()) throw RpcError(-32602, "command is required")
        val timeout = args.optInt("timeout_seconds", 60).coerceIn(1, 300)
        // Runs in the chroot with its own timeout; output is captured on the host side.
        val (code, text) = controller.chroot.execCapture(
            "timeout $timeout /bin/sh -c ${Root.q(command)}",
        )
        return JSONObject()
            .put("exitCode", code)
            .put("timedOut", code == 124)
            .put("output", text.take(65536))
            .toString(2)
    }

    // ---------------------------------------------------------------------------------------
    // Tool schemas

    private data class Field(
        val name: String,
        val description: String,
        val type: String = "string",
        val required: Boolean = true,
    )

    private fun noArgs(): JSONObject =
        JSONObject().put("type", "object").put("properties", JSONObject())

    private fun objectSchema(vararg fields: Field): JSONObject {
        val props = JSONObject()
        val required = JSONArray()
        for (field in fields) {
            props.put(
                field.name,
                JSONObject().put("type", field.type).put("description", field.description),
            )
            if (field.required) required.put(field.name)
        }
        return JSONObject()
            .put("type", "object")
            .put("properties", props)
            .put("required", required)
            .put("additionalProperties", false)
    }

    private fun tool(
        name: String,
        description: String,
        schema: JSONObject,
        annotations: JSONObject? = null,
    ): JSONObject {
        val json = JSONObject()
            .put("name", name)
            .put("description", description)
            .put("inputSchema", schema)
        if (annotations != null) json.put("annotations", annotations)
        return json
    }

    private class RpcError(val code: Int, message: String) : Exception(message)
}
