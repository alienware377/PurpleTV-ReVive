package tv.purple.xp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DualBitsTest {

    private val known = DualBitsWire.DEFAULT_PREFIXES + "customprefix"

    @Test fun cheerBodyIsTwitchsOwnMutation() {
        val o = JSONObject(DualBitsWire.cheerBody(100, "Cheer100 hello", "12345", "tx-1"))
        assertEquals("SendCheerMutation", o.getString("operationName"))
        assertEquals("mutation SendCheerMutation(\$input: SendCheerInput!) { sendCheer(input: \$input) { validationError { code } } }",
            o.getString("query"))
        val input = o.getJSONObject("variables").getJSONObject("input")
        assertEquals(100, input.getInt("bits"))
        assertEquals("Cheer100 hello", input.getString("content"))
        assertEquals("tx-1", input.getString("id"))
        assertEquals("12345", input.getString("targetID"))
        assertEquals(4, input.length())
    }

    @Test fun cheerBodyKeepsOddTextIntact() {
        val text = "Cheer5 \"quoted\" é中\n\\ done"
        val input = JSONObject(DualBitsWire.cheerBody(5, text, "9", "t")).getJSONObject("variables").getJSONObject("input")
        assertEquals(text, input.getString("content"))
    }

    @Test fun findsCheermoteWordsAndAddsThemUp() {
        val c = DualBitsWire.cheers("Cheer100 nice kappa50 cheer1", known)
        assertEquals(3, c.count)
        assertEquals(151, c.bits)
    }

    @Test fun prefixIsMatchedWithoutCase() {
        assertEquals(25, DualBitsWire.cheers("CUSTOMPREFIX25", known).bits)
    }

    @Test fun onlyWholeWordsWithAKnownPrefixCount() {
        assertEquals(0, DualBitsWire.cheers("hello world", known).count)
        assertEquals(0, DualBitsWire.cheers("Cheer100hello", known).count)
        assertEquals(0, DualBitsWire.cheers("100", known).count)
        assertEquals(0, DualBitsWire.cheers("Cheer", known).count)
        assertEquals(0, DualBitsWire.cheers("notaprefix100", known).count)
        assertEquals(0, DualBitsWire.cheers("Cheer-100", known).count)
    }

    @Test fun prefixesMayStartWithADigit() {
        assertEquals(10, DualBitsWire.cheers("4Head10", known).bits)
    }

    @Test fun zeroAndHugeAmounts() {
        val zero = DualBitsWire.cheers("Cheer0", known)
        assertEquals(1, zero.count)
        assertEquals(0, zero.bits)
        // Too big for a number: Twitch does not read it as a cheer either.
        assertEquals(0, DualBitsWire.cheers("Cheer99999999999999", known).count)
        assertEquals(Int.MAX_VALUE, DualBitsWire.cheers("Cheer2000000000 Cheer2000000000", known).bits)
    }

    @Test fun anyWhitespaceSeparatesWords() {
        assertEquals(2, DualBitsWire.cheers("  Cheer1\tCheer2\n ", known).count)
    }

    @Test fun readsCheerSettings() {
        val json = """{"data":{"user":{"cheer":{"settings":{"cheerMinimumBits":10,"emoteMinimumBits":100}}}}}"""
        assertEquals(DualBitsWire.Info(true, 10, 100), DualBitsWire.parseSettings(json))
    }

    @Test fun aChannelWithoutCheerSettingsIsNotEligible() {
        assertEquals(false, DualBitsWire.parseSettings("""{"data":{"user":{"cheer":null}}}""")!!.eligible)
        assertEquals(false, DualBitsWire.parseSettings("""{"data":{"user":{"cheer":{"settings":null}}}}""")!!.eligible)
    }

    @Test fun noAnswerIsNotAnAnswer() {
        assertNull(DualBitsWire.parseSettings(null))
        assertNull(DualBitsWire.parseSettings("nope"))
        assertNull(DualBitsWire.parseSettings("""{"data":{"user":null}}"""))
        assertNull(DualBitsWire.parseSettings("""{"errors":[{"message":"x"}]}"""))
    }

    @Test fun readsPrefixesAndSkipsDisplayOnly() {
        val json = """{"data":{"user":{"cheer":{"cheerGroups":[
            {"nodes":[{"prefix":"Cheer","type":"GLOBAL_FIRST_PARTY"},{"prefix":"Anon","type":"DISPLAY_ONLY"}]},
            {"nodes":[{"prefix":"MyChan","type":"CUSTOM"},{"prefix":null,"type":"CUSTOM"}]}]}}}}"""
        assertEquals(setOf("cheer", "mychan"), DualBitsWire.parsePrefixes(json))
    }

    @Test fun addsTwitchsOwnCheermotesToTheChannels() {
        val json = """{"data":{"cheerConfig":{"groups":[{"nodes":[{"prefix":"Cheer","type":"DEFAULT"},{"prefix":"Scoops","type":"DISPLAY_ONLY"}]}]},
            "user":{"cheer":{"cheerGroups":[{"nodes":[{"prefix":"Charity","type":"DISPLAY_ONLY"},{"prefix":"MyChan","type":"CUSTOM"}]}]}}}}"""
        assertEquals(setOf("cheer", "mychan"), DualBitsWire.parsePrefixes(json))
    }

    @Test fun readsTheBalance() {
        assertEquals(1234L, DualBitsWire.parseBalance("""{"data":{"currentUser":{"bitsBalance":1234}}}"""))
        assertNull(DualBitsWire.parseBalance("""{"data":{"currentUser":null}}"""))
        assertNull(DualBitsWire.parseBalance("{}"))
    }

    @Test fun anAcceptedCheerHasNoValidationError() {
        assertTrue(DualBitsWire.parseCheer("""{"data":{"sendCheer":{"validationError":null}}}""") is DualBitsWire.Outcome.Sent)
    }

    @Test fun aRefusedCheerNamesItsCode() {
        val out = DualBitsWire.parseCheer("""{"data":{"sendCheer":{"validationError":{"code":"INSUFFICIENT_BALANCE"}}}}""")
        assertEquals("INSUFFICIENT_BALANCE", (out as DualBitsWire.Outcome.Rejected).code)
    }

    @Test fun anythingElseIsUnknownNeverSent() {
        for (json in listOf(null, "", "nope", "{}", """{"data":null}""", """{"data":{"sendCheer":null}}""",
            """{"errors":[{"message":"service error"}],"data":null}""")) {
            assertTrue("for $json", DualBitsWire.parseCheer(json) is DualBitsWire.Outcome.Unknown)
        }
        val e = DualBitsWire.parseCheer("""{"errors":[{"message":"service error"}],"data":null}""") as DualBitsWire.Outcome.Unknown
        assertEquals("service error", e.why)
    }

    @Test fun everyCodeHasAReason() {
        val codes = listOf("AMOUNT_BELOW_MIN_BITS", "AMOUNT_BELOW_MIN_BITS_TO_PIN", "ANONYMOUS_CHEERMOTE_NOT_ALLOWED", "AUTO_MOD_MESSAGE",
            "AUTO_MOD_PENDING", "CHANNEL_BLOCKED_TERMS", "CHANNEL_INELIGIBLE", "EMOTE_AMOUNT_BELOW_MIN_BITS", "INSUFFICIENT_BALANCE",
            "INVALID_ANONYMOUS_MESSAGE", "INVALID_BITS_AMOUNT", "INVALID_BITS_MESSAGE", "INVALID_EVENT_ID", "MESSAGE_LENGTH_EXCEEDED",
            "PINNED_CHEERS_DISABLED", "REQUEST_THROTTLED", "TOO_LARGE_BITS_EMOTE", "TOO_LARGE_CHEER", "UNKNOWN", "USER_BANNED",
            "USER_HAS_CONSEQUENCE", "USER_INELIGIBLE", "USER_SUSPENDED", "ZALGO_MESSAGE")
        for (c in codes) assertTrue(c, DualBitsWire.reason(c).isNotBlank())
        assertEquals("Not enough bits", DualBitsWire.reason("INSUFFICIENT_BALANCE"))
        assertNotNull(DualBitsWire.reason("SOMETHING_NEW"))
        assertFalse(DualBitsWire.reason("SOMETHING_NEW").contains("SOMETHING"))
    }

    @Test fun queriesCarryTheChannel() {
        assertEquals("77", JSONObject(DualBitsWire.settingsBody("77")).getJSONObject("variables").getString("channelId"))
        assertEquals("77", JSONObject(DualBitsWire.prefixBody("77")).getJSONObject("variables").getString("channelId"))
        assertEquals(0, JSONObject(DualBitsWire.balanceBody()).getJSONObject("variables").length())
    }
}
