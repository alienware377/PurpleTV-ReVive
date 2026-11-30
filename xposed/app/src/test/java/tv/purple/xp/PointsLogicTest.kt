package tv.purple.xp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.purple.xp.PointsLogic.Ctx
import tv.purple.xp.PointsLogic.Outcome

class PointsLogicTest {

    private fun context(claim: String? = null, id: String? = "42", balance: Int = 1200): String {
        val points = JSONObject().put("balance", balance)
        if (claim != null) points.put("availableClaim", JSONObject().put("id", claim))
        val community = JSONObject().put("channel", JSONObject().put("self", JSONObject().put("communityPoints", points)))
        if (id != null) community.put("id", id)
        return JSONObject().put("data", JSONObject().put("community", community)).toString()
    }

    @Test fun pollIsEveryTenSeconds() {
        assertEquals(10_000L, ChannelPoints.POLL_MS)
    }

    // --- context answers ---

    @Test fun chestWaiting() {
        val r = PointsLogic.parseContext(200, context(claim = "abc")) as Ctx.Open
        assertEquals("abc", r.claimId)
        assertEquals("42", r.channelId)
        assertEquals(1200, r.balance)
    }

    @Test fun noChest() {
        val r = PointsLogic.parseContext(200, context()) as Ctx.Idle
        assertEquals("42", r.channelId)
        assertEquals(1200, r.balance)
    }

    @Test fun nullClaimIdIsNoChest() {
        val body = """{"data":{"community":{"id":"1","channel":{"self":{"communityPoints":{"balance":5,"availableClaim":{"id":null}}}}}}}"""
        assertTrue(PointsLogic.parseContext(200, body) is Ctx.Idle)
    }

    @Test fun channelIdFallsBackToTheChannelNode() {
        val body = """{"data":{"community":{"channel":{"id":"77","self":{"communityPoints":{"balance":5}}}}}}"""
        assertEquals("77", (PointsLogic.parseContext(200, body) as Ctx.Idle).channelId)
    }

    @Test fun missingStoredQueryIsRecognised() {
        val r = PointsLogic.parseContext(200, """{"errors":[{"message":"PersistedQueryNotFound"}]}""") as Ctx.Fail
        assertTrue(r.storedMissing)
        assertFalse(r.transient)
    }

    @Test fun otherErrorIsNotMissingQuery() {
        val r = PointsLogic.parseContext(200, """{"errors":[{"message":"failed integrity check"}]}""") as Ctx.Fail
        assertFalse(r.storedMissing)
        assertEquals("failed integrity check", r.why)
    }

    @Test fun unknownChannelAndNoPointsAreFailures() {
        assertTrue(PointsLogic.parseContext(200, """{"data":{"community":null}}""") is Ctx.Fail)
        assertTrue(PointsLogic.parseContext(200, """{"data":{"community":{"id":"1","channel":{"self":null}}}}""") is Ctx.Fail)
        assertTrue(PointsLogic.parseContext(200, "not json") is Ctx.Fail)
        assertTrue(PointsLogic.parseContext(200, null) is Ctx.Fail)
    }

    @Test fun httpTroubleIsTransient() {
        for (code in listOf(0, 429, 500, 503, 401, 403, 404)) {
            val r = PointsLogic.parseContext(code, "{}", "SocketTimeoutException") as Ctx.Fail
            assertTrue("code $code", r.transient)
        }
    }

    @Test fun anErrorBesideUsableDataStillCounts() {
        val body = JSONObject(context(claim = "abc")).put("errors", org.json.JSONArray().put(JSONObject().put("message", "something small"))).toString()
        assertTrue(PointsLogic.parseContext(200, body) is Ctx.Open)
    }

    // --- claim answers ---

    @Test fun claimed() {
        val body = """{"data":{"claimCommunityPoints":{"claim":{"id":"abc"},"error":null}}}"""
        assertEquals(Outcome.CLAIMED, PointsLogic.parseClaim(200, body).outcome)
    }

    @Test fun missingNodeIsNotASuccess() {
        assertEquals(Outcome.FAILED, PointsLogic.parseClaim(200, """{"data":{"claimCommunityPoints":null}}""").outcome)
        assertEquals(Outcome.FAILED, PointsLogic.parseClaim(200, """{"data":null}""").outcome)
        assertEquals(Outcome.FAILED, PointsLogic.parseClaim(200, "{}").outcome)
        assertEquals(Outcome.FAILED, PointsLogic.parseClaim(200, """{"data":{"claimCommunityPoints":{"claim":null,"error":null}}}""").outcome)
    }

