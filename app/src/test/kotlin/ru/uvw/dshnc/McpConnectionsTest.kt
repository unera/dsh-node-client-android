package ru.uvw.dshnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import ru.uvw.dshnc.logic.McpConnections

@RunWith(RobolectricTestRunner::class)
class McpConnectionsTest {
    @Test
    fun `parses list and defaults optional fields`() {
        val list = McpConnections.parse(
            """{"connections":[
                {"name":"alpha","package":"com.example.alpha","authority":"com.example.alpha.config"},
                {"name":"beta","title":"Beta","package":"com.example.beta","authority":"com.example.beta.config","configure":"set","readyAction":"BETA.READY","readyPermission":"p.BETA","grant":"beta-grant"}
            ]}"""
        )
        assertEquals(2, list.size)
        assertEquals("alpha", list[0].name)
        assertEquals("alpha", list[0].title)
        assertEquals("configure", list[0].configureMethod)
        assertEquals("alpha", list[0].grantKey)
        assertEquals("set", list[1].configureMethod)
        assertEquals("BETA.READY", list[1].readyAction)
        assertEquals("beta-grant", list[1].grantKey)
    }

    @Test
    fun `skips entries without name package or authority`() {
        val list = McpConnections.parse(
            """{"connections":[{"name":""},{"name":"a"},{"name":"b","package":"p"}]}"""
        )
        assertTrue(list.isEmpty())
    }
}
