package tv.purple.xp

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Auto-claim Twitch channel-points bonus chests.
 *
 * Done the way standalone point-miners do it: at the GraphQL layer, not via the UI. The
 * floating "Claim Bonus" chest is a custom view that only exists while the player is
 * foregrounded and is awkward to anchor; instead each watched channel's available claim is
 * checked through Twitch's own gql.twitch.tv gateway every [POLL_MS], and the ClaimCommunityPoints
 * mutation is sent when one is ready. Works regardless of orientation / whether the chest is on
 * screen. [PointsPubSub] adds the instant path: Twitch announces a new chest on the account's
 * points topic, and it is claimed right then. The poll stays as the backup.
 *
 * Auth: the host's own OAuth token (read locally via [EmoteRepo.authToken], sent only to
 * gql.twitch.tv and the PubSub socket, never logged). Multi-user / public-release safe: nothing is
 * hardcoded per user. Toggle: [Settings.KEY_AUTO_POINTS].
 *
 * The log says why a chest was not claimed: what is being watched, and each change in what Twitch
 * answers, once per change rather than once per round.
 */
object ChannelPoints {

    /** Poll cadence. A failing channel is asked less often, up to once a minute, until it answers again. */
    internal const val POLL_MS = 10_000L

    private class Chat(val id: String?, val login: String?)
    private class Chan { var fails = 0; var retryAt = 0L }

    /** The channel chat last connected to: the id and login are kept together, never mixed from two channels. */
    @Volatile private var chat: Chat? = null
    @Volatile private var started = false
    @Volatile private var appCtx: Context? = null
    /** Channels playing on the two-streams screen, login to id. */
    private val panes = ConcurrentHashMap<String, String>()
    /** The channel id Twitch's own answer gave for a login. */
    private val ids = ConcurrentHashMap<String, String>()
    private val balances = ConcurrentHashMap<String, Int>()
    private val chans = ConcurrentHashMap<String, Chan>()
    private val notes = ConcurrentHashMap<String, String>()
    private val book = PointsLogic.ClaimBook()
    private val ctxMode = PointsLogic.QueryMode()
    private val claimMode = PointsLogic.QueryMode()
    private val claimer = Executors.newSingleThreadExecutor { r -> Thread(r, "ptv-points-claim").apply { isDaemon = true } }
    @Volatile private var lastWatch = ""

