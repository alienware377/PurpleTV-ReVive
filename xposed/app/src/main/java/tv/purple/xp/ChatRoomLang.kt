package tv.purple.xp

/**
 * The language most of a channel's chat is written in, from the lines the guesser was sure about.
 * When one language clearly leads, chat lines the guesser is unsure of (short ones, slang) are taken
 * to be in it too, as long as they use its letters, so the whole chat gets translated.
 */
object ChatRoomLang {
    /** Sure guesses kept per channel. */
    const val KEEP = 30
    /** Sure guesses needed before the chat has a language. */
    const val MIN_LINES = 8
    /** Share of the kept guesses the leading language needs. */
    const val SHARE = 0.6f

    private var channel: String? = null
    private val recent = ArrayDeque<String>()

    @Synchronized
    fun reset() { channel = null; recent.clear() }

    /** Counts a sure guess of [lang] for [ch]; a new channel starts over. */
    @Synchronized
    fun record(ch: String?, lang: String) {
        if (ch != channel) { channel = ch; recent.clear() }
        recent.addLast(lang)
        while (recent.size > KEEP) recent.removeFirst()
    }

    /** The language most of [ch]'s chat is in, or null while no language clearly leads. */
    @Synchronized
    fun lang(ch: String?): String? {
        if (ch != channel || recent.size < MIN_LINES) return null
        val best = recent.groupingBy { it }.eachCount().maxByOrNull { it.value } ?: return null
        return best.key.takeIf { best.value >= recent.size * SHARE }
    }

    /**
     * The language to translate an unsure line from: the chat's language [room] when the line is
     * written in its letters and did not lean towards [to] (the language translated into).
     */
    fun fallback(text: String, guess: LangGuess.Result?, room: String?, to: String): String? {
        room ?: return null
        if (room == to) return null
        if (guess != null && guess.lang == to) return null
        val script = LangGuess.script(text) ?: return null
        return room.takeIf { LangGuess.scriptOfLang(it) == script }
    }
}
