package tv.purple.xp

import org.json.JSONObject
import java.net.URLEncoder

/**
 * The calls behind going back in a live stream, the way Twitch's website does it for subscribers
 * and Turbo users: Twitch names a recording of the stream that is still being made (the "DVR"
 * video) for viewers it allows, and the player plays that recording from a point in the past.
 *
 * Who may is the website's own rule: a signed-in viewer, on an Affiliate or Partner channel, with
 * Turbo or a subscription that takes the ads away. Twitch names the recording for nearly everyone,
 * so the rule is checked here before going back is offered. Kept free of Android for the tests.
 */
object RewindWire {

    /**
     * The website's two questions in one (DVRAvailabilityQuery and DVRVideoIDQuery, for a signed-in
     * viewer), plus when the stream began.
     */
    const val DVR_QUERY = "query DVRVideoIDQuery(\$channelLogin: String!) { user(login: \$channelLogin) { id " +
        "roles { isPartner isAffiliate } self { subscriptionBenefit { id product { id hasAdFree } } } " +
        "channel { id self { id dvr { vodID } } } stream { id createdAt } } " +
        "currentUser { id turboStatus { hasActiveTurbo } } }"

    /** The app's own pass for a recording (VodAccessTokenQuery, the same in 31.1.2 and 31.7.0). */
    const val VOD_TOKEN_QUERY = "query VodAccessTokenQuery(\$vodId: ID!, \$params: PlaybackAccessTokenParams!) { " +
        "videoPlaybackAccessToken(id: \$vodId, params: \$params) { signature value } }"

    fun dvrBody(login: String): String = JSONObject()
        .put("operationName", "DVRVideoIDQuery")
        .put("query", DVR_QUERY)
        .put("variables", JSONObject().put("channelLogin", login.trim().lowercase()))
        .toString()

    /**
     * [vodId] is the recording to go back in, null when there is none or the viewer may not.
     * [why] says what is missing when it is null: "recording", "channel" (not Affiliate or
     * Partner) or "viewer" (no Turbo and no ad-free subscription).
     */
    data class Dvr(val vodId: String?, val channelId: String?, val streamStartMs: Long?, val why: String? = null,
                   val turbo: Boolean = false, val adFreeSub: Boolean = false)

    fun parseDvr(json: String?): Dvr? {
        val data = json?.let { runCatching { JSONObject(it) }.getOrNull() }?.opt("data") as? JSONObject ?: return null
        val user = data.opt("user") as? JSONObject ?: return Dvr(null, null, null, "recording")
        val channelId = idOf(user, "id")
        val start = (user.opt("stream") as? JSONObject)?.let { str(it, "createdAt") }
            ?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() }
        val vod = (user.opt("channel") as? JSONObject)?.opt("self").let { it as? JSONObject }
            ?.opt("dvr").let { it as? JSONObject }?.let { idOf(it, "vodID") }
            ?: return Dvr(null, channelId, start, "recording")
        val roles = user.opt("roles") as? JSONObject
        if (roles?.opt("isAffiliate") != true && roles?.opt("isPartner") != true) return Dvr(null, channelId, start, "channel")
        val turbo = (data.opt("currentUser") as? JSONObject)?.opt("turboStatus").let { it as? JSONObject }?.opt("hasActiveTurbo") == true
        val adFree = (user.opt("self") as? JSONObject)?.opt("subscriptionBenefit").let { it as? JSONObject }
            ?.opt("product").let { it as? JSONObject }?.opt("hasAdFree") == true
        if (!turbo && !adFree) return Dvr(null, channelId, start, "viewer")
        return Dvr(vod, channelId, start, turbo = turbo, adFreeSub = adFree)
    }

    fun vodTokenBody(vodId: String): String = JSONObject()
        .put("operationName", "VodAccessTokenQuery")
        .put("query", VOD_TOKEN_QUERY)
        .put("variables", JSONObject().put("vodId", vodId)
            .put("params", JSONObject().put("platform", "android").put("playerType", "mobile_player")))
        .toString()

    /** The pass (value, signature), or null when Twitch gave none. */
    fun parseVodToken(json: String?): Pair<String, String>? {
        val t = json?.let { runCatching { JSONObject(it) }.getOrNull() }?.opt("data").let { it as? JSONObject }
            ?.opt("videoPlaybackAccessToken") as? JSONObject ?: return null
        val v = str(t, "value") ?: return null
        val s = str(t, "signature") ?: return null
        return v to s
    }

    /**
     * The recording's address, built the way the app builds its own for a past broadcast:
     * usher's vod path with the pass as nauth and nauthsig. [backend] is the player_backend value
     * Twitch's own live address carries, when known.
     */
    fun vodUrl(vodId: String, value: String, sig: String, nowMs: Long, backend: String?): String {
        val q = arrayListOf(
            "nauth=" + enc(value), "nauthsig=" + enc(sig),
            "player_backend=" + enc(backend ?: "mediaplayer"), "cache_buster=$nowMs",
            "allow_source=true", "allow_audio_only=true",
        )
        return "https://usher.ttvnw.net/vod/" + enc(vodId) + ".m3u8?" + q.joinToString("&")
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun idOf(o: JSONObject, k: String): String? = when (val v = o.opt(k)) {
        is String -> v.takeIf { it.isNotEmpty() && it != "null" }
        is Number -> v.toLong().toString()
        else -> null
    }

    // org.json on Android turns a JSON null into the text "null" through optString.
    private fun str(o: JSONObject, k: String): String? = (o.opt(k) as? String)?.takeIf { it.isNotEmpty() }
}
