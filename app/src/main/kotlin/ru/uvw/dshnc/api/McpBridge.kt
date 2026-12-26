package ru.uvw.dshnc.api

import android.content.Context
import android.net.Uri
import android.os.Bundle
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.uvw.dshnc.BuildConfig
import ru.uvw.dshnc.logic.McpTools
import ru.uvw.dshnc.logic.McpConnection
import ru.uvw.dshnc.logic.McpConnections
import ru.uvw.dshnc.store.TokenStore
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * MCP clients for the local management servers in `mcp.json`.
 *
 * Each connection is data: name, package, content authority and configure method. The bridge
 * generates a loopback port and token per connection, offers them through ContentResolver.call
 * (the caller's uid is checked by the provider), discovers tools/list and announces the cached
 * tools as the node API named by the connection. The tool cache survives the server being down,
 * so a stopped app gets a short "недоступно" error instead of hanging.
 */
class McpBridge(private val context: Context) {
    companion object {
        const val CALLBACK_PACKAGE = "ru.uvw.dshnc"
        const val UNAVAILABLE = McpTools.UNAVAILABLE
        /** Bumped when the stored shape changes; older state is regenerated via the provider. */
        const val STATE_VERSION = 2
    }

    private class RpcFailure(message: String, val unavailable: Boolean = false) : Exception(message)

    private val store = TokenStore(context)
    private val media = "application/json; charset=utf-8".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build()

    private val eventsHttp = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    val connections: List<McpConnection> = McpConnections.load(context)

    private val clients: List<Client> = connections.map { Client(it) }

    private inner class Client(val target: McpConnection) {
        private val sequence = AtomicInteger(1)

        @Volatile private var port: Int = 0
        @Volatile private var token: String = ""
        @Volatile private var confirmed: Boolean = false
        @Volatile private var sentAt: Long = 0L
        @Volatile private var contract: String? = null
        @Volatile private var tools: JSONArray? = null
        @Volatile private var eventsCall: Call? = null

        init {
            loadState()
        }

        private fun loadState() {
            val raw = store.mcpState(target.name) ?: return
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return
            // Old versions were configured through an activity intent; state without the
            // current version marker is regenerated, so the next configure goes through the
            // binder provider with a fresh port and token.
            if (o.optInt("v", 0) < STATE_VERSION) return
            port = o.optInt("port", 0)
            token = o.optString("token").orEmpty()
            confirmed = o.optBoolean("confirmed", false)
            sentAt = o.optLong("sentAt", 0L)
            contract = o.optString("contract").takeIf { it.isNotBlank() }
            tools = o.optString("tools").takeIf { it.isNotBlank() }?.let { runCatching { JSONArray(it) }.getOrNull() }
        }

        private fun saveState() {
            val o = JSONObject()
                .put("v", STATE_VERSION)
                .put("port", port)
                .put("token", token)
                .put("confirmed", confirmed)
                .put("sentAt", sentAt)
                .put("contract", contract ?: "")
                .put("tools", tools?.toString() ?: "")
            store.setMcpState(target.name, o.toString())
        }

        private fun configured(): Boolean = port > 0 && token.isNotBlank()

        private fun installed(): Boolean =
            runCatching { context.packageManager.getPackageInfo(target.packageName, 0) }.isSuccess

        fun ensureConfigured() {
            val now = System.currentTimeMillis()
            if (!configured()) {
                if (!installed()) return
                val newPort = runCatching {
                    java.net.ServerSocket().use { socket ->
                        socket.reuseAddress = true
                        socket.bind(java.net.InetSocketAddress("127.0.0.1", 0))
                        socket.localPort
                    }
                }.getOrNull() ?: return
                if (newPort !in 1024..65535) return
                val alphabet = "abcdefghijkmnopqrstuvwxyz23456789"
                val random = SecureRandom()
                val newToken = (1..24).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
                port = newPort
                token = newToken
                confirmed = false
                sentAt = now
                saveState()
                sendConfig()
                return
            }
            if (!confirmed && now - sentAt >= 30_000) {
                sentAt = now
                saveState()
                sendConfig()
            }
        }

        /** Hand the port and token to the target through its exported ContentProvider. */
        private fun sendConfig() {
            if (!configured()) return
            val extras = Bundle().apply {
                putString("mcpPort", port.toString())
                putString("mcpToken", token)
                putString("callbackPackage", CALLBACK_PACKAGE)
            }
            val answer = runCatching {
                context.contentResolver.call(
                    Uri.parse("content://${target.authority}"),
                    target.configureMethod,
                    null,
                    extras,
                )
            }.onFailure {
                ru.uvw.dshnc.store.NodeLog.write(context, "mcp ${target.name}: configure ${it.javaClass.simpleName}: ${it.message}")
            }.getOrNull()
            if (answer != null) {
                ru.uvw.dshnc.store.NodeLog.write(
                    context,
                    "mcp ${target.name}: configure ok=${answer.getBoolean("ok")} ${answer.getString("result").orEmpty()}",
                )
            }
        }

        private fun rpc(method: String, params: JSONObject, id: Int? = sequence.getAndIncrement()): JSONObject {
            if (!configured()) throw RpcFailure(UNAVAILABLE, true)
            val body = JSONObject()
                .put("jsonrpc", "2.0")
                .also { if (id != null) it.put("id", id) }
                .put("method", method)
                .put("params", params)
            val request = Request.Builder()
                .url("http://127.0.0.1:$port/mcp")
                .header("Authorization", "Bearer $token")
                .post(body.toString().toRequestBody(media))
                .build()
            val response = try {
                http.newCall(request).execute()
            } catch (_: SocketTimeoutException) {
                throw RpcFailure("${target.title} не ответил вовремя", false)
            } catch (_: ConnectException) {
                throw RpcFailure(UNAVAILABLE, true)
            } catch (_: IOException) {
                throw RpcFailure(UNAVAILABLE, true)
            }
            response.use {
                val text = it.body?.string().orEmpty()
                if (!it.isSuccessful) {
                    if (it.code == 401) throw RpcFailure("${target.title} отклонил MCP-токен", false)
                    throw RpcFailure("${target.title} ответил HTTP ${it.code}", false)
                }
                if (text.isBlank()) return JSONObject()
                return try {
                    JSONObject(text)
                } catch (_: Throwable) {
                    throw RpcFailure("${target.title} вернул не JSON", false)
                }
            }
        }

        @Synchronized
        fun refresh(): Boolean {
            if (!configured()) return false
            return try {
                val init = rpc("initialize", McpTools.initializeParams(BuildConfig.VERSION_NAME))
                val initResult = init.optJSONObject("result") ?: return false
                val info = initResult.optJSONObject("serverInfo") ?: return false
                val newContract = info.optString("contract").trim().takeIf { it.isNotBlank() } ?: return false
                runCatching { rpc("notifications/initialized", JSONObject(), id = null) }
                val listed = rpc("tools/list", JSONObject())
                val newTools = listed.optJSONObject("result")?.optJSONArray("tools") ?: return false
                if (newTools.length() == 0) return false
                val oldContract = contract
                val oldTools = tools
                val changed = oldContract != newContract ||
                    (oldTools == null || McpTools.canonical(oldTools) != McpTools.canonical(newTools))
                contract = newContract
                tools = newTools
                confirmed = true
                saveState()
                changed
            } catch (_: Throwable) {
                false
            }
        }

        @Synchronized
        fun schema(): JSONObject? = McpTools.schema(target.name, contract, tools)

        fun handles(method: String): Boolean = McpTools.handles(method, tools)

        private fun error(message: String, code: String = "error") = JSONObject()
            .put("status", "error").put("code", code).put("message", message)

        private fun ok(payload: JSONObject) = JSONObject().put("status", "ok").put("payload", payload)

        fun call(method: String, args: JSONObject): JSONObject {
            if (!configured()) return error(UNAVAILABLE, "unavailable")
            val response = try {
                rpc("tools/call", JSONObject()
                    .put("name", method)
                    .put("arguments", args))
            } catch (failure: RpcFailure) {
                return error(failure.message ?: UNAVAILABLE, if (failure.unavailable) "unavailable" else "error")
            } catch (_: Throwable) {
                return error(UNAVAILABLE, "unavailable")
            }
            val rpcError = response.optJSONObject("error")
            if (rpcError != null) {
                return error(rpcError.optString("message").ifBlank { "${target.title}: ошибка вызова" }, "error")
            }
            val result = response.optJSONObject("result") ?: return error(UNAVAILABLE, "unavailable")
            val content = result.optJSONArray("content") ?: JSONArray()
            val text = buildString {
                for (i in 0 until content.length()) {
                    val block = content.optJSONObject(i) ?: continue
                    if (block.optString("type") == "text") {
                        if (isNotEmpty()) append('\n')
                        append(block.optString("text"))
                    }
                }
            }
            if (result.optBoolean("isError", false)) {
                return error(text.ifBlank { "${target.title}: ошибка инструмента" }, "error")
            }
            val structured = result.optJSONObject("structuredContent")
            val payload = structured?.let {
                JSONObject(it.toString()).put("text", text.takeIf { value -> value.isNotBlank() } ?: JSONObject.NULL)
            } ?: JSONObject().put("text", text)
            return ok(payload)
        }

        fun watchEvents(onChange: (Boolean) -> Unit) {
            if (!configured()) return
            eventsCall?.cancel()
            val request = Request.Builder()
                .url("http://127.0.0.1:$port/mcp/events")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            val call = eventsHttp.newCall(request)
            eventsCall = call
            Thread({
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) return@use
                        val source = response.body?.source() ?: return@use
                        while (!source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            if (McpTools.isToolsChanged(line)) {
                                val changed = refresh()
                                onChange(changed)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // gone or cancelled: the cache stays in place
                } finally {
                    if (eventsCall === call) eventsCall = null
                }
            }, "${target.name}-mcp-events").apply { isDaemon = true }.start()
        }

        fun stopEvents() {
            eventsCall?.cancel()
            eventsCall = null
        }
    }

    fun ensureConfigured() = clients.forEach { it.ensureConfigured() }

    fun refresh(): Boolean {
        var changed = false
        for (client in clients) if (client.refresh()) changed = true
        return changed
    }

    fun schemas(): List<JSONObject> = clients.mapNotNull { it.schema() }

    fun owner(method: String): McpConnection? = clients.firstOrNull { it.handles(method) }?.target

    fun call(method: String, args: JSONObject): JSONObject {
        val client = clients.firstOrNull { it.handles(method) }
            ?: return JSONObject().put("status", "error").put("code", "unavailable").put("message", UNAVAILABLE)
        return client.call(method, args)
    }

    fun watchEvents(onChange: (Boolean) -> Unit) = clients.forEach { client ->
        client.watchEvents { changed -> if (changed) onChange(true) }
    }

    fun stopEvents() = clients.forEach { it.stopEvents() }
}
