package tv.purple.xp

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.EditText
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * What the pure parts of bits need: the GraphQL bodies, what a cheer looks like in a message and
 * how Twitch answers a spend. Kept free of Android for the tests.
 *
 * The cheer mutation is Twitch's own (SendCheerMutation, the same document in 31.1.2 and 31.7.0).
 * A cheer is not chat text: the app's chat box finds cheermotes in the message and sends the whole
 * message through this mutation, which spends the bits. The same text over IRC is only a message.
 */
internal object DualBitsWire {

    const val CHEER_MUTATION = "mutation SendCheerMutation(\$input: SendCheerInput!) { sendCheer(input: \$input) { validationError { code } } }"

    private const val SETTINGS_QUERY = "query ChannelCheerSettingsQuery(\$channelId: ID!) { user(id: \$channelId) { cheer { settings { cheerMinimumBits emoteMinimumBits } } } }"
    private const val PREFIX_QUERY = "query DualCheermotes(\$channelId: ID) { cheerConfig { groups { nodes { __typename ...CheermoteFragment } } } user(id: \$channelId) { cheer { cheerGroups { nodes { __typename ...CheermoteFragment } } } } }  fragment CheermoteFragment on Cheermote { prefix type }"
    private const val BALANCE_QUERY = "query DualBitsBalance { currentUser { bitsBalance } }"

    /** Twitch's own pattern for a cheermote word: a prefix that ends in a letter, then the amount. */
    private val WORD = Regex("^([A-Za-z0-9]+[A-Za-z])(\\d+)$")
    private val SPACES = Regex("\\s+")

    /** Cheermotes every channel has, for when a channel's own list has not arrived. */
    val DEFAULT_PREFIXES: Set<String> = setOf(
        "cheer", "biblethump", "cheerwhal", "corgo", "uni", "showlove", "party", "seemsgood", "pride", "kappa",
        "frankerz", "heyguys", "dansgame", "elegiggle", "trihard", "kreygasm", "4head", "swiftrage", "notlikethis",
        "failfish", "vohiyo", "pjsalt", "mrdestructoid", "bday", "ripcheer", "shamrock", "bitboss", "streamlabs",
        "muxy", "holidaycheer", "goal", "anon"
    )

    /** Whether a channel takes cheers, and its smallest cheer. */
    data class Info(val eligible: Boolean, val cheerMin: Int, val emoteMin: Int)

    /** The cheermote words in a message: how many, and the bits they add up to. */
    data class Cheers(val count: Int, val bits: Int)

    sealed class Outcome {
        object Sent : Outcome()
        class Rejected(val code: String) : Outcome()
        /** Twitch did not say yes or no, so the bits may or may not have gone. */
        class Unknown(val why: String) : Outcome()
    }

    private fun body(name: String, query: String, vars: JSONObject): String =
        JSONObject().put("operationName", name).put("query", query).put("variables", vars).toString()

    fun settingsBody(channelId: String): String =
        body("ChannelCheerSettingsQuery", SETTINGS_QUERY, JSONObject().put("channelId", channelId))

    fun prefixBody(channelId: String): String =
        body("DualCheermotes", PREFIX_QUERY, JSONObject().put("channelId", channelId))

    fun balanceBody(): String = body("DualBitsBalance", BALANCE_QUERY, JSONObject())

    fun cheerBody(bits: Int, content: String, channelId: String, transactionId: String): String =
        body("SendCheerMutation", CHEER_MUTATION, JSONObject().put("input", JSONObject()
            .put("bits", bits).put("content", content).put("id", transactionId).put("targetID", channelId)))

    private fun data(json: String?): JSONObject? =
        json?.let { runCatching { JSONObject(it) }.getOrNull() }?.opt("data") as? JSONObject

    /** A channel without cheer settings does not take cheers. Null when the answer is no answer. */
    fun parseSettings(json: String?): Info? {
        val user = data(json)?.opt("user") as? JSONObject ?: return null
        val s = (user.opt("cheer") as? JSONObject)?.opt("settings") as? JSONObject
            ?: return Info(false, 1, 1)
        return Info(true, s.optInt("cheerMinimumBits", 1).coerceAtLeast(1), s.optInt("emoteMinimumBits", 1).coerceAtLeast(1))
    }

