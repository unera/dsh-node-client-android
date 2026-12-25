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
import ru.uvw.dshnc.logic.ByecensorMcp

@RunWith(RobolectricTestRunner::class)
class ByecensorMcpTest {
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
        assertEquals(ByecensorMcp.canonical(a), ByecensorMcp.canonical(b))
    }

    @Test
    fun `canonical changes when description or schema changes`() {
        val a = tools()
        val b = JSONArray(a.toString()).also {
            it.getJSONObject(0).put("description", "read журнал")
        }
        assertFalse(ByecensorMcp.canonical(a) == ByecensorMcp.canonical(b))
    }

    @Test
    fun `schema uses contract as api version and skips reserved names`() {
        val raw = JSONArray().put(JSONObject().put("name", "list").put("description", "x")
            .put("inputSchema", JSONObject().put("type", "object")))
            .put(JSONObject().put("name", "journal_read").put("description", "read")
                .put("inputSchema", JSONObject().put("type", "object")))
        val schema = ByecensorMcp.schema("2026-12-25.2", raw)!!
        assertEquals("byecensor", schema.getString("name"))
        assertEquals("2026-12-25.2", schema.getString("version"))
        val methods = schema.getJSONArray("methods")
        assertEquals(1, methods.length())
        assertEquals("journal_read", methods.getJSONObject(0).getString("method"))
        assertNull(ByecensorMcp.schema(null, raw))
    }

    @Test
    fun `handles only known tools and never reserved methods`() {
        val list = tools()
        assertTrue(ByecensorMcp.handles("journal_read", list))
        assertFalse(ByecensorMcp.handles("list", JSONArray().put(JSONObject().put("name", "list"))))
        assertFalse(ByecensorMcp.handles("exec", list))
        assertEquals(setOf("journal_read", "status"), ByecensorMcp.names(list))
    }

    @Test
    fun `initialize params mention protocol and client`() {
        val params = ByecensorMcp.initializeParams("0.10.120")
        assertEquals("2024-11-05", params.getString("protocolVersion"))
        assertEquals("dshnc", params.getJSONObject("clientInfo").getString("name"))
        assertEquals("0.10.120", params.getJSONObject("clientInfo").getString("version"))
        assertTrue(ByecensorMcp.isToolsChanged("data: {\"method\":\"notifications/tools/list_changed\"}"))
    }
}
