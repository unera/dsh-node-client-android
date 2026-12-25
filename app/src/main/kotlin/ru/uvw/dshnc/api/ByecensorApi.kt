package ru.uvw.dshnc.api

import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.uvw.dshnc.store.TokenStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * MCP client for the local byecensor management server.
 *
 * dshnc is the client, byecensor is the source of truth: tools/list is discovered through the
 * local HTTP MCP endpoint, cached on disk, and announced as the node API "byecensor". When
 * byecensor is not running, the cached contract stays announced and every call answers with a
 * short "управление временно недоступно" error instead of hanging or disturbing other APIs.
 */
class ByecensorApi(private val context: Context) {
    companion object {
        const val PACKAGE = "ru.uvw.byecensor"
        const val ACTIVE_PACKAGE = "ru.uvw.dshnc"
        const val API_NAME = "byecensor"
        const val ACTION_READY = "ru.uvw.byecensor.MCP_READY"
        const val UNAVAILABLE = "Управление временно недоступно, возможно приложение не запущено."
    }

    private val store = TokenStore(context)
    private val media = "application/json; charset=utf-8".toMediaType()
    private val sequence = AtomicInteger(1)
    private val watching = AtomicBoolean(false)

    private val http = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build()

    private val eventsHttp = OkHttpClient.Builder()
        .connectTimeout(500, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var tools: JSONArray? = parseTools(store.mcpTools)
    @Volatile private var contract: String? = store.mcpContract

    private fun parseTools(raw: String?): JSONArray? = try {
        if (raw.isNullOrBlank()) null else JSONArray(raw).takeIf { it.length() > 0 }
    } catch (_: Throwable) {
        null
    }

    fun configured(): Boolean = store.mcpPort > 0 && !store.mcpToken.isNullOrBlank()

    /**
     * Generate a port and token once, store them locally and offer them to byecensor through its
     * ConfigActivity. If byecensor is not installed the call is simply skipped; byecensor will
     * announce itself later through MCP_READY when it starts.
     */
    fun ensureConfigured() {
        if (configured()) return
        runCatching { context.packageManager.getPackageInfo(PACKAGE, 0) }.getOrNull() ?: return
        val port = runCatching {
            java.net.ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(java.net.InetSocketAddress("127.0.0.1", 0))
                socket.localPort
            }
        }.getOrNull() ?: return
        if (port !in 1024..65535) return
        val alphabet = "abcdefghijkmnopqrstuvwxyz23456789"
        val random = SecureRandom()
        val token = (1..24).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        store.mcpPort = port
        store.mcpToken = token
        sendConfig(port, token)
    }

    fun sendConfig(port: Int = store.mcpPort, token: String = store.mcpToken.orEmpty()) {
        if (port <= 0 || token.isBlank()) return
        val uri = Uri.Builder()
            .scheme("byecensor")
            .authority("config")
            .appendQueryParameter("mcpPort", port.toString())
            .appendQueryParameter("mcpToken", token)
            .appendQueryParameter("callbackPackage", ACTIVE_PACKAGE)
            .build()
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, uri)
                    .setPackage(PACKAGE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** One JSON-RPC request to POST /mcp; null on any transport/HTTP error. */
    private fun rpc(method: String, params: JSONObject, id: Int = sequence.getAndIncrement()): JSONObject? {
        if (!configured()) return null
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val request = Request.Builder()
            .url("http://127.0.0.1:${store.mcpPort}/mcp")
            .header("Authorization", "Bearer ${store.mcpToken.orEmpty()}")
            .post(body.toString().toRequestBody(media))
            .build()
        return runCatching {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val text = response.body?.string().orEmpty()
                if (text.isBlank()) null else JSONObject(text)
            }
        }.getOrNull()
    }

