package ru.uvw.dshnc.logic

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure MCP shape conversion for the byecensor bridge: canonical digest, dsh-nodes API schema,
 * method names and SSE notification recognition. Kept free of Android/OkHttp so the rules are
 * testable on the JVM.
 */
object McpTools {
    const val API_NAME = "byecensor"
    const val PROTOCOL = "2024-11-05"
    const val UNAVAILABLE = "Управление временно недоступно, возможно приложение не запущено."

    /** Canonical form for the digest: names/descriptions/input schemas, sorted by tool name. */
    fun canonical(list: JSONArray): String {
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

    /** dsh-nodes API schema from the cached MCP tools, or null when nothing is known yet. */
    fun schema(apiName: String, contract: String?, tools: JSONArray?): JSONObject? {
        val version = contract ?: return null
        val list = tools ?: return null
        val methods = JSONArray()
        for (i in 0 until list.length()) {
            val tool = list.optJSONObject(i) ?: continue
            val name = tool.optString("name")
            if (name.isEmpty() || name in RESERVED) continue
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
            .put("name", apiName)
            .put("version", version)
            .put("methods", methods)
    }

    fun schema(contract: String?, tools: JSONArray?): JSONObject? =
        schema(API_NAME, contract, tools)

    fun names(tools: JSONArray?): Set<String> {
        if (tools == null) return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until tools.length()) {
            val name = tools.optJSONObject(i)?.optString("name").orEmpty()
            if (name.isNotEmpty()) out += name
        }
        return out
    }

    fun handles(method: String, tools: JSONArray?): Boolean =
        method !in RESERVED && method in names(tools)

    fun initializeParams(clientVersion: String): JSONObject = JSONObject()
        .put("protocolVersion", PROTOCOL)
        .put("capabilities", JSONObject())
        .put("clientInfo", JSONObject().put("name", "dshnc").put("version", clientVersion))

    fun isToolsChanged(line: String): Boolean =
        line.contains("notifications/tools/list_changed")

    /** Built-in dshnc methods that a dynamic MCP tool must never shadow. */
    private val RESERVED = setOf(
        "roots", "list", "stat", "read", "write", "edit", "mkdir", "copyToDevice", "copyFromDevice",
        "sha256", "readChunk", "exec", "pipeFromDevice", "pipeToDevice", "ask", "post", "id", "ping",
        "debug_info", "alarm_next", "alarm_set", "alarm_dismiss", "device_status", "device_info",
        "device_health", "camera_snap", "photos_latest", "apps", "intent_query", "intent_start",
        "intent_open", "intent_broadcast", "intent_service", "intent_edit", "components", "vpn",
        "vpn_bind", "apk_install", "caps", "say", "stop", "chat", "activity", "answer", "play",
        "record", "chdir", "cwd", "version",
    )
}
