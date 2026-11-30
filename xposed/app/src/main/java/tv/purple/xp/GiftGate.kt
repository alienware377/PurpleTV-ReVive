package tv.purple.xp

import java.util.Collections
import java.util.WeakHashMap

/**
 * Remembers which dialogs were deliberately left to Twitch. Twitch's dialog classes call each other
 * (a subclass's show calls the base one), so the same dialog passes our hook more than once, and the
 * ones we gave back must not be looked at again. Held weakly, by identity, so nothing is kept alive.
 */
class LetThrough {
    // Fragment keeps Object's identity equals and hashCode, so a weak map behaves as an identity map.
    private val seen: MutableMap<Any, Boolean> = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    fun add(o: Any) { seen[o] = true }
    fun has(o: Any): Boolean = seen.containsKey(o)
}

/**
 * Guards against the same press being redirected twice. A press that was redirected (or is still
 * being worked on) swallows further presses for [gapMs]; a press that ended up with Twitch's own
 * dialog does not count, so the next one is looked at normally.
 */
class PressGate(private val gapMs: Long, private val staleMs: Long) {
    private var lastRedirect = Long.MIN_VALUE / 2
    private var busySince = -1L

    /** True when this press may go ahead. It must be followed by [end]. */
    @Synchronized fun begin(now: Long): Boolean {
        if (busySince >= 0 && now - busySince < staleMs) return false
        if (now - lastRedirect < gapMs) return false
        busySince = now
        return true
    }

    @Synchronized fun end(now: Long, redirected: Boolean) {
        busySince = -1L
        if (redirected) lastRedirect = now
    }
}
