package tv.purple.xp

import org.json.JSONObject

/**
 * The parts of the channel points claimer that need no Android: the requests it sends, how Twitch's
 * answers are read, which channels count as watched, the retry delay and the list of claims already
 * handled. [ChannelPoints] does the work around them.
 */
internal object PointsLogic {

    // The persisted-query hashes of Twitch's web client.
    const val H_CONTEXT = "1530a003a7d374b0380b79db0be0534f30ff46e61cffa2bc0e2468a909fbc024"
    const val H_CLAIM = "46aaeebe02c99afdf4fc97c7c0cba964124bf6b0af229395f1f6d1feed05b3d0"

    // Full query text, for when the gateway stops knowing the hashes above. The claim mutation is
    // the app's own ClaimCommunityPointsMutation (input channelID and claimID, answer claim and
    // error { code }). The context query asks for the same fields as the app's own points query.
    const val CONTEXT_QUERY = "query ChannelPointsContext(\$channelLogin: String!) { community: user(login: \$channelLogin) " +
        "{ id channel { id self { communityPoints { balance availableClaim { id } } } } } }"
    const val CLAIM_MUTATION = "mutation ClaimCommunityPointsMutation(\$input: ClaimCommunityPointsInput!) " +
        "{ claimCommunityPoints(input: \$input) { claim { id } error { code } } }"

    /** Most watched channels at once from the player alone (a pane of the two-streams screen adds its own). */
    const val MAX_MAIN = 3
    const val MAX_TRIES = 3
    const val BACKOFF_MAX_MS = 60_000L

    fun contextBody(login: String, persisted: Boolean): String {
        val o = JSONObject().put("operationName", "ChannelPointsContext")
            .put("variables", JSONObject().put("channelLogin", login))
        if (persisted) o.put("extensions", persistedQuery(H_CONTEXT)) else o.put("query", CONTEXT_QUERY)
        return o.toString()
    }

    fun claimBody(channelId: String, claimId: String, persisted: Boolean): String {
        val input = JSONObject().put("channelID", channelId).put("claimID", claimId)
        val o = JSONObject().put("variables", JSONObject().put("input", input))
        if (persisted) o.put("operationName", "ClaimCommunityPoints").put("extensions", persistedQuery(H_CLAIM))
        else o.put("operationName", "ClaimCommunityPointsMutation").put("query", CLAIM_MUTATION)
        return o.toString()
    }

    private fun persistedQuery(hash: String) =
        JSONObject().put("persistedQuery", JSONObject().put("version", 1).put("sha256Hash", hash))

    private fun text(o: JSONObject?, key: String): String? =
        o?.optString(key, "")?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

    /** Twitch's first error message, cut short for the log, or null when the answer has none. */
    private fun firstError(json: JSONObject): String? {
        val a = json.optJSONArray("errors") ?: return null
        if (a.length() == 0) return null
        return (text(a.optJSONObject(0), "message") ?: "unnamed error").take(80)
    }

    private fun isStoredMissing(message: String) = message.contains("PersistedQuery", ignoreCase = true)

    /** The HTTP part of an answer: null when it is fine, else why not and whether the trouble is the connection or server. */
    private fun httpTrouble(code: Int, error: String?): Pair<String, Boolean>? = when {
        code <= 0 -> "no answer (${error ?: "network"})" to true
        code == 429 -> "HTTP 429, too many requests" to true
        code >= 500 -> "HTTP $code" to true
        code == 401 || code == 403 -> "HTTP $code, sign-in rejected" to true
        code !in 200..299 -> "HTTP $code" to true
        else -> null
    }

    sealed class Ctx {
        /** A bonus chest is waiting. [channelId] is the id Twitch gave for the login, when it did. */
        class Open(val claimId: String, val channelId: String?, val balance: Int?) : Ctx()
        class Idle(val channelId: String?, val balance: Int?) : Ctx()
        /** [transient] is trouble with the connection or the server; otherwise Twitch understood and refused the query. */
        class Fail(val why: String, val transient: Boolean, val storedMissing: Boolean = false) : Ctx()
    }