    /**
     * Channel each IVS player last loaded, and the players that are playing or buffering right now.
     * Filled by hooks on the player's own threads, so the miner thread never calls into the native
     * player (that could race Twitch releasing it and crash the app). Players of the two-streams
     * screen are left out: its panes report themselves through [watch].
     */
    private val loaded = Collections.synchronizedMap(WeakHashMap<Any, String>())
    private val active = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())
    /** Set once any player reports a state, so hooks that never fire cannot switch claiming off. */
    @Volatile private var sawState = false

    /** Called by [Channels] whenever chat connects to a channel. */
    fun onChannel(id: String?, login: String?) {
        val i = id?.trim()?.takeIf { it.isNotEmpty() }
        val l = login?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (i == null && l == null) return
        val cur = chat
        chat = when {
            i != null && l != null -> Chat(i, l)
            i != null -> if (cur?.id == i) cur else Chat(i, null)
            else -> if (cur?.login == l) cur else Chat(null, l)
        }
    }

    /** A two-streams pane is playing [login]: its bonus chests are claimed too. */
    fun watch(login: String, id: String) { panes[login.lowercase()] = id }

    fun unwatch(login: String) { panes.remove(login.lowercase()) }

    /** The last points balance seen for [login], from the regular check. */
    fun balance(login: String): Int? = balances[login.lowercase()]

    /** A balance Twitch reported with an answer, for [login]. */
    fun noteBalance(login: String, value: Int) { balances[login.lowercase()] = value }

    /** Reads [login]'s balance again, after something was redeemed. Blocks, so not on the main thread. */
    fun refreshBalance(token: String, login: String) {
        if (token.isBlank()) return
        val reply = EmoteRepo.gqlPostStatus(token, PointsLogic.contextBody(login.lowercase(), ctxMode.persisted))
        when (val r = PointsLogic.parseContext(reply.code, reply.body, reply.error)) {
            is PointsLogic.Ctx.Idle -> remember(login.lowercase(), r.channelId, r.balance)
            is PointsLogic.Ctx.Open -> remember(login.lowercase(), r.channelId, r.balance)
            is PointsLogic.Ctx.Fail -> log("CP balance of $login not read: ${r.why}")
        }
    }

    fun install(ctx: Context) {
        if (started) return
        started = true
        appCtx = ctx.applicationContext ?: ctx
        runCatching { trackPlayers(ctx.classLoader) }.onFailure { log("CP player tracking failed: $it") }
        PointsPubSub.onClaim = { push -> onPush(push) }
        Thread({
            var next = SystemClock.elapsedRealtime()
            while (true) {
                runCatching {
                    if (Settings.get(Settings.KEY_AUTO_POINTS)) tick(ctx) else PointsPubSub.want(ctx, false)
                }.onFailure { log("CP tick error: $it") }
                // Fixed rate: a slow round shortens the wait instead of stretching the cycle.
                next += POLL_MS
                val wait = next - SystemClock.elapsedRealtime()
                if (wait > 0) runCatching { Thread.sleep(wait) } else next = SystemClock.elapsedRealtime()
            }
        }, "ptv-channel-points").apply { isDaemon = true }.start()
        log("CP auto-claim miner started (GQL poll every ${POLL_MS / 1000}s, instant claim on Twitch's points topic)")
    }

    /**
     * Watches the IVS player (its class keeps its real name in both Twitch versions) to know
     * whether anything is actually playing. Native state codes: 2 = buffering, 3 = playing; ready
     * (paused), idle and ended all mean nothing is being watched on that player.
     */
    private fun trackPlayers(cl: ClassLoader) {
        val c = cl.loadClass("com.amazonaws.ivs.player.CorePlayerImpl")
        // Public load and loadSource only: the private native overloads of the same names stay unhooked.
        // loadSource is how a preloaded stream actually starts (the vertical theatre plays that way),
        // so without it the player on screen kept no login or a stale one. preload is left out on
        // purpose: it only fetches a stream ahead of time, on Twitch's separate preloader player that
        // never plays, and labelling a player from it could overwrite the channel it really plays.
        val onLoad = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                if (OwnPlayers.isMine(p.thisObject)) return
                runCatching {
                    val login = loginOf(p.args.getOrNull(0))
                    if (login != null) loaded[p.thisObject] = login else loaded.remove(p.thisObject)
                }
            }
        }
        for (m in c.declaredMethods)
            if ((m.name == "load" || m.name == "loadSource") && Modifier.isPublic(m.modifiers)) XposedBridge.hookMethod(m, onLoad)
        XposedBridge.hookMethod(c.getMethod("handleStateChange", Int::class.javaPrimitiveType), object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                if (OwnPlayers.isMine(p.thisObject)) return
                runCatching {
                    sawState = true
                    val state = p.args[0] as Int
                    if (state == 2 || state == 3) active[p.thisObject] = true else active.remove(p.thisObject)
                }
            }
        })
        // After the native release, so no late state callback from that player can add it back.
        XposedBridge.hookMethod(c.getMethod("release"), object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                runCatching { active.remove(p.thisObject); loaded.remove(p.thisObject) }
            }
        })
    }

    /** Same pattern as RefreshButton: the vertical theatre and Picture-by-Picture use the "v2" address. */
    private val HLS = Regex("/api/(?:v2/)?channel/hls/([^/]+)\\.m3u8")

    /**
     * The live channel login from a stream address (".../api/channel/hls/<login>.m3u8", or the
     * ".../api/v2/..." form), or null. The argument is a Uri, LoadOptions or Source; the last two
     * both have a public getUri(). A released Source answers an empty Uri, which gives null here.
     */
    private fun loginOf(a0: Any?): String? {
        val uri = a0 as? Uri ?: runCatching { a0?.javaClass?.getMethod("getUri")?.invoke(a0) as? Uri }.getOrNull() ?: return null
        val path = uri.path ?: return null
        return HLS.find(path)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }?.lowercase()
    }

    /** The channels being watched now: the two-streams panes, and what the player is on. [report] writes a change to the log. */
    private fun currentTargets(report: Boolean): List<PointsLogic.Target> {
        val c = chat
        val hint = runCatching { RefreshButton.playingLogin() }.getOrNull()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val players = synchronized(active) { active.keys.toList() }.map { loaded[it].orEmpty() }
        val mains = PointsLogic.mainLogins(c?.login, hint, players, sawState)
        val t = PointsLogic.targets(LinkedHashMap(panes), mains, c?.id, c?.login, ids)
        if (report) {
            val now = if (t.isEmpty()) "nothing" else t.joinToString { "${it.login} (${it.via})" }
            val why = "players playing: ${players.size}${if (!sawState) " (no state seen yet)" else ""}, " +
                "chat: ${c?.login ?: "?"}, media session: ${hint ?: "?"}"
            val line = "watching $now; $why"
            if (line != lastWatch) { lastWatch = line; log("CP $line") }
        }
        return t
    }

    private fun tick(ctx: Context) {
        val targets = currentTargets(true)
        PointsPubSub.want(ctx, targets.isNotEmpty())
        if (targets.isEmpty()) return
        val token = EmoteRepo.authToken(ctx)
        if (token.isBlank()) { state("account", "no token", "no sign-in token yet, nothing to ask Twitch with"); return }
        state("account", "token", "sign-in token found")
        val now = SystemClock.elapsedRealtime()
        for (t in targets) runCatching { poll(token, t, now) }.onFailure { log("CP tick error on ${t.login}: $it") }
    }

    /** One check of one channel: a single request, plus the claim when a chest is waiting. */
    private fun poll(token: String, t: PointsLogic.Target, now: Long) {
        val st = chans.getOrPut(t.login) { Chan() }
        if (now < st.retryAt) return
        val reply = EmoteRepo.gqlPostStatus(token, PointsLogic.contextBody(t.login, ctxMode.persisted))
        when (val r = PointsLogic.parseContext(reply.code, reply.body, reply.error)) {
            is PointsLogic.Ctx.Fail -> {
                if (r.storedMissing && ctxMode.storedMissing()) {
                    // Not a failure of the channel: the full query text goes out on the next round.
                    st.fails = 0; st.retryAt = 0
                    log("CP context: Twitch no longer knows the stored query, sending the full text from now on")
                    return
                }
                if (!r.transient && ctxMode.plainRefused()) log("CP context: the full query keeps being refused, trying the stored one again")
                st.fails++
                st.retryAt = now + PointsLogic.backoff(st.fails, POLL_MS)
                state(t.login, "fail ${r.why}", "cannot read points: ${r.why}; asking again in ${PointsLogic.backoff(st.fails, POLL_MS) / 1000}s")
            }
            is PointsLogic.Ctx.Idle -> {
                st.fails = 0; st.retryAt = 0
                ctxMode.worked()
                remember(t.login, r.channelId, r.balance)
                state(t.login, "ok", "points readable (balance ${r.balance ?: "?"}), no bonus waiting")
            }
            is PointsLogic.Ctx.Open -> {
                st.fails = 0; st.retryAt = 0
                ctxMode.worked()
                remember(t.login, r.channelId, r.balance)
                state(t.login, "ok", "points readable (balance ${r.balance ?: "?"})")
                val trouble = claimFor(token, t.login, r.channelId ?: t.id, r.claimId, "poll")
                if (trouble) { st.fails++; st.retryAt = now + PointsLogic.backoff(st.fails, POLL_MS) }
            }
        }
    }

    private fun remember(login: String, channelId: String?, balance: Int?) {
        if (channelId != null) ids[login] = channelId
        if (balance != null) balances[login] = balance
    }

    /** Twitch announced a chest on the account's points topic. Claimed only when that channel is being watched. */
    private fun onPush(push: PointsLogic.Push) {
        claimer.execute {
            runCatching {
                val ctx = appCtx ?: return@runCatching
                if (!Settings.get(Settings.KEY_AUTO_POINTS)) return@runCatching
                val t = currentTargets(false).firstOrNull { it.id == push.channelId }
                if (t == null) {
                    log("CP push: bonus on channel ${push.channelId}, which is not being watched, left alone")
                    return@runCatching
                }
                val token = EmoteRepo.authToken(ctx)
                if (token.isBlank()) return@runCatching
                claimFor(token, t.login, push.channelId, push.claimId, "push")
            }.onFailure { log("CP push claim error: $it") }
        }
    }

    /**
     * Sends the claim once per claim id, whichever of the poll and the push gets here first.
     * True when the trouble was the connection or the server, so the caller backs off.
     */
    private fun claimFor(token: String, login: String, channelId: String?, claimId: String, via: String): Boolean {
        if (channelId == null) {
            state("$login chest", "no id", "bonus waiting (claim=$claimId) but no channel id is known to claim it with")
            return false
        }
        if (!book.begin(claimId)) return false
        log("CP bonus available on $login (claim=$claimId, via $via), claiming")
        var done = false
        var counts = true
        var transient = false
        try {
            val reply = EmoteRepo.gqlPostStatus(token, PointsLogic.claimBody(channelId, claimId, claimMode.persisted))
            val res = PointsLogic.parseClaim(reply.code, reply.body, reply.error)
            when (res.outcome) {
                PointsLogic.Outcome.CLAIMED -> { done = true; claimMode.worked(); log("CP claimed channel points on $login") }
                PointsLogic.Outcome.GONE -> { done = true; log("CP claim on $login is gone already (${res.detail})") }
                PointsLogic.Outcome.REFUSED -> {
                    claimMode.worked()
                    log("CP claim on $login refused: ${res.detail}")
                }
                PointsLogic.Outcome.FAILED -> {
                    transient = res.transient
                    counts = !res.transient
                    if (res.storedMissing && claimMode.storedMissing()) {
                        counts = false
                        log("CP claim: Twitch no longer knows the stored mutation, sending the full text from now on")
                    } else if (!res.transient && claimMode.plainRefused()) {
                        log("CP claim: the full mutation keeps being refused, trying the stored one again")
                    }
                    log("CP claim failed on $login: ${res.detail}")
                }
            }
        } finally {
            if (book.end(claimId, done, counts)) log("CP giving up on claim $claimId on $login after ${PointsLogic.MAX_TRIES} tries")
        }
        return transient
    }

    /** Logs [msg] when what is known about [key] changes ([id] says what it is), never twice in a row. */
    private fun state(key: String, id: String, msg: String) {
        if (notes.put(key, id) != id) log("CP $key: $msg")
    }
}