    /** Twitch's and the channel's cheermote prefixes in lower case. Cheermotes that are only shown, never used, are left out. */
    fun parsePrefixes(json: String?): Set<String>? {
        val d = data(json) ?: return null
        val user = d.opt("user") as? JSONObject ?: return null
        val out = HashSet<String>()
        collect((d.opt("cheerConfig") as? JSONObject)?.opt("groups") as? org.json.JSONArray, out)
        collect((user.opt("cheer") as? JSONObject)?.opt("cheerGroups") as? org.json.JSONArray, out)
        return out
    }

    private fun collect(groups: org.json.JSONArray?, out: MutableSet<String>) {
        groups ?: return
        for (g in 0 until groups.length()) {
            val nodes = (groups.opt(g) as? JSONObject)?.opt("nodes") as? org.json.JSONArray ?: continue
            for (n in 0 until nodes.length()) {
                val node = nodes.opt(n) as? JSONObject ?: continue
                val prefix = node.optString("prefix").takeIf { it.isNotEmpty() && it != "null" } ?: continue
                if (node.optString("type") == "DISPLAY_ONLY") continue
                out.add(prefix.lowercase(Locale.ROOT))
            }
        }
    }

    fun parseBalance(json: String?): Long? {
        val user = data(json)?.opt("currentUser") as? JSONObject ?: return null
        return (user.opt("bitsBalance") as? Number)?.toLong()
    }

