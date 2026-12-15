package dev.zaher.hub.acp

import dev.zaher.hub.domain.AcpConfigOption
import dev.zaher.hub.domain.AgentLaunchSpec
import dev.zaher.hub.domain.ConfigOptionChoice
import dev.zaher.hub.domain.HubRuntimeUtil
import dev.zaher.hub.domain.PermissionOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Reader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class AcpInitializeResult(
    val protocolVersion: Int,
    val supportsMcpServers: Boolean,
)

data class AcpSessionInfo(
    val sessionId: String,
    val configOptions: List<AcpConfigOption>,
    val legacyModels: List<ConfigOptionChoice>,
)

data class AcpPromptResult(
    val stopReason: String,
    val assistantText: String,
)

data class AcpPermissionPrompt(
    val requestId: String,
    val title: String,
    val kind: String?,
    val rawParams: JsonObject,
    val options: List<PermissionOption>,
)

/**
 * Lightweight ACP JSON-RPC 2.0 over NDJSON stdio client using PhpStorm's bundled kotlinx.serialization.json.
 * shortcut: supports stdio ACP transport only, swap behind an interface if HTTP/WebSocket ACP agents are needed.
 */
class AcpStdioClient(
    private val process: Process,
    private val onTextChunk: (String) -> Unit = {},
    private val onStatusLine: (String) -> Unit = {},
    private val onPermissionRequest: (AcpPermissionPrompt) -> String? = { null },
) : Closeable {
    private val writer = BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))
    private val writeLock = Any()
    private val promptLock = Any()
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<String, CompletableFuture<JsonObject>>()
    private val closed = AtomicBoolean(false)
    private val readerFinished = AtomicBoolean(false)
    private val currentTurnText = StringBuilder()
    private val textLock = Any()
    @Volatile
    private var activePromptSessionId: String? = null
    private val stderrBuffer = StringBuilder()

    // Use MAX_CALLBACK_THREADS core threads with core timeout so up to 4 callbacks run concurrently before queueing.
    // With corePoolSize = 0 and a bounded queue, ThreadPoolExecutor runs only 1 thread until the queue fills.
    private val callbackExecutor: ExecutorService = ThreadPoolExecutor(
        MAX_CALLBACK_THREADS,
        MAX_CALLBACK_THREADS,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_CALLBACK_QUEUE),
    ) { r ->
        Thread(r, "hub-acp-callback").apply { isDaemon = true }
    }.apply {
        allowCoreThreadTimeOut(true)
    }

    private val readerThread = Thread(::readLoop, "hub-acp-stdout").apply {
        isDaemon = true
        start()
    }

    private val stderrThread = Thread(::readStderr, "hub-acp-stderr").apply {
        isDaemon = true
        start()
    }

    fun initialize(timeoutSeconds: Long = 30): AcpInitializeResult {
        val params = buildJsonObject {
            put("protocolVersion", 1)
            put("clientInfo", buildJsonObject {
                put("name", "phpstorm-hub")
                put("version", "0.1.5")
            })
            put("clientCapabilities", buildJsonObject {})
        }
        val result = sendRequest("initialize", params, timeoutSeconds)
        val proto = (result["protocolVersion"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1
        val mcpCap = (result["agentCapabilities"] as? JsonObject)?.get("mcpCapabilities")
        val supportsMcp = mcpCap is JsonObject && mcpCap.values.any { (it as? JsonPrimitive)?.content == "true" }
        return AcpInitializeResult(proto, supportsMcp)
    }

    fun newSession(cwd: Path, timeoutSeconds: Long = 30): AcpSessionInfo {
        val params = buildJsonObject {
            put("cwd", cwd.toAbsolutePath().normalize().toString())
            put("mcpServers", buildJsonArray {})
        }
        val result = sendRequest("session/new", params, timeoutSeconds)
        val sessionId = result.str("sessionId")
            ?: throw IllegalStateException("ACP session/new did not return sessionId: $result")
        return AcpSessionInfo(
            sessionId = sessionId,
            configOptions = parseConfigOptions(result["configOptions"]),
            legacyModels = parseLegacyModels(result["models"]),
        )
    }

    fun setConfigOption(
        sessionId: String,
        configId: String,
        value: String,
        timeoutSeconds: Long = 20,
    ): List<AcpConfigOption> {
        val params = buildJsonObject {
            put("sessionId", sessionId)
            put("configId", configId)
            put("value", value)
        }
        val result = sendRequest("session/set_config_option", params, timeoutSeconds)
        return parseConfigOptions(result["configOptions"])
    }

    fun setLegacyModel(sessionId: String, modelId: String, timeoutSeconds: Long = 20) {
        val params = buildJsonObject {
            put("sessionId", sessionId)
            put("modelId", modelId)
        }
        sendRequest("session/set_model", params, timeoutSeconds)
    }

    fun prompt(sessionId: String, text: String, timeoutSeconds: Long = 1800): AcpPromptResult =
        synchronized(promptLock) {
            synchronized(textLock) {
                currentTurnText.setLength(0)
                activePromptSessionId = sessionId
            }
            try {
                val params = buildJsonObject {
                    put("sessionId", sessionId)
                    put("prompt", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", text)
                        })
                    })
                }
                val result = sendRequest("session/prompt", params, timeoutSeconds)
                val stopReason = result.str("stopReason") ?: "end_turn"
                val collected = synchronized(textLock) { currentTurnText.toString().trim() }
                AcpPromptResult(stopReason = stopReason, assistantText = collected)
            } finally {
                synchronized(textLock) {
                    activePromptSessionId = null
                }
            }
        }

    fun cancel(sessionId: String) {
        val msg = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "session/cancel")
            put("params", buildJsonObject {
                put("sessionId", sessionId)
            })
        }
        runCatching { writeJsonLine(msg) }
    }

    fun isAlive(): Boolean = !closed.get() && !readerFinished.get() && process.isAlive

    fun stderrSnapshot(): String = synchronized(stderrBuffer) { stderrBuffer.toString() }

    private fun sendRequest(method: String, params: JsonObject, timeoutSeconds: Long): JsonObject {
        if (closed.get() || readerFinished.get()) throw IllegalStateException("ACP client is closed")
        val id = nextId.getAndIncrement()
        val idKey = id.toString()
        val future = CompletableFuture<JsonObject>()
        pending[idKey] = future
        if (closed.get() || readerFinished.get()) {
            pending.remove(idKey, future)
            throw IllegalStateException("ACP client is closed")
        }

        val envelope = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        try {
            writeJsonLine(envelope)
            return future.get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (e: Exception) {
            pending.remove(idKey, future)
            val errTail = stderrSnapshot().takeLast(600)
            val suffix = if (errTail.isNotBlank()) " (stderr: $errTail)" else ""
            throw RuntimeException("ACP request '$method' failed: ${e.message}$suffix", e)
        }
    }

    private fun writeJsonLine(obj: JsonObject) {
        synchronized(writeLock) {
            writer.write(obj.toString())
            writer.newLine()
            writer.flush()
        }
    }

    private fun readLoop() {
        try {
            InputStreamReader(process.inputStream, StandardCharsets.UTF_8).use { rawReader ->
                val lineReader = BoundedLineReader(rawReader, MAX_JSON_LINE_CHARS)
                while (!closed.get()) {
                    val line = lineReader.readLine()
                    if (line === EOF_SENTINEL) break
                    if (line == null) continue
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed[0] != '{') continue
                    val obj = runCatching { JSON.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: continue
                    handleIncoming(obj)
                }
            }
        } catch (_: Exception) {
            // Stream closed during shutdown
        } finally {
            readerFinished.set(true)
            failAllPending("ACP process exited before responding (stderr: ${stderrSnapshot().takeLast(400)})")
            callbackExecutor.shutdown()
        }
    }

    internal class BoundedLineReader(
        private val reader: Reader,
        private val maxChars: Int,
        bufSize: Int = 8_192,
    ) {
        private val buf = CharArray(bufSize.coerceAtLeast(16))
        private var pos = 0
        private var limit = 0
        private val sb = StringBuilder()

        fun readLine(): String? {
            sb.setLength(0)
            var oversized = false
            var sawAny = false
            while (true) {
                if (pos >= limit) {
                    val n = reader.read(buf, 0, buf.size)
                    if (n < 0) {
                        if (!sawAny) return EOF_SENTINEL
                        return if (oversized) null else sb.toString()
                    }
                    if (n == 0) continue
                    pos = 0
                    limit = n
                }
                sawAny = true
                var i = pos
                var foundNewline = false
                var segmentStart = pos
                while (i < limit) {
                    val c = buf[i]
                    if (c == '\n' || c == '\r') {
                        if (!oversized && i > segmentStart) {
                            appendBounded(segmentStart, i) { oversized = true }
                        }
                        if (c == '\n') {
                            pos = i + 1
                            foundNewline = true
                            break
                        }
                        segmentStart = i + 1
                    }
                    i++
                }
                if (foundNewline) {
                    return if (oversized) null else sb.toString()
                }
                if (!oversized && limit > segmentStart) {
                    appendBounded(segmentStart, limit) { oversized = true }
                }
                pos = limit
            }
        }

        private inline fun appendBounded(start: Int, end: Int, onOverflow: () -> Unit) {
            val len = end - start
            if (sb.length + len <= maxChars) {
                sb.append(buf, start, len)
            } else {
                sb.setLength(0)
                onOverflow()
            }
        }
    }

    private fun readStderr() {
        try {
            InputStreamReader(process.errorStream, StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(4096)
                while (!closed.get()) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    synchronized(stderrBuffer) {
                        stderrBuffer.append(buf, 0, n)
                        if (stderrBuffer.length > MAX_STDERR_CHARS) {
                            stderrBuffer.delete(0, stderrBuffer.length - MAX_STDERR_CHARS)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Ignore shutdown stream close
        }
    }

    private fun handleIncoming(msg: JsonObject) {
        val method = msg.str("method")
        val idEl = msg["id"]?.takeUnless { it is JsonNull }

        if (method == null && idEl != null) {
            val idKey = (idEl as? JsonPrimitive)?.content ?: return
            val future = pending.remove(idKey) ?: return
            val errorObj = msg["error"] as? JsonObject
            if (errorObj != null) {
                val errMsg = errorObj.str("message") ?: errorObj.toString()
                future.completeExceptionally(IllegalStateException(errMsg))
            } else {
                val res = msg["result"] as? JsonObject ?: JsonObject(emptyMap())
                future.complete(res)
            }
            return
        }

        if (method != null && idEl == null) {
            handleNotification(method, msg["params"] as? JsonObject ?: JsonObject(emptyMap()))
            return
        }

        if (method != null && idEl != null) {
            val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
            if (!closed.get() && !callbackExecutor.isShutdown) {
                try {
                    callbackExecutor.submit {
                        handleAgentRequest(idEl, method, params)
                    }
                } catch (_: RejectedExecutionException) {
                    sendAgentError(idEl, -32000, "Too many concurrent agent requests")
                }
            }
        }
    }

    private fun handleNotification(method: String, params: JsonObject) {
        if (method != "session/update") return
        val notifSessionId = params.str("sessionId")
        val update = params["update"] as? JsonObject ?: params
        val kind = update.str("sessionUpdate") ?: update.str("type") ?: return

        when (kind) {
            "agent_message_chunk" -> {
                val expectedSession = activePromptSessionId
                if (expectedSession != null && notifSessionId != null && notifSessionId != expectedSession) {
                    return
                }
                val text = extractContentText(update["content"]) ?: update.str("text") ?: return
                if (text.isEmpty()) return
                synchronized(textLock) {
                    val active = activePromptSessionId
                    if (active == null || notifSessionId == null || notifSessionId == active) {
                        val remaining = MAX_TURN_TEXT_CHARS - currentTurnText.length
                        if (remaining > 0) {
                            currentTurnText.append(if (text.length <= remaining) text else text.substring(0, remaining))
                        }
                    }
                }
                onTextChunk(text)
            }

            "tool_call", "tool_call_update" -> {
                val title = update.str("title") ?: update.str("toolCallId") ?: "tool"
                val status = update.str("status")
                onStatusLine(if (status != null) "[$status] $title" else title)
            }
        }
    }

    private fun handleAgentRequest(idEl: JsonElement, method: String, params: JsonObject) {
        if (closed.get()) return
        if (method == "session/request_permission") {
            val toolCall = params["toolCall"] as? JsonObject
            val title = toolCall?.str("title") ?: params.str("title") ?: "Permission requested"
            val kind = toolCall?.str("kind") ?: params.str("kind")
            val options = parsePermissionOptions(params["options"])
            val chosen = runCatching {
                onPermissionRequest(
                    AcpPermissionPrompt(
                        // Generate a plugin-owned approval token so duplicate agent JSON-RPC IDs cannot collide in UI approval checks.
                        requestId = "perm-${UUID.randomUUID()}",
                        title = title,
                        kind = kind,
                        rawParams = params,
                        options = options,
                    ),
                )
            }.getOrNull()

            if (closed.get()) return
            val response = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", idEl)
                put("result", buildJsonObject {
                    put("outcome", buildJsonObject {
                        if (chosen != null) {
                            put("outcome", "selected")
                            put("optionId", chosen)
                        } else {
                            put("outcome", "cancelled")
                        }
                    })
                })
            }
            runCatching { writeJsonLine(response) }
            return
        }

        sendAgentError(idEl, -32601, "Method not supported by phpstorm-hub: $method")
    }

    private fun sendAgentError(idEl: JsonElement, code: Int, message: String) {
        val errorResponse = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", idEl)
            put("error", buildJsonObject {
                put("code", code)
                put("message", message)
            })
        }
        runCatching { writeJsonLine(errorResponse) }
    }

    private fun failAllPending(reason: String) {
        if (pending.isEmpty()) return
        val err = IllegalStateException(reason)
        for ((key, future) in pending) {
            if (pending.remove(key, future)) {
                future.completeExceptionally(err)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        failAllPending("ACP client closed")
        runCatching { writer.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        terminateProcessTree(process)
        callbackExecutor.shutdownNow()
        readerThread.interrupt()
        stderrThread.interrupt()
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }
        internal val EOF_SENTINEL = String()
        private const val MAX_CALLBACK_THREADS = 4
        private const val MAX_CALLBACK_QUEUE = 32
        private const val MAX_JSON_LINE_CHARS = 2 * 1024 * 1024
        private const val MAX_TURN_TEXT_CHARS = 500_000
        private const val MAX_STDERR_CHARS = 16_000

        fun spawn(
            launchSpec: AgentLaunchSpec,
            cwd: Path,
            extraEnv: Map<String, String> = emptyMap(),
            onTextChunk: (String) -> Unit = {},
            onStatusLine: (String) -> Unit = {},
            onPermissionRequest: (AcpPermissionPrompt) -> String? = { null },
        ): AcpStdioClient {
            val pb = ProcessBuilder(launchSpec.commandLine())
                .directory(cwd.toFile())
            val env = pb.environment()
            env.putAll(HubRuntimeUtil.loginEnvironment())
            env.putAll(launchSpec.env)
            env.putAll(extraEnv)
            if (launchSpec is AgentLaunchSpec.ManagedNodeBin) {
                val nodeDir = launchSpec.nodeExecutable.parent?.toAbsolutePath()?.normalize()?.toString()
                if (!nodeDir.isNullOrBlank()) {
                    val pathKey = env.keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
                    val existingPath = env[pathKey].orEmpty()
                    env[pathKey] = if (existingPath.isBlank()) nodeDir else "$nodeDir${File.pathSeparator}$existingPath"
                }
            }
            val proc = pb.start()
            return AcpStdioClient(
                process = proc,
                onTextChunk = onTextChunk,
                onStatusLine = onStatusLine,
                onPermissionRequest = onPermissionRequest,
            )
        }

        fun terminateProcessTree(process: Process) {
            HubRuntimeUtil.terminateProcessTree(process)
        }

        internal fun extractContentText(content: JsonElement?): String? = when (content) {
            is JsonObject -> content.str("text")
            is JsonPrimitive -> content.takeIf { it.isString }?.content
            is JsonArray -> {
                val sb = StringBuilder()
                for (item in content) {
                    when (item) {
                        is JsonObject -> item.str("text")?.let { sb.append(it) }
                        is JsonPrimitive -> if (item.isString) sb.append(item.content)
                        else -> {}
                    }
                }
                sb.toString().takeIf { it.isNotEmpty() }
            }
            else -> null
        }

        internal fun parseConfigOptions(element: JsonElement?): List<AcpConfigOption> {
            val arr = element as? JsonArray ?: return emptyList()
            val result = mutableListOf<AcpConfigOption>()
            for (item in arr) {
                val obj = item as? JsonObject ?: continue
                val id = obj.str("id") ?: continue
                val name = obj.str("name") ?: id
                val category = obj.str("category")
                val currentValue = obj.str("currentValue")
                val choices = parseOptionChoices(obj["options"])
                result.add(AcpConfigOption(id, name, category, currentValue, choices))
            }
            return result
        }

        private fun parseOptionChoices(element: JsonElement?): List<ConfigOptionChoice> {
            val arr = element as? JsonArray ?: return emptyList()
            val choices = mutableListOf<ConfigOptionChoice>()
            for (item in arr) {
                val obj = item as? JsonObject ?: continue
                val nested = obj["options"] as? JsonArray
                if (nested != null) {
                    choices.addAll(parseOptionChoices(nested))
                } else {
                    val value = obj.str("value") ?: continue
                    val name = obj.str("name") ?: value
                    choices.add(ConfigOptionChoice(value, name, obj.str("description")))
                }
            }
            return choices
        }

        internal fun parseLegacyModels(element: JsonElement?): List<ConfigOptionChoice> {
            val obj = element as? JsonObject ?: return emptyList()
            val arr = obj["availableModels"] as? JsonArray ?: return emptyList()
            return arr.mapNotNull { item ->
                val m = item as? JsonObject ?: return@mapNotNull null
                val id = m.str("modelId") ?: m.str("id") ?: return@mapNotNull null
                val name = m.str("name") ?: id
                ConfigOptionChoice(id, name, m.str("description"))
            }
        }

        private fun parsePermissionOptions(element: JsonElement?): List<PermissionOption> {
            val arr = element as? JsonArray ?: return emptyList()
            return arr.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val id = obj.str("optionId") ?: return@mapNotNull null
                val name = obj.str("name") ?: id
                PermissionOption(id, name, obj.str("kind"))
            }
        }
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
