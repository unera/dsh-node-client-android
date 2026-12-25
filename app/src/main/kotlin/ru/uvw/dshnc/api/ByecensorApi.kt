package ru.uvw.dshnc.api

import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.uvw.dshnc.BuildConfig
import ru.uvw.dshnc.logic.ByecensorMcp
import ru.uvw.dshnc.store.TokenStore
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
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
        const val ACTION_READY = "ru.uvw.byecensor.MCP_READY"
        const val PERMISSION_READY = "ru.uvw.dshnc.permission.MCP_READY"
        const val UNAVAILABLE = ByecensorMcp.UNAVAILABLE
    }

    private class RpcFailure(message: String, val unavailable: Boolean = false) : Exception(message)

    private val store = TokenStore(context)
    private val media = "application/json; charset=utf-8".toMediaType()
    private val sequence = AtomicInteger(1)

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
    @Volatile private var confirmed = store.mcpConfirmed
    @Volatile private var eventsCall: Call? = null

    private fun parseTools(raw: String?): JSONArray? = try {
        if (raw.isNullOrBlank()) null else JSONArray(raw).takeIf { it.length() > 0 }
    } catch (_: Throwable) {
        null
    }

    fun configured(): Boolean = store.mcpPort > 0 && !store.mcpToken.isNullOrBlank()

    /**
     * Generate a port and token once, store them locally and offer them to byecensor through its
     * ConfigActivity. Until the first successful initialize the offer is repeated with a throttle
     * (a background activity start can be silently refused, or byecensor may not have bound the
     * port); after that it is never sent again unless the store is cleared.
     */
    fun ensureConfigured() {
        val now = System.currentTimeMillis()
        if (!configured()) {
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
            store.mcpConfirmed = false
            store.mcpSentAt = now
            confirmed = false
            sendConfig(port, token)
            return
        }
        if (!confirmed && now - store.mcpSentAt >= 30_000) {
            store.mcpSentAt = now
            sendConfig(store.mcpPort, store.mcpToken.orEmpty())
        }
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

    /** One JSON-RPC request; throws RpcFailure with a diagnostic message on any failure. */
    private fun rpc(method: String, params: JSONObject, id: Int? = sequence.getAndIncrement()): JSONObject {
        if (!configured()) throw RpcFailure(UNAVAILABLE, true)
        val body = JSONObject()
            .put("jsonrpc", "2.0")
            .also { if (id != null) it.put("id", id) }
            .put("method", method)
            .put("params", params)
        val request = Request.Builder()
            .url("http://127.0.0.1:${store.mcpPort}/mcp")
            .header("Authorization", "Bearer ${store.mcpToken.orEmpty()}")
            .post(body.toString().toRequestBody(media))
            .build()
        val response = try {
            http.newCall(request).execute()
        } catch (_: SocketTimeoutException) {
            throw RpcFailure("byecensor не ответил вовремя", false)
        } catch (_: ConnectException) {
            throw RpcFailure(UNAVAILABLE, true)
        } catch (_: IOException) {
            throw RpcFailure(UNAVAILABLE, true)
        }
        response.use {
            val text = it.body?.string().orEmpty()
            if (!it.isSuccessful) {
                if (it.code == 401) throw RpcFailure("byecensor отклонил MCP-токен", false)
                throw RpcFailure("byecensor ответил HTTP ${it.code}", false)
            }
            if (text.isBlank()) return JSONObject()
            return try {
                JSONObject(text)
            } catch (_: Throwable) {
                throw RpcFailure("byecensor вернул не JSON", false)
            }
        }
    }

    /**
     * Fetch initialize + tools/list from byecensor and update the local cache.
     * @returns true when the contract version or the tool list changed (or was discovered first).
     */
    @Synchronized
    fun refresh(): Boolean {
        if (!configured()) return false
        return try {
            val init = rpc("initialize", ByecensorMcp.initializeParams(BuildConfig.VERSION_NAME))
            val initResult = init.optJSONObject("result") ?: return false
            val info = initResult.optJSONObject("serverInfo") ?: return false
            val newContract = info.optString("contract").trim().takeIf { it.isNotBlank() } ?: return false
            // MCP notification after initialize; an old byecensor may answer 404/405, ignore it
            runCatching { rpc("notifications/initialized", JSONObject(), id = null) }
            val listed = rpc("tools/list", JSONObject())
            val newTools = listed.optJSONObject("result")?.optJSONArray("tools") ?: return false
            if (newTools.length() == 0) return false
            val oldContract = contract
            val oldTools = tools
            val changed = oldContract != newContract ||
                (oldTools == null || ByecensorMcp.canonical(oldTools) != ByecensorMcp.canonical(newTools))
            contract = newContract
            tools = newTools
            store.mcpContract = newContract
            store.mcpTools = newTools.toString()
            if (!confirmed) {
                confirmed = true
                store.mcpConfirmed = true
            }
            changed
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun schema(): JSONObject? = ByecensorMcp.schema(contract, tools)

    fun handles(method: String): Boolean = ByecensorMcp.handles(method, tools)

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
     * Open the SSE stream for notifications/tools/list_changed. A new call cancels the previous
     * stream; there is no polling and no reconnect loop: the stream ends when byecensor stops,
     * and MCP_READY or the next announce starts a new one.
     */
    fun watchEvents(onChange: (Boolean) -> Unit) {
        if (!configured()) return
        val port = store.mcpPort
        val token = store.mcpToken.orEmpty()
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
                        if (ByecensorMcp.isToolsChanged(line)) {
                            val changed = refresh()
                            onChange(changed)
                        }
                    }
                }
            } catch (_: Throwable) {
                // byecensor is gone or cancelled: stay silent, the cache stays in place
            } finally {
                if (eventsCall === call) eventsCall = null
            }
        }, "byecensor-mcp-events").apply { isDaemon = true }.start()
    }

    fun stopEvents() {
        eventsCall?.cancel()
        eventsCall = null
    }
}