    fun parseContext(code: Int, body: String?, error: String? = null): Ctx {
        httpTrouble(code, error)?.let { return Ctx.Fail(it.first, it.second) }
        val json = runCatching { JSONObject(body ?: "") }.getOrNull() ?: return Ctx.Fail("unreadable answer", true)
        val community = json.optJSONObject("data")?.optJSONObject("community")
        val points = community?.optJSONObject("channel")?.optJSONObject("self")?.optJSONObject("communityPoints")
        if (points == null) {
            firstError(json)?.let { return Ctx.Fail(it, false, isStoredMissing(it)) }
            return if (community == null) Ctx.Fail("Twitch has no such channel", false)
            else Ctx.Fail("no points info for this account (signed out, or points off)", false)
        }
        val channelId = text(community, "id") ?: text(community?.optJSONObject("channel"), "id")
        val balance = points.optInt("balance", -1).takeIf { it >= 0 }
        val claim = text(points.optJSONObject("availableClaim"), "id")
        return if (claim != null) Ctx.Open(claim, channelId, balance) else Ctx.Idle(channelId, balance)
    }

    enum class Outcome {
        /** Claimed. */
        CLAIMED,
        /** Twitch says the claim is gone (taken already, or expired): nothing more to do. */
        GONE,
        /** Twitch named a reason it will not give the claim (FORBIDDEN...). */
        REFUSED,
        /** No usable answer. */
        FAILED,
    }

    class ClaimResult(val outcome: Outcome, val detail: String, val transient: Boolean = false, val storedMissing: Boolean = false)

    fun parseClaim(code: Int, body: String?, error: String? = null): ClaimResult {
        httpTrouble(code, error)?.let { return ClaimResult(Outcome.FAILED, it.first, it.second) }
        val json = runCatching { JSONObject(body ?: "") }.getOrNull()
            ?: return ClaimResult(Outcome.FAILED, "unreadable answer", true)
        val node = json.optJSONObject("data")?.optJSONObject("claimCommunityPoints")
        if (node == null) {
            val e = firstError(json) ?: "no claimCommunityPoints in the answer"
            return ClaimResult(Outcome.FAILED, e, false, isStoredMissing(e))
        }
        val reason = text(node.optJSONObject("error"), "code")
        if (reason != null) {
            return if (reason == "NOT_FOUND") ClaimResult(Outcome.GONE, reason) else ClaimResult(Outcome.REFUSED, reason)
        }
        return if (node.optJSONObject("claim") != null) ClaimResult(Outcome.CLAIMED, "")
        else ClaimResult(Outcome.FAILED, "neither claim nor error in the answer")
    }

    /**
     * Which channels the player is on. [active] holds one entry per player that is playing or
     * buffering: its channel when its stream address was readable, "" when it was not (Twitch
     * often starts a stream with an empty address). [chat] is the channel chat last connected to
     * and [hint] the one Twitch's media session or last stream address names. A player of unknown
     * channel is matched with both, and they are asked about separately when they differ. With no
     * player on, nothing is watched. [sawState] is false while no player has reported a state yet,
     * so a player hook that never fires cannot switch the claiming off.
     */
    fun mainLogins(chat: String?, hint: String?, active: List<String>, sawState: Boolean): List<String> {
        val out = LinkedHashSet<String>()
        if (!sawState) {
            (chat ?: hint)?.let { out.add(it) }
            return out.toList()
        }
        if (active.isEmpty()) return emptyList()
        for (l in active) if (l.isNotEmpty()) out.add(l.lowercase())
        if (active.any { it.isEmpty() }) {
            chat?.let { out.add(it) }
            hint?.let { out.add(it) }
        }
        return out.take(MAX_MAIN)
    }

    class Target(val login: String, val id: String?, val via: String)

