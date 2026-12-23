package tv.purple.xp

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/**
 * The chat lines a two-streams pane shows before its own connection has heard anything.
 *
 * Two sources, merged by message id and put in time order:
 *  - Twitch's recent-messages list for the channel (the same ChatHistory query the app runs when a
 *    single stream opens), turned into IRC lines so the pane builds them like any other.
 *  - Lines this device already saw in Twitch's own chat for that channel, from [ChatBuffer], so a
 *    stream that was watched for a while before two streams opened keeps all of it.
 */
object DualHistory {

    private const val QUERY = "query ChatHistory(\$channelId: ID!) { channel(id: \$channelId) { id recentChatMessages { " +
        "id content { text fragments { text content { __typename ... on Emote { id } } } } " +
        "sender { id login chatColor displayName } senderBadges { setID version } senderChatColor sentAt deletedAt " +
        "parentMessage { id content { text } sender { login displayName } } } } }"

    private val main = Handler(Looper.getMainLooper())

    /** Loads the history of [login] / [channelId] off the main thread and hands it to [done] on the main thread, oldest first. */
    fun load(ctx: Context, login: String, channelId: String, done: (List<IrcMsg>) -> Unit) {
        val app = ctx.applicationContext ?: ctx
        val ch = login.lowercase()
        Thread({
            val fromServer = runCatching { fetch(app, ch, channelId) }
                .onFailure { log("DH fetch failed: ${it.javaClass.simpleName}") }.getOrDefault(emptyList())
            val seenHere = ChatBuffer.lines(channelId)
            val out = merge(fromServer, seenHere)
            log("DH $ch: ${fromServer.size} from Twitch, ${seenHere.size} seen here, ${out.size} kept")
            main.post { done(out) }
        }, "ptv-dual-history").apply { isDaemon = true }.start()
    }

    /** Both lists by id, the local copy winning (it has exactly what Twitch's chat showed), in time order. */
    internal fun merge(server: List<IrcMsg>, local: List<IrcMsg>): List<IrcMsg> {
        fun ts(m: IrcMsg) = m.tag("tmi-sent-ts")?.toLongOrNull() ?: 0L
        val fromServer = HashMap<String, IrcMsg>()
        for (m in server) m.tag("id")?.let { fromServer[it] = m }
        val localIds = HashSet<String>()
        val older = ArrayList<IrcMsg>()
        val rest = ArrayList<IrcMsg>()
        val first = server.firstOrNull()?.let { ts(it) } ?: Long.MAX_VALUE
        for (m in local) {
            val id = m.tag("id") ?: continue
            localIds.add(id)
            val s = fromServer[id]
            // The server's copy knows about a removal that came after the line was kept here.
            val use = if (s != null && s.tags[DELETED] != null && m.tags[DELETED] == null) IrcMsg(m.tags + (DELETED to "1"), m.prefix, m.command, m.params) else m
            if (s == null && ts(m) < first) older.add(use) else rest.add(use)
        }
        for (m in server) if (m.tag("id") !in localIds) rest.add(m)
        // Kept lines only know their second; stable sorting keeps arrival order inside it.
        rest.sortBy { ts(it) }
        return (older + rest).takeLast(DualChatPane.MAX_LINES)
    }

    private fun fetch(ctx: Context, login: String, channelId: String): List<IrcMsg> {
        val body = JSONObject().put("query", QUERY)
            .put("variables", JSONObject().put("channelId", channelId)).toString()
        // The token goes to gql.twitch.tv only, inside gqlPost, and is never logged.
        val resp = EmoteRepo.gqlPost(EmoteRepo.authToken(ctx), body) ?: return emptyList()
        val root = JSONObject(resp)
        root.optJSONArray("errors")?.let { log("DH errors: ${it.optJSONObject(0)?.optString("message")}") }
        val list = root.optJSONObject("data")?.optJSONObject("channel")?.optJSONArray("recentChatMessages")
            ?: return emptyList()
        val out = ArrayList<IrcMsg>(list.length())
        for (i in 0 until list.length()) list.optJSONObject(i)?.let { o -> toIrc(o, login, channelId)?.let { out.add(it) } }
        return out
    }

    /** One recent message as the PRIVMSG the chat server would have sent for it. */
    internal fun toIrc(o: JSONObject, channel: String, roomId: String): IrcMsg? {
        val id = o.optString("id").ifBlank { return null }
        val sender = o.optJSONObject("sender") ?: return null
        val nick = sender.optString("login").lowercase().ifBlank { return null }
        val content = o.optJSONObject("content") ?: return null
        val text = content.optString("text")
        if (text.isEmpty()) return null
        val tags = HashMap<String, String>()
        tags["id"] = id
        tags["room-id"] = roomId
        sender.optString("id").takeIf { it.isNotBlank() }?.let { tags["user-id"] = it }
        sender.optString("displayName").takeIf { it.isNotBlank() }?.let { tags["display-name"] = it }
        (str(o, "senderChatColor") ?: str(sender, "chatColor"))?.let { tags["color"] = it }
        badges(o.optJSONArray("senderBadges"))?.let { tags["badges"] = it }
        emotes(content.optJSONArray("fragments"), text)?.let { tags["emotes"] = it }
        sentAt(str(o, "sentAt"))?.let { tags["tmi-sent-ts"] = it.toString() }
        o.optJSONObject("parentMessage")?.let { p ->
            val ps = p.optJSONObject("sender")
            (str(ps, "displayName") ?: str(ps, "login"))?.let { tags["reply-parent-display-name"] = it }
            str(p.optJSONObject("content"), "text")?.let { tags["reply-parent-msg-body"] = it }
        }
        if (str(o, "deletedAt") != null) tags[DELETED] = "1"
        return IrcMsg(tags, "$nick!$nick@$nick.tmi.twitch.tv", "PRIVMSG", listOf("#$channel", text))
    }

    /** Set on a history line that a moderator already removed. */
    const val DELETED = "ptv-deleted"

    private fun str(o: JSONObject?, k: String): String? =
        o?.takeIf { it.has(k) && !it.isNull(k) }?.optString(k)?.takeIf { it.isNotBlank() }

    private fun badges(a: JSONArray?): String? {
        a ?: return null
        val parts = ArrayList<String>(a.length())
        for (i in 0 until a.length()) {
            val b = a.optJSONObject(i) ?: continue
            val set = str(b, "setID") ?: continue
            parts.add("$set/${str(b, "version") ?: "1"}")
        }
        return parts.joinToString(",").ifEmpty { null }
    }

    /** The emotes tag ("id:start-end/...", code point positions, end included), when the pieces add up to the text. */
    internal fun emotes(frags: JSONArray?, text: String): String? {
        frags ?: return null
        val joined = StringBuilder()
        val byId = LinkedHashMap<String, MutableList<String>>()
        var at = 0
        for (i in 0 until frags.length()) {
            val f = frags.optJSONObject(i) ?: continue
            val t = f.optString("text")
            val n = t.codePointCount(0, t.length)
            val c = f.optJSONObject("content")
            if (n > 0 && c?.optString("__typename") == "Emote") {
                str(c, "id")?.let { byId.getOrPut(it) { ArrayList() }.add("$at-${at + n - 1}") }
            }
            joined.append(t)
            at += n
        }
        if (byId.isEmpty() || joined.toString() != text) return null
        return byId.entries.joinToString("/") { (k, v) -> "$k:${v.joinToString(",")}" }
    }

    private fun sentAt(s: String?): Long? = s?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
}
