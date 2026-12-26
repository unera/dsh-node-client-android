package ru.uvw.dshnc

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import ru.uvw.dshnc.logic.McpTools

@RunWith(RobolectricTestRunner::class)
class McpToolsTest {
    private fun tools(): JSONArray = JSONArray()
        .put(JSONObject().put("name", "journal_read")
            .put("description", "read")
            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject())))
        .put(JSONObject().put("name", "status")
            .put("description", "status")
            .put("inputSchema", JSONObject().put("type", "object").put("properties", JSONObject())))

    @Test
    fun `canonical is stable for reordered tools`() {
        val a = tools()
        val b = JSONArray().put(a.getJSONObject(1)).put(a.getJSONObject(0))
        assertEquals(McpTools.canonical(a), McpTools.canonical(b))
    }

    @Test
    fun `canonical changes when description or schema changes`() {
        val a = tools()
        val b = JSONArray(a.toString()).also {
            it.getJSONObject(0).put("description", "read журнал")
        }
        assertFalse(McpTools.canonical(a) == McpTools.canonical(b))
    }

    @Test
    fun `schema uses contract as api version and skips reserved names`() {
        val raw = JSONArray().put(JSONObject().put("name", "list").put("description", "x")
            .put("inputSchema", JSONObject().put("type", "object")))
            .put(JSONObject().put("name", "journal_read").put("description", "read")
                .put("inputSchema", JSONObject().put("type", "object")))
        val schema = McpTools.schema("2026-12-25.2", raw)!!
        assertEquals("byecensor", schema.getString("name"))
        assertEquals("2026-12-25.2", schema.getString("version"))
        val methods = schema.getJSONArray("methods")
        assertEquals(1, methods.length())
        assertEquals("journal_read", methods.getJSONObject(0).getString("method"))
        assertNull(McpTools.schema(null, raw))
    }

    @Test
    fun `handles only known tools and never reserved methods`() {
        val list = tools()
        assertTrue(McpTools.handles("journal_read", list))
        assertFalse(McpTools.handles("list", JSONArray().put(JSONObject().put("name", "list"))))
        assertFalse(McpTools.handles("exec", list))
        assertEquals(setOf("journal_read", "status"), McpTools.names(list))
    }

    @Test
    fun `initialize params mention protocol and client`() {
        val params = McpTools.initializeParams("0.10.120")
        assertEquals("2024-11-05", params.getString("protocolVersion"))
        assertEquals("dshnc", params.getJSONObject("clientInfo").getString("name"))
        assertEquals("0.10.120", params.getJSONObject("clientInfo").getString("version"))
        assertTrue(McpTools.isToolsChanged("data: {\"method\":\"notifications/tools/list_changed\"}"))
    }
}