    @Test fun claimErrorCodes() {
        val gone = PointsLogic.parseClaim(200, """{"data":{"claimCommunityPoints":{"claim":null,"error":{"code":"NOT_FOUND"}}}}""")
        assertEquals(Outcome.GONE, gone.outcome)
        val refused = PointsLogic.parseClaim(200, """{"data":{"claimCommunityPoints":{"claim":null,"error":{"code":"FORBIDDEN"}}}}""")
        assertEquals(Outcome.REFUSED, refused.outcome)
        assertEquals("FORBIDDEN", refused.detail)
    }

    @Test fun claimErrorsObjectAndHttp() {
        val missing = PointsLogic.parseClaim(200, """{"errors":[{"message":"PersistedQueryNotFound"}]}""")
        assertEquals(Outcome.FAILED, missing.outcome)
        assertTrue(missing.storedMissing)
        val down = PointsLogic.parseClaim(503, "oops")
        assertEquals(Outcome.FAILED, down.outcome)
        assertTrue(down.transient)
    }

    @Test fun requestBodies() {
        val stored = JSONObject(PointsLogic.contextBody("bob", true))
        assertEquals("bob", stored.getJSONObject("variables").getString("channelLogin"))
        assertEquals(PointsLogic.H_CONTEXT, stored.getJSONObject("extensions").getJSONObject("persistedQuery").getString("sha256Hash"))
        assertFalse(stored.has("query"))
        val plain = JSONObject(PointsLogic.contextBody("bob", false))
        assertTrue(plain.getString("query").contains("availableClaim"))
        assertFalse(plain.has("extensions"))

        val c = JSONObject(PointsLogic.claimBody("42", "abc", false))
        assertEquals("42", c.getJSONObject("variables").getJSONObject("input").getString("channelID"))
        assertEquals("abc", c.getJSONObject("variables").getJSONObject("input").getString("claimID"))
        assertTrue(c.getString("query").startsWith("mutation ClaimCommunityPointsMutation"))
        val cs = JSONObject(PointsLogic.claimBody("42", "abc", true))
        assertEquals(PointsLogic.H_CLAIM, cs.getJSONObject("extensions").getJSONObject("persistedQuery").getString("sha256Hash"))
    }

    // --- which channels are watched ---

    @Test fun nothingPlayingMeansNothingWatched() {
        assertEquals(emptyList<String>(), PointsLogic.mainLogins("bob", "bob", emptyList(), true))
    }

    @Test fun playerOfUnknownChannelUsesChatThenSessionName() {
        assertEquals(listOf("bob"), PointsLogic.mainLogins("bob", "bob", listOf(""), true))
        assertEquals(listOf("bob", "amy"), PointsLogic.mainLogins("bob", "amy", listOf(""), true))
        assertEquals(listOf("amy"), PointsLogic.mainLogins(null, "amy", listOf(""), true))
        assertEquals(listOf("bob"), PointsLogic.mainLogins("bob", null, listOf(""), true))
    }

    @Test fun readableAddressWinsOverChat() {
        assertEquals(listOf("amy"), PointsLogic.mainLogins("bob", "bob", listOf("amy"), true))
    }

    @Test fun readableAndUnreadablePlayersTogether() {
        assertEquals(listOf("amy", "bob"), PointsLogic.mainLogins("bob", null, listOf("amy", ""), true))
    }

    @Test fun silentPlayerHooksFallBackToChat() {
        assertEquals(listOf("bob"), PointsLogic.mainLogins("bob", "amy", emptyList(), false))
        assertEquals(listOf("amy"), PointsLogic.mainLogins(null, "amy", emptyList(), false))
        assertEquals(emptyList<String>(), PointsLogic.mainLogins(null, null, emptyList(), false))
    }

    @Test fun mainChannelsAreCapped() {
        val many = listOf("a", "b", "c", "d", "e")
        assertEquals(PointsLogic.MAX_MAIN, PointsLogic.mainLogins(null, null, many, true).size)
    }

    @Test fun panesComeFirstAndAreNotAskedTwice() {
        val t = PointsLogic.targets(mapOf("amy" to "1"), listOf("amy", "bob"), "2", "bob", emptyMap())
        assertEquals(listOf("amy", "bob"), t.map { it.login })
        assertEquals("pane", t[0].via)
        assertEquals("1", t[0].id)
        assertEquals("player", t[1].via)
        assertEquals("2", t[1].id)
    }

    @Test fun chatIdIsNotGivenToAnotherChannelsLogin() {
        val t = PointsLogic.targets(emptyMap(), listOf("amy"), "2", "bob", emptyMap())
        assertNull(t[0].id)
    }

