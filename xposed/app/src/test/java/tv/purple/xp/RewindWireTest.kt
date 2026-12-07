package tv.purple.xp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RewindWireTest {

    private fun reply(affiliate: Boolean = true, partner: Boolean = false, turbo: Boolean = false,
                      adFree: Boolean? = null, vod: String? = "123") = """{"data":{
        "user":{"id":"9","roles":{"isPartner":$partner,"isAffiliate":$affiliate},
          "self":{"subscriptionBenefit":${if (adFree == null) "null" else """{"id":"s","product":{"id":"p","hasAdFree":$adFree}}"""}},
          "channel":{"id":"9","self":{"id":"x","dvr":${if (vod == null) "null" else """{"vodID":"$vod"}"""}}},
          "stream":{"id":"st","createdAt":"2026-12-07T01:00:00Z"}},
        "currentUser":{"id":"me","turboStatus":{"hasActiveTurbo":$turbo}}}}"""

    @Test fun turboOnAnAffiliateChannel() {
        val d = RewindWire.parseDvr(reply(turbo = true))!!
        assertEquals("123", d.vodId)
        assertEquals("9", d.channelId)
        assertEquals(java.time.Instant.parse("2026-12-07T01:00:00Z").toEpochMilli(), d.streamStartMs)
    }

    @Test fun adFreeSubscriptionOnAPartnerChannel() {
        assertEquals("123", RewindWire.parseDvr(reply(affiliate = false, partner = true, adFree = true))!!.vodId)
    }

    @Test fun aSubscriptionWithAdsIsNotEnough() {
        val d = RewindWire.parseDvr(reply(adFree = false))!!
        assertNull(d.vodId)
        assertEquals("viewer", d.why)
    }

    @Test fun noSubscriptionNoTurbo() {
        assertEquals("viewer", RewindWire.parseDvr(reply())!!.why)
    }

    @Test fun onlyAffiliateAndPartnerChannels() {
        val d = RewindWire.parseDvr(reply(affiliate = false, partner = false, turbo = true))!!
        assertNull(d.vodId)
        assertEquals("channel", d.why)
    }

    @Test fun noRecording() {
        assertEquals("recording", RewindWire.parseDvr(reply(turbo = true, vod = null))!!.why)
        assertEquals("recording", RewindWire.parseDvr("""{"data":{"user":null}}""")!!.why)
        assertNull(RewindWire.parseDvr("nope"))
    }

    @Test fun recordingAddress() {
        val url = RewindWire.vodUrl("123", "{\"a\":1}", "abc", 5L, "mediaplayer")
        assertTrue(url.startsWith("https://usher.ttvnw.net/vod/123.m3u8?nauth=%7B%22a%22%3A1%7D&nauthsig=abc&player_backend=mediaplayer&cache_buster=5"))
        assertEquals("v" to "s", RewindWire.parseVodToken("""{"data":{"videoPlaybackAccessToken":{"value":"v","signature":"s"}}}"""))
        assertNull(RewindWire.parseVodToken("""{"data":{"videoPlaybackAccessToken":null}}"""))
    }
}