    /** Every word of [text] that is a cheermote of a known prefix, and what they add up to. */
    fun cheers(text: String, prefixes: Set<String>): Cheers {
        var count = 0
        var bits = 0L
        for (w in text.trim().split(SPACES)) {
            val m = WORD.matchEntire(w) ?: continue
            if (m.groupValues[1].lowercase(Locale.ROOT) !in prefixes) continue
            val n = m.groupValues[2].toIntOrNull() ?: continue
            count++
            bits += n
        }
        return Cheers(count, bits.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    fun parseCheer(json: String?): Outcome {
        if (json.isNullOrBlank()) return Outcome.Unknown("no answer")
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return Outcome.Unknown("unreadable answer")
        val payload = (root.opt("data") as? JSONObject)?.opt("sendCheer") as? JSONObject
            ?: return Outcome.Unknown(firstError(root) ?: "no payload")
        val err = payload.opt("validationError") as? JSONObject ?: return Outcome.Sent
        return Outcome.Rejected(err.optString("code").ifEmpty { "UNKNOWN" })
    }

    private fun firstError(root: JSONObject): String? =
        (root.opt("errors") as? org.json.JSONArray)?.optJSONObject(0)?.optString("message")?.takeIf { it.isNotEmpty() }

    /** Twitch's validation codes, in a few plain sentences. */
    fun reason(code: String): String = when (code) {
        "INSUFFICIENT_BALANCE" -> "Not enough bits"
        "AMOUNT_BELOW_MIN_BITS", "EMOTE_AMOUNT_BELOW_MIN_BITS", "AMOUNT_BELOW_MIN_BITS_TO_PIN" -> "Below the channel's minimum cheer"
        "CHANNEL_INELIGIBLE" -> "This channel can't be cheered in"
        "USER_INELIGIBLE", "USER_BANNED", "USER_SUSPENDED", "USER_HAS_CONSEQUENCE" -> "Your account can't cheer here"
        "AUTO_MOD_MESSAGE", "AUTO_MOD_PENDING" -> "AutoMod is holding this message"
        "CHANNEL_BLOCKED_TERMS", "ZALGO_MESSAGE" -> "The message has a blocked term"
        "MESSAGE_LENGTH_EXCEEDED" -> "The message is too long"
        "REQUEST_THROTTLED" -> "Too many cheers, wait a moment"
        "TOO_LARGE_CHEER", "TOO_LARGE_BITS_EMOTE" -> "That cheer is too large"
        else -> "Twitch did not accept the cheer"
    }
}

/**
 * Bits in the two-streams panes, with Twitch's own screens.
 *
 * The picker is Twitch's BitsPickerFragment, the one behind the bits button of its chat box, for a
 * pane's own channel. In Twitch it reads its cheermotes from a view model that the stream screen
 * fills in; here nothing does, so this fills it with the same data from Twitch's own cheermote
 * source. Buying bits is the picker's own button. A pick arrives as text like "Cheer100", which
 * goes into the pane's message box. Spending is not done by the picker: it happens when the
 * message is sent, so [holdsCheer] keeps such a message away from IRC and [confirm] asks first.
 *
 * Each call answers false when it could not open, and the pane falls back on what it did before.
 */
internal object DualBits {

    private class Names(
        val collector: String, val pick: String, val loaded: String, val info: String, val lazy: String,
        val cacheLoad: String,
    )

    private const val FRAGMENT = "tv.twitch.android.shared.bits.picker.BitsPickerFragment"
    private const val ARGS = "BitsPickerFragment_args"
    private const val TUID = "tv.twitch.android.models.Tuid"
    private const val LOAD_MS = 12_000L
    private const val POLL_MS = 250L
    private const val FRESH_MS = 10 * 60_000L
    private const val PARTIAL_MS = 60_000L
    private const val RETRY_MS = 8_000L
    private const val RETRIES = 3

    private fun names() = Names(
        collector = TwitchVersion.pick("jx2", "hz2"),
        pick = TwitchVersion.pick("hx2", "fz2"),
        loaded = TwitchVersion.pick("upz", "qb00"),
        info = TwitchVersion.pick("h05", "x25"),
        lazy = TwitchVersion.pick("m", "X"),
        cacheLoad = TwitchVersion.pick("D", "H"),
    )

    private class Refs(
        val fragment: Class<*>, val lazy: Field, val loaded: Class<*>, val info: Class<*>, val cacheLoad: String,
    )

    @Volatile private var refs: Refs? = null
    private val main = Handler(Looper.getMainLooper())

    private class Chan(val info: DualBitsWire.Info, val prefixes: Set<String>, val complete: Boolean, val at: Long)

    private val chans = ConcurrentHashMap<String, Chan>()
    private val waiting = HashMap<String, MutableList<(Chan?) -> Unit>>()
    private val shown = ConcurrentHashMap<String, String>()

    private var active: WeakReference<Any>? = null
    private var onPick: ((String?) -> Unit)? = null
    @Volatile private var spending = false

    /** Hooks the picker's event collector, so a pick can be read. Fails quietly on a Twitch it does not know. */
    fun install(lp: LoadPackageParam) {
        val n = names()
        val cl = lp.classLoader
        val fragment = cl.loadClass(FRAGMENT)
        val collector = cl.loadClass(n.collector)
        val pickType = cl.loadClass(n.pick)
        val emit = collector.declaredMethods.first { it.name == "emit" && it.parameterCount == 2 }
        val from = collector.declaredFields.first { it.type == fragment }.apply { isAccessible = true }
        val text = pickType.getDeclaredField("a").apply { isAccessible = true }
        require(text.type == String::class.java)
        val lazy = fragment.getDeclaredField(n.lazy).apply { isAccessible = true }
        val loaded = cl.loadClass(n.loaded)
        require(loaded.constructors.any { it.parameterCount == 7 })
        val info = cl.loadClass(n.info)
        require(info.constructors.any { it.parameterCount == 3 })
        XposedBridge.hookMethod(emit, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                runCatching {
                    val ev = p.args[0] ?: return
                    if (!pickType.isInstance(ev)) return
                    if (from.get(p.thisObject) !== active?.get()) return
                    val picked = text.get(ev) as? String ?: return
                    val to = onPick ?: return
                    main.post { to(picked) }
                }.onFailure { log("DB pick read failed: $it") }
            }
        })
        refs = Refs(fragment, lazy, loaded, info, n.cacheLoad)
        log("DB ready")
    }

    fun supported(): Boolean = refs != null

    // ---- which channels take cheers ----

