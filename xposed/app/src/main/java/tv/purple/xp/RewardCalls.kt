package tv.purple.xp

import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * The calls behind Twitch's channel point rewards, as the app sends them: one GraphQL mutation per
 * kind of reward, each with its own input. The query texts and hashes are the ones in the app (the
 * same in 31.1.2 and 31.7.0). Nothing here touches Android, so the bodies and the answers are tested
 * on their own; [DualRedeem] shows the confirm sheet and sends them.
 */
object RewardCalls {

    enum class Kind { CUSTOM, CUSTOM_TEXT, SUB_MODE_MESSAGE, HIGHLIGHT, RANDOM_EMOTE, CHOSEN_EMOTE, MODIFIED_EMOTE, OTHER }

    class Op(val name: String, val field: String, val hash: String, val query: String)

    val CUSTOM = Op("RedeemCommunityPointsCustomReward", "redeemCommunityPointsCustomReward",
        "cd1d2b71be31734c1f06aa6cdb13a9185abf056174f6ee5d7ea8b2e5a68bf625",
        "mutation RedeemCommunityPointsCustomReward(\$input: RedeemCommunityPointsCustomRewardInput!) { redeemCommunityPointsCustomReward(input: \$input) { redemption { id } error { code } } }")
    val SUB_MODE = Op("SendChatMessageThroughSubscriberModeMutation", "sendChatMessageThroughSubscriberMode",
        "c693432ccd5aa35548b9890e8590bc93824d67c8432ad1548332e1c168decb91",
        "mutation SendChatMessageThroughSubscriberModeMutation(\$input: SendChatMessageThroughSubscriberModeInput!) { sendChatMessageThroughSubscriberMode(input: \$input) { error { code } } }")
    val HIGHLIGHT = Op("SendHighlightedMessageMutation", "sendHighlightedChatMessage",
        "9f1b1e06e52d036aea00d4d350b0254801af507fcb57c6b272c9eb652d7aa676",
        "mutation SendHighlightedMessageMutation(\$input: SendHighlightedChatMessageInput!) { sendHighlightedChatMessage(input: \$input) { error { code } } }")
    val RANDOM_EMOTE = Op("UnlockRandomSubscriberEmoteMutation", "unlockRandomSubscriberEmote",
        "8f9f823efab2952ac713c645e728335d9e68d82e07ce211067373b14602ca1e3",
        "mutation UnlockRandomSubscriberEmoteMutation(\$input: UnlockRandomSubscriberEmoteInput!) { unlockRandomSubscriberEmote(input: \$input) { balance emote { __typename ...CommunityPointsEmoteFragment } error { code } } }  fragment CommunityPointsEmoteFragment on CommunityPointsEmote { id token }")
    val CHOSEN_EMOTE = Op("UnlockChosenSubscriberEmoteMutation", "unlockChosenSubscriberEmote",
        "1579d96f4543d8b5afa86f4b20422b67c4d6c566430e831fc1297dd88c4805c4",
        "mutation UnlockChosenSubscriberEmoteMutation(\$input: UnlockChosenSubscriberEmoteInput!) { unlockChosenSubscriberEmote(input: \$input) { balance error { code } } }")
    val MODIFIED_EMOTE = Op("UnlockModifiedSubscriberEmoteMutation", "unlockChosenModifiedSubscriberEmote",
        "0a1b06cd0139b293af923ff38fd8657f17e4244f0404650eff802e4e5ea0ac82",
        "mutation UnlockModifiedSubscriberEmoteMutation(\$input: UnlockChosenModifiedSubscriberEmoteInput!) { unlockChosenModifiedSubscriberEmote(input: \$input) { balance error { code } } }")

    fun opOf(kind: Kind): Op? = when (kind) {
        Kind.CUSTOM, Kind.CUSTOM_TEXT -> CUSTOM
        Kind.SUB_MODE_MESSAGE -> SUB_MODE
        Kind.HIGHLIGHT -> HIGHLIGHT
        Kind.RANDOM_EMOTE -> RANDOM_EMOTE
        Kind.CHOSEN_EMOTE -> CHOSEN_EMOTE
        Kind.MODIFIED_EMOTE -> MODIFIED_EMOTE
        Kind.OTHER -> null
    }