    @Test fun idFromTwitchAnswerBeatsChatId() {
        val t = PointsLogic.targets(emptyMap(), listOf("bob"), "2", "bob", mapOf("bob" to "9"))
        assertEquals("9", t[0].id)
    }

    @Test fun chatWithoutLoginGivesItsIdToNoOne() {
        val t = PointsLogic.targets(emptyMap(), listOf("amy"), "2", null, emptyMap())
        assertNull(t[0].id)
    }

    @Test fun accountIdFromWhateverTwitchKeeps() {
        assertEquals("123", PointsLogic.accountId("123", 456))
        assertEquals("456", PointsLogic.accountId(null, 456))
        assertEquals("456", PointsLogic.accountId("", 456))
        assertEquals("456", PointsLogic.accountId("0", 456))
        assertEquals("", PointsLogic.accountId(null, 0))
        assertEquals("", PointsLogic.accountId(null, null))
        assertEquals("", PointsLogic.accountId("abc"))
    }

    @Test fun currentUserAnswer() {
        assertEquals("789", PointsLogic.parseCurrentUser(200, """{"data":{"currentUser":{"id":"789"}}}"""))
        assertEquals("", PointsLogic.parseCurrentUser(200, """{"data":{"currentUser":null}}"""))
        assertEquals("", PointsLogic.parseCurrentUser(401, """{"data":{"currentUser":{"id":"789"}}}"""))
        assertEquals("", PointsLogic.parseCurrentUser(200, "nope"))
    }

    // --- retry delay ---

    @Test fun backoffDoublesUpToAMinute() {
        val base = ChannelPoints.POLL_MS
        assertEquals(10_000L, PointsLogic.backoff(0, base))
        assertEquals(20_000L, PointsLogic.backoff(1, base))
        assertEquals(40_000L, PointsLogic.backoff(2, base))
        assertEquals(60_000L, PointsLogic.backoff(3, base))
        assertEquals(60_000L, PointsLogic.backoff(30, base))
    }

    // --- push events ---

    @Test fun readsAClaimAvailableEvent() {
        val msg = """{"type":"claim-available","data":{"timestamp":"2026-11-29T10:00:00Z","claim":{"id":"c1","user_id":"7","channel_id":"42","point_gain":{"total_points":50}}}}"""
        val p = PointsLogic.parsePush(msg)!!
        assertEquals("c1", p.claimId)
        assertEquals("42", p.channelId)
        assertEquals("7", p.userId)
    }

    @Test fun otherPointsEventsAreIgnored() {
        assertNull(PointsLogic.parsePush("""{"type":"points-earned","data":{"claim":{"id":"c1","channel_id":"42"}}}"""))
        assertNull(PointsLogic.parsePush("""{"type":"claim-available","data":{"claim":{"id":"c1"}}}"""))
        assertNull(PointsLogic.parsePush("""{"type":"claim-available","data":{}}"""))
        assertNull(PointsLogic.parsePush("nope"))
    }

    // --- claim book and query mode ---

    @Test fun aClaimIsSentOnceAtATime() {
        val b = PointsLogic.ClaimBook()
        assertTrue(b.begin("c1"))
        assertFalse(b.begin("c1"))
        b.end("c1", done = true, counts = true)
        assertFalse(b.begin("c1"))
        assertTrue(b.begin("c2"))
    }

    @Test fun failedClaimIsRetriedUntilOutOfTries() {
        val b = PointsLogic.ClaimBook()
        repeat(PointsLogic.MAX_TRIES - 1) {
            assertTrue(b.begin("c1"))
            assertFalse(b.end("c1", done = false, counts = true))
        }
        assertTrue(b.begin("c1"))
        assertTrue(b.end("c1", done = false, counts = true))
        assertFalse(b.begin("c1"))
    }

    @Test fun deadConnectionDoesNotUseUpTries() {
        val b = PointsLogic.ClaimBook()
        repeat(10) {
            assertTrue(b.begin("c1"))
            b.end("c1", done = false, counts = false)
        }
        assertTrue(b.begin("c1"))
    }

    @Test fun queryModeSwitchesAndComesBack() {
        val m = PointsLogic.QueryMode()
        assertTrue(m.persisted)
        assertTrue(m.storedMissing())
        assertFalse(m.persisted)
        assertFalse(m.storedMissing())
        assertFalse(m.plainRefused())
        assertFalse(m.plainRefused())
        assertTrue(m.plainRefused())
        assertTrue(m.persisted)
    }

    @Test fun successResetsTheRefusalCount() {
        val m = PointsLogic.QueryMode()
        m.storedMissing()
        m.plainRefused(); m.plainRefused()
        m.worked()
        assertFalse(m.plainRefused())
    }
}
