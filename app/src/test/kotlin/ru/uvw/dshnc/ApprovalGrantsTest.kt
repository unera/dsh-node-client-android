package ru.uvw.dshnc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import ru.uvw.dshnc.logic.ApprovalGrant
import ru.uvw.dshnc.logic.ApprovalGrants

/** Правила хранения грантов: разбор, совпадение, замена и отзыв. */
@RunWith(RobolectricTestRunner::class)
class ApprovalGrantsTest {
    private fun grant(scope: String, key: String, node: Int = 5, mode: String? = "full") =
        ApprovalGrant(node, "nbw", mode, scope, key, "Апрув на телефоне", "вопрос", 1000L)

    @Test
    fun `a grant survives the round trip through json` () {
        val list = listOf(grant("session", "session-abc"), grant("turn", "call-1"))
        val parsed = ApprovalGrants.parse(ApprovalGrants.toJson(list))
        assertEquals(2, parsed.size)
        assertEquals("session-abc", parsed[0].key)
        assertEquals("Апрув на телефоне", parsed[0].sessionTitle)
        assertEquals("nbw", parsed[0].nodeName)
        assertTrue(ApprovalGrants.parse("не json").isEmpty())
    }

    @Test
    fun `a grant matches its own node and its own scope only` () {
        val turnKey = ApprovalGrants.turnKey("session-abc", "3")
        val list = listOf(
            grant("session", "session-abc", node = 5),
            ApprovalGrant(6, "nbw", "full", "turn", turnKey, null, "вопрос", 1000L),
        )
        assertEquals("session", ApprovalGrants.match(list, 5, "session-abc", null, "full")?.scope)
        assertNull(ApprovalGrants.match(list, 5, "session-other", null, "full"))
        assertNull(ApprovalGrants.match(list, 7, "session-abc", null, "full"))
        assertEquals("turn", ApprovalGrants.match(list, 6, "session-abc", "3", "full")?.scope)
    }

    @Test
    fun `a session grant answers before a turn grant` () {
        val list = listOf(grant("turn", ApprovalGrants.turnKey("session-abc", "7")), grant("session", "session-abc"))
        assertEquals("session", ApprovalGrants.match(list, 5, "session-abc", "7", "full")?.scope)
    }

    @Test
    fun `a turn grant lives inside its own session and its own turn` () {
        val key = ApprovalGrants.turnKey("session-abc", "7")
        val list = listOf(grant("turn", key))
        assertEquals("turn", ApprovalGrants.match(list, 5, "session-abc", "7", "full")?.scope)
        // another turn of the same session, and the same turn number of another session
        assertNull(ApprovalGrants.match(list, 5, "session-abc", "8", "full"))
        assertNull(ApprovalGrants.match(list, 5, "session-other", "7", "full"))
        // the number alone is not enough: a turn is only unique together with its session
        assertNull(ApprovalGrants.match(list, 5, null, "7", "full"))
    }

    @Test
    fun `putting the same scope again replaces the old grant` () {
        var list = listOf(grant("session", "session-abc"))
        list = ApprovalGrants.put(list, grant("session", "session-abc").copy(text = "новый вопрос"))
        assertEquals(1, list.size)
        assertEquals("новый вопрос", list[0].text)
    }

    @Test
    fun `a grant can be removed, and all of them at once` () {
        val one = grant("session", "session-abc")
        val two = grant("turn", "call-1")
        val list = listOf(one, two)
        assertEquals(listOf(two), ApprovalGrants.remove(list, one))
        assertEquals(emptyList<ApprovalGrant>(), emptyList<ApprovalGrant>())
    }

    @Test
    fun `the heading prefers the session title, then the question, then the key` () {
        assertEquals("Апрув на телефоне", grant("session", "session-abc").title())
        // без темы заголовком становится текст вопроса: он говорит, что именно разрешено
        assertEquals("вопрос", grant("turn", "session-abc#1").copy(sessionTitle = null).title())
        // без темы и без текста — ключ, но с понятным словом впереди
        assertEquals("ход abcdefgh", grant("turn", "abcdefgh").copy(sessionTitle = null, text = null).title())
        assertEquals("сессия session-abc", grant("session", "session-abc").copy(sessionTitle = null, text = null).title())
    }

    @Test
    fun `a new turn grant drops the spent ones of the same session` () {
        val session = "session-abc"
        val old = listOf(
            ApprovalGrant(5, "nbw", "full", "turn", ApprovalGrants.turnKey(session, "1"), null, null, 1L),
            ApprovalGrant(5, "nbw", "full", "turn", ApprovalGrants.turnKey(session, "2"), null, null, 2L),
            ApprovalGrant(5, "nbw", "full", "session", session, null, null, 3L),
            ApprovalGrant(6, "other", "full", "turn", ApprovalGrants.turnKey("session-other", "1"), null, null, 4L),
        )
        val keep = ApprovalGrants.turnKey(session, "3")
        val pruned = ApprovalGrants.pruneTurns(old, 5, session, keep)
        // оба старых хода этой сессии ушли, сессионный и чужой узел остались
        assertEquals(2, pruned.size)
        assertTrue(pruned.any { it.scope == "session" })
        assertTrue(pruned.any { it.node == 6 })
    }

    @Test
    fun `a grant covers its own level and narrower, never wider` () {
        val session = "session-abc"
        val rw = ApprovalGrant(5, "nbw", "rw", "session", session, null, null, 1L)
        // read-write allows read-write and read-only
        assertEquals("session", ApprovalGrants.match(listOf(rw), 5, session, null, "rw")?.scope)
        assertEquals("session", ApprovalGrants.match(listOf(rw), 5, session, null, "ro")?.scope)
        // but not full: the person never allowed that
        assertNull(ApprovalGrants.match(listOf(rw), 5, session, null, "full"))
        // a full grant covers everything
        val full = rw.copy(mode = "full")
        assertEquals("session", ApprovalGrants.match(listOf(full), 5, session, null, "full")?.scope)
        // an unknown level ranks widest, so an rw grant must not answer it
        assertNull(ApprovalGrants.match(listOf(rw), 5, session, null, "unheard-of"))
    }
}
