package tv.purple.xp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LangGuessTest {

    private fun lang(s: String) = LangGuess.guess(s).lang

    @Test fun commonLatinLanguages() {
        assertEquals("en", lang("I think this is the best game we have played all week"))
        assertEquals("es", lang("no sé por qué el juego está tan difícil hoy"))
        assertEquals("pt", lang("eu não sei porque o jogo está tão difícil hoje"))
        assertEquals("de", lang("ich weiß nicht warum das Spiel heute so schwer ist"))
        assertEquals("fr", lang("je ne sais pas pourquoi le jeu est si dur aujourd'hui"))
        assertEquals("it", lang("non so perché il gioco è così difficile oggi"))
        assertEquals("nl", lang("ik weet niet waarom het spel vandaag zo moeilijk is"))
        assertEquals("pl", lang("nie wiem dlaczego ta gra jest dzisiaj tak trudna"))
        assertEquals("tr", lang("bu oyun neden bu kadar zor bilmiyorum ama çok güzel"))
        assertEquals("tl", lang("hindi ko alam kung bakit ang hirap ng laro ngayon"))
        assertEquals("lt", lang("aš nežinau kodėl šis žaidimas šiandien toks sunkus bet labai gerai"))
        // As the many-language speech model writes them: no capitals, no punctuation.
        assertEquals("tl", lang("ayaw ko pa naman ibitinin mamaya kasi ano last one hour nalang ipagpabukas ko pa di ba"))
        // A short chat line with a name in it.
        assertEquals("lt", lang("Noks dieve kokia tu mielutė- į sveikatą"))
        assertTrue(LangGuess.guess("Noks dieve kokia tu mielutė- į sveikatą").confidence >= Translator.MIN_CONFIDENCE)
        assertEquals("lt", lang("šveicarija ir austrija pasirašė memorandumą kuriuo išreiškia norą prisijungti prie europos"))
    }

    @Test fun otherScripts() {
        assertEquals("ru", lang("привет всем, как дела у вас сегодня?"))
        assertEquals("uk", lang("привіт усім, як у вас справи сьогодні? дуже добре"))
        // Short Russian chat lines with few listed words.
        for (t in listOf("Мы играли в новую гачу", "Сильвер паласе которая", "Можно", "как жить",
                "блять платно", "Я новенький кста", "в майнкрафтере года я и арисоску смотрю и шарлиз")) {
            val g = LangGuess.guess(t)
            assertEquals(t, "ru", g.lang)
            assertTrue(t, g.confidence >= Translator.MIN_CONFIDENCE)
        }
        assertEquals("uk", lang("дякую, це було класно"))
        assertEquals("zh", lang("这个游戏太难了"))
        assertEquals("ja", lang("このゲームは難しいです"))
        assertEquals("ko", lang("이 게임 너무 어려워요"))
        assertEquals("ar", lang("مرحبا كيف حالك اليوم"))
        assertEquals("el", lang("καλησπέρα σε όλους"))
    }

    @Test fun shortAndEmoteLinesAreUnknown() {
        for (s in listOf("", "   ", "LUL", "KEKW KEKW KEKW", "PogChamp catJAM monkaS", "gg", "lol", "hahaha",
                "kkkkkkk", "xD", "!!!", "123 456", "@someone", "https://twitch.tv/somebody", "W", "o7 o7",
                "jajajaja", "ok", "hi chat", "Sadge", "pog pog pog", "yes"))
            assertEquals("\"$s\"", LangGuess.UNKNOWN, lang(s))
    }

    @Test fun emotesAndNamesDoNotSwayIt() {
        assertEquals("es", lang("@StreamerName KEKW no sé por qué está tan mal LUL"))
        assertEquals("en", lang("PogChamp that was the best play I have ever seen"))
    }

    @Test fun confidenceIsHigherForClearLines() {
        val clear = LangGuess.guess("je ne sais pas pourquoi le jeu est si dur aujourd'hui")
        val thin = LangGuess.guess("le jeu est")
        assertTrue(clear.confidence in 0f..1f)
        assertTrue("${clear.confidence} vs ${thin.confidence}", !thin.known || clear.confidence > thin.confidence)
        assertTrue(clear.confidence >= 0.5f)
    }

    @Test fun englishChatWithGermanLookingWordsIsNotGerman() {
        for (t in listOf("nice hat man great stuff", "I am so in on this bro", "that was art man")) {
            val g = LangGuess.guess(t)
            org.junit.Assert.assertFalse("$t -> ${g.lang} ${g.confidence}", g.known && g.lang == "de" && g.confidence >= Translator.MIN_CONFIDENCE)
        }
    }

    @Test fun everydayChatLines() {
        val lines = mapOf(
            "es" to "oye tío eso fue increíble, mañana otra partida",
            "pt" to "galera hoje ainda tem partida, bora jogar",
            "de" to "alter das war echt krass, leider verloren",
            "fr" to "mec c'était trop bien, on refait une partie demain",
            "it" to "raga oggi siete troppo bravi, domani ancora",
            "nl" to "jongens dat was echt heel leuk vandaag",
            "pl" to "siema ziomek naprawdę fajnie dzisiaj gramy",
            "tr" to "kanka bugün gerçekten harika oynuyor valla",
            "tl" to "grabe ang galing mo talaga lodi, sobrang saya",
            "lt" to "labas vakaras drauge, šiandien labai gerai žaidžia",
            "ru" to "ребята сегодня реально круто, давай ещё",
            "uk" to "хлопці сьогодні дуже класно, дякую за стрім",
        )
        for ((want, line) in lines) {
            val g = LangGuess.guess(line)
            assertEquals(line, want, g.lang)
            assertTrue(line, g.confidence >= Translator.MIN_CONFIDENCE)
        }
    }
}
