package tv.purple.xp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnlineTranslateTest {

    @Test fun googleJoinsItsPieces() {
        val body = """[[["good evening friend, ","labas vakaras drauge, ",null,null,3],["how are you?","kaip sekasi",null,null,3]],null,"lt"]"""
        assertEquals("good evening friend, how are you?", OnlineTranslate.parseGoogle(body))
        assertNull(OnlineTranslate.parseGoogle("<html>"))
        assertNull(OnlineTranslate.parseGoogle(null))
    }

    @Test fun yandexNeedsCode200() {
        assertEquals("good evening friend, how are you",
            OnlineTranslate.parseYandex("""{"code":200,"lang":"lt-en","text":["good evening friend, how are you"]}"""))
        assertNull(OnlineTranslate.parseYandex("""{"code":403,"message":"blocked"}"""))
        assertNull(OnlineTranslate.parseYandex("nope"))
    }
}