    /** Canonical form for the digest: names/descriptions/input schemas, sorted by tool name. */
    private fun canonical(list: JSONArray): String {
        val byName = sortedMapOf<String, JSONObject>()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val name = item.optString("name")
            if (name.isNotEmpty()) byName[name] = JSONObject()
                .put("name", name)
                .put("description", item.optString("description"))
                .put("inputSchema", item.optJSONObject("inputSchema") ?: JSONObject())
        }
        val obj = JSONObject()
        for ((name, item) in byName) obj.put(name, item)
        return obj.toString()
    }

    /**
     * Fetch initialize + tools/list from byecensor and update the local cache.
     * @returns true when the contract version or the tool list changed (or was discovered first).
     */
    fun refresh(): Boolean {
        if (!configured()) return false
        val init = rpc("initialize", JSONObject()) ?: return false
        val initResult = init.optJSONObject("result") ?: return false
        val info = initResult.optJSONObject("serverInfo") ?: return false
        val newContract = info.optString("contract").trim().takeIf { it.isNotBlank() } ?: return false
        val listed = rpc("tools/list", JSONObject()) ?: return false
        val newTools = listed.optJSONObject("result")?.optJSONArray("tools") ?: return false
        if (newTools.length() == 0) return false
        val oldContract = contract
        val oldTools = tools
        val changed = oldContract != newContract ||
            (oldTools == null || canonical(oldTools) != canonical(newTools))
        contract = newContract
        tools = newTools
        store.mcpContract = newContract
        store.mcpTools = newTools.toString()
        return changed
    }

    /** dsh-nodes API schema from the cached tool list, or null when nothing is known yet. */
    fun schema(): JSONObject? {
        val version = contract ?: return null
        val list = tools ?: return null
        val methods = JSONArray()
        for (i in 0 until list.length()) {
            val tool = list.optJSONObject(i) ?: continue
            val name = tool.optString("name")
            if (name.isEmpty()) continue
            val input = tool.optJSONObject("inputSchema") ?: JSONObject()
                .put("type", "object").put("properties", JSONObject())
            methods.put(JSONObject()
                .put("method", name)
                .put("description", tool.optString("description"))
                .put("args", input)
                .put("returns", "object"))
        }
        if (methods.length() == 0) return null
        return JSONObject()
            .put("name", API_NAME)
            .put("version", version)
            .put("methods", methods)
    }

    fun handles(method: String): Boolean {
        val list = tools ?: return false
        for (i in 0 until list.length()) {
            if (list.optJSONObject(i)?.optString("name") == method) return true
        }
        return false
    }

    private fun error(message: String, code: String = "error") = JSONObject()
        .put("status", "error").put("code", code).put("message", message)

    private fun ok(payload: JSONObject) = JSONObject().put("status", "ok").put("payload", payload)

    fun call(method: String, args: JSONObject): JSONObject {
        if (!configured()) return error(UNAVAILABLE, "unavailable")
        val response = rpc("tools/call", JSONObject()
            .put("name", method)
            .put("arguments", args))
            ?: return error(UNAVAILABLE, "unavailable")
        val rpcError = response.optJSONObject("error")
        if (rpcError != null) {
            return error(rpcError.optString("message").ifBlank { "byecensor: ошибка вызова" }, "error")
        }
        val result = response.optJSONObject("result")
            ?: return error(UNAVAILABLE, "unavailable")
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
            return error(text.ifBlank { "byecensor: ошибка инструмента" }, "error")
        }
        val structured = result.optJSONObject("structuredContent")
        val payload = structured?.let {
            JSONObject(it.toString()).put("text", text.takeIf { value -> value.isNotBlank() } ?: JSONObject.NULL)
        } ?: JSONObject().put("text", text)
        return ok(payload)
    }

    /**
     * Open the SSE stream for notifications/tools/list_changed. On each notification the cache is
     * refreshed and [onChange] is called with true when the contract/tools changed. There is no
     * polling and no reconnect loop: the stream ends when byecensor stops, and MCP_READY or the
     * next announce starts a new one.
     */
    fun watchEvents(onChange: (Boolean) -> Unit) {
        if (!configured()) return
        if (!watching.compareAndSet(false, true)) return
        val port = store.mcpPort
        val token = store.mcpToken.orEmpty()
        Thread({
            try {
                val request = Request.Builder()
                    .url("http://127.0.0.1:$port/mcp/events")
                    .header("Authorization", "Bearer $token")
                    .get()
                    .build()
                eventsHttp.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use
                    val source = response.body?.source() ?: return@use
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        if (line.contains("notifications/tools/list_changed")) {
                            val changed = refresh()
                            onChange(changed)
                        }
                    }
                }
            } catch (_: Throwable) {
                // byecensor is gone or was never there: stay silent, the cache stays in place
            } finally {
                watching.set(false)
            }
        }, "byecensor-mcp-events").apply { isDaemon = true }.start()
    }
}
