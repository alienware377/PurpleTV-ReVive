package tv.purple.xp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShoutTest {
    @Test fun findsShouting() {
        assertTrue(Shout.isShout("ПОВЕРЬ"))
        assertTrue(Shout.isShout("ВЫ ТОЖЕ БУХАЕТЕ?!"))
        assertTrue(Shout.isShout("NO WAY 100%"))
        assertFalse(Shout.isShout("Поверь"))
        assertFalse(Shout.isShout("Feodal197 РЕЙД на канал"))
        assertFalse(Shout.isShout("A"))
        assertFalse(Shout.isShout("这个游戏太难了"))
    }

    @Test fun calmsAndRaises() {
        assertEquals("Поверь", Shout.calm("ПОВЕРЬ"))
        assertEquals("...Вы тоже?", Shout.calm("...ВЫ ТОЖЕ?"))
        assertEquals("BELIEVE ME", Shout.loud("believe me", "en"))
        assertEquals("İYİ", Shout.loud("iyi", "tr"))
    }
}