    private fun fresh(c: Chan?): Chan? {
        c ?: return null
        val age = SystemClock.uptimeMillis() - c.at
        return if (age < (if (c.complete) FRESH_MS else PARTIAL_MS)) c else null
    }

    /** Asks Twitch once per channel and remembers the answer. [done] runs on the main thread, null when Twitch gave none. */
    private fun load(app: Context, channelId: String, done: (Chan?) -> Unit) {
        fresh(chans[channelId])?.let { main.post { done(it) }; return }
        synchronized(waiting) {
            val list = waiting[channelId]
            if (list != null) { list.add(done); return }
            waiting[channelId] = mutableListOf(done)
        }
        Thread({
            val token = EmoteRepo.authToken(app)
            val info = DualBitsWire.parseSettings(EmoteRepo.gqlPost(token, DualBitsWire.settingsBody(channelId)))
            var chan: Chan? = null
            if (info != null) {
                val prefixes = if (info.eligible) DualBitsWire.parsePrefixes(EmoteRepo.gqlPost(token, DualBitsWire.prefixBody(channelId))) else emptySet()
                chan = Chan(info, prefixes ?: emptySet(), prefixes != null, SystemClock.uptimeMillis())
                chans[channelId] = chan
                log("DB channel $channelId takes cheers: ${info.eligible}, cheermotes: ${prefixes?.size ?: "unread"}, global included: ${prefixes?.contains("cheer") == true}")
            }
            val callbacks = synchronized(waiting) { waiting.remove(channelId).orEmpty() }
            main.post { callbacks.forEach { it(chan) } }
        }, "ptv-dual-bits").apply { isDaemon = true }.start()
    }

    /** Whether the bits button belongs on this channel's pane. [done] runs on the main thread. */
    fun available(ctx: Context, channelId: String, done: (Boolean) -> Unit) {
        val app = ctx.applicationContext ?: ctx
        if (refs == null || EmoteRepo.authToken(app).isBlank()) { main.post { done(false) }; return }
        ask(app, channelId, 0, done)
    }

    private fun ask(app: Context, channelId: String, tries: Int, done: (Boolean) -> Unit) {
        load(app, channelId) { c ->
            if (c == null && tries < RETRIES) main.postDelayed({ ask(app, channelId, tries + 1, done) }, RETRY_MS)
            else done(c?.info?.eligible == true)
        }
    }

    /**
     * True when [text] has a cheermote in it, so it must not go out as chat text: over IRC it would
     * be a plain message that only looks like a cheer. A channel known not to take cheers is left
     * alone, its cheermote words are only words there.
     */
    fun holdsCheer(channelId: String?, text: String): Boolean {
        val known = channelId?.let { chans[it] }
        if (known != null && !known.info.eligible) return false
        return DualBitsWire.cheers(text, prefixesOf(known)).count > 0
    }

    /** The channel's own list once it is all here, so an ordinary word that ends in a number stays a word; a guess until then. */
    private fun prefixesOf(c: Chan?): Set<String> =
        if (c != null && c.complete && "cheer" in c.prefixes) c.prefixes
        else DualBitsWire.DEFAULT_PREFIXES + (c?.prefixes ?: emptySet())

    // ---- Twitch's picker ----

    private fun tuidOf(cl: ClassLoader, id: String): Any = XposedHelpers.newInstance(cl.loadClass(TUID), id)

    /**
     * Twitch's bits picker inside [containerId]. [pick] gets the cheermote text the person chose
     * (like "Cheer100"), or null when the picker cannot be filled and should be closed.
     */
    fun open(act: Activity, containerId: Int, channelId: String, login: String, display: String,
             pick: (String?) -> Unit): Boolean = runCatching {
        val r = refs ?: return false
        val app = act.applicationContext ?: act
        if (EmoteRepo.authToken(app).isBlank()) return false
        DualCards.closeSheet(act)
        val cl = act.classLoader
        val f = r.fragment.getConstructor().newInstance()
        shown[channelId] = display
        onPick = pick
        active = WeakReference(f)
        DualCards.show(act, containerId, f, Bundle().apply {
            putParcelable(ARGS, DualCards.channelInfo(cl, channelId, login, display))
        })
        Feed(act, r, f, channelId, pick).start()
        true
    }.onFailure { log("DB picker failed: ${it.cause ?: it}") }.getOrDefault(false)