    /**
     * The channels to ask about this round: the two-streams panes, then the player's channels.
     * [known] is the id Twitch's own answers gave per login.
     */
    fun targets(panes: Map<String, String>, mains: List<String>, chatId: String?, chatLogin: String?, known: Map<String, String>): List<Target> {
        val out = LinkedHashMap<String, Target>()
        for ((login, id) in panes) out[login] = Target(login, id, "pane")
        for (m in mains) {
            if (m in out) continue
            val id = known[m] ?: if (m == chatLogin) chatId else null
            out[m] = Target(m, id, "player")
        }
        return out.values.toList()
    }

    /** Wait before asking again after [fails] failures in a row: double each time, up to a minute. */
    fun backoff(fails: Int, base: Long): Long {
        if (fails <= 0) return base
        return minOf(base shl minOf(fails, 10), BACKOFF_MAX_MS)
    }

    class Push(val claimId: String, val channelId: String, val userId: String?)

    /** The inner message of a "claim-available" event on the points topic, or null for any other message. */
    fun parsePush(message: String): Push? {
        val o = runCatching { JSONObject(message) }.getOrNull() ?: return null
        if (o.optString("type") != "claim-available") return null
        val claim = o.optJSONObject("data")?.optJSONObject("claim") ?: return null
        val id = text(claim, "id") ?: return null
        val channel = text(claim, "channel_id") ?: return null
        return Push(id, channel, text(claim, "user_id"))
    }

    /** The account id from the values Twitch keeps for it (a string, an int, or missing): the first real one, else "". */
    fun accountId(vararg values: Any?): String {
        for (v in values) {
            val s = v?.toString()?.trim().orEmpty()
            if (s.isNotEmpty() && s != "0" && s != "null" && s.all { it.isDigit() }) return s
        }
        return ""
    }

    const val CURRENT_USER_QUERY = "query { currentUser { id } }"

    /** The id out of a currentUser answer, or "". */
    fun parseCurrentUser(code: Int, body: String?): String {
        if (code !in 200..299) return ""
        val id = runCatching { JSONObject(body ?: "").optJSONObject("data")?.optJSONObject("currentUser")?.opt("id") }.getOrNull()
        return accountId(id)
    }

    /** Which form of a query to send: Twitch's stored one by hash, or the full text. */
    class QueryMode {
        @Volatile var persisted = true
            private set
        private var plainFails = 0

        /** The gateway no longer knows the hash. True the first time, when the full text takes over. */
        @Synchronized fun storedMissing(): Boolean {
            if (!persisted) return false
            persisted = false
            plainFails = 0
            return true
        }

        /** The full text was refused. True after several in a row, when the hash gets another try. */
        @Synchronized fun plainRefused(): Boolean {
            if (persisted) return false
            if (++plainFails < 3) return false
            persisted = true
            plainFails = 0
            return true
        }

        @Synchronized fun worked() { plainFails = 0 }
    }

    /** Claims already handled, in flight or given up on, so a push and a poll cannot both send one. */
    class ClaimBook(private val keep: Int = 64) {
        private val finished = LinkedHashSet<String>()
        private val running = HashSet<String>()
        private val tries = HashMap<String, Int>()

        /** False when [claimId] is done, being sent right now, or out of tries. */
        @Synchronized fun begin(claimId: String): Boolean {
            if (claimId in finished || claimId in running) return false
            if ((tries[claimId] ?: 0) >= MAX_TRIES) return false
            running.add(claimId)
            return true
        }

        /** [done] ends it for good; [counts] charges a try (a dead connection does not). True when this was the last try. */
        @Synchronized fun end(claimId: String, done: Boolean, counts: Boolean): Boolean {
            running.remove(claimId)
            if (done) {
                finished.add(claimId)
                tries.remove(claimId)
                while (finished.size > keep) finished.remove(finished.first())
                return false
            }
            if (!counts) return false
            val n = (tries[claimId] ?: 0) + 1
            tries[claimId] = n
            if (tries.size > keep) tries.remove(tries.keys.first())
            return n >= MAX_TRIES
        }
    }
}
