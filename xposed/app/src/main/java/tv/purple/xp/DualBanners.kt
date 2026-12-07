package tv.purple.xp

import org.json.JSONArray
import org.json.JSONObject

/**
 * What Twitch shows above a chat, read per channel: the viewer's own sub anniversary waiting to be
 * shared, pinned messages, a running hype train and drops.
 * Twitch's own banners are tied to its single chat, so the two-streams panes ask for the same data
 * with Twitch's own GraphQL fields and show it in one thin line. Kept free of Android for the tests.
 */
internal object DualBanners {

    enum class Kind { RESUB, HYPE, PINNED, DROPS }

    /**
     * [progress] is 0 to 1 for a hype train's level, and null for the others. A sub anniversary
     * carries its share [token], its [level] in months and who gave it, when it was a gift.
     */
    data class Item(val kind: Kind, val id: String, val text: String, val level: Int = 0, val progress: Float? = null,
                    val token: String? = null, val gifter: String? = null)

    private const val PIN_FIELDS = "edges { node { id endsAt pinnedMessage { content { text } sender { displayName login } } } }"

    const val QUERY = "query DualBanners(\$id: ID!) { " +
        "channel(id: \$id) { " +
        "mod: pinnedChatMessages(messageType: MOD) { $PIN_FIELDS } " +
        "paid: pinnedChatMessages(messageType: PAID) { $PIN_FIELDS } " +
        "viewerDropCampaigns { id name eventBasedDrops { id name missionName missionDescription } } } " +
        "user(id: \$id) { channel { hypeTrain { execution { id isActive progress { level { value } goal progression } } } } } " +
        "resub: user(id: \$id) { login self { resubNotification { id months token isGiftSubscription gifter { login } } } } }"

    fun body(channelId: String): String = JSONObject()
        .put("operationName", "DualBanners")
        .put("query", QUERY)
        .put("variables", JSONObject().put("id", channelId))
        .toString()

    /**
     * The items in a reply, most urgent first. One part failing leaves the others: Twitch answers
     * with null there and an error beside it. Pins past their end time are left out.
     */
    fun parse(json: String, nowMs: Long): List<Item>? {
        val data = runCatching { JSONObject(json) }.getOrNull()?.opt("data") as? JSONObject ?: return null
        val out = ArrayList<Item>()
        resub(data)?.let { out.add(it) }
        hype(data)?.let { out.add(it) }
        val channel = data.opt("channel") as? JSONObject
        if (channel != null) {
            for (key in arrayOf("paid", "mod")) pins(channel.opt(key) as? JSONObject, nowMs, out)
            drops(channel.opt("viewerDropCampaigns") as? JSONArray, out)
        }
        return out
    }

    /** The viewer's sub anniversary, when Twitch has one to share. Twitch only offers it with a token. */
    private fun resub(data: JSONObject): Item? {
        val n = (data.opt("resub") as? JSONObject)?.opt("self").let { it as? JSONObject }
            ?.opt("resubNotification") as? JSONObject ?: return null
        val token = str(n, "token") ?: return null
        val months = (n.opt("months") as? Number)?.toInt() ?: 0
        val gifter = if (n.opt("isGiftSubscription") == true) (n.opt("gifter") as? JSONObject)?.let { str(it, "login") } else null
        return Item(Kind.RESUB, "resub:" + (str(n, "id") ?: token), "It's your $months month sub anniversary!",
            level = months, token = token, gifter = gifter)
    }

    /** Shares a sub anniversary in [login]'s chat, with the viewer's own [message] (may be empty). */
    fun shareBody(login: String, token: String, message: String?): String = JSONObject()
        .put("operationName", "UseChatNotificationToken")
        .put("query", SHARE)
        .put("variables", JSONObject().put("channelLogin", login).put("tokenID", token)
            .apply { if (!message.isNullOrBlank()) put("message", message) })
        .put("extensions", JSONObject().put("persistedQuery", JSONObject().put("version", 1).put("sha256Hash", SHARE_HASH)))
        .toString()

    /** Null when the share went through, else why not, as far as the answer tells. */
    fun shareError(json: String?): String? {
        val o = json?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return "no answer"
        val ok = (o.opt("data") as? JSONObject)?.opt("useChatNotificationToken").let { it as? JSONObject }?.opt("isSuccess")
        if (ok == true) return null
        val err = (o.opt("errors") as? JSONArray)?.opt(0) as? JSONObject
        return err?.let { str(it, "message") } ?: "not accepted"
    }

    /** The app's own mutation (31.1.2 and 31.7.0 alike), with the streak left out as the app does. */
    private const val SHARE = "mutation UseChatNotificationToken(\$channelLogin: String!, \$tokenID: ID!, \$message: String, " +
        "\$selection: AlertViewerCustomizationSelectionInput) { useChatNotificationToken(input: { channelLogin: \$channelLogin " +
        "tokenID: \$tokenID message: \$message selection: \$selection includeStreak: false } ) { isSuccess } }"
    private const val SHARE_HASH = "78a683857f6c3b12b1c6038c4b658f0b4f60586d9a5a5f749e341bee87354b65"

    private fun hype(data: JSONObject): Item? {
        val e = (data.opt("user") as? JSONObject)?.opt("channel").let { it as? JSONObject }
            ?.opt("hypeTrain").let { it as? JSONObject }?.opt("execution") as? JSONObject ?: return null
        if (e.opt("isActive") != true) return null
        val p = e.opt("progress") as? JSONObject ?: return null
        val level = ((p.opt("level") as? JSONObject)?.opt("value") as? Number)?.toInt() ?: 1
        val goal = (p.opt("goal") as? Number)?.toFloat() ?: 0f
        val done = (p.opt("progression") as? Number)?.toFloat() ?: 0f
        val ratio = if (goal > 0f) (done / goal).coerceIn(0f, 1f) else 0f
        return Item(Kind.HYPE, str(e, "id") ?: "hype", "${(ratio * 100).toInt()}%", level, ratio)
    }

    private fun pins(conn: JSONObject?, nowMs: Long, out: MutableList<Item>) {
        val edges = conn?.opt("edges") as? JSONArray ?: return
        for (i in 0 until edges.length()) {
            val n = (edges.opt(i) as? JSONObject)?.opt("node") as? JSONObject ?: continue
            val id = str(n, "id") ?: continue
            val ends = str(n, "endsAt")?.let { s -> runCatching { java.time.Instant.parse(s).toEpochMilli() }.getOrNull() }
            if (ends != null && ends <= nowMs) continue
            val m = n.opt("pinnedMessage") as? JSONObject ?: continue
            val text = (m.opt("content") as? JSONObject)?.let { str(it, "text") } ?: continue
            val who = (m.opt("sender") as? JSONObject)?.let { str(it, "displayName") ?: str(it, "login") }
            out.add(Item(Kind.PINNED, id, if (who != null) "$who: $text" else text))
        }
    }

    private fun drops(list: JSONArray?, out: MutableList<Item>) {
        if (list == null) return
        for (i in 0 until list.length()) {
            val c = list.opt(i) as? JSONObject ?: continue
            val id = str(c, "id") ?: continue
            val first = (c.opt("eventBasedDrops") as? JSONArray)?.opt(0) as? JSONObject
            val text = first?.let { str(it, "missionDescription") ?: str(it, "missionName") ?: str(it, "name") }
                ?: str(c, "name") ?: continue
            out.add(Item(Kind.DROPS, id, text))
        }
    }

    // org.json on Android turns a JSON null into the text "null" through optString.
    private fun str(o: JSONObject, k: String): String? = (o.opt(k) as? String)?.takeIf { it.isNotEmpty() }
}