    /**
     * Which of the app's flows a reward takes. [custom] is a streamer made reward; the others are
     * Twitch's own, told apart by the name of their CommunityPointsRewardType.
     */
    fun kindOf(custom: Boolean, needsText: Boolean, type: String?): Kind {
        if (custom) return if (needsText) Kind.CUSTOM_TEXT else Kind.CUSTOM
        return when (type) {
            "SINGLE_MESSAGE_BYPASS_SUB_MODE" -> Kind.SUB_MODE_MESSAGE
            "SEND_HIGHLIGHTED_MESSAGE" -> Kind.HIGHLIGHT
            "RANDOM_SUB_EMOTE_UNLOCK" -> Kind.RANDOM_EMOTE
            "CHOSEN_SUB_EMOTE_UNLOCK" -> Kind.CHOSEN_EMOTE
            "CHOSEN_MODIFIED_SUB_EMOTE_UNLOCK" -> Kind.MODIFIED_EMOTE
            else -> Kind.OTHER
        }
    }

    fun needsText(kind: Kind) = kind == Kind.CUSTOM_TEXT || kind == Kind.SUB_MODE_MESSAGE || kind == Kind.HIGHLIGHT

    fun newTransactionId(): String = UUID.randomUUID().toString()

    // ---- inputs, with the names the app's own input classes use ----

    /** A streamer's reward. [pricing] is "POINTS" or "BITS" or null; a bits reward costs no points. */
    fun customInput(channelId: String, cost: Int, rewardId: String, title: String, tx: String,
                    prompt: String?, text: String?, pricing: String?, bitsCost: Int?): JSONObject {
        val bits = pricing == "BITS"
        val o = JSONObject()
            .put("channelID", channelId)
            .put("cost", if (bits) 0 else cost)
            .put("rewardID", rewardId)
            .put("title", title)
            .put("transactionID", tx)
        if (prompt != null) o.put("prompt", prompt)
        if (text != null) o.put("textInput", text)
        if (pricing != null) o.put("pricingType", pricing)
        if (bits && bitsCost != null) o.put("bitsCost", bitsCost)
        return o
    }

    fun messageInput(channelId: String, cost: Int, message: String, tx: String): JSONObject =
        JSONObject().put("channelID", channelId).put("cost", cost).put("message", message).put("transactionID", tx)

    fun randomInput(channelId: String, cost: Int, tx: String): JSONObject =
        JSONObject().put("channelID", channelId).put("cost", cost).put("transactionID", tx)

    fun emoteInput(channelId: String, cost: Int, emoteId: String, tx: String): JSONObject =
        JSONObject().put("channelID", channelId).put("cost", cost).put("emoteID", emoteId).put("transactionID", tx)

    /**
     * The request body: the persisted query hash alone, the way the app asks first. When the gateway
     * does not know the hash ([Answer.NeedsQuery]) the same request goes again with the text.
     */
    fun body(op: Op, input: JSONObject, withQuery: Boolean = false): String {
        val o = JSONObject()
            .put("operationName", op.name)
            .put("variables", JSONObject().put("input", input))
            .put("extensions", JSONObject().put("persistedQuery", JSONObject().put("version", 1).put("sha256Hash", op.hash)))
        if (withQuery) o.put("query", op.query)
        return o.toString()
    }

    // ---- the answer ----

    sealed class Answer {
        /** Spent. [balance] is what the unlock mutations report back, null for the others. */
        class Done(val balance: Int?) : Answer()
        /** Twitch said no, with its error code. */
        class Refused(val code: String) : Answer()
        /** The gateway wants the query text with the hash. */
        object NeedsQuery : Answer()
        /** The gateway answered, but not with an outcome: [why] is its first error. */
        class Failed(val why: String) : Answer()
        /** No usable answer at all, so it is not known whether the points were spent. */
        object Unknown : Answer()
    }

