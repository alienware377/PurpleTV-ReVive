package tv.purple.xp

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.lang.reflect.Modifier

/**
 * The last chat lines of the channels watched in Twitch's own chat, kept as IRC lines so a
 * two-streams pane opened later can show them (see [DualHistory]).
 *
 * Fed from Twitch's chat message factory, which builds every live line as it arrives, whether the
 * chat is on screen or not. Lines are read from their toString labels and a few typed fields, the
 * same way [ChatTokens] reads them, since every class here is obfuscated.
 */
object ChatBuffer {

    private const val PER_CHANNEL = DualChatPane.MAX_LINES
    private const val CHANNELS = 4

    /** Lines per channel id, oldest first. Most recently used channel last. */
    private val rooms = object : LinkedHashMap<String, ArrayDeque<IrcMsg>>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, ArrayDeque<IrcMsg>>?) = size > CHANNELS
    }
    private val seen = object : LinkedHashMap<String, Boolean>(512, 0.75f, false) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Boolean>?) = size > CHANNELS * PER_CHANNEL
    }

    fun install(lp: LoadPackageParam) {
        val cls = Names.cls(lp, Names.CHAT_FACTORY) ?: return
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val r = param.result ?: return
                runCatching { record(r) }.onFailure { log("CB record failed: ${it.javaClass.simpleName}") }
            }
        }
        for (m in Names.CHAT_FACTORY_METHODS) XposedBridge.hookAllMethods(cls, m, hook)
        log("CB chat buffer hooked on ${cls.name}")
    }

    /** The lines kept for channel [roomId], oldest first. */
    fun lines(roomId: String): List<IrcMsg> = synchronized(rooms) { rooms[roomId]?.toList() ?: emptyList() }

    private fun record(msg: Any) {
        val s = msg.toString()
        if (!s.startsWith("LiveChatMessage(")) return
        val m = toIrc(msg, s) ?: return
        val room = m.tag("room-id") ?: return
        val id = m.tag("id") ?: return
        synchronized(rooms) {
            if (seen.put(id, true) != null) return
            val q = rooms.getOrPut(room) { ArrayDeque() }
            q.addLast(m)
            while (q.size > PER_CHANNEL) q.removeFirst()
        }
    }

    // ---- reading a LiveChatMessage ----

    private val ID = Regex("^LiveChatMessage\\(messageId=([^,)]*)")
    private val ROOM = Regex("room-id=(\\d+)")
    private val USER = Regex("^ChatMessageUser\\(userId=([^,]*), username=([^,]*), displayName=(.*)\\)$")

    internal fun toIrc(msg: Any, s: String): IrcMsg? {
        val id = ID.find(s)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return null
        var tags: Map<*, *>? = null
        var badges: List<*>? = null
        var color: Int? = null
        var sender: String? = null
        var ts: Long? = null
        var reply: Any? = null
        for (f in msg.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            val v = runCatching { f.isAccessible = true; f.get(msg) }.getOrNull() ?: continue
            when (v) {
                is Map<*, *> -> tags = v
                is Int -> color = v
                is Long -> ts = v
                is List<*> -> if (v.firstOrNull()?.toString()?.startsWith("MessageBadgeViewModel(") == true) badges = v
                else -> {
                    val t = v.toString()
                    if (t.startsWith("ChatMessageUser(")) sender = t
                    else if (t.startsWith("ReplyParentInfo(")) reply = v
                }
            }
        }
        val room = tags?.get("room-id")?.toString() ?: ROOM.find(s)?.groupValues?.get(1) ?: return null
        val u = USER.find(sender ?: return null)?.groupValues ?: return null
        val login = u[2].lowercase().ifBlank { return null }
        val tokens = ChatTokens.tokens(msg)
        val body = text(tokens) ?: return null
        // The flags come after the tokens in the label, so a chatter's words cannot fake them.
        val tail = s.substringAfter(tokens.toString(), "")
        val action = tail.contains(", isAction=true")
        val out = HashMap<String, String>()
        out["id"] = id
        out["room-id"] = room
        u[1].takeIf { it.isNotBlank() && it != "null" }?.let { out["user-id"] = it }
        u[3].takeIf { it.isNotBlank() && it != "null" }?.let { out["display-name"] = it }
        color?.let { out["color"] = String.format("#%06X", it and 0xFFFFFF) }
        badges?.let { b -> badgeTag(b)?.let { out["badges"] = it } }
        body.emotes.takeIf { it.isNotEmpty() }?.let { out["emotes"] = it }
        body.gifs.takeIf { it.isNotEmpty() }?.let { out["gifs"] = it }
        out["tmi-sent-ts"] = ((ts ?: (System.currentTimeMillis() / 1000)) * 1000).toString()
        if (tail.contains(", isDeleted=true")) out[DualHistory.DELETED] = "1"
        reply?.let { r ->
            (field(r, "parentDisplayName") ?: field(r, "parentUserLogin"))?.let { out["reply-parent-display-name"] = it }
            field(r, "parentMessageBody")?.let { out["reply-parent-msg-body"] = it }
        }
        val text = if (action) "\u0001ACTION ${body.text}\u0001" else body.text
        return IrcMsg(out, "$login!$login@$login.tmi.twitch.tv", "PRIVMSG", listOf("#$room", text))
    }

    private fun field(o: Any, name: String): String? = runCatching {
        o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** "set/version" pairs. The label has no version, only the picture, so the picture's id stands
     *  in for it after a '~' and [TwitchBadges.of] finds the badge by it. */
    private fun badgeTag(list: List<*>): String? {
        val parts = ArrayList<String>(list.size)
        for (b in list) {
            val t = b?.toString() ?: continue
            val name = t.substringAfter("name=", "").substringBefore(",").takeIf { it.isNotBlank() } ?: continue
            val pic = t.substringAfter("badges/v1/", "").substringBefore("/").takeIf { it.isNotBlank() }
            parts.add(if (pic != null) "$name/~$pic" else "$name/1")
        }
        return parts.joinToString(",").ifEmpty { null }
    }

    internal class Body(val text: String, val emotes: String, val gifs: String)

    /** The line's text put back together from its tokens, with Twitch's emotes and GIFs as IRC tags. */
    internal fun text(tokens: List<*>): Body? {
        val sb = StringBuilder()
        val emotes = LinkedHashMap<String, MutableList<String>>()
        val gifs = ArrayList<String>(1)
        var at = 0
        fun put(t: String): IntRange? {
            if (t.isEmpty()) return null
            val n = t.codePointCount(0, t.length)
            sb.append(t)
            val r = at until at + n
            at += n
            return r
        }
        for (tk in tokens) {
            val t = tk?.toString() ?: continue
            when {
                t.startsWith("TextToken(text=") -> put(t.removePrefix("TextToken(text=").removeSuffix(")"))
                t.startsWith("CensoredTextToken(") -> put(t.substringAfter("text=", "").substringBefore(", ").removeSuffix(")"))
                t.startsWith("EmoteToken(text=") -> {
                    val inner = t.removePrefix("EmoteToken(text=").removeSuffix(")")
                    val cut = inner.lastIndexOf(", id=")
                    if (cut < 0) { put(inner); continue }
                    val r = put(inner.substring(0, cut)) ?: continue
                    emotes.getOrPut(inner.substring(cut + 5)) { ArrayList() }.add("${r.first}-${r.last}")
                }
                t.startsWith("EmoteToken(id=") -> {
                    val inner = t.removePrefix("EmoteToken(id=").removeSuffix(")")
                    val cut = inner.indexOf(", text=")
                    if (cut < 0) continue
                    val r = put(inner.substring(cut + 7)) ?: continue
                    emotes.getOrPut(inner.substring(0, cut)) { ArrayList() }.add("${r.first}-${r.last}")
                }
                t.startsWith("MentionToken(text=") -> {
                    val inner = t.removePrefix("MentionToken(text=")
                    val cut = listOf(", userName=", ", username=").map { inner.indexOf(it) }.filter { it >= 0 }.minOrNull()
                    put(if (cut != null) inner.substring(0, cut) else inner.removeSuffix(")"))
                }
                t.startsWith("UrlToken(url=") -> put(t.removePrefix("UrlToken(url=").substringBefore(", ").removeSuffix(")"))
                t.startsWith("BitsToken(prefix=") -> {
                    val inner = t.removePrefix("BitsToken(prefix=").removeSuffix(")")
                    put(inner.substringBefore(", numBits=") + inner.substringAfter(", numBits=", ""))
                }
                t.startsWith("GifToken(text=") -> {
                    val inner = t.removePrefix("GifToken(text=").removeSuffix(")")
                    val u = inner.lastIndexOf(", url=")
                    val i = inner.lastIndexOf(", id=", u)
                    if (u < 0 || i < 0) continue
                    val r = put(inner.substring(0, i)) ?: continue
                    gifs.add("${r.first}-${r.last}|${inner.substring(i + 5, u)}|${inner.substring(u + 6)}")
                }
                // Anything else is a kind of piece not known here: the line would come out wrong.
                else -> return null
            }
        }
        if (sb.isEmpty()) return null
        return Body(sb.toString(),
            emotes.entries.joinToString("/") { (k, v) -> "$k:${v.joinToString(",")}" },
            gifs.joinToString(","))
    }
}
