package tv.purple.xp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RewardCallsTest {

    private fun ask(op: RewardCalls.Op, input: JSONObject, withQuery: Boolean = false) = JSONObject(RewardCalls.body(op, input, withQuery))

    @Test fun everyKindHasItsFlow() {
        val k = RewardCalls.Kind.values()
        assertEquals(RewardCalls.Kind.CUSTOM, RewardCalls.kindOf(true, false, "CUSTOM_REWARD"))
        assertEquals(RewardCalls.Kind.CUSTOM_TEXT, RewardCalls.kindOf(true, true, "CUSTOM_REWARD"))
        assertEquals(RewardCalls.Kind.SUB_MODE_MESSAGE, RewardCalls.kindOf(false, false, "SINGLE_MESSAGE_BYPASS_SUB_MODE"))
        assertEquals(RewardCalls.Kind.HIGHLIGHT, RewardCalls.kindOf(false, false, "SEND_HIGHLIGHTED_MESSAGE"))
        assertEquals(RewardCalls.Kind.RANDOM_EMOTE, RewardCalls.kindOf(false, false, "RANDOM_SUB_EMOTE_UNLOCK"))
        assertEquals(RewardCalls.Kind.CHOSEN_EMOTE, RewardCalls.kindOf(false, false, "CHOSEN_SUB_EMOTE_UNLOCK"))
        assertEquals(RewardCalls.Kind.MODIFIED_EMOTE, RewardCalls.kindOf(false, false, "CHOSEN_MODIFIED_SUB_EMOTE_UNLOCK"))
        assertEquals(RewardCalls.Kind.OTHER, RewardCalls.kindOf(false, false, "APRIL_FOOLS"))
        assertNull(RewardCalls.opOf(RewardCalls.Kind.OTHER))
        for (kind in k) if (kind != RewardCalls.Kind.OTHER) assertTrue(RewardCalls.opOf(kind) != null)
    }

    @Test fun textKindsAskForText() {
        assertTrue(RewardCalls.needsText(RewardCalls.Kind.HIGHLIGHT))
        assertTrue(RewardCalls.needsText(RewardCalls.Kind.SUB_MODE_MESSAGE))
        assertTrue(RewardCalls.needsText(RewardCalls.Kind.CUSTOM_TEXT))
        assertFalse(RewardCalls.needsText(RewardCalls.Kind.CUSTOM))
        assertFalse(RewardCalls.needsText(RewardCalls.Kind.RANDOM_EMOTE))
    }

    @Test fun customRewardWithoutTextLeavesTextOut() {
        val o = ask(RewardCalls.CUSTOM, RewardCalls.customInput("42", 500, "r-1", "Hydrate", "tx-1", "Drink", null, "POINTS", null))
        assertEquals("RedeemCommunityPointsCustomReward", o.getString("operationName"))
        val input = o.getJSONObject("variables").getJSONObject("input")
        assertEquals("42", input.getString("channelID"))
        assertEquals(500, input.getInt("cost"))
        assertEquals("r-1", input.getString("rewardID"))
        assertEquals("Hydrate", input.getString("title"))
        assertEquals("tx-1", input.getString("transactionID"))
        assertEquals("Drink", input.getString("prompt"))
        assertEquals("POINTS", input.getString("pricingType"))
        assertFalse(input.has("textInput"))
        assertFalse(input.has("bitsCost"))
    }

    @Test fun customRewardWithTextCarriesIt() {
        val input = RewardCalls.customInput("42", 100, "r-2", "Say hi", "tx-2", null, "hello there", null, null)
        assertEquals("hello there", input.getString("textInput"))
        assertFalse(input.has("prompt"))
        assertFalse(input.has("pricingType"))
    }

    @Test fun bitsRewardCostsNoPoints() {
        val input = RewardCalls.customInput("42", 300, "r-3", "Big", "tx-3", null, null, "BITS", 300)
        assertEquals(0, input.getInt("cost"))
        assertEquals("BITS", input.getString("pricingType"))
        assertEquals(300, input.getInt("bitsCost"))
    }

    @Test fun messageRewardsSendTheMessage() {
        for (op in listOf(RewardCalls.SUB_MODE, RewardCalls.HIGHLIGHT)) {
            val input = ask(op, RewardCalls.messageInput("7", 4000, "hi chat", "tx-4")).getJSONObject("variables").getJSONObject("input")
            assertEquals("7", input.getString("channelID"))
            assertEquals(4000, input.getInt("cost"))
            assertEquals("hi chat", input.getString("message"))
            assertEquals("tx-4", input.getString("transactionID"))
            assertEquals(4, input.length())
        }
    }

    @Test fun emoteRewardsHaveTheirOwnInputs() {
        val random = RewardCalls.randomInput("7", 1500, "tx-5")
        assertEquals(3, random.length())
        assertEquals(1500, random.getInt("cost"))
        val chosen = RewardCalls.emoteInput("7", 2000, "emotesv2_abc", "tx-6")
        assertEquals("emotesv2_abc", chosen.getString("emoteID"))
        assertEquals(4, chosen.length())
    }

    @Test fun bodyAsksByHashFirstThenWithTheText() {
        val first = ask(RewardCalls.RANDOM_EMOTE, RewardCalls.randomInput("7", 1, "t"))
        val hash = first.getJSONObject("extensions").getJSONObject("persistedQuery")
        assertEquals(1, hash.getInt("version"))
        assertEquals("8f9f823efab2952ac713c645e728335d9e68d82e07ce211067373b14602ca1e3", hash.getString("sha256Hash"))
        assertFalse(first.has("query"))
        val again = ask(RewardCalls.RANDOM_EMOTE, RewardCalls.randomInput("7", 1, "t"), true)
        assertTrue(again.getString("query").startsWith("mutation UnlockRandomSubscriberEmoteMutation(\$input: UnlockRandomSubscriberEmoteInput!)"))
    }

    @Test fun everyMutationNamesItsOwnInputAndField() {
        for (op in listOf(RewardCalls.CUSTOM, RewardCalls.SUB_MODE, RewardCalls.HIGHLIGHT, RewardCalls.RANDOM_EMOTE, RewardCalls.CHOSEN_EMOTE, RewardCalls.MODIFIED_EMOTE)) {
            assertTrue(op.query.startsWith("mutation ${op.name}("))
            assertTrue(op.query.contains("${op.field}(input: \$input)"))
            assertEquals(64, op.hash.length)
        }
    }

    @Test fun readsASpentAnswer() {
        val a = RewardCalls.parse(RewardCalls.CHOSEN_EMOTE, """{"data":{"unlockChosenSubscriberEmote":{"balance":1200,"error":null}}}""")
        assertEquals(1200, (a as RewardCalls.Answer.Done).balance)
        val b = RewardCalls.parse(RewardCalls.CUSTOM, """{"data":{"redeemCommunityPointsCustomReward":{"redemption":{"id":"x"},"error":null}}}""")
        assertNull((b as RewardCalls.Answer.Done).balance)
    }

    @Test fun readsARefusal() {
        val a = RewardCalls.parse(RewardCalls.HIGHLIGHT, """{"data":{"sendHighlightedChatMessage":{"error":{"code":"NOT_ENOUGH_POINTS"}}}}""")
        assertEquals("NOT_ENOUGH_POINTS", (a as RewardCalls.Answer.Refused).code)
        assertEquals("Not enough points", RewardCalls.refusal(a.code))
    }

    @Test fun anUnknownCodeStillGetsAMessage() {
        assertEquals("Could not redeem this", RewardCalls.refusal("SOMETHING_NEW"))
    }

    @Test fun unknownHashAsksAgainWithTheText() {
        val a = RewardCalls.parse(RewardCalls.CUSTOM, """{"errors":[{"message":"PersistedQueryNotFound"}]}""")
        assertTrue(a is RewardCalls.Answer.NeedsQuery)
    }

    @Test fun otherErrorsAreFailures() {
        val a = RewardCalls.parse(RewardCalls.CUSTOM, """{"errors":[{"message":"service timeout"}]}""")
        assertEquals("service timeout", (a as RewardCalls.Answer.Failed).why)
    }

    @Test fun noUsableAnswerIsNotKnownToHaveFailed() {
        assertTrue(RewardCalls.parse(RewardCalls.CUSTOM, null) is RewardCalls.Answer.Unknown)
        assertTrue(RewardCalls.parse(RewardCalls.CUSTOM, "") is RewardCalls.Answer.Unknown)
        assertTrue(RewardCalls.parse(RewardCalls.CUSTOM, "<html>") is RewardCalls.Answer.Unknown)
        assertTrue(RewardCalls.parse(RewardCalls.CUSTOM, """{"data":{}}""") is RewardCalls.Answer.Unknown)
    }

    private fun state(kind: RewardCalls.Kind, cost: Int = 100, balance: Int? = 500, free: Boolean = false, now: Long = 1_700_000_000_000L,
                      paused: Boolean = false, inStock: Boolean = true, ends: String? = null, subscribed: Boolean = false,
                      subsOnly: Boolean? = null, left: Int? = null, enabled: Boolean = true, points: Boolean = true) =
        RewardCalls.State(kind, cost, points, balance, free, enabled, paused, inStock, ends, subscribed, subsOnly, left, now)

    @Test fun anAffordableRewardHasNoProblem() {
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CUSTOM)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, cost = 500, balance = 500)))
    }

    @Test fun tooFewPointsIsAProblemUnlessItIsFree() {
        assertEquals("Not enough points", RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, cost = 600)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, cost = 600, free = true)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, cost = 600, balance = null)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, cost = 600, points = false)))
    }

    @Test fun pausedAndOutOfStockRewardsAreRefused() {
        assertEquals("This reward is paused", RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, paused = true)))
        assertEquals("This reward is out of stock", RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, inStock = false)))
        assertEquals("This reward is out of stock", RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, inStock = false, ends = "2099-01-01T00:00:00Z")))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, inStock = false, ends = "2001-01-01T00:00:00Z")))
        assertEquals("This reward is turned off", RewardCalls.problem(state(RewardCalls.Kind.CUSTOM, enabled = false)))
    }

    @Test fun subOnlyMessageNeedsSubOnlyChatAndNoSubscription() {
        assertEquals("Sub-only mode is not on in this chat", RewardCalls.problem(state(RewardCalls.Kind.SUB_MODE_MESSAGE, subsOnly = false)))
        assertEquals("You are subscribed, so you can chat in sub-only mode", RewardCalls.problem(state(RewardCalls.Kind.SUB_MODE_MESSAGE, subscribed = true)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.SUB_MODE_MESSAGE, subsOnly = true)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.SUB_MODE_MESSAGE)))
    }

    @Test fun emoteRewardsNeedAnEmoteToUnlock() {
        assertEquals("There is no emote left to unlock here", RewardCalls.problem(state(RewardCalls.Kind.CHOSEN_EMOTE, left = 0)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.CHOSEN_EMOTE, left = 3)))
        assertEquals("Subscribers already have this channel's emotes", RewardCalls.problem(state(RewardCalls.Kind.RANDOM_EMOTE, subscribed = true)))
        assertNull(RewardCalls.problem(state(RewardCalls.Kind.MODIFIED_EMOTE, subscribed = true, left = 2)))
    }

    @Test fun otherRewardsAreNotRedeemedHere() {
        assertEquals("This reward can not be redeemed here", RewardCalls.problem(state(RewardCalls.Kind.OTHER)))
    }

    @Test fun transactionIdsAreFreshEachTime() {
        assertTrue(RewardCalls.newTransactionId() != RewardCalls.newTransactionId())
        assertEquals(36, RewardCalls.newTransactionId().length)
    }
}
