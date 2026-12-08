package ru.uvw.dshnc.logic

import org.json.JSONArray
import org.json.JSONObject

/**
 * A permission the person gave once and does not want to give again.
 *
 * A grant is keyed by three things: which node asked, what for (a whole session or one turn),
 * and the identifier of that scope. It never outlives the thing it was given for — a session
 * that ends, a turn that finishes — but the phone does not have to know when that happens: the
 * server stops asking, and the grant simply stops matching.
 *
 * The title is for the person, not for logic: "Апрув на телефоне" says more than
 * `session-b2d3fdb6`. When the host cannot name the session, the text of the question that
 * was allowed is shown instead.
 */
data class ApprovalGrant (
    val node: Int,
    val nodeName: String?,
    /** The access level that was allowed: a grant covers that level and anything narrower. */
    val mode: String?,
    /** `session` or `turn`. */
    val scope: String,
    /** The session id or the root call id the grant belongs to. */
    val key: String,
    val sessionTitle: String?,
    val text: String?,
    val at: Long,
) {
    /**
     * What the grants screen shows as the heading.
     *
     * The host does not give a session title (there is none in the session header, and the
     * first message can be a service one), so the question that was allowed is the most
     * honest heading there is: it says what the promise covers. The session title, when a
     * future host provides one, wins over it.
     */
    fun title (): String {
        if (!sessionTitle.isNullOrBlank()) return sessionTitle
        val first = text?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        if (first.isNotEmpty()) return first.take(60)
        return if (scope == "turn") "ход ${key.take(8)}" else "сессия ${key.take(18)}"
    }

    fun toJson (): JSONObject = JSONObject()
        .put("node", node)
        .put("nodeName", nodeName ?: JSONObject.NULL)
        .put("mode", mode ?: JSONObject.NULL)
        .put("scope", scope)
        .put("key", key)
        .put("sessionTitle", sessionTitle ?: JSONObject.NULL)
        .put("text", text ?: JSONObject.NULL)
        .put("at", at)
}

/**
 * The grants as a stored list: parsing, matching, adding and dropping.
 *
 * Kept apart from `TokenStore` so that the rules — a duplicate replaces the old grant, a grant
 * only matches its own node and its own scope — are testable without an Android runtime.
 */
object ApprovalGrants {
    /** The longest list kept: a phone is not an archive of permissions. */
    const val LIMIT = 50

    fun parse (raw: String?): List<ApprovalGrant> {
        if (raw.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val list = ArrayList<ApprovalGrant>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val key = item.optString("key").takeIf { it.isNotBlank() } ?: continue
            val scope = item.optString("scope").takeIf { it == "session" || it == "turn" } ?: continue
            // `optString` on a JSON null returns the four letters "null", which then shows up
            // in the heading: a missing title must stay missing
            fun text (name: String): String? =
                if (item.has(name) && !item.isNull(name)) item.optString(name).takeIf { it.isNotBlank() } else null
            list.add(ApprovalGrant(
                node = item.optInt("node", 0),
                nodeName = text("nodeName"),
                mode = text("mode"),
                scope = scope,
                key = key,
                sessionTitle = text("sessionTitle"),
                text = text("text"),
                at = item.optLong("at", 0L),
            ))
        }
        return list
    }

    fun toJson (list: List<ApprovalGrant>): String {
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        return array.toString()
    }

    /**
     * The grant that answers this question without asking, if there is one.
     *
     * A session grant wins over a turn grant: it is the wider promise, and it was given later
     * or earlier — either way it covers everything the narrower one does.
     */
    /**
     * The key of a turn grant.
     *
     * A turn number is only unique inside its session — the next session starts counting
     * again — so the key is the pair. Without a session the bare number would be a promise
     * about somebody else's turn.
     */
    fun turnKey (session: String, turn: String): String = "$session#$turn"

    /**
     * How wide a level is. Unknown names rank highest, so a grant for one of them is never
     * used to approve something wider than the person saw.
     */
    fun rank (mode: String?): Int = when (mode?.trim()?.lowercase()) {
        "ro", "read-only", null, "" -> 0
        "rw" -> 1
        else -> 2
    }

    /**
     * The grant that answers this question, if any.
     *
     * A grant covers the level that was allowed and anything narrower — never wider: saying
     * "yes, read and write, for this session" must not auto-approve full access later in the
     * same session. The node's own ceiling still applies on top of that.
     */
    fun match (
        list: List<ApprovalGrant>,
        node: Int,
        session: String?,
        turn: String?,
        requested: String?,
    ): ApprovalGrant? {
        val want = rank(requested)
        fun fits (grant: ApprovalGrant): Boolean = rank(grant.mode) >= want
        if (session != null) {
            list.firstOrNull { it.node == node && it.scope == "session" && it.key == session && fits(it) }
                ?.let { return it }
        }
        if (session != null && turn != null) {
            val key = turnKey(session, turn)
            list.firstOrNull { it.node == node && it.scope == "turn" && it.key == key && fits(it) }
                ?.let { return it }
        }
        return null
    }

    /** Store a grant, replacing an old one for the same node and scope. */
    fun put (list: List<ApprovalGrant>, grant: ApprovalGrant): List<ApprovalGrant> {
        val kept = list.filterNot { it.node == grant.node && it.scope == grant.scope && it.key == grant.key }
        return (kept + grant).takeLast(LIMIT)
    }

    /**
     * Drop the turn grants of one session that no longer apply.
     *
     * A new turn grant makes the older ones of the same session dead weight: their turns are
     * over and nothing will ever match them again. Keeping them only clutters the storage and
     * the journal ("grants saved: 7") without ever answering a question.
     */
    fun pruneTurns (list: List<ApprovalGrant>, node: Int, session: String, keep: String?): List<ApprovalGrant> =
        list.filterNot {
            it.node == node && it.scope == "turn" && it.key.startsWith("$session#") && it.key != keep
        }

    fun remove (list: List<ApprovalGrant>, grant: ApprovalGrant): List<ApprovalGrant> =
        list.filterNot { it.node == grant.node && it.scope == grant.scope && it.key == grant.key }
}
