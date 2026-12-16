package tv.purple.xp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class ChatRoomLangTest {
    @Before fun clear() = ChatRoomLang.reset()

    @Test fun needsEnoughLinesAndAClearLead() {
        repeat(ChatRoomLang.MIN_LINES - 1) { ChatRoomLang.record("a", "ru") }
        assertNull(ChatRoomLang.lang("a"))
        ChatRoomLang.record("a", "ru")
        assertEquals("ru", ChatRoomLang.lang("a"))
        repeat(10) { ChatRoomLang.record("a", "en") }
        assertNull(ChatRoomLang.lang("a"))
    }

    @Test fun newChannelStartsOver() {
        repeat(10) { ChatRoomLang.record("a", "ru") }
        assertNull(ChatRoomLang.lang("b"))
        ChatRoomLang.record("b", "es")
        assertNull(ChatRoomLang.lang("a"))
    }

    @Test fun fallbackOnlyForTheChatsLetters() {
        assertEquals("ru", ChatRoomLang.fallback("да", null, "ru", "en"))
        assertEquals("ru", ChatRoomLang.fallback("ну норм", LangGuess.guess("ну норм"), "ru", "en"))
        // English or emote-only lines in a Russian chat stay as they are.
        assertNull(ChatRoomLang.fallback("nice one", LangGuess.guess("nice one"), "ru", "en"))
        assertNull(ChatRoomLang.fallback("KEKW LUL", null, "ru", "en"))
        // Nothing to do when the chat is already in the language translated into.
        assertNull(ChatRoomLang.fallback("nice", null, "en", "en"))
        assertNull(ChatRoomLang.fallback("да", null, null, "en"))
    }

    @Test fun latinChatSkipsLinesLeaningToTheTarget() {
        val g = LangGuess.Result("en", 0.2f)
        assertNull(ChatRoomLang.fallback("so good", g, "es", "en"))
        assertEquals("es", ChatRoomLang.fallback("que buena", LangGuess.Result("es", 0.2f), "es", "en"))
    }
}