    /**
     * Fills the picker's view model with what the stream screen would: the channel's cheermotes
     * from Twitch's own cheermote source, and its cheer limits. Waits for both, then gives up.
     */
    private class Feed(val act: Activity, val r: Refs, val f: Any, val channelId: String, val done: (String?) -> Unit) : Runnable {
        private val began = SystemClock.uptimeMillis()
        private var chan: Chan? = null
        private var asked = false
        private var answered = false
        private var seenAdded = false
        private var vm: Any? = null
        private var repo: Any? = null
        private var tuid: Any? = null

        fun start() {
            val app = act.applicationContext ?: act
            load(app, channelId) { c -> chan = c; answered = true }
            main.post(this)
        }

        private fun live(): Boolean = active?.get() === f

        private fun stop(why: String?) {
            if (why != null) { toast(act, why); done(null) }
        }

        override fun run() {
            if (!live()) return
            runCatching {
                val added = XposedHelpers.callMethod(f, "isAdded") as? Boolean == true
                if (added) seenAdded = true else if (seenAdded) return
                if (SystemClock.uptimeMillis() - began > LOAD_MS) { log("DB feed timed out"); stop("Could not load the bits picker"); return }
                if (answered) {
                    val c = chan
                    if (c == null) { stop("Could not load the bits picker"); return }
                    if (!c.info.eligible) { stop("Bits are not available in this channel"); return }
                }
                if (vm == null && added) vm = runCatching { r.lazy.get(f).let { it.javaClass.getMethod("getValue").invoke(it) } }.getOrNull()
                val model = vm
                if (model != null && !asked) {
                    asked = true
                    val cl = act.classLoader
                    val t = tuidOf(cl, channelId).also { tuid = it }
                    val deps = model.javaClass.getField("e").get(model)
                    val rp = deps.javaClass.getField("b").get(deps).also { repo = it }
                    val cache = rp.javaClass.getField("c").get(rp)
                    cache.javaClass.getMethod(r.cacheLoad, Any::class.java).invoke(cache, t)
                }
                val rp = repo
                val c = chan
                if (model != null && rp != null && c != null && c.info.eligible) {
                    val get = rp.javaClass.getMethod("a", tuid!!.javaClass)
                    val motes = get.invoke(rp, tuid)
                    if (motes != null && hasEntries(motes)) { fill(model, motes, c.info); return }
                }
                main.postDelayed(this, POLL_MS)
            }.onFailure {
                log("DB feed failed: ${it.cause ?: it}")
                stop("Could not load the bits picker")
            }
        }

        private fun hasEntries(motes: Any): Boolean {
            val list = motes.javaClass.fields.firstOrNull { List::class.java.isAssignableFrom(it.type) }?.get(motes) as? List<*>
            return !list.isNullOrEmpty()
        }

        private fun fill(model: Any, motes: Any, info: DualBitsWire.Info) {
            val limits = r.info.constructors.first { it.parameterCount == 3 }.newInstance(true, info.cheerMin, info.emoteMin)
            val state = r.loaded.constructors.first { it.parameterCount == 7 }
                .newInstance(tuid, motes, limits, false, "", false, false)
            val flow = model.javaClass.getField("f").get(model)
            flow.javaClass.getMethod("setValue", Any::class.java).invoke(flow, state)
            log("DB picker filled for $channelId")
        }
    }

    /** Puts the picked cheermote text into [box] at the cursor, after a space when one is needed. */
    fun insert(box: EditText, text: String) {
        runCatching {
            val ed = box.text ?: return
            val pos = box.selectionStart.coerceIn(0, ed.length)
            val add = (if (pos > 0 && ed[pos - 1] != ' ') " " else "") + text + " "
            ed.insert(pos, add)
            box.setSelection((pos + add.length).coerceAtMost(box.text.length))
        }
    }

    // ---- spending ----