    fun parse(op: Op, response: String?): Answer {
        if (response.isNullOrBlank()) return Answer.Unknown
        val json = runCatching { JSONObject(response) }.getOrNull() ?: return Answer.Unknown
        val errors = json.optJSONArray("errors")
        if (errors != null && errors.length() > 0) {
            val msg = errors.optJSONObject(0)?.optString("message").orEmpty()
            return if (msg.contains("PersistedQueryNotFound", ignoreCase = true)) Answer.NeedsQuery else Answer.Failed(msg)
        }
        val node = json.optJSONObject("data")?.optJSONObject(op.field) ?: return Answer.Unknown
        val code = node.optJSONObject("error")?.optString("code").orEmpty()
        if (code.isNotEmpty()) return Answer.Refused(code)
        val balance = if (node.has("balance") && !node.isNull("balance")) node.optInt("balance", -1).takeIf { it >= 0 } else null
        return Answer.Done(balance)
    }

    /** The words for a refusal. English text, which [I18n] turns into the language in use. */
    fun refusal(code: String): String = when (code) {
        "NOT_ENOUGH_POINTS" -> "Not enough points"
        "NOT_FOUND" -> "This reward is not available any more"
        "FORBIDDEN" -> "You are not allowed to redeem this"
        "DISABLED" -> "This reward is turned off"
        "GLOBAL_COOLDOWN" -> "This reward is cooling down, try again later"
        "MAX_PER_STREAM" -> "This reward is used up for this stream"
        "MAX_PER_USER_PER_STREAM" -> "You have used this reward as often as allowed this stream"
        "STREAM_NOT_LIVE" -> "The channel is not live"
        "USER_BANNED" -> "You are banned in this channel"
        "USER_HAS_CHAT_CONSEQUENCE", "USER_HAS_CHAT_FLC" -> "You can not chat in this channel right now"
        "DUPLICATE_TRANSACTION", "TRANSACTION_IN_PROGRESS" -> "This is already being redeemed, wait a moment"
        "PROPERTIES_MISMATCH" -> "The reward changed, open the list again"
        "MESSAGE_IS_COMMAND" -> "A message can not start with a slash"
        "RESTRICTED_SUSPICIOUS_USER" -> "Twitch has limited this account from redeeming"
        "NOT_CURRENTLY_REDEEMABLE" -> "This can not be redeemed right now"
        "CHANNEL_SETTINGS" -> "This channel does not allow that right now"
        else -> "Could not redeem this"
    }

    // ---- checks before asking ----

    /** What the app knows when a reward is tapped. */
    class State(
        val kind: Kind,
        val cost: Int,
        val pointsReward: Boolean,
        val balance: Int?,
        val canRedeemFree: Boolean,
        val enabled: Boolean = true,
        val paused: Boolean = false,
        val inStock: Boolean = true,
        val cooldownEnds: String? = null,
        val subscribed: Boolean = false,
        val subsOnly: Boolean? = null,
        val emotesLeft: Int? = null,
        val nowMs: Long = System.currentTimeMillis(),
    )

    /** The reason a reward can not be redeemed now, as English text, or null. The same checks the app makes. */
    fun problem(s: State): String? {
        if (s.kind == Kind.OTHER) return "This reward can not be redeemed here"
        if (s.kind == Kind.SUB_MODE_MESSAGE) {
            if (s.subscribed) return "You are subscribed, so you can chat in sub-only mode"
            if (s.subsOnly == false) return "Sub-only mode is not on in this chat"
        }
        if ((s.kind == Kind.RANDOM_EMOTE || s.kind == Kind.CHOSEN_EMOTE) && s.subscribed) return "Subscribers already have this channel's emotes"
        if (s.kind == Kind.RANDOM_EMOTE || s.kind == Kind.CHOSEN_EMOTE || s.kind == Kind.MODIFIED_EMOTE) {
            if (s.emotesLeft != null && s.emotesLeft <= 0) return "There is no emote left to unlock here"
        }
        if (!s.inStock && !cooledDown(s.cooldownEnds, s.nowMs)) return "This reward is out of stock"
        if (s.paused) return "This reward is paused"
        if (!s.enabled) return "This reward is turned off"
        if (s.pointsReward && !s.canRedeemFree && s.balance != null && s.balance < s.cost) return "Not enough points"
        return null
    }

    /** A reward that is out of stock comes back once its cooldown has passed. */
    private fun cooledDown(ends: String?, nowMs: Long): Boolean {
        if (ends.isNullOrBlank()) return false
        val t = runCatching { Instant.parse(ends).toEpochMilli() }.getOrNull() ?: return false
        return nowMs > t
    }
}
