package ru.uvw.dshnc.logic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One local MCP server the node can manage: where to look and how to hand it its port. */
data class McpConnection(
    val name: String,
    val title: String,
    val packageName: String,
    val authority: String,
    val configureMethod: String = "configure",
    val readyAction: String? = null,
    val readyPermission: String? = null,
    val grantKey: String = name,
)

/**
 * The maintained list of MCP connections: `mcp.json` in the app files directory overrides the
 * copy shipped in assets, so a new server is added by editing a file, not by changing code.
 */
object McpConnections {
    const val FILE_NAME = "mcp.json"

    fun parse(text: String): List<McpConnection> {
        val root = JSONObject(text)
        val list = root.optJSONArray("connections") ?: JSONArray()
        val out = ArrayList<McpConnection>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val pkg = o.optString("package").trim()
            val authority = o.optString("authority").trim()
            if (name.isEmpty() || pkg.isEmpty() || authority.isEmpty()) continue
            out += McpConnection(
                name = name,
                title = o.optString("title").trim().ifBlank { name },
                packageName = pkg,
                authority = authority,
                configureMethod = o.optString("configure").trim().ifBlank { "configure" },
                readyAction = o.optString("readyAction").trim().takeIf { it.isNotBlank() },
                readyPermission = o.optString("readyPermission").trim().takeIf { it.isNotBlank() },
                grantKey = o.optString("grant").trim().ifBlank { name },
            )
        }
        return out
    }

    fun load(context: Context): List<McpConnection> {
        val file = File(context.filesDir, FILE_NAME)
        val text = runCatching {
            if (file.exists()) file.readText() else context.assets.open(FILE_NAME).bufferedReader().use { it.readText() }
        }.getOrNull() ?: return emptyList()
        return runCatching { parse(text) }.getOrElse { emptyList() }
    }
}