    /**
     * Asks whether to cheer, with the amount and the channel's name, and only then spends. [onSent]
     * runs when Twitch took the cheer. The bits are never spent without that button being pressed.
     */
    fun confirm(act: Activity, channelId: String, login: String, text: String, onSent: () -> Unit) {
        val app = act.applicationContext ?: act
        val known = chans[channelId]
        val bits = DualBitsWire.cheers(text, prefixesOf(known)).bits
        if (bits < 1) { toast(act, "A cheer needs at least 1 bit"); return }
        if (spending) return
        val name = shown[channelId] ?: login
        Thread({
            val balance = DualBitsWire.parseBalance(EmoteRepo.gqlPost(EmoteRepo.authToken(app), DualBitsWire.balanceBody()))
            main.post { ask(act, channelId, name, text, bits, balance, onSent) }
        }, "ptv-dual-bits").apply { isDaemon = true }.start()
    }

    private fun ask(act: Activity, channelId: String, name: String, text: String, bits: Int, balance: Long?, onSent: () -> Unit) {
        if (act.isFinishing || act.isDestroyed || spending) return
        val theme = android.R.style.Theme_Material_Dialog_Alert
        if (balance != null && balance < bits) {
            val have = String.format(Locale.getDefault(), "%,d", balance)
            TBuilder(act, theme)
                .setTitle("Not enough bits")
                .setMessage("You have $have bits, this cheer needs $bits. Get more with the bits button.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val owned = balance?.let { String.format(Locale.getDefault(), "%,d", it) }
        val note = owned?.let { I18n.t("Your balance: $it bits") }
        TBuilder(act, theme)
            .setTitle("Cheer $bits bits to $name?")
            .setMessage(if (note == null) text else "$text\n\n$note")
            .setPositiveButton("Cheer $bits bits") { _, _ -> spend(act, channelId, text, bits, onSent) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun spend(act: Activity, channelId: String, text: String, bits: Int, onSent: () -> Unit) {
        if (spending) return
        spending = true
        val app = act.applicationContext ?: act
        Thread({
            val out = runCatching {
                DualBitsWire.parseCheer(EmoteRepo.gqlPost(EmoteRepo.authToken(app),
                    DualBitsWire.cheerBody(bits, text, channelId, UUID.randomUUID().toString())))
            }.getOrElse { DualBitsWire.Outcome.Unknown(it.javaClass.simpleName) }
            spending = false
            when (out) {
                is DualBitsWire.Outcome.Sent -> log("DB cheer sent: $bits bits, channel $channelId")
                is DualBitsWire.Outcome.Rejected -> log("DB cheer refused: ${out.code}")
                is DualBitsWire.Outcome.Unknown -> log("DB cheer unconfirmed: ${out.why}")
            }
            main.post {
                when (out) {
                    is DualBitsWire.Outcome.Sent -> { toast(act, "Cheered $bits bits"); onSent() }
                    is DualBitsWire.Outcome.Rejected -> toast(act, DualBitsWire.reason(out.code))
                    is DualBitsWire.Outcome.Unknown -> toast(act, "Could not confirm the cheer. Check the chat before trying again.")
                }
            }
        }, "ptv-dual-bits").apply { isDaemon = true }.start()
    }

    /** A cut gem: the bits button. */
    class Gem : FilterIcons.Icon() {
        override fun paint(c: Canvas, s: Float) {
            val outline = Path().apply {
                moveTo(s * 0.30f, s * 0.26f); lineTo(s * 0.70f, s * 0.26f); lineTo(s * 0.86f, s * 0.44f)
                lineTo(s * 0.50f, s * 0.82f); lineTo(s * 0.14f, s * 0.44f); close()
            }
            c.drawPath(outline, stroke)
            c.drawLine(s * 0.14f, s * 0.44f, s * 0.86f, s * 0.44f, stroke)
            c.drawLine(s * 0.38f, s * 0.44f, s * 0.50f, s * 0.82f, stroke)
            c.drawLine(s * 0.62f, s * 0.44f, s * 0.50f, s * 0.82f, stroke)
        }
    }
}
