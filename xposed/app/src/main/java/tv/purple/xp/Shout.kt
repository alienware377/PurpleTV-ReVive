package tv.purple.xp

import java.util.Locale

/**
 * Lines written in capitals. The translation models learned from normal text and turn shouting into
 * nonsense ("ПОВЕРЬ" came out as "LETS THING" instead of "believe me"), so such a line is translated
 * in normal letters and the translation is put back in capitals.
 */
object Shout {
    /** True when every cased letter of [text] is a capital and there are at least two. */
    fun isShout(text: String): Boolean {
        var cased = 0
        for (c in text) {
            if (!c.isLetter() || c.isUpperCase() == c.isLowerCase()) continue
            if (c.isLowerCase()) return false
            cased++
        }
        return cased >= 2
    }

    /** [text] in small letters, with a capital at the start. */
    fun calm(text: String): String {
        val l = text.lowercase(Locale.ROOT)
        val i = l.indexOfFirst { it.isLetter() }
        return if (i < 0) l else l.substring(0, i) + l.substring(i, i + 1).uppercase(Locale.ROOT) + l.substring(i + 1)
    }

    /** The translation back in capitals, by the rules of the language it is in. */
    fun loud(text: String, lang: String): String = text.uppercase(Locale.forLanguageTag(lang))
}
