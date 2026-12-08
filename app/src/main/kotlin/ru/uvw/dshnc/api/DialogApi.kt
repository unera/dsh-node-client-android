package ru.uvw.dshnc.api

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import ru.uvw.dshnc.R
import ru.uvw.dshnc.logic.AskCheck
import ru.uvw.dshnc.logic.AskLogic
import ru.uvw.dshnc.logic.AskButton
import ru.uvw.dshnc.logic.AskRequest
import ru.uvw.dshnc.logic.DialogStyle
import ru.uvw.dshnc.logic.RawButton
import ru.uvw.dshnc.logic.RawControl

/**
 * Asking the person a question.
 *
 * The device shows a title, a scrollable text and up to three buttons; the answer is the
 * `action` of the pressed button, or `cancel` when the question was dismissed. Nothing of
 * the wording lives here: the text comes from the caller, so the phone never speaks for
 * the person it asks.
 *
 * The answer does not come from `handle`: a human needs time, and the loop that picks up
 * commands must stay free — otherwise the server's own `#INTERNAL.CANCEL` never arrives and
 * the question cannot be cancelled at all. So `handle` opens the question and returns
 * `pending`, and the answer is sent by the thread that waits for it.
 */
class DialogApi (private val context: Context) {
    fun schema (): JSONObject = JSONObject()
        .put("name", "dialog")
        .put("version", NodeApi.VERSION)
        .put("methods", JSONArray().put(JSONObject()
            .put("method", "ask")
            .put("description", "Ask the person a question with up to three buttons and optional checkboxes; returns {action, opts, timeouted, context} — action is null when no button was pressed")
            .put("args", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("title", JSONObject().put("type", "string"))
                    .put("content", JSONObject().put("type", "string"))
                    .put("type", JSONObject()
                        .put("type", "string")
                        .put("description", "only \"text\" for now"))
                    .put("buttons", JSONObject()
                        .put("type", "array")
                        .put("description", "1..3 items: {action, title, icon, style}; action and title are required"))
                    .put("contentType", JSONObject()
                        .put("type", "string")
                        .put("description", "text (default) or markdown; markdown renders **bold**, lists, code"))
                    .put("controls", JSONObject()
                        .put("type", "array")
                        .put("description", "controls under the text: {type, key, title, checked}; type is checkbox, state comes back in opts"))
                    .put("context", JSONObject()
                        .put("type", "object")
                        .put("description", "echoed back untouched"))
                    .put("style", JSONObject()
                        .put("type", "string")
                        .put("description", "normal|warning|danger"))
                    .put("timeout", JSONObject()
                        .put("type", "number")
                        .put("description", "seconds to wait for the person; the command's own timeout is used when absent")))
                .put("required", JSONArray().put("content").put("buttons")))
            .put("returns", "object")))

    /**
     * Open the question.
     *
     * The outcome is either a refusal (`bad_args`) or the marker `pending`: the answer will be
     * sent by [wait], whenever the person gives it.
     */
    fun handle (method: String, args: JSONObject, seq: Long, commandSeconds: Double, submit: (JSONObject) -> Unit): JSONObject {
        if (method != "ask") return err("unknown_method", "no such method: $method")
        val check = AskLogic.check(
            type = text(args, "type"),
            content = text(args, "content"),
            title = text(args, "title"),
            buttons = buttons(args.optJSONArray("buttons")),
            style = text(args, "style"),
            contentType = text(args, "contentType"),
            controls = controls(args.optJSONArray("controls")),
        )
        if (check is AskCheck.Refused) return err(check.code, check.message)
        val request = (check as AskCheck.Ready).request
        val echo = args.optJSONObject("context") ?: JSONObject()
        val timeout = AskLogic.timeoutMs(
            argsMs = number(args, "timeoutMs"),
            argsSeconds = number(args, "timeout"),
            commandSeconds = commandSeconds,
        )
        // whether a second question on top of the first makes sense is the caller's
        // business: the phone shows what it is given
        val open = DialogHub.begin(context, seq, request, echo)
        Thread({ wait(open, timeout, submit) }, "dshnc-dialog").start()
        return JSONObject().put("status", PENDING)
    }

    /**
     * Wait for the answer and send it.
     *
     * Runs on its own thread: the command loop is free to take the next batch meanwhile, and
     * that is what makes `#INTERNAL.CANCEL` reachable while a person is thinking.
     */
    /**
     * `#INTERNAL.APPROVE`: the server asks this device, on behalf of another node, whether a
     * command may run with wider access.
     *
     * Not `dialog.ask`: there are no buttons from the caller, because the answer is fixed —
     * allow once, or deny. Everything else is the same path: the same registry, the same
     * window and shade, the same `#INTERNAL.CANCEL`, and the answer travels back as an
     * ordinary command result — exactly what the server reads (`{approved}`), with no model
     * anywhere in between.
     */
    fun approve (args: JSONObject, seq: Long, commandSeconds: Double, submit: (JSONObject) -> Unit): JSONObject {
        val text = args.optString("text").trim()
        if (text.isEmpty()) return err("bad_args", "нужен текст вопроса о правах")
        // whose permission is asked: `for.node` is the node the command belongs to. Equals
        // ours (or absent, or unknown to us) — the question is about this phone; anything
        // else is about another machine, and that one is shown all the same: the owner of
        // that machine has nobody else to ask
        val mine = ru.uvw.dshnc.store.TokenStore(context).nodeId
        val target = args.optJSONObject("for")?.optInt("node", 0)?.takeIf { it > 0 }
        val targetName = args.optJSONObject("for")?.optString("name")?.takeIf { it.isNotBlank() }
        val remote = target != null && mine != null && target != mine
        val title = if (remote) {
            context.getString(R.string.approve_title_for, targetName ?: "#$target")
        } else {
            context.getString(R.string.approve_title)
        }
        val request = AskRequest(
            title = title,
            content = text,
            buttons = listOf(
                AskButton("allow", context.getString(R.string.approve_allow), "", DialogStyle.DANGER),
                AskButton("deny", context.getString(R.string.approve_deny), "", DialogStyle.NORMAL),
            ),
            style = DialogStyle.DANGER,
        )
        val timeout = AskLogic.timeoutMs(argsMs = null, argsSeconds = null, commandSeconds = commandSeconds)
        val open = DialogHub.begin(context, seq, request, args)
        event("approve seq=$seq: диалог открыт (about=" + (if (remote) "other:$target" else "self") + ", timeout=${timeout / 1000}с)")
        Thread({ waitApproval(open, timeout, submit) }, "dshnc-approve").start()
        return JSONObject().put("status", PENDING)
    }

    /** The approval answer: one boolean the server reads, plus how long the person took. */
    private fun waitApproval (open: AskPending, timeout: Long, submit: (JSONObject) -> Unit) {
        val started = System.currentTimeMillis()
        val chosen = runCatching { open.await(timeout) }.getOrNull()
        // three different things must not look alike: the person pressed a button, the server
        // took the question back, the time ran out. `cancel` from `resolveAction` cannot tell
        // them apart, so the outcome is decided here
        val outcome = when {
            chosen != null -> AskLogic.resolveAction(open.request.buttons, chosen) ?: "deny"
            open.byServer -> "cancelled"
            else -> "timeout"
        }
        runCatching { DialogHub.shutdown(context, open) }
        val seconds = ((System.currentTimeMillis() - started) / 1000).toInt()
        // the journal line a person can read on the events screen: which button, how long
        event("approve seq=${open.seq}: исход $outcome (кнопка=$chosen, ${seconds}с)")
        // `payload`, not `results`: the service wraps the outcome of a command itself, and a
        // `results` here would be silently dropped (and used to crash the send outright)
        val answer = JSONObject()
            .put("status", "ok")
            .put("payload", JSONObject()
                .put("approved", outcome == "allow")
                .put("outcome", outcome)
                .put("seconds", seconds))
        // a question the server took back has no command behind it any more: sending would
        // only produce a "no such command" line in the journal and call it a failure
        if (open.byServer) {
            event("approve seq=${open.seq}: вопрос снят сервером, ответ не отправляется")
            return
        }
        // a failed send must be visible: without it the server keeps waiting and the person
        // is sure they answered
        runCatching { submit(answer) }
            .onSuccess { event("approve seq=${open.seq}: результат отправлен") }
            .onFailure { event("approve seq=${open.seq}: отправка не удалась: ${it.message ?: it.javaClass.simpleName}") }
    }

    /** One line into the node journal: the events screen is where this is read. */
    private fun event (text: String) {
        runCatching { ru.uvw.dshnc.store.TokenStore(context).addEvent("approve", text) }
    }

    private fun wait (open: AskPending, timeout: Long, submit: (JSONObject) -> Unit) {
        // whatever happens, the question is answered: an unanswered command would keep the
        // server waiting for nothing
        val chosen = runCatching { open.await(timeout) }.getOrNull()
        val action = AskLogic.resolveAction(open.request.buttons, chosen)
        // `action: null` says "nobody pressed a button"; `timeouted` says whether that was the
        // clock or the person closing the window. The dialog itself does not know what any of
        // the button names mean, and does not invent one.
        // a closed window is an answer ("nothing chosen"), a missed clock is not: the caller
        // must be able to tell those apart
        val timeouted = chosen == null && !open.byServer && !open.closedByHuman
        runCatching { DialogHub.shutdown(context, open) }
        val answer = JSONObject()
            .put("status", "ok")
            .put("payload", JSONObject()
                .put("action", action ?: JSONObject.NULL)
                .put("opts", open.opts())
                .put("timeouted", timeouted)
                .put("context", open.context))
        runCatching { submit(answer) }
            .onFailure { error ->
                // the server may have given up on the command while the person was thinking:
                // that is its right, and the phone has nothing to repair
                runCatching {
                    ru.uvw.dshnc.store.TokenStore(context)
                        .addEvent("dialog", "result: ${error.message ?: error.javaClass.simpleName}")
                }
            }
    }

    /**
     * Service commands.
     *
     * `#INTERNAL.CANCEL` with the number of the open question dismisses it and lets the
     * waiting thread send `cancel` through the ordinary result path. Null means the command
     * is not this API's business — a running shell command, for example — and the shell
     * registry answers it.
     */
    fun control (method: String, args: JSONObject): JSONObject? = when (method) {
        "#INTERNAL.CANCEL" -> {
            val seq = args.optLong("seq", -1L)
            if (DialogHub.dismiss(seq)) {
                JSONObject().put("status", "ok").put("payload", JSONObject().put("cancelled", true))
            } else {
                null
            }
        }
        else -> null
    }

    /** The buttons as they arrived: the check decides which of them are usable. */
    private fun buttons (array: JSONArray?): List<RawButton> {
        if (array == null) return emptyList()
        val list = ArrayList<RawButton>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: JSONObject()
            list.add(RawButton(
                action = text(item, "action"),
                title = text(item, "title"),
                icon = text(item, "icon"),
                style = text(item, "style"),
            ))
        }
        return list
    }

    private fun controls (array: JSONArray?): List<RawControl> {
        if (array == null) return emptyList()
        val list = ArrayList<RawControl>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: JSONObject()
            list.add(RawControl(
                type = text(item, "type"),
                key = text(item, "key"),
                title = text(item, "title"),
                checked = if (item.has("checked") && !item.isNull("checked")) item.optBoolean("checked") else null,
            ))
        }
        return list
    }

    /** A string argument, or null when it is absent or not a string. */
    private fun text (args: JSONObject, name: String): String? =
        if (args.has(name) && !args.isNull(name)) args.opt(name) as? String else null

    /** A numeric argument, or null when it is absent or not a number. */
    private fun number (args: JSONObject, name: String): Double? {
        if (!args.has(name) || args.isNull(name)) return null
        val value = args.opt(name)
        return if (value is Number) value.toDouble() else null
    }

    private fun err (code: String, message: String) = JSONObject()
        .put("status", "error").put("code", code).put("message", message)

    companion object {
        /** "The answer is not ready: it will be sent later" — the loop must not report it. */
        const val PENDING = "pending"
    }
}
