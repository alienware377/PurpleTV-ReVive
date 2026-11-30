package tv.purple.xp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GiftBrowserTest {

    @Test fun channelPageWhenNobodyIsChosen() {
        assertEquals("https://www.twitch.tv/subs/somestreamer?gift=true", GiftBrowser.url("SomeStreamer"))
        assertEquals("https://www.twitch.tv/subs/somestreamer?gift=true", GiftBrowser.url("somestreamer", null, "meclipse"))
    }

    @Test fun checkoutWhenRecipientAndProductAreKnown() {
        assertEquals("https://www.twitch.tv/products/meclipse?recipient=a_viewer",
            GiftBrowser.url("shroud", "A_Viewer", "meclipse"))
    }

    @Test fun recipientWithoutProductFallsBackToChannelPage() {
        assertEquals("https://www.twitch.tv/subs/shroud?gift=true", GiftBrowser.url("shroud", "a_viewer", null))
    }

    @Test fun unusableNamesNeverReachTheUrl() {
        assertNull(GiftBrowser.url(null))
        assertNull(GiftBrowser.url(""))
        assertNull(GiftBrowser.url("a"))
        assertNull(GiftBrowser.url("x/../y"))
        assertNull(GiftBrowser.url("name?x=1"))
        assertNull(GiftBrowser.url("a".repeat(26)))
        assertEquals("https://www.twitch.tv/subs/ok_name?gift=true", GiftBrowser.url("ok_name", "bad name", "meclipse"))
        assertEquals("https://www.twitch.tv/subs/ok_name?gift=true", GiftBrowser.url("ok_name", "viewer", "me/clipse"))
    }

    @Test fun channelReadFromLookupReply() {
        val reply = """{"data":{"user":{"id":"1","login":"Shroud","subscriptionProducts":[
            {"name":"other","tier":"2000"},{"name":"meclipse","tier":"1000"}]}}}"""
        val c = GiftBrowser.parseChannel(reply)
        assertNotNull(c)
        assertEquals("shroud", c!!.login)
        assertEquals("meclipse", c.product)
    }

    @Test fun lookupWithoutProductsOrUser() {
        val noProducts = GiftBrowser.parseChannel("""{"data":{"user":{"id":"1","login":"abc","subscriptionProducts":[]}}}""")
        assertEquals("abc", noProducts!!.login)
        assertNull(noProducts.product)
        assertNull(GiftBrowser.parseChannel("""{"data":{"user":null}}"""))
        assertNull(GiftBrowser.parseChannel("not json"))
        assertNull(GiftBrowser.parseChannel(null))
        assertNull(GiftBrowser.parseChannel("""{"data":{"user":{"id":"1","login":"a b"}}}"""))
    }

    @Test fun badProductNameIsDropped() {
        val c = GiftBrowser.parseChannel("""{"data":{"user":{"login":"abc","subscriptionProducts":[{"name":"x y","tier":"1000"}]}}}""")
        assertNull(c!!.product)
    }

    @Test fun lookupBodiesAskForTheRightThing() {
        val byId = JSONObject(GiftBrowser.lookupBody("123", true))
        assertEquals("123", byId.getJSONObject("variables").getString("v"))
        assertTrue(byId.getString("query").contains("user(id:\$v)"))
        val byLogin = JSONObject(GiftBrowser.lookupBody("abc", false))
        assertTrue(byLogin.getString("query").contains("user(login:\$v)"))
    }

    @Test fun browserChoiceSkipsTwitchAndTheSystemChooser() {
        val own = setOf("tv.twitch.android.app", "tv.purple.app")
        assertEquals("com.brave.browser", GiftBrowser.pickBrowser("com.brave.browser", listOf("com.android.chrome"), own))
        assertEquals("com.android.chrome", GiftBrowser.pickBrowser("tv.twitch.android.app", listOf("tv.twitch.android.app", "com.android.chrome"), own))
        assertEquals("com.android.chrome", GiftBrowser.pickBrowser("android", listOf("com.android.chrome"), own))
        assertEquals("com.android.chrome", GiftBrowser.pickBrowser(null, listOf("tv.purple.app", "com.android.chrome"), own))
        assertNull(GiftBrowser.pickBrowser(null, listOf("tv.purple.app"), own))
        assertNull(GiftBrowser.pickBrowser(null, emptyList(), own))
    }
}
